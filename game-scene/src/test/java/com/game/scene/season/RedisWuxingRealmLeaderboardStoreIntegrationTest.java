package com.game.scene.season;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.GameNamespace;
import com.game.discovery.RedisKeys;
import com.game.proto.WuxingTowerLeaderboardEntry;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.redisson.config.Config;

/** 周榜的两段脚本跑真 Redis。默认跳过；显式开启 {@code -Dgame.it.redis=redis://127.0.0.1:6379}。用 DB 9、随机周键，结束只删本用例的键。 */
@EnabledIfSystemProperty(named = "game.it.redis", matches = ".+")
class RedisWuxingRealmLeaderboardStoreIntegrationTest {

    @Test
    void 只升不降_超出200名删末位_带过期() {
        Config config = new Config();
        config.useSingleServer().setAddress(System.getProperty("game.it.redis")).setDatabase(9);
        RedissonClient redis = Redisson.create(config);
        RedisKeys keys = new RedisKeys(GameNamespace.of("game"));
        int week = ThreadLocalRandom.current().nextInt(1_000_000, 2_000_000_000);
        try {
            var store = new RedisWuxingRealmLeaderboardStore(redis, keys);
            for (int i = 1; i <= 201; i++) {
                write(store, week, entry(i, 6, i));
            }
            write(store, week, entry(3, 6, 500));

            assertThat(store.read(week, false, 3).toCompletableFuture().join())
                    .containsExactly(entry(1, 6, 1), entry(2, 6, 2), entry(3, 6, 3));
            assertThat(redis.getScoredSortedSet(keys.wuxingRealmLeaderboard(week, false), StringCodec.INSTANCE).size()).isEqualTo(200);
            assertThat(redis.getMap(keys.wuxingRealmLeaderboardEntries(week, false), StringCodec.INSTANCE).size()).isEqualTo(200);
            assertThat(redis.getBucket(keys.wuxingRealmLeaderboard(week, false)).remainTimeToLive()).isPositive();
            assertThat(redis.getBucket(keys.wuxingRealmLeaderboardEntries(week, false)).remainTimeToLive()).isPositive();
            assertThat(store.read(week, true, 3).toCompletableFuture().join()).isEmpty();
        } finally {
            redis.getKeys().delete(keys.wuxingRealmLeaderboard(week, false), keys.wuxingRealmLeaderboardEntries(week, false));
            redis.shutdown();
        }
    }

    private static void write(RedisWuxingRealmLeaderboardStore store, int week, WuxingTowerLeaderboardEntry entry) {
        store.write(week, WuxingRealmLeaderboard.score(entry), entry).toCompletableFuture().join();
    }

    private static WuxingTowerLeaderboardEntry entry(long playerId, int floor, int rounds) {
        return WuxingTowerLeaderboardEntry.newBuilder().setPlayerId(playerId).setBestFloor(floor).setBestRounds(rounds).build();
    }
}
