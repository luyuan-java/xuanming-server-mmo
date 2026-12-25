package com.game.discovery.presence;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.GameNamespace;
import com.game.discovery.RedisKeys;
import com.game.discovery.presence.HostedRoles.Homing;
import com.game.discovery.presence.HostedRoles.Lost;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;

/**
 * 托管角色目录的真 Redis 集成测试（取到点的角色是 Lua）。
 * 默认跳过；显式开启：{@code -Dgame.it.redis=redis://127.0.0.1:6379}。用 DB 13 与随机命名空间隔离。
 */
@EnabledIfSystemProperty(named = "game.it.redis", matches = ".+")
class HostedRolesIntegrationTest {

    private static final RedisKeys KEYS =
            new RedisKeys(GameNamespace.of("hosted" + ThreadLocalRandom.current().nextInt(1_000_000)));
    private static final long INTERVAL = HostedRoles.CHECK_INTERVAL.toMillis();

    private static RedissonClient redis;
    private static HostedRoles hostedRoles;

    @BeforeAll
    static void connect() {
        Config config = new Config();
        config.useSingleServer().setAddress(System.getProperty("game.it.redis")).setDatabase(13);
        redis = Redisson.create(config);
        hostedRoles = new HostedRoles(redis, KEYS);
    }

    @AfterAll
    static void cleanup() {
        redis.getKeys().deleteByPattern(KEYS.prefix() + "*");
        redis.shutdown();
    }

    private static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    void 有心跳的不算掉出世界_心跳没了才交出来_每个周期只交一次_托管结束后清出索引() throws Exception {
        long now = System.currentTimeMillis();
        Homing homing = new Homing(3, 8, 5, 205, 6, now / 1000 + 3600, 0);
        await(hostedRoles.renewPresenceAsync(42, "scene-4-a"));
        await(hostedRoles.writeHomingAsync(42, homing, now));
        // 月卡已到期的不写
        await(hostedRoles.writeHomingAsync(43, new Homing(3, 8, 5, 206, 6, now / 1000 - 1, 0), now));
        assertThat(hostedRoles.takeLost(now, 10)).as("还没到点").isEqualTo(new HostedRoles.Batch(0, java.util.List.of()));

        HostedRoles.Batch held = hostedRoles.takeLost(now + INTERVAL, 10);
        assertThat(held.checked()).isEqualTo(1);
        assertThat(held.lost()).isEmpty();

        redis.getBucket(KEYS.playerHostedPresence(42)).delete();
        // 心跳照旧重写归位信息不推后待查时刻
        await(hostedRoles.writeHomingAsync(42, homing.withOwnerEpoch(9), now + INTERVAL + 1_000));
        assertThat(hostedRoles.takeLost(now + 2 * INTERVAL, 10).lost()).containsExactly(new Lost(42, homing.withOwnerEpoch(9)));
        assertThat(hostedRoles.takeLost(now + 2 * INTERVAL, 10).checked()).as("取走就推后一个周期").isZero();

        await(hostedRoles.endAsync(42));
        assertThat(hostedRoles.takeLost(now + 3 * INTERVAL, 10).checked()).isEqualTo(1);
        assertThat(redis.getKeys().countExists(KEYS.playerHostedHomingDue())).as("清出索引").isZero();
    }

    @Test
    void 搬迁没成的提前到心跳过期之后就查() throws Exception {
        long now = System.currentTimeMillis();
        Homing homing = new Homing(3, 8, 5, 208, 6, now / 1000 + 3600, 0);
        await(hostedRoles.writeHomingAsync(45, homing, now));
        await(hostedRoles.recheckSoonAsync(45, now));

        long presenceGone = now + HostedRoles.PRESENCE_TTL.toMillis();
        assertThat(hostedRoles.takeLost(presenceGone, 10).lost()).as("心跳可能还在").isEmpty();
        assertThat(hostedRoles.takeLost(presenceGone + 5_000, 10).lost()).containsExactly(new Lost(45, homing));
        hostedRoles.forget(45);
    }

    @Test
    void 作废的归位信息连同待查时刻一起删() throws Exception {
        long now = System.currentTimeMillis();
        await(hostedRoles.writeHomingAsync(44, new Homing(3, 8, 5, 207, 6, now / 1000 + 3600, 0), now));
        hostedRoles.forget(44);
        assertThat(redis.getKeys().countExists(KEYS.playerHostedHoming(44))).isZero();
        assertThat(hostedRoles.takeLost(now + 10 * INTERVAL, 10).lost()).noneMatch(lost -> lost.playerId() == 44);
    }
}
