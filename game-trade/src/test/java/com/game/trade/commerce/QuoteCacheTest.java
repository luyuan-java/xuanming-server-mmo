package com.game.trade.commerce;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.common.deadline.Deadline;
import java.sql.SQLException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class QuoteCacheTest {

    private final AtomicLong nanos = new AtomicLong();
    private final AtomicInteger loads = new AtomicInteger();
    private final QuoteCache<Integer, Integer> cache = new QuoteCache<>(2_000, nanos::get);

    @Test
    void 有效期内只读一次库_到期重读() throws SQLException {
        assertThat(get(1)).isEqualTo(1);
        nanos.set(TimeUnit.MILLISECONDS.toNanos(1_999));
        assertThat(get(1)).isEqualTo(1);
        nanos.set(TimeUnit.MILLISECONDS.toNanos(2_000));
        assertThat(get(1)).isEqualTo(2);
    }

    @Test
    void 读库失败不缓存_下一次照常读() throws SQLException {
        assertThatThrownBy(() -> cache.get(1, () -> {
            throw new SQLException("db down");
        }, Deadline.after(1_000))).isInstanceOf(SQLException.class).hasRootCauseMessage("db down");
        assertThat(get(1)).isEqualTo(1);
    }

    @Test
    void 同一个键同时只有一个人读库_其余的等它_至多等到自己的截止() throws Exception {
        var loading = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = CompletableFuture.supplyAsync(() -> {
            try {
                return cache.get(1, () -> {
                    loading.countDown();
                    await(release);
                    return loads.incrementAndGet();
                }, Deadline.after(10_000));
            } catch (SQLException failure) {
                throw new IllegalStateException(failure);
            }
        });
        await(loading);
        assertThatThrownBy(() -> cache.get(1, loads::incrementAndGet, Deadline.after(50))).isInstanceOf(SQLException.class);
        release.countDown();
        assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(1);
        assertThat(get(1)).isEqualTo(1);
    }

    @Test
    void 键满了挤掉最久没用的() throws SQLException {
        for (int key = 0; key < QuoteCache.MAX_KEYS; key++) {
            get(key);
        }
        get(0);
        get(-1); // 挤掉 1
        int before = loads.get();
        get(0);
        assertThat(loads.get()).isEqualTo(before);
        get(1);
        assertThat(loads.get()).isEqualTo(before + 1);
    }

    private int get(int key) throws SQLException {
        return cache.get(key, loads::incrementAndGet, Deadline.after(1_000));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            throw new IllegalStateException(interrupted);
        }
    }
}
