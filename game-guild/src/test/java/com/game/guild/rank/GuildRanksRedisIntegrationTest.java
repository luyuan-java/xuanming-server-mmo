package com.game.guild.rank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.common.GameNamespace;
import com.game.common.deadline.Deadline;
import com.game.common.zone.MergedZoneResolver;
import com.game.discovery.RedisKeys;
import com.game.guild.rank.GuildRankMetrics.RankOp;
import com.game.guild.rank.GuildRankMetrics.RankOutcome;
import com.game.guild.rank.GuildRanks.RankEntry;
import com.game.guild.rank.GuildRanks.RankPage;
import com.game.guild.rank.GuildRanks.RebuildResult;
import com.game.guild.rank.GuildRanksTest.RecordingRankMetrics;
import com.game.guild.store.GuildStore.VersionedScore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.redisson.Redisson;
import org.redisson.api.RScoredSortedSet;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.redisson.config.Config;

/**
 * 排行脚本在真 Redis 上的行为（guild-spec §11.4；移植 rank_page_test.go、rank_zone_integration_test.go:120-182；
 * 缺省跳过：{@code -Dgame.it.redis=redis://127.0.0.1:6379}）。规则本身在 {@link GuildRanksTest}，这里只证明 Lua 与 Redis 的语义对得上。
 *
 * <p>用 DB 10。排行的键是全服单例（{@code game:guild:{rank}:*}），本类每个用例前后只删这一组键与本类用到的区榜，不 FLUSHDB。
 */
@EnabledIfSystemProperty(named = "game.it.redis", matches = ".+")
class GuildRanksRedisIntegrationTest {

    private static final RedisKeys REDIS_KEYS = new RedisKeys(GameNamespace.of("game"));

    private static final int DB = 10;
    private static final long NOW = 1_700_000_000_000L;
    private static final int[] ZONES = {2, 10, 11, 20, 21, 30, -1};
    private static RedissonClient redis;

    private final RecordingRankMetrics metrics = new RecordingRankMetrics();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private volatile MergedZoneResolver mergedZones = MergedZoneResolver.of(Map.of());
    private GuildRanks ranks;

    @BeforeAll
    static void connect() {
        Config config = new Config();
        config.useSingleServer().setAddress(System.getProperty("game.it.redis")).setDatabase(DB);
        redis = Redisson.create(config);
    }

    @AfterAll
    static void disconnect() {
        wipe();
        redis.shutdown();
    }

    @BeforeEach
    void setUp() {
        wipe();
        ranks = new GuildRanks(new RedissonGuildRankRedis(redis), REDIS_KEYS, scheduler, metrics, () -> mergedZones);
    }

    @AfterEach
    void tearDown() {
        scheduler.shutdownNow();
        wipe();
    }

    /** 只删排行这一组键。 */
    private static void wipe() {
        List<String> keys = new ArrayList<>(List.of(REDIS_KEYS.guildRankAll(), REDIS_KEYS.guildRankZones(), REDIS_KEYS.guildRankLock(),
                REDIS_KEYS.guildRankVersions(), REDIS_KEYS.guildRankTombstones()));
        for (int zone : ZONES) {
            keys.add(REDIS_KEYS.guildRankZone(zone));
        }
        redis.getKeys().delete(keys.toArray(String[]::new));
    }

    private static Deadline budget() {
        return Deadline.after(3_000);
    }

    private GuildRanks ranks(long lockTtlMillis, long renewEveryMillis, long maxWaitMillis) {
        return new GuildRanks(new RedissonGuildRankRedis(redis), REDIS_KEYS, scheduler, metrics, () -> mergedZones, lockTtlMillis,
                renewEveryMillis, maxWaitMillis, 20);
    }

    private boolean write(long guildId, int zoneId, long score, long version) {
        return ranks.writeVersioned(guildId, zoneId, score, version, NOW, budget());
    }

    private static RScoredSortedSet<String> zset(String key) {
        return redis.getScoredSortedSet(key, StringCodec.INSTANCE);
    }

    private static Double score(String key, long guildId) {
        return zset(key).getScore(Long.toUnsignedString(guildId));
    }

    private static Set<String> rankedZones() {
        return redis.<String>getSet(REDIS_KEYS.guildRankZones(), StringCodec.INSTANCE).readAll();
    }

    private static void awaitUnlocked() throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (redis.getBucket(REDIS_KEYS.guildRankLock()).isExists()) {
            if (System.nanoTime() > until) {
                throw new AssertionError("锁没有被释放");
            }
            Thread.sleep(2);
        }
    }

    @Test
    void 建帮以0分进全服榜区榜与区索引_成员是无符号十进制() {
        long big = Long.MIN_VALUE + 9;
        assertThat(write(big, 2, 0, 0)).isTrue();
        assertThat(zset(REDIS_KEYS.guildRankAll()).getScore("9223372036854775817")).isEqualTo(0.0);
        assertThat(zset(REDIS_KEYS.guildRankZone(2)).getScore("9223372036854775817")).isEqualTo(0.0);
        assertThat(rankedZones()).containsExactly("2");
        assertThat(ranks.rankOf(big, 2, budget())).contains(new RankEntry(big, 0, 1));
        assertThat(ranks.page(2, 1, 20, budget())).isEqualTo(new RankPage(List.of(new RankEntry(big, 0, 1)), 1));
        // 分数按 int64 十进制写入，Redis 取最近的 double（同基线 float64(score)）
        assertThat(write(big, 2, Long.MAX_VALUE, 1)).isTrue();
        assertThat(ranks.rankOf(big, 2, budget()).orElseThrow().score()).isEqualTo(Long.MAX_VALUE);
        assertThat(write(big, 2, -123_456_789_012L, 2)).isTrue();
        assertThat(ranks.rankOf(big, 0, budget()).orElseThrow().score()).isEqualTo(-123_456_789_012L);
        // zone 0 只进全服榜，不进区索引
        assertThat(write(77, 0, 3, 0)).isTrue();
        assertThat(score(REDIS_KEYS.guildRankAll(), 77)).isEqualTo(3.0);
        assertThat(rankedZones()).containsExactly("2");
        assertThat(ranks.rankOf(77, 2, budget())).isEmpty();
        assertThat(metrics.count(RankOp.ADD, RankOutcome.OK)).isEqualTo(4);
    }

    @Test
    void 旧版本写不进来() {
        assertThat(write(5, 2, 500, 10)).isTrue();
        assertThat(write(5, 2, 300, 9)).as("版本按数字比，不按字符串比").isFalse();
        assertThat(score(REDIS_KEYS.guildRankZone(2), 5)).isEqualTo(500.0);
        assertThat(score(REDIS_KEYS.guildRankAll(), 5)).isEqualTo(500.0);
        assertThat(write(5, 2, 700, 11)).isTrue();
        assertThat(score(REDIS_KEYS.guildRankZone(2), 5)).isEqualTo(700.0);
    }

    /** rank_page_test.go:18-66：超大页码为空，不会因乘法溢出重新读到前几名。 */
    @Test
    void 分页边界_uint32与int64溢出() {
        for (int i = 0; i < 6; i++) {
            write(101 + i, 2, 60 - i * 10, 0);
        }
        int max = -1;
        for (int zone : new int[] {0, 2}) {
            assertPage(zone, 1, 4, List.of(101L, 102L, 103L, 104L), 1);
            assertPage(zone, 2, 4, List.of(105L, 106L), 5);
            assertPage(zone, 3, 4, List.of(), 0);
            assertPage(zone, 0, 4, List.of(), 0);
            assertPage(zone, 1, 0, List.of(), 0);
            assertPage(zone, 214748366, 20, List.of(), 0);
            assertPage(zone, max, max, List.of(), 0);
            assertPage(zone, 1, max, List.of(101L, 102L, 103L, 104L, 105L, 106L), 1);
        }
        assertThat(ranks.page(30, 1, 20, budget())).isEqualTo(new RankPage(List.of(), 0));
    }

    private void assertPage(int zone, int page, int size, List<Long> ids, int firstRank) {
        RankPage got = ranks.page(zone, page, size, budget());
        assertThat(got.total()).isEqualTo(6);
        assertThat(got.entries()).extracting(RankEntry::guildId).containsExactlyElementsOf(ids);
        for (int i = 0; i < got.entries().size(); i++) {
            assertThat(got.entries().get(i).rank()).isEqualTo(firstRank + i);
            assertThat(got.entries().get(i).score()).isEqualTo(70 - 10L * (firstRank + i));
        }
    }

    @Test
    void 同分按成员串降序_与基线一致() {
        for (long id : new long[] {10, 9, 100, Long.MIN_VALUE + 9}) {
            write(id, 2, 0, 0);
        }
        assertThat(ranks.page(2, 1, 10, budget()).entries()).extracting(RankEntry::guildId)
                .containsExactly(Long.MIN_VALUE + 9, 9L, 100L, 10L);
        assertThat(ranks.rankOf(9, 2, budget()).orElseThrow().rank()).isEqualTo(2);
    }

    /** rank_zone_integration_test.go:120：调用方拿着陈旧的源 zone 清榜，权威区榜里的条目也必须消失。 */
    @Test
    void 解散_陈旧提示区也能从权威区榜移除_空榜退出索引_迟到的写进不来_别的帮原封不动() {
        long guild = 5001;
        int sourceZone = 10;
        int targetZone = 20;
        write(guild, targetZone, 999, 3);
        write(5002, 21, 1, 0);
        write(5004, targetZone, 200, 0);
        zset(REDIS_KEYS.guildRankZone(sourceZone)).add(999, "5001"); // 历史残留，索引里没有
        assertThat(ranks.disbandTombstone(guild, sourceZone, NOW, budget())).isTrue();
        for (String key : List.of(REDIS_KEYS.guildRankAll(), REDIS_KEYS.guildRankZone(targetZone), REDIS_KEYS.guildRankZone(sourceZone))) {
            assertThat(score(key, guild)).as(key).isNull();
        }
        assertThat(score(REDIS_KEYS.guildRankZone(targetZone), 5004)).isEqualTo(200.0);
        assertThat(write(guild, targetZone, 1_000, 99)).as("解散之后才到的写").isFalse();
        assertThat(ranks.rankOf(guild, targetZone, budget())).isEmpty();
        assertThat(redis.getKeys().remainTimeToLive(REDIS_KEYS.guildRankTombstones()))
                .isBetween(GuildRanks.TOMBSTONE_TTL_MS - 60_000, GuildRanks.TOMBSTONE_TTL_MS);

        assertThat(ranks.disbandTombstone(5002, 21, NOW, budget())).isTrue();
        assertThat(rankedZones()).as("21 区已经没有帮会").containsExactly("20");
    }

    @Test
    void 重建_合并快照_清掉幽灵_放错区的搬走_别的副本刚写的新分不动() throws Exception {
        write(666, 21, 999, 0);  // 幽灵：MySQL 里已没有
        write(1, 11, 5, 0);      // 旧值
        write(2, 30, 7, 0);      // 库里在 11 区
        write(3, 11, 8_888, 9);  // 快照之后别的副本写的新分
        List<VersionedScore> snapshot = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            snapshot.add(new VersionedScore(1 + i, i % 2 == 0 || i == 1 ? 11 : -1, 1_000 - i, 1));
        }
        assertThat(ranks.rebuild(snapshot, ids -> snapshot.stream().filter(row -> ids.contains(row.guildId())).toList(), NOW))
                .isEqualTo(new RebuildResult(300, 2, 2));
        assertThat(zset(REDIS_KEYS.guildRankAll()).size()).isEqualTo(300);
        assertThat(score(REDIS_KEYS.guildRankAll(), 666)).isNull();
        assertThat(score(REDIS_KEYS.guildRankZone(11), 1)).isEqualTo(1_000.0);
        assertThat(score(REDIS_KEYS.guildRankZone(11), 2)).isEqualTo(999.0);
        assertThat(score(REDIS_KEYS.guildRankZone(11), 3)).isEqualTo(8_888.0);
        assertThat(zset(REDIS_KEYS.guildRankZone(-1)).size()).isEqualTo(149);
        assertThat(rankedZones()).as("搬空的 21 与 30 不留在索引里").containsExactlyInAnyOrder("11", "4294967295");
        for (String key : List.of(REDIS_KEYS.guildRankAll(), REDIS_KEYS.guildRankZone(11), REDIS_KEYS.guildRankVersions())) {
            assertThat(redis.getKeys().remainTimeToLive(key)).as(key).isEqualTo(-1L);
        }
        awaitUnlocked();
        assertThat(metrics.count(RankOp.REBUILD, RankOutcome.OK)).isEqualTo(1);
    }

    @Test
    void 合服折叠把旧榜搬进最终区_撤销后重建放回原区() throws Exception {
        write(5, 10, 50, 1);
        write(6, 20, 60, 1);
        List<VersionedScore> rows = List.of(new VersionedScore(5, 10, 50, 1), new VersionedScore(6, 20, 60, 1));
        GuildRanks.RankAuthority authority = ids -> rows.stream().filter(row -> ids.contains(row.guildId())).toList();

        mergedZones = MergedZoneResolver.of(Map.of(10, 20));
        assertThat(ranks.foldMergedZones(authority, NOW, budget())).isEqualTo(1);
        assertThat(rankedZones()).containsExactly("20");
        assertThat(ranks.page(10, 1, 10, budget()).entries()).as("源区的人看到的是合并后的榜").extracting(RankEntry::guildId)
                .containsExactly(6L, 5L);
        assertThat(ranks.foldMergedZones(authority, NOW, budget())).isZero();
        awaitUnlocked();

        mergedZones = MergedZoneResolver.of(Map.of());
        assertThat(ranks.rebuild(rows, authority, NOW)).isEqualTo(new RebuildResult(2, 2, 1));
        assertThat(ranks.page(10, 1, 10, budget()).entries()).extracting(RankEntry::guildId).containsExactly(5L);
        assertThat(ranks.page(20, 1, 10, budget()).entries()).extracting(RankEntry::guildId).containsExactly(6L);
        assertThat(rankedZones()).containsExactlyInAnyOrder("10", "20");
    }

    @Test
    void 维护锁靠续期一直持有_别的副本重建不了_放锁后可以() throws Exception {
        write(666, 2, 1, 0); // 库里没有的条目，让重建走到回库复核
        GuildRanks other = ranks(30_000, 10_000, 200);
        List<Long> checked = new ArrayList<>();
        ranks(300, 100, 5_000).rebuild(List.of(), ids -> {
            try {
                Thread.sleep(900); // 远超 300 ms 的锁 TTL
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            assertThat(redis.getBucket(REDIS_KEYS.guildRankLock()).remainTimeToLive()).isBetween(1L, 300L);
            assertThatThrownBy(() -> other.rebuild(List.of(), none -> List.of(), NOW)).isInstanceOf(IllegalStateException.class);
            checked.addAll(ids);
            return List.of();
        }, NOW);
        assertThat(checked).containsExactly(666L);
        assertThat(metrics.count(RankOp.REBUILD, RankOutcome.LOCK_TIMEOUT)).isEqualTo(1);
        awaitUnlocked();
        assertThat(other.rebuild(List.of(), none -> List.of(), NOW)).isEqualTo(new RebuildResult(0, 0, 0));
    }

    @Test
    void 持锁实例崩溃后最多卡一个TTL() {
        redis.<String>getBucket(REDIS_KEYS.guildRankLock(), StringCodec.INSTANCE).set("crashed-instance", Duration.ofMillis(300));
        long started = System.nanoTime();
        assertThat(ranks.rebuild(List.of(), none -> List.of(), NOW)).isEqualTo(new RebuildResult(0, 0, 0));
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isBetween(150L, 2_000L);
    }

    @Test
    void 单帮名次一段脚本_不在榜答空() {
        write(5, 2, 99, 0);
        write(6, 2, 77, 0);
        assertThat(ranks.rankOf(6, 2, budget())).contains(new RankEntry(6, 77, 2));
        assertThat(ranks.rankOf(6, 30, budget())).isEmpty();
        assertThat(ranks.rankOf(0, 2, budget())).isEmpty();
    }
}
