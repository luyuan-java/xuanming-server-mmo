package com.game.gateway.queue;

import com.game.discovery.RedisKeys;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 放行循环的线程与选主锁：单个调度线程每 {@code interval} 调一次 {@link QueueDispatcher#tick()}。选主锁是 Redisson 的
 * {@link RLock}（看门狗续期，进程死掉后约 30 s 过期，别的副本接手）；RLock 归属于拿锁的线程，所以拿锁 / 查锁 / 放锁全在这个线程上。
 * 关闭时先让在途的一轮收手，再在这个线程上放锁，最后停线程。
 */
public final class QueueDispatcherRunner implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(QueueDispatcherRunner.class);

    private final ScheduledExecutorService scheduler;
    private final QueueDispatcher dispatcher;

    /** 排队关闭时：不起线程、不碰锁。 */
    public static QueueDispatcherRunner idle() {
        return new QueueDispatcherRunner();
    }

    private QueueDispatcherRunner() {
        this.scheduler = null;
        this.dispatcher = null;
    }

    /**
     * @param redisKeys         本进程部署命名空间的键名（选主锁 {@code <ns>:login-queue-dispatcher}）
     * @param dispatcherFactory 用选主实现造出放行循环
     */
    public QueueDispatcherRunner(RedissonClient redis, RedisKeys redisKeys, Duration interval,
                                 Function<QueueDispatcher.Leadership, QueueDispatcher> dispatcherFactory) {
        RLock lock = redis.getLock(redisKeys.loginQueueDispatcherLock());
        this.dispatcher = dispatcherFactory.apply(new QueueDispatcher.Leadership() {
            @Override
            public boolean holdOrAcquire() {
                return lock.isHeldByCurrentThread() || lock.tryLock();
            }

            @Override
            public void release() {
                if (lock.isHeldByCurrentThread()) {
                    lock.unlock();
                }
            }
        });
        this.scheduler = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("gateway-queue-dispatcher").daemon(true).factory());
        scheduler.scheduleWithFixedDelay(dispatcher::tick, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** 本副本现在是不是放行者。 */
    public boolean isLeader() {
        return dispatcher != null && dispatcher.isLeader();
    }

    @Override
    public void close() {
        if (scheduler == null) {
            return;
        }
        dispatcher.quiesce();
        try {
            scheduler.submit(dispatcher::stop).get(3, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException e) {
            log.warn("queue dispatcher lock was not released on shutdown, it expires in about 30 s: {}", e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            scheduler.shutdownNow();
        }
    }
}
