package com.game.scene.asset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.game.common.GameNamespace;
import com.game.discovery.RedisKeys;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.WorldTestAccess;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.redisson.api.RShardedTopic;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.Codec;
import org.redisson.misc.CompletableFutureWrapper;

/** 频道与消息体（订阅端按它收）、进场合并窗口、战斗解冻不受窗口限制、发不出去不影响进场。 */
class AssetWakePublisherTest {

    private final AtomicLong nanos = new AtomicLong(-3);
    private final RedissonClient redis = mock(RedissonClient.class);
    private final List<String> sent = new ArrayList<>();
    private boolean redisDown;
    private final AssetWakePublisher publisher =
            new AssetWakePublisher(redis, new RedisKeys(GameNamespace.of("game")), nanos::get);

    AssetWakePublisherTest() {
        when(redis.getShardedTopic(anyString(), any(Codec.class))).thenAnswer(call -> {
            if (redisDown) {
                throw new IllegalStateException("Redisson is shutdown");
            }
            RShardedTopic topic = mock(RShardedTopic.class);
            when(topic.publishAsync(any())).thenAnswer(publish -> {
                sent.add(call.getArgument(0) + " " + publish.getArgument(0));
                return new CompletableFutureWrapper<>(1L);
            });
            return topic;
        });
    }

    @Test
    void 按玩家号取片_消息是无符号十进制() {
        publisher.onEntered(WorldTestAccess.player(130));
        publisher.onEntered(WorldTestAccess.player(-1));

        assertThat(sent).containsExactly("game:assetop:wake:{aw:2} 130", "game:assetop:wake:{aw:63} 18446744073709551615");
    }

    @Test
    void 五秒内再进场不重复发_别人不受影响_过了窗口再发() {
        ScenePlayer player = WorldTestAccess.player(1);
        publisher.onEntered(player);
        nanos.addAndGet(Duration.ofMillis(4999).toNanos());
        publisher.onEntered(WorldTestAccess.player(1));
        publisher.onEntered(WorldTestAccess.player(2));
        assertThat(sent).hasSize(2);

        nanos.addAndGet(Duration.ofMillis(1).toNanos());
        publisher.onEntered(player);
        assertThat(sent).hasSize(3).last().isEqualTo("game:assetop:wake:{aw:1} 1");
    }

    @Test
    void 战斗解冻不受进场窗口限制() {
        ScenePlayer player = WorldTestAccess.player(1);
        publisher.onEntered(player);
        publisher.onBattleFreezeCleared(player);
        publisher.onEntered(player);

        assertThat(sent).hasSize(2);
    }

    @Test
    void 没发出去不抛也不占窗口_归属交接在途不发() {
        ScenePlayer player = WorldTestAccess.player(1);
        redisDown = true;
        publisher.onEntered(player);
        redisDown = false;
        publisher.onEntered(player);
        assertThat(sent).hasSize(1);

        ScenePlayer leaving = WorldTestAccess.player(2);
        WorldTestAccess.startFreezing(leaving);
        publisher.onEntered(leaving);
        publisher.onBattleFreezeCleared(leaving);
        assertThat(sent).hasSize(1);
    }
}
