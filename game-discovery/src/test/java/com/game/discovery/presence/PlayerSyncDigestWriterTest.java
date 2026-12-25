package com.game.discovery.presence;

import static com.game.proto.SyncDomain.SYNC_DOMAIN_FRIEND_LIST;
import static com.game.proto.SyncDomain.SYNC_DOMAIN_FRIEND_REQUEST;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.game.common.GameNamespace;
import com.game.discovery.RedisKeys;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.Codec;
import org.redisson.misc.CompletableFutureWrapper;

/** 摘要写者发出的脚本与参数、失败口径（不连 Redis；脚本本身在真 Redis 上的行为见 {@link PlayerSyncDigestRedisTest}）。 */
class PlayerSyncDigestWriterTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final RedissonClient redis = mock(RedissonClient.class);
    /** 每次脚本调用的全部参数：[模式, 脚本, 返回类型, 键表, TTL 秒, 域号...]。 */
    private final List<List<Object>> calls = new ArrayList<>();
    private RuntimeException failure;

    private PlayerSyncDigestWriter writer() {
        RScript script = mock(RScript.class, call -> {
            calls.add(Arrays.asList(call.getArguments()));
            CompletableFuture<Object> reply = failure == null
                    ? CompletableFuture.completedFuture(1L) : CompletableFuture.failedFuture(failure);
            return new CompletableFutureWrapper<>(reply);
        });
        when(redis.getScript(any(Codec.class))).thenReturn(script);
        return new PlayerSyncDigestWriter(redis, new RedisKeys(GameNamespace.of("game")), "friend", registry);
    }

    private double count(String result) {
        return registry.get(PlayerSyncDigestWriter.METRIC).tag("service", "friend").tag("result", result).counter().count();
    }

    @Test
    void 每名玩家一段脚本_去重跳过零_参数是TTL秒与十进制域号() {
        writer().bump(List.of(7L, 0L, 7L, -1L), List.of(SYNC_DOMAIN_FRIEND_LIST, SYNC_DOMAIN_FRIEND_REQUEST));
        assertThat(calls).extracting(c -> c.get(3)).containsExactly(
                List.of("game:player:{7}:sync_digest"), List.of("game:player:{18446744073709551615}:sync_digest"));
        assertThat(calls).allSatisfy(c -> {
            assertThat(c.get(1)).isEqualTo(PlayerSyncDigestWriter.BUMP);
            assertThat(c.subList(4, c.size())).containsExactly("2592000", "1", "2");
        });
        assertThat(count("ok")).isEqualTo(2);
        assertThat(count("error")).isZero();
    }

    @Test
    void Redis故障只计数_不抛给业务() {
        PlayerSyncDigestWriter writer = writer();
        failure = new IllegalStateException("redis down");
        assertThatCode(() -> writer.bump(List.of(7L), List.of(SYNC_DOMAIN_FRIEND_LIST))).doesNotThrowAnyException();
        when(redis.getScript(any(Codec.class))).thenThrow(new IllegalStateException("shutdown"));
        assertThatCode(() -> writer.bump(List.of(8L), List.of(SYNC_DOMAIN_FRIEND_LIST))).doesNotThrowAnyException();
        assertThat(count("error")).isEqualTo(2);
        assertThat(count("ok")).isZero();
    }
}
