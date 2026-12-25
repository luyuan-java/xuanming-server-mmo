package com.game.match.spectate;

import com.game.api.match.MatchBudgets;
import com.game.common.deadline.Deadline;
import com.game.common.release.ReleaseTrack;
import com.game.match.metrics.MatchMetrics;
import com.game.match.metrics.MatchMetrics.IndexEviction;
import com.game.match.metrics.MatchMetrics.ListResult;
import com.game.match.metrics.MatchMetrics.WatchAnomaly;
import com.game.match.spectate.SpectateStore.Eviction;
import com.game.match.spectate.SpectateStore.Record;
import com.game.match.spectate.SpectateStore.Scored;
import com.game.proto.match.BattleWatchSummary;
import com.game.proto.match.ListWatchableBattlesResponse;
import com.game.proto.match.MatchMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 164 ListWatchableBattles 的流程（spectate-spec §3.3、§4.5；基线 {@code listwatchablebattleslogic.go}）：此刻可以观战的至多 {@code limit} 场，
 * 逐条读落点记录组成摘要。只读接口：<b>不看身份、不做互斥</b>（BW4：排队中、战斗中的玩家也能浏览，互斥在 163 时才强制）。
 *
 * <p><b>一页在本副本留 1 秒</b>（{@link #PAGE_TTL_MS}；Go {@code svc.SpectateLobbyCache} 同值）：谁来看都是同一页，所以按条数缓存组好的应答，过期后同一时刻
 * 只有一个请求回源，读量与点大厅的人数无关。读索引失败不缓存，下一个请求马上重试。
 *
 * <p>回源一次的步骤：
 * <ol>
 *   <li>{@link SpectateStore#list}：取分数（{@code created_at_ms}）最高的 {@code limit} 个成员与 Redis 时间。<b>失败 → 信封 1003</b>
 *       （{@link Result.IndexUnavailable}）：空列表在客户端等同于「当前没有可观战的战斗」，不能拿它冒充故障。</li>
 *   <li>三段依次填：赛事局（{@link #featuredBattles}，带 {@code featured}，后标记的在前）→ 正式高段排位（按巅峰分降序，至多半页且不少于
 *       {@value #RANKED_MIN_SEATS} 席）→ 普通局（按索引的次序：分数降序、同分按成员字符串降序）。高频的普通局挤不掉前两段，排位也占不满整页。</li>
 *   <li>普通局先只凭成员与分数剔除非法成员与过期成员；每一段的候选批读落点（{@link SpectateStore#readPlacements}）：记录不在 → 剔除、跳过；
 *       记录损坏 → <b>跳过、不剔除</b>、计 {@code anomalies{corrupt_record}}（W15：对一条在场的落点做删除会毁掉 179 的定位）；好记录里冻结的
 *       可见性不是 PUBLIC（私密局本不该在索引里）→ 跳过、只摘成员、不删落点（{@link SpectateVisibilityPolicy}）；其余好记录 → 原样映射成摘要。
 *       <b>批读整批失败</b> → 这一批每条都按「读记录出错」处理（跳过、不剔除），回变短的列表、<b>不回 1003</b>，计
 *       {@code anomalies{record_read_failed}}——对齐的是基线逐条读出错时客户端看到的结果。</li>
 *   <li>应答组好<b>之后</b>把要剔除的成员一批交给 {@link SpectateStore#evictAsync}（发出即返回）：剔除不阻塞应答，它的结果也不影响本次列表。
 *       每条剔除的条件都由存储在脚本里原子复核（{@link Eviction} 的三种模式），判定之后世界变了也不会删错——
 *       尤其「记录不在」只摘成员、<b>永不删落点</b>：批读之后才预写的记录（一场正在建房的战斗）不能动。</li>
 * </ol>
 * <b>不回填</b>（BW5）：剔除 / 跳过之后列表可以短于 {@code limit}，下一次回源自然补齐。列表里会有刚结束、散场时没摘掉的战斗（BW7）、
 * 满员的房间、请求者自己参战的局，同基线。
 *
 * <p>指标：{@code game_match_list_watchable_total{result}} 每个请求恰好一次（{@code ok} 含空列表与批读失败后变短的列表；{@code error} =
 * 读索引失败，以及流程里未预期的异常；过载由处理器记）。剔除的成员数按<b>发出</b>计进 {@code game_match_watchable_index_evictions_total}
 * （异步，等不到结果），每次回源记一次。
 *
 * <p>线程：{@link #list} 阻塞等回源（至多 {@value #FETCH_BUDGET_MS} 毫秒），在 {@code match-worker} 上调。线程安全。
 */
public final class WatchableListService {

    private static final Logger log = LoggerFactory.getLogger(WatchableListService.class);

    /** 一页在本副本留多久，也是列表最多旧多久。 */
    static final long PAGE_TTL_MS = 1_000;
    /** 一次回源至多等多久。它由同一时刻的多个请求共用，不跟着其中某一个请求的剩余预算走。 */
    private static final long FETCH_BUDGET_MS = 3_000;
    /** 高段排位最少能占的席位；再多就以半页为限。 */
    private static final int RANKED_MIN_SEATS = 10;
    /** 高段排位的次序：巅峰分高的在前，同分的开局晚的在前，再同就按战斗号。 */
    private static final Comparator<BattleWatchSummary> BY_PEAK = Comparator.comparingLong(BattleWatchSummary::getRankedPeakRatingCenti)
            .thenComparingLong(BattleWatchSummary::getCreatedAtMs)
            .thenComparing(BattleWatchSummary::getBattleId, Long::compareUnsigned).reversed();

    /** 一次 164 的结局（二选一）。 */
    public sealed interface Result {

        /** 回列表（可以为空：这时应答体是 0 字节，gate 照常回包，客户端靠它把面板从「刷新中」收回）。 */
        record Listed(ListWatchableBattlesResponse response) implements Result {

            public Listed {
                Objects.requireNonNull(response, "response");
            }
        }

        /** 读索引失败：164 没有 in-band 错误字段，回信封 1003。 */
        record IndexUnavailable() implements Result {
        }
    }

    private final SpectateStore store;
    private final MatchMetrics metrics;
    /** 一页由收口后的条数（1–50，平常只有一两种）与观众的发布轨道定。 */
    private record PageKey(int limit, ReleaseTrack viewer) { }

    private final ShortCache<PageKey, ListWatchableBattlesResponse> pages;
    /** 赛事局标记（{@link #withFeatured(SpectateTierStore)}）；null = 列表不带标记。 */
    private SpectateTierStore tiers;
    /** V7 擂台直播独立 16 桶高段排位索引（防高频 PVE 稀释高段排位席位）。 */
    private RankedSpectateIndex rankedIndex;

    public WatchableListService(SpectateStore store, MatchMetrics metrics) {
        this(store, metrics, System::currentTimeMillis);
    }

    /** 给单测换掉缓存的时钟。 */
    WatchableListService(SpectateStore store, MatchMetrics metrics, LongSupplier clockMs) {
        this.store = Objects.requireNonNull(store, "store");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.pages = new ShortCache<>(PAGE_TTL_MS, 2 * MatchBudgets.WATCHABLE_LIST_MAX, clockMs);
    }

    /** 接上赛事局标记（装配时调用一次；null = 不接）。 */
    public WatchableListService withFeatured(SpectateTierStore tiers) {
        this.tiers = tiers;
        return this;
    }

    /** 接上 V7 16 桶高段排位直播索引（装配时调用一次；null = 不接）。 */
    public WatchableListService withRankedIndex(RankedSpectateIndex rankedIndex) {
        this.rankedIndex = rankedIndex;
        return this;
    }

    /**
     * @param requestedLimit 请求里的 {@code limit}（uint32 的位模式；0 → 20，大于 50 → 50，见 {@link SpectateRules#clampLimit}）
     * @param viewer         观众会话的发布轨道：稳定会话的列表里没有金丝雀战斗服上的对局
     */
    public Result list(int requestedLimit, ReleaseTrack viewer) {
        int limit = SpectateRules.clampLimit(requestedLimit);
        try {
            ListWatchableBattlesResponse page = pages.get(new PageKey(limit, viewer),
                    () -> readPage(limit, viewer, Deadline.after(FETCH_BUDGET_MS)));
            metrics.listWatchable(ListResult.OK);
            return new Result.Listed(page);
        } catch (ExecutionException e) {
            metrics.listWatchable(ListResult.ERROR);
            if (e.getCause() instanceof Deadline.DependencyException down) {
                log.error("[spectate] failed to read the watchable battle index, method 164 answers envelope 1003 limit={}: {}", limit, down.toString());
                return new Result.IndexUnavailable();
            }
            // 存储违反了「只抛依赖异常」的约定，或本类有 bug：交给派发器回信封 1003
            throw new IllegalStateException("list watchable battles failed limit=" + limit, e.getCause());
        }
    }

    private ListWatchableBattlesResponse readPage(int limit, ReleaseTrack viewer, Deadline deadline) {
        SpectateStore.Listed active = store.list(limit, viewer, deadline);
        long nowMs = active.redisNowMs();
        PageReader reader = new PageReader(featuredBattles(limit, deadline), rankedActiveBattles(limit, nowMs, deadline), viewer, deadline);
        Map<Long, BattleWatchSummary> page = new LinkedHashMap<>();

        for (BattleWatchSummary summary : reader.read(reader.featured)) {
            page.put(summary.getBattleId(), summary.toBuilder().setFeatured(true).build());
        }

        int rankedSeats = Math.min(limit - page.size(), Math.max(limit / 2, RANKED_MIN_SEATS));
        if (rankedSeats > 0) {
            List<BattleWatchSummary> ranked = new ArrayList<>(reader.read(reader.ranked));
            ranked.removeIf(summary -> page.containsKey(summary.getBattleId()) || !isFormalRanked(summary));
            ranked.sort(BY_PEAK);
            ranked.stream().limit(rankedSeats).forEach(summary -> page.put(summary.getBattleId(), summary));
        }

        Set<Long> ordinary = new LinkedHashSet<>();
        for (Scored member : active.members()) {
            OptionalLong battleId = SpectateRules.parseMember(member.member());
            if (battleId.isEmpty()) {
                log.warn("[spectate] invalid member '{}' in the watchable battle index, evicting it", member.member());
                reader.evict(IndexEviction.INVALID_MEMBER, new Eviction.Invalid(member.member()));
            } else if (SpectateRules.stale(member.score(), nowMs)) {
                reader.evict(IndexEviction.STALE, new Eviction.Stale(battleId.getAsLong(), SpectateRules.staleCutoff(nowMs)));
            } else if (!page.containsKey(battleId.getAsLong())) {
                ordinary.add(battleId.getAsLong());
            }
        }
        if (page.size() < limit) {
            reader.read(ordinary).stream().limit(limit - page.size()).forEach(summary -> page.put(summary.getBattleId(), summary));
        }

        ListWatchableBattlesResponse built = ListWatchableBattlesResponse.newBuilder().addAllBattles(page.values()).build();
        reader.sendEvictions(); // 应答已经组好：剔除发出即返回，不等结果
        return built;
    }

    /** 高段排位索引里只该有论剑正式排位；混进来的别的局从那把索引摘掉，它仍可以作为普通局列出。 */
    private boolean isFormalRanked(BattleWatchSummary summary) {
        if (summary.getMode() == MatchMode.MATCH_MODE_PVP_TEAM && summary.getRankedTeamSize() != 0) {
            return true;
        }
        unmarkRanked(summary.getBattleId());
        return false;
    }

    /** 组一页时读落点的那一头：每一场只读一次、只判一次，要从索引摘掉的先攒着。 */
    private final class PageReader {

        private final Set<Long> featured;
        private final Set<Long> ranked;
        private final ReleaseTrack viewer;
        private final Deadline deadline;
        /** 读过的场次；值为 null 表示不能列出。 */
        private final Map<Long, BattleWatchSummary> seen = new HashMap<>();
        private final List<Eviction> evictions = new ArrayList<>();
        private final Map<IndexEviction, Integer> evicted = new EnumMap<>(IndexEviction.class);

        private PageReader(Set<Long> featured, Set<Long> ranked, ReleaseTrack viewer, Deadline deadline) {
            this.featured = featured;
            this.ranked = ranked;
            this.viewer = viewer;
            this.deadline = deadline;
        }

        /** 这些场次里能列出的摘要，保持入参的次序。 */
        private List<BattleWatchSummary> read(Collection<Long> battleIds) {
            List<Long> unread = battleIds.stream().filter(battleId -> !seen.containsKey(battleId)).toList();
            Map<Long, Record> records = readRecords(unread, deadline);
            for (long battleId : unread) {
                seen.put(battleId, records == null ? null : listable(battleId, records.get(battleId)));
            }
            return battleIds.stream().map(seen::get).filter(Objects::nonNull).toList();
        }

        /** 能列出就给摘要，否则 null，并按原因记下要摘的成员。 */
        private BattleWatchSummary listable(long battleId, Record record) {
            return switch (record) {
                // 看不到的只是跳过：这一场对金丝雀观众仍可看，不摘索引
                case Record.Found found when SpectateVisibilityPolicy.isPublic(found.placement()) ->
                        SpectateVisibilityPolicy.sameTrack(viewer, found.placement()) ? SpectateRules.summaryOf(found.placement()) : null;
                case Record.Found found -> {
                    // 可见性闸：私密局不进列表。开局钩子不公开私密局，它在索引里就是残留——只摘成员、不删落点（179 补签靠它定位）
                    log.warn("[spectate] non-public battle in the watchable index, removing the member only battle_id={} visibility={}",
                            Long.toUnsignedString(battleId), Integer.toUnsignedString(found.placement().getSpectateVisibility()));
                    evict(IndexEviction.PRIVATE, new Eviction.Invalid(SpectateRules.member(battleId)));
                    if (ranked.contains(battleId)) {
                        unmarkRanked(battleId);
                    }
                    yield null;
                }
                case Record.Absent absent -> {
                    evict(IndexEviction.MISSING_RECORD, new Eviction.Missing(battleId));
                    if (featured.contains(battleId)) {
                        unmarkFeatured(battleId, deadline);
                    }
                    if (ranked.contains(battleId)) {
                        unmarkRanked(battleId);
                    }
                    yield null;
                }
                case Record.Corrupt corrupt -> {
                    log.warn("[spectate] corrupt placement record, skipped but not evicted battle_id={}: {}", Long.toUnsignedString(battleId), corrupt.why());
                    metrics.watchableAnomaly(WatchAnomaly.CORRUPT_RECORD);
                    yield null;
                }
                case null -> {
                    // 存储没按约定给出这一条：当作这一条读失败，跳过、不剔除
                    log.error("[spectate] placement batch read returned no entry, skipped battle_id={}", Long.toUnsignedString(battleId));
                    yield null;
                }
            };
        }

        private void evict(IndexEviction reason, Eviction eviction) {
            evictions.add(eviction);
            evicted.merge(reason, 1, Integer::sum);
        }

        private void sendEvictions() {
            if (!evictions.isEmpty()) {
                store.evictAsync(evictions);
                evicted.forEach(metrics::watchableIndexEvicted);
                log.debug("[spectate] evicting {} members from the watchable index: {}", evictions.size(), evicted);
            }
        }
    }

    /**
     * 这一次要排在最前的赛事局（mmorpg battle-spectate-tiered-fanout.md §15.6；后标记的在前）。从赛事局索引取，不从可观战索引的这一页里挑：
     * 那一页按开局倒序，比赛开打几分钟就被新局挤出去，只在页内排序的话赛事局恰恰看不到。标记只影响展示：读失败只记日志，回不带标记的列表，不回 1003。
     */
    private Set<Long> featuredBattles(int limit, Deadline deadline) {
        if (tiers == null) {
            return Set.of();
        }
        try {
            return new LinkedHashSet<>(tiers.activeFeatured(limit, deadline));
        } catch (Deadline.DependencyException e) {
            log.warn("[spectate] failed to read the featured index, this page carries no featured battles: {}", e.toString());
            return Set.of();
        }
    }

    /** 落点已不在的赛事局从索引里摘掉（尽力而为：摘不掉也随到期清理，只是多占一个位置）。 */
    private void unmarkFeatured(long battleId, Deadline deadline) {
        try {
            tiers.setFeatured(battleId, false, deadline);
        } catch (Deadline.DependencyException e) {
            log.warn("[spectate] failed to unmark a featured battle, it expires on its own battle_id={}: {}", Long.toUnsignedString(battleId), e.toString());
        }
    }

    /** V7 16 桶高段排位活跃局；失败降级为空集合，不阻断 164。 */
    private Set<Long> rankedActiveBattles(int limit, long nowMs, Deadline deadline) {
        var idx = this.rankedIndex;
        if (idx == null) {
            return Set.of();
        }
        try {
            return new LinkedHashSet<>(idx.activeBattles(limit, nowMs, deadline));
        } catch (RuntimeException e) {
            log.warn("[spectate] failed to read the ranked index, this page has no ranked section: {}", e.toString());
            return Set.of();
        }
    }

    private void unmarkRanked(long battleId) {
        var idx = this.rankedIndex;
        if (idx != null) {
            idx.remove(battleId);
        }
    }

    /** 批读一批候选的落点记录；整批失败回 null（调用方把每一条都当读失败：跳过、不剔除）。没有候选时不发命令。 */
    private Map<Long, Record> readRecords(List<Long> candidates, Deadline deadline) {
        if (candidates.isEmpty()) {
            return Map.of();
        }
        try {
            return Objects.requireNonNull(store.readPlacements(candidates, deadline), "readPlacements 返回了 null");
        } catch (Deadline.DependencyException e) {
            log.error("[spectate] placement batch read failed, {} battles skipped and not evicted: {}", candidates.size(), e.toString());
            metrics.watchableAnomaly(WatchAnomaly.RECORD_READ_FAILED);
            return null;
        }
    }
}
