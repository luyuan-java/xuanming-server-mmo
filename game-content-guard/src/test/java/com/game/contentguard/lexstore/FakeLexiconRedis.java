package com.game.contentguard.lexstore;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.game.common.GameNamespace;
import com.game.discovery.RedisKeys;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.GZIPOutputStream;
import org.redisson.api.RMap;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.ByteArrayCodec;
import org.redisson.client.codec.Codec;

/** 内存里的词库哈希：发布脚本按 {@link LexiconStore#PUBLISH} 的语义用 Java 重做一遍，真脚本由集成测试对。 */
public final class FakeLexiconRedis {

    public final Map<String, byte[]> fields = new TreeMap<>();
    /** 非空时每次读都抛它，模拟 Redis 不可达。 */
    public RuntimeException readFailure;

    public LexiconStore store() {
        RedissonClient redis = mock(RedissonClient.class);
        RMap<String, byte[]> map = mock();
        when(redis.<String, byte[]>getMap(anyString(), any(Codec.class))).thenReturn(map);
        when(map.get(any())).thenAnswer(call -> {
            if (readFailure != null) {
                throw readFailure;
            }
            return fields.get((String) call.getArgument(0));
        });
        when(map.readAllKeySet()).thenAnswer(call -> new java.util.HashSet<>(fields.keySet()));
        RScript script = mock(RScript.class);
        when(redis.getScript(ByteArrayCodec.INSTANCE)).thenReturn(script);
        when(script.<Object>eval(eq(RScript.Mode.READ_WRITE), eq(LexiconStore.PUBLISH), eq(RScript.ReturnType.INTEGER),
                anyList(), any(Object[].class))).thenAnswer(call -> publish(Arrays.copyOfRange(call.getArguments(), 4, call.getArguments().length)));
        return new LexiconStore(redis, new RedisKeys(GameNamespace.of("game")));
    }

    private Object publish(Object[] argv) {
        byte[] current = fields.getOrDefault("current", new byte[0]);
        if (Arrays.equals(current, (byte[]) argv[1])) {
            return 1L;
        }
        if (!Arrays.equals(current, (byte[]) argv[0])) {
            return 0L;
        }
        fields.put(text(argv[2]), (byte[]) argv[3]);
        fields.put("current", (byte[]) argv[1]);
        for (int i = 4; i < argv.length; i++) {
            fields.remove(text(argv[i]));
        }
        return 1L;
    }

    public static byte[] gzip(byte[] text) {
        ByteArrayOutputStream packed = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(packed)) {
            out.write(text);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return packed.toByteArray();
    }

    private static String text(Object bytes) {
        return new String((byte[]) bytes, StandardCharsets.UTF_8);
    }
}
