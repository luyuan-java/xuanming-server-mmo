package com.game.trade.commerce;

import com.game.common.deadline.Deadline;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * 行情（盘口深度、成交参考价）的短缓存。同一个键同时只有一个请求去读库，其余的等它的结果；失败不缓存；键满了挤掉最久没用的。
 * 只给展示与估价用，撮合和扣款一律现读。
 */
final class QuoteCache<K, V> {

    @FunctionalInterface
    interface Loader<V> {
        V load() throws SQLException;
    }

    static final int MAX_KEYS = 1024;
    /** 一次读库至多这么久。不跟着发起它的那个请求提前取消：别人也在等这个结果。 */
    static final long LOAD_MS = 3_000;

    private static final class Slot<V> {
        final CompletableFuture<V> value = new CompletableFuture<>();
        volatile long expiresAtNanos;
    }

    private final long ttlNanos;
    private final LongSupplier nanos;
    private final Map<K, Slot<V>> slots = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<K, Slot<V>> eldest) {
            return size() > MAX_KEYS;
        }
    };

    QuoteCache(long ttlMs) {
        this(ttlMs, System::nanoTime);
    }

    QuoteCache(long ttlMs, LongSupplier nanos) {
        this.ttlNanos = TimeUnit.MILLISECONDS.toNanos(ttlMs);
        this.nanos = nanos;
    }

    /** 命中就回缓存，否则由当前线程读库；已经有人在读就等它，至多等到 deadline。 */
    V get(K key, Loader<V> loader, Deadline deadline) throws SQLException {
        Slot<V> slot;
        boolean mine = false;
        synchronized (slots) {
            slot = slots.get(key);
            if (slot == null || slot.value.isDone() && nanos.getAsLong() - slot.expiresAtNanos >= 0) {
                slot = new Slot<>();
                slots.put(key, slot);
                mine = true;
            }
        }
        if (mine)
            fill(key, slot, loader);
        try {
            return deadline.await(slot.value, "trade market quote");
        } catch (Deadline.DependencyException failure) {
            throw new SQLException("trade market quote unavailable", failure);
        }
    }

    private void fill(K key, Slot<V> slot, Loader<V> loader) {
        try {
            V loaded = Objects.requireNonNull(loader.load());
            slot.expiresAtNanos = nanos.getAsLong() + ttlNanos;
            slot.value.complete(loaded);
        } catch (SQLException | RuntimeException | Error failure) {
            synchronized (slots) {
                slots.remove(key, slot);
            }
            slot.value.completeExceptionally(failure);
        }
    }
}
