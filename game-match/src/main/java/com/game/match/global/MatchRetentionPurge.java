package com.game.match.global;

import com.game.common.deadline.Deadline;
import com.game.common.workshard.LoopLiveness;
import com.game.common.workshard.WorkShard;
import com.game.discovery.sql.AuthorityJdbc;
import com.game.match.completion.pb.BattleCompletionRow;
import com.game.match.metrics.MatchMetrics;
import com.game.match.metrics.MatchMetrics.RetentionTarget;
import com.game.match.report.TrialChallengeCardStore;
import com.game.pbmysql.PbMysql;
import com.game.pbmysql.TidbLayout;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.google.protobuf.InvalidProtocolBufferException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 两类留久了只占地方的数据，满 {@link #RETENTION} 清掉（同 mmorpg {@code go/match/internal/authority} 的
 * {@code request_receipt_purge.go} 与 {@code completion_payload_purge.go}）：
 * <ul>
 *   <li><b>请求回执</b>（入队意图、残局开局意图），删行：它们只为同一个请求号重放时回同一个结论。客户端的原件从落盘起只留 7 天
 *       （本机时钟被拨回时最多拖到 14 天）；过了保留期的请求号再来，按新请求办，照常过全部准入。没办完的、落库时刻是 0 的多久都不删。
 *       整队开战的意图由组队服务连同开战原件一起删，其余种类归帮会、赛事、战书各自的业务，都不在这里删。</li>
 *   <li><b>终局原件</b>（结果原字节与建房原件，占一局的大头），清空内容、行留着：同一份结果再投来只核摘要，不要原字节。
 *       有人能凭它签发试炼约战帖的局两份都留，只把落定时刻归 0，不再扫到。</li>
 * </ul>
 *
 * <p>每分钟一轮，按 64 片分工。幂等，多副本同时跑无害：办完的不会变回没办完，语句自己带着全部条件。
 */
public final class MatchRetentionPurge implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(MatchRetentionPurge.class);

    /** 要改短，先确认仍远长于客户端那一头，否则删掉的请求号还会重放。 */
    static final Duration RETENTION = Duration.ofDays(30);
    static final int RECEIPT_ROWS = 1_000;
    static final int PAYLOAD_ROWS = 100;
    private static final long INTERVAL_MS = 60_000L;
    /** 一种数据一轮最多清多久，到了就让给下一种，剩下的下一轮接着清。 */
    private static final long KIND_BUDGET_MS = 10_000L;
    private static final long PAGE_BUDGET_MS = 3_000L;
    private static final int COMPLETE = 1;
    private static final int ABORT = 2;

    private final AuthorityJdbc sql;
    private final PbMysql db = GlobalMatchStore.registry();
    private final WorkShard.Membership shards;
    private final MatchMetrics metrics;
    private final LoopLiveness liveness = new LoopLiveness("match", "retention_purge");
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("match-retention-purge").daemon(true).factory());

    public MatchRetentionPurge(DataSource source, WorkShard.Membership shards, MatchMetrics metrics) {
        this.sql = new AuthorityJdbc(source);
        this.shards = shards;
        this.metrics = metrics;
    }

    public LoopLiveness liveness() {
        return liveness;
    }

    public void start() {
        timer.scheduleWithFixedDelay(() -> {
            if (liveness.runGuarded(this::round)) {
                liveness.markCompleted();
            }
        }, INTERVAL_MS, INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    /** 一轮：每种数据清到没有过期的、出错或时间用完为止，互不耽误。 */
    void round() {
        drain(RetentionTarget.REQUEST_RECEIPT, budget -> purgeReceipts("match_global_join_intent", "player_id",
                "(admission_completed=1 OR cancelled=1)", budget));
        drain(RetentionTarget.REQUEST_RECEIPT, budget -> purgeReceipts("match_global_direct_intent", "owner_id",
                "kind=" + DirectIntentKinds.TACTICAL_PUZZLE + " AND (battle_id<>0 OR cancelled=1)", budget));
        drain(RetentionTarget.COMPLETION_PAYLOAD, budget -> clearPayloads(COMPLETE, budget));
        drain(RetentionTarget.COMPLETION_PAYLOAD, budget -> clearPayloads(ABORT, budget));
        drain(RetentionTarget.COMPLETION_PAYLOAD, budget -> {
            metrics.retentionOverdueAgeSeconds(RetentionTarget.COMPLETION_PAYLOAD, overdueSeconds(budget));
            return false;
        });
    }

    /** 清一页，回「可能还有剩」。 */
    private interface Page {
        boolean clear(Deadline budget) throws SQLException;
    }

    private void drain(RetentionTarget target, Page page) {
        Deadline kind = Deadline.after(KIND_BUDGET_MS);
        try {
            boolean more = true;
            while (more && !kind.expired() && !timer.isShutdown()) {
                more = page.clear(Deadline.after(PAGE_BUDGET_MS));
            }
        } catch (SQLException | RuntimeException failed) {
            if (!timer.isShutdown()) {
                metrics.retentionPurgeFailed(target);
                log.warn("[match] retention purge failed, retried next round: target={}", target, failed);
            }
        }
    }

    /** shortcut: 每批都从最老的找起，TiDB 刚删掉的索引项在 GC 之前仍要跳过；一个副本每分钟要删几十万行时改成游标翻页。 */
    private boolean purgeReceipts(String table, String playerColumn, String finished, Deadline budget) throws SQLException {
        WorkShard.SqlFilter owned = shards.sqlFilter("match_request_receipt", playerColumn);
        return !owned.isNone() && sql.tx(budget, c -> c.update(
                "DELETE FROM " + owned.from(table, playerColumn, TidbLayout.onTiDb(c.connection())) + " WHERE " + owned.sql()
                        + " AND created_ms>0 AND created_ms<? AND " + finished + " LIMIT ?",
                owned.argsThen(cutoff(c), RECEIPT_ROWS))) == RECEIPT_ROWS;
    }

    /** 清过的行落定时刻归 0、不再扫到，所以每页都从最老的取。结果原件坏了整页不动、计失败，等人处理。 */
    private boolean clearPayloads(int decision, Deadline budget) throws SQLException {
        WorkShard.SqlFilter owned = shards.sqlFilter("match_completion_payload", "battle_id");
        return sql.tx(budget, c -> {
            List<BattleCompletionRow> page = db.findAllInShards(c.connection(), BattleCompletionRow.class, owned,
                    "terminal_decision=? AND result_published=1 AND retry_ms>0 AND retry_ms<? ORDER BY retry_ms,battle_id LIMIT ?",
                    decision, cutoff(c), PAYLOAD_ROWS);
            List<Object> clear = new ArrayList<>();
            List<Object> keep = new ArrayList<>();
            for (BattleCompletionRow row : page) {
                (decision == COMPLETE && TrialChallengeCardStore.cardEligible(result(row)) ? keep : clear).add(PbMysql.uint64(row.getBattleId()));
            }
            if (!clear.isEmpty()) {
                c.update("UPDATE match_global_formation SET create_request='' WHERE battle_id IN (" + marks(clear) + ") AND state IN (4,5)", clear.toArray());
                c.update("UPDATE match_battle_completion SET original='',retry_ms=0 WHERE battle_id IN (" + marks(clear) + ")", clear.toArray());
            }
            if (!keep.isEmpty()) {
                c.update("UPDATE match_battle_completion SET retry_ms=0 WHERE battle_id IN (" + marks(keep) + ")", keep.toArray());
            }
            return page.size() == PAYLOAD_ROWS;
        });
    }

    private static BattleResultEvent result(BattleCompletionRow row) throws SQLException {
        try {
            return BattleResultEvent.parseFrom(row.getOriginal());
        } catch (InvalidProtocolBufferException corrupt) {
            throw new SQLException("corrupt completion original, battle " + Long.toUnsignedString(row.getBattleId()), corrupt);
        }
    }

    /** 本副本负责的片里最老一份该清还没清的原件超期了多久。 */
    private long overdueSeconds(Deadline budget) throws SQLException {
        WorkShard.SqlFilter owned = shards.sqlFilter("match_completion_payload", "battle_id");
        if (owned.isNone()) {
            return 0;
        }
        return sql.read(budget, c -> {
            long cutoff = cutoff(c);
            long oldest = cutoff;
            for (int decision : new int[] {COMPLETE, ABORT}) {
                Long settled = c.one("SELECT retry_ms FROM " + owned.from("match_battle_completion", "battle_id", TidbLayout.onTiDb(c.connection()))
                        + " WHERE " + owned.sql() + " AND terminal_decision=? AND result_published=1 AND retry_ms>0 ORDER BY retry_ms LIMIT 1",
                        row -> row.getLong(1), owned.argsThen(decision));
                oldest = settled == null ? oldest : Math.min(oldest, settled);
            }
            return (cutoff - oldest) / 1_000;
        });
    }

    /** 早于它落库或落定的算过期。按库时间算，副本自己的时钟不参与。 */
    private static long cutoff(AuthorityJdbc.Session c) throws SQLException {
        return c.one("SELECT CURRENT_TIMESTAMP(3)", row -> row.getTimestamp(1).getTime()) - RETENTION.toMillis();
    }

    private static String marks(List<Object> values) {
        return String.join(",", Collections.nCopies(values.size(), "?"));
    }

    @Override
    public void close() {
        liveness.close();
        timer.shutdownNow();
    }
}
