package com.game.team.service;

import com.game.common.deadline.Deadline;
import com.game.common.workshard.LoopLiveness;
import com.game.common.workshard.WorkShard;
import com.game.team.metrics.TeamMetrics;
import com.game.team.metrics.TeamMetrics.MaintenanceTask;
import com.game.team.store.TeamReceiptPurge;
import com.game.team.store.TeamStore;
import com.game.team.store.TeamStore.IdleTeam;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 组队的后台清扫，两条循环共用一个线程：每秒解散一页闲置满 24 小时的队伍，每分钟删满 30 天的请求回执与整队开战原件
 * （同 mmorpg {@code go/match/internal/team/sql_recovery.go} 的闲置解散与 {@code logic/request_receipt_purge.go}）。
 * 各副本按 64 片分工，只为省重复劳动：解散在锁内重新核到期，删除自带条件，几个副本撞上同一行也只生效一次。
 */
public final class TeamMaintenance implements AutoCloseable {

    /** 分片用的工作种类，也是「本副本负责几片」指标的 kind。 */
    public static final String IDLE_SHARDS = "team_idle";
    public static final String RECEIPT_SHARDS = "team_receipt_purge";

    private static final Logger log = LoggerFactory.getLogger(TeamMaintenance.class);
    private static final long STEP_BUDGET_MS = 3_000;
    static final int IDLE_PAGE = 16;
    /** 一轮每类最多删几批，剩下的下一轮接着删。 */
    static final int MAX_PURGE_BATCHES = 20;

    private final TeamStore store;
    private final TeamService service;
    private final TeamReceiptPurge receipts;
    private final WorkShard.Membership shards;
    private final TeamMetrics metrics;
    private final LoopLiveness idleLoop;
    private final LoopLiveness receiptLoop;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("team-maintenance").daemon(true).factory());
    private IdleTeam scanned = IdleTeam.START;

    public TeamMaintenance(TeamStore store, TeamService service, TeamReceiptPurge receipts, WorkShard.Membership shards,
                           TeamMetrics metrics, LoopLiveness idleLoop, LoopLiveness receiptLoop) {
        this.store = store;
        this.service = service;
        this.receipts = receipts;
        this.shards = shards;
        this.metrics = metrics;
        this.idleLoop = idleLoop;
        this.receiptLoop = receiptLoop;
    }

    public void start() {
        worker.scheduleWithFixedDelay(() -> idleLoop.runGuarded(this::disbandIdleTeams), 1, 1, TimeUnit.SECONDS);
        worker.scheduleWithFixedDelay(() -> receiptLoop.runGuarded(this::purgeReceipts), 60, 60, TimeUnit.SECONDS);
    }

    /** 解散一页。没解散成的不挡后面的：游标照样往前走，扫到末尾再从头来时重试。 */
    void disbandIdleTeams() {
        var owned = shards.sqlFilter(IDLE_SHARDS, "team_id");
        if (owned.isNone()) {
            return;
        }
        Deadline round = Deadline.after(STEP_BUDGET_MS);
        List<IdleTeam> page;
        try {
            page = store.idleTeams(scanned, owned, IDLE_PAGE, round);
        } catch (RuntimeException failure) {
            failed(MaintenanceTask.IDLE_DISBAND, failure);
            return;
        }
        if (page.isEmpty()) {
            scanned = IdleTeam.START;
        }
        for (IdleTeam idle : page) {
            if (round.expired()) {
                return;
            }
            scanned = idle;
            try {
                if (service.disbandIdleTeam(idle, round)) {
                    log.info("[team] idle team disbanded team={}", Long.toUnsignedString(idle.teamId()));
                }
            } catch (RuntimeException failure) {
                failed(MaintenanceTask.IDLE_DISBAND, failure);
            }
        }
    }

    void purgeReceipts() {
        purge(MaintenanceTask.ACTION_PURGE, "player_id", receipts::purgeActions);
        purge(MaintenanceTask.LAUNCH_PURGE, "actor_player_id", receipts::purgeLaunches);
    }

    @FunctionalInterface
    private interface Batch {
        /** 删一批，回「可能还有剩」。 */
        boolean purge(WorkShard.SqlFilter owned, Deadline budget) throws SQLException;
    }

    private void purge(MaintenanceTask task, String shardedBy, Batch batch) {
        var owned = shards.sqlFilter(RECEIPT_SHARDS, shardedBy);
        if (owned.isNone()) {
            return;
        }
        try {
            for (int i = 0; i < MAX_PURGE_BATCHES && batch.purge(owned, Deadline.after(STEP_BUDGET_MS)); i++) {
                // 每批自己一份预算；删不满一批就是没有剩
            }
        } catch (SQLException | RuntimeException failure) {
            failed(task, failure);
        }
    }

    private void failed(MaintenanceTask task, Exception failure) {
        metrics.maintenanceFailed(task);
        log.warn("[team] maintenance step failed, will retry task={}", task, failure);
    }

    @Override
    public void close() {
        idleLoop.close();
        receiptLoop.close();
        worker.shutdownNow();
    }
}
