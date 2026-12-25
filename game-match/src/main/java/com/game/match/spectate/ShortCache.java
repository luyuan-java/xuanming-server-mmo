package com.game.match.spectate;

import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.function.LongSupplier;

/**
 * 进程内短缓存：一个键每个周期至多回源一次，同时来的请求等同一次回源、拿到同一个结果或同一个失败；失败不缓存。
 * 热门的一场或一页有几千人每两秒看一次，按键缓存之后每个副本的读量只跟键的个数走，与人数无关。
 *
 * <p>值由多个请求共用，只读，不许为 null。新旧从回源开始的那一刻算，读到的不会比一个周期更旧。线程安全；{@link #get} 会阻塞。
 */
public final class ShortCache<K, V> {

    private record Slot<V>(long startedMs, FutureTask<V> value) {

        boolean expired(long now, long ttlMs) {
            return value.isDone() && now - startedMs >= ttlMs;
        }
    }

    private final long ttlMs;
    private final int sweepAt;
    private final LongSupplier clockMs;
    private final ConcurrentHashMap<K, Slot<V>> slots = new ConcurrentHashMap<>();

    /** @param sweepAt 键数超过它时，下一次回源顺手清掉过期的，缓存不会只增不减 */
    public ShortCache(long ttlMs, int sweepAt, LongSupplier clockMs) {
        this.ttlMs = ttlMs;
        this.sweepAt = sweepAt;
        this.clockMs = clockMs;
    }

    /** @throws ExecutionException 回源失败，原因是 {@code fetch} 抛出的那个异常 */
    public V get(K key, Callable<V> fetch) throws ExecutionException {
        long now = clockMs.getAsLong();
        Slot<V> mine = new Slot<>(now, new FutureTask<>(fetch));
        Slot<V> slot = slots.compute(key, (k, old) -> old == null || old.expired(now, ttlMs) ? mine : old);
        if (slot == mine) {
            if (slots.size() > sweepAt) {
                slots.values().removeIf(s -> s.expired(now, ttlMs));
            }
            mine.value().run();
            if (mine.value().state() != Future.State.SUCCESS) {
                slots.remove(key, mine);
            }
        }
        try {
            return slot.value().get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ExecutionException("interrupted while waiting for a cache load", e);
        }
    }
}
