package com.game.data.recall;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.game.audit.proto.AssetKind;
import com.game.audit.proto.TransactionReason;
import com.game.data.ops.OpsException;
import com.game.data.ops.OpsIds;
import com.game.data.ops.OpsJobStore;
import com.game.data.ops.OpsRequests;
import com.game.data.ops.pb.OpsJobEventRow;
import com.game.data.ops.pb.OpsJobEventType;
import com.game.data.ops.pb.OpsJobKind;
import com.game.data.ops.pb.OpsJobPlayerRow;
import com.game.data.ops.pb.OpsJobRow;
import com.game.data.ops.pb.OpsJobStatus;
import com.game.data.query.TransactionLogQueryService;
import com.game.data.rollback.RollbackWriter;
import com.game.data.store.PersistedPlayer;
import com.game.data.store.PersistedPlayerMapper;
import com.game.data.store.TransactionLogEntry;
import com.game.data.store.TransactionLogQuery;
import com.game.player.store.state.PlayerState;
import com.game.proto.common.base.CurrencyType;
import java.math.BigInteger;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 批量回收的计划（data-ops-spec §5.2–§5.4）：按条件匹配源流水，冻结成逐人的应收量与计划摘要。预览和执行走同一次匹配；
 * 摘要覆盖筛选条件和命中的每一行，执行时对不上就说明预览之后又有变化，要重新看过。
 *
 * <ul>
 *   <li><b>只匹配获得行</b>：{@code to_player <> 0} 的物品行，或 {@code currency_delta > 0} 的货币行；指定玩家时只认他收到的；</li>
 *   <li>指定玩家时逐人走 {@code idx_txlog_to}，全服走 {@code idx_txlog_item} / {@code idx_txlog_currency}；</li>
 *   <li>同一 tx_id 只计一次；{@code recall_source} 里已有的不再收；</li>
 *   <li>被回档撤销的不收：东西已经不在玩家手里，再收就是扣两次。回档还原出来的数量（TX_ROLLBACK_RESTORE）也不是新获得；</li>
 *   <li>来自兜底日志回灌的行只列出来要人工核对，不自动收：那笔存档可能从没提交过；</li>
 *   <li>扫到 {@code max-rows + 1} 行即判截断 → 422 {@code result_truncated}、零变更，照写一条审计作业。</li>
 * </ul>
 */
public final class RecallPlanner {

    private static final Logger audit = LoggerFactory.getLogger("game.audit.ops");

    public static final int MAX_PLAYERS = 1000;
    /** 估算现有量的玩家数上限（全服查询可能命中很多人）。 */
    static final int MAX_ESTIMATES = 1000;

    /** 已校验的筛选条件；玩家与原因去重并升序，同一组条件换个写法摘要不变。 */
    public record Filter(List<Long> players, int kind, Integer currencyType, Integer itemConfigId, long sinceMs, long untilMs,
                         List<Integer> reasons) {

        public boolean currency() {
            return kind == AssetKind.ASSET_CURRENCY_VALUE;
        }

        /** 币种或物品配置号。 */
        public int assetId() {
            return currency() ? currencyType : itemConfigId;
        }

        String canonical() {
            return "players=" + players + "\nkind=" + kind + "\ncurrencyType=" + currencyType + "\nitemConfigId="
                    + itemConfigId + "\nsinceMs=" + sinceMs + "\nuntilMs=" + untilMs + "\nreasons=" + reasons;
        }

        Map<String, Object> view() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("kind", currency() ? "currency" : "item");
            out.put("currencyType", currencyType == null ? null : Integer.toUnsignedLong(currencyType));
            out.put("itemConfigId", itemConfigId == null ? null : Integer.toUnsignedLong(itemConfigId));
            out.put("sinceMs", sinceMs);
            out.put("untilMs", untilMs);
            out.put("reasons", reasons);
            return out;
        }
    }

    /** 一行要收回的源流水。 */
    public record Source(long txId, long timeMs, long itemUuid, long quantity) {
    }

    /** 一名玩家的应收量，以及它来自哪几行流水（时间升序）。 */
    public record PlayerDue(long playerId, long amount, List<Source> sources) {
    }

    /**
     * 冻结的计划。
     *
     * @param matched         命中的全部源流水（时间、流水号升序）
     * @param alreadyRecalled 其中已经收过的 tx_id
     * @param undone          其中被回档撤销了的 tx_id
     * @param needsReview     其中要人工核对、不自动收的 tx_id
     * @param dues            要收的，按玩家号升序
     */
    public record Plan(Filter filter, List<TransactionLogEntry> matched, Set<Long> alreadyRecalled, Set<Long> undone,
                       Set<Long> needsReview, List<PlayerDue> dues, String digest) {
    }

    private final TransactionLogQueryService txlog;
    private final PersistedPlayerMapper players;
    private final OpsJobStore jobs;
    private final OpsIds ids;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final Clock clock;
    private final int maxRows;
    private final String runner;

    public RecallPlanner(TransactionLogQueryService txlog, PersistedPlayerMapper players, OpsJobStore jobs, OpsIds ids,
                         TransactionTemplate tx, ObjectMapper json, Clock clock, int maxRows, String runner) {
        this.txlog = txlog;
        this.players = players;
        this.jobs = jobs;
        this.ids = ids;
        this.tx = tx;
        this.json = json;
        this.clock = clock;
        this.maxRows = maxRows;
        this.runner = runner;
    }

    /**
     * 校验筛选条件（§5.2）。
     *
     * @param txlogRetention 流水保留期（0 = 永久）：{@code sinceMs} 不得早于「现在 − 保留期」，已清掉的流水会让集合不完整
     * @param maxWindow      不指定玩家（全服）时的时间窗上限
     */
    public static Filter filter(List<Long> playerIds, String kind, Long currencyType, Long itemConfigId, Long sinceMs,
                                Long untilMs, List<Integer> reasons, long nowMs, Duration txlogRetention, Duration maxWindow) {
        int k = switch (kind == null ? "" : kind) {
            case "currency" -> AssetKind.ASSET_CURRENCY_VALUE;
            case "item" -> AssetKind.ASSET_ITEM_VALUE;
            default -> throw OpsException.badRequest("kind 必填：currency / item");
        };
        Integer ct = null;
        Integer ic = null;
        if (k == AssetKind.ASSET_CURRENCY_VALUE) {
            if (currencyType == null || itemConfigId != null) {
                throw OpsException.badRequest("kind=currency 时 currencyType 必填（0 = 金币，有效）、不能给 itemConfigId");
            }
            ct = u32("currencyType", currencyType);
            if (CurrencyType.forNumber(ct) == null) {
                throw OpsException.badRequest("unknown currencyType: " + currencyType);
            }
        } else {
            if (itemConfigId == null || itemConfigId == 0 || currencyType != null) {
                throw OpsException.badRequest("kind=item 时 itemConfigId 必填且非 0、不能给 currencyType");
            }
            ic = u32("itemConfigId", itemConfigId);
        }
        if (sinceMs == null || untilMs == null || sinceMs >= untilMs) {
            throw OpsException.badRequest("sinceMs / untilMs 必填，半开窗口 [sinceMs, untilMs)");
        }
        if (!txlogRetention.isZero() && sinceMs < nowMs - txlogRetention.toMillis()) {
            throw OpsException.badRequest("sinceMs 早于流水保留期（" + txlogRetention + "）：已清掉的流水会让回收集合不完整");
        }
        List<Long> distinct = (playerIds == null ? List.<Long>of() : playerIds).stream().distinct()
                .sorted(Long::compareUnsigned).toList();
        if (distinct.size() > MAX_PLAYERS) {
            throw OpsException.badRequest("players 至多 " + MAX_PLAYERS + " 个");
        }
        if (distinct.contains(0L)) {
            throw OpsException.badRequest("players 里不能有 0");
        }
        // 窗口宽度按溢出安全的方式算：untilMs − sinceMs 溢出（如 sinceMs = Long.MIN_VALUE）也算超上限，否则全服回收能绕过窗口上限
        if (distinct.isEmpty() && TransactionLogQueryService.windowExceeds(sinceMs, untilMs, maxWindow)) {
            throw OpsException.badRequest("不指定玩家（全服）时时间窗不超过 " + maxWindow.toHours() + " 小时");
        }
        List<Integer> rs = reasons == null ? List.of() : reasons;
        if (rs.stream().anyMatch(r -> r == null || r <= 0)) {
            throw OpsException.badRequest("reasons 里的原因必须是正整数");
        }
        return new Filter(distinct, k, ct, ic, sinceMs, untilMs, rs.stream().distinct().sorted().toList());
    }

    private static int u32(String name, long value) {
        if (value < 0 || value > 0xFFFF_FFFFL) {
            throw OpsException.badRequest(name + " 必须是 0–4294967295");
        }
        return (int) value;
    }

    /** 匹配源流水并冻结成计划。命中太多时 422（并写一条审计作业）。 */
    public Plan match(Filter filter, String operator, String reason) {
        List<TransactionLogEntry> matched = scan(filter);
        if (matched.size() > maxRows) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("truncated", true);
            details.put("maxRows", maxRows);
            OptionalLong jobId = auditTruncated(filter, operator, reason);
            details.put("audited", jobId.isPresent());
            jobId.ifPresent(id -> details.put("jobId", Long.toUnsignedString(id)));
            throw new OpsException(HttpStatus.UNPROCESSABLE_ENTITY, OpsException.RESULT_TRUNCATED,
                    "匹配的源流水超过 " + maxRows + " 行：缩小时间窗或指定玩家后重试（零变更）", details, null);
        }
        // 截断按扫到的行数判，所以还原行在判过之后才去掉；它们不是新获得，当初的获得行还在
        matched.removeIf(e -> e.getReason() == TransactionReason.TX_ROLLBACK_RESTORE_VALUE);
        List<Long> txIds = matched.stream().map(TransactionLogEntry::getTxId).toList();
        Set<Long> recalled = jobs.recalledAmong(txIds);
        Set<Long> undone = undoneAmong(matched);
        Set<Long> review = jobs.replayedAmong(txIds);

        Map<Long, List<Source>> byPlayer = new TreeMap<>(Long::compareUnsigned);
        StringBuilder text = new StringBuilder(filter.canonical());
        for (TransactionLogEntry e : matched) {
            long quantity = quantity(filter, e);
            if (recalled.contains(e.getTxId()) || undone.contains(e.getTxId()) || quantity == 0) {
                continue;
            }
            boolean reviewed = review.contains(e.getTxId());
            text.append(reviewed ? "\nreview=" : "\nrow=").append(Long.toUnsignedString(e.getTxId())).append(',')
                    .append(Long.toUnsignedString(e.getToPlayer())).append(',').append(Long.toUnsignedString(e.getItemUuid()))
                    .append(',').append(quantity);
            if (!reviewed) {
                byPlayer.computeIfAbsent(e.getToPlayer(), player -> new ArrayList<>())
                        .add(new Source(e.getTxId(), e.getTimeMs(), e.getItemUuid(), quantity));
            }
        }
        List<PlayerDue> dues = new ArrayList<>();
        byPlayer.forEach((player, sources) -> dues.add(new PlayerDue(player, total(player, sources), List.copyOf(sources))));
        return new Plan(filter, matched, recalled, undone, review, List.copyOf(dues),
                OpsRequests.requestHash("POST", RecallService.PATH, text.toString()));
    }

    private Set<Long> undoneAmong(List<TransactionLogEntry> matched) {
        Map<Long, List<OpsJobPlayerRow>> restores = assetRestores(jobs,
                matched.stream().map(TransactionLogEntry::getToPlayer).distinct().toList());
        Set<Long> out = new HashSet<>();
        for (TransactionLogEntry e : matched) {
            if (undone(restores.getOrDefault(e.getToPlayer(), List.of()), e.getTimeMs())) {
                out.add(e.getTxId());
            }
        }
        return out;
    }

    /** 这些玩家连资产一起还原过的回档：玩家号 → 明细，写回时刻从新到旧。 */
    static Map<Long, List<OpsJobPlayerRow>> assetRestores(OpsJobStore jobs, Collection<Long> players) {
        return jobs.playerHistory(players).stream()
                .filter(row -> row.getRestoresAssets() && RollbackWriter.RESTORED.equals(row.getOutcome()))
                .sorted(Comparator.comparingLong(OpsJobPlayerRow::getWrittenMs).reversed())
                .collect(Collectors.groupingBy(OpsJobPlayerRow::getPlayerId));
    }

    /**
     * {@code timeMs} 的获得是不是被回档撤销了。从现在往回走，遇到一次回档就跳到它所用快照的时刻，被跳过的那段获得都不在手里；
     * 写回时刻落在被跳过那段里的回档自己也作废（拿 PRE_ROLLBACK 快照撤销一次回档就是这样），那时的获得又回来了。
     *
     * @param restores {@link #assetRestores} 里这名玩家的那一份
     */
    static boolean undone(List<OpsJobPlayerRow> restores, long timeMs) {
        long reached = Long.MAX_VALUE;
        for (OpsJobPlayerRow restore : restores) {
            if (restore.getWrittenMs() > reached) {
                continue;
            }
            if (timeMs > restore.getWrittenMs()) {
                return false;
            }
            if (timeMs > restore.getPlannedSnapshotMs()) {
                return true;
            }
            reached = restore.getPlannedSnapshotMs();
        }
        return false;
    }

    /** 命中的获得行，按 tx_id 去重、时间升序；多于 {@code maxRows} 行 = 截断。 */
    private List<TransactionLogEntry> scan(Filter filter) {
        TransactionLogQuery base = TransactionLogQuery.builder()
                .kind(filter.kind())
                .currencyType(filter.currencyType())
                .itemConfigId(filter.itemConfigId())
                .acquisitionsOnly(true)
                .reasons(filter.reasons())
                .window(filter.sinceMs(), filter.untilMs())
                .build();
        Map<Long, TransactionLogEntry> matched = new LinkedHashMap<>();
        if (filter.players().isEmpty()) {
            txlog.scan(base, maxRows).forEach(e -> matched.putIfAbsent(e.getTxId(), e));
        }
        for (long player : filter.players()) {
            for (TransactionLogEntry e : txlog.scan(base.toBuilder().toPlayer(player).build(), maxRows - matched.size())) {
                matched.putIfAbsent(e.getTxId(), e);
            }
            if (matched.size() > maxRows) {
                break;
            }
        }
        List<TransactionLogEntry> rows = new ArrayList<>(matched.values());
        rows.sort(TransactionLogQueryService.ORDER);
        return rows;
    }

    private static long total(long player, List<Source> sources) {
        try {
            return sources.stream().mapToLong(Source::quantity).reduce(0, Math::addExact);
        } catch (ArithmeticException e) {
            throw new OpsException(HttpStatus.UNPROCESSABLE_ENTITY, OpsException.PLAN_TOO_LARGE,
                    "owed amount exceeds int64 for player " + Long.toUnsignedString(player));
        }
    }

    /** 一行源流水的应收量：物品 = 数量，货币 = 正的 delta（扣减行不会被选中）。 */
    private static long quantity(Filter filter, TransactionLogEntry e) {
        return filter.currency() ? Math.max(0, e.getCurrencyDelta()) : Integer.toUnsignedLong(e.getItemQuantity());
    }

    /** 预览：逐行列出命中的源流水，按玩家列应收量，并按已落盘的存档试算能收回多少。 */
    public Map<String, Object> preview(Plan plan, boolean stackable) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (TransactionLogEntry e : plan.matched()) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("txId", Long.toUnsignedString(e.getTxId()));
            v.put("player", Long.toUnsignedString(e.getToPlayer()));
            v.put("correlationId", Long.toUnsignedString(e.getCorrelationId()));
            v.put("timeMs", e.getTimeMs());
            v.put("reason", Integer.toUnsignedLong(e.getReason()));
            v.put("itemUuid", Long.toUnsignedString(e.getItemUuid()));
            v.put("itemConfigId", Integer.toUnsignedLong(e.getItemConfigId()));
            v.put("currencyType", Integer.toUnsignedLong(e.getCurrencyType()));
            v.put("quantity", Long.toString(quantity(plan.filter(), e)));
            v.put("alreadyRecalled", plan.alreadyRecalled().contains(e.getTxId()));
            v.put("undoneByRollback", plan.undone().contains(e.getTxId()));
            v.put("needsReview", plan.needsReview().contains(e.getTxId()));
            rows.add(v);
        }
        List<Map<String, Object>> perPlayer = new ArrayList<>();
        BigInteger owed = BigInteger.ZERO;
        BigInteger shortfall = BigInteger.ZERO;
        for (PlayerDue due : plan.dues()) {
            owed = owed.add(BigInteger.valueOf(due.amount()));
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("player", Long.toUnsignedString(due.playerId()));
            v.put("owed", Long.toString(due.amount()));
            if (perPlayer.size() < MAX_ESTIMATES) {
                shortfall = shortfall.add(BigInteger.valueOf(estimate(plan.filter(), stackable, due, v)));
            }
            perPlayer.add(v);
        }
        Map<String, Object> totals = new LinkedHashMap<>();
        totals.put("rows", rows.size());
        totals.put("alreadyRecalled", plan.alreadyRecalled().size());
        totals.put("undoneByRollback", plan.undone().size());
        totals.put("needsReview", plan.needsReview().size());
        totals.put("players", perPlayer.size());
        totals.put("owed", owed.toString());
        totals.put("estimatedShortfall", shortfall.toString());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dryRun", true);
        out.put("planDigest", plan.digest());
        out.putAll(plan.filter().view());
        out.put("rows", rows);
        out.put("players", perPlayer);
        out.put("totals", totals);
        out.put("estimateTruncated", perPlayer.size() > MAX_ESTIMATES);
        out.put("truncated", false);
        out.put("fallbackCaveat", "没能随存档落库的流水只在 scene 的兜底日志 game.audit.fallback 里；回灌之后会列在这里并标 needsReview，不自动收");
        out.put("estimateCaveat", "可收回量按已落盘的存档试算；执行时以夺到归属之后读到的为准");
        return out;
    }

    /** 把试算结果写进 {@code view}，返回缺口；算不出来的写明原因、缺口按 0 计。 */
    private long estimate(Filter filter, boolean stackable, PlayerDue due, Map<String, Object> view) {
        PersistedPlayer player = players.find(due.playerId());
        PlayerState state = player == null ? null : RecallWriter.stateOf(player);
        String note = player == null ? RecallJob.PLAYER_NOT_FOUND : RecallWriter.STATE_INVALID;
        if (state != null) {
            RecallDeduction.Result r = RecallDeduction.of(filter, stackable, due, state, null, clock.millis() / 1000);
            if (r.refusal() == null) {
                long shortfall = due.amount() - r.taken();
                view.put("recoverable", Long.toString(r.taken()));
                view.put("shortfall", Long.toString(shortfall));
                return shortfall;
            }
            note = r.refusal();
        }
        view.put("note", note);
        return 0;
    }

    /**
     * 截断的审计：一条 REJECTED 作业（result_truncated）+ RESULT 事件，同一事务。号源无效或写失败只记日志、返回空——
     * 截断本身照样 422 零变更，审计行是附带的。
     */
    private OptionalLong auditTruncated(Filter filter, String operator, String reason) {
        OptionalLong jobId = ids.tryNext();
        long now = clock.millis();
        if (jobId.isEmpty()) {
            audit.error("recall match truncated, audit job not written because no id is available operator={} kind={} window=[{},{})",
                    operator, filter.kind(), filter.sinceMs(), filter.untilMs());
            return OptionalLong.empty();
        }
        long id = jobId.getAsLong();
        try {
            String request = json.writeValueAsString(Map.of("filter", filter.canonical()));
            String payload = json.writeValueAsString(Map.of("truncated", true, "maxRows", maxRows));
            tx.executeWithoutResult(status -> {
                jobs.insertJob(OpsJobRow.newBuilder()
                        .setJobId(id)
                        .setIdemKey("auto:" + Long.toUnsignedString(id))
                        .setKind(OpsJobKind.OPS_JOB_RECALL)
                        .setStatus(OpsJobStatus.OPS_JOB_REJECTED)
                        .setRequestJson(request)
                        .setRequestHash(OpsRequests.requestHash("POST", RecallService.PATH, filter.canonical()))
                        .setOperator(operator)
                        .setReason(reason)
                        .setResultCode(OpsException.RESULT_TRUNCATED)
                        .setPlayersPlanned(filter.players().size())
                        .setRunner(runner)
                        .setCreatedMs(now)
                        .setStartedMs(now)
                        .setFinishedMs(now)
                        .setSummaryJson(payload)
                        .build());
                jobs.insertEvent(OpsJobEventRow.newBuilder()
                        .setJobId(id)
                        .setSeq(1)
                        .setType(OpsJobEventType.OPS_JOB_EVENT_RESULT)
                        .setPayloadJson(payload)
                        .setAtMs(now)
                        .build());
            });
        } catch (JsonProcessingException | RuntimeException e) {
            audit.error("recall match truncated, audit job write failed job={} cause={}", Long.toUnsignedString(id), e.toString());
            return OptionalLong.empty();
        }
        audit.warn("recall match truncated job={} operator={} kind={} window=[{},{}) max_rows={}", Long.toUnsignedString(id),
                operator, filter.kind(), filter.sinceMs(), filter.untilMs(), maxRows);
        return jobId;
    }
}
