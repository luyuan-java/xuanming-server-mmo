package com.game.discovery.presence;

import static com.game.proto.SyncDomain.SYNC_DOMAIN_FRIEND_LIST;
import static com.game.proto.SyncDomain.SYNC_DOMAIN_TEAM;
import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.GameNamespace;
import com.game.discovery.RedisKeys;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.redisson.Redisson;
import org.redisson.api.RMap;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.redisson.config.Config;

/** 递增脚本在真 Redis 上的行为（缺省跳过：{@code -Dgame.it.redis=redis://127.0.0.1:6379}，用 DB 13）。 */
@EnabledIfSystemProperty(named = "game.it.redis", matches = ".+")
class PlayerSyncDigestRedisTest {

    @Test
    void 首次起种代次_重复递增计数加一代次不变_整键续期_删键后代次变新() throws Exception {
        Config config = new Config();
        config.useSingleServer().setAddress(System.getProperty("game.it.redis")).setDatabase(13);
        RedissonClient redis = Redisson.create(config);
        long player = (1L << 53) + ThreadLocalRandom.current().nextLong(1L << 40);
        RedisKeys keys = new RedisKeys(GameNamespace.of("game"));
        RMap<String, String> digest = redis.getMap(keys.playerSyncDigest(player), StringCodec.INSTANCE);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        PlayerSyncDigestWriter writer = new PlayerSyncDigestWriter(redis, keys, "team", registry);
        try {
            bump(writer, registry, player, 1);
            String generation = digest.get("g");
            assertThat(Long.parseLong(generation)).isPositive();
            assertThat(digest.readAllMap()).isEqualTo(Map.of("g", generation, "1", "1", "4", "1"));

            bump(writer, registry, player, 2);
            assertThat(digest.readAllMap()).isEqualTo(Map.of("g", generation, "1", "2", "4", "2"));
            assertThat(digest.remainTimeToLive()).isGreaterThan(PlayerSyncDigestWriter.TTL.toMillis() - 60_000);

            digest.delete();
            Thread.sleep(2);
            bump(writer, registry, player, 3);
            assertThat(digest.get("g")).isNotEqualTo(generation);
            assertThat(digest.get("1")).isEqualTo("1");
        } finally {
            digest.delete();
            redis.shutdown();
        }
    }

    /** 递增是异步的：等成功计数到位再看键。 */
    private static void bump(PlayerSyncDigestWriter writer, SimpleMeterRegistry registry, long player, int expected)
            throws InterruptedException {
        writer.bump(List.of(player), List.of(SYNC_DOMAIN_FRIEND_LIST, SYNC_DOMAIN_TEAM));
        for (int i = 0; i < 200 && registry.get(PlayerSyncDigestWriter.METRIC).tag("result", "ok").counter().count() < expected; i++) {
            Thread.sleep(10);
        }
        assertThat(registry.get(PlayerSyncDigestWriter.METRIC).tag("result", "ok").counter().count()).isEqualTo(expected);
    }
}
