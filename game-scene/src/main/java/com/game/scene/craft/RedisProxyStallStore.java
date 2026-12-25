package com.game.scene.craft;

import com.game.discovery.RedisKeys;
import com.game.scene.craft.CraftProxyStallDirectory.TakenReputation;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import org.redisson.api.RMap;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.ByteArrayCodec;
import org.redisson.client.codec.StringCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 代工摊位目录、待回账口碑与热榜小时桶在 Redis 上的读写，每区一套键（{@link RedisKeys#craftProxyStalls} 等）。
 * 这里只按给定的区号读写；一名宗师归哪个区、合服怎么算，都在 {@link CraftProxyStallDirectory}。
 */
public final class RedisProxyStallStore implements CraftProxyStallDirectory.BackingStore {

    private static final Logger log = LoggerFactory.getLogger(RedisProxyStallStore.class);

    private static final String INCR_REPUTATION_LUA = "return redis.call('HINCRBY', KEYS[1], ARGV[1], tonumber(ARGV[2]))";

    private final RedissonClient redis;
    private final RedisKeys keys;

    public RedisProxyStallStore(RedissonClient redis, RedisKeys keys) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.keys = Objects.requireNonNull(keys, "keys");
    }

    @Override
    public CompletionStage<Void> putAsync(int zoneId, long masterPlayerId, byte[] payload) {
        return stalls(zoneId).fastPutAsync(stallField(masterPlayerId), payload).thenAccept(ignored -> { });
    }

    @Override
    public CompletionStage<Void> putIfAbsentAsync(int zoneId, long masterPlayerId, byte[] payload) {
        return stalls(zoneId).fastPutIfAbsentAsync(stallField(masterPlayerId), payload).thenAccept(ignored -> { });
    }

    @Override
    public CompletionStage<Void> removeAsync(int zoneId, long masterPlayerId) {
        return stalls(zoneId).fastRemoveAsync(stallField(masterPlayerId)).thenAccept(ignored -> { });
    }

    @Override
    public CompletionStage<byte[]> readAsync(int zoneId, long masterPlayerId) {
        return stalls(zoneId).getAsync(stallField(masterPlayerId));
    }

    @Override
    public Map<String, byte[]> readStalls(int zoneId) {
        Map<byte[], byte[]> raw = stalls(zoneId).readAllMap();
        Map<String, byte[]> out = new HashMap<>(raw.size() * 2);
        raw.forEach((field, payload) -> {
            if (field != null && payload != null) {
                out.put(new String(field, StandardCharsets.UTF_8), payload);
            }
        });
        return out;
    }

    @Override
    public boolean hasRemoteReputationLedger() {
        return true;
    }

    @Override
    public CompletionStage<Void> incrReputationAsync(int zoneId, long masterPlayerId, String fieldSuffix, long delta) {
        String field = Long.toUnsignedString(masterPlayerId) + ":" + fieldSuffix;
        return redis.getScript(StringCodec.INSTANCE)
                .evalAsync(RScript.Mode.READ_WRITE, INCR_REPUTATION_LUA, RScript.ReturnType.INTEGER,
                        List.of(keys.craftProxyReputation(zoneId)), field, Long.toString(delta))
                .thenAccept(ignored -> { })
                .exceptionally(err -> {
                    log.warn("craft_proxy_reputation_incr_failed zone={} field={} delta={}", zoneId, field, delta, err);
                    return null;
                });
    }

    @Override
    public CompletionStage<Void> setLastBuyerAsync(int zoneId, long masterPlayerId, String buyerName) {
        return reputation(zoneId).fastPutAsync(Long.toUnsignedString(masterPlayerId) + ":b", buyerName)
                .thenAccept(ignored -> { })
                .exceptionally(err -> {
                    log.warn("craft_proxy_reputation_buyer_failed zone={} master_id={}", zoneId,
                            Long.toUnsignedString(masterPlayerId), err);
                    return null;
                });
    }

    @Override
    public CompletionStage<Optional<TakenReputation>> takeReputationAsync(int zoneId, long masterPlayerId) {
        return redis.getScript(StringCodec.INSTANCE)
                .<List<Object>>evalAsync(RScript.Mode.READ_WRITE, CraftProxyStallDirectory.TAKE_REPUTATION_LUA,
                        RScript.ReturnType.MULTI, List.of(keys.craftProxyReputation(zoneId)),
                        Long.toUnsignedString(masterPlayerId))
                .thenApply(CraftProxyStallDirectory::parseTakenReputation)
                .exceptionally(err -> {
                    log.warn("craft_proxy_reputation_take_failed zone={} master_id={}", zoneId,
                            Long.toUnsignedString(masterPlayerId), err);
                    return Optional.empty();
                });
    }

    @Override
    public Map<String, String> readReputation(int zoneId) {
        return reputation(zoneId).readAllMap();
    }

    @Override
    public CompletionStage<Void> incrHotBucketAsync(int zoneId, long utcHour, long masterPlayerId,
                                                    int ordersDelta, int supremeDelta) {
        return redis.getScript(StringCodec.INSTANCE)
                .evalAsync(RScript.Mode.READ_WRITE, CraftProxyStallDirectory.INCR_HOT_BUCKET_LUA, RScript.ReturnType.INTEGER,
                        List.of(keys.craftProxyHotBucket(zoneId, utcHour)),
                        Long.toUnsignedString(masterPlayerId), Integer.toString(ordersDelta), Integer.toString(supremeDelta),
                        Long.toString(CraftProxyStallDirectory.HOT_BUCKET_TTL_SECONDS))
                .thenAccept(ignored -> { })
                .exceptionally(err -> {
                    log.warn("craft_proxy_hot_bucket_incr_failed zone={} hour={} master_id={}", zoneId, utcHour,
                            Long.toUnsignedString(masterPlayerId), err);
                    return null;
                });
    }

    @Override
    public Map<String, String> readHot24h(int zoneId, long newestUtcHour) {
        List<Object> buckets = new ArrayList<>(CraftProxyStallDirectory.HOT_WINDOW_HOURS);
        for (int i = 0; i < CraftProxyStallDirectory.HOT_WINDOW_HOURS; i++) {
            buckets.add(keys.craftProxyHotBucket(zoneId, newestUtcHour - i));
        }
        List<Object> sums = redis.getScript(StringCodec.INSTANCE).eval(RScript.Mode.READ_ONLY,
                CraftProxyStallDirectory.SUM_HOT_24H_LUA, RScript.ReturnType.MULTI, buckets);
        return CraftProxyStallDirectory.parseHot24hLuaReply(sums);
    }

    private RMap<byte[], byte[]> stalls(int zoneId) {
        return redis.getMap(keys.craftProxyStalls(zoneId), ByteArrayCodec.INSTANCE);
    }

    private RMap<String, String> reputation(int zoneId) {
        return redis.getMap(keys.craftProxyReputation(zoneId), StringCodec.INSTANCE);
    }

    private static byte[] stallField(long masterPlayerId) {
        return Long.toUnsignedString(masterPlayerId).getBytes(StandardCharsets.UTF_8);
    }
}
