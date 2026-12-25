package com.game.guild.rank;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 测试用：语义与 {@link RedissonGuildRankRedis} 各段 Lua 相同的内存实现（不模拟过期——测试直接改 / 删锁键来模拟；记下设过的 TTL）。
 * 空掉的 ZSET 与 SET 和 Redis 一样整个消失；ZREVRANGE 的同分顺序照 Redis：成员串按字节序降序。可注入故障。
 */
class InMemoryGuildRankRedis implements GuildRankRedis {

    final Map<String, String> strings = new HashMap<>();
    final Map<String, Long> ttls = new HashMap<>();
    final Map<String, Map<String, Double>> zsets = new HashMap<>();
    final Map<String, Set<String>> sets = new HashMap<>();
    final Map<String, Map<String, Long>> versions = new HashMap<>();
    final AtomicInteger tryLockCalls = new AtomicInteger();
    final AtomicInteger renewCalls = new AtomicInteger();
    private final Map<String, AtomicInteger> failures = new ConcurrentHashMap<>();

    /** 让名为 {@code op}（接口方法名）的操作接下来失败 {@code times} 次。 */
    void fail(String op, int times) {
        failures.put(op, new AtomicInteger(times));
    }

    private boolean failing(String op) {
        AtomicInteger left = failures.get(op);
        return left != null && left.getAndUpdate(n -> Math.max(0, n - 1)) > 0;
    }

    private static <T> CompletionStage<T> down() {
        return CompletableFuture.failedFuture(new IllegalStateException("redis down"));
    }

    private static <T> CompletionStage<T> done(T value) {
        return CompletableFuture.completedFuture(value);
    }

    synchronized Map<String, Double> zset(String key) {
        return Map.copyOf(zsets.getOrDefault(key, Map.of()));
    }

    /** 直接放一条，不经脚本：给读路径和「历史残留」的用例造数据。 */
    synchronized void put(String key, String member, double score) {
        zsets.computeIfAbsent(key, k -> new HashMap<>()).put(member, score);
    }

    @Override
    public synchronized CompletionStage<Boolean> tryLock(String lockKey, String token, long ttlMillis) {
        tryLockCalls.incrementAndGet();
        if (failing("tryLock")) {
            return down();
        }
        String holder = strings.get(lockKey);
        if (holder != null && !holder.equals(token)) {
            return done(false);
        }
        strings.put(lockKey, token);
        ttls.put(lockKey, ttlMillis);
        return done(true);
    }

    @Override
    public synchronized CompletionStage<Boolean> renewLock(String lockKey, String token, long ttlMillis) {
        renewCalls.incrementAndGet();
        if (failing("renewLock")) {
            return down();
        }
        if (!token.equals(strings.get(lockKey))) {
            return done(false);
        }
        ttls.put(lockKey, ttlMillis);
        return done(true);
    }

    @Override
    public synchronized CompletionStage<Boolean> unlock(String lockKey, String token) {
        if (failing("unlock")) {
            return down();
        }
        if (!token.equals(strings.get(lockKey))) {
            return done(false);
        }
        strings.remove(lockKey);
        ttls.remove(lockKey);
        return done(true);
    }

    @Override
    public synchronized CompletionStage<Boolean> writeVersioned(String verKey, String tombKey, String allKey, String zonesKey, ZoneRank zone,
                                                                long nowMs, long scoreVersion, String score, String member) {
        if (failing("writeVersioned")) {
            return down();
        }
        purgeTombstones(tombKey, nowMs);
        if (zsets.getOrDefault(tombKey, Map.of()).containsKey(member) || newerThan(verKey, member, scoreVersion)) {
            return done(false);
        }
        versions.computeIfAbsent(verKey, k -> new HashMap<>()).put(member, scoreVersion);
        put(allKey, member, Double.parseDouble(score));
        if (zone != null) {
            put(zone.key(), member, Double.parseDouble(score));
            sets.computeIfAbsent(zonesKey, k -> new LinkedHashSet<>()).add(zone.indexMember());
        }
        return done(true);
    }

    @Override
    public synchronized CompletionStage<Boolean> tombstoneRemove(String verKey, String tombKey, String allKey, String zonesKey,
                                                                 List<ZoneRank> zones, long nowMs, long expireMs, long tombTtlMs,
                                                                 String member) {
        if (failing("tombstoneRemove")) {
            return down();
        }
        purgeTombstones(tombKey, nowMs);
        put(tombKey, member, expireMs);
        ttls.put(tombKey, tombTtlMs);
        versions.getOrDefault(verKey, new HashMap<>()).remove(member);
        zrem(allKey, member);
        zones.forEach(zone -> removeFromZone(zonesKey, zone, member));
        return done(true);
    }

    @Override
    public synchronized CompletionStage<Boolean> removeZoneIfVersionAtMost(String verKey, String zonesKey, ZoneRank zone, long maxVersion,
                                                                           String member) {
        if (failing("removeZoneIfVersionAtMost")) {
            return down();
        }
        if (newerThan(verKey, member, maxVersion)) {
            return done(false);
        }
        removeFromZone(zonesKey, zone, member);
        return done(true);
    }

    private boolean newerThan(String verKey, String member, long version) {
        Long known = versions.getOrDefault(verKey, Map.of()).get(member);
        return known != null && known > version;
    }

    private void purgeTombstones(String tombKey, long nowMs) {
        Map<String, Double> tombstones = zsets.get(tombKey);
        if (tombstones != null && tombstones.values().removeIf(expireMs -> expireMs <= nowMs) && tombstones.isEmpty()) {
            zsets.remove(tombKey);
        }
    }

    private void zrem(String key, String member) {
        Map<String, Double> zset = zsets.get(key);
        if (zset != null && zset.remove(member) != null && zset.isEmpty()) {
            zsets.remove(key);
        }
    }

    private void removeFromZone(String zonesKey, ZoneRank zone, String member) {
        zrem(zone.key(), member);
        Set<String> index = sets.get(zonesKey);
        if (!zsets.containsKey(zone.key()) && index != null && index.remove(zone.indexMember()) && index.isEmpty()) {
            sets.remove(zonesKey);
        }
    }

    @Override
    public synchronized CompletionStage<Set<String>> allMembers(String rankKey) {
        return failing("allMembers") ? down() : done(new LinkedHashSet<>(zset(rankKey).keySet()));
    }

    @Override
    public synchronized CompletionStage<Set<String>> members(String setKey) {
        return failing("members") ? down() : done(new LinkedHashSet<>(sets.getOrDefault(setKey, Set.of())));
    }

    /** ZREVRANGE 的顺序：分数降序，同分按成员串降序。 */
    private List<Map.Entry<String, Double>> sorted(String key) {
        List<Map.Entry<String, Double>> entries = new ArrayList<>(zset(key).entrySet());
        entries.sort(Comparator.<Map.Entry<String, Double>>comparingDouble(Map.Entry::getValue)
                .thenComparing(Map.Entry::getKey).reversed());
        return entries;
    }

    @Override
    public synchronized CompletionStage<RawPage> page(String key, String start, long size) {
        if (failing("page")) {
            return down();
        }
        List<Map.Entry<String, Double>> entries = sorted(key);
        long total = entries.size();
        double from = Double.parseDouble(start);
        List<String> members = new ArrayList<>();
        List<String> scores = new ArrayList<>();
        if (size != 0 && from < total) {
            long stop = Math.min((long) from + size - 1, total - 1);
            for (long i = (long) from; i <= stop; i++) {
                members.add(entries.get((int) i).getKey());
                scores.add(redisScore(entries.get((int) i).getValue()));
            }
        }
        return done(new RawPage(total, members, scores));
    }

    @Override
    public synchronized CompletionStage<RawRank> rank(String key, String member) {
        if (failing("rank")) {
            return down();
        }
        List<Map.Entry<String, Double>> entries = sorted(key);
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).getKey().equals(member)) {
                return done(new RawRank(i, redisScore(entries.get(i).getValue())));
            }
        }
        return done(null);
    }

    /** Redis 回分数的写法：整数不带小数点，其余用最短表示。 */
    private static String redisScore(double score) {
        if (score == Math.rint(score) && Math.abs(score) < 1e17) {
            return Long.toString((long) score);
        }
        return Double.toString(score).replace("E", "e+").replace("e+-", "e-");
    }
}
