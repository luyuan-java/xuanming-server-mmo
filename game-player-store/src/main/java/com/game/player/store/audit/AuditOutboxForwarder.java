package com.game.player.store.audit;

import com.game.common.workshard.WorkShard;
import com.game.player.store.PlayerMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 审计发件箱的转发器：按 64 片分工，把已提交的行发到 Kafka，确认（acks=all）后按主键删除。至少送达一次，消费端按记录号去重，
 * 所以成员变动时两个副本短暂同时负责一片只是多发，不丢也不错。
 *
 * <p>每个单元（片 × 种类）从游标往后读，游标不越过「现在 − {@value #VISIBILITY_MARGIN_MS} 毫秒」，晚提交的事务不会被跳过；另外隔一段时间从头扫一次兜底。
 * <ul>
 *   <li>整批送不出去（broker 不可达）：这一轮停下，下一轮从后一个单元起，按失败次数退避；</li>
 *   <li>只有某几行被拒（超过单条上限、所在分区不可用）：越过它们继续发后面的，行留在表里、计数，{@value #REFUSED_RETRY_MS} 毫秒后重试。
 *       从不删没送出去的行。</li>
 * </ul>
 * {@link #runOnce} 只能由一条线程调用；读数可以在任意线程取。
 */
public final class AuditOutboxForwarder {

    /** {@link WorkShard#shardKey} 的种类，也是 {@code game.workshard.owned_shards} 的 kind 标签。 */
    public static final String SHARD_KIND = "audit_outbox";

    static final int TRANSACTION_BATCH = 500;
    /** 一份快照可达 4 MiB，一批少取几行。 */
    static final int SNAPSHOT_BATCH = 8;
    /** 一个单元一轮至多转发几批，免得一片积压饿着别的片。 */
    static final int MAX_BATCHES_PER_UNIT = 20;
    static final long VISIBILITY_MARGIN_MS = 120_000L;
    static final long FULL_SCAN_MS = 600_000L;
    static final long REFUSED_RETRY_MS = 30_000L;
    static final long PASS_BUDGET_MS = 30_000L;
    static final long IDLE_DELAY_MS = 2_000L;
    static final long BACKOFF_MIN_MS = 1_000L;
    static final long BACKOFF_MAX_MS = 30_000L;

    private static final int[] KINDS = {AuditOutboxEntry.KIND_TRANSACTION, AuditOutboxEntry.KIND_SNAPSHOT};
    private static final Logger log = LoggerFactory.getLogger(AuditOutboxForwarder.class);

    /** 下游（Kafka）。 */
    @FunctionalInterface
    public interface Publisher {
        /**
         * 送出一批并等到每行的结局。
         *
         * @return 与 {@code rows} 等长：true = broker 已确认，false = 只有这一行被拒
         * @throws Exception 整批都送不出去，一行都不算确认
         */
        boolean[] publish(int kind, List<AuditOutboxRow> rows) throws Exception;
    }

    /** 一个（片, 种类）的游标；不负责这一片时清零，再接手就从头扫。 */
    private static final class Unit {
        final int shard;
        final int kind;
        long scanFromMs;
        long fullScanAtMs;
        /** 本次从头扫以来被单独拒收、还留在表里的最老一行；0 = 没有。 */
        long refusedOldestMs;
        /** 最近一次看到的最老未转发行；0 = 没有。 */
        long oldestMs;

        Unit(int shard, int kind) {
            this.shard = shard;
            this.kind = kind;
        }

        void forget() {
            scanFromMs = 0;
            fullScanAtMs = 0;
            refusedOldestMs = 0;
            oldestMs = 0;
        }
    }

    /** 一轮的合计。 */
    private static final class Pass {
        final long deadlineMs;
        boolean more;
        int sent;
        int refused;

        Pass(long deadlineMs) {
            this.deadlineMs = deadlineMs;
        }
    }

    private final PlayerMapper mapper;
    private final Publisher publisher;
    private final WorkShard.Membership membership;
    private final LongSupplier clockMs;
    private final Unit[] units = new Unit[WorkShard.SHARDS * KINDS.length];
    private final AtomicLong refusedRows = new AtomicLong();
    private volatile boolean paused;
    private volatile long oldestMs;
    private volatile boolean backlogAgeKnown;
    /** 下一轮从第几个单元起。 */
    private int resume;
    private long backoffMs;

    public AuditOutboxForwarder(PlayerMapper mapper, Publisher publisher, WorkShard.Membership membership, LongSupplier clockMs) {
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.publisher = Objects.requireNonNull(publisher, "publisher");
        this.membership = Objects.requireNonNull(membership, "membership");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        for (int i = 0; i < units.length; i++) {
            units[i] = new Unit(i / KINDS.length, KINDS[i % KINDS.length]);
        }
    }

    /** 暂停：只量积压年龄，不发不删（topic 换代、停用审计时用）。 */
    public void setPaused(boolean paused) {
        this.paused = paused;
    }

    public boolean isPaused() {
        return paused;
    }

    /** 被 Kafka 单独拒收的次数（同一行每重试一次算一次）。 */
    public long refusedRows() {
        return refusedRows.get();
    }

    /** 本副本负责的片里最老一行已经等了多久（秒）；没有积压为 0。按读取时刻算，转发线程卡住时照样增长。 */
    public long oldestBacklogAgeSeconds() {
        long oldest = oldestMs;
        return oldest == 0 ? 0 : Math.max(0, (clockMs.getAsLong() - oldest) / 1000);
    }

    /**
     * 刚跑完的一轮之后，上面那个年龄信不信得过：这一轮没出错，或者看得见积压（会自己变老，告警照响）。
     * 读库一直失败、上次又没有积压时为 false —— 那个 0 不代表没有积压。
     */
    public boolean backlogAgeKnown() {
        return backlogAgeKnown;
    }

    /** 转发一轮，返回到下一轮该等的毫秒数：还有积压为 0，投完了歇一拍，送不出去按失败次数退避。 */
    public long runOnce() {
        Pass pass = new Pass(clockMs.getAsLong() + PASS_BUDGET_MS);
        boolean failed = false;
        int begin = resume;
        resume = 0;
        for (int i = 0; i < units.length; i++) {
            int at = (begin + i) % units.length;
            Unit unit = units[at];
            if (!membership.owns(WorkShard.shardKey(SHARD_KIND, unit.shard))) {
                unit.forget();
                continue;
            }
            if (clockMs.getAsLong() >= pass.deadlineMs) {
                resume = at;
                pass.more = true;
                break;
            }
            try {
                if (paused) {
                    Long oldest = mapper.selectOldestAuditOutboxMs(unit.shard, unit.kind);
                    unit.oldestMs = oldest == null ? 0 : oldest;
                } else {
                    relay(unit, pass);
                }
            } catch (Exception e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                // 投不动的单元排到下一轮最后，别的单元照样轮得到
                resume = (at + 1) % units.length;
                failed = true;
                log.warn("audit outbox relay stopped, rows are kept shard={} kind={}", unit.shard, unit.kind, e);
                break;
            }
        }
        long oldest = 0;
        for (Unit unit : units) {
            oldest = earliest(oldest, unit.oldestMs);
        }
        oldestMs = oldest;
        backlogAgeKnown = !failed || oldest != 0;
        // 有行被拒、一行都没送成：多半是 Kafka 整体出了问题，只是 broker 逐行回了错误
        if (failed || pass.refused > 0 && pass.sent == 0) {
            backoffMs = Math.min(Math.max(backoffMs * 2, BACKOFF_MIN_MS), BACKOFF_MAX_MS);
            return backoffMs / 2 + ThreadLocalRandom.current().nextLong(backoffMs / 2 + 1);
        }
        backoffMs = 0;
        return pass.more ? 0 : IDLE_DELAY_MS;
    }

    private void relay(Unit unit, Pass pass) throws Exception {
        long now = clockMs.getAsLong();
        if (now >= unit.fullScanAtMs) {
            unit.scanFromMs = 0;
            unit.refusedOldestMs = 0;
            unit.fullScanAtMs = now + FULL_SCAN_MS;
        }
        long settledMs = Math.max(0, now - VISIBILITY_MARGIN_MS);
        int limit = unit.kind == AuditOutboxEntry.KIND_SNAPSHOT ? SNAPSHOT_BATCH : TRANSACTION_BATCH;
        long createdMs = unit.scanFromMs;
        long playerId = 0;
        long recordId = 0;
        for (int batch = 1; ; batch++) {
            List<AuditOutboxRow> rows = mapper.selectAuditOutboxAfter(unit.shard, unit.kind, createdMs, playerId, recordId, limit);
            if (!rows.isEmpty()) {
                unit.oldestMs = earliest(unit.refusedOldestMs, rows.getFirst().createdMs());
                forward(unit, pass, rows, now);
                AuditOutboxRow last = rows.getLast();
                createdMs = last.createdMs();
                playerId = last.playerId();
                recordId = last.recordId();
            }
            if (rows.size() < limit) {
                unit.scanFromMs = Math.max(unit.scanFromMs, settledMs);
                unit.oldestMs = unit.refusedOldestMs;
                return;
            }
            unit.scanFromMs = Math.max(unit.scanFromMs, Math.min(createdMs, settledMs));
            unit.oldestMs = earliest(unit.refusedOldestMs, createdMs);
            if (batch == MAX_BATCHES_PER_UNIT || clockMs.getAsLong() >= pass.deadlineMs) {
                pass.more = true;
                return;
            }
        }
    }

    private void forward(Unit unit, Pass pass, List<AuditOutboxRow> rows, long now) throws Exception {
        boolean[] acked = publisher.publish(unit.kind, rows);
        List<AuditOutboxRow> done = new ArrayList<>(rows.size());
        for (int i = 0; i < acked.length; i++) {
            if (acked[i]) {
                done.add(rows.get(i));
            } else {
                unit.refusedOldestMs = earliest(unit.refusedOldestMs, rows.get(i).createdMs());
            }
        }
        if (!done.isEmpty()) {
            mapper.deleteAuditOutbox(unit.shard, unit.kind, done);
        }
        pass.sent += done.size();
        int refused = rows.size() - done.size();
        if (refused > 0) {
            pass.refused += refused;
            refusedRows.addAndGet(refused);
            unit.fullScanAtMs = Math.min(unit.fullScanAtMs, now + REFUSED_RETRY_MS);
            log.warn("audit outbox rows refused by Kafka, kept for retry shard={} kind={} refused={} batch={} oldest_created_ms={}",
                    unit.shard, unit.kind, refused, rows.size(), unit.refusedOldestMs);
        }
    }

    /** 两个时刻里较早的一个，0 表示没有。 */
    private static long earliest(long a, long b) {
        return a == 0 ? b : b == 0 ? a : Math.min(a, b);
    }
}
