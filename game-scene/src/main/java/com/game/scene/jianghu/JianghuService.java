package com.game.scene.jianghu;

import static com.game.scene.world.SceneMessageIds.tip;

import com.game.player.store.state.ClientRequestRecordState;
import com.game.player.store.state.PlayerJianghuState;
import com.game.proto.BattleSettlementData;
import com.game.proto.CheckJianghuDuelEligibilityRequest;
import com.game.proto.CheckJianghuDuelEligibilityResponse;
import com.game.proto.ClearJianghuDefeatMarkRequest;
import com.game.proto.ClearJianghuDefeatMarkResponse;
import com.game.proto.JianghuClearMarkMode;
import com.game.proto.JianghuDuelBattleContext;
import com.game.proto.JianghuDuelPrepareFee;
import com.game.proto.JianghuPlayerEligibilityEntry;
import com.game.proto.JianghuProfileView;
import com.game.proto.SetJianghuRefuseStrangersResponse;
import com.game.proto.eBattleOutcome;
import com.game.proto.match.JianghuWritTier;
import com.game.scene.audit.AssetAudit;
import com.game.scene.bag.BagFeature;
import com.game.scene.bag.BagService;
import com.game.scene.currency.CurrencyService;
import com.game.scene.metrics.SceneBattleMetrics.SettlementResult;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.player.BagType;
import com.game.scene.player.PlayerClientRequestLedger;
import com.game.scene.player.Wallet;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.SceneWorld;
import com.game.table.AssetErrorTip;
import com.game.table.CommonErrorTip;
import com.game.table.JianghuErrorTip;
import com.game.table.JianghuRuleTable;
import com.google.protobuf.ByteString;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 江湖恩怨与天墉生死状的 scene 侧规则（基线 {@code player_jianghu.{h,cpp}}）；只在场景逻辑线程上调用。
 *
 * <p>状态是玩家存档的一部分（{@link ScenePlayer#jianghu()}），与银两、道具预留同一次提交：
 * <ul>
 *   <li><b>普通战书</b>（银两）：备战时预扣并记下待退标记；取消、作废、终局 ABORT 时退还，正常结算时消耗。退还严格「先入账、后清标记」，
 *       入账不成标记就留着，由 {@code PlayerBattleService} 的终局复核接着退；</li>
 *   <li><b>金帖</b>（道具）：备战时只随本局道具预留占住，正常结算才从发起方队长的预留里扣 1 张，取消 / 作废整份放回；</li>
 *   <li><b>战败印记</b>：离线照常走表；雪耻或「清风洗尘」提前清掉。角色过户后旧号主的印记与徽记作废，待退银两随角色走、不清。</li>
 * </ul>
 * 银两一律只认可交易银两 {@link Wallet#GOLD}，不碰绑定银两（防止退费把绑定银两洗成可交易的）。
 */
public final class JianghuService {

    private static final Logger log = LoggerFactory.getLogger(JianghuService.class);

    static final int DEFAULT_GOLD_WRIT_ITEM_ID = 3415;
    static final int DEFAULT_CLEAR_ITEM_ID = 3416;
    /** 一次资格查询最多问几名玩家（基线 {@code kMaxEligibilityPlayersPerCall}，5v5 两侧）。 */
    static final int MAX_ELIGIBILITY_PLAYERS = 10;

    private static final int OK = 0;
    private static final int INVALID_PARAMETER = CommonErrorTip.common_error.kInvalidParameter_VALUE;
    private static final int SERVICE_UNAVAILABLE = CommonErrorTip.common_error.kServiceUnavailable_VALUE;
    private static final int FEATURE_UNAVAILABLE = CommonErrorTip.common_error.kFeatureUnavailable_VALUE;
    private static final int DUEL_DISABLED = JianghuErrorTip.jianghu_error.kJianghuDuelDisabled_VALUE;
    private static final int NO_ACTIVE_MARK = JianghuErrorTip.jianghu_error.kJianghuNoActiveDefeatMark_VALUE;
    private static final int INSUFFICIENT_FEE = JianghuErrorTip.jianghu_error.kJianghuInsufficientWritOrSilver_VALUE;

    private static final int TIER_SILVER = JianghuWritTier.JIANGHU_WRIT_TIER_SILVER_VALUE;
    private static final int TIER_GOLD_ITEM = JianghuWritTier.JIANGHU_WRIT_TIER_GOLD_ITEM_VALUE;
    private static final long UINT32_MAX = 0xFFFF_FFFFL;

    /** 规则行。表里没有这一行按关闭处理；行在就原样用表里的值，配成 0 由各处按参数错误拒绝，不拿缺省值兜住。 */
    private record Rule(boolean enabled, long silverWritCost, int goldWritItemId, int clearItemId, long silverClearCost,
                        int defeatMarkDurationSec, int clearBadgeDurationSec) {

        static final Rule MISSING = new Rule(false, 500L, DEFAULT_GOLD_WRIT_ITEM_ID, DEFAULT_CLEAR_ITEM_ID, 1000L,
                1800, 1800);

        static Rule of(JianghuRuleTable row) {
            return row == null ? MISSING : new Rule(row.getEnabled() != 0, row.getSilverWritCost(), row.getGoldWritItemId(),
                    row.getClearItemId(), row.getSilverClearCost(), row.getDefeatMarkDurationSec(),
                    row.getClearBadgeDurationSec());
        }
    }

    /**
     * 备战资费的预检结论。
     *
     * @param tip            非 0 = 拒绝备战
     * @param goldWritItemId 非 0 = 要随本局道具预留占住 1 张的金帖
     * @param silverToDeduct 大于 0 = 冻结落定后由 {@link #commitPrepareSilverFee} 扣的银两
     */
    public record PrepareFee(int tip, int goldWritItemId, long silverToDeduct) {

        public static final PrepareFee NONE = new PrepareFee(OK, 0, 0L);

        static PrepareFee rejected(int tip) {
            return new PrepareFee(tip, 0, 0L);
        }
    }

    /**
     * 一份生死状结算的应用结论。
     *
     * @param deferredReason 非 null = 现在做不成（退款入不了账、金帖扣不了），什么都没改，整笔延后重投
     * @param consumed       本局扣掉的金帖（战果里要列出来）
     */
    public record DuelSettlement(SettlementResult deferredReason, Map<Integer, Long> consumed) {
    }

    private final CurrencyService currency;
    private final BagService bags;
    private final Supplier<JianghuRuleTable> ruleRow;
    private final LongSupplier clockMs;
    private final SceneMetrics metrics;

    /** @param ruleRow 规则表第 1 行（每次现取，热更即时生效）；没有这一行时返回 null */
    public JianghuService(CurrencyService currency, BagService bags, Supplier<JianghuRuleTable> ruleRow, LongSupplier clockMs,
                          SceneMetrics metrics) {
        this.currency = Objects.requireNonNull(currency, "currency");
        this.bags = Objects.requireNonNull(bags, "bags");
        this.ruleRow = Objects.requireNonNull(ruleRow, "ruleRow");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
    }

    private Rule rule() {
        return Rule.of(ruleRow.get());
    }

    // ================================================================== 客户端三个方法

    /** 555：纯读取。过期或属于旧号主的印记与徽记当作没有，不在这里改存档。 */
    public JianghuProfileView profile(ScenePlayer player) {
        return view(player, rule(), clockMs.getAsLong());
    }

    /** 556：设置「闭关免战」。总开关关着也能设（只是本人偏好）。 */
    public SetJianghuRefuseStrangersResponse setRefuseStrangers(SceneWorld world, ScenePlayer player, boolean refuse) {
        if (busy(player)) {
            return SetJianghuRefuseStrangersResponse.newBuilder().setErrorMessage(tip(FEATURE_UNAVAILABLE)).build();
        }
        boolean changed = player.jianghu().getDuelRefuseStrangers() != refuse;
        player.setJianghu(ownedByCurrent(player).setDuelRefuseStrangers(refuse).build());
        if (changed) {
            world.requestKeyProgressSave(player);
        }
        return SetJianghuRefuseStrangersResponse.newBuilder().setErrorMessage(tip(OK)).setProfile(profile(player)).build();
    }

    /** 557：清风洗尘——花银两清掉战败印记，或用一张洗尘符清掉并附赠徽记。按 {@code client_request_id} 幂等。 */
    public ClearJianghuDefeatMarkResponse clearDefeatMark(SceneWorld world, ScenePlayer player,
                                                          ClearJianghuDefeatMarkRequest request, BagFeature bagView) {
        long requestId = request.getClientRequestId();
        boolean withCharm = request.getMode() == JianghuClearMarkMode.JIANGHU_CLEAR_MARK_MODE_ITEM_CHARM;
        if (requestId == 0L || !request.getUnknownFields().asMap().isEmpty()
                || !withCharm && request.getMode() != JianghuClearMarkMode.JIANGHU_CLEAR_MARK_MODE_SILVER) {
            return clearRejected(INVALID_PARAMETER);
        }
        // 查重排在一切状态检查之前：第一次已经成功，重发就该回放那次的结果，不能因为此刻在战斗里就说失败
        PlayerClientRequestLedger ledger = player.clientRequestLedger();
        if (!ledger.isValid()) {
            return clearRejected(SERVICE_UNAVAILABLE);
        }
        ByteString fingerprint = PlayerClientRequestLedger.fingerprint(request.toBuilder().clearClientRequestId().build());
        switch (ledger.check(requestId, PlayerClientRequestLedger.KIND_CLEAR_JIANGHU_DEFEAT_MARK, fingerprint).verdict()) {
            case REPLAY -> {
                return cleared(player, withCharm, bagView, true);
            }
            case MISMATCH -> {
                return clearRejected(INVALID_PARAMETER);
            }
            case NEW -> {
            }
        }
        if (busy(player)) {
            return clearRejected(FEATURE_UNAVAILABLE);
        }
        Rule rule = rule();
        if (!rule.enabled()) {
            return clearRejected(DUEL_DISABLED);
        }
        if (ledger.nextSeq() == -1L) {
            return clearRejected(SERVICE_UNAVAILABLE);
        }
        long nowMs = clockMs.getAsLong();
        if (ownerChanged(player) || player.jianghu().getDefeatMarkExpiresAtMs() <= nowMs) {
            return clearRejected(NO_ACTIVE_MARK);
        }
        PlayerJianghuState.Builder next = ownedByCurrent(player);
        clearDefeatMark(next);
        if (withCharm) {
            int itemId = rule.clearItemId();
            if (itemId == 0) {
                return clearRejected(SERVICE_UNAVAILABLE);
            }
            if (removable(player, itemId) < 1L) {
                return clearRejected(INSUFFICIENT_FEE);
            }
            var charm = bags.prepareSelfConsume(player, Map.of(itemId, 1L));
            if (charm.tip() != 0) {
                return clearRejected(INSUFFICIENT_FEE);
            }
            charm.commit(AssetAudit.Reason.ITEM_DESTROY, requestId);
            if (rule.clearBadgeDurationSec() != 0) {
                next.setClearBadgeExpiresAtMs(nowMs + Integer.toUnsignedLong(rule.clearBadgeDurationSec()) * 1000L)
                        .setClearBadgeStyleId(1);
            }
        } else {
            if (rule.silverClearCost() <= 0L) {
                return clearRejected(SERVICE_UNAVAILABLE);
            }
            int debitTip = debitSilver(player, rule.silverClearCost(), AssetAudit.Reason.JIANGHU_CLEAR_MARK, requestId);
            if (debitTip != OK) {
                return clearRejected(debitTip);
            }
        }
        player.setJianghu(next.build());
        ledger.remember(ClientRequestRecordState.newBuilder()
                .setKey(requestId)
                .setKind(PlayerClientRequestLedger.KIND_CLEAR_JIANGHU_DEFEAT_MARK)
                .setFingerprint(fingerprint));
        world.requestKeyProgressSave(player);
        log.info("jianghu defeat mark cleared player={} by={} client_request_id={}", id(player), withCharm ? "charm" : "silver",
                Long.toUnsignedString(requestId));
        return cleared(player, withCharm, bagView, false);
    }

    /** 换图交接中或战斗在途：两个写方法都拒。战斗在途另计一次在途闸。 */
    private boolean busy(ScenePlayer player) {
        if (player.frozen()) {
            return true;
        }
        if (player.inBattle()) {
            metrics.battleGateReject(SceneMetrics.BattleGate.JIANGHU);
            return true;
        }
        return false;
    }

    private ClearJianghuDefeatMarkResponse cleared(ScenePlayer player, boolean withCharm, BagFeature bagView, boolean replayed) {
        ClearJianghuDefeatMarkResponse.Builder out = ClearJianghuDefeatMarkResponse.newBuilder()
                .setErrorMessage(tip(OK))
                .setProfile(profile(player))
                .setReplayed(replayed);
        if (withCharm) {
            out.setBag(bagView.snapshot(player, BagType.INVENTORY));
        }
        return out.build();
    }

    private static ClearJianghuDefeatMarkResponse clearRejected(int tipId) {
        return ClearJianghuDefeatMarkResponse.newBuilder().setErrorMessage(tip(tipId)).build();
    }

    private JianghuProfileView view(ScenePlayer player, Rule rule, long nowMs) {
        PlayerJianghuState state = player.jianghu();
        JianghuProfileView.Builder out = JianghuProfileView.newBuilder()
                .setServerTimeMs(nowMs)
                .setDuelRefuseStrangers(state.getDuelRefuseStrangers())
                .setSilverBalance(player.wallet().balance(Wallet.GOLD))
                .setGoldWritItemCount((int) Math.min(removable(player, rule.goldWritItemId()), UINT32_MAX))
                .setClearCharmItemCount((int) Math.min(removable(player, rule.clearItemId()), UINT32_MAX))
                .setSilverWritCost(rule.silverWritCost())
                .setSilverClearCost(rule.silverClearCost());
        if (ownerChanged(player)) {
            return out.build();
        }
        if (state.getDefeatMarkExpiresAtMs() > nowMs) {
            out.setHasActiveDefeatMark(true)
                    .setDefeatMarkExpiresAtMs(state.getDefeatMarkExpiresAtMs())
                    .setDefeatMarkWinnerId(state.getDefeatMarkWinnerId())
                    .setDefeatMarkWinnerName(state.getDefeatMarkWinnerName())
                    .setDefeatMarkStyleId(state.getDefeatMarkStyleId())
                    .setDefeatMarkIsGuildName(state.getDefeatMarkIsGuildName())
                    .setDefeatMarkBattleId(state.getDefeatMarkBattleId());
        }
        if (state.getClearBadgeExpiresAtMs() > nowMs) {
            out.setHasActiveClearBadge(true)
                    .setClearBadgeExpiresAtMs(state.getClearBadgeExpiresAtMs())
                    .setClearBadgeStyleId(state.getClearBadgeStyleId());
        }
        return out.build();
    }

    // ================================================================== match 发战书前的资格查询

    /** 只读：谁在本节点、谁闭关免战、付费方够不够。不扣费也不占住任何东西，真正的闸在备战。 */
    public CheckJianghuDuelEligibilityResponse checkEligibility(SceneWorld world, CheckJianghuDuelEligibilityRequest request) {
        CheckJianghuDuelEligibilityResponse.Builder out = CheckJianghuDuelEligibilityResponse.newBuilder();
        Rule rule = rule();
        if (!rule.enabled()) {
            return out.setErrorMessage(tip(DUEL_DISABLED)).build();
        }
        if (request.getPlayerIdsCount() > MAX_ELIGIBILITY_PLAYERS) {
            return out.setErrorMessage(tip(INVALID_PARAMETER)).build();
        }
        for (long playerId : request.getPlayerIdsList()) {
            ScenePlayer player = present(world, playerId);
            out.addPlayers(JianghuPlayerEligibilityEntry.newBuilder()
                    .setPlayerId(playerId)
                    .setOnlineOnNode(player != null)
                    .setDuelRefuseStrangers(player != null && player.jianghu().getDuelRefuseStrangers()));
        }
        ScenePlayer payer = request.getPayerPlayerId() == 0L ? null : present(world, request.getPayerPlayerId());
        if (payer == null) {
            return out.build();
        }
        if (request.getWritTier() == TIER_SILVER) {
            // 别的局预扣的银两还没结清时备战一定拒绝：发战书之前就告诉发起方，免得对方应战之后才作废
            if (payer.jianghu().getPendingSilverFeeBattleId() != 0L) {
                return out.setPayerSilverFeePending(true).build();
            }
            long cost = request.getSilverCost() != 0L ? request.getSilverCost() : rule.silverWritCost();
            out.setPayerHasSufficientFee(cost > 0L && payer.wallet().balance(Wallet.GOLD) >= cost);
        } else if (request.getWritTier() == TIER_GOLD_ITEM) {
            int itemId = request.getItemConfigId() != 0 ? request.getItemConfigId() : rule.goldWritItemId();
            out.setPayerHasSufficientFee(removable(payer, itemId) >= 1L);
        }
        return out.build();
    }

    /** 在本节点且没在离开的玩家；否则 null。 */
    private static ScenePlayer present(SceneWorld world, long playerId) {
        ScenePlayer player = world.playerById(playerId);
        return player == null || world.departure(player) != SceneWorld.Departure.STAYING ? null : player;
    }

    // ================================================================== 备战资费：预检、预扣、退还

    /** 备战前的只读预检：战书档位、道具与价钱都要和规则表对得上，付得起，且没有别的局预扣的银两还挂着。 */
    public PrepareFee validatePrepareFee(ScenePlayer player, long battleId, JianghuDuelPrepareFee fee) {
        Rule rule = rule();
        if (!rule.enabled()) {
            return PrepareFee.rejected(DUEL_DISABLED);
        }
        if (fee.getWritTier() == TIER_GOLD_ITEM) {
            int itemId = fee.getItemConfigId() != 0 ? fee.getItemConfigId() : rule.goldWritItemId();
            if (itemId == 0 || itemId != rule.goldWritItemId()) {
                return PrepareFee.rejected(INVALID_PARAMETER);
            }
            return removable(player, itemId) < 1L ? PrepareFee.rejected(INSUFFICIENT_FEE) : new PrepareFee(OK, itemId, 0L);
        }
        if (fee.getWritTier() != TIER_SILVER) {
            return PrepareFee.rejected(INVALID_PARAMETER);
        }
        long cost = fee.getSilverCost() != 0L ? fee.getSilverCost() : rule.silverWritCost();
        if (cost <= 0L || cost != rule.silverWritCost()) {
            return PrepareFee.rejected(INVALID_PARAMETER);
        }
        if (player.jianghu().getPendingSilverFeeBattleId() == battleId) {
            return PrepareFee.NONE;
        }
        if (pendingForAnotherBattle(player, battleId)) {
            return PrepareFee.rejected(FEATURE_UNAVAILABLE);
        }
        return player.wallet().balance(Wallet.GOLD) < cost ? PrepareFee.rejected(INSUFFICIENT_FEE)
                : new PrepareFee(OK, 0, cost);
    }

    /**
     * 冻结与道具预留都落定之后预扣战书银两并记下待退标记；返回非 0 = 没扣成、标记没动，调用方放弃这次备战。
     *
     * @param reviewAfterMs 过了这个时刻、冻结又不在了，才向 match 查终局决定退不退
     */
    public int commitPrepareSilverFee(ScenePlayer player, long battleId, long silver, long reviewAfterMs) {
        if (player.jianghu().getPendingSilverFeeBattleId() == battleId) {
            return OK;
        }
        if (pendingForAnotherBattle(player, battleId)) {
            return FEATURE_UNAVAILABLE;
        }
        int debitTip = debitSilver(player, silver, AssetAudit.Reason.JIANGHU_DUEL_FEE, battleId);
        if (debitTip == OK) {
            player.setJianghu(player.jianghu().toBuilder()
                    .setPendingSilverFeeBattleId(battleId)
                    .setPendingSilverFeeAmount(silver)
                    .setPendingSilverFeeReviewAfterMs(reviewAfterMs)
                    .build());
        }
        return debitTip;
    }

    /** 标记只容一笔：别的局那笔还没结清就覆盖，等于把它永久弄丢，所以拒绝这次备战。 */
    private static boolean pendingForAnotherBattle(ScenePlayer player, long battleId) {
        long pendingBattleId = player.jianghu().getPendingSilverFeeBattleId();
        if (pendingBattleId == 0L || pendingBattleId == battleId) {
            return false;
        }
        log.warn("jianghu silver fee of another battle is not settled yet, preparation rejected player={} battle_id={} "
                        + "pending_battle_id={} review_after_ms={}", id(player), Long.toUnsignedString(battleId),
                Long.toUnsignedString(pendingBattleId), player.jianghu().getPendingSilverFeeReviewAfterMs());
        return true;
    }

    /**
     * 退还这一局预扣的银两：先入账、成功之后才清标记。玩家正在交出或入账失败时标记留着，由终局复核下一轮再退。
     *
     * @return 存档内容变了（退了钱，或清掉了金额不合法的坏标记）；调用方随后请求一次存盘
     */
    public boolean refundPendingSilverFee(ScenePlayer player, long battleId, String reason) {
        PlayerJianghuState state = player.jianghu();
        if (battleId == 0L || state.getPendingSilverFeeBattleId() != battleId) {
            return false;
        }
        long amount = state.getPendingSilverFeeAmount();
        if (player.frozen()) {
            log.warn("jianghu silver fee refund postponed, player is being handed over player={} battle_id={} amount={} reason={}",
                    id(player), Long.toUnsignedString(battleId), amount, reason);
            return false;
        }
        if (amount > 0L) {
            Wallet.Change credited = currency.add(player, Wallet.GOLD, amount, AssetAudit.Reason.JIANGHU_DUEL_REFUND, battleId,
                    clockMs.getAsLong() / 1000L);
            if (!credited.ok()) {
                log.error("jianghu silver fee refund was not credited, marker kept for the next review player={} battle_id={} "
                                + "amount={} reason={} tip={}", id(player), Long.toUnsignedString(battleId), amount, reason,
                        credited.tipId());
                return false;
            }
            log.info("jianghu silver fee refunded player={} battle_id={} amount={} reason={}", id(player),
                    Long.toUnsignedString(battleId), amount, reason);
        } else {
            // 预扣只会写正数金额，别的值只可能是坏数据：没有可退的钱，清掉免得一直挡住新的战书
            log.error("jianghu silver fee marker carries an invalid amount, cleared without refund player={} battle_id={} amount={}",
                    id(player), Long.toUnsignedString(battleId), Long.toUnsignedString(amount));
        }
        player.setJianghu(clearPendingSilverFee(state.toBuilder()).build());
        return true;
    }

    /** 缺陷兜底：终局 COMPLETE 且结算已在本实体应用过，标记却还在。按已消耗清掉、不退；返回 true 时调用方计数并存盘。 */
    public boolean consumePendingSilverFee(ScenePlayer player, long battleId) {
        PlayerJianghuState state = player.jianghu();
        if (battleId == 0L || state.getPendingSilverFeeBattleId() != battleId || player.frozen()) {
            return false;
        }
        log.error("jianghu silver fee marker outlived its applied settlement, cleared without refund player={} battle_id={} amount={}",
                id(player), Long.toUnsignedString(battleId), state.getPendingSilverFeeAmount());
        player.setJianghu(clearPendingSilverFee(state.toBuilder()).build());
        return true;
    }

    // ================================================================== 结算

    /**
     * 应用一份天墉生死状结算里属于江湖的部分：结清预扣的银两、发起方队长扣 1 张金帖、败方挂印记、雪耻的一方清印记。
     * 会失败的先全部预检完再一起落，延后时零改动。经验、掉落、材料、赛季、试炼与游历一律不发。
     */
    public DuelSettlement applySettlement(ScenePlayer player, BattleSettlementData settlement) {
        long battleId = settlement.getBattleId();
        long nowMs = clockMs.getAsLong();
        // 0 回合流局等同没打：退银两、不扣金帖、不挂印记
        boolean fought = settlement.getOutcome() != eBattleOutcome.BATTLE_OUTCOME_VOID && settlement.getTotalRounds() != 0;
        PlayerJianghuState.Builder next = ownedByCurrent(player);
        long silverRefund = 0L;
        if (next.getPendingSilverFeeBattleId() == battleId) {
            silverRefund = fought ? 0L : next.getPendingSilverFeeAmount();
            clearPendingSilverFee(next);
        }
        Map<Integer, Long> consumed = Map.of();
        if (fought && settlement.hasJianghuDuel()) {
            Rule rule = rule();
            JianghuDuelBattleContext duel = settlement.getJianghuDuel();
            if (duel.getWritTier() == TIER_GOLD_ITEM && duel.getChallengerCaptainId() == player.playerId()) {
                consumed = Map.of(rule.goldWritItemId() != 0 ? rule.goldWritItemId() : DEFAULT_GOLD_WRIT_ITEM_ID, 1L);
            }
            int markSeconds = rule.defeatMarkDurationSec() != 0 ? rule.defeatMarkDurationSec()
                    : Rule.MISSING.defeatMarkDurationSec();
            updateDefeatMark(next, settlement, duel, nowMs, nowMs + Integer.toUnsignedLong(markSeconds) * 1000L);
        }
        if (silverRefund > 0L && currency.checkAdd(player, Wallet.GOLD, silverRefund, AssetAudit.Reason.JIANGHU_DUEL_REFUND,
                nowMs / 1000L) != 0) {
            return new DuelSettlement(SettlementResult.DEFERRED_CURRENCY, Map.of());
        }
        if (!consumed.isEmpty()) {
            var writ = bags.prepareBattle(player, battleId, consumed, Map.of());
            if (writ.tip() != 0) {
                return new DuelSettlement(SettlementResult.DEFERRED_LEDGER, Map.of());
            }
            writ.commitBattle(battleId);
        }
        if (silverRefund > 0L && !currency.add(player, Wallet.GOLD, silverRefund, AssetAudit.Reason.JIANGHU_DUEL_REFUND, battleId,
                nowMs / 1000L).ok()) {
            throw new IllegalStateException("jianghu silver refund passed the check but was not credited");
        }
        player.setJianghu(next.build());
        return new DuelSettlement(null, consumed);
    }

    private static void updateDefeatMark(PlayerJianghuState.Builder next, BattleSettlementData settlement,
                                         JianghuDuelBattleContext duel, long nowMs, long expiresAtMs) {
        boolean sideA = settlement.getPlayerTeamIndex() == 0;
        boolean sideAWon = settlement.getOutcome() == eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN;
        boolean decided = sideAWon || settlement.getOutcome() == eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN;
        if (!decided || settlement.getPlayerTeamIndex() > 1) {
            return;
        }
        long rivalCaptainId = sideA ? duel.getTargetCaptainId() : duel.getChallengerCaptainId();
        long rivalGuildId = sideA ? duel.getSideBGuildId() : duel.getSideAGuildId();
        if (sideA != sideAWon) {
            // 同一局重复到达不重挂（印记的到期时刻不能被重投往后推）
            if (next.getDefeatMarkBattleId() == settlement.getBattleId()) {
                return;
            }
            boolean guildDuel = duel.getSideAGuildId() != 0L && duel.getSideBGuildId() != 0L
                    && duel.getSideAGuildId() != duel.getSideBGuildId();
            String rivalName = guildDuel ? (sideA ? duel.getSideBGuildName() : duel.getSideAGuildName())
                    : sideA ? duel.getTargetCaptainName() : duel.getChallengerCaptainName();
            next.setDefeatMarkExpiresAtMs(expiresAtMs)
                    .setDefeatMarkWinnerId(guildDuel ? rivalGuildId : rivalCaptainId)
                    .setDefeatMarkWinnerName(rivalName)
                    .setDefeatMarkStyleId(duel.getWritTier() == TIER_GOLD_ITEM ? 2 : 1)
                    .setDefeatMarkIsGuildName(guildDuel)
                    .setDefeatMarkBattleId(settlement.getBattleId());
            return;
        }
        long revengeTarget = next.getDefeatMarkIsGuildName() ? rivalGuildId : rivalCaptainId;
        if (next.getDefeatMarkExpiresAtMs() > nowMs && revengeTarget != 0L && revengeTarget == next.getDefeatMarkWinnerId()) {
            clearDefeatMark(next);
        }
    }

    // ================================================================== 小件

    /** 扣可交易银两：不够回「战书或银两不足」，其余拒绝（交出冻结等）回 1006。 */
    private int debitSilver(ScenePlayer player, long cost, AssetAudit.Reason reason, long correlationId) {
        Wallet.Change change = currency.deduct(player, Wallet.GOLD, cost, reason, correlationId);
        if (change.ok()) {
            return OK;
        }
        return change.tipId() == AssetErrorTip.asset_error.kAssetCurrencyInsufficient_VALUE ? INSUFFICIENT_FEE
                : FEATURE_UNAVAILABLE;
    }

    /** 人物背包里没被任何一局预留占住的数量。 */
    private static long removable(ScenePlayer player, int itemId) {
        return itemId == 0 ? 0L : Math.max(0L, player.bags().bag(BagType.INVENTORY).total(itemId)
                - player.battleReservations().totalReserved(itemId));
    }

    /** 角色归属修订号（官方过户才变，与登录代次 {@code owner_epoch} 无关）；没有准入凭证时为 0 = 不知道，不做归属判断。 */
    private static long ownerRevision(ScenePlayer player) {
        return player.admission() == null ? 0L : player.admission().getOwnerRevision();
    }

    private static boolean ownerChanged(ScenePlayer player) {
        long current = ownerRevision(player);
        long recorded = player.jianghu().getOwnerRevision();
        return current != 0L && recorded != 0L && recorded != current;
    }

    /** 归到现任号主名下的状态：换过手就先清掉旧号主的印记与徽记；待退银两是角色的钱，不清。 */
    private static PlayerJianghuState.Builder ownedByCurrent(ScenePlayer player) {
        PlayerJianghuState.Builder state = player.jianghu().toBuilder();
        if (ownerChanged(player)) {
            clearDefeatMark(state);
            state.clearClearBadgeExpiresAtMs().clearClearBadgeStyleId();
        }
        long current = ownerRevision(player);
        return current == 0L ? state : state.setOwnerRevision(current);
    }

    private static void clearDefeatMark(PlayerJianghuState.Builder state) {
        state.clearDefeatMarkExpiresAtMs().clearDefeatMarkWinnerId().clearDefeatMarkWinnerName()
                .clearDefeatMarkStyleId().clearDefeatMarkIsGuildName().clearDefeatMarkBattleId();
    }

    private static PlayerJianghuState.Builder clearPendingSilverFee(PlayerJianghuState.Builder state) {
        return state.clearPendingSilverFeeBattleId().clearPendingSilverFeeAmount().clearPendingSilverFeeReviewAfterMs();
    }

    private static String id(ScenePlayer player) {
        return Long.toUnsignedString(player.playerId());
    }
}
