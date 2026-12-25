package com.game.login.dispatch;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.redisson.Redisson;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.redisson.config.Config;

/** 连真 Redis（{@code -Dgame.it.redis=...}，缺省跳过）：在途闸门两段脚本的返回值——同一个令牌重发算占用成功，别的令牌不算。 */
@EnabledIfSystemProperty(named = "game.it.redis", matches = ".+")
class InFlightKeysIntegrationTest {

    private final String key = "game:it:inflight:" + UUID.randomUUID();
    private RedissonClient redis;

    @BeforeEach
    void setUp() {
        Config config = new Config();
        config.useSingleServer().setAddress(System.getProperty("game.it.redis")).setDatabase(13);
        redis = Redisson.create(config);
    }

    @AfterEach
    void tearDown() {
        redis.getKeys().delete(key);
        redis.shutdown();
    }

    private long eval(String script, Object... argv) {
        return redis.getScript(StringCodec.INSTANCE).<Long>eval(RScript.Mode.READ_WRITE, script,
                RScript.ReturnType.INTEGER, List.of(key), argv);
    }

    @Test
    void 同一令牌重发算占用成功_别的令牌不算_释放只认自己的令牌() {
        assertThat(eval(InFlightKeys.ACQUIRE_SCRIPT, "a", "15000")).isEqualTo(1);
        assertThat(eval(InFlightKeys.ACQUIRE_SCRIPT, "a", "15000")).as("Redisson 重发同一条命令").isEqualTo(1);
        assertThat(eval(InFlightKeys.ACQUIRE_SCRIPT, "b", "15000")).isZero();
        assertThat(eval(InFlightKeys.RELEASE_SCRIPT, "b")).isZero();
        assertThat(eval(InFlightKeys.RELEASE_SCRIPT, "a")).isEqualTo(1);
        assertThat(eval(InFlightKeys.ACQUIRE_SCRIPT, "b", "15000")).isEqualTo(1);
    }
}
