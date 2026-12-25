package com.game.friend.quota;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.GameNamespace;
import com.game.common.deadline.Deadline;
import com.game.discovery.RedisKeys;
import com.game.friend.metrics.FriendMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.redisson.config.Config;

/** 配额 Lua 在真 Redis 上的行为（缺省跳过：{@code -Dgame.it.redis=redis://127.0.0.1:6379}，用 DB 13）。 */
@EnabledIfSystemProperty(named = "game.it.redis", matches = ".+")
class FriendRequestQuotaRedisTest {

    private static final RedisKeys REDIS_KEYS = new RedisKeys(GameNamespace.of("game"));

    private static final long BASE = (1L << 52) + ThreadLocalRandom.current().nextLong(1L << 40);
    private static RedissonClient redis;

    @BeforeAll
    static void connect() {
        Config config = new Config();
        config.useSingleServer().setAddress(System.getProperty("game.it.redis")).setDatabase(13);
        redis = Redisson.create(config);
    }

    @AfterAll
    static void cleanup() {
        for (long i = 1; i < 4; i++) {
            redis.getKeys().delete(REDIS_KEYS.friendRequestQuota(BASE + i));
        }
        redis.shutdown();
    }

    @Test
    void 配额脚本_计数带60秒过期_自愈无TTL的存量计数器() {
        FriendRequestQuota quota = FriendRequestQuota.redisson(redis, REDIS_KEYS, 2, new FriendMetrics(new SimpleMeterRegistry()));
        long player = BASE + 1;
        assertThat(quota.tryAcquire(player, Deadline.after(3000))).isTrue();
        assertThat(quota.tryAcquire(player, Deadline.after(3000))).isTrue();
        assertThat(quota.tryAcquire(player, Deadline.after(3000))).isFalse();
        String key = REDIS_KEYS.friendRequestQuota(player);
        assertThat(redis.getBucket(key, StringCodec.INSTANCE).remainTimeToLive()).isBetween(1L, 60_000L);

        long legacy = BASE + 2;
        String legacyKey = REDIS_KEYS.friendRequestQuota(legacy);
        redis.getBucket(legacyKey, StringCodec.INSTANCE).set("5"); // 没有 TTL 的存量计数器
        assertThat(quota.tryAcquire(legacy, Deadline.after(3000))).isFalse();
        assertThat(redis.getBucket(legacyKey, StringCodec.INSTANCE).remainTimeToLive()).isBetween(1L, 60_000L);
    }

    /**
     * SCRIPT FLUSH 之后（与 Redis 重启 / 主从切换丢了脚本缓存同一情形）：计数写直接发 EVALSHA、自己处理 NOSCRIPT，加载后重发，照常计数——
     * 第二次被拒说明两次都真的计上了（处理坏了或本地算的 SHA1 与 Redis 不一致时，两次都按 Redis 故障 fail-open 放行）。
     */
    @Test
    void 配额脚本_SCRIPT_FLUSH之后照常计数() {
        FriendRequestQuota quota = FriendRequestQuota.redisson(redis, REDIS_KEYS, 1, new FriendMetrics(new SimpleMeterRegistry()));
        long player = BASE + 3;
        redis.getScript().scriptFlush();
        assertThat(quota.tryAcquire(player, Deadline.after(3000))).isTrue();
        redis.getScript().scriptFlush();
        assertThat(quota.tryAcquire(player, Deadline.after(3000))).isFalse();
    }
}
