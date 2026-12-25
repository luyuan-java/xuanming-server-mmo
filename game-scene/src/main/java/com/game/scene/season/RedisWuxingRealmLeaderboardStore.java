package com.game.scene.season;

import com.game.discovery.RedisKeys;
import com.game.proto.WuxingTowerLeaderboardEntry;
import com.google.protobuf.InvalidProtocolBufferException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletionStage;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.ByteArrayCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 五行幻境周榜的 Redis 存取：ZSET 排名 + HASH 展示条目，两键同槽，脚本与 C++ 逐句相同。 */
public final class RedisWuxingRealmLeaderboardStore implements WuxingRealmLeaderboard.Store {

    static final int CAPACITY = 200;
    static final long TTL_SECONDS = 14L * 24 * 3600;

    private static final Logger log = LoggerFactory.getLogger(RedisWuxingRealmLeaderboardStore.class);

    private static final String WRITE_LUA = """
            local newScore = tonumber(ARGV[1])
            local oldScore = tonumber(redis.call('ZSCORE', KEYS[1], ARGV[2]))
            if oldScore and oldScore >= newScore then return 0 end
            redis.call('ZADD', KEYS[1], newScore, ARGV[2])
            redis.call('HSET', KEYS[2], ARGV[2], ARGV[3])
            local total = redis.call('ZCARD', KEYS[1])
            local cap = tonumber(ARGV[4])
            if total > cap then
              local pruned = redis.call('ZRANGE', KEYS[1], 0, total - cap - 1)
              if #pruned > 0 then
                redis.call('ZREM', KEYS[1], unpack(pruned))
                redis.call('HDEL', KEYS[2], unpack(pruned))
              end
            end
            redis.call('EXPIRE', KEYS[1], tonumber(ARGV[5]))
            redis.call('EXPIRE', KEYS[2], tonumber(ARGV[5]))
            return 1
            """;

    private static final String READ_LUA = """
            local ids = redis.call('ZREVRANGE', KEYS[1], 0, tonumber(ARGV[1]) - 1)
            local out = {}
            for i = 1, #ids do
              local raw = redis.call('HGET', KEYS[2], ids[i])
              if raw then out[#out + 1] = raw end
            end
            return out
            """;

    private final RedissonClient redis;
    private final RedisKeys redisKeys;

    public RedisWuxingRealmLeaderboardStore(RedissonClient redis, RedisKeys redisKeys) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.redisKeys = Objects.requireNonNull(redisKeys, "redisKeys");
    }

    @Override
    public CompletionStage<?> write(int weekKey, long score, WuxingTowerLeaderboardEntry entry) {
        return redis.getScript(ByteArrayCodec.INSTANCE).evalAsync(RScript.Mode.READ_WRITE, WRITE_LUA,
                RScript.ReturnType.INTEGER, keys(weekKey, entry.getUseFreePreset()),
                ascii(score), ascii(Long.toUnsignedString(entry.getPlayerId())), entry.toByteArray(),
                ascii(CAPACITY), ascii(TTL_SECONDS));
    }

    @Override
    public CompletionStage<List<WuxingTowerLeaderboardEntry>> read(int weekKey, boolean freePreset, int limit) {
        return redis.getScript(ByteArrayCodec.INSTANCE).<List<byte[]>>evalAsync(RScript.Mode.READ_ONLY, READ_LUA,
                RScript.ReturnType.MULTI, keys(weekKey, freePreset), ascii(limit)).thenApply(raws -> {
                    List<WuxingTowerLeaderboardEntry> entries = new ArrayList<>(raws.size());
                    for (byte[] raw : raws) {
                        try {
                            entries.add(WuxingTowerLeaderboardEntry.parseFrom(raw));
                        } catch (InvalidProtocolBufferException e) {
                            log.warn("wuxing_realm_leaderboard_entry_undecodable week_key={} preset={}, entry skipped",
                                    weekKey, freePreset);
                        }
                    }
                    return entries;
                });
    }

    private List<Object> keys(int weekKey, boolean freePreset) {
        return List.of(redisKeys.wuxingRealmLeaderboard(weekKey, freePreset),
                redisKeys.wuxingRealmLeaderboardEntries(weekKey, freePreset));
    }

    private static byte[] ascii(Object value) {
        return value.toString().getBytes(StandardCharsets.US_ASCII);
    }
}
