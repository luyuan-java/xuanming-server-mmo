package com.game.guild.service;

import com.game.guild.rank.GuildRankRedis;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/**
 * 服务单测用的内存版排行 Redis：只实现请求路径用到的操作（入榜、区索引、清榜、分页、名次），不管版本与墓碑；维护锁和按版本摘除不支持
 * （服务单测不重建、不折叠）。入榜 / 清榜写进 {@code journal}，用来断言「解散先清榜、再推送」。{@link #failReads} 打开后分页与名次读异常完成。
 */
final class FakeRankRedis implements GuildRankRedis {

    final Map<String, Map<String, Double>> zsets = new HashMap<>();
    final Map<String, Set<String>> sets = new HashMap<>();
    private final Consumer<String> journal;
    volatile boolean failReads;

    FakeRankRedis(Consumer<String> journal) {
        this.journal = journal;
    }

    private static <T> CompletionStage<T> unsupported() {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("服务单测不重建、不折叠排行"));
    }

    @Override
    public CompletionStage<Boolean> tryLock(String lockKey, String token, long ttlMillis) {
        return unsupported();
    }

    @Override
    public CompletionStage<Boolean> renewLock(String lockKey, String token, long ttlMillis) {
        return unsupported();
    }

    @Override
    public CompletionStage<Boolean> unlock(String lockKey, String token) {
        return unsupported();
    }

    @Override
    public CompletionStage<Boolean> removeZoneIfVersionAtMost(String verKey, String zonesKey, ZoneRank zone, long maxVersion,
                                                              String member) {
        return unsupported();
    }

    @Override
    public CompletionStage<Set<String>> allMembers(String rankKey) {
        return unsupported();
    }

    @Override
    public synchronized CompletionStage<Boolean> writeVersioned(String verKey, String tombKey, String allKey, String zonesKey, ZoneRank zone,
                                                                long nowMs, long scoreVersion, String score, String member) {
        zsets.computeIfAbsent(allKey, k -> new HashMap<>()).put(member, Double.parseDouble(score));
        if (zone != null) {
            zsets.computeIfAbsent(zone.key(), k -> new HashMap<>()).put(member, Double.parseDouble(score));
            sets.computeIfAbsent(zonesKey, k -> new LinkedHashSet<>()).add(zone.indexMember());
        }
        journal.accept("rank.add " + member);
        return CompletableFuture.completedFuture(true);
    }

    @Override
    public synchronized CompletionStage<Boolean> tombstoneRemove(String verKey, String tombKey, String allKey, String zonesKey,
                                                                 List<ZoneRank> zones, long nowMs, long expireMs, long tombTtlMs,
                                                                 String member) {
        zsets.getOrDefault(allKey, new HashMap<>()).remove(member);
        zones.forEach(zone -> zsets.getOrDefault(zone.key(), new HashMap<>()).remove(member));
        journal.accept("rank.remove " + member);
        return CompletableFuture.completedFuture(true);
    }

    @Override
    public synchronized CompletionStage<Set<String>> members(String setKey) {
        return CompletableFuture.completedFuture(new LinkedHashSet<>(sets.getOrDefault(setKey, Set.of())));
    }

    /** 直接放一条，给读路径的用例造数据。 */
    synchronized void put(String key, long guildId, long score) {
        zsets.computeIfAbsent(key, k -> new HashMap<>()).put(Long.toUnsignedString(guildId), (double) score);
    }

    private List<Map.Entry<String, Double>> sorted(String key) {
        List<Map.Entry<String, Double>> entries = new ArrayList<>(zsets.getOrDefault(key, Map.of()).entrySet());
        entries.sort(Comparator.<Map.Entry<String, Double>>comparingDouble(Map.Entry::getValue)
                .thenComparing(Map.Entry::getKey).reversed());
        return entries;
    }

    @Override
    public synchronized CompletionStage<RawPage> page(String key, String start, long size) {
        if (failReads) {
            return CompletableFuture.failedFuture(new IllegalStateException("redis down"));
        }
        List<Map.Entry<String, Double>> entries = sorted(key);
        long total = entries.size();
        long from = Long.parseUnsignedLong(start);
        List<String> members = new ArrayList<>();
        List<String> scores = new ArrayList<>();
        if (size != 0 && Long.compareUnsigned(from, total) < 0) {
            long stop = Math.min(from + size - 1, total - 1);
            for (long i = from; i <= stop; i++) {
                members.add(entries.get((int) i).getKey());
                scores.add(Long.toString(entries.get((int) i).getValue().longValue()));
            }
        }
        return CompletableFuture.completedFuture(new RawPage(total, members, scores));
    }

    @Override
    public synchronized CompletionStage<RawRank> rank(String key, String member) {
        if (failReads) {
            return CompletableFuture.failedFuture(new IllegalStateException("redis down"));
        }
        List<Map.Entry<String, Double>> entries = sorted(key);
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).getKey().equals(member)) {
                return CompletableFuture.completedFuture(
                        new RawRank(i, Long.toString(entries.get(i).getValue().longValue())));
            }
        }
        return CompletableFuture.completedFuture(null);
    }
}
