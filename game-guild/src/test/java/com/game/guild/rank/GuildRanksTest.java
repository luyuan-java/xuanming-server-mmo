package com.game.guild.rank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.common.GameNamespace;
import com.game.common.deadline.Deadline;
import com.game.common.deadline.Deadline.DependencyException;
import com.game.common.zone.MergedZoneResolver;
import com.game.discovery.RedisKeys;
import com.game.guild.rank.GuildRankMetrics.RankOp;
import com.game.guild.rank.GuildRankMetrics.RankOutcome;
import com.game.guild.rank.GuildRanks.RankEntry;
import com.game.guild.rank.GuildRanks.RankPage;
import com.game.guild.rank.GuildRanks.RebuildResult;
import com.game.guild.rules.GuildLimits;
import com.game.guild.store.GuildStore.VersionedScore;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 排行（guild-spec §5、D16；假 Redis 版。真 Redis 见 {@link GuildRanksRedisIntegrationTest}）。 */
class GuildRanksTest {

    private static final RedisKeys REDIS_KEYS = new RedisKeys(GameNamespace.of("game"));

    private static final String LOCK = REDIS_KEYS.guildRankLock();
    private static final String ALL = REDIS_KEYS.guildRankAll();
    private static final String ZONES = REDIS_KEYS.guildRankZones();
    private static final long BIG = Long.MIN_VALUE + 5; // 9223372036854775813
    private static final long NOW = 1_700_000_000_000L;

    private final InMemoryGuildRankRedis redis = new InMemoryGuildRankRedis();
    private final RecordingRankMetrics metrics = new RecordingRankMetrics();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    /** 当前的合服映射，用例里随时换。 */
    private volatile MergedZoneResolver mergedZones = MergedZoneResolver.of(Map.of());
    private final GuildRanks ranks = ranks(10_000);
    /** 库里此刻的帮会行，回库复核读的就是它。 */
    private final Map<Long, VersionedScore> db = new LinkedHashMap<>();
    /** 每次回库复核问的帮会号。 */
    private final List<List<Long>> rechecks = new ArrayList<>();

    /** 锁 TTL 30 s、等锁上限 300 ms、轮询 5 ms。 */
    private GuildRanks ranks(long renewEveryMillis) {
        return new GuildRanks(redis, REDIS_KEYS, scheduler, metrics, () -> mergedZones, 30_000, renewEveryMillis, 300, 5);
    }

    @AfterEach
    void shutdown() {
        scheduler.shutdownNow();
    }

    private static Deadline budget() {
        return Deadline.after(3_000);
    }

    private static String zone(int zoneId) {
        return REDIS_KEYS.guildRankZone(zoneId);
    }

    private void write(long guildId, int zoneId, long score, long version) {
        assertThat(ranks.writeVersioned(guildId, zoneId, score, version, NOW, budget())).isTrue();
    }

    private void inDb(long guildId, int zoneId, long score, long version) {
        db.put(guildId, new VersionedScore(guildId, zoneId, score, version));
    }

    private List<VersionedScore> authority(List<Long> guildIds) {
        rechecks.add(guildIds);
        return guildIds.stream().map(db::get).filter(Objects::nonNull).toList();
    }

    private RebuildResult rebuild() {
        return ranks.rebuild(List.copyOf(db.values()), this::authority, NOW);
    }

    private int fold() {
        return ranks.foldMergedZones(this::authority, NOW, budget());
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 等异步释放落地（释放是 fire-and-forget）。 */
    private void awaitUnlocked() {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (true) {
            synchronized (redis) {
                if (!redis.strings.containsKey(LOCK)) {
                    return;
                }
            }
            if (System.nanoTime() > until) {
                throw new AssertionError("锁没有被释放");
            }
            pause(2);
        }
    }

    @Test
    void 键形状_统一hash标签() {
        assertThat(ALL).isEqualTo("game:guild:{rank}:all");
        assertThat(REDIS_KEYS.guildRankZone(-1)).isEqualTo("game:guild:{rank}:zone:4294967295");
        assertThat(ZONES).isEqualTo("game:guild:{rank}:zones");
        assertThat(LOCK).isEqualTo("game:guild:{rank}:lock");
        assertThat(GuildLimits.RANK_LOCK_TTL_MS).isEqualTo(30_000);
        assertThat(GuildRanks.RENEW_EVERY_MS).isEqualTo(10_000);
    }

    // ------------------------------------------------------------------ 写

    @Test
    void 写分_全服榜区榜与区索引一段写_无符号成员_不拿锁() {
        write(BIG, 3, 0, 0);
        write(7, 0, 5, 0);
        assertThat(redis.zset(ALL)).containsOnlyKeys("9223372036854775813", "7");
        assertThat(redis.zset(zone(3))).containsOnlyKeys("9223372036854775813");
        assertThat(redis.sets.get(ZONES)).containsExactly("3"); // zone 0 只进全服榜，不进索引
        assertThat(redis.tryLockCalls).hasValue(0);
        assertThat(metrics.count(RankOp.ADD, RankOutcome.OK)).isEqualTo(2);
    }

    @Test
    void 乱序到的旧版本与解散之后迟到的写都被拒() {
        write(1001, 1, 500, 5);
        assertThat(ranks.writeVersioned(1001, 1, 300, 4, NOW, budget())).isFalse();
        assertThat(redis.zset(ALL)).containsEntry("1001", 500.0);
        assertThat(redis.zset(zone(1))).containsEntry("1001", 500.0);

        assertThat(ranks.disbandTombstone(1001, 1, NOW, budget())).isTrue();
        assertThat(ranks.writeVersioned(1001, 1, 999, 99, NOW + GuildRanks.TOMBSTONE_TTL_MS - 1, budget())).isFalse();
        assertThat(redis.zset(ALL)).isEmpty();
        assertThat(redis.zset(zone(1))).isEmpty();
        assertThat(redis.tryLockCalls).hasValue(0);
    }

    @Test
    void 解散_写过的每张区榜都摘_空掉的区退出索引_别的帮不动() {
        write(5003, 30, 100, 1);
        write(5003, 10, 100, 2); // 历史残留：同一帮出现在另一个区榜
        write(5004, 30, 200, 1);
        assertThat(ranks.disbandTombstone(5003, 0, NOW, budget())).isTrue();
        assertThat(redis.zset(ALL)).containsOnlyKeys("5004");
        assertThat(redis.zset(zone(30))).containsOnlyKeys("5004");
        assertThat(redis.zset(zone(10))).isEmpty();
        assertThat(redis.sets.get(ZONES)).containsExactly("30");
        assertThat(metrics.count(RankOp.REMOVE, RankOutcome.OK)).isEqualTo(1);
    }

    @Test
    void 解散_合服组里还没进索引的区榜也摘() {
        mergedZones = MergedZoneResolver.of(Map.of(1, 2));
        redis.put(zone(2), "5003", 1); // 读完索引之后别的副本才写进来的那一条
        assertThat(ranks.disbandTombstone(5003, 1, NOW, budget())).isTrue();
        assertThat(redis.zset(zone(2))).isEmpty();
    }

    @Test
    void 写与摘的Redis故障只记error_从不抛() {
        redis.fail("writeVersioned", 1);
        assertThat(ranks.writeVersioned(1, 1, 0, 0, NOW, budget())).isFalse();
        assertThat(metrics.count(RankOp.ADD, RankOutcome.ERROR)).isEqualTo(1);
        redis.fail("members", 1);
        assertThat(ranks.disbandTombstone(1, 1, NOW, budget())).isFalse();
        redis.fail("tombstoneRemove", 1);
        assertThat(ranks.disbandTombstone(1, 1, NOW, budget())).isFalse();
        assertThat(metrics.count(RankOp.REMOVE, RankOutcome.ERROR)).isEqualTo(2);
    }

    // ------------------------------------------------------------------ 重建

    @Test
    void 重建_线上的新分与快照之后建的帮会都留着_幽灵立墓碑() {
        write(2001, 1, 800, 10); // 快照之后又加了分
        write(2002, 1, 50, 1);   // 快照之后才建
        write(9999, 1, 10, 1);   // 已解散，库里没有
        inDb(2001, 1, 800, 10);
        inDb(2002, 1, 50, 1);
        inDb(2003, 2, 400, 3);
        RebuildResult result = ranks.rebuild(List.of(new VersionedScore(2001, 1, 600, 8), new VersionedScore(2003, 2, 400, 3)),
                this::authority, NOW);
        assertThat(result).isEqualTo(new RebuildResult(2, 2, 1));
        assertThat(redis.zset(ALL)).isEqualTo(Map.of("2001", 800.0, "2002", 50.0, "2003", 400.0));
        assertThat(redis.zset(zone(1))).isEqualTo(Map.of("2001", 800.0, "2002", 50.0));
        assertThat(redis.zset(zone(2))).isEqualTo(Map.of("2003", 400.0));
        assertThat(redis.sets.get(ZONES)).containsExactlyInAnyOrder("1", "2");
        assertThat(ranks.writeVersioned(9999, 1, 99, 99, NOW + 1, budget())).as("幽灵帮迟到的写").isFalse();
        awaitUnlocked();
        assertThat(metrics.count(RankOp.REBUILD, RankOutcome.OK)).isEqualTo(1);

        rechecks.clear();
        assertThat(rebuild().corrected()).isZero();
        assertThat(rechecks).as("榜与快照一致时不必回库").isEmpty();
    }

    @Test
    void 重建_放错区的条目搬回该在的区_不是帮会号的成员清掉() {
        write(7, 9, 3, 1);
        inDb(7, 1, 3, 1);
        redis.put(ALL, "x", 1);
        assertThat(rebuild()).isEqualTo(new RebuildResult(1, 1, 2));
        assertThat(redis.zset(ALL)).isEqualTo(Map.of("7", 3.0));
        assertThat(redis.zset(zone(1))).isEqualTo(Map.of("7", 3.0));
        assertThat(redis.zset(zone(9))).isEmpty();
        assertThat(redis.sets.get(ZONES)).containsExactly("1");
    }

    @Test
    void 重建_按最终区放_撤销合服之后重启回到原来的区() {
        inDb(11, 1, 10, 1);
        inDb(12, 2, 20, 1);
        inDb(13, 3, 30, 1);
        mergedZones = MergedZoneResolver.of(Map.of(1, 2, 2, 3));
        assertThat(rebuild().zones()).isEqualTo(1);
        assertThat(redis.zset(zone(3))).containsOnlyKeys("11", "12", "13");
        assertThat(redis.sets.get(ZONES)).containsExactly("3");

        mergedZones = MergedZoneResolver.of(Map.of(2, 3)); // 撤销 1 → 2
        assertThat(rebuild()).isEqualTo(new RebuildResult(3, 2, 1));
        assertThat(redis.zset(zone(1))).containsOnlyKeys("11");
        assertThat(redis.zset(zone(3))).containsOnlyKeys("12", "13");
        assertThat(redis.sets.get(ZONES)).containsExactlyInAnyOrder("1", "3");
    }

    @Test
    void 重建_库里没有帮会时清空全部榜() {
        write(1, 1, 50, 0);
        assertThat(rebuild()).isEqualTo(new RebuildResult(0, 0, 1));
        assertThat(redis.zset(ALL)).isEmpty();
        assertThat(redis.zset(zone(1))).isEmpty();
        assertThat(redis.sets).doesNotContainKey(ZONES);
    }

    @Test
    void 重建_跨批照样逐条合并() {
        for (int i = 1; i <= 2 * GuildRanks.BATCH + 1; i++) {
            inDb(i, i % 2 + 1, i, 1);
        }
        assertThat(rebuild()).isEqualTo(new RebuildResult(513, 2, 0));
        assertThat(redis.zset(ALL)).hasSize(513);
        assertThat(redis.zset(zone(1))).hasSize(256);
        assertThat(redis.zset(zone(2))).hasSize(257);
    }

    @Test
    void 重建_别的副本占着锁就等_等不到拒启() {
        inDb(9, 2, 4, 1);
        redis.strings.put(LOCK, "someone-else");
        assertThatThrownBy(this::rebuild).isInstanceOf(IllegalStateException.class).hasMessageContaining("maintenance lock");
        assertThat(metrics.count(RankOp.REBUILD, RankOutcome.LOCK_TIMEOUT)).isEqualTo(1);
        assertThat(redis.strings).containsEntry(LOCK, "someone-else");
        assertThat(redis.zset(ALL)).isEmpty();

        scheduler.schedule(() -> {
            synchronized (redis) {
                redis.strings.remove(LOCK);
            }
        }, 50, TimeUnit.MILLISECONDS);
        rebuild();
        assertThat(redis.zset(zone(2))).containsEntry("9", 4.0);
    }

    @Test
    void 重建_回库失败原样上抛_一条都不摘() {
        write(666, 1, 1, 1);
        assertThatThrownBy(() -> ranks.rebuild(List.of(), ids -> {
            throw new IllegalArgumentException("mysql down");
        }, NOW)).isInstanceOf(IllegalArgumentException.class).hasMessage("mysql down");
        assertThat(redis.zset(ALL)).containsOnlyKeys("666");
        assertThat(redis.zset(zone(1))).containsOnlyKeys("666");
        assertThat(metrics.count(RankOp.REBUILD, RankOutcome.ERROR)).isEqualTo(1);
        awaitUnlocked();
    }

    @Test
    void 持锁期间按间隔续期_放锁后停止() {
        write(1, 1, 1, 1);
        ranks(20).rebuild(List.of(), ids -> {
            pause(150);
            return List.of();
        }, NOW);
        int renewed = redis.renewCalls.get();
        assertThat(renewed).isGreaterThanOrEqualTo(3);
        pause(100);
        assertThat(redis.renewCalls.get()).isLessThanOrEqualTo(renewed + 1);
    }

    // ------------------------------------------------------------------ 合服折叠

    @Test
    void 折叠_连着合服的旧条目直达末端_旧榜与索引消失_搬完之后每轮不抢锁不回库() {
        write(1001, 1, 50, 2);
        write(1002, 2, 60, 1);
        write(1003, 3, 70, 1);
        inDb(1001, 1, 50, 2);
        inDb(1002, 2, 60, 1);
        inDb(1003, 3, 70, 1);
        mergedZones = MergedZoneResolver.of(Map.of(1, 2, 2, 3));
        assertThat(fold()).isEqualTo(2);
        assertThat(redis.zset(zone(3))).isEqualTo(Map.of("1001", 50.0, "1002", 60.0, "1003", 70.0));
        assertThat(redis.zsets).doesNotContainKeys(zone(1), zone(2));
        assertThat(redis.sets.get(ZONES)).containsExactly("3");
        assertThat(redis.zset(ALL)).hasSize(3);
        awaitUnlocked();

        redis.tryLockCalls.set(0);
        rechecks.clear();
        assertThat(fold()).isZero();
        assertThat(redis.tryLockCalls).hasValue(0);
        assertThat(rechecks).isEmpty();
    }

    @Test
    void 折叠_读库之后又写进源区的新分留给下一轮_已解散的不带过去() {
        write(1001, 1, 50, 2);
        write(1002, 1, 60, 1);
        inDb(1001, 1, 50, 2); // 1002 已解散
        mergedZones = MergedZoneResolver.of(Map.of(1, 2));
        GuildRanks stale = new GuildRanks(redis, REDIS_KEYS, scheduler, metrics, () -> MergedZoneResolver.of(Map.of()));
        int moved = ranks.foldMergedZones(ids -> {
            List<VersionedScore> rows = authority(ids);
            // 还没刷新映射的副本在读库与搬榜之间写进更新的分
            assertThat(stale.writeVersioned(1001, 1, 90, 3, NOW, budget())).isTrue();
            return rows;
        }, NOW, budget());
        assertThat(moved).as("只有已解散的那条被摘走").isEqualTo(1);
        assertThat(redis.zset(zone(1))).isEqualTo(Map.of("1001", 90.0));

        inDb(1001, 1, 90, 3);
        awaitUnlocked();
        assertThat(fold()).isEqualTo(1);
        assertThat(redis.zset(zone(1))).isEmpty();
        assertThat(redis.zset(zone(2))).isEqualTo(Map.of("1001", 90.0));
        assertThat(redis.zset(ALL)).isEqualTo(Map.of("1001", 90.0));
    }

    @Test
    void 折叠_别的副本正在搬就让开_Redis故障上抛且下一轮接着搬() {
        write(1001, 1, 50, 1);
        inDb(1001, 1, 50, 1);
        mergedZones = MergedZoneResolver.of(Map.of(1, 2));
        redis.strings.put(LOCK, "someone-else");
        assertThat(fold()).isZero();
        assertThat(redis.tryLockCalls).hasValue(1);
        assertThat(redis.zset(zone(1))).containsOnlyKeys("1001");
        redis.strings.remove(LOCK);

        redis.fail("removeZoneIfVersionAtMost", 1);
        assertThatThrownBy(this::fold).isInstanceOf(DependencyException.class);
        assertThat(redis.zset(zone(2))).as("先写后摘：中途失败两边都在").containsOnlyKeys("1001");
        assertThat(redis.zset(zone(1))).containsOnlyKeys("1001");
        awaitUnlocked();
        assertThat(fold()).isEqualTo(1);
        assertThat(redis.zset(zone(1))).isEmpty();
    }

    // ------------------------------------------------------------------ 读

    /** 移植基线 rank_page_test.go:18-66：超大页码为空，不会因乘法溢出重新读到前几名。 */
    @Test
    void 分页边界_uint32与int64溢出() {
        for (int zone : new int[] {0, 2}) {
            for (int i = 0; i < 6; i++) {
                redis.put(zone == 0 ? ALL : zone(zone), Integer.toString(101 + i), 60 - i * 10);
            }
            int maxUint32 = -1;
            assertPage(zone, 1, 4, List.of(101L, 102L, 103L, 104L), 1);
            assertPage(zone, 2, 4, List.of(105L, 106L), 5);
            assertPage(zone, 3, 4, List.of(), 0);
            assertPage(zone, 0, 4, List.of(), 0);
            assertPage(zone, 1, 0, List.of(), 0);
            assertPage(zone, 214748366, 20, List.of(), 0);
            assertPage(zone, maxUint32, maxUint32, List.of(), 0);
            assertPage(zone, 1, maxUint32, List.of(101L, 102L, 103L, 104L, 105L, 106L), 1);
        }
    }

    private void assertPage(int zone, int page, int size, List<Long> ids, int firstRank) {
        RankPage got = ranks.page(zone, page, size, budget());
        assertThat(got.total()).isEqualTo(6);
        assertThat(got.entries()).extracting(RankEntry::guildId).containsExactlyElementsOf(ids);
        for (int i = 0; i < got.entries().size(); i++) {
            assertThat(got.entries().get(i).rank()).isEqualTo(firstRank + i);
        }
        if (!ids.isEmpty()) {
            assertThat(got.entries().get(0).score()).isEqualTo(70 - 10 * (firstRank));
        }
    }

    @Test
    void 同分按成员串降序_9排在10前面() {
        for (long id : new long[] {10, 9, 100, BIG}) {
            write(id, 1, 0, 0);
        }
        assertThat(ranks.page(1, 1, 10, budget()).entries()).extracting(RankEntry::guildId)
                .containsExactly(BIG, 9L, 100L, 10L); // "9223…" > "9" > "100" > "10"
    }

    @Test
    void 单帮名次_在榜与不在榜() {
        write(BIG, 1, 77, 0);
        write(5, 1, 99, 0);
        assertThat(ranks.rankOf(BIG, 1, budget())).contains(new RankEntry(BIG, 77, 2));
        assertThat(ranks.rankOf(BIG, 0, budget())).contains(new RankEntry(BIG, 77, 2));
        assertThat(ranks.rankOf(BIG, 2, budget())).isEmpty();
        assertThat(ranks.rankOf(0, 1, budget())).isEmpty();
    }

    @Test
    void 合服之后原始区读写的都是最终区的榜() {
        mergedZones = MergedZoneResolver.of(Map.of(1, 2));
        write(1, 2, 10, 0);
        write(3, 1, 20, 0); // 被合走的区新建的帮会
        assertThat(redis.zset(zone(2))).containsOnlyKeys("1", "3");
        assertThat(ranks.page(1, 1, 10, budget())).isEqualTo(ranks.page(2, 1, 10, budget()));
        assertThat(ranks.rankOf(1, 1, budget())).contains(new RankEntry(1, 10, 2));
    }

    @Test
    void 读失败是依赖故障() {
        redis.fail("page", 1);
        assertThatThrownBy(() -> ranks.page(1, 1, 10, budget())).isInstanceOf(DependencyException.class);
        redis.fail("rank", 1);
        assertThatThrownBy(() -> ranks.rankOf(1, 1, budget())).isInstanceOf(DependencyException.class);
    }

    @Test
    void 分数与成员解析照基线() {
        assertThat(GuildRanks.toScore("60", "k")).isEqualTo(60);
        assertThat(GuildRanks.toScore("-1.5", "k")).isEqualTo(-1);
        assertThat(GuildRanks.toScore("1e+20", "k")).isEqualTo(Long.MAX_VALUE);
        assertThat(GuildRanks.toScore("9.2233720368547758e+18", "k")).isEqualTo(Long.MAX_VALUE);
        assertThat(GuildRanks.toScore("-inf", "k")).isEqualTo(Long.MIN_VALUE);
        assertThatThrownBy(() -> GuildRanks.toScore("abc", "k")).isInstanceOf(DependencyException.class);
        assertThat(GuildRanks.parseMember("18446744073709551615")).isEqualTo(-1L);
        assertThat(GuildRanks.parseMember("x")).isZero();
        assertThat(GuildRanks.parseMember("-1")).isZero();
    }

    /** 测试用：把排行维护的结局逐项计数。 */
    static final class RecordingRankMetrics implements GuildRankMetrics {

        private final Map<String, AtomicInteger> counts = new ConcurrentHashMap<>();

        @Override
        public void rankOp(RankOp op, RankOutcome outcome) {
            counts.computeIfAbsent(op.label() + "/" + outcome.label(), k -> new AtomicInteger()).incrementAndGet();
        }

        int count(RankOp op, RankOutcome outcome) {
            AtomicInteger n = counts.get(op.label() + "/" + outcome.label());
            return n == null ? 0 : n.get();
        }
    }
}
