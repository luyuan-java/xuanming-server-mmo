package com.game.match.tournament;

import static com.game.match.tournament.TournamentSpectateCheerHub.RING_LIMIT;
import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.GameNamespace;
import com.game.discovery.RedisKeys;
import com.game.match.tournament.TournamentSpectateCheerHub.Room;
import com.game.proto.match.TournamentSpectateCheerItem;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.IntStream;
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
 * 喝彩存储连真 Redis（缺省跳过：{@code -Dgame.it.redis=redis://127.0.0.1:6379}）：三段 Lua 只有在这里才真的跑。
 * 用 DB 13、每个用例一个随机命名空间，只删自己写的键（多人共用一台 Redis）。
 */
@EnabledIfSystemProperty(named = "game.it.redis", matches = ".+")
class RedissonSpectateCheerStoreIntegrationTest {

    private static final long BATTLE = Long.MIN_VALUE + 777;
    private static final long PLAYER = Long.MIN_VALUE + 1_001;

    private static RedissonClient redis;

    private final RedisKeys keys = new RedisKeys(GameNamespace.of("cheer" + Integer.toUnsignedString(ThreadLocalRandom.current().nextInt(), 36)));
    private final RedissonSpectateCheerStore store = new RedissonSpectateCheerStore(redis, keys);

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
        redis.getKeys().delete(keys.matchSpectateCheerRoom(BATTLE), keys.matchSpectateCheerRecent(BATTLE), keys.matchSpectateCheerCooldown(PLAYER, BATTLE));
    }

    private static List<TournamentSpectateCheerItem> items(int n) {
        return IntStream.rangeClosed(1, n).mapToObj(i -> TournamentSpectateCheerItem.newBuilder().setPhraseId(1 + i % 6).setSide(i % 2)
                .setSenderName("看客" + i).setCreatedMs(10_000 + i).build()).toList();
    }

    @Test
    void 冷却只占得到一次_到点自己过期() {
        assertThat(store.takeCooldown(BATTLE, PLAYER, 15_000)).isZero();
        assertThat(store.takeCooldown(BATTLE, PLAYER, 17_000)).isEqualTo(15_000);
        assertThat(store.cooldown(BATTLE, PLAYER)).isEqualTo(15_000);
        assertThat(store.cooldown(BATTLE, PLAYER + 1)).isZero();
        assertThat(redis.getBucket(keys.matchSpectateCheerCooldown(PLAYER, BATTLE), ByteArrayCodec.INSTANCE).remainTimeToLive())
                .isBetween(1L, TournamentSpectateCheerHub.COOLDOWN_MS);
    }

    @Test
    void 一批一起写_序号连着_近期只留三十二条_空闲两小时过期() {
        assertThat(store.room(BATTLE)).isEqualTo(new Room(0, 0, List.of()));
        List<TournamentSpectateCheerItem> opening = items(3);
        Room first = store.record(BATTLE, 1, 2, opening);
        assertThat(List.of(first.countA(), first.countB())).containsExactly(1L, 2L);
        assertThat(first.recent()).containsExactly(opening.get(0).toBuilder().setSeq(1).build(), opening.get(1).toBuilder().setSeq(2).build(),
                opening.get(2).toBuilder().setSeq(3).build());

        Room full = store.record(BATTLE, 40, 60, items(RING_LIMIT)); // 一批的条数可以比留下的多
        assertThat(List.of(full.countA(), full.countB())).containsExactly(41L, 62L);
        assertThat(full.recent()).hasSize(RING_LIMIT);
        assertThat(full.recent().getFirst().getSeq()).isEqualTo(4);
        assertThat(full.recent().getLast().getSeq()).isEqualTo(3 + RING_LIMIT);
        assertThat(store.room(BATTLE)).isEqualTo(full);
        assertThat(redis.getBucket(keys.matchSpectateCheerRoom(BATTLE), ByteArrayCodec.INSTANCE).remainTimeToLive()).isBetween(1L, 7_200_000L);
        assertThat(redis.getBucket(keys.matchSpectateCheerRecent(BATTLE), ByteArrayCodec.INSTANCE).remainTimeToLive()).isBetween(1L, 7_200_000L);
    }
}
