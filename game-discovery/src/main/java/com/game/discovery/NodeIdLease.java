package com.game.discovery;

import com.game.common.killswitch.KillSwitch;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 节点号租约：在 {@code [minId, maxId]} 里占一个空闲号（Redis {@code SET NX PX}），定时续期。
 *
 * <p>节点号用于雪花 worker 与 gate 的 session 高位，所以同一 (节点类型, zone) 内同一时刻只能有一个持有者：
 * <ul>
 *   <li>续期是「值仍是本实例才续」的原子 Lua，不会续到别人的号上；每 TTL/3 续一次；</li>
 *   <li>普通租约连续失败超过一个 TTL 或发现号被占用时回调 {@code onLost}；可恢复租约在网络未知时挂起，
 *       同号重获必须产生新代次，只有确认被其他实例占用才永久失效。挂起时也不得发号 / 接客；</li>
 *   <li>{@link #close()} 只删除仍属于本实例的键。</li>
 * </ul>
 *
 * <p><b>{@link #isValid()} 的界</b>：未丢失，且距最近一次<b>成功</b>占号 / 续期不足 TTL 的 2/3（单调时钟）。
 * 这个时刻取的是<b>发出</b>命令之前的本地时间，Redis 执行 {@code SET NX PX} / {@code PEXPIRE} 只会更晚，
 * 所以键在 Redis 里至少存活到「该时刻 + TTL」；本地在「该时刻 + 2/3 TTL」就判无效，留出 1/3 TTL
 * （TTL 15s 时为 5s）的余量，吸收「判定有效之后、真正用号之前」的停顿（GC、调度）与两端时钟速率偏差。
 * 结论：只要 {@code isValid()} 为真时立即用号，用号时刻这个号一定还在本实例名下，别的实例拿不到它。
 * 反过来，Redis 抖动超过 2/3 TTL 时 {@code isValid()} 会先于 {@code onLost} 变假，调用方应把它当作「暂停发号」，
 * 续期恢复后自动变回真。
 *
 * 线程模型：续期在调用方给的调度线程上跑；{@link #nodeId()}、{@link #isLost()}、{@link #isValid()} 可从任意线程读。
 */
public final class NodeIdLease implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(NodeIdLease.class);

    private static final String RENEW_LUA =
            "local owner = redis.call('get', KEYS[1]); "
            + "if owner == ARGV[1] then return redis.call('pexpire', KEYS[1], ARGV[2]) "
            + "elseif not owner then return 0 else return -1 end";
    private static final String RELEASE_LUA =
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end";

    private final RedissonClient redis;
    private final String key;
    private final int nodeId;
    private volatile long leaseEpoch;
    private final String epochKey;
    private final String instanceId;
    private final Duration ttl;
    private final long validityNanos;
    private final long validityMillis;
    private static final long MAX_WALL_BACKWARD_MS = 1_000L;
    private final Runnable onLost;
    private final RecoveryListener recovery;
    private final LongSupplier nanoClock;
    private final LongSupplier wallClockMs;
    private final ScheduledFuture<?> renewTask;
    private final AtomicBoolean lost = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile boolean suspended;
    private volatile boolean epochRequired;
    /** 最近一次成功占号 / 续期的命令<b>发出前</b>的单调时钟读数。 */
    private volatile long lastRenewedNanos;
    /** 最近一次成功占号 / 续期的命令发出前的墙钟毫秒读数（防御虚拟机暂停或单调钟漂移）。 */
    private volatile long lastRenewedWallMs;

    private NodeIdLease(RedissonClient redis, String key, String epochKey, int nodeId, long leaseEpoch, String instanceId, Duration ttl,
                        Runnable onLost, RecoveryListener recovery, ScheduledExecutorService scheduler,
                        LongSupplier nanoClock, LongSupplier wallClockMs, long acquiredAtNanos, long acquiredAtWallMs) {
        this.redis = redis;
        this.key = key;
        this.nodeId = nodeId;
        this.leaseEpoch = leaseEpoch;
        this.epochKey = epochKey;
        this.instanceId = instanceId;
        this.ttl = ttl;
        this.validityNanos = ttl.toNanos() / 3 * 2;
        this.validityMillis = Math.max(1L, ttl.toMillis() / 3 * 2);
        this.onLost = onLost;
        this.recovery = recovery;
        this.nanoClock = nanoClock;
        this.wallClockMs = wallClockMs;
        this.lastRenewedNanos = acquiredAtNanos;
        this.lastRenewedWallMs = acquiredAtWallMs;
        long periodMs = Math.max(1, ttl.toMillis() / 3);
        this.renewTask = scheduler.scheduleAtFixedRate(this::renew, periodMs, periodMs, TimeUnit.MILLISECONDS);
    }

    /** 可恢复身份的生命周期。回调在续期线程执行，不得阻塞等待自身调度器。只拿号当雪花 worker 的进程只需要 {@link #onTaken}。 */
    @FunctionalInterface
    public interface RecoveryListener {
        default void onSuspended() { }
        default void onResumed() { }
        default void onRegained(long leaseEpoch) { }
        void onTaken();
    }

    /**
     * Redis 中断之后要接着用原号的进程使用（要保留节点身份的 scene，以及只拿它当雪花 worker 的各服务）：键空闲时复占，网络未知时挂起，
     * 发现其他持有者才永久失效。
     */
    public static NodeIdLease acquireRecoverable(RedissonClient redis, RedisKeys keys, ScheduledExecutorService scheduler,
            String nodeType, int zoneId, int minId, int maxId, String instanceId, Duration ttl, RecoveryListener listener) {
        Objects.requireNonNull(listener, "listener");
        return acquire(redis, keys, scheduler, nodeType, zoneId, minId, maxId, instanceId, ttl,
                listener::onTaken, listener, System::nanoTime, System::currentTimeMillis);
    }

    static NodeIdLease acquireRecoverable(RedissonClient redis, RedisKeys keys, ScheduledExecutorService scheduler,
            String nodeType, int zoneId, int minId, int maxId, String instanceId, Duration ttl, RecoveryListener listener,
            LongSupplier nanoClock) {
        Objects.requireNonNull(listener, "listener");
        return acquire(redis, keys, scheduler, nodeType, zoneId, minId, maxId, instanceId, ttl,
                listener::onTaken, listener, nanoClock, () -> nanoClock.getAsLong() / 1_000_000L);
    }

    /**
     * 占号。号段内全部被占用时抛 {@link IllegalStateException}。
     *
     * @param onLost 租约丢失回调（在调度线程上调用，只调一次）
     */
    public static NodeIdLease acquire(RedissonClient redis, RedisKeys keys, ScheduledExecutorService scheduler, String nodeType,
                                      int zoneId, int minId, int maxId, String instanceId, Duration ttl, Runnable onLost) {
        return acquire(redis, keys, scheduler, nodeType, zoneId, minId, maxId, instanceId, ttl, onLost, null,
                System::nanoTime, System::currentTimeMillis);
    }

    /** 同上，单调时钟可注入（测试用）。 */
    static NodeIdLease acquire(RedissonClient redis, RedisKeys keys, ScheduledExecutorService scheduler, String nodeType, int zoneId,
                               int minId, int maxId, String instanceId, Duration ttl, Runnable onLost,
                               LongSupplier nanoClock) {
        return acquire(redis, keys, scheduler, nodeType, zoneId, minId, maxId, instanceId, ttl, onLost, null, nanoClock,
                () -> nanoClock.getAsLong() / 1_000_000L);
    }

    /** 同上，单调时钟与墙钟均可注入（测试验证双钟过期/回拨判定）。 */
    static NodeIdLease acquire(RedissonClient redis, RedisKeys keys, ScheduledExecutorService scheduler, String nodeType, int zoneId,
                               int minId, int maxId, String instanceId, Duration ttl, Runnable onLost,
                               LongSupplier nanoClock, LongSupplier wallClockMs) {
        return acquire(redis, keys, scheduler, nodeType, zoneId, minId, maxId, instanceId, ttl, onLost, null, nanoClock, wallClockMs);
    }

    private static NodeIdLease acquire(RedissonClient redis, RedisKeys keys, ScheduledExecutorService scheduler, String nodeType,
            int zoneId, int minId, int maxId, String instanceId, Duration ttl, Runnable onLost,
            RecoveryListener recovery, LongSupplier nanoClock, LongSupplier wallClockMs) {
        for (int id = minId; id <= maxId; id++) {
            String key = keys.nodeId(nodeType, zoneId, id);
            long sentAt = nanoClock.getAsLong();
            long sentWall = wallClockMs.getAsLong();
            boolean taken = redis.<String>getBucket(key, StringCodec.INSTANCE).setIfAbsent(instanceId, ttl);
            if (taken) {
                long epoch = nextLeaseEpoch(redis, key, instanceId, keys.nodeIdEpoch(nodeType, zoneId, id));
                log.info("节点号租约已获取 type={} zone={} nodeId={} leaseEpoch={} instance={}",
                        nodeType, zoneId, id, epoch, instanceId);
                // 运维按租约 / 目录里的这个 UUID 写单实例热关停规则
                KillSwitch.registerProcessInstance(instanceId);
                return new NodeIdLease(redis, key, keys.nodeIdEpoch(nodeType, zoneId, id), id, epoch, instanceId, ttl,
                        onLost, recovery, scheduler, nanoClock, wallClockMs, sentAt, sentWall);
            }
        }
        throw new IllegalStateException("节点号已占满 type=" + nodeType + " zone=" + zoneId + " 区间=[" + minId + "," + maxId + "]");
    }

    /**
     * 占号成功后领一个防护代次（INCR，永不回退）。领不到就放弃这个号（删掉仍属于本实例的租约键）并失败：
     * 没有代次的持有者无法向下游证明自己比旧持有者新。
     */
    private static long nextLeaseEpoch(RedissonClient redis, String key, String instanceId, String epochKey) {
        try {
            return redis.getAtomicLong(epochKey).incrementAndGet();
        } catch (RuntimeException e) {
            try {
                redis.getScript(StringCodec.INSTANCE).eval(RScript.Mode.READ_WRITE, RELEASE_LUA,
                        RScript.ReturnType.INTEGER, List.of(key), instanceId);
            } catch (RuntimeException releaseError) {
                e.addSuppressed(releaseError);
            }
            throw new IllegalStateException("领取节点号防护代次失败 key=" + epochKey, e);
        }
    }

    public int nodeId() {
        return nodeId;
    }

    /**
     * 本次占号的防护代次（fencing token）：同一 (类型, zone, 节点号) 每被占一次严格加一。
     * 下游（如 scene 接受 gate 链路）据此拒绝代次更小的旧持有者。
     */
    public long leaseEpoch() {
        return leaseEpoch;
    }

    public boolean isLost() {
        return lost.get();
    }

    /**
     * 现在能否用这个号发号 / 接客：未丢失，且距最近一次成功续期不足 TTL 的 2/3（界的推导见类注释）。
     * 为假时调用方必须拒绝用号（fail-closed）；续期恢复后会重新为真，除非已丢失。
     */
    public boolean isValid() {
        long monoElapsed = nanoClock.getAsLong() - lastRenewedNanos;
        long wallElapsed = wallClockMs.getAsLong() - lastRenewedWallMs;
        return !closed.get() && !lost.get() && !suspended && !epochRequired
                && monoElapsed >= 0 && monoElapsed < validityNanos
                && wallElapsed >= -MAX_WALL_BACKWARD_MS && wallElapsed < validityMillis;
    }

    public boolean isSuspended() { return suspended; }

    /** 续期一次（调度线程上周期执行；包内可见供测试直接驱动）。 */
    synchronized void renew() {
        if (closed.get() || lost.get()) {
            return;
        }
        long sentAt = nanoClock.getAsLong();
        long sentWall = wallClockMs.getAsLong();
        try {
            Long renewed = renewOwned();
            if (renewed != null && renewed == 1L) {
                if (epochRequired) {
                    confirmNewEpoch(sentAt, sentWall);
                    return;
                }
                lastRenewedNanos = sentAt;
                lastRenewedWallMs = sentWall;
                if (suspended) {
                    suspended = false;
                    notifyListener(recovery::onResumed);
                }
                return;
            }
            if (recovery != null && renewed != null && renewed == 0L) {
                reacquire(sentAt, sentWall);
                return;
            }
            markLost("号已不属于本实例");
        } catch (RuntimeException e) {
            // Redis 暂时不可达：还在 TTL 内就等下一轮（期间 isValid 可能已为假），超过 TTL 视为丢失。
            if (recovery != null && nanoClock.getAsLong() - lastRenewedNanos >= ttl.toNanos()) {
                suspend("续期结果未知: " + e);
            } else if (nanoClock.getAsLong() - lastRenewedNanos > ttl.toNanos()) {
                markLost("续期失败超过 TTL: " + e);
            } else {
                log.warn("节点号续期失败，下一轮重试 key={}", key, e);
            }
        }
    }

    private void reacquire(long sentAt, long sentWall) {
        // 先关闭本地发号门，INCR 或占号失败时绝不继续沿用旧防护代次。
        suspend("租约已过期，正在复占原号");
        epochRequired = true;
        boolean acquired = redis.<String>getBucket(key, StringCodec.INSTANCE).setIfAbsent(instanceId, ttl);
        if (!acquired) {
            // SET NX 的应答丢了时 Redisson 会重发，第二次回「已存在」而键里正是本实例的值：核对属主，别人持有才算被占
            Long owned = renewOwned();
            if (owned != null && owned == -1L) markLost("复占原号时发现其他持有者");
            if (owned == null || owned != 1L) return;
        }
        confirmNewEpoch(sentAt, sentWall);
    }

    /** 1 = 仍归本实例并已续期；0 = 键不在；-1 = 别的实例持有。 */
    private Long renewOwned() {
        return redis.getScript(StringCodec.INSTANCE).eval(RScript.Mode.READ_WRITE, RENEW_LUA,
                RScript.ReturnType.INTEGER, List.of(key), instanceId, Long.toString(ttl.toMillis()));
    }

    private void confirmNewEpoch(long sentAt, long sentWall) {
        long nextEpoch = nextLeaseEpoch(redis, key, instanceId, epochKey);
        // INCR 是另一个 Redis 键；其往返可能跨过 TTL，必须再次确认本实例仍持有原号。
        Long held = renewOwned();
        if (held == null || held != 1L) {
            if (held != null && held == -1L) markLost("领取新代次期间原号被占用");
            return;
        }
        leaseEpoch = nextEpoch;
        lastRenewedNanos = sentAt;
        lastRenewedWallMs = sentWall;
        epochRequired = false;
        suspended = false;
        log.warn("节点号原号复占成功 key={} leaseEpoch={}", key, nextEpoch);
        notifyListener(() -> recovery.onRegained(nextEpoch));
    }

    private void suspend(String reason) {
        if (!suspended) {
            suspended = true;
            log.warn("节点号身份挂起 key={} 原因={}", key, reason);
            notifyListener(recovery::onSuspended);
        }
    }

    private void notifyListener(Runnable callback) {
        try {
            callback.run();
        } catch (RuntimeException e) {
            log.error("节点号生命周期回调失败 key={}", key, e);
        }
    }

    private void markLost(String reason) {
        if (lost.compareAndSet(false, true)) {
            log.error("节点号租约丢失 key={} 原因={}", key, reason);
            renewTask.cancel(false);
            notifyListener(onLost);
        }
    }

    @Override
    public synchronized void close() {
        if (!closed.compareAndSet(false, true)) return;
        renewTask.cancel(false);
        if (lost.get()) {
            return;
        }
        try {
            redis.getScript(StringCodec.INSTANCE).eval(RScript.Mode.READ_WRITE, RELEASE_LUA,
                    RScript.ReturnType.INTEGER, List.of(key), instanceId);
        } catch (RuntimeException e) {
            log.warn("释放节点号失败（TTL 到期后自动回收） key={}", key, e);
        }
    }
}
