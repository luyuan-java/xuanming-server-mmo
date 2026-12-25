package com.game.gateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.game.gateway.ratelimit.RateLimitStore.Admission;
import com.game.gateway.ratelimit.RateLimitStore.Bucket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.ByteArrayCodec;

/**
 * 判桶的调用次序：每段脚本只碰一个桶（Cluster 下 IP 桶与区桶不同槽），区桶空时把 IP 令牌还回去、只留排队重试的那一小份，还不回去也照样
 * 回排队。不连 Redis：{@link RScript} 是替身，按次序给结果、记下「键 扣多少」；脚本本身见 {@link RedisRateLimitStoreIntegrationTest}。
 */
class RedisRateLimitStoreTest {

    private static final Bucket IP = new Bucket("ip", 5, 20);
    private static final Bucket ZONE = new Bucket("zone", 500, 1000);
    private static final List<Long> TAKEN = List.of(1L, 7L, 0L);
    private static final List<Long> EMPTY = List.of(0L, 0L, 2L);

    private final List<String> calls = new ArrayList<>();

    private RedisRateLimitStore store(Object... results) {
        RedissonClient redis = mock(RedissonClient.class);
        RScript script = mock(RScript.class);
        when(redis.getScript(ByteArrayCodec.INSTANCE)).thenReturn(script);
        Deque<Object> queue = new ArrayDeque<>(List.of(results));
        when(script.eval(any(RScript.Mode.class), anyString(), any(RScript.ReturnType.class), anyList(), any(Object[].class)))
                .thenAnswer(invocation -> {
                    Object[] args = invocation.getArguments();
                    Object[] argv = args.length == 5 && args[4] instanceof Object[] raw ? raw : Arrays.copyOfRange(args, 4, args.length);
                    List<Object> keys = invocation.getArgument(3);
                    assertThat(keys).as("一段脚本只碰一个键").hasSize(1);
                    calls.add(keys.get(0) + " " + new String((byte[]) argv[3], StandardCharsets.US_ASCII));
                    Object result = queue.remove();
                    if (result instanceof RuntimeException e) {
                        throw e;
                    }
                    return result;
                });
        return new RedisRateLimitStore(redis);
    }

    @Test
    void 都有令牌_先IP后区各扣一个_没有区桶时只扣IP() {
        assertThat(store(TAKEN, List.of(1L, 9L, 0L)).admit(IP, ZONE, 100)).isEqualTo(new Admission(Admission.Kind.OK, 0, 9));
        assertThat(store(TAKEN).admit(IP, null, 100)).isEqualTo(new Admission(Admission.Kind.OK, 0, 7));
        assertThat(calls).containsExactly("ip 1000", "zone 1000", "ip 1000");
    }

    @Test
    void IP桶空_不碰区桶() {
        assertThat(store(EMPTY).admit(IP, ZONE, 100)).isEqualTo(new Admission(Admission.Kind.IP_EMPTY, 0, 0));
        assertThat(calls).containsExactly("ip 1000");
    }

    @Test
    void 区桶空_还回IP令牌只留一小份_整个都扣时不还_还失败照样回排队() {
        Admission queued = new Admission(Admission.Kind.ZONE_EMPTY, 2, 0);
        assertThat(store(TAKEN, EMPTY, TAKEN).admit(IP, ZONE, 100)).isEqualTo(queued);
        assertThat(store(TAKEN, EMPTY).admit(IP, ZONE, 1000)).isEqualTo(queued);
        assertThat(store(TAKEN, EMPTY, new IllegalStateException("redis timeout")).admit(IP, ZONE)).isEqualTo(queued);
        assertThat(calls).containsExactly("ip 1000", "zone 1000", "ip -900", "ip 1000", "zone 1000", "ip 1000", "zone 1000", "ip -1000");
    }
}
