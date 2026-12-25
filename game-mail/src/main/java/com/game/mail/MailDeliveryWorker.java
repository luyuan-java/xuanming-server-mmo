package com.game.mail;

import com.game.api.asset.AssetOpSignatures;
import com.game.api.asset.AssetRpc;
import com.game.api.proto.AssetOpRequest;
import com.game.api.proto.AssetOpResponse;
import com.game.api.proto.AssetOutcome;
import com.game.common.deadline.Deadline;
import com.game.common.workshard.WorkShard;
import com.game.discovery.asset.PendingClass;
import com.game.discovery.asset.ReliableAssetDelivery;
import com.game.discovery.workshard.GaugeFreshness;
import com.game.player.store.asset.AssetSeqState;
import com.game.player.store.asset.PersistedAssetLedger;
import com.game.player.store.asset.PersistedAssetLedgerReader;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/** 多副本SQL行租约重投；在线应答与Redis镜像均不能代替独立player_state SQL提交证据。 */
public final class MailDeliveryWorker implements SmartLifecycle, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(MailDeliveryWorker.class);
    /** 清理一批的行数上限，与一步（过期邮件、终态指令各一步）的时间上限；一步里批满就接着清，积压不会越攒越多。 */
    private static final int CLEANUP_BATCH = 1000;
    private static final long CLEANUP_STEP_MS = 30_000;
    /** 记成「结局不明」：归到要人看的一类（{@link PendingClass#ALERT}），不当成还在正常重投。 */
    private static final AssetOpResponse NEEDS_REVIEW = AssetOpResponse.getDefaultInstance();
    private final MailStore store;
    private final ReliableAssetDelivery delivery;
    private final PersistedAssetLedgerReader ledger;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile WorkShard.Membership workShard;
    private volatile com.game.common.workshard.LoopLiveness deliveryLiveness;
    private volatile com.game.common.workshard.LoopLiveness cleanupLiveness;
    private volatile MeterRegistry metrics = new SimpleMeterRegistry();
    /** 未决附件指令按没终结的原因分开的行数与最老年龄。 */
    private final Map<PendingClass, AtomicLong> pendingRows = zeroPerClass();
    private final Map<PendingClass, AtomicLong> pendingAgeSeconds = zeroPerClass();
    private volatile GaugeFreshness pendingAgeFreshness;
    private ScheduledExecutorService workers;
    public MailDeliveryWorker(MailStore store, ReliableAssetDelivery delivery, PersistedAssetLedgerReader ledger) {
        this.store = store;
        this.delivery = delivery;
        this.ledger = ledger;
    }
    private static Map<PendingClass, AtomicLong> zeroPerClass() {
        Map<PendingClass, AtomicLong> values = new EnumMap<>(PendingClass.class);
        for (var pendingClass : PendingClass.values())
            values.put(pendingClass, new AtomicLong());
        return values;
    }
    /** 挂载 64 片 HRW 分工成员表（附件重投按 player_id、过期清理按 mail_id，类别键分开）。 */
    public MailDeliveryWorker withWorkShard(WorkShard.Membership membership) {
        this.workShard = membership;
        return this;
    }
    /** 清理删掉的行数、没写到期时间永远清不掉的坏行、未决附件指令的分类读数。 */
    public MailDeliveryWorker withMetrics(MeterRegistry registry) {
        this.metrics = registry;
        pendingRows.forEach((pendingClass, rows) -> Gauge.builder("game.mail.assetop.pending.rows", rows, AtomicLong::get)
                .description("Pending mail attachment asset ops by class among the 10000 due soonest; every replica reports the same table, "
                        + "aggregate with max")
                .tag("class", pendingClass.label()).register(registry));
        pendingAgeSeconds.forEach((pendingClass, age) -> Gauge.builder("game.mail.assetop.pending.oldest.age.seconds", age, AtomicLong::get)
                .description("Age of the oldest pending mail attachment asset op by class, 0 when there is none; every replica reports the "
                        + "same table, aggregate with max")
                .tag("class", pendingClass.label()).register(registry));
        this.pendingAgeFreshness = GaugeFreshness.expect(registry, "mail.assetop_pending_age", Duration.ofMinutes(5));
        registry.counter("game.mail.cleanup.invalid.rows");
        return this;
    }
    /** 挂载重投与过期清理循环的活性跟踪器（每轮兜底 Throwable 防调度器静默停摆，有意关闭时摘除序列）。 */
    public MailDeliveryWorker withLiveness(com.game.common.workshard.LoopLiveness deliveryLiveness,
                                           com.game.common.workshard.LoopLiveness cleanupLiveness) {
        this.deliveryLiveness = deliveryLiveness;
        this.cleanupLiveness = cleanupLiveness;
        return this;
    }
    @Override
    public synchronized void start() {
        if (!running.compareAndSet(false, true))
            return;
        workers = Executors.newScheduledThreadPool(6, Thread.ofPlatform().name("mail-delivery-", 0).daemon(true).factory());
        for (int i = 0; i < 4; i++) workers.scheduleWithFixedDelay(this::tick, i * 100L, 1000, TimeUnit.MILLISECONDS);
        workers.scheduleWithFixedDelay(this::cleanupTick, 30_000L, 60_000L, TimeUnit.MILLISECONDS);
        workers.scheduleWithFixedDelay(this::refreshPending, 5_000L, 30_000L, TimeUnit.MILLISECONDS);
    }
    /** 只供观察：读不到就留着上次的值，停更由 {@link GaugeFreshness} 报。 */
    void refreshPending() {
        try {
            var groups = store.pendingByClass(Deadline.after(3_000));
            long now = System.currentTimeMillis();
            for (var pendingClass : PendingClass.values()) {
                // 没回的类就是 0 行：清空了的那一类不能停在旧值上
                var group = groups.stream().filter(g -> g.pendingClass() == pendingClass).findFirst()
                        .orElse(new MailStore.PendingGroup(pendingClass, 0, now));
                pendingRows.get(pendingClass).set(group.rows());
                pendingAgeSeconds.get(pendingClass).set(Math.max(0, now - group.oldestCreatedMs()) / 1000);
            }
            var freshness = this.pendingAgeFreshness;
            if (freshness != null)
                freshness.refreshed();
        } catch (Throwable failure) {
            LOG.warn("mail pending asset op sample failed, keeping the previous values: {}", failure.getClass().getSimpleName());
        }
    }
    private void tick() {
        if (!running.get())
            return;
        var live = this.deliveryLiveness;
        if (live != null) {
            live.runGuarded(() -> pollDue(running::get));
            return;
        }
        try {
            pollDue(running::get);
        } catch (Throwable panic) {
            LOG.error("mail asset delivery round crashed, next round continues", panic);
        }
    }
    void cleanupTick() {
        if (!running.get())
            return;
        var live = this.cleanupLiveness;
        if (live != null) {
            live.runGuarded(this::cleanupOnce);
            return;
        }
        try {
            cleanupOnce();
        } catch (Throwable panic) {
            LOG.error("mail cleanup round crashed, next round continues", panic);
        }
    }
    /** 清一轮：过期邮件、终态资产指令各用各的时间，一步失败不耽误另一步。 */
    void cleanupOnce() {
        var membership = this.workShard;
        cleanupStep("mail", d -> {
            var owned = membership == null ? WorkShard.allShardsColumnFilter("m.work_shard")
                    : membership.shardColumnFilter("mail_expiry_cleanup", "m.work_shard");
            var swept = store.cleanupExpired(d, System.currentTimeMillis(), CLEANUP_BATCH, owned);
            deleted("mail_message", swept.mails());
            deleted("mail_state", swept.states());
            if (swept.invalid() > 0) {
                metrics.counter("game.mail.cleanup.invalid.rows").increment(swept.invalid());
                LOG.error("mail rows without an expiry can never be cleaned, count={}", swept.invalid());
            }
            return swept.mails() + swept.states();
        });
        cleanupStep("asset_op", d -> {
            var owned = membership == null ? WorkShard.SqlFilter.ALL : membership.sqlFilter("mail_expiry_cleanup", "player_id");
            int removed = store.cleanupTerminalOps(d, System.currentTimeMillis(), CLEANUP_BATCH, owned);
            deleted("mail_asset_op", removed);
            return removed;
        });
    }
    @FunctionalInterface
    private interface CleanupBatch {
        int run(Deadline deadline) throws Exception;
    }
    private void cleanupStep(String step, CleanupBatch batch) {
        var budget = Deadline.after(CLEANUP_STEP_MS);
        try {
            int rows;
            do {
                rows = batch.run(budget);
            } while (rows >= CLEANUP_BATCH && !budget.expired() && running.get()); // 批满说明还有剩
        } catch (Exception failure) {
            LOG.warn("mail cleanup step failed, will retry next round, step={} error={}", step, failure.getClass().getSimpleName());
        }
    }
    private void deleted(String table, int rows) {
        if (rows > 0)
            metrics.counter("game.mail.cleanup.deleted", "table", table).increment(rows);
    }
    void pollDue() {
        pollDue(() -> true);
    }
    private void pollDue(BooleanSupplier active) {
        try {
            var membership = this.workShard;
            var owned = membership == null ? WorkShard.SqlFilter.ALL : membership.sqlFilter("mail_asset_op", "player_id");
            for (var key : store.due(Deadline.after(2000), System.currentTimeMillis(), owned)) {
                if (!active.getAsBoolean())
                    break;
                try {
                    process(key);
                } catch (Exception failure) {
                    LOG.warn("mail asset op failed, retried later op_id={} error={}", key.id(), failure.getClass().getSimpleName());
                }
            }
        } catch (Exception failure) {
            LOG.warn("mail asset op scan failed, retried next round error={}", failure.getClass().getSimpleName());
        }
    }
    void process(MailStore.OpKey key) throws Exception {
        long id = key.id(), token = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
        var op = store.lease(Deadline.after(2000), key, System.currentTimeMillis(), token);
        if (op == null)
            return;
        AssetOpRequest request;
        try {
            request = op.request();
        } catch (SQLException malformed) {
            LOG.error("mail asset op payload is malformed, not sent, needs manual repair op_id={}", id, malformed);
            store.settle(Deadline.after(1500), op, null, NEEDS_REVIEW);
            return;
        }
        ReliableAssetDelivery.Delivery response = null;
        try {
            response = delivery.deliver(AssetRpc.CREDIT, request, Deadline.after(2500)).get(3, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            LOG.warn("mail asset op delivery interrupted, retried later op_id={}", id);
        } catch (Exception unknown) {
            LOG.warn("mail asset op got no answer, retried later op_id={} error={}", id, unknown.getClass().getSimpleName());
        }
        PersistedAssetLedgerReader.Read read = null;
        try {
            read = ledger.read(op.player());
        } catch (Exception unknown) {
            LOG.warn("mail asset op ledger read failed, retried later op_id={} error={}", id, unknown.getClass().getSimpleName());
        }
        AssetOpResponse answer = response != null && response.answered() ? response.response() : null;
        boolean flipped = response != null && response.error() instanceof ReliableAssetDelivery.OutcomeFlipException;
        PersistedAssetLedger committed = null;
        if (read instanceof PersistedAssetLedgerReader.Read.Loaded loaded) {
            var proof = loaded.ledger().outcomeOf(5, op.epoch(), op.seq());
            if (proof.conclusive()
                    && loaded.ledger().identityMatches(5, op.epoch(), op.seq(), op.id(), AssetOpSignatures.requestDigest(request))) {
                committed = loaded.ledger();
                flipped |= answer != null && answer.getOutcome() == (proof.state() == AssetSeqState.APPLIED
                        ? AssetOutcome.ASSET_OUTCOME_REJECTED : AssetOutcome.ASSET_OUTCOME_APPLIED);
            }
        }
        if (flipped) { // 前后两次结局相反，哪个都不敢信：不终结
            LOG.error("conflicting outcomes for one mail asset op, needs manual check op_id={} player_id={} seq={}", id,
                    Long.toUnsignedString(op.player()), op.seq());
            committed = null;
            answer = NEEDS_REVIEW;
        } else if (committed == null && answer != null && answer.getOutcome() == AssetOutcome.ASSET_OUTCOME_UNKNOWN) {
            LOG.error("scene answered unknown for a mail asset op, needs manual check op_id={} player_id={} seq={} reason={}", id,
                    Long.toUnsignedString(op.player()), op.seq(), answer.getReason());
        }
        store.settle(Deadline.after(1500), op, committed, answer);
    }
    @Override
    public synchronized void stop() {
        running.set(false);
        if (deliveryLiveness != null) {
            deliveryLiveness.close();
        }
        if (cleanupLiveness != null) {
            cleanupLiveness.close();
        }
        if (workers != null) {
            workers.shutdown();
            try {
                if (!workers.awaitTermination(10, TimeUnit.SECONDS))
                    workers.shutdownNow();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                workers.shutdownNow();
            }
            workers = null;
        }
    }
    @Override
    public boolean isRunning() {
        return running.get();
    }
    @Override
    public void close() {
        stop();
    }
}
