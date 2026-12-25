package com.game.discovery.asset;

import com.game.common.workshard.WorkShard;
import com.game.discovery.RedisKeys;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.IntPredicate;
import org.redisson.api.RShardedTopic;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 「玩家落地」唤醒的订阅端（mmorpg {@code go/shared/assetopwake}；landing-recovery-sync-digest.md §5.3），帮会与交易共用：scene 在玩家进场完成时往
 * {@link RedisKeys#assetOpWakeChannel} 的第 {@code player_id % 64} 片发他的无符号十进制编号，抢到跨副本去重键的那个副本立刻把这名玩家的
 * 未决资产指令走一遍，不必等退避或停放档。
 *
 * <p>唤醒<b>只是提示</b>：订阅断线、去重键写失败、名额已满一律直接丢，行照常按原退避重投，只慢不错。所以单条失败不重试。
 *
 * <p><b>线程</b>：一条维护线程每秒按 {@code owns} 对齐订阅（只订本副本负责的片，扇出不随副本数增长），订不上就下一秒再试，已订上的片断线后由
 * Redisson 自己重订。消息在 Redisson 的线程上回调，只解析与交接，不阻塞；去重与唤醒在自己的至多 {@code concurrency} 条线程上跑。线程安全。
 */
public final class AssetOpWakeSubscriber implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(AssetOpWakeSubscriber.class);

    /** 去重窗口，也是发布端同一玩家的合并窗口：同一次落地的重复发布落在一个窗口里，每个服务只有一个副本去查库。 */
    public static final Duration MERGE_WINDOW = Duration.ofSeconds(5);
    /** 重算「本副本负责哪些片」的间隔（只读内存里的成员表）。 */
    static final Duration RECONCILE_INTERVAL = Duration.ofSeconds(1);

    /** 一条唤醒的去向（指标 {@code wake_total{result}} 的标签全集）。 */
    public enum Result {
        RECEIVED, DROPPED, DEDUPED, ERROR, WOKE, NONE;

        public String label() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /** 唤醒的落点：处理这名玩家的未决行，返回处理了几行。阻塞。 */
    @FunctionalInterface
    public interface Waker {
        int wake(long playerId) throws Exception;
    }

    /** 指标出口，不得抛异常。 */
    public interface Observer {
        void wake(Result result);

        /** 本副本此刻订上的片数；各副本之和少于 64 = 有片没人订。 */
        void subscribedShards(int count);
    }

    private final RedissonClient redis;
    private final RedisKeys keys;
    private final String service;
    private final IntPredicate owns;
    private final Waker waker;
    private final Observer observer;
    private final ThreadPoolExecutor wakes;
    private final ScheduledExecutorService maintenance;
    /** 片号 → 监听编号；null = 没订。只由维护线程读写，关停在它停下之后。 */
    private final Integer[] listeners = new Integer[WorkShard.SHARDS];
    /** 只由维护线程读写：Redis 不可用时只在开始与恢复各记一次日志。 */
    private boolean failing;

    /**
     * @param service     进去重键的低基数常量（{@code guild} / {@code trade}）：两个服务各自都要处理这次落地，不能互相去重
     * @param owns        本副本负不负责第几片，与重投循环用同一张分工表
     * @param concurrency 本副本同时在跑的唤醒数上限，满了直接丢
     */
    public AssetOpWakeSubscriber(RedissonClient redis, RedisKeys keys, String service, IntPredicate owns, int concurrency,
                                 Waker waker, Observer observer) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.keys = Objects.requireNonNull(keys, "keys");
        this.service = Objects.requireNonNull(service, "service");
        this.owns = Objects.requireNonNull(owns, "owns");
        this.waker = Objects.requireNonNull(waker, "waker");
        this.observer = Objects.requireNonNull(observer, "observer");
        String name = service + "-asset-wake";
        // 不排队（SynchronousQueue）：唤醒越排越旧，不如退回原退避
        this.wakes = new ThreadPoolExecutor(concurrency, concurrency, 30, TimeUnit.SECONDS, new SynchronousQueue<>(),
                Thread.ofPlatform().name(name + "-", 0).daemon(true).factory());
        this.wakes.allowCoreThreadTimeOut(true);
        this.maintenance = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name(name + "-subscribe").daemon(true).factory());
    }

    /** 开始订阅。只调一次。 */
    public void start() {
        maintenance.scheduleWithFixedDelay(this::reconcile, 0, RECONCILE_INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** 让订阅与负责的片对齐：新负责的订上，不再负责的退订。Redis 出错就停在这一片，下一秒接着来。 */
    void reconcile() {
        try {
            for (int shard = 0; shard < listeners.length; shard++) {
                boolean wanted = owns.test(shard);
                if (wanted && listeners[shard] == null) {
                    listeners[shard] = topic(shard).addListener(String.class, (channel, payload) -> onMessage(payload));
                } else if (!wanted && listeners[shard] != null) {
                    topic(shard).removeListener(listeners[shard]);
                    listeners[shard] = null;
                }
            }
            if (failing) {
                failing = false;
                log.info("[AssetOpWake] wake shard subscription restored service={}", service);
            }
        } catch (RuntimeException e) {
            if (!failing) {
                failing = true;
                log.error("[AssetOpWake] wake shard subscription failed service={}; retrying every {} ms, rows fall back to backoff "
                        + "meanwhile: {}", service, RECONCILE_INTERVAL.toMillis(), e.toString());
            }
        }
        int subscribed = 0;
        for (Integer listener : listeners) {
            subscribed += listener == null ? 0 : 1;
        }
        observer.subscribedShards(subscribed);
    }

    private RShardedTopic topic(int shard) {
        return redis.getShardedTopic(keys.assetOpWakeChannel(shard), StringCodec.INSTANCE);
    }

    /** 在 Redisson 的线程上：不得阻塞。 */
    void onMessage(String payload) {
        observer.wake(Result.RECEIVED);
        long playerId;
        try {
            playerId = Long.parseUnsignedLong(payload);
        } catch (NumberFormatException e) {
            playerId = 0;
        }
        if (playerId == 0) {
            observer.wake(Result.ERROR);
            log.error("[AssetOpWake] dropped malformed wake message service={} length={}", service, payload.length());
            return;
        }
        long player = playerId;
        try {
            wakes.execute(() -> wake(player));
        } catch (RejectedExecutionException full) {
            // 去重键还没写，别的副本仍可以接下这一次
            observer.wake(Result.DROPPED);
        }
    }

    /** 抢去重键，抢到才唤醒。键写失败时不唤醒：不去重的话，每次落地每个副本都要查一次库。 */
    private void wake(long playerId) {
        try {
            if (!redis.<String>getBucket(keys.assetOpWakeDedup(service, playerId), StringCodec.INSTANCE).setIfAbsent("1", MERGE_WINDOW)) {
                observer.wake(Result.DEDUPED);
                return;
            }
            observer.wake(waker.wake(playerId) > 0 ? Result.WOKE : Result.NONE);
        } catch (Exception e) {
            observer.wake(Result.ERROR);
            log.error("[AssetOpWake] wake failed, rows fall back to backoff service={} player_id={}: {}", service,
                    Long.toUnsignedString(playerId), e.toString());
        }
    }

    /**
     * 停服的第一步：不再接新的唤醒，已接下的做完。先于让 {@link Waker} 停下调用：反过来的话，这个副本还会抢走去重键，却什么也不处理。幂等。
     */
    public void stopAccepting() {
        maintenance.shutdownNow();
        wakes.shutdown();
    }

    /** 退订，并等在途唤醒做完手上那一行。幂等。 */
    @Override
    public void close() {
        stopAccepting();
        try {
            if (maintenance.awaitTermination(5, TimeUnit.SECONDS)) {
                for (int shard = 0; shard < listeners.length; shard++) {
                    if (listeners[shard] != null) {
                        topic(shard).removeListenerAsync(listeners[shard]);
                        listeners[shard] = null;
                    }
                }
            }
            if (!wakes.awaitTermination(5, TimeUnit.SECONDS)) {
                wakes.shutdownNow();
            }
        } catch (InterruptedException e) {
            wakes.shutdownNow();
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            log.warn("[AssetOpWake] unsubscribe failed service={}: {}", service, e.toString());
        }
    }
}
