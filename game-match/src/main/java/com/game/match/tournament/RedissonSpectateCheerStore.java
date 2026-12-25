package com.game.match.tournament;

import com.game.discovery.RedisKeys;
import com.game.match.tournament.TournamentSpectateCheerHub.Room;
import com.game.proto.match.TournamentSpectateCheerItem;
import com.google.protobuf.InvalidProtocolBufferException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.ByteArrayCodec;

/**
 * 赛事观战喝彩的 Redis 存储，各 match 副本共用。人气与近期队列按场次同槽，在一段脚本里一起改；冷却按玩家分槽，单独一条命令。
 * 命令没成功就抛 Redisson 的异常。
 */
public final class RedissonSpectateCheerStore implements TournamentSpectateCheerHub.Store {

    /** 一场最后一条喝彩之后，人气与近期队列再留多久（秒）。 */
    private static final int IDLE_TTL_SECONDS = 7_200;

    /** KEYS：1=冷却。ARGV：1=冷却到几时 2=冷却毫秒数。返回 0 = 占到了，否则是还在冷却的那个时刻。 */
    private static final String TAKE_COOLDOWN = """
            if redis.call('SET', KEYS[1], ARGV[1], 'NX', 'PX', ARGV[2]) then
                return {'0'}
            end
            return {redis.call('GET', KEYS[1])}
            """;

    /** KEYS：1=人气与末位序号 2=近期喝彩（元素是「序号:喝彩原件」）。返回 {A 边, B 边, 近期喝彩…}。 */
    private static final String ROOM = """
            local out = {redis.call('HGET', KEYS[1], 'count_a') or '0', redis.call('HGET', KEYS[1], 'count_b') or '0'}
            for _, entry in ipairs(redis.call('LRANGE', KEYS[2], 0, -1)) do
                out[#out + 1] = entry
            end
            return out
            """;

    /** KEYS 同上。ARGV：1=A 边条数 2=B 边条数 3=近期队列保留的起点下标 4=空闲保留秒数 5…=喝彩原件。写完接着读一遍。 */
    private static final String RECORD = """
            redis.call('HINCRBY', KEYS[1], 'count_a', ARGV[1])
            redis.call('HINCRBY', KEYS[1], 'count_b', ARGV[2])
            local base = redis.call('HINCRBY', KEYS[1], 'seq', #ARGV - 4) - #ARGV
            for i = 5, #ARGV do
                redis.call('RPUSH', KEYS[2], (base + i) .. ':' .. ARGV[i])
            end
            redis.call('LTRIM', KEYS[2], ARGV[3], -1)
            redis.call('EXPIRE', KEYS[1], ARGV[4])
            redis.call('EXPIRE', KEYS[2], ARGV[4])
            """ + ROOM;

    private final RedissonClient redis;
    private final RedisKeys keys;

    public RedissonSpectateCheerStore(RedissonClient redis, RedisKeys keys) {
        this.redis = redis;
        this.keys = keys;
    }

    @Override
    public long takeCooldown(long battleId, long playerId, long untilMs) {
        return number(eval(TAKE_COOLDOWN, List.of(keys.matchSpectateCheerCooldown(playerId, battleId)),
                ascii(untilMs), ascii(TournamentSpectateCheerHub.COOLDOWN_MS)).getFirst());
    }

    @Override
    public long cooldown(long battleId, long playerId) {
        byte[] until = redis.<byte[]>getBucket(keys.matchSpectateCheerCooldown(playerId, battleId), ByteArrayCodec.INSTANCE).get();
        return until == null ? 0L : number(until);
    }

    @Override
    public Room record(long battleId, long countA, long countB, List<TournamentSpectateCheerItem> items) {
        List<byte[]> args = new ArrayList<>(List.of(ascii(countA), ascii(countB), ascii(-TournamentSpectateCheerHub.RING_LIMIT), ascii(IDLE_TTL_SECONDS)));
        items.forEach(item -> args.add(item.toByteArray()));
        return decode(eval(RECORD, roomKeys(battleId), args.toArray(byte[][]::new)));
    }

    @Override
    public Room room(long battleId) {
        return decode(eval(ROOM, roomKeys(battleId)));
    }

    private List<Object> roomKeys(long battleId) {
        return List.of(keys.matchSpectateCheerRoom(battleId), keys.matchSpectateCheerRecent(battleId));
    }

    private List<byte[]> eval(String script, List<Object> scriptKeys, byte[]... args) {
        return redis.getScript(ByteArrayCodec.INSTANCE).eval(RScript.Mode.READ_WRITE, script, RScript.ReturnType.MULTI, scriptKeys, (Object[]) args);
    }

    private static Room decode(List<byte[]> reply) {
        return new Room(number(reply.get(0)), number(reply.get(1)), reply.subList(2, reply.size()).stream().map(RedissonSpectateCheerStore::item).toList());
    }

    private static TournamentSpectateCheerItem item(byte[] entry) {
        int colon = 0;
        while (entry[colon] != ':') {
            colon++;
        }
        try {
            return TournamentSpectateCheerItem.parseFrom(Arrays.copyOfRange(entry, colon + 1, entry.length)).toBuilder()
                    .setSeq(number(Arrays.copyOf(entry, colon))).build();
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException("corrupt spectate cheer entry", e);
        }
    }

    private static byte[] ascii(long value) {
        return Long.toString(value).getBytes(StandardCharsets.US_ASCII);
    }

    private static long number(byte[] ascii) {
        return Long.parseLong(new String(ascii, StandardCharsets.US_ASCII));
    }
}
