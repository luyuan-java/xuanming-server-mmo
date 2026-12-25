package com.game.match.spectate;

import com.game.api.match.MatchBudgets;
import com.game.common.deadline.Deadline;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.redisson.api.RScoredSortedSet;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.redisson.client.protocol.ScoredEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link RankedSpectateIndex} 的 Redisson 16 桶 Redis Cluster 实现（{@code spectate:ranked:active:{srk:0..15}}）：
 * 写路径单桶 O(log N)，整桶的兜底 TTL 与落点记录同长；读路径逐桶取最新的几场再合并，164 每个副本每秒至多来读一次（{@link WatchableListService}）。
 */
public final class RedissonRankedSpectateIndex implements RankedSpectateIndex {

    private static final Logger log = LoggerFactory.getLogger(RedissonRankedSpectateIndex.class);
    /** 与过期分界同长：桶里最后登记的那一场还可能在打，桶就不能先没了。 */
    private static final Duration BUCKET_SAFETY_TTL = Duration.ofSeconds(MatchBudgets.PLACEMENT_TTL_SECONDS);
    private static final int PER_BUCKET_FETCH = 16;

    private final RedissonClient redis;
    private final String prefix;

    public RedissonRankedSpectateIndex(RedissonClient redis, String prefix) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.prefix = prefix == null ? "" : prefix;
    }

    @Override
    public void record(long battleId, long createdAtMs) {
        if (battleId == 0L || createdAtMs <= 0L) {
            return;
        }
        String key = RankedSpectateIndex.bucketKey(prefix, RankedSpectateIndex.bucketOf(battleId));
        try {
            RScoredSortedSet<String> zset = redis.getScoredSortedSet(key, StringCodec.INSTANCE);
            zset.add(createdAtMs, SpectateRules.member(battleId));
            zset.expire(BUCKET_SAFETY_TTL);
        } catch (RuntimeException e) {
            log.warn("[spectate] record ranked active battle failed battle_id={}: {}",
                    Long.toUnsignedString(battleId), e.toString());
        }
    }

    @Override
    public void remove(long battleId) {
        if (battleId == 0L) {
            return;
        }
        String key = RankedSpectateIndex.bucketKey(prefix, RankedSpectateIndex.bucketOf(battleId));
        try {
            redis.getScoredSortedSet(key, StringCodec.INSTANCE).remove(SpectateRules.member(battleId));
        } catch (RuntimeException e) {
            log.warn("[spectate] remove ranked active battle failed battle_id={}: {}",
                    Long.toUnsignedString(battleId), e.toString());
        }
    }

    @Override
    public long sweepExpired(long cutoffMs) {
        long total = 0L;
        for (int bucket = 0; bucket < BUCKET_COUNT; bucket++) {
            String key = RankedSpectateIndex.bucketKey(prefix, bucket);
            try {
                total += redis.getScoredSortedSet(key, StringCodec.INSTANCE)
                        .removeRangeByScore(Double.NEGATIVE_INFINITY, true, cutoffMs, false);
            } catch (RuntimeException e) {
                log.warn("[spectate] sweep ranked active bucket={} failed: {}", bucket, e.toString());
            }
        }
        return total;
    }

    @Override
    public List<Long> activeBattles(int limit, long nowMs, Deadline deadline) {
        if (limit <= 0) {
            return List.of();
        }
        long cutoffMs = SpectateRules.staleCutoff(nowMs);
        Map<Long, Double> merged = new LinkedHashMap<>();
        int perBucket = Math.min(PER_BUCKET_FETCH, Math.max(4, limit));
        for (int bucket = 0; bucket < BUCKET_COUNT; bucket++) {
            if (deadline != null && deadline.expired()) {
                break;
            }
            String key = RankedSpectateIndex.bucketKey(prefix, bucket);
            try {
                RScoredSortedSet<String> zset = redis.getScoredSortedSet(key, StringCodec.INSTANCE);
                var entries = zset.entryRangeReversed(cutoffMs, true, Double.POSITIVE_INFINITY, true, 0, perBucket);
                if (entries != null) {
                    for (ScoredEntry<String> entry : entries) {
                        var parsed = SpectateRules.parseMember(entry.getValue());
                        if (parsed.isPresent() && entry.getScore() != null) {
                            merged.merge(parsed.getAsLong(), entry.getScore(), Math::max);
                        }
                    }
                }
            } catch (RuntimeException e) {
                log.warn("[spectate] read ranked active bucket={} failed: {}", bucket, e.toString());
            }
        }
        List<Long> sorted = new ArrayList<>(merged.keySet());
        sorted.sort(Comparator.<Long>comparingDouble(id -> merged.getOrDefault(id, 0.0)).reversed()
                .thenComparing(Long::compareUnsigned));
        return List.copyOf(sorted.size() > limit ? sorted.subList(0, limit) : sorted);
    }
}
