package com.game.match.spectate;

import com.game.discovery.RedisKeys;
import com.game.proto.match.BattleSpectateChatMessage;
import com.game.proto.match.BattleSpectateChatRole;
import com.google.protobuf.InvalidProtocolBufferException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.ByteArrayCodec;
import org.redisson.client.codec.StringCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 局外人观战公开交流室的存储与限流（与 Go 版 {@code spectatechat/hub.go} 同构）：
 * <ul>
 *   <li>注入 {@link RedissonClient} 与 {@link RedisKeys} 时，走单槽（hash tag {@code {<battle_id>}}）原子 Lua，各 match 副本共享；</li>
 *   <li>没有 Redis 的单测用线程安全的进程内环形缓冲，语义相同。</li>
 * </ul>
 * 读写出错一律抛出，由调用方回「服务器繁忙」；{@link #markEnded} 例外，封不上房只记日志，键到期自清。
 */
public final class SpectateChatHub {

    private static final Logger log = LoggerFactory.getLogger(SpectateChatHub.class);

    /** 一场保留的最近消息条数，也是一次至多拉多少条。 */
    public static final int RING_LIMIT = 60;
    /** 第一次拉取（{@code after_seq = 0}）没填条数时给多少条。 */
    public static final int DEFAULT_PULL_LIMIT = 20;
    private static final int MIN_TTL_SECONDS = 60;
    /** 终局封房之后消息再留多久，给最后几次拉取用。 */
    private static final int CLOSED_GRACE_SECONDS = 120;
    private static final long MEMORY_IDLE_MS = 2L * 3600 * 1000;
    private static final int MEMORY_EVICT_AT = 64;
    private static final int COOLDOWN_PRUNE_THRESHOLD = 1024;

    public record Config(
            int maxContentBytes,
            long participantCooldownMs,
            long spectatorCooldownMs,
            int roomRateLimitPerSec) {
        public static final Config DEFAULT = new Config(180, 2_000L, 4_000L, 8);

        public Config normalized() {
            return new Config(
                    maxContentBytes > 0 ? maxContentBytes : DEFAULT.maxContentBytes,
                    participantCooldownMs > 0 ? participantCooldownMs : DEFAULT.participantCooldownMs,
                    spectatorCooldownMs > 0 ? spectatorCooldownMs : DEFAULT.spectatorCooldownMs,
                    roomRateLimitPerSec > 0 ? roomRateLimitPerSec : DEFAULT.roomRateLimitPerSec);
        }
    }

    public enum SendStatus {
        OK,
        ENDED,
        COOLDOWN,
        ROOM_BUSY
    }

    public record SendResult(
            SendStatus status,
            BattleSpectateChatMessage message,
            long cooldownUntilMs,
            long serverTimeMs) {
    }

    /** 一场交流室此刻的近期消息（seq 升序）与封房标记；多个请求共用同一份，只读。 */
    public record Room(List<BattleSpectateChatMessage> messages, boolean closed) {

        /** 最新一条的 seq；还没人说过话是 0。 */
        public long latestSeq() {
            return messages.isEmpty() ? 0L : messages.getLast().getSeq();
        }

        /** seq 比 {@code afterSeq} 新的消息里最近的 {@code limit} 条；没填条数时第一次拉取给 20 条、增量拉取给全部。 */
        public List<BattleSpectateChatMessage> after(long afterSeq, int limit) {
            int most = limit == 0 && afterSeq == 0L ? DEFAULT_PULL_LIMIT
                    : limit == 0 || Integer.compareUnsigned(limit, RING_LIMIT) > 0 ? RING_LIMIT : limit;
            List<BattleSpectateChatMessage> newer = messages.stream()
                    .filter(m -> Long.compareUnsigned(m.getSeq(), afterSeq) > 0).toList();
            return newer.subList(Math.max(0, newer.size() - most), newer.size());
        }
    }

    // KEYS: [1]=seq, [2]=msgs, [3]=cd, [4]=rate, [5]=closed
    // ARGV: [1]=nowMs, [2]=playerId, [3]=cooldownMs, [4]=rateLimit, [5]=rateBucket, [6]=ringLimit, [7]=ttlSec, [8]=payloadBytes
    // return: {code, seqOrZero, cooldownUntilMs}  code: 0=OK, 1=ENDED, 2=COOLDOWN, 3=ROOM_BUSY
    private static final String LUA_SEND = """
            local nowMs = tonumber(ARGV[1])
            local playerKey = ARGV[2]
            local cooldownMs = tonumber(ARGV[3])
            local rateLimit = tonumber(ARGV[4])
            local bucket = ARGV[5]
            local ringLimit = tonumber(ARGV[6])
            local ttlSec = tonumber(ARGV[7])
            local payload = ARGV[8]

            if redis.call('EXISTS', KEYS[5]) == 1 then
                return {1, 0, 0}
            end
            local prevUntil = tonumber(redis.call('HGET', KEYS[3], playerKey) or '0')
            if prevUntil > nowMs then
                return {2, 0, prevUntil}
            end
            local prevBucket = redis.call('HGET', KEYS[4], 'b')
            local bucketCount = tonumber(redis.call('HGET', KEYS[4], 'c') or '0')
            if prevBucket ~= bucket then
                bucketCount = 0
            end
            if bucketCount >= rateLimit then
                return {3, 0, 0}
            end
            bucketCount = bucketCount + 1
            redis.call('HSET', KEYS[4], 'b', bucket, 'c', tostring(bucketCount))
            redis.call('EXPIRE', KEYS[4], ttlSec)

            local seq = redis.call('INCR', KEYS[1])
            redis.call('EXPIRE', KEYS[1], ttlSec)
            local nextUntil = nowMs + cooldownMs
            redis.call('HSET', KEYS[3], playerKey, tostring(nextUntil))
            redis.call('EXPIRE', KEYS[3], ttlSec)
            redis.call('RPUSH', KEYS[2], tostring(seq) .. ':' .. payload)
            redis.call('LTRIM', KEYS[2], -ringLimit, -1)
            redis.call('EXPIRE', KEYS[2], ttlSec)
            return {0, seq, nextUntil}
            """;

    // KEYS: [1]=msgs, [2]=closed
    // return: {closed(0/1), msgs...}
    private static final String LUA_ROOM = """
            local out = {redis.call('EXISTS', KEYS[2])}
            for _, entry in ipairs(redis.call('LRANGE', KEYS[1], 0, -1)) do
                out[#out + 1] = entry
            end
            return out
            """;

    // KEYS: [1]=closed, [2]=seq, [3]=msgs, [4]=cd, [5]=rate
    // ARGV: [1]=ttlSec
    private static final String LUA_MARK_ENDED = """
            local ttlSec = tonumber(ARGV[1])
            redis.call('SET', KEYS[1], '1', 'EX', ttlSec)
            if redis.call('EXISTS', KEYS[2]) == 1 then redis.call('EXPIRE', KEYS[2], ttlSec) end
            if redis.call('EXISTS', KEYS[3]) == 1 then redis.call('EXPIRE', KEYS[3], ttlSec) end
            if redis.call('EXISTS', KEYS[4]) == 1 then redis.call('EXPIRE', KEYS[4], ttlSec) end
            if redis.call('EXISTS', KEYS[5]) == 1 then redis.call('EXPIRE', KEYS[5], ttlSec) end
            return 1
            """;

    private static final class MemoryRoom {
        long nextSeq;
        boolean closed;
        long lastActiveMs;
        long rateBucketSec;
        int rateCount;
        final ArrayDeque<BattleSpectateChatMessage> recent = new ArrayDeque<>(RING_LIMIT + 1);
        final Map<Long, Long> cooldowns = new HashMap<>();
    }

    private final Config config;
    private final RedissonClient redis;
    private final RedisKeys redisKeys;
    private final Map<Long, MemoryRoom> memRooms = new HashMap<>();

    public SpectateChatHub(Config config) {
        this(config, null, null);
    }

    public SpectateChatHub(Config config, RedissonClient redis, RedisKeys redisKeys) {
        this.config = (config == null ? Config.DEFAULT : config).normalized();
        if (redis != null && redisKeys == null) {
            throw new IllegalArgumentException("注入 RedissonClient 时必须同时注入 RedisKeys");
        }
        this.redis = redis;
        this.redisKeys = redisKeys;
    }

    public Config config() {
        return config;
    }

    /** @param ttlSeconds 这一场的存储键再留多久（不足一分钟按一分钟） */
    public SendResult send(long battleId, long senderPlayerId, String senderName,
                           BattleSpectateChatRole role, String content, int ttlSeconds, long nowMs) {
        long cooldownMs = role == BattleSpectateChatRole.BATTLE_SPECTATE_CHAT_ROLE_PARTICIPANT
                ? config.participantCooldownMs()
                : config.spectatorCooldownMs();
        if (redis != null) {
            return sendRedis(battleId, senderPlayerId, senderName, role, content, cooldownMs, Math.max(MIN_TTL_SECONDS, ttlSeconds), nowMs);
        }
        return sendMemory(battleId, senderPlayerId, senderName, role, content, cooldownMs, nowMs);
    }

    /** 读一场交流室此刻的近期消息与封房标记；没人说过话就是空的。 */
    public Room room(long battleId) {
        if (redis == null) {
            synchronized (this) {
                MemoryRoom room = memRooms.get(battleId);
                return room == null ? new Room(List.of(), false) : new Room(List.copyOf(room.recent), room.closed);
            }
        }
        List<Object> raw = redis.getScript(ByteArrayCodec.INSTANCE).eval(
                RScript.Mode.READ_WRITE, LUA_ROOM, RScript.ReturnType.MULTI,
                List.of(redisKeys.matchSpectateChatMessages(battleId), redisKeys.matchSpectateChatClosed(battleId)));
        List<BattleSpectateChatMessage> messages = new ArrayList<>();
        for (Object entry : raw.subList(1, raw.size())) {
            BattleSpectateChatMessage message = decodeFramed(entry);
            if (message != null) {
                messages.add(message);
            }
        }
        return new Room(messages, asLong(raw, 0) != 0L);
    }

    /** 本人在这一场的发言冷却到几时（毫秒）；没在冷却是 0。 */
    public long cooldown(long battleId, long playerId, long nowMs) {
        long until;
        if (redis == null) {
            synchronized (this) {
                MemoryRoom room = memRooms.get(battleId);
                until = room == null ? 0L : room.cooldowns.getOrDefault(playerId, 0L);
            }
        } else {
            String stored = redis.<String, String>getMap(redisKeys.matchSpectateChatCooldown(battleId), StringCodec.INSTANCE)
                    .get(Long.toUnsignedString(playerId));
            until = stored == null ? 0L : Long.parseLong(stored);
        }
        return until > nowMs ? until : 0L;
    }

    /** 这一场打完了：不再收新发言，已有的消息再留两分钟。 */
    public void markEnded(long battleId) {
        if (battleId == 0L) {
            return;
        }
        if (redis != null) {
            try {
                List<Object> keys = List.of(
                        redisKeys.matchSpectateChatClosed(battleId),
                        redisKeys.matchSpectateChatSeq(battleId),
                        redisKeys.matchSpectateChatMessages(battleId),
                        redisKeys.matchSpectateChatCooldown(battleId),
                        redisKeys.matchSpectateChatRate(battleId));
                redis.getScript(ByteArrayCodec.INSTANCE).eval(
                        RScript.Mode.READ_WRITE,
                        LUA_MARK_ENDED,
                        RScript.ReturnType.INTEGER,
                        keys,
                        ascii(Integer.toString(CLOSED_GRACE_SECONDS)));
            } catch (RuntimeException e) {
                log.warn("[spectate-chat] close room failed battle={}: {}", Long.toUnsignedString(battleId), e.getMessage());
            }
            return;
        }
        synchronized (this) {
            MemoryRoom room = memRooms.get(battleId);
            if (room != null) {
                room.closed = true;
            }
        }
    }

    private SendResult sendRedis(long battleId, long senderPlayerId, String senderName,
                                 BattleSpectateChatRole role, String content, long cooldownMs, int ttlSeconds, long nowMs) {
        BattleSpectateChatMessage template = BattleSpectateChatMessage.newBuilder()
                .setSenderPlayerId(senderPlayerId)
                .setSenderName(senderName)
                .setRole(role)
                .setContent(content)
                .setCreatedMs(nowMs)
                .build();
        List<Object> keys = List.of(
                redisKeys.matchSpectateChatSeq(battleId),
                redisKeys.matchSpectateChatMessages(battleId),
                redisKeys.matchSpectateChatCooldown(battleId),
                redisKeys.matchSpectateChatRate(battleId),
                redisKeys.matchSpectateChatClosed(battleId));
        @SuppressWarnings("unchecked")
        List<Object> raw = redis.getScript(ByteArrayCodec.INSTANCE).eval(
                RScript.Mode.READ_WRITE,
                LUA_SEND,
                RScript.ReturnType.MULTI,
                keys,
                ascii(Long.toString(nowMs)),
                ascii(Long.toUnsignedString(senderPlayerId)),
                ascii(Long.toString(cooldownMs)),
                ascii(Integer.toString(config.roomRateLimitPerSec())),
                ascii(Long.toString(nowMs / 1000L)),
                ascii(Integer.toString(RING_LIMIT)),
                ascii(Integer.toString(ttlSeconds)),
                template.toByteArray());
        long code = asLong(raw, 0);
        long seq = asLong(raw, 1);
        long cdUntil = asLong(raw, 2);
        return switch ((int) code) {
            case 1 -> new SendResult(SendStatus.ENDED, null, 0L, nowMs);
            case 2 -> new SendResult(SendStatus.COOLDOWN, null, cdUntil, nowMs);
            case 3 -> new SendResult(SendStatus.ROOM_BUSY, null, 0L, nowMs);
            default -> new SendResult(SendStatus.OK, template.toBuilder().setSeq(seq).build(), cdUntil, nowMs);
        };
    }

    private synchronized SendResult sendMemory(long battleId, long senderPlayerId, String senderName,
                                               BattleSpectateChatRole role, String content,
                                               long cooldownMs, long nowMs) {
        evictIdleLocked(nowMs);
        MemoryRoom room = memRooms.computeIfAbsent(battleId, k -> {
            MemoryRoom r = new MemoryRoom();
            r.lastActiveMs = nowMs;
            return r;
        });
        room.lastActiveMs = nowMs;
        if (room.closed) {
            return new SendResult(SendStatus.ENDED, null, 0L, nowMs);
        }
        long prevUntil = room.cooldowns.getOrDefault(senderPlayerId, 0L);
        if (prevUntil > nowMs) {
            return new SendResult(SendStatus.COOLDOWN, null, prevUntil, nowMs);
        }
        long bucketSec = nowMs / 1000L;
        if (room.rateBucketSec != bucketSec) {
            room.rateBucketSec = bucketSec;
            room.rateCount = 0;
        }
        if (room.rateCount >= config.roomRateLimitPerSec()) {
            return new SendResult(SendStatus.ROOM_BUSY, null, 0L, nowMs);
        }
        room.rateCount++;
        room.nextSeq++;
        BattleSpectateChatMessage msg = BattleSpectateChatMessage.newBuilder()
                .setSeq(room.nextSeq)
                .setSenderPlayerId(senderPlayerId)
                .setSenderName(senderName)
                .setRole(role)
                .setContent(content)
                .setCreatedMs(nowMs)
                .build();
        room.recent.addLast(msg);
        while (room.recent.size() > RING_LIMIT) {
            room.recent.removeFirst();
        }
        long nextUntil = nowMs + cooldownMs;
        room.cooldowns.put(senderPlayerId, nextUntil);
        if (room.cooldowns.size() > COOLDOWN_PRUNE_THRESHOLD) {
            room.cooldowns.entrySet().removeIf(e -> e.getValue() <= nowMs);
        }
        return new SendResult(SendStatus.OK, msg, nextUntil, nowMs);
    }

    private void evictIdleLocked(long nowMs) {
        if (memRooms.size() >= MEMORY_EVICT_AT) {
            memRooms.values().removeIf(room -> nowMs - room.lastActiveMs >= MEMORY_IDLE_MS);
        }
    }

    private static byte[] ascii(String s) {
        return Objects.requireNonNull(s).getBytes(StandardCharsets.US_ASCII);
    }

    private static long asLong(List<Object> list, int idx) {
        if (list == null || idx >= list.size() || list.get(idx) == null) {
            return 0L;
        }
        Object v = list.get(idx);
        if (v instanceof Number n) {
            return n.longValue();
        }
        if (v instanceof byte[] b) {
            try {
                return Long.parseLong(new String(b, StandardCharsets.US_ASCII));
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }
        try {
            return Long.parseLong(v.toString());
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static BattleSpectateChatMessage decodeFramed(Object raw) {
        if (!(raw instanceof byte[] bytes)) {
            return null;
        }
        int sep = -1;
        for (int i = 0; i < bytes.length; i++) {
            if (bytes[i] == ':') {
                sep = i;
                break;
            }
        }
        if (sep <= 0 || sep >= bytes.length) {
            return null;
        }
        long seq;
        try {
            seq = Long.parseUnsignedLong(new String(bytes, 0, sep, StandardCharsets.US_ASCII));
        } catch (NumberFormatException ignored) {
            return null;
        }
        try {
            BattleSpectateChatMessage parsed = BattleSpectateChatMessage.parser()
                    .parseFrom(bytes, sep + 1, bytes.length - sep - 1);
            return parsed.toBuilder().setSeq(seq).build();
        } catch (InvalidProtocolBufferException ignored) {
            return null;
        }
    }
}
