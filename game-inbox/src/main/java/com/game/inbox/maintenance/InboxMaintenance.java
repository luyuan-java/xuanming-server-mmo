package com.game.inbox.maintenance;

import com.game.common.inbox.InboxShards;
import com.game.common.release.ReleaseTrack;
import com.game.common.workshard.LoopLiveness;
import com.game.common.workshard.WorkShard;
import com.game.discovery.workshard.GaugeFreshness;
import com.game.discovery.workshard.LoopLivenessMeters;
import com.game.inbox.metrics.InboxMetrics;
import com.game.inbox.metrics.InboxMetrics.ScanGauges;
import com.game.inbox.metrics.InboxMetrics.TableUsage;
import com.game.inbox.notify.NotifyResult;
import com.game.inbox.store.CapacityBudget;
import com.game.inbox.store.InboxGiftStore;
import com.game.inbox.store.InboxMaintenanceStore;
import com.game.inbox.store.InboxMaintenanceStore.NotifyDue;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.stream.IntStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * 后台循环（mmorpg {@code loops.go}；设计 §6.3、§9.1、§9.4、§10）。提醒补发、赠礼退款与撤回、扫描型 gauge、容量巡检<b>只在领导者上跑</b>
 * （领导锁见 {@link LeaderLease}）；终态载荷置空挂了成员表时按 64 片分给各副本：
 * <ul>
 *   <li>补发的每一步都是 next_seq CAS，重叠执行最多多发一次提醒；</li>
 *   <li>赠礼退款与撤回按礼单号幂等入箱、落定带签发时刻条件，换届前后两个副本重叠执行也只退一次、只撤一次；</li>
 *   <li>终态行永久留作收据，过了保留期只置空载荷；</li>
 *   <li>扫描型 gauge 只由领导者产出，卸任时归零（避免 max() 聚合里留着卸任副本的旧值）。</li>
 * </ul>
 * 每条循环都登记活性，停住了由通用规则 GameLoopStalled 报；没有领导者或一直扫不成时，由 GameGaugeReadingStale 报读数停更。
 *
 * <p>存档回退不在这里扫：玩家换归属后头一次拉取时当场核对（{@code InboxStore.fetch} 的 CursorBehind），一眼就看得出来，还跟着副本数一起扩。
 *
 * <p>每一轮的预算是 min(间隔, 2 分钟)；易主 / 关停时立即停下。有效期判法同 {@code WorldLeaderLock}：持有中，且距最近一次成功竞选 / 续期不足 TTL 的 2/3
 * （单调时钟，取命令发出前的读数）。关停顺序：停续期 → 卸任（读数归零）→ 停各循环并有界等待 → 放锁，之后才由 Spring 关连接池。
 */
public final class InboxMaintenance implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(InboxMaintenance.class);

    /** 补发每个分片每轮最多 100 条。 */
    static final int NOTIFY_PER_SHARD_LIMIT = 100;
    /** 补发只扫 notify_due_ms ≤ now − 5s 的行，不与请求内那次提醒抢。 */
    static final Duration NOTIFY_GRACE = Duration.ofSeconds(5);
    /** 提醒积压超过 5 分钟计入 notify.backlog。 */
    static final Duration NOTIFY_OVERDUE = Duration.ofMinutes(5);
    /** 最后一次投递早于 now − 24h 的已投递未确认行算陈旧，只进 delivered.unacked.stale（评审 M4）。 */
    static final Duration DELIVERED_STALE_AFTER = Duration.ofHours(24);
    /** 单轮的整体上限。 */
    static final Duration ROUND_BUDGET_CAP = Duration.ofMinutes(2);
    /** 终态行按 updated_ms 单调越过保留期，10 分钟一轮跟得上。 */
    static final Duration PAYLOAD_CLEAR_INTERVAL = Duration.ofMinutes(10);
    /** 载荷置空在分片归属里的名字；{@code deploy/k8s/player-inbox-alerts.yaml} 按它取「有没有人负责」。 */
    public static final String PAYLOAD_CLEAR_SHARD_KIND = "inbox_payload_clear";
    /** 一条置空语句只碰 updated_ms 落在一天之内的行，扫描量只看一天的终结量，与历史总长无关。 */
    static final Duration PAYLOAD_CLEAR_WINDOW = Duration.ofHours(24);
    static final int PAYLOAD_CLEAR_BATCH = 500;
    /** 每片每轮的语句上限。进程刚起时游标从最早的终态行重走（已置空的行只读不改），不让一片占满一轮。 */
    static final int PAYLOAD_CLEAR_STATEMENTS_PER_SHARD = 100;
    /** 离轮次截止不足这么久就不再发新的置空语句：被截断的 UPDATE 结局未知。 */
    static final Duration PAYLOAD_CLEAR_ROOM = Duration.ofSeconds(30);
    /** 容量巡检的间隔；当选后等满一个间隔才跑第一次。 */
    static final Duration CAPACITY_INTERVAL = Duration.ofHours(1);

    /**
     * 循环参数（来自 {@code game.inbox.*}，已由配置校验）。赠礼退款与撤回的间隔同 notifyInterval。
     *
     * @param payloadRetention 终态行载荷保留多久；0 = 不置空
     */
    public record Settings(Duration notifyInterval, Duration gaugeInterval, Duration payloadRetention) {
    }

    private final LeaderLease lease;
    private final InboxMaintenanceStore store;
    private final InboxGiftStore gifts;
    private final InboxMetrics metrics;
    private final Settings settings;
    private final LongSupplier wallClockMs;
    private final LongSupplier nanoClock;

    private final Object lock = new Object();
    private volatile boolean running;
    private ScheduledExecutorService leaseThread;
    private ScheduledExecutorService rounds;
    /** 扫描型 gauge 单独一个线程：告警读数不排在业务轮次后面。 */
    private ScheduledExecutorService gauges;
    /** 任期内各条循环的停法，卸任时逐个调。 */
    private final List<Runnable> leaderLoopStops = new ArrayList<>();
    /** 扫描型 gauge 最近一次扫成的时刻。 */
    private GaugeFreshness scanGaugesFreshness;
    private volatile boolean held;
    private volatile long lastRenewedNanos;
    /** 64 片 HRW 分工成员表：终态载荷置空按片分给各 stable 副本。null = 本副本管全部分片。 */
    private volatile WorkShard.Membership workShard;
    /** 载荷置空循环的活性：每轮兜底，停摆时告警看得见。 */
    private final LoopLiveness payloadClearLiveness = new LoopLiveness("inbox", "terminal_payload_clear", PAYLOAD_CLEAR_INTERVAL);
    /**
     * 每一片清到了哪儿：游标之下（updated_ms &lt; 游标）的终态行载荷都已置空，0 = 还没定起点。一片改归别的副本后照留，再归回来接着清。
     * payloadStart 是下一轮起跑的位置，每轮前移一片，预算不够时各片轮流排头。都只由置空这一个循环读写。
     */
    private final long[] payloadCursor = new long[InboxShards.SHARD_COUNT];
    private int payloadStart;

    public InboxMaintenance(LeaderLease lease, InboxMaintenanceStore store, InboxGiftStore gifts, InboxMetrics metrics, Settings settings,
                            LongSupplier wallClockMs, LongSupplier nanoClock) {
        this.lease = Objects.requireNonNull(lease, "lease");
        this.store = Objects.requireNonNull(store, "store");
        this.gifts = Objects.requireNonNull(gifts, "gifts");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.wallClockMs = Objects.requireNonNull(wallClockMs, "wallClockMs");
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
    }

    /** 挂载 64 片 HRW 成员表（终态载荷置空按片分给 stable 副本，canary / 未就绪跳过；其余维护任务仍由领导者独占）。 */
    public InboxMaintenance withWorkShard(WorkShard.Membership membership) {
        this.workShard = membership;
        return this;
    }

    @Override
    public void start() {
        synchronized (lock) {
            if (running || !ReleaseTrack.fromEnv().runsGlobalBackgroundWork()) { // 金丝雀副本不做全服的后台工作，也不登记停摆
                return;
            }
            running = true;
            MeterRegistry registry = metrics.registry();
            // 没当选也登记：没有领导者时这些读数没人算，也要报。容得下连着四轮没扫成，每轮按间隔加最长的一轮算
            scanGaugesFreshness = GaugeFreshness.expect(registry, "inbox.scan_gauges",
                    settings.gaugeInterval().plus(roundBudget(settings.gaugeInterval())).multipliedBy(5));
            leaseThread = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("inbox-leader").daemon(true).factory());
            // 五条循环各自最多占一条：提醒补发、赠礼退款、赠礼撤回、载荷置空、容量巡检
            rounds = Executors.newScheduledThreadPool(5, Thread.ofPlatform().name("inbox-maintenance-", 0).daemon(true).factory());
            gauges = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("inbox-gauge").daemon(true).factory());
            long renewMs = Math.max(1, lease.ttl().toMillis() / 3);
            leaseThread.scheduleWithFixedDelay(this::leaseTick, 0, renewMs, TimeUnit.MILLISECONDS);
            if (!settings.payloadRetention().isZero()) {
                LoopLivenessMeters.bind(registry, payloadClearLiveness);
                LoopLivenessMeters.bindOwnedShards(registry, "inbox", PAYLOAD_CLEAR_SHARD_KIND, () -> payloadClearShards().length);
                rounds.scheduleWithFixedDelay(this::payloadClearTick, PAYLOAD_CLEAR_INTERVAL.toMillis(), PAYLOAD_CLEAR_INTERVAL.toMillis(),
                        TimeUnit.MILLISECONDS);
            }
        }
    }

    @Override
    public void stop() {
        ScheduledExecutorService leaseExec;
        ScheduledExecutorService roundExec;
        ScheduledExecutorService gaugeExec;
        synchronized (lock) {
            if (!running) {
                return;
            }
            running = false;
            leaseExec = leaseThread;
            roundExec = rounds;
            gaugeExec = gauges;
        }
        payloadClearLiveness.close();
        shutdown(leaseExec, "leader lease renewal");
        deposed("shutdown");
        shutdown(roundExec, "maintenance loops");
        shutdown(gaugeExec, "scan gauges");
        try {
            lease.release();
        } catch (RuntimeException e) {
            log.warn("[PlayerInbox] releasing the leader lease failed, it expires by itself after its TTL: {}", e.toString());
        }
    }

    @Override
    public boolean isRunning() {
        synchronized (lock) {
            return running;
        }
    }

    /** 关停排在 Dubbo 与 Web 之后、连接池之前（数据源 bean 在 Lifecycle 之后才销毁）。 */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 1000;
    }

    /** 本副本此刻是不是有效的领导者。 */
    public boolean leading() {
        return held && nanoClock.getAsLong() - lastRenewedNanos < lease.ttl().toNanos() / 3 * 2;
    }

    private static void shutdown(ExecutorService executor, String what) {
        if (executor == null) {
            return;
        }
        executor.shutdownNow();
        try {
            if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                log.warn("[PlayerInbox] {} did not stop within 10 s", what);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ================================================================ 领导权

    void leaseTick() {
        long sentAt = nanoClock.getAsLong();
        boolean ok;
        try {
            ok = lease.acquireOrRenew();
        } catch (RuntimeException e) {
            log.warn("[PlayerInbox] acquiring or renewing the leader lease failed: {}", e.toString());
            if (held && !leading()) {
                deposed("renewals kept failing past the lease validity");
            }
            return;
        }
        if (ok) {
            lastRenewedNanos = sentAt;
            if (!held) {
                held = true;
                elected();
            }
        } else if (held) {
            deposed("another replica holds the lease");
        }
    }

    private void elected() {
        synchronized (lock) {
            if (!running) {
                return;
            }
            log.info("[PlayerInbox] maintenance leader acquired: notify resend, gift refund and revoke relays, scan gauges and the table"
                    + " capacity check run on this replica");
            every("notify_resend", rounds, settings.notifyInterval(), this::notifyRound);
            every("gift_refund_relay", rounds, settings.notifyInterval(),
                    round -> giftRound(round, "refund", gifts::dueRefunds, gifts::relayRefund));
            every("gift_revoke_relay", rounds, settings.notifyInterval(),
                    round -> giftRound(round, "revoke", gifts::dueRevokes, gifts::relayRevoke));
            every("gauges", gauges, settings.gaugeInterval(), this::gaugeRound);
            every("table_capacity", rounds, CAPACITY_INTERVAL, round -> capacityRound());
        }
    }

    private void deposed(String why) {
        boolean was;
        synchronized (lock) {
            was = held;
            held = false;
            leaderLoopStops.forEach(Runnable::run);
            leaderLoopStops.clear();
            metrics.resetLeaderGauges();
        }
        if (was) {
            log.info("[PlayerInbox] maintenance leadership released, loops stopped: {}", why);
        }
    }

    /** 本轮的控制：领导权丢失、关停、本轮预算用完都停。 */
    final class Round {
        private final long deadlineNanos;
        private final boolean requireLeader;

        Round(Duration interval) {
            this(interval, true);
        }

        Round(Duration interval, boolean requireLeader) {
            deadlineNanos = nanoClock.getAsLong() + roundBudget(interval).toNanos();
            this.requireLeader = requireLeader;
        }

        boolean stop() {
            return (requireLeader && !leading()) || !running || nanoClock.getAsLong() - deadlineNanos >= 0
                    || Thread.currentThread().isInterrupted();
        }

        /** 还够发下一条置空语句。 */
        boolean hasRoom() {
            return !stop() && deadlineNanos - nanoClock.getAsLong() >= PAYLOAD_CLEAR_ROOM.toNanos();
        }
    }

    private static Duration roundBudget(Duration interval) {
        return interval.compareTo(ROUND_BUDGET_CAP) < 0 ? interval : ROUND_BUDGET_CAP;
    }

    private interface RoundBody {
        void run(Round round) throws SQLException;
    }

    /** 等满一个间隔再跑第一轮，之后按间隔跑，到卸任为止；一轮出错只丢这一轮。 */
    private void every(String loop, ScheduledExecutorService executor, Duration interval, RoundBody body) {
        LoopLiveness liveness = LoopLivenessMeters.bind(metrics.registry(), new LoopLiveness("inbox", loop, interval));
        ScheduledFuture<?> schedule = executor.scheduleAtFixedRate(() -> liveness.runGuarded(() -> {
            if (!leading()) {
                return;
            }
            try {
                body.run(new Round(interval));
            } catch (SQLException e) {
                log.error("[PlayerInbox] maintenance round failed loop={}, the next round runs as usual", loop, e);
            }
        }), interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
        leaderLoopStops.add(() -> {
            schedule.cancel(false);
            liveness.close();
        });
    }

    // ================================================================ 各轮

    void notifyRound(Round round) {
        long now = wallClockMs.getAsLong();
        long grace = NOTIFY_GRACE.toMillis();
        if (now <= grace) {
            return;
        }
        for (int shard = 0; shard < InboxShards.SHARD_COUNT; shard++) {
            if (round.stop()) {
                return;
            }
            List<NotifyDue> due;
            try {
                due = store.dueNotifications(shard, now - grace, NOTIFY_PER_SHARD_LIMIT);
            } catch (SQLException e) {
                log.error("[PlayerInbox] notify resend scan failed shard={}: {}", shard, e.toString());
                continue;
            }
            for (NotifyDue d : due) {
                if (round.stop()) {
                    return;
                }
                NotifyResult result = store.resendNotify(d);
                log.debug("[PlayerInbox] notify resent player={} result={}", Long.toUnsignedString(d.playerId()), result.label());
            }
        }
    }

    private interface DueRows<T> {
        List<T> read(int shard, long nowMs) throws SQLException;
    }

    /** 赠礼退款 / 撤回的一轮：按片取到期行，逐行投递；每行的结局由投递自己落定，投不进的已推迟，不会占着队头。 */
    private <T> void giftRound(Round round, String what, DueRows<T> due, java.util.function.Consumer<T> relay) {
        long now = wallClockMs.getAsLong();
        for (int shard = 0; shard < InboxShards.SHARD_COUNT && !round.stop(); shard++) {
            List<T> rows;
            try {
                rows = due.read(shard, now);
            } catch (SQLException e) {
                log.error("[PlayerInbox] gift {} scan failed shard={}: {}", what, shard, e.toString());
                continue;
            }
            for (T row : rows) {
                if (round.stop()) {
                    return;
                }
                relay.accept(row);
            }
        }
    }

    void gaugeRound(Round round) throws SQLException {
        long now = wallClockMs.getAsLong();
        long overdue = NOTIFY_OVERDUE.toMillis();
        if (now <= overdue) {
            return;
        }
        long stale = DELIVERED_STALE_AFTER.toMillis();
        ScanGauges gauges = store.scanGauges(now, now - overdue, now > stale ? now - stale : 0, round::stop);
        synchronized (lock) { // 与卸任归零互斥：归零之后不能再写回旧读数
            if (leading()) {
                metrics.setScanGauges(gauges);
                scanGaugesFreshness.refreshed();
            }
        }
    }

    /** 看一眼收件箱几张表有没有超出容量预算：只读库里的统计信息、只报告，不扫业务表、不删数据。 */
    void capacityRound() throws SQLException {
        List<TableUsage> tables = store.tableUsage();
        synchronized (lock) {
            if (!leading()) {
                return;
            }
            metrics.setTableUsage(tables);
        }
        for (TableUsage usage : tables) {
            for (CapacityBudget.Overrun overrun : CapacityBudget.overruns(usage)) {
                metrics.tableOverBudget(usage.table(), overrun.kind());
                log.error("[PlayerInbox] db_capacity_budget_exceeded table={} kind={} actual={} budget={}: nothing is deleted automatically,"
                        + " plan archiving or raise the budget", usage.table(), overrun.kind(), overrun.actual(), overrun.budget());
            }
        }
    }

    // ================================================================ 终态载荷置空

    private void payloadClearTick() {
        payloadClearLiveness.runGuarded(() -> payloadClearRound(new Round(PAYLOAD_CLEAR_INTERVAL, false)));
    }

    /**
     * 本副本此刻负责置空的分片：没挂成员表就是全部；成员表未就绪、本副本没注册（canary）、没在运行时一片也没有。循环与「有没有人负责」的读数
     * 都按它算，读数说有人管就真有人清。
     */
    public int[] payloadClearShards() {
        var membership = this.workShard;
        if (!running || membership != null && (!membership.hasActiveMembers() || !membership.isSelfRegistered())) {
            return new int[0];
        }
        return IntStream.range(0, InboxShards.SHARD_COUNT)
                .filter(shard -> membership == null || membership.owns(WorkShard.shardKey(PAYLOAD_CLEAR_SHARD_KIND, shard))).toArray();
    }

    /** 把本副本负责的各分片里终结满保留期的终态行载荷置空。 */
    void payloadClearRound(Round round) {
        int[] owned = payloadClearShards();
        long cutoff = wallClockMs.getAsLong() - settings.payloadRetention().toMillis();
        if (owned.length == 0 || cutoff <= 0) {
            return;
        }
        int start = payloadStart % owned.length;
        payloadStart = start + 1;
        for (int i = 0; i < owned.length && round.hasRoom(); i++) {
            int shard = owned[(start + i) % owned.length];
            try {
                clearShardPayloads(shard, cutoff, round);
            } catch (SQLException e) {
                log.error("[PlayerInbox] terminal payload clear stopped at shard={}, the next round resumes from here: {}", shard, e.toString());
                return;
            }
        }
    }

    /** 从游标起一窗一窗清到截止点；一窗改满一批就原窗再来，没改满才前移游标。 */
    private void clearShardPayloads(int shard, long cutoff, Round round) throws SQLException {
        if (payloadCursor[shard] == 0) {
            payloadCursor[shard] = store.oldestTerminalMs(shard); // 仍是 0 = 这片还没有终态行，下一轮再定
        }
        for (int n = 0; payloadCursor[shard] != 0 && payloadCursor[shard] < cutoff && n < PAYLOAD_CLEAR_STATEMENTS_PER_SHARD && round.hasRoom(); n++) {
            long to = Math.min(payloadCursor[shard] + PAYLOAD_CLEAR_WINDOW.toMillis(), cutoff);
            int cleared = store.clearTerminalPayloads(shard, payloadCursor[shard], to, PAYLOAD_CLEAR_BATCH);
            metrics.payloadsCleared(cleared);
            if (cleared < PAYLOAD_CLEAR_BATCH) {
                payloadCursor[shard] = to;
            }
        }
    }
}
