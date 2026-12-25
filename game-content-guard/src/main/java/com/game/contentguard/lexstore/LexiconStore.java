package com.game.contentguard.lexstore;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.game.discovery.RedisKeys;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.redisson.api.RMap;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.ByteArrayCodec;
import org.redisson.client.codec.StringCodec;
import org.redisson.codec.CompositeCodec;

/**
 * 词库在 Redis 里的存取（Go 的 {@code internal/lexstore} 放 etcd；Java 版没有 etcd，与热关停规则一样放 Redis）。
 *
 * <p>一个哈希装下全部：{@code current} 是当前版本的登记信息（JSON），{@code text:<版本>} 是那一版正文的 gzip。
 * 正文、登记信息与旧版本的清理在同一段脚本里写，读的一方不会看到写了一半的版本；回滚就是把留着的旧正文重新发布成新版本。
 */
public final class LexiconStore {

    /** 发布之后保留的版本数（含当前版本），同 Go。 */
    static final int KEEP_VERSIONS = 3;
    /** 解压后正文的上限（同 Go）：坏数据不会撑爆内存。 */
    static final int MAX_TEXT_BYTES = 64 * 1024 * 1024;

    static final String CURRENT = "current";
    static final String TEXT_PREFIX = "text:";

    /**
     * ARGV：发布前看到的 current（没发布过为空串）、新的 current、新正文的字段名、新正文、要清掉的旧正文字段名……。
     * current 已经等于新值也算成功：Redisson 收不到应答会原样重发一次。
     */
    static final String PUBLISH = """
            local current = redis.call('HGET', KEYS[1], 'current') or ''
            if current == ARGV[2] then return 1 end
            if current ~= ARGV[1] then return 0 end
            redis.call('HSET', KEYS[1], ARGV[3], ARGV[4], 'current', ARGV[2])
            for i = 5, #ARGV do redis.call('HDEL', KEYS[1], ARGV[i]) end
            return 1
            """;

    private static final ObjectMapper JSON = new ObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    /** Redis 里的内容对不上：登记信息坏了、正文缺失或校验和不符。消息里只有版本号，没有词。 */
    public static final class CorruptLexiconException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        CorruptLexiconException(String message) {
            super(message);
        }
    }

    /**
     * 当前版本的登记信息。
     *
     * @param version   从 1 起，每次发布加 1
     * @param sha256    解压后正文的 SHA-256（小写十六进制）
     * @param bytes     解压后正文的字节数
     * @param entries   词条数（拒绝词加白名单），只为展示
     * @param updatedBy 发布人
     * @param updatedMs 发布时刻（发布工具所在机器的时钟）
     */
    public record Pointer(long version, String sha256, int bytes, int entries, String updatedBy, long updatedMs) {

        static Pointer parse(byte[] json) {
            Pointer pointer;
            try {
                pointer = JSON.readValue(json, Pointer.class);
            } catch (IOException e) {
                throw new CorruptLexiconException("lexicon pointer is not valid JSON");
            }
            if (pointer == null || pointer.version < 1 || pointer.sha256 == null || pointer.bytes < 1 || pointer.bytes > MAX_TEXT_BYTES) {
                throw new CorruptLexiconException("lexicon pointer is out of range");
            }
            return pointer;
        }
    }

    /**
     * 发布前看到的现状。
     *
     * @param rawPointer {@code current} 字段的原字节，没发布过为空数组
     * @param versions   还留着正文的版本号，升序
     */
    public record Published(byte[] rawPointer, List<Long> versions) {

        /** 没发布过为空；登记信息坏了抛 {@link CorruptLexiconException}。 */
        public Optional<Pointer> pointer() {
            return rawPointer.length == 0 ? Optional.empty() : Optional.of(Pointer.parse(rawPointer));
        }
    }

    private final RedissonClient redis;
    private final String key;

    public LexiconStore(RedissonClient redis, RedisKeys keys) {
        this.redis = redis;
        this.key = keys.contentGuardLexicon();
    }

    /** 当前版本的登记信息；没发布过为空。 */
    public Optional<Pointer> current() {
        return Optional.ofNullable(fields().get(CURRENT)).map(Pointer::parse);
    }

    /** 按登记信息取正文并核对大小与校验和。 */
    public byte[] text(Pointer pointer) {
        byte[] text = retainedText(pointer.version());
        if (text.length != pointer.bytes() || !sha256(text).equals(pointer.sha256())) {
            throw new CorruptLexiconException("lexicon version " + pointer.version() + " does not match its checksum");
        }
        return text;
    }

    /** 某个还留着的版本的正文（回滚用）。旧版本的登记信息已经被换掉，只靠 gzip 自带的校验。 */
    public byte[] retainedText(long version) {
        byte[] packed = fields().get(TEXT_PREFIX + version);
        if (packed == null) {
            throw new CorruptLexiconException("lexicon version " + version + " has no text in Redis (pruned, or never published)");
        }
        byte[] text;
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(packed))) {
            text = in.readNBytes(MAX_TEXT_BYTES + 1);
        } catch (IOException e) {
            throw new CorruptLexiconException("lexicon version " + version + " cannot be decompressed");
        }
        if (text.length > MAX_TEXT_BYTES) {
            throw new CorruptLexiconException("lexicon version " + version + " is larger than " + MAX_TEXT_BYTES + " bytes");
        }
        return text;
    }

    public Published published() {
        RMap<String, byte[]> fields = fields();
        byte[] raw = fields.get(CURRENT);
        List<Long> versions = fields.readAllKeySet().stream()
                .filter(field -> field.startsWith(TEXT_PREFIX))
                .map(field -> Long.valueOf(field.substring(TEXT_PREFIX.length())))
                .sorted().toList();
        return new Published(raw == null ? new byte[0] : raw, versions);
    }

    /**
     * 把正文发布成新版本（现有最大版本号 + 1）。{@code base} 之后又有人发布过就什么都不写，抛 {@link IllegalStateException}：
     * 加词、删词是在读到的那一版上改的，盖上去会丢掉对方刚发布的改动。
     */
    public Pointer publish(Published base, byte[] text, int entries, String publisher, long nowMs) {
        if (text.length == 0 || text.length > MAX_TEXT_BYTES) {
            throw new IllegalArgumentException("lexicon text is " + text.length + " bytes, must be in [1, " + MAX_TEXT_BYTES + "]");
        }
        long latest = base.versions().isEmpty() ? 0L : base.versions().getLast();
        try {
            latest = Math.max(latest, base.pointer().map(Pointer::version).orElse(0L));
        } catch (CorruptLexiconException e) {
            // 登记信息坏了也要能发布：重新发布正是修复手段，只是不参考它的版本号
        }
        Pointer next = new Pointer(latest + 1, sha256(text), text.length, entries, publisher, nowMs);
        List<Object> argv = new ArrayList<>(List.of(base.rawPointer(), json(next), utf8(TEXT_PREFIX + next.version()), gzip(text)));
        for (long version : base.versions()) {
            if (version + KEEP_VERSIONS <= next.version()) {
                argv.add(utf8(TEXT_PREFIX + version));
            }
        }
        Long published = redis.getScript(ByteArrayCodec.INSTANCE).<Long>eval(RScript.Mode.READ_WRITE, PUBLISH,
                RScript.ReturnType.INTEGER, List.of(key), argv.toArray());
        if (published == null || published != 1L) {
            throw new IllegalStateException("another publisher changed the lexicon meanwhile; nothing was written, run the command again");
        }
        return next;
    }

    private RMap<String, byte[]> fields() {
        return redis.getMap(key, new CompositeCodec(StringCodec.INSTANCE, ByteArrayCodec.INSTANCE));
    }

    private static byte[] json(Pointer pointer) {
        try {
            return JSON.writeValueAsBytes(pointer);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot encode the lexicon pointer", e);
        }
    }

    private static byte[] gzip(byte[] text) {
        ByteArrayOutputStream packed = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(packed)) {
            out.write(text);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return packed.toByteArray();
    }

    private static String sha256(byte[] text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
