package com.game.guild.asset;

import com.game.api.asset.AssetRpc;
import com.game.api.proto.AssetOutcome;
import com.game.common.deadline.Deadline;
import com.game.discovery.asset.PendingClass;
import com.game.discovery.workshard.GaugeFreshness;
import com.game.guild.asset.AssetOpCaller.Delivery;
import com.game.guild.asset.AssetOpMetrics.ClaimResult;
import com.game.guild.asset.AssetOpMetrics.LedgerReadResult;
import com.game.guild.asset.AssetOpMetrics.StoreOp;
import com.game.guild.asset.GuildAssetStore.Claimed;
import com.game.guild.asset.GuildAssetStore.FinalizeResult;
import com.game.guild.asset.GuildAssetStore.Lost;
import com.game.guild.asset.GuildAssetStore.OpKey;
import com.game.guild.asset.GuildAssetStore.PendingGroup;
import com.game.guild.asset.GuildAssetStore.Poisoned;
import com.game.guild.asset.GuildAssetStore.RescheduleResult;
import com.game.guild.asset.PersistedLedgerReader.Absent;
import com.game.guild.asset.PersistedLedgerReader.Finalized;
import com.game.guild.asset.PersistedLedgerReader.Unreadable;
import com.game.guild.asset.PersistedLedgerReader.Unseen;
import com.game.guild.rules.GuildLimits;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import java.util.random.RandomGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 资产指令的重投循环（基线 {@code go/shared/assetop/reconcile.go}；guild-economy-spec §2.5–§2.7、§7.4、§7.5）。它只做三件事：把到期的待办行领出来、
 * 投一次、按结论终结或重排。业务副作用（帮会资金、帮贡、退次数 / 限购）全部在 {@link GuildAssetStore#finalizeOp} 的事务里，本类不碰。
 *
 * <p><b>每个副本一个</b>：每 {@code reconcile-interval} 一次 Tick——ListDue（新行优先、老行补缺口）→ 主键 CAS 领取 → 处理 → 落库；
 * {@code min(workers, n)} 条专用 worker（{@code guild-asset-worker}）并发，<b>Tick 等本批全部结束才返回</b>，所以每副本同时在途的资产 RPC
 * ≤ workers；另每 30 s 刷新未决行的行数与最老年龄（按流、按 {@link PendingClass}）。
 *
 * <p><b>单行</b>（ProcessOne，reconcile.go:478-633）：截止已过 → 改发 Abort，否则按流的方向；流号非法 → 坏行，ALERT 重排、<b>绝不猜方向</b>。
 * 投递只拿 {@code op-budget − 700 ms}；没发出去（本地 NOT_HERE）且已试过 {@code ledger-read-min-attempts} 次 → 离线读已落盘账本（E8）。
 * 落库（终结 / 重排）另有 700 ms 自有预算、<b>不随请求取消</b>：同步路径的父预算跑满后再拿死预算写库必失败——scene 已扣钱、行仍 PENDING、
 * 下一轮再投一次（reconcile.go:36-56）。
 * <ul>
 *   <li>FINALIZE：{@link AssetOpDecisions#finalStatus}；算出 PENDING = bug，按 ALERT 重排、不写状态列；APPLIED_PARTIAL 打 ERROR 要求人工补偿；</li>
 *   <li>AWAIT_DURABLE：头一次 500 ms 后用同一请求再查，还没落盘就改走 RETRY 的退避；</li>
 *   <li>RETRY：指数退避 + <b>±20% 抖动</b>（E10：基线 {@code Loop.Rand} 从未赋值、生产不抖动；Java 按配表与代码注释的设计意图启用）；
 *       玩家确实离线、已试过几次的改走停放档（{@link AssetOpDecisions#shouldPark}），上线时由 {@link #wakePlayer} 立刻处理；</li>
 *   <li>ALERT（UNKNOWN / 结局翻转 / 坏流号）：{@code max-backoff} 后再来，永不终结，转人工 assetopfix；</li>
 *   <li>重排前 {@link AssetOpDecisions#carryPartialReason}：行上的 27007 是粘性的；没拿到 scene 答复（传输 / 定位故障）的落库记 RETRY，
 *       last_outcome = UNKNOWN 只留给要人看的行（scene 答不知道、坏流号、毒行）；租约丢失只计数。</li>
 * </ul>
 *
 * <p><b>线程</b>：Tick 在单条调度线程 {@code guild-asset-reconcile} 上跑，worker 在专用池上阻塞等 Dubbo future 与 JDBC（上限即并发上限，与基线
 * goroutine 等价）；同步路径（{@link #processOne}）全程异步：投递不占线程，离线读与落库在有界的 {@code guild-asset-settle} 执行器上跑。
 * 关停：{@link #stop} 不再领新行，等当前 Tick 的 worker 各自做完手上那一行（落库 700 ms 拦不住，也不该拦）。线程安全。
 */
public final class AssetOpLoop implements AssetOpProcessor {

    private static final Logger log = LoggerFactory.getLogger(AssetOpLoop.class);

    /** 循环节律与预算（基线 LoopConfig，reconcile.go:223-282；缺省与区间由 {@code GuildProperties.AssetOp} 校验）。 */
    public record Config(Duration interval, int batch, int workers, Duration lease, Duration opBudget, long baseBackoffMs,
                         Duration maxBackoff, Duration poisonDelay, int ledgerReadMinAttempts, int offlineAfterAttempts,
                         Duration offlineBackoff) {

        public Config {
            Objects.requireNonNull(interval, "interval");
            Objects.requireNonNull(lease, "lease");
            Objects.requireNonNull(opBudget, "opBudget");
            Objects.requireNonNull(maxBackoff, "maxBackoff");
            Objects.requireNonNull(poisonDelay, "poisonDelay");
            Objects.requireNonNull(offlineBackoff, "offlineBackoff");
            // 同 LoopConfig.validate（reconcile.go:284-320）：一眼能看出的配置错，留到运行时才炸没有任何好处
            if (interval.isNegative() || interval.isZero()) {
                throw new IllegalArgumentException("asset-op interval 必须为正: " + interval);
            }
            if (workers < 1 || workers > GuildLimits.ASSET_MAX_WORKERS) {
                throw new IllegalArgumentException("asset-op workers 必须在 [1, " + GuildLimits.ASSET_MAX_WORKERS + "]: " + workers);
            }
            if (batch < workers) {
                throw new IllegalArgumentException("asset-op batch(" + batch + ") 不得小于 workers(" + workers + ")");
            }
            // 预算要同时装下投递和落库：只够落库的预算意味着投递一诞生就过期，循环会空转重试而不报错
            if (opBudget.toMillis() <= GuildLimits.ASSET_SETTLE_BUDGET_MS) {
                throw new IllegalArgumentException("asset-op op-budget(" + opBudget + ") 必须大于落库预留 "
                        + GuildLimits.ASSET_SETTLE_BUDGET_MS + " ms");
            }
            if (opBudget.toMillis() + GuildLimits.ASSET_LEASE_HEADROOM_MS > lease.toMillis()) {
                throw new IllegalArgumentException("asset-op lease(" + lease + ") 必须 >= op-budget(" + opBudget + ") + "
                        + GuildLimits.ASSET_LEASE_HEADROOM_MS + " ms");
            }
            // 退避基数来自配表 GuildRule.asset_op_retry_base_ms：缺行时为 0，构造失败（不带着猜出来的默认值跑）
            if (baseBackoffMs <= 0 || maxBackoff.toMillis() < baseBackoffMs) {
                throw new IllegalArgumentException("asset-op 退避区间非法(base=" + baseBackoffMs + "ms max=" + maxBackoff + ")");
            }
            if (poisonDelay.isNegative() || poisonDelay.isZero()) {
                throw new IllegalArgumentException("asset-op poison-delay 必须为正: " + poisonDelay);
            }
            if (ledgerReadMinAttempts < 1) {
                throw new IllegalArgumentException("asset-op ledger-read-min-attempts 至少为 1: " + ledgerReadMinAttempts);
            }
            // 比普通退避还勤就不叫停放
            if (offlineAfterAttempts < 0 || offlineAfterAttempts > 0 && offlineBackoff.compareTo(maxBackoff) < 0) {
                throw new IllegalArgumentException("asset-op offline parking is invalid (after_attempts=" + offlineAfterAttempts
                        + " backoff=" + offlineBackoff + " max_backoff=" + maxBackoff + ")");
            }
        }

        /** 投递分到的预算（op-budget − 700 ms）。 */
        long deliveryBudgetMs() {
            return opBudget.toMillis() - GuildLimits.ASSET_SETTLE_BUDGET_MS;
        }
    }

    private final Config config;
    private final GuildAssetStore store;
    private final Applier applier;
    private final PersistedLedgerReader ledger;
    private final AssetOpMetrics metrics;
    private final LongSupplier clockMs;
    private final Executor workers;
    private final Executor settle;
    private final RandomGenerator tokens;
    private final DoubleSupplier jitter;
    /** 同时在处理的行数上限（= workers）：Tick 与落地唤醒共用，一波登录不会挤占 scene 的逻辑线程。 */
    private final Semaphore inFlight;

    private final Object lifecycle = new Object();
    private volatile boolean running;
    private volatile com.game.common.workshard.WorkShard.Membership workShard;
    private volatile com.game.common.workshard.LoopLiveness liveness;
    private volatile GaugeFreshness pendingAgeFreshness;
    /** 持 {@link #lifecycle}。 */
    private ScheduledExecutorService scheduler;

    /**
     * @param ledger  独立读取玩家SQL账本；null 时任何在线终结候选也只能保持未决，不信远端 durable 声明
     * @param workers 循环的专用 worker 池（{@code guild-asset-worker}，线程数 = workers）
     * @param settle  同步路径的落库执行器（{@code guild-asset-settle}，有界；满了 → 行留在 PENDING 等租约到期由循环接手）
     * @param tokens  租约令牌的随机源（生产 {@link java.security.SecureRandom}）
     * @param jitter  退避抖动源（生产 {@code ThreadLocalRandom.current()::nextDouble}，E10）
     */
    public AssetOpLoop(Config config, GuildAssetStore store, Applier applier, PersistedLedgerReader ledger,
                       AssetOpMetrics metrics, LongSupplier clockMs, Executor workers, Executor settle,
                       RandomGenerator tokens, DoubleSupplier jitter) {
        this.config = Objects.requireNonNull(config, "config");
        this.store = Objects.requireNonNull(store, "store");
        this.applier = Objects.requireNonNull(applier, "applier");
        this.ledger = ledger;
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.workers = Objects.requireNonNull(workers, "workers");
        this.settle = Objects.requireNonNull(settle, "settle");
        this.tokens = Objects.requireNonNull(tokens, "tokens");
        this.jitter = Objects.requireNonNull(jitter, "jitter");
        this.inFlight = new Semaphore(config.workers());
    }

    public Config config() {
        return config;
    }

    /** 是否接了离线读账本（启动日志用）。 */
    public boolean readsPersistedLedger() {
        return ledger != null;
    }

    /** 挂载 64 片 HRW 成员表（按 player_id 分工重投；未挂载或空表时全片保活）。 */
    public AssetOpLoop withWorkShard(com.game.common.workshard.WorkShard.Membership membership) {
        this.workShard = membership;
        return this;
    }

    /** 挂载循环活性跟踪器（每轮兜底 + 停摆告警）。 */
    public AssetOpLoop withLiveness(com.game.common.workshard.LoopLiveness liveness) {
        this.liveness = liveness;
        return this;
    }

    /** 挂载「最老未决年龄」的停更登记：读一直失败时，直接读它的告警要有人知道。 */
    public AssetOpLoop withPendingAgeFreshness(GaugeFreshness freshness) {
        this.pendingAgeFreshness = freshness;
        return this;
    }

    // ================================================================ 生命周期

    /** 启动 Tick（每 interval）与最老未决年龄刷新（每 30 s）。重复调用是空操作。 */
    public void start() {
        synchronized (lifecycle) {
            if (scheduler != null) {
                return;
            }
            running = true;
            scheduler = Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().name("guild-asset-reconcile").daemon(true).factory());
            long interval = config.interval().toMillis();
            // 固定间隔（上一轮结束后再等 interval）：Tick 等本批 worker 全部结束才返回，不会叠加；基线 Ticker 在慢 Tick 后会补发一次
            scheduler.scheduleWithFixedDelay(() -> {
                var live = this.liveness;
                if (live != null) {
                    live.runGuarded(this::tick);
                } else {
                    guarded("reconcile_tick", this::tick);
                }
            }, interval, interval, TimeUnit.MILLISECONDS);
            scheduler.scheduleWithFixedDelay(() -> guarded("pending_age", this::refreshPendingAge),
                    GuildLimits.ASSET_PENDING_AGE_INTERVAL_MS, GuildLimits.ASSET_PENDING_AGE_INTERVAL_MS,
                    TimeUnit.MILLISECONDS);
        }
        log.info("[AssetOp] redelivery loop started interval={} batch={} workers={} lease={} op_budget={} base_backoff={}ms max_backoff={} "
                        + "poison_delay={} ledger_read={} (min_attempts={}) offline_parking={} (after_attempts={})", config.interval(),
                config.batch(), config.workers(), config.lease(), config.opBudget(), config.baseBackoffMs(), config.maxBackoff(),
                config.poisonDelay(), ledger != null, config.ledgerReadMinAttempts(), config.offlineBackoff(),
                config.offlineAfterAttempts());
    }

    /**
     * 停止：不再领新行，等当前 Tick 的 worker 做完手上那一行（每行至多 op-budget：投递 + 落库，落库 700 ms 不受取消）。幂等。
     *
     * @param timeout 至多等多久（之后中断调度线程）
     */
    public void stop(Duration timeout) {
        ScheduledExecutorService s;
        synchronized (lifecycle) {
            running = false;
            s = scheduler;
            scheduler = null;
        }
        if (liveness != null) {
            liveness.close();
        }
        if (s == null) {
            return;
        }
        s.shutdown();
        try {
            if (!s.awaitTermination(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                log.warn("[AssetOp] redelivery loop did not stop within {}, interrupting its scheduler thread", timeout);
                s.shutdownNow();
            }
        } catch (InterruptedException e) {
            s.shutdownNow();
            Thread.currentThread().interrupt();
        }
        log.info("[AssetOp] redelivery loop stopped");
    }

    public boolean isRunning() {
        return running;
    }

    /**
     * 立刻重投一名玩家的全部未决行，返回处理了几行（Loop.WakePlayer）。他刚进场完成（{@code AssetOpWakeSubscriber}），停放中的行不必再等。
     * 每行走与 Tick 相同的领取与处理，不改 next_attempt_ms，也没有新的状态迁移；逐行串行，本来就都落在同一个 scene 节点上。
     *
     * @param budget 总预算，只决定要不要开始下一行：剩余不够一整行就停，已开始的行不会被截断；没轮到的行照常等自己的退避
     * @throws RuntimeException 列行失败
     */
    public int wakePlayer(long playerId, Deadline budget) {
        long rowBudgetMs = config.opBudget().toMillis();
        if (budget.remainingMillis() < rowBudgetMs) {
            // 那样的唤醒永远领不到行，不报出来就会悄悄退化成「从不唤醒」
            throw new IllegalArgumentException("wake budget is less than one op-budget " + config.opBudget());
        }
        List<OpKey> keys;
        try {
            keys = store.listPendingByPlayer(playerId, budget);
        } catch (RuntimeException e) {
            metrics.storeError(StoreOp.WAKE_LIST);
            throw e;
        }
        int processed = 0;
        for (OpKey key : keys) {
            long spareMs = budget.remainingMillis() - rowBudgetMs;
            if (!running || spareMs < 0) {
                break;
            }
            try {
                if (!inFlight.tryAcquire(spareMs, TimeUnit.MILLISECONDS)) {
                    break;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            try {
                processed += claimAndProcess(key) ? 1 : 0;
            } finally {
                inFlight.release();
            }
        }
        return processed;
    }

    /** 每一轮各自兜底：某一轮炸掉只丢那一轮，循环继续（一个补偿循环静默停摆比单轮出错危险得多，reconcile.go:364-384）。 */
    private static void guarded(String what, Runnable task) {
        try {
            task.run();
        } catch (Throwable t) {
            log.error("[AssetOp] {} failed, this round is dropped and the loop goes on", what, t);
        }
    }

    // ================================================================ Tick

    /**
     * 领一批到期行并逐行处理，返回实际处理了多少行（Tick，reconcile.go:386-424）。并发严格受 workers 限制；等所有 worker 结束才返回。
     */
    public int tick() {
        if (!running) {
            return 0;
        }
        List<OpKey> keys;
        try {
            var membership = this.workShard;
            var filter = membership == null ? com.game.common.workshard.WorkShard.SqlFilter.ALL
                    : membership.sqlFilter("guild_asset_op", "player_id");
            Deadline readDeadline = Deadline.after(GuildLimits.ASSET_STORE_READ_BUDGET_MS);
            keys = filter.isAll()
                    ? store.listDue(clockMs.getAsLong(), config.batch(), readDeadline)
                    : store.listDue(clockMs.getAsLong(), config.batch(), readDeadline, filter);
        } catch (RuntimeException e) {
            metrics.storeError(StoreOp.LIST);
            log.error("[AssetOp] listing due rows failed: {}", e.toString());
            return 0;
        }
        if (keys.isEmpty()) {
            return 0;
        }
        Queue<OpKey> queue = new ConcurrentLinkedQueue<>(keys);
        int n = Math.min(config.workers(), keys.size());
        CountDownLatch done = new CountDownLatch(n);
        AtomicInteger processed = new AtomicInteger();
        for (int i = 0; i < n; i++) {
            try {
                workers.execute(() -> {
                    try {
                        drain(queue, processed);
                    } finally {
                        done.countDown();
                    }
                });
            } catch (RejectedExecutionException e) {
                // 只在关停时发生
                done.countDown();
            }
        }
        try {
            done.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return processed.get();
    }

    /** 一条 worker 的主体：逐个领取并处理，直到队列空或循环停止。单行失败只记不抛（这一行靠 next_attempt_ms 再来）。 */
    private void drain(Queue<OpKey> queue, AtomicInteger processed) {
        OpKey key;
        while (running && (key = queue.poll()) != null) {
            inFlight.acquireUninterruptibly();
            try {
                if (claimAndProcess(key)) {
                    processed.incrementAndGet();
                }
            } finally {
                inFlight.release();
            }
        }
    }

    /** 领取并处理一行，返回是否领到。单行失败只记不抛。 */
    private boolean claimAndProcess(OpKey key) {
        Optional<AssetOp> op = claim(key);
        if (op.isEmpty()) {
            return false;
        }
        try {
            processClaimed(op.get());
        } catch (RuntimeException e) {
            log.error("[AssetOp] failed to process pending row op_id={} stream={} seq={}", Long.toUnsignedString(key.opId()),
                    op.get().stream(), Long.toUnsignedString(op.get().seq()), e);
        }
        return true;
    }

    /** 领一行（claim，reconcile.go:445-476）。空 = 本轮不处理（被别人领走、已终结、毒行或出错）。 */
    Optional<AssetOp> claim(OpKey key) {
        long token = AssetOpDecisions.leaseToken(tokens);
        long nowMs = clockMs.getAsLong();
        long leaseUntilMs = nowMs + config.lease().toMillis();
        // 毒行推到什么时候由循环算：时刻、随机源、超时都归循环管，Store 只写给它的数字
        long poisonUntilMs = nowMs + config.poisonDelay().toMillis();
        GuildAssetStore.ClaimResult result;
        try {
            result = store.claim(key, nowMs, leaseUntilMs, poisonUntilMs, token,
                    Deadline.after(GuildLimits.ASSET_STORE_CLAIM_BUDGET_MS));
        } catch (RuntimeException e) {
            metrics.storeError(StoreOp.CLAIM);
            log.error("[AssetOp] claiming a pending row failed op_id={}: {}", Long.toUnsignedString(key.opId()), e.toString());
            return Optional.empty();
        }
        return switch (result) {
            case Claimed claimed -> {
                metrics.claim(ClaimResult.CLAIMED);
                yield Optional.of(claimed.op());
            }
            case Lost ignored -> {
                metrics.claim(ClaimResult.LOST);
                yield Optional.empty();
            }
            case Poisoned poisoned -> {
                // 毒行：Store 已经把它推远了。这里只计数 + 报位置，人工去看
                metrics.claim(ClaimResult.POISON);
                metrics.storeError(StoreOp.DECODE);
                log.error("[AssetOp] pending row has an unreadable payload, postponed for manual handling: {}", poisoned.cause());
                yield Optional.empty();
            }
        };
    }

    // ================================================================ 单行

    /**
     * 循环路径处理一行（worker 线程上，阻塞）：等投递（上界 = 投递预算 + 余量）→ 离线读账本 → 落库都在本线程。
     */
    Processed processClaimed(AssetOp op) {
        long nowMs = clockMs.getAsLong();
        Optional<AssetRpc> rpc = AssetOpDecisions.rpcFor(op, nowMs);
        if (rpc.isEmpty()) {
            return badStream(op, nowMs);
        }
        long budget = config.deliveryBudgetMs();
        CompletableFuture<Delivery> delivery = applier.deliver(rpc.get(), op.request(), Deadline.after(budget));
        Delivery d;
        try {
            // 投递自己有界（每次调用 ≤ min(800 ms, 剩余)，重查等待受预算约束）；这里的上限只防实现 bug 把 worker 永远钉住
            d = delivery.get(budget + GuildLimits.ASSET_SETTLE_BUDGET_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            d = Delivery.failed(new AssetDeliveryException("投递没有在预算内结束", e));
        } catch (ExecutionException e) {
            d = Delivery.failed(new AssetDeliveryException("投递异常完成", e.getCause()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            d = Delivery.failed(new AssetDeliveryException("等待投递时被中断", e));
        }
        return conclude(op, DeliveryOrigin.LOOP, rpc.get(), nowMs, d);
    }

    /**
     * 同步路径（请求提交后立刻投一次）：投递全程异步，离线读与落库在落库执行器上跑；执行器满了 → 不落库（行仍 PENDING，带着插行租约，
     * 到期后由循环用同一 seq 重投，scene 只读答复），计 {@code store_errors{settle_rejected}}。
     */
    @Override
    public CompletableFuture<Processed> processOne(AssetOp op, DeliveryOrigin origin, long budgetMillis) {
        long nowMs = clockMs.getAsLong();
        Optional<AssetRpc> rpc = AssetOpDecisions.rpcFor(op, nowMs);
        if (rpc.isEmpty()) {
            return onSettle(op, () -> badStream(op, nowMs));
        }
        long budget = Math.max(0, Math.min(budgetMillis, config.deliveryBudgetMs()));
        // 同步路径的落库必须在请求截止之前做完（基线 settle 在请求的 goroutine 里内联跑，整个 RPC 不超过预算）：
        // 预算 = min(2500, 请求剩余 − 1000)，所以「投递预算 + (1000 − 700)」之内开工的落库能在请求截止前做完、还留回读的时间；
        // 在落库执行器里排队过了这个点才轮到的，不落库（行留 PENDING、带插行租约，到期由循环用同一 seq 重投，scene 只读答复，
        // 以 LOOP 身份终结并推送 9 / 13）——不能让回包拖过 gate 的 5 s，把已提交的预留报成失败。
        long settleStartBy = origin == DeliveryOrigin.SYNC
                ? System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budget + SYNC_SETTLE_START_SLACK_MS)
                : Long.MAX_VALUE;
        CompletableFuture<Delivery> delivery;
        try {
            delivery = applier.deliver(rpc.get(), op.request(), Deadline.after(budget));
        } catch (RuntimeException e) {
            delivery = CompletableFuture.completedFuture(Delivery.failed(new AssetDeliveryException("投递抛异常", e)));
        }
        return delivery
                .handle((d, error) -> error != null
                        ? Delivery.failed(new AssetDeliveryException("投递异常完成", error))
                        : d)
                .thenCompose(d -> onSettle(op, () -> {
                    if (settleStartBy != Long.MAX_VALUE && System.nanoTime() - settleStartBy > 0) {
                        metrics.storeError(StoreOp.SETTLE_LATE);
                        log.warn("[AssetOp] settling waited too long to answer before the request deadline, nothing settled; the row stays PENDING and the loop"
                                + " redelivers it with the same seq once the lease expires op_id={} stream={} seq={}", Long.toUnsignedString(op.opId()), op.stream(),
                                Long.toUnsignedString(op.seq()));
                        return Processed.pending(null);
                    }
                    return conclude(op, origin, rpc.get(), nowMs, d);
                }));
    }

    /** 同步落库最晚开工点 = 投递预算之后再留的余量：请求尾巴 1000 ms 减去落库自己的 700 ms。 */
    static final long SYNC_SETTLE_START_SLACK_MS = GuildLimits.ASSET_SYNC_TAIL_RESERVE_MS - GuildLimits.ASSET_SETTLE_BUDGET_MS;

    /** 在落库执行器上跑一步阻塞的收尾；被拒绝时折成「没落库」（future 不异常完成）。 */
    private CompletableFuture<Processed> onSettle(AssetOp op, java.util.function.Supplier<Processed> step) {
        CompletableFuture<Processed> out = new CompletableFuture<>();
        try {
            settle.execute(() -> {
                try {
                    out.complete(step.get());
                } catch (Throwable t) {
                    log.error("[AssetOp] settling failed op_id={}", Long.toUnsignedString(op.opId()), t);
                    out.complete(Processed.pending(null));
                }
            });
        } catch (RejectedExecutionException e) {
            metrics.storeError(StoreOp.SETTLE_REJECTED);
            log.warn("[AssetOp] settle executor is full, nothing settled; the row stays PENDING and the loop redelivers it with the same seq once"
                            + " the lease expires op_id={} stream={} seq={}",
                    Long.toUnsignedString(op.opId()), op.stream(), Long.toUnsignedString(op.seq()));
            out.complete(Processed.pending(null));
        }
        return out;
    }

    /** 流号非法 = 坏行：绝不猜方向（猜错就是把扣钱发成发钱），记 UNKNOWN、ALERT 重排，等人处理。 */
    private Processed badStream(AssetOp op, long nowMs) {
        metrics.unknown(op.stream());
        log.error("[AssetOp] pending row has an invalid stream, cannot tell debit from credit op_id={} stream={} seq={}", Long.toUnsignedString(op.opId()),
                op.stream(), Long.toUnsignedString(op.seq()));
        return rescheduleUnanswered(op, alertNextMs(nowMs), AssetOutcome.ASSET_OUTCOME_UNKNOWN, nowMs, AssetOpAction.ALERT);
    }

    /** 投递之后的全部收尾（阻塞：离线读账本、终结或重排）。 */
    Processed conclude(AssetOp op, DeliveryOrigin origin, AssetRpc rpc, long nowMs, Delivery delivery) {
        Delivery d = tryPersistedLedger(op, delivery);
        // 离线分支若已替换为SQL结局无需再读；在线答复不论尝试次数、durable真假，都须独立核验同流/纪元/序号。
        if (d == delivery && d.answered()
                && (d.result().outcome() == AssetOutcome.ASSET_OUTCOME_APPLIED
                        || d.result().outcome() == AssetOutcome.ASSET_OUTCOME_REJECTED)) {
            d = verifyPersistedCandidate(op, d.result());
        }
        if (d.noAnswer()) {
            // 传输 / 定位故障：结局未知，按退避重投。记成 UNKNOWN 的话，assetopfix 会把 scene 可能已应用、只是回包丢了的行当成反复答不知道
            long next = AssetOpDecisions.nextAttemptMs(nowMs, op.attempts(), config.baseBackoffMs(),
                    config.maxBackoff().toMillis(), jitter);
            log.info("[AssetOp] delivery got no answer, retrying with back-off op_id={} stream={} seq={} attempts={}: {}",
                    Long.toUnsignedString(op.opId()), op.stream(), Long.toUnsignedString(op.seq()),
                    Integer.toUnsignedString(op.attempts()), d.error().toString());
            return rescheduleUnanswered(op, next, AssetOutcome.ASSET_OUTCOME_RETRY, nowMs, AssetOpAction.RETRY);
        }
        AssetOpResult res = d.result();
        AssetOpAction action = AssetOpDecisions.decide(res, d.error());
        if (action == AssetOpAction.RETRY && AssetOpDecisions.shouldPark(res, op.attempts(), config.offlineAfterAttempts())) {
            action = AssetOpAction.OFFLINE;
        }
        return switch (action) {
            case FINALIZE -> finalizeOp(op, origin, rpc, res, nowMs);
            case AWAIT_DURABLE -> reschedule(op, awaitDurableNextMs(op, nowMs), res, nowMs, AssetOpAction.AWAIT_DURABLE);
            case RETRY -> reschedule(op, AssetOpDecisions.nextAttemptMs(nowMs, op.attempts(), config.baseBackoffMs(),
                    config.maxBackoff().toMillis(), jitter), res, nowMs, AssetOpAction.RETRY);
            // 不指数增长：每次都是停放间隔 ±20%
            case OFFLINE -> reschedule(op, AssetOpDecisions.nextAttemptMs(nowMs, 0, config.offlineBackoff().toMillis(),
                    config.offlineBackoff().toMillis(), jitter), res, nowMs, AssetOpAction.OFFLINE);
            case ALERT -> {
                if (d.error() != null && AssetOpDecisions.isOutcomeFlip(d.error())) {
                    // 翻转已由调用方计过 outcome_flip_total，这里只留日志证据
                    log.error("[AssetOp] outcome flipped, not finalizing op_id={} stream={} seq={}: {}", Long.toUnsignedString(op.opId()),
                            op.stream(), Long.toUnsignedString(op.seq()), d.error().getMessage());
                } else {
                    metrics.unknown(op.stream());
                    // assetopfix 的核对清单引用这一句，改字要一起改
                    log.error("[AssetOp] Scene returned UNKNOWN; not finalizing op_id={} stream={} seq={} epoch={} reason={}",
                            Long.toUnsignedString(op.opId()), op.stream(), Long.toUnsignedString(op.seq()),
                            Long.toUnsignedString(op.streamEpoch()), Integer.toUnsignedString(res.reason()));
                }
                yield reschedule(op, alertNextMs(nowMs), res, nowMs, AssetOpAction.ALERT);
            }
        };
    }

    /** 远端声明只是候选，SQL是提交证明；SQL不可读或尚未提交时只按原操作等待。 */
    private Delivery verifyPersistedCandidate(AssetOp op, AssetOpResult remote) {
        int waitingReason = remote.partial() ? AssetOpDecisions.REASON_PARTIAL_APPLIED : remote.reason();
        AssetOpResult waiting = new AssetOpResult(remote.outcome(), waitingReason, false, remote.partial(), false);
        if (ledger == null)
            return Delivery.answered(waiting);
        return switch (ledger.classify(op)) {
            case Absent ignored -> {
                metrics.ledgerRead(LedgerReadResult.ABSENT);
                yield Delivery.answered(waiting);
            }
            case Unseen ignored -> {
                metrics.ledgerRead(LedgerReadResult.UNSEEN);
                yield Delivery.answered(waiting);
            }
            case Unreadable unreadable -> {
                metrics.ledgerRead(LedgerReadResult.ERROR);
                metrics.storeError(StoreOp.LEDGER_READ);
                log.error("[AssetOp] outcome from the scene has no committed proof in SQL yet, the op stays op_id={} reason={}",
                        Long.toUnsignedString(op.opId()), unreadable.reason());
                yield Delivery.answered(waiting);
            }
            case Finalized finalized -> {
                metrics.ledgerRead(LedgerReadResult.FINALIZED);
                AssetOpResult committed = finalized.result();
                if (committed.outcome() != remote.outcome()) {
                    metrics.outcomeFlip(op.stream());
                    yield Delivery.flipped(waiting, new AssetOutcomeFlipException("玩家SQL与在线结局冲突 op_id="
                            + Long.toUnsignedString(op.opId()) + " stream=" + op.stream() + " seq=" + Long.toUnsignedString(op.seq())));
                }
                boolean partial = remote.partial() || committed.partial() || remote.reason() == AssetOpDecisions.REASON_PARTIAL_APPLIED;
                int reason = partial ? AssetOpDecisions.REASON_PARTIAL_APPLIED : committed.reason();
                yield Delivery.answered(new AssetOpResult(committed.outcome(), reason, true, partial, false));
            }
        };
    }

    /**
     * 离线读已落盘账本（tryPersistedLedger，reconcile.go:635-667）：只有本地合成 NOT_HERE、已试过 ≥ min-attempts 次、接了读端时才读。
     * 读到 APPLIED / REJECTED（天然 durable）→ 换成这个结论；其余照旧。
     */
    private Delivery tryPersistedLedger(AssetOp op, Delivery delivery) {
        if (ledger == null || !delivery.answered() || !delivery.result().local()
                || Integer.compareUnsigned(op.attempts(), config.ledgerReadMinAttempts()) < 0) {
            return delivery;
        }
        PersistedLedgerReader.Outcome outcome = ledger.classify(op);
        return switch (outcome) {
            case Absent ignored -> {
                metrics.ledgerRead(LedgerReadResult.ABSENT);
                yield delivery;
            }
            case Unseen ignored -> {
                metrics.ledgerRead(LedgerReadResult.UNSEEN);
                yield delivery;
            }
            case Unreadable unreadable -> {
                metrics.ledgerRead(LedgerReadResult.ERROR);
                metrics.storeError(StoreOp.LEDGER_READ);
                log.error("[AssetOp] reading the committed ledger failed op_id={}: {}", Long.toUnsignedString(op.opId()), unreadable.reason());
                yield delivery;
            }
            case Finalized finalized -> {
                metrics.ledgerRead(LedgerReadResult.FINALIZED);
                log.info("[AssetOp] committed ledger of an offline player holds the outcome, finalizing op_id={} stream={} seq={} outcome={} partial={}",
                        Long.toUnsignedString(op.opId()), op.stream(), Long.toUnsignedString(op.seq()),
                        finalized.result().outcome(), finalized.result().partial());
                yield Delivery.answered(finalized.result());
            }
        };
    }

    /**
     * 终结（finalize，reconcile.go:556-583）。状态算不出来时<b>不写库</b>：那说明 Decide 与 FinalStatus 之间有 bug，按坏行告警比按 PENDING 写进
     * status 列安全得多。终结时刻取落库这一刻（终态行的 next_attempt_ms = 终结时刻，回档检查依赖它；取晚不取早）。
     */
    private Processed finalizeOp(AssetOp op, DeliveryOrigin origin, AssetRpc rpc, AssetOpResult res, long nowMs) {
        AssetOpStatus status = AssetOpDecisions.finalStatus(rpc, res, op);
        if (status == AssetOpStatus.PENDING) {
            metrics.unknown(op.stream());
            log.error("[AssetOp] no final status for this outcome (bug) op_id={} stream={} seq={} outcome={}",
                    Long.toUnsignedString(op.opId()), op.stream(), Long.toUnsignedString(op.seq()), res.outcome());
            return reschedule(op, alertNextMs(nowMs), res, nowMs, AssetOpAction.ALERT);
        }
        FinalizeResult result;
        try {
            result = store.finalizeOp(new OpKey(op.opId(), op.playerId()), status, res, clockMs.getAsLong(), origin, settleDeadline());
        } catch (RuntimeException e) {
            metrics.storeError(StoreOp.FINALIZE);
            log.error("[AssetOp] finalizing failed op_id={}, the row stays PENDING and is sent again with the same seq: {}",
                    Long.toUnsignedString(op.opId()), e.toString());
            return Processed.pending(res);
        }
        if (result.finalized()) {
            metrics.finalized(op.stream(), status);
            if (status == AssetOpStatus.APPLIED_PARTIAL) {
                // 部分发放不做对侧账，必须留下人工补偿线索
                log.error("[AssetOp] partly granted: finalized without booking the other side, needs manual compensation op_id={} stream={} seq={} corr={}",
                        Long.toUnsignedString(op.opId()), op.stream(), Long.toUnsignedString(op.seq()),
                        Long.toUnsignedString(op.correlationId()));
            }
            return new Processed(res, true, status);
        }
        return Processed.pending(res);
    }

    /** 重排（reschedule，reconcile.go:594-611）。写库前过一道 27007 粘性；返回给调用方的仍是本次真实答复。 */
    private Processed reschedule(AssetOp op, long nextAttemptMs, AssetOpResult res, long nowMs, AssetOpAction reason) {
        RescheduleResult result;
        try {
            result = store.reschedule(op, nextAttemptMs, AssetOpDecisions.carryPartialReason(op, res), nowMs, settleDeadline());
        } catch (RuntimeException e) {
            metrics.storeError(StoreOp.RESCHEDULE);
            log.error("[AssetOp] rescheduling failed op_id={}: {}", Long.toUnsignedString(op.opId()), e.toString());
            return Processed.pending(res);
        }
        if (result == RescheduleResult.LEASE_LOST) {
            // 租约被别的副本接管：本次结果没写进去，但那一行已经有人管，既不是故障也无需重试；只有计数看得见它，所以一定要计
            metrics.rescheduleLost(op.stream());
            log.info("[AssetOp] lease was taken over, nothing rescheduled op_id={} stream={} seq={}", Long.toUnsignedString(op.opId()),
                    op.stream(), Long.toUnsignedString(op.seq()));
        } else {
            metrics.rescheduled(op.stream(), reason);
        }
        return Processed.pending(res);
    }

    /** 没有答复的重排：stored 只是落库时记的结局，返回给调用方的仍是「没拿到答复」。 */
    private Processed rescheduleUnanswered(AssetOp op, long nextAttemptMs, AssetOutcome stored, long nowMs, AssetOpAction reason) {
        reschedule(op, nextAttemptMs, new AssetOpResult(stored, 0, false, false, false), nowMs, reason);
        return Processed.pending(null);
    }

    /**
     * 「结局有了，落盘证据还没有」多久后再查。头一次多半只差一次存盘；上一次也停在这里就不是慢半拍了（收据被挤出账本、账本一直读不到），改走普通
     * 退避，否则一行证明不了的指令一天要投给 scene 十七万次。
     */
    private long awaitDurableNextMs(AssetOp op, long nowMs) {
        if (op.lastOutcome() == AssetOutcome.ASSET_OUTCOME_APPLIED_VALUE || op.lastOutcome() == AssetOutcome.ASSET_OUTCOME_REJECTED_VALUE) {
            return AssetOpDecisions.nextAttemptMs(nowMs, op.attempts(), config.baseBackoffMs(), config.maxBackoff().toMillis(), jitter);
        }
        return nowMs + GuildLimits.ASSET_AWAIT_DURABLE_DELAY_MS;
    }

    private long alertNextMs(long nowMs) {
        return nowMs + config.maxBackoff().toMillis();
    }

    /** 落库一步的独立预算（不继承请求 / 投递的截止，也不随关停取消）。 */
    private static Deadline settleDeadline() {
        return Deadline.after(GuildLimits.ASSET_SETTLE_BUDGET_MS);
    }

    // ================================================================ 未决行按类

    /** 刷新未决行按类的行数与最老年龄（refreshPendingAge + AuditOnce）：可观测性，不是正确性路径。读失败时读数留着上次的值。 */
    void refreshPendingAge() {
        List<PendingGroup> groups;
        try {
            groups = store.pendingByClass(Deadline.after(GuildLimits.ASSET_STORE_READ_BUDGET_MS));
        } catch (RuntimeException e) {
            metrics.storeError(StoreOp.PENDING_AGE);
            log.error("[AssetOp] counting pending rows by class failed: {}", e.toString());
            return;
        }
        long nowMs = clockMs.getAsLong();
        for (int stream : AssetOpMetrics.GUILD_STREAMS) {
            for (PendingClass pendingClass : PendingClass.values()) {
                // 没回的组合是 0 行：清空了的那一类不能停在旧值上
                PendingGroup group = groups.stream().filter(g -> g.stream() == stream && g.pendingClass() == pendingClass)
                        .findFirst().orElse(new PendingGroup(stream, pendingClass, 0, nowMs));
                metrics.pending(stream, pendingClass, group.rows(), Math.max(0, nowMs - group.oldestCreatedMs()) / 1000.0);
            }
        }
        if (pendingAgeFreshness != null) {
            pendingAgeFreshness.refreshed();
        }
    }
}
