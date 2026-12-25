package com.game.match.spectate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/** 副本内短缓存：观战交流、喝彩、赛事页面的读量全靠它挡。 */
class ShortCacheTest {

    private final AtomicLong now = new AtomicLong();
    private final AtomicInteger fetches = new AtomicInteger();
    private final ShortCache<String, Integer> cache = new ShortCache<>(2_000, 2, now::get);

    private int read(String key) throws ExecutionException {
        return cache.get(key, fetches::incrementAndGet);
    }

    @Test
    void 一个周期内只回源一次_满一个周期才再读_各键互不影响() throws Exception {
        assertThat(read("a")).isEqualTo(1);
        now.set(1_999);
        assertThat(read("a")).isEqualTo(1);
        assertThat(read("b")).isEqualTo(2);
        now.set(2_000);
        assertThat(read("a")).isEqualTo(3);
        assertThat(read("b")).isEqualTo(2);
    }

    @Test
    void 回源失败带着原因抛出_不缓存() throws Exception {
        IOException down = new IOException("backend is down");
        assertThatThrownBy(() -> cache.get("a", () -> {
            throw down;
        })).isInstanceOf(ExecutionException.class).hasCause(down);
        assertThat(read("a")).isEqualTo(1);
    }

    @Test
    void 同时来的请求等同一次回源() throws Exception {
        CountDownLatch fetching = new CountDownLatch(1);
        CountDownLatch answer = new CountDownLatch(1);
        List<Future<Integer>> readers = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 20; i++) {
                readers.add(pool.submit(() -> cache.get("a", () -> {
                    fetching.countDown();
                    answer.await(10, TimeUnit.SECONDS);
                    return fetches.incrementAndGet();
                })));
            }
            assertThat(fetching.await(10, TimeUnit.SECONDS)).isTrue();
            answer.countDown();
        }
        for (Future<Integer> reader : readers) {
            assertThat(reader.get()).isEqualTo(1);
        }
        assertThat(fetches).hasValue(1);
    }

    @Test
    void 键太多时清掉过期的_没过期的留着() throws Exception {
        read("old");
        now.set(1_000);
        read("fresh");
        now.set(2_500);
        read("new");
        Map<?, ?> slots = (Map<?, ?>) ReflectionTestUtils.getField(cache, "slots");
        assertThat(slots.keySet()).isEqualTo(Set.of("fresh", "new"));
    }
}
