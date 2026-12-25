package com.game.discovery.asset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.game.common.GameNamespace;
import com.game.discovery.RedisKeys;
import com.game.discovery.asset.AssetOpWakeSubscriber.Result;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RBucket;
import org.redisson.api.RShardedTopic;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.Codec;

/** 唤醒订阅端（照 mmorpg assetopwake/wake_test.go）：只订负责的片、坏负载丢弃、跨副本去重、满载即丢、单条失败不影响下一条。 */
class AssetOpWakeSubscriberTest {

    private static final RedisKeys KEYS = new RedisKeys(GameNamespace.of("game"));

    private final RedissonClient redis = mock(RedissonClient.class);
    private final Map<String, RShardedTopic> topics = new ConcurrentHashMap<>();
    private final Set<String> claimed = ConcurrentHashMap.newKeySet();
    private final BlockingQueue<Result> results = new LinkedBlockingQueue<>();
    private volatile Set<Integer> owned = Set.of(2, 63);
    private volatile int subscribed = -1;
    private volatile AssetOpWakeSubscriber.Waker waker = player -> 1;
    private AssetOpWakeSubscriber subscriber;

    @BeforeEach
    void setUp() {
        when(redis.getShardedTopic(anyString(), any(Codec.class))).thenAnswer(call -> topics.computeIfAbsent(call.getArgument(0), name -> {
            RShardedTopic topic = mock(RShardedTopic.class);
            when(topic.addListener(eq(String.class), any())).thenReturn(7);
            return topic;
        }));
        when(redis.<String>getBucket(anyString(), any(Codec.class))).thenAnswer(call -> {
            String key = call.getArgument(0);
            RBucket<String> bucket = mock();
            when(bucket.setIfAbsent("1", Duration.ofSeconds(5))).thenAnswer(ignored -> claimed.add(key));
            return bucket;
        });
        subscriber = new AssetOpWakeSubscriber(redis, KEYS, "guild", shard -> owned.contains(shard), 2, player -> waker.wake(player),
                new AssetOpWakeSubscriber.Observer() {
                    @Override
                    public void wake(Result result) {
                        results.add(result);
                    }

                    @Override
                    public void subscribedShards(int count) {
                        subscribed = count;
                    }
                });
    }

    @AfterEach
    void tearDown() {
        subscriber.close();
    }

    private Result next() throws InterruptedException {
        return results.poll(5, TimeUnit.SECONDS);
    }

    @Test
    void 只订本副本负责的片_换主后跟着换_不负责的退订() {
        subscriber.reconcile();
        assertThat(topics).containsOnlyKeys("game:assetop:wake:{aw:2}", "game:assetop:wake:{aw:63}");
        assertThat(subscribed).isEqualTo(2);

        owned = Set.of(2, 5);
        subscriber.reconcile();
        verify(topics.get("game:assetop:wake:{aw:63}")).removeListener(7);
        verify(topics.get("game:assetop:wake:{aw:2}"), never()).removeListener(anyInt());
        assertThat(topics).containsKey("game:assetop:wake:{aw:5}");
        assertThat(subscribed).isEqualTo(2);
    }

    @Test
    void 订不上不抛_下一轮接着订() {
        RShardedTopic broken = mock(RShardedTopic.class);
        when(broken.addListener(eq(String.class), any())).thenThrow(new IllegalStateException("redis down")).thenReturn(9);
        topics.put("game:assetop:wake:{aw:2}", broken);
        subscriber.reconcile();
        assertThat(subscribed).isZero();
        subscriber.reconcile();
        assertThat(subscribed).isEqualTo(2);
    }

    @Test
    void 坏负载丢弃_不碰去重键() throws Exception {
        for (String payload : List.of("", "0", "-3", " 5", "abc", "18446744073709551616")) {
            subscriber.onMessage(payload);
            assertThat(List.of(next(), next())).as(payload).containsExactly(Result.RECEIVED, Result.ERROR);
        }
        assertThat(claimed).isEmpty();
    }

    @Test
    void 按无符号编号唤醒_窗口内重复发布只有第一条生效() throws Exception {
        BlockingQueue<Long> woken = new LinkedBlockingQueue<>();
        waker = player -> {
            woken.add(player);
            return 0;
        };
        subscriber.onMessage("18446744073709551615");
        assertThat(List.of(next(), next())).containsExactly(Result.RECEIVED, Result.NONE);
        assertThat(woken.poll()).isEqualTo(-1L);
        assertThat(claimed).containsExactly("game:assetop:wake:guild:18446744073709551615");

        subscriber.onMessage("18446744073709551615");
        assertThat(List.of(next(), next())).containsExactly(Result.RECEIVED, Result.DEDUPED);
        assertThat(woken).isEmpty();
    }

    @Test
    void 名额满了直接丢_不写去重键() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch busy = new CountDownLatch(2);
        waker = player -> {
            busy.countDown();
            release.await(5, TimeUnit.SECONDS);
            return 1;
        };
        subscriber.onMessage("1");
        subscriber.onMessage("2");
        assertThat(busy.await(5, TimeUnit.SECONDS)).isTrue();
        results.clear();
        subscriber.onMessage("3");
        assertThat(List.of(next(), next())).containsExactly(Result.RECEIVED, Result.DROPPED);
        assertThat(claimed).doesNotContain("game:assetop:wake:guild:3");
        release.countDown();
        assertThat(List.of(next(), next())).containsExactly(Result.WOKE, Result.WOKE);
    }

    @Test
    void 单条唤醒失败只计错_下一条照常() throws Exception {
        waker = player -> {
            if (player == 1) {
                throw new IllegalStateException("db down");
            }
            return 3;
        };
        subscriber.onMessage("1");
        assertThat(List.of(next(), next())).containsExactly(Result.RECEIVED, Result.ERROR);
        subscriber.onMessage("2");
        assertThat(List.of(next(), next())).containsExactly(Result.RECEIVED, Result.WOKE);
    }
}
