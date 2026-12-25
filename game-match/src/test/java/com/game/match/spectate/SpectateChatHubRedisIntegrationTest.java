package com.game.match.spectate;

import static com.game.match.spectate.SpectateChatHub.RING_LIMIT;
import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.GameNamespace;
import com.game.discovery.RedisKeys;
import com.game.match.spectate.SpectateChatHub.SendResult;
import com.game.match.spectate.SpectateChatHub.SendStatus;
import com.game.proto.match.BattleSpectateChatMessage;
import com.game.proto.match.BattleSpectateChatRole;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.LongStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.ByteArrayCodec;
import org.redisson.config.Config;

/**
 * 观战交流连真 Redis（缺省跳过：{@code -Dgame.it.redis=redis://127.0.0.1:6379}）：发言、拉取、封房三段 Lua 只有在这里才真的跑。
 * 用 DB 13、每个用例一个随机命名空间，只删自己写的键（多人共用一台 Redis）。
 */
@EnabledIfSystemProperty(named = "game.it.redis", matches = ".+")
class SpectateChatHubRedisIntegrationTest {

    private static final long BATTLE = Long.MIN_VALUE + 8_801;
    private static final long PLAYER = Long.MIN_VALUE + 901;

    private static RedissonClient redis;

    private final RedisKeys keys = new RedisKeys(GameNamespace.of("chat" + Integer.toUnsignedString(ThreadLocalRandom.current().nextInt(), 36)));
    /** 一秒至多三条。 */
    private final SpectateChatHub hub = new SpectateChatHub(new SpectateChatHub.Config(180, 2_000, 4_000, 3), redis, keys);

    @BeforeAll
    static void connect() {
        Config config = new Config();
        config.useSingleServer().setAddress(System.getProperty("game.it.redis")).setDatabase(13).setConnectionMinimumIdleSize(1).setConnectionPoolSize(4);
        redis = Redisson.create(config);
    }

    @AfterAll
    static void close() {
        if (redis != null) {
            redis.shutdown();
        }
    }

    @AfterEach
    void cleanup() {
        redis.getKeys().delete(keys.matchSpectateChatSeq(BATTLE), keys.matchSpectateChatMessages(BATTLE), keys.matchSpectateChatCooldown(BATTLE),
                keys.matchSpectateChatRate(BATTLE), keys.matchSpectateChatClosed(BATTLE));
    }

    private SendResult say(long playerId, String content, long nowMs) {
        return hub.send(BATTLE, playerId, "看客", BattleSpectateChatRole.BATTLE_SPECTATE_CHAT_ROLE_SPECTATOR, content, 600, nowMs);
    }

    @Test
    void 一人一冷却_一秒三条_消息原样读回_封房后只能看() {
        assertThat(hub.room(BATTLE)).isEqualTo(new SpectateChatHub.Room(List.of(), false));
        SendResult first = say(PLAYER, "妙招:好", 100_000);
        assertThat(first.status()).isEqualTo(SendStatus.OK);
        assertThat(first.message().getSeq()).isEqualTo(1);
        assertThat(first.cooldownUntilMs()).isEqualTo(104_000);
        assertThat(say(PLAYER, "再来", 100_500)).isEqualTo(new SendResult(SendStatus.COOLDOWN, null, 104_000, 100_500));
        assertThat(hub.cooldown(BATTLE, PLAYER, 103_999)).isEqualTo(104_000);
        assertThat(hub.cooldown(BATTLE, PLAYER, 104_000)).isZero();
        assertThat(hub.cooldown(BATTLE, PLAYER + 1, 100_000)).isZero();

        BattleSpectateChatMessage second = say(PLAYER + 1, "二", 100_600).message();
        BattleSpectateChatMessage third = say(PLAYER + 2, "三", 100_700).message();
        assertThat(say(PLAYER + 3, "四", 100_800).status()).isEqualTo(SendStatus.ROOM_BUSY);
        assertThat(hub.room(BATTLE)).isEqualTo(new SpectateChatHub.Room(List.of(first.message(), second, third), false));

        hub.markEnded(BATTLE);
        assertThat(say(PLAYER + 3, "五", 101_000).status()).isEqualTo(SendStatus.ENDED);
        assertThat(hub.room(BATTLE)).isEqualTo(new SpectateChatHub.Room(List.of(first.message(), second, third), true));
        assertThat(redis.getBucket(keys.matchSpectateChatMessages(BATTLE), ByteArrayCodec.INSTANCE).remainTimeToLive()).isBetween(1L, 120_000L);
    }

    @Test
    void 只留最近六十条_序号接着涨() {
        int total = RING_LIMIT + 10;
        for (int i = 0; i < total; i++) {
            assertThat(say(PLAYER + i, "第" + i, 100_000 + i / 3 * 1_000L).status()).isEqualTo(SendStatus.OK);
        }
        assertThat(hub.room(BATTLE).messages()).extracting(BattleSpectateChatMessage::getSeq)
                .isEqualTo(LongStream.rangeClosed(11, total).boxed().toList());
    }
}
