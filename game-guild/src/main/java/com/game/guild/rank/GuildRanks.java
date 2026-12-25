package com.game.guild.rank;

import com.game.common.deadline.Deadline;
import com.game.common.deadline.Deadline.DependencyException;
import com.game.common.zone.MergedZoneResolver;
import com.game.discovery.RedisKeys;
import com.game.guild.rank.GuildRankMetrics.RankOp;
import com.game.guild.rank.GuildRankMetrics.RankOutcome;
import com.game.guild.rank.GuildRankRedis.RawPage;
import com.game.guild.rank.GuildRankRedis.RawRank;
import com.game.guild.rank.GuildRankRedis.ZoneRank;
import com.game.guild.rules.GuildLimits;
import com.game.guild.store.GuildStore.VersionedScore;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 帮会排行（基线 guild_repo.go 的 ZSET 部分；guild-spec §5、D16）。
 *
 * <p><b>数据</b>：权威分是 MySQL {@code guild.score}；Redis 是随时可以重建的读副本，玩家看到的就是它。区榜
 * {@code game:guild:{rank}:zone:<最终区>}、全服榜 {@code game:guild:{rank}:all}、区索引 {@code game:guild:{rank}:zones}（SET）。
 * 成员是帮会号的<b>无符号十进制</b>：Redis 对同分成员按成员串字典序降序排（{@code "9" > "10"}），两版同分顺序完全由这条规则决定（§5.8、N2）。
 *
 * <p><b>写</b>都是一段不拿锁的条件脚本：{@link #writeVersioned 按版本写}、{@link #disbandTombstone 立墓碑并摘榜}、按版本从一张区榜摘。
 * 旧版本和解散之后才到的写都被脚本拒绝，所以写分、解散、重建、折叠怎么交错都不会把榜写坏。
 *
 * <p><b>合服</b>：帮会行记的一直是原始区，榜按最终区放。刚合服时旧条目还留在被合走的区的键上，由 {@link #foldMergedZones} 搬过去；
 * 撤销合服之后重启一次，{@link #rebuild} 按当时的映射把条目放回原来的区。
 *
 * <p><b>维护锁</b>只用来让重建、折叠、各副本之间互斥，免得几个副本搬同一批条目；正确性不靠它，中途过期也没关系。
 *
 * <p><b>线程</b>：公开方法都在调用线程上阻塞（guild-worker，重建是启动线程；AGENTS.md §3），锁的续期在注入的调度器上异步进行。
 */
public final class GuildRanks {

    private static final Logger log = LoggerFactory.getLogger(GuildRanks.class);

    /** 持锁期间的续期间隔（D16：TTL 30 s，按 10 s 续期）。 */
    static final long RENEW_EVERY_MS = 10_000L;

    /** 启动期重建时每次等 Redis 的上限（基线没有上限；这里给一个宽松的界，免得启动永远卡住）。 */
    static final long REBUILD_CALL_TIMEOUT_MS = 10_000L;

    /** 重建与折叠一批处理的条目数：一次回库复核，一起发给 Redis 再一起等。 */
    static final int BATCH = 256;

    /** 解散墓碑保留时长（24 小时，对齐主仓 guild_ranking_architecture_zh.md）。 */
    public static final long TOMBSTONE_TTL_MS = 24L * 3_600_000L;

    /**
     * 按帮会号读 MySQL 里此刻的归属区、分数与版本；库里没有的帮会不在结果里。
     * 读不出来必须抛异常：当成「没有」会把活着的帮会从榜上摘掉。
     */
    @FunctionalInterface
    public interface RankAuthority {
        List<VersionedScore> current(List<Long> guildIds);
    }

    /**
     * 排行上的一条。
     *
     * @param rank 名次，1 起；按 uint32 语义（同基线 {@code uint32(start) + uint32(i) + 1}，回包直接 {@code setRank(int)}）
     * @param score 基线 {@code int64(z.Score)}：分数在 ZSET 里是 double，超过 2^53 丢精度（§5.8，照搬）
     */
    public record RankEntry(long guildId, long score, int rank) {
    }

    /**
     * 一页排行。
     *
     * @param total 榜长（ZCARD）；回包的 {@code total_count} 是 uint32，调用方 {@code (int) total} 即基线的 {@code uint32(total)}
     */
    public record RankPage(List<RankEntry> entries, long total) {

        public RankPage {
            entries = List.copyOf(entries);
        }
    }

    /**
     * 重建的结果（日志与断言用）。
     *
     * @param zones     有帮会的最终区数
     * @param corrected 从现有榜上摘走的条目数（已解散的、放错区的、不是帮会号的）
     */
    public record RebuildResult(int guilds, int zones, int corrected) {
    }

    private final GuildRankRedis redis;
    private final RedisKeys redisKeys;
    private final ScheduledExecutorService scheduler;
    private final GuildRankMetrics metrics;
    private final Supplier<MergedZoneResolver> mergedZones;
    private final long lockTtlMillis;
    private final long renewEveryMillis;
    private final long maxWaitMillis;
    private final long pollMillis;

    /**
     * @param keys        排行键的出处（带部署命名空间，装配方注入）
     * @param scheduler   维护锁续期用的调度器（装配方持有、负责关闭；可与缓存失效的后台调度器共用）
     * @param mergedZones 当前的合服映射（{@code MergedZoneCache::current}）
     */
    public GuildRanks(GuildRankRedis redis, RedisKeys keys, ScheduledExecutorService scheduler, GuildRankMetrics metrics,
                      Supplier<MergedZoneResolver> mergedZones) {
        this(redis, keys, scheduler, metrics, mergedZones, GuildLimits.RANK_LOCK_TTL_MS, RENEW_EVERY_MS,
                GuildLimits.RANK_LOCK_MAX_WAIT_MS, GuildLimits.RANK_LOCK_POLL_MS);
    }

    /** 单测用：可缩短锁 TTL / 续期 / 等锁上限。 */
    GuildRanks(GuildRankRedis redis, RedisKeys keys, ScheduledExecutorService scheduler, GuildRankMetrics metrics,
               Supplier<MergedZoneResolver> mergedZones, long lockTtlMillis, long renewEveryMillis, long maxWaitMillis, long pollMillis) {
        this.redis = redis;
        this.redisKeys = Objects.requireNonNull(keys, "keys");
        this.scheduler = scheduler;
        this.metrics = metrics;
        this.mergedZones = Objects.requireNonNull(mergedZones, "mergedZones");
        this.lockTtlMillis = lockTtlMillis;
        this.renewEveryMillis = renewEveryMillis;
        this.maxWaitMillis = maxWaitMillis;
        this.pollMillis = pollMillis;
    }

    // ------------------------------------------------------------------ 写（请求路径：失败只记日志，永不抛）

    /**
     * 按版本条件写分（建帮以 0 分、版本 0 入榜）：墓碑与 {@code score_version} 由脚本校验，乱序到的旧写与解散后迟到的写自动丢弃。
     * 失败只记 ERROR 与指标：权威分在 MySQL，缺的条目下次重建补上（§9.1 第 10 条）。
     *
     * @param zoneId 帮会行里的原始区；0 = 只进全服榜
     * @return 是否写了
     */
    public boolean writeVersioned(long guildId, int zoneId, long score, long scoreVersion, long nowMs, Deadline deadline) {
        String member = Long.toUnsignedString(guildId);
        try {
            boolean written = deadline.await(write(mergedZones.get(), new VersionedScore(guildId, zoneId, score, scoreVersion), nowMs),
                    "write guild rank " + member);
            metrics.rankOp(RankOp.ADD, RankOutcome.OK);
            return written;
        } catch (RuntimeException e) {
            metrics.rankOp(RankOp.ADD, RankOutcome.ERROR);
            log.error("[guild] guild rank not written, the next rebuild repairs it: guild={} zone={} version={}: {}", member,
                    Integer.toUnsignedString(zoneId), Long.toUnsignedString(scoreVersion), rootMessage(e));
            return false;
        }
    }

    /**
     * 立 24 小时墓碑并从全服榜与全部区榜摘掉（基线 RemoveGuildFromRank）。区索引列出了写过的每一张区榜；再带上帮会所在合服组的各区，
     * 挡住「读完索引之后、立墓碑之前」才写进新区榜的那一条。失败只记 ERROR 与指标，剩下的条目由下次重建清掉。
     *
     * @param zoneId 解散事务内读到的原始区（不能用缓存里可能陈旧的值）；0 = 不知道
     */
    public boolean disbandTombstone(long guildId, int zoneId, long nowMs, Deadline deadline) {
        String member = Long.toUnsignedString(guildId);
        try {
            Set<Integer> zones = rankedZones(deadline);
            if (zoneId != 0) {
                zones.addAll(mergedZones.get().memberZonesOf(zoneId));
            }
            boolean removed = deadline.await(bury(zones, member, nowMs), "remove disbanded guild from ranks " + member);
            metrics.rankOp(RankOp.REMOVE, removed ? RankOutcome.OK : RankOutcome.ERROR);
            return removed;
        } catch (RuntimeException e) {
            metrics.rankOp(RankOp.REMOVE, RankOutcome.ERROR);
            log.error("[guild] disbanded guild not removed from ranks, the next rebuild repairs it: guild={} zone={}: {}", member,
                    Integer.toUnsignedString(zoneId), rootMessage(e));
            return false;
        }
    }

    // ------------------------------------------------------------------ 重建与合服折叠

    /**
     * 启动时让全部榜与 MySQL 一致（基线 RebuildRanks，每次启动都跑，失败拒启）。逐条做条件写，不整键替换：线上写分不用等它，
     * 滚动重启时也盖不掉别的副本刚写进去的新分。
     * <ol>
     *   <li>快照的每一行按版本合并进它最终区的榜与全服榜；</li>
     *   <li>各榜上不在快照里、或者快照说不归这个区的条目，回库复核之后再处理（见 {@link #settle}）：快照之后才建的帮会留着，
     *       已解散的摘掉，放错区的搬走。合服、撤销合服之后重启一次就回到与映射一致。</li>
     * </ol>
     *
     * @param snapshot 全部帮会行
     * @throws IllegalStateException 等维护锁超时
     * @throws DependencyException   Redis 故障
     * @throws RuntimeException      {@code authority} 抛出的异常（原样）
     */
    public RebuildResult rebuild(List<VersionedScore> snapshot, RankAuthority authority, long nowMs) {
        Supplier<Deadline> bound = () -> Deadline.after(REBUILD_CALL_TIMEOUT_MS);
        Lease lease;
        try {
            lease = acquire(maxWaitMillis, bound);
        } catch (RuntimeException e) {
            metrics.rankOp(RankOp.REBUILD, RankOutcome.ERROR);
            throw e;
        }
        if (lease == null) {
            metrics.rankOp(RankOp.REBUILD, RankOutcome.LOCK_TIMEOUT);
            throw new IllegalStateException("guild ranks not rebuilt: the maintenance lock was still held after " + maxWaitMillis + " ms");
        }
        try (lease) {
            MergedZoneResolver zones = mergedZones.get();
            Map<String, Integer> homes = new HashMap<>();
            for (VersionedScore row : snapshot) {
                homes.put(Long.toUnsignedString(row.guildId()), zones.resolveFinalZone(row.zoneId()));
            }
            for (int from = 0; from < snapshot.size(); from += BATCH) {
                awaitAll(snapshot.subList(from, Math.min(from + BATCH, snapshot.size())).stream()
                        .map(row -> write(zones, row, nowMs)).toList(), bound, "merge guild rank snapshot");
            }
            Set<Integer> rankedZones = rankedZones(bound.get());
            List<Integer> ranks = new ArrayList<>(rankedZones);
            ranks.add(0);
            int corrected = 0;
            for (int rankZone : ranks) {
                List<String> suspects = new ArrayList<>(bound.get().await(redis.allMembers(rankKey(rankZone)), "read guild rank members"));
                suspects.removeIf(member -> {
                    Integer home = homes.get(member);
                    return home != null && (rankZone == 0 || home == rankZone);
                });
                corrected += settle(zones, rankedZones, rankZone, suspects, authority, nowMs, bound);
            }
            metrics.rankOp(RankOp.REBUILD, RankOutcome.OK);
            return new RebuildResult(snapshot.size(), (int) homes.values().stream().filter(zone -> zone != 0).distinct().count(), corrected);
        } catch (RuntimeException e) {
            metrics.rankOp(RankOp.REBUILD, RankOutcome.ERROR);
            throw e;
        }
    }

    /**
     * 把已被合走的区的旧榜逐条搬进最终区（基线 FoldMergedZoneRanks）：合服不改帮会行，合服之前写的条目还留在源区的键上，没有人再读它。
     * 搬完之前源区的帮会不在最终区的榜上，所以每个副本每一轮都调用。没有旧榜时每个源区只读一次空榜，不去抢维护锁。
     *
     * @return 搬走的条目数；别的副本正在搬 → 0，下一轮再看
     * @throws DependencyException Redis 故障或预算用完；已搬的不受影响，下一轮接着搬
     */
    public int foldMergedZones(RankAuthority authority, long nowMs, Deadline deadline) {
        MergedZoneResolver zones = mergedZones.get();
        Map<Integer, List<String>> leftBehind = new HashMap<>();
        for (int source : zones.rawMappings().keySet()) {
            Set<String> members = deadline.await(redis.allMembers(rankKey(source)), "read rank of a merged zone");
            if (!members.isEmpty()) {
                leftBehind.put(source, List.copyOf(members));
            }
        }
        if (leftBehind.isEmpty()) {
            return 0;
        }
        Supplier<Deadline> bound = () -> deadline;
        try (Lease lease = acquire(0, bound)) {
            if (lease == null) {
                return 0;
            }
            Set<Integer> rankedZones = rankedZones(deadline);
            int moved = 0;
            for (Map.Entry<Integer, List<String>> source : leftBehind.entrySet()) {
                moved += settle(zones, rankedZones, source.getKey(), source.getValue(), authority, nowMs, bound);
            }
            return moved;
        }
    }

    /**
     * 按 MySQL 现状处理一张榜上的可疑条目：库里没有的立墓碑并从所有榜摘掉；还在的按当前版本写进它该在的区，不归这张榜的再从这里摘。
     * 先写后摘，中途失败时条目最多两边都在，不会两边都没有；按读到的版本摘，读库之后又写进来的新分留给下一轮。
     *
     * @param rankZone 这张榜的区；0 = 全服榜
     * @return 从这张榜摘走的条目数
     */
    private int settle(MergedZoneResolver zones, Set<Integer> rankedZones, int rankZone, List<String> suspects, RankAuthority authority,
                       long nowMs, Supplier<Deadline> bound) {
        int removed = 0;
        for (int from = 0; from < suspects.size(); from += BATCH) {
            List<String> batch = suspects.subList(from, Math.min(from + BATCH, suspects.size()));
            Map<String, VersionedScore> current = new HashMap<>();
            for (VersionedScore row : authority.current(batch.stream().map(GuildRanks::parseMember).filter(id -> id != 0).toList())) {
                current.put(Long.toUnsignedString(row.guildId()), row);
            }
            awaitAll(current.values().stream().map(row -> write(zones, row, nowMs)).toList(), bound, "write rechecked guild ranks");
            List<CompletionStage<Boolean>> removals = new ArrayList<>();
            for (String member : batch) {
                VersionedScore row = current.get(member);
                if (row == null) {
                    removals.add(bury(rankedZones, member, nowMs));
                } else if (rankZone != 0 && zones.resolveFinalZone(row.zoneId()) != rankZone) {
                    removals.add(redis.removeZoneIfVersionAtMost(redisKeys.guildRankVersions(), redisKeys.guildRankZones(),
                            zoneRank(rankZone), row.scoreVersion(), member));
                }
            }
            awaitAll(removals, bound, "remove rechecked guild ranks");
            removed += (int) removals.stream().filter(done -> done.toCompletableFuture().join()).count();
        }
        return removed;
    }

    private CompletionStage<Boolean> write(MergedZoneResolver zones, VersionedScore row, long nowMs) {
        int zone = zones.resolveFinalZone(row.zoneId());
        return redis.writeVersioned(redisKeys.guildRankVersions(), redisKeys.guildRankTombstones(), redisKeys.guildRankAll(),
                redisKeys.guildRankZones(), zone == 0 ? null : zoneRank(zone), nowMs, row.scoreVersion(), Long.toString(row.score()),
                Long.toUnsignedString(row.guildId()));
    }

    private CompletionStage<Boolean> bury(Collection<Integer> zones, String member, long nowMs) {
        return redis.tombstoneRemove(redisKeys.guildRankVersions(), redisKeys.guildRankTombstones(), redisKeys.guildRankAll(),
                redisKeys.guildRankZones(), zones.stream().map(this::zoneRank).toList(), nowMs, nowMs + TOMBSTONE_TTL_MS, TOMBSTONE_TTL_MS,
                member);
    }

    /** 区索引里的区，可改。 */
    private Set<Integer> rankedZones(Deadline deadline) {
        return parseZones(deadline.await(redis.members(redisKeys.guildRankZones()), "read guild rank zones"));
    }

    private ZoneRank zoneRank(int zone) {
        return new ZoneRank(redisKeys.guildRankZone(zone), Integer.toUnsignedString(zone));
    }

    /** {@code zone} 的区榜；0 = 全服榜。 */
    private String rankKey(int zone) {
        return zone == 0 ? redisKeys.guildRankAll() : redisKeys.guildRankZone(zone);
    }

    // ------------------------------------------------------------------ 读（失败抛 DependencyException）

    /**
     * 一页排行（基线 GetGuildRankPage）：{@code zoneId} ≠ 0 读它最终区的榜、否则全服榜；一段只读 Lua 同时取
     * {@code ZCARD} 与 {@code ZREVRANGE WITHSCORES}（基线两条命令，结果相同且总数与本页一致）。
     *
     * <p>{@code page} / {@code pageSize} 按 uint32 看，夹取与缺省值（0 → 20 / 1、客户端夹到 50）是调用方的事（§5.6）；这里照基线：
     * total、page、size 任一为 0 → 空页；{@code start = (page−1)×size} 按 <b>uint64</b> 算（不会环绕回榜首，rank_page_test.go），
     * {@code start ≥ total} → 空页；名次 = start + i + 1。成员解析失败得 0（基线忽略 ParseUint 的错误）。
     *
     * @throws DependencyException Redis 故障或预算用完
     */
    public RankPage page(int zoneId, int page, int pageSize, Deadline deadline) {
        String key = rankKey(mergedZones.get().resolveFinalZone(zoneId));
        long p = Integer.toUnsignedLong(page);
        long size = Integer.toUnsignedLong(pageSize);
        long start = p == 0 ? 0 : (p - 1) * size; // ≤ (2^32−2)(2^32−1) < 2^64：按无符号看不溢出
        long effectiveSize = p == 0 ? 0 : size;   // 页码为 0 只要总数
        RawPage raw = deadline.await(redis.page(key, Long.toUnsignedString(start), effectiveSize), "read guild rank " + key);
        List<RankEntry> entries = new ArrayList<>(raw.members().size());
        for (int i = 0; i < raw.members().size(); i++) {
            entries.add(new RankEntry(parseMember(raw.members().get(i)), toScore(raw.scores().get(i), key),
                    (int) (start + i + 1)));
        }
        return new RankPage(entries, raw.total());
    }

    /**
     * 单帮名次（基线 GetGuildRank）：一段只读 Lua 同时取 {@code ZREVRANK} 与 {@code ZSCORE}（D16：基线两步之间条目被删
     * 会让 ZSCORE 回 nil 被当成故障，§9.1 第 8 条；合并后该竞态答「未上榜」）。不在榜上为 empty（调用方回 14007）。
     *
     * @throws DependencyException Redis 故障或预算用完
     */
    public Optional<RankEntry> rankOf(long guildId, int zoneId, Deadline deadline) {
        String key = rankKey(mergedZones.get().resolveFinalZone(zoneId));
        RawRank raw = deadline.await(redis.rank(key, Long.toUnsignedString(guildId)), "read guild rank position " + key);
        if (raw == null) {
            return Optional.empty();
        }
        return Optional.of(new RankEntry(guildId, toScore(raw.score(), key), (int) (raw.index() + 1)));
    }

    // ------------------------------------------------------------------ 维护锁

    /** 持有中的维护锁：关闭时停续期、按令牌异步释放（失败只记日志，同基线 guild_repo.go:800-806）。 */
    private final class Lease implements AutoCloseable {

        final String token;
        private final AtomicBoolean closed = new AtomicBoolean();
        private volatile ScheduledFuture<?> renewal;

        Lease(String token) {
            this.token = token;
        }

        void startRenewal() {
            try {
                renewal = scheduler.scheduleAtFixedRate(this::renew, renewEveryMillis, renewEveryMillis,
                        TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException e) {
                log.warn("[guild] the rank lock renewal scheduler is closed, holding the lock without renewal, ttl={} ms", lockTtlMillis);
            }
        }

        private void renew() {
            if (closed.get()) {
                return;
            }
            try {
                call(() -> redis.renewLock(redisKeys.guildRankLock(), token, lockTtlMillis)).whenComplete((held, error) -> {
                    if (error != null) {
                        log.warn("[guild] guild rank maintenance lock not renewed, retrying next period: {}", rootMessage(error));
                    } else if (!Boolean.TRUE.equals(held) && !closed.get()) {
                        log.warn("[guild] guild rank maintenance lock lost while held, another replica may repeat the same work");
                        cancelRenewal();
                    }
                });
            } catch (RuntimeException e) {
                log.warn("[guild] guild rank maintenance lock renewal failed, retrying next period: {}", rootMessage(e));
            }
        }

        private void cancelRenewal() {
            ScheduledFuture<?> task = renewal;
            if (task != null) {
                task.cancel(false);
            }
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            cancelRenewal();
            releaseQuietly(token);
        }
    }

    /**
     * 取维护锁并开始续期：每 {@code pollMillis} 试一次，最多等 {@code waitMillis}（至少试一次）。超时 → null；
     * Redis 报错 → {@link DependencyException}（不再重试，同基线）。抢锁的命令等超时或失败时它可能其实已经成功，所以先按令牌异步释放一次，
     * 免得白占 30 s。
     */
    private Lease acquire(long waitMillis, Supplier<Deadline> bound) {
        String token = UUID.randomUUID().toString();
        long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
        while (true) {
            boolean acquired;
            try {
                acquired = Boolean.TRUE.equals(bound.get().await(
                        call(() -> redis.tryLock(redisKeys.guildRankLock(), token, lockTtlMillis)), "take the guild rank maintenance lock"));
            } catch (DependencyException e) {
                releaseQuietly(token);
                throw e;
            }
            if (acquired) {
                Lease lease = new Lease(token);
                lease.startRenewal();
                return lease;
            }
            long left = until - System.nanoTime();
            if (left <= 0) {
                return null;
            }
            try {
                Thread.sleep(Math.max(1, Math.min(pollMillis, TimeUnit.NANOSECONDS.toMillis(left))));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new DependencyException("interrupted while waiting for the guild rank maintenance lock", e);
            }
        }
    }

    private void releaseQuietly(String token) {
        call(() -> redis.unlock(redisKeys.guildRankLock(), token)).whenComplete((released, error) -> {
            if (error != null) {
                log.error("[guild] guild rank maintenance lock not released, it expires after at most {} ms: {}", lockTtlMillis,
                        rootMessage(error));
            }
        });
    }

    // ------------------------------------------------------------------ 工具

    /** 一批一起发、一起等：逐条等的话，几万个帮会要多花几十秒在往返上。 */
    private static void awaitAll(List<CompletionStage<Boolean>> batch, Supplier<Deadline> bound, String what) {
        bound.get().await(CompletableFuture.allOf(batch.stream().map(CompletionStage::toCompletableFuture)
                .toArray(CompletableFuture[]::new)), what);
    }

    /** 把同步抛出的异常折成失败的 future（Redis 实现 / 假实现都可能同步抛）。 */
    private static <T> CompletableFuture<T> call(Supplier<CompletionStage<T>> op) {
        try {
            return op.get().toCompletableFuture();
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    /** 区索引成员 → zone（无符号十进制；解不开的记 WARN 跳过——索引只由本类写，出现即说明被外部改过）。 */
    private static Set<Integer> parseZones(Set<String> members) {
        Set<Integer> zones = new TreeSet<>(Integer::compareUnsigned);
        for (String member : members) {
            try {
                int zone = Integer.parseUnsignedInt(member);
                if (zone != 0) {
                    zones.add(zone);
                }
            } catch (NumberFormatException e) {
                log.warn("[guild] unreadable zone in the guild rank index, skipped: {}", member);
            }
        }
        return zones;
    }

    /** 成员 → 帮会号（基线 {@code strconv.ParseUint} 的错误被忽略，得 0；§9.1 第 9 条照搬）。 */
    static long parseMember(String member) {
        try {
            return Long.parseUnsignedLong(member);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * ZSET 分数原串 → int64（基线 {@code int64(z.Score)}）。Redis 回的是 double 的十进制（可能带指数）；{@code inf} / {@code -inf}
     * 照 Go 的 ParseFloat 接受。Java 的 {@code (long) double} 对超出 int64 的值饱和，Go 在 amd64 上得 MinInt64——分数来源只有 int64，
     * 不会出现。解不开 → {@link DependencyException}（Redis 回了不是数字的东西）。
     */
    static long toScore(String raw, String key) {
        String text = raw.trim();
        double value;
        switch (text.toLowerCase(Locale.ROOT)) {
            case "inf", "+inf" -> value = Double.POSITIVE_INFINITY;
            case "-inf" -> value = Double.NEGATIVE_INFINITY;
            default -> {
                try {
                    value = Double.parseDouble(text);
                } catch (NumberFormatException e) {
                    throw new DependencyException("unreadable score in guild rank " + key + ": " + raw, e);
                }
            }
        }
        return (long) value;
    }

    private static String rootMessage(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return e.getMessage() + (root == e ? "" : ": " + root);
    }
}
