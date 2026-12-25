package com.game.scene.equip;

import static com.game.scene.world.SceneMessageIds.tip;

import com.game.audit.PaidTo;
import com.game.localization.ServerTextIds;
import com.game.player.store.state.ClientRequestRecordState;
import com.game.player.store.state.EquipmentFixedAffixState;
import com.game.player.store.state.EquipmentGemState;
import com.game.player.store.state.EquipmentMaterialRewardLedgerState;
import com.game.player.store.state.EquipmentState;
import com.game.player.store.state.MailOutboxEntryState;
import com.game.player.store.state.PlayerState;
import com.game.proto.BagItemInfo;
import com.game.proto.BattleSettlementData;
import com.game.proto.ClaimEquipmentMaterialRewardRequest;
import com.game.proto.ClaimEquipmentMaterialRewardResponse;
import com.game.proto.CommitEquipmentCraftRequest;
import com.game.proto.CommitEquipmentCraftResponse;
import com.game.proto.CraftMasteryInfo;
import com.game.proto.CraftProxyStallInfo;
import com.game.proto.EquipAffixQualityInfo;
import com.game.proto.EquipmentCraftChoice;
import com.game.proto.EquipmentCraftMaterial;
import com.game.proto.EquipmentCraftPreview;
import com.game.proto.EquipmentCraftRecipe;
import com.game.proto.EquipmentMaterialRewardSnapshot;
import com.game.proto.GetEquipmentCraftRulesResponse;
import com.game.proto.GetEquipmentMaterialRewardResponse;
import com.game.proto.PolishStepTrace;
import com.game.proto.PreviewEquipmentCraftRequest;
import com.game.proto.PreviewEquipmentCraftResponse;
import com.game.proto.eBattleOutcome;
import com.game.proto.match.MatchMode;
import com.game.scene.attribute.AttributeService;
import com.game.scene.audit.AssetAudit;
import com.game.scene.bag.BagFeature;
import com.game.scene.bag.BagService;
import com.game.scene.craft.CraftProxyStallDirectory;
import com.game.scene.craft.ProxyOrderReads;
import com.game.scene.currency.CurrencyService;
import com.game.scene.mail.PlayerMailOutboxService;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.player.Bag;
import com.game.scene.player.BagItem;
import com.game.scene.player.BagType;
import com.game.scene.player.PlayerBags;
import com.game.scene.player.PlayerClientRequestLedger;
import com.game.scene.player.PlayerClientRequestLedger.Verdict;
import com.game.scene.player.PlayerLevels;
import com.game.scene.player.Wallet;
import com.game.scene.world.SceneClock;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.SceneWorld;
import com.game.scene.world.SwitchPhase;
import com.game.table.CommonErrorTip;
import com.game.table.EquipAffixQualityTable;
import com.game.table.EquipArtifactTable;
import com.game.table.EquipErrorTip.equip_error;
import com.game.table.EquipV1AffixTable;
import com.game.table.ItemTable;
import com.google.protobuf.ByteString;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.IntUnaryOperator;

/**
 * 装备打造 / 首次安装固定词条 / 重铸换条 / 品相打磨（404–406）与装备材料自选领取（407–408；对齐 C++
 * {@code PlayerEquipmentV1System} / {@code PlayerEquipmentMaterialRewardSystem}）。仅在场景逻辑线程调用。
 */
public final class EquipmentCraftService {

    public static final int DAILY_LIMIT = PlayerClientRequestLedger.DAILY_MATERIAL_LIMIT;
    public static final int MAX_CLAIM_BATCH_UNITS = PlayerClientRequestLedger.MAX_CLAIM_BATCH_UNITS;
    public static final int MIN_CLAIM_STEP_UNITS = PlayerClientRequestLedger.MIN_CLAIM_STEP_UNITS;
    public static final int BATTLE_UNITS = PlayerClientRequestLedger.BATTLE_MATERIAL_UNITS;
    public static final int BONUS_UNITS = PlayerClientRequestLedger.BONUS_MATERIAL_UNITS;
    public static final int LIFETIME_LIMIT = PlayerClientRequestLedger.LIFETIME_MATERIAL_LIMIT;
    public static final int TRADABLE_LIFETIME_LIMIT = PlayerClientRequestLedger.TRADABLE_LIFETIME_LIMIT;
    public static final int WEEKLY_LIMIT = PlayerClientRequestLedger.WEEKLY_MATERIAL_LIMIT;
    public static final int WEEKLY_ROLLOVER_MAX_WEEKS = PlayerClientRequestLedger.WEEKLY_MATERIAL_ROLLOVER_MAX_WEEKS;
    public static final int WEEKLY_ROLLOVER_MAX_POOL = PlayerClientRequestLedger.WEEKLY_MATERIAL_ROLLOVER_MAX_POOL;

    /** 阶段二周滚存蓄水池快照（周一 05:00 +150 滚存，最高蓄至 4 周 = 600 份，抗时钟回拨）。 */
    public record Stage2WeekState(int earned, int poolCap, boolean clockRollback) {
    }

    public static Stage2WeekState resolveStage2WeekState(EquipmentMaterialRewardLedgerState state, long weekStart) {
        if (state == null || state.getWeekStartsAtMs() == 0L) {
            return new Stage2WeekState(0, WEEKLY_LIMIT, false);
        }
        int rawPrevCap = state.getStage2PoolCap();
        int prevCap = rawPrevCap == 0
                ? WEEKLY_LIMIT
                : Math.max(WEEKLY_LIMIT, Math.min(WEEKLY_ROLLOVER_MAX_POOL, rawPrevCap));
        if (Long.compareUnsigned(weekStart, state.getWeekStartsAtMs()) < 0) {
            return new Stage2WeekState(state.getEarnedThisWeek(), prevCap, true);
        }
        if (weekStart == state.getWeekStartsAtMs()) {
            return new Stage2WeekState(state.getEarnedThisWeek(), prevCap, false);
        }
        long elapsedWeeks = Long.divideUnsigned(weekStart - state.getWeekStartsAtMs(), WEEK_MS);
        if (elapsedWeeks == 0L) {
            elapsedWeeks = 1L;
        }
        int earnedPrev = state.getEarnedThisWeek();
        int carry = Integer.compareUnsigned(prevCap, earnedPrev) > 0 ? (prevCap - earnedPrev) : 0;
        long addedWeeks = Math.min(elapsedWeeks, (long) WEEKLY_ROLLOVER_MAX_WEEKS);
        long addedQuota = addedWeeks * (long) WEEKLY_LIMIT;
        long total = Integer.toUnsignedLong(carry) + addedQuota;
        int capped = (int) Math.min((long) WEEKLY_ROLLOVER_MAX_POOL, Math.max((long) WEEKLY_LIMIT, total));
        return new Stage2WeekState(0, capped, false);
    }
    public static final int PVP_MIN_ROUNDS_FOR_LOSS = 3;
    public static final int PVP_MIN_MANUAL_ROUNDS_FOR_LOSS = 2;
    public static final int CRAFTING_MATERIAL_ID = 3001;
    public static final int ENHANCEMENT_STONE_ID = 3002;
    public static final int REFINE_TALISMAN_ID = 3421;
    private static final long DAY_MS = 86_400_000L;
    private static final long WEEK_MS = 7L * DAY_MS;
    /** UTC+8 05:00 换日偏移（UTC + 3h）。 */
    private static final long SHIFT_MS = 10_800_000L;
    /** 1970-01-04 21:00:00 UTC = 1970-01-05 05:00:00 UTC+8（首个完整周一 05:00 切周基准）。 */
    private static final long FIRST_MONDAY_05_UTC8_MS = 3L * DAY_MS + 21L * 3_600_000L;

    /** 单局战斗材料额度增量与防挂机裁决明细（供结算记录与 BattleEndS2C 共用）。 */
    public record BattleCreditDelta(int totalUnitsAdded, int tradableUnitsAdded, boolean pvpLossIneligible) {
        public static final BattleCreditDelta NONE = new BattleCreditDelta(0, 0, false);
    }

    private record BattleEvaluation(boolean eligible, boolean isWin, boolean pvpLossIneligible,
                                    int baseUnits, int bonusUnits) {
        static final BattleEvaluation INELIGIBLE = new BattleEvaluation(false, false, false, 0, 0);
    }

    static final int OK = 0;
    static final int INVALID_TABLE_DATA = CommonErrorTip.common_error.kInvalidTableData_VALUE;
    static final int SERVICE_UNAVAILABLE = CommonErrorTip.common_error.kServiceUnavailable_VALUE;
    static final int INVALID_PARAMETER = CommonErrorTip.common_error.kInvalidParameter_VALUE;
    static final int FEATURE_UNAVAILABLE = CommonErrorTip.common_error.kFeatureUnavailable_VALUE;

    public record CommitResult(CommitEquipmentCraftResponse response, boolean attributesChanged,
                               boolean mutated, ScenePlayer creditedProxyMaster) {
        public CommitResult(CommitEquipmentCraftResponse response, boolean attributesChanged) {
            this(response, attributesChanged, false, null);
        }
    }

    private static final class Prepared {
        int configId;
        long itemId;
        boolean originalBound;
        boolean resultBound;
        EquipmentState resultEquipment = EquipmentState.getDefaultInstance();
        BagType holder = BagType.INVENTORY;
        final Map<Integer, Long> consumed = new LinkedHashMap<>();
        int materialId;
        int materialCount;
        int extraMaterialId;
        int extraMaterialCount;
        long baseGoldCost;
        long proxyFeeGold;
        long proxyMasterPlayerId;
        /** 署名者（本人或代打宗师）此刻佩戴的雅号。 */
        int signerTitleId;
        String proxyMasterName = "";
        boolean teamFreeProxyApplied;
        int effectiveMasteryTier = EquipCraftQualityRules.MASTERY_APPRENTICE;
        int targetAffixIndex = -1;
        boolean polishExempt;
        boolean rerollQualityOnReforge;
        boolean tradableOnly;
        boolean willBindItem;
        boolean bindConfirmBlocked;
        /** 连磨磨到这一档就停；0 = 单次打磨。 */
        int polishTargetTier;
        /** 这一单最多打磨几手：保底余量、可用的砂与付得起的银两三者取最小，至少 1 手。 */
        int maxPolishAttempts = 1;

        /** 手续费买来的东西解封之后还在（升档）：装备又解得开时，绑定着也只收流通银两。 */
        boolean strictBaseGold;

        /** 系统手续费能不能先扣绑银（同 C++ {@code AllowsBindGoldForBaseFee}）。 */
        boolean baseFeeMayUseBindGold() {
            return originalBound && !strictBaseGold;
        }

        /** 只收流通银两的部分：代打费，以及不能用绑银付的系统手续费（防绑银洗进可交易物）。 */
        long strictGold(int attempts) {
            return attempts * (proxyFeeGold + (baseFeeMayUseBindGold() ? 0L : baseGoldCost));
        }

        /** 先扣绑银、不足再补流通银两的部分。 */
        long preferBindGold(int attempts) {
            return baseFeeMayUseBindGold() ? attempts * baseGoldCost : 0L;
        }

        long totalGold(int attempts) {
            return attempts * (baseGoldCost + proxyFeeGold);
        }
    }

    private final EquipmentRules rules;
    private final EquipmentDisplay display;
    private final BagService bags;
    private final CurrencyService currency;
    private final AttributeService attributes;
    private final SceneMetrics metrics;
    private final SceneClock clock;
    private final int rulesError;
    private final GetEquipmentCraftRulesResponse baseRules;
    private CraftProxyStallDirectory proxyDirectory;
    private PlayerMailOutboxService mailOutbox;
    private IntUnaryOperator qualityRoll;

    public EquipmentCraftService(EquipmentRules rules, BagService bags, CurrencyService currency,
                                 AttributeService attributes, SceneMetrics metrics, SceneClock clock) {
        this.rules = Objects.requireNonNull(rules);
        this.display = new EquipmentDisplay(rules);
        this.bags = Objects.requireNonNull(bags);
        this.currency = currency;
        this.attributes = Objects.requireNonNull(attributes);
        this.metrics = Objects.requireNonNull(metrics);
        this.clock = Objects.requireNonNull(clock);
        GetEquipmentCraftRulesResponse.Builder built = GetEquipmentCraftRulesResponse.newBuilder();
        this.rulesError = buildBaseRules(rules.tables(), display, built);
        this.baseRules = this.rulesError == OK ? built.build() : GetEquipmentCraftRulesResponse.getDefaultInstance();
    }

    /** 绑定跨节点/离线名匠代打共享摊位目录与待寄个人邮件出箱服务（未绑定时不支持离线代打）。 */
    public EquipmentCraftService withProxyInfrastructure(CraftProxyStallDirectory proxyDirectory,
                                                         PlayerMailOutboxService mailOutbox) {
        this.proxyDirectory = proxyDirectory;
        this.mailOutbox = mailOutbox;
        return this;
    }

    /** 仅测试注入确定性品相掷骰函数（传 null 恢复默认随机源）。 */
    public void setQualityRollForTest(IntUnaryOperator qualityRoll) {
        this.qualityRoll = qualityRoll;
    }

    public long nowMillis() {
        return clock.epochMillis();
    }

    public static CraftMasteryInfo buildForgeMastery(ScenePlayer player) {
        int exp = player.craft().forgeMasteryExp();
        int tier = EquipCraftQualityRules.masteryTierForExp(exp);
        return CraftMasteryInfo.newBuilder()
                .setTier(tier)
                .setTierName(EquipCraftQualityRules.masteryTierName(tier))
                .setExp(exp)
                .setNextTierExp(EquipCraftQualityRules.masteryNextExp(exp))
                .setTopQualityRateBps(EquipCraftQualityRules.forgeTopQualityRateBps(tier))
                .build();
    }

    /** 404 获取打造配方、固定词条目录、5 档品相公示表、权威指纹、forge_revision 与铸器熟练度。 */
    public GetEquipmentCraftRulesResponse getRules(ScenePlayer player) {
        if (!player.clientRequestLedger().isValid()) {
            return GetEquipmentCraftRulesResponse.newBuilder().setErrorMessage(tip(SERVICE_UNAVAILABLE)).build();
        }
        if (rulesError != OK) {
            return GetEquipmentCraftRulesResponse.newBuilder().setErrorMessage(tip(rulesError)).build();
        }
        return baseRules.toBuilder()
                .setErrorMessage(tip(OK))
                .setForgeRevision(player.clientRequestLedger().forgeRevision())
                .setForgeMastery(buildForgeMastery(player))
                .build();
    }

    /** 405 预览打造、首次装条、重铸换条或品相打磨。 */
    public PreviewEquipmentCraftResponse preview(ScenePlayer player, PreviewEquipmentCraftRequest request,
                                                 SceneWorld world, ProxyOrderReads reads) {
        if (!player.clientRequestLedger().isValid()) {
            return PreviewEquipmentCraftResponse.newBuilder().setErrorMessage(tip(SERVICE_UNAVAILABLE)).build();
        }
        if (!request.hasChoice() || !request.getUnknownFields().asMap().isEmpty()) {
            return PreviewEquipmentCraftResponse.newBuilder().setErrorMessage(tip(INVALID_PARAMETER)).build();
        }
        if (rulesError != OK) {
            return PreviewEquipmentCraftResponse.newBuilder().setErrorMessage(tip(rulesError)).build();
        }
        int[] errorOut = new int[1];
        Prepared prepared = prepareChoice(player, request.getChoice(), world, reads, errorOut);
        if (prepared == null) {
            return PreviewEquipmentCraftResponse.newBuilder().setErrorMessage(tip(errorOut[0])).build();
        }
        EquipmentState previewEquipment = prepared.resultEquipment;
        if (prepared.itemId != 0L && prepared.resultBound && !prepared.originalBound) {
            previewEquipment = previewEquipment.toBuilder().setBoundFromTradable(true).build();
        }
        if (request.getChoice().getOperation() == EquipmentCraftChoice.Operation.POLISH_AFFIX
                && prepared.targetAffixIndex >= 0) {
            EquipmentFixedAffixState cur = previewEquipment.getFixedAffixes(prepared.targetAffixIndex);
            if (request.getChoice().getUseGuaranteeCharm()
                    || Integer.compareUnsigned(cur.getPolishPityCount() + 1, EquipCraftQualityRules.POLISH_PITY_LIMIT) >= 0) {
                EquipmentState.Builder eb = previewEquipment.toBuilder();
                eb.getFixedAffixesBuilder(prepared.targetAffixIndex)
                        .setQualityTier(EquipCraftQualityRules.MAX_QUALITY_TIER)
                        .setPolishPityCount(0);
                previewEquipment = eb.build();
            }
        }
        int unavailable = checkAvailability(player, prepared, false);
        EquipmentCraftPreview.Builder preview = EquipmentCraftPreview.newBuilder()
                .setChoice(request.getChoice())
                .setRulesFingerprint(baseRules.getRulesFingerprint())
                .setExpectedForgeRevision(player.clientRequestLedger().forgeRevision())
                .setResult(buildProductPreview(prepared.configId, prepared.itemId,
                        prepared.resultBound, previewEquipment))
                .setGoldCost(prepared.baseGoldCost)
                .setProxyFeeGold(prepared.proxyFeeGold)
                .setTeamFreeProxyApplied(prepared.teamFreeProxyApplied)
                .setWillBindItem(prepared.willBindItem)
                .setMaxPolishAttempts(prepared.maxPolishAttempts)
                .setAvailable(unavailable == OK);
        if (request.getChoice().getOperation() == EquipmentCraftChoice.Operation.POLISH_AFFIX) {
            preview.setMaxPolishSandCost(prepared.maxPolishAttempts * EquipCraftQualityRules.POLISH_SAND_COUNT)
                    .setMaxPolishGoldCost(prepared.totalGold(prepared.maxPolishAttempts));
        }
        if (prepared.materialId != 0 && prepared.materialCount != 0) {
            preview.setMaterial(buildMaterial(player, prepared.materialId, prepared.materialCount, prepared.tradableOnly));
        }
        if (prepared.extraMaterialId != 0 && prepared.extraMaterialCount != 0) {
            preview.setExtraMaterial(buildMaterial(player, prepared.extraMaterialId, prepared.extraMaterialCount, prepared.tradableOnly));
        }
        if (prepared.proxyMasterPlayerId != 0L) {
            preview.setProxyMasterPlayerId(prepared.proxyMasterPlayerId)
                    .setProxyMasterTitleId(prepared.signerTitleId)
                    .setProxyMasterName(prepared.proxyMasterName);
        }
        if (unavailable != OK) {
            preview.setUnavailableTip(unavailable);
        }
        return PreviewEquipmentCraftResponse.newBuilder()
                .setErrorMessage(tip(OK))
                .setPreview(preview)
                .build();
    }

    /** 406 原子提交打造、首次装条、重铸换条或品相打磨（幂等重放优先于水位/冻结/战斗闸）。 */
    public CommitResult commit(ScenePlayer player, CommitEquipmentCraftRequest request, BagFeature bagView,
                               SceneWorld world, ProxyOrderReads reads) {
        long reqId = request.getClientRequestId();
        PlayerClientRequestLedger ledger = player.clientRequestLedger();
        if (!ledger.isValid()) {
            return new CommitResult(rejectCraft(reqId, ledger.forgeRevision(), SERVICE_UNAVAILABLE, false), false);
        }
        if (reqId == 0 || !request.hasChoice() || !request.getUnknownFields().asMap().isEmpty()) {
            return new CommitResult(rejectCraft(reqId, ledger.forgeRevision(), INVALID_PARAMETER, true), false);
        }
        ByteString fingerprint = PlayerClientRequestLedger.fingerprint(request.toBuilder().clearClientRequestId().build());
        var check = ledger.check(reqId, PlayerClientRequestLedger.KIND_EQUIPMENT_CRAFT, fingerprint);
        if (check.verdict() == Verdict.REPLAY) {
            return new CommitResult(appliedCraft(player, check.record(), true, List.of(), bagView), false);
        }
        if (check.verdict() == Verdict.MISMATCH) {
            return new CommitResult(rejectCraft(reqId, ledger.forgeRevision(), INVALID_PARAMETER, true), false);
        }
        if (request.getExpectedForgeRevision() != ledger.forgeRevision()) {
            return new CommitResult(rejectCraft(reqId, ledger.forgeRevision(), equip_error.kEquipEnhanceLevelChanged_VALUE, false), false);
        }
        if (rulesError != OK) {
            return new CommitResult(rejectCraft(reqId, ledger.forgeRevision(), rulesError, true), false);
        }
        if (!request.getRulesFingerprint().equals(baseRules.getRulesFingerprint())) {
            return new CommitResult(rejectCraft(reqId, ledger.forgeRevision(), INVALID_PARAMETER, true), false);
        }
        int[] errorOut = new int[1];
        Prepared prepared = prepareChoice(player, request.getChoice(), world, reads, errorOut);
        if (prepared == null) {
            return new CommitResult(rejectCraft(reqId, ledger.forgeRevision(), errorOut[0], true), false);
        }
        // 买家只同意付到预览里看到的代打费：此刻更贵（宗师调了价、已经不同队）就不成交，更便宜照实际收。
        if (Long.compareUnsigned(prepared.proxyFeeGold, request.getMaxProxyFeeGold()) > 0) {
            return new CommitResult(rejectCraft(reqId, ledger.forgeRevision(),
                    equip_error.kEquipProxyFeeChanged_VALUE, true), false);
        }
        int unavailable = checkAvailability(player, prepared, true);
        if (unavailable != OK) {
            return new CommitResult(rejectCraft(reqId, ledger.forgeRevision(), unavailable, true), false);
        }

        // 计算品相掷骰、保底进度与宗师署名（全部先在局部变量算妥，无半写）。
        EquipmentCraftChoice.Operation op = request.getChoice().getOperation();
        EquipmentState.Builder nextEquip = prepared.resultEquipment.toBuilder();
        int resultQualityTier = 0;
        int resultPolishPityCount = 0;
        boolean guaranteedByPity = false;
        List<PolishStepTrace> polishSteps = new ArrayList<>();
        if ((op == EquipmentCraftChoice.Operation.INSTALL_AFFIX || prepared.rerollQualityOnReforge)
                && prepared.targetAffixIndex >= 0) {
            int tier = prepared.polishExempt
                    ? EquipCraftQualityRules.MAX_QUALITY_TIER
                    : rollQualityForMastery(prepared.effectiveMasteryTier);
            nextEquip.getFixedAffixesBuilder(prepared.targetAffixIndex)
                    .setQualityTier(tier)
                    .setPolishPityCount(0);
            resultQualityTier = tier;
        } else if (op == EquipmentCraftChoice.Operation.REFORGE_AFFIX && prepared.targetAffixIndex >= 0) {
            EquipmentFixedAffixState target = nextEquip.getFixedAffixes(prepared.targetAffixIndex);
            resultQualityTier = EquipCraftQualityRules.effectiveQualityTier(target.getQualityTier(), prepared.polishExempt);
            resultPolishPityCount = target.getPolishPityCount();
        } else if (op == EquipmentCraftChoice.Operation.POLISH_AFFIX && prepared.targetAffixIndex >= 0) {
            EquipmentFixedAffixState.Builder target = nextEquip.getFixedAffixesBuilder(prepared.targetAffixIndex);
            resultQualityTier = EquipCraftQualityRules.effectiveQualityTier(target.getQualityTier(), false);
            resultPolishPityCount = target.getPolishPityCount();
            do {
                int rolledTier = rollQualityForMastery(prepared.effectiveMasteryTier);
                EquipCraftQualityRules.PolishResult polished = EquipCraftQualityRules.resolvePolish(
                        resultQualityTier, resultPolishPityCount, rolledTier, request.getChoice().getUseGuaranteeCharm());
                polishSteps.add(PolishStepTrace.newBuilder()
                        .setAttemptIndex(polishSteps.size() + 1)
                        .setRolledTier(rolledTier)
                        .setTierBefore(resultQualityTier)
                        .setTierAfter(polished.newTier())
                        .setGuaranteedByPity(polished.guaranteedByPity())
                        .build());
                resultQualityTier = polished.newTier();
                resultPolishPityCount = polished.newPityCount();
                guaranteedByPity |= polished.guaranteedByPity();
            } while (polishSteps.size() < prepared.maxPolishAttempts
                    && resultQualityTier < EquipCraftQualityRules.MAX_QUALITY_TIER
                    && resultQualityTier < prepared.polishTargetTier);
            target.setQualityTier(resultQualityTier).setPolishPityCount(resultPolishPityCount);
            // 砂、银两与代打费都只按实际打磨的手数收。
            prepared.consumed.put(EquipCraftQualityRules.POLISH_SAND_CONFIG_ID,
                    (long) polishSteps.size() * EquipCraftQualityRules.POLISH_SAND_COUNT);
        }
        int attempts = Math.max(1, polishSteps.size());

        // 宗师（本人或主城原子代打宗师）产出极品非豁免词条时永久刻上宗师署名（0 战力加成）。
        if ((op == EquipmentCraftChoice.Operation.INSTALL_AFFIX || op == EquipmentCraftChoice.Operation.POLISH_AFFIX)
                && !prepared.polishExempt
                && resultQualityTier == EquipCraftQualityRules.MAX_QUALITY_TIER
                && prepared.effectiveMasteryTier == EquipCraftQualityRules.MASTERY_MASTER) {
            nextEquip.setCrafterPlayerId(prepared.proxyMasterPlayerId != 0L ? prepared.proxyMasterPlayerId : player.playerId())
                    .setCrafterTitleId(prepared.signerTitleId)
                    .setCrafterName(prepared.proxyMasterPlayerId != 0L ? prepared.proxyMasterName : player.name());
        }

        long proxyNetGold = EquipCraftQualityRules.proxyNetGold(attempts * prepared.proxyFeeGold);
        MailOutboxEntryState proxyPayout = null;
        if (proxyNetGold > 0L) {
            proxyPayout = mailOutbox == null ? null
                    : mailOutbox.prepareProxyFee(player, prepared.proxyMasterPlayerId, proxyNetGold, reqId);
            if (proxyPayout == null) {
                return new CommitResult(rejectCraft(reqId, ledger.forgeRevision(), SERVICE_UNAVAILABLE, false), false);
            }
        }

        long strictGold = prepared.strictGold(attempts);
        long preferBindGold = prepared.preferBindGold(attempts);
        CurrencyService.PreparedDeduction payment = null;
        if (strictGold > 0L || preferBindGold > 0L) {
            if (currency == null) {
                return new CommitResult(rejectCraft(reqId, ledger.forgeRevision(),
                        equip_error.kEquipCraftGoldNotEnough_VALUE, true), false);
            }
            payment = currency.prepareSplitGoldDeduction(player, strictGold, preferBindGold);
            if (payment.tipId() != 0) {
                return new CommitResult(rejectCraft(reqId, ledger.forgeRevision(),
                        equip_error.kEquipCraftGoldNotEnough_VALUE, true), false);
            }
        }

        PlayerBags candidate = PlayerBags.restore(player.bags().toState());
        candidate.normalize(bags.tables());
        Bag candInv = candidate.bag(BagType.INVENTORY);
        List<Bag.Drawn> removed = new ArrayList<>();
        boolean consumedBound = false;
        for (Map.Entry<Integer, Long> entry : prepared.consumed.entrySet()) {
            if (entry.getValue() <= 0L) {
                continue;
            }
            Bag.DrainOutcome outcome = candInv.drainPlainExact(entry.getKey(), entry.getValue(), prepared.tradableOnly);
            removed.addAll(outcome.drawn());
            consumedBound |= outcome.consumedBound();
        }
        List<Bag.Written> gained = List.of();
        long resultItemId = prepared.itemId;
        boolean wornChanged = false;
        if (op == EquipmentCraftChoice.Operation.CREATE_ITEM) {
            Bag.AddResult created = bags.prepareEquipmentGrant(player, candidate, Map.of(prepared.configId, 1L), consumedBound);
            if (!created.ok() || created.written().isEmpty() || created.written().getFirst().guids().isEmpty()) {
                int tipId = created.tip() != OK ? created.tip() : equip_error.kEquipInternalError_VALUE;
                return new CommitResult(rejectCraft(reqId, ledger.forgeRevision(), tipId, true), false);
            }
            gained = created.written();
            resultItemId = gained.getFirst().guids().getFirst();
            BagItem createdItem = candInv.item(resultItemId);
            if (createdItem == null) {
                return new CommitResult(rejectCraft(reqId, ledger.forgeRevision(), equip_error.kEquipInternalError_VALUE, true), false);
            }
            createdItem.equipment(EquipmentState.getDefaultInstance());
        } else {
            BagItem target = candidate.bag(prepared.holder).item(resultItemId);
            if (target == null) {
                return new CommitResult(rejectCraft(reqId, ledger.forgeRevision(), equip_error.kEquipItemNotFound_VALUE, true), false);
            }
            target.equipment(nextEquip.build());
            if (op == EquipmentCraftChoice.Operation.UPGRADE_TIER) {
                target.setConfigId(prepared.configId);
            } else if (op == EquipmentCraftChoice.Operation.UNSEAL_TO_TRADABLE) {
                target.setBound(false);
            } else if (op == EquipmentCraftChoice.Operation.INHERIT_ENHANCE || consumedBound) {
                target.bindExisting();
            }
            wornChanged = prepared.holder == BagType.EQUIPMENT;
        }

        AssetAudit.Reason goldReason = (op == EquipmentCraftChoice.Operation.POLISH_AFFIX
                || op == EquipmentCraftChoice.Operation.REFORGE_AFFIX
                || op == EquipmentCraftChoice.Operation.UPGRADE_TIER)
                ? AssetAudit.Reason.EQUIP_POLISH_REFORGE
                : AssetAudit.Reason.CRAFT_PROXY_FEE;

        long newRevision = ledger.forgeRevision() + 1L;
        if (payment != null) {
            payment.commit(candidate, goldReason, reqId, proxyPayout == null ? "{\"operation\":\"equipment_craft\"}"
                    : PaidTo.extra("equipment_craft", prepared.proxyMasterPlayerId, proxyNetGold));
        } else {
            player.bags().commitPrepared(candidate);
        }
        if (proxyPayout != null) {
            // 95% 净银两写入买家同事务 PlayerState.mail_outbox，落盘确认后经 game-mail -> asset_op 异步入账。
            player.mailOutbox().append(proxyPayout);
        }
        boolean supremeProduced = (op == EquipmentCraftChoice.Operation.INSTALL_AFFIX
                || op == EquipmentCraftChoice.Operation.POLISH_AFFIX)
                && !prepared.polishExempt
                && resultQualityTier == EquipCraftQualityRules.MAX_QUALITY_TIER;
        ScenePlayer creditedProxyMaster = null;
        if (prepared.proxyMasterPlayerId != 0L) {
            creditedProxyMaster = proxyDirectory.recordOrderReputation(
                    prepared.proxyMasterPlayerId,
                    supremeProduced ? 1 : 0,
                    0,
                    proxyNetGold,
                    player.name(),
                    world.playerById(prepared.proxyMasterPlayerId));
        }
        // 本人打造/装条/打磨按实际手数涨铸器熟练度并累计本人极品次数（无体力、无日清、只增不减；代打、重铸、解封、继承与无损升档不涨）。
        if (prepared.proxyMasterPlayerId == 0L
                && op != EquipmentCraftChoice.Operation.REFORGE_AFFIX
                && op != EquipmentCraftChoice.Operation.UNSEAL_TO_TRADABLE
                && op != EquipmentCraftChoice.Operation.INHERIT_ENHANCE
                && op != EquipmentCraftChoice.Operation.UPGRADE_TIER) {
            var curCraft = player.craft().state();
            var nextCraft = curCraft.toBuilder().setForgeMasteryExp((int) Math.min(
                    Integer.toUnsignedLong(curCraft.getForgeMasteryExp()) + attempts, 0xFFFF_FFFFL));
            if (supremeProduced && curCraft.getSupremeForgedCount() != -1) {
                nextCraft.setSupremeForgedCount(curCraft.getSupremeForgedCount() + 1);
            }
            player.craft().replace(nextCraft.build());
        }
        ledger.setForgeRevision(newRevision);
        ClientRequestRecordState.Builder receipt = ClientRequestRecordState.newBuilder()
                .setKey(reqId)
                .setKind(PlayerClientRequestLedger.KIND_EQUIPMENT_CRAFT)
                .setFingerprint(fingerprint)
                .setEquipmentItemId(resultItemId)
                .setForgeRevision(newRevision)
                .setEquipmentQualityTier(resultQualityTier)
                .setEquipmentPolishPityCount(resultPolishPityCount)
                .setEquipmentGuaranteedByPity(guaranteedByPity)
                .setEquipmentPolishAttemptsUsed(polishSteps.size())
                .setEquipmentActualGoldSpent(prepared.totalGold(attempts));
        ledger.remember(receipt);
        // 与 C++ ExchangeInventoryExact 同口径：材料记销毁、成品记入包，关联号与金币那条一样是请求号
        bags.auditEquipment(player, removed, List.of(), AssetAudit.Reason.ITEM_DESTROY, reqId, "{\"operation\":\"equipment_craft\"}");
        bags.auditEquipment(player, List.of(), gained, AssetAudit.Reason.ITEM_AWARD, reqId, "{\"operation\":\"equipment_craft\"}");
        if (wornChanged) {
            attributes.equipmentChanged(player);
        }
        return new CommitResult(appliedCraft(player, receipt.build(), false, polishSteps, bagView),
                wornChanged, true, creditedProxyMaster);
    }

    /** 407 查询装备材料自选快照。 */
    public GetEquipmentMaterialRewardResponse getMaterialReward(ScenePlayer player, long nowMs) {
        if (!player.clientRequestLedger().isValid()) {
            return GetEquipmentMaterialRewardResponse.newBuilder().setErrorMessage(tip(SERVICE_UNAVAILABLE)).build();
        }
        EquipmentMaterialRewardSnapshot.Builder snap = EquipmentMaterialRewardSnapshot.newBuilder();
        int err = fillMaterialSnapshot(player, nowMs, snap);
        if (err != OK) {
            return GetEquipmentMaterialRewardResponse.newBuilder().setErrorMessage(tip(err)).build();
        }
        return GetEquipmentMaterialRewardResponse.newBuilder()
                .setErrorMessage(tip(OK))
                .setSnapshot(snap)
                .build();
    }

    /** 408 幂等自选领取装备打造材料（3001）与强化石（3002）。 */
    public ClaimEquipmentMaterialRewardResponse claimMaterialReward(ScenePlayer player,
                                                                    ClaimEquipmentMaterialRewardRequest request,
                                                                    BagFeature bagView, long nowMs,
                                                                    SceneWorld world) {
        long reqId = request.getClientRequestId();
        PlayerClientRequestLedger ledger = player.clientRequestLedger();
        long currentRev = ledger.materialReward().getRevision();
        if (!ledger.isValid()) {
            return rejectMaterial(reqId, currentRev, SERVICE_UNAVAILABLE, false);
        }
        if (reqId == 0 || !request.getUnknownFields().asMap().isEmpty()) {
            return rejectMaterial(reqId, currentRev, INVALID_PARAMETER, true);
        }
        ByteString fingerprint = PlayerClientRequestLedger.fingerprint(request.toBuilder().clearClientRequestId().build());
        var check = ledger.check(reqId, PlayerClientRequestLedger.KIND_EQUIPMENT_MATERIAL_REWARD, fingerprint);
        if (check.verdict() == Verdict.REPLAY) {
            return appliedMaterial(player, reqId, check.record().getMaterialRewardRevision(), true, bagView, nowMs);
        }
        if (check.verdict() == Verdict.MISMATCH) {
            return rejectMaterial(reqId, currentRev, INVALID_PARAMETER, true);
        }
        if (request.getExpectedRevision() != currentRev) {
            return rejectMaterial(reqId, currentRev, FEATURE_UNAVAILABLE, false);
        }
        EquipmentMaterialRewardSnapshot.Builder snap = EquipmentMaterialRewardSnapshot.newBuilder();
        int snapErr = fillMaterialSnapshot(player, nowMs, snap);
        if (snapErr != OK) {
            return rejectMaterial(reqId, currentRev, snapErr, true);
        }
        long craftingCount = Integer.toUnsignedLong(request.getCraftingMaterialCount());
        long stoneCount = Integer.toUnsignedLong(request.getEnhancementStoneCount());
        long talismanCount = Integer.toUnsignedLong(request.getRefineTalismanCount());
        long total = craftingCount + stoneCount + talismanCount;
        if (total == 0 || total != Integer.toUnsignedLong(snap.getBatchUnits())) {
            return rejectMaterial(reqId, currentRev, INVALID_PARAMETER, true);
        }
        if (talismanCount > 0) {
            if (!snap.getWeeklyPhaseActive()) {
                return rejectMaterial(reqId, currentRev, INVALID_PARAMETER, true);
            }
            if (validMaterialItem(rules.tables().item(REFINE_TALISMAN_ID)) == null) {
                return rejectMaterial(reqId, currentRev, INVALID_TABLE_DATA, true);
            }
        }
        int writableTip = checkWritable(player, true);
        if (writableTip != OK) {
            return rejectMaterial(reqId, currentRev, writableTip, true);
        }
        if (currentRev == -1L || ledger.nextSeq() == -1L) {
            return rejectMaterial(reqId, currentRev, FEATURE_UNAVAILABLE, true);
        }
        EquipmentMaterialRewardLedgerState curState = ledger.materialReward();
        long availTradable = curState.getMigratedToV2()
                ? Math.min(curState.getAvailableTradableUnits(), curState.getAvailableUnits())
                : 0L;
        long batchTradable = Math.min(total, availTradable);
        // 天工淬灵符（3421）永远只发绑定堆；可交易份数优先分给打造材料（3001），余量给百炼石（3002）。
        long craftingTradable = Math.min(craftingCount, batchTradable);
        long craftingBound = craftingCount - craftingTradable;
        long stoneTradable = Math.min(stoneCount, batchTradable - craftingTradable);
        long stoneBound = stoneCount - stoneTradable;
        long usedTradable = craftingTradable + stoneTradable;
        // 账号级阶段一 60 份硬防线（fail-closed）：存在未由账号表确认的阶段一可交易份数时，
        // 禁止先铸造可交易材料，先触发异步同步并回 SERVICE_UNAVAILABLE，杜绝删角/双角竞态超发。
        boolean enforceAccountQuota = world != null && world.repository().supportsAccountStage1TradableSync();
        if (enforceAccountQuota && usedTradable > 0 && curState.getMigratedToV2()
                && Integer.compareUnsigned(curState.getTradableEarnedTotal(), curState.getStage1TradableConfirmed()) > 0) {
            world.syncAccountStage1Tradable(player, nowMs);
            return rejectMaterial(reqId, currentRev, SERVICE_UNAVAILABLE, false)
                    .toBuilder().setSnapshot(snap).build();
        }

        Map<Integer, Long> tradableGrants = new LinkedHashMap<>();
        if (craftingTradable > 0) {
            tradableGrants.put(CRAFTING_MATERIAL_ID, craftingTradable);
        }
        if (stoneTradable > 0) {
            tradableGrants.put(ENHANCEMENT_STONE_ID, stoneTradable);
        }
        Map<Integer, Long> boundGrants = new LinkedHashMap<>();
        if (craftingBound > 0) {
            boundGrants.put(CRAFTING_MATERIAL_ID, craftingBound);
        }
        if (stoneBound > 0) {
            boundGrants.put(ENHANCEMENT_STONE_ID, stoneBound);
        }
        if (talismanCount > 0) {
            boundGrants.put(REFINE_TALISMAN_ID, talismanCount);
        }
        PlayerBags candidate = PlayerBags.restore(player.bags().toState());
        candidate.normalize(bags.tables());
        List<Bag.Written> allWritten = new ArrayList<>();
        if (!tradableGrants.isEmpty()) {
            Bag.AddResult addedTradable = bags.prepareEquipmentGrant(player, candidate, tradableGrants, false);
            if (!addedTradable.ok()) {
                return rejectMaterial(reqId, currentRev, addedTradable.tip(), true);
            }
            allWritten.addAll(addedTradable.written());
        }
        if (!boundGrants.isEmpty()) {
            Bag.AddResult addedBound = bags.prepareEquipmentGrant(player, candidate, boundGrants, true);
            if (!addedBound.ok()) {
                return rejectMaterial(reqId, currentRev, addedBound.tip(), true);
            }
            allWritten.addAll(addedBound.written());
        }
        long newRev = currentRev + 1L;
        long nextAvailable = curState.getAvailableUnits() - total;
        long nextTradable = Math.min(availTradable - usedTradable, nextAvailable);
        EquipmentMaterialRewardLedgerState nextState = curState.toBuilder()
                .setMigratedToV2(true)
                .setAvailableUnits(nextAvailable)
                .setAvailableTradableUnits(nextTradable)
                .setRevision(newRev)
                .build();
        player.bags().commitPrepared(candidate);
        ledger.setMaterialReward(nextState);
        ledger.remember(ClientRequestRecordState.newBuilder()
                .setKey(reqId)
                .setKind(PlayerClientRequestLedger.KIND_EQUIPMENT_MATERIAL_REWARD)
                .setFingerprint(fingerprint)
                .setMaterialRewardRevision(newRev)
                .setCraftingMaterialCount(request.getCraftingMaterialCount())
                .setEnhancementStoneCount(request.getEnhancementStoneCount())
                .setRefineTalismanCount(request.getRefineTalismanCount())
                .setCraftingTradableCount((int) craftingTradable)
                .setEnhancementTradableCount((int) stoneTradable));
        bags.auditEquipment(player, List.of(), allWritten, AssetAudit.Reason.ITEM_AWARD, reqId,
                "{\"operation\":\"equipment_material_reward\"}");
        return appliedMaterial(player, reqId, newRev, false, bagView, nowMs);
    }

    /** 结算应用同帧累加两阶段装备材料自选额度，返回本次实际新增总份数（0/5/10/15）。 */
    public static int creditBattleMaterialReward(ScenePlayer player, BattleSettlementData settlement, long nowMs) {
        return creditBattleMaterialRewardDelta(player, settlement, nowMs).totalUnitsAdded();
    }

    /**
     * 结算应用同帧累加两阶段装备材料自选额度：
     * 第一阶段首套 660 份，胜局每满 10 份含至多 1 份可交易（跨角色/删角账号级硬上限 60 份）；
     * 第二阶段每周 150 份，零氪全绑定自用，持有有效仙途轻享卡（{@code afkPassExpiresAt > nowSec}）时每场有效胜局将其中 1 份解锁为市场可交易产出。
     */
    public static BattleCreditDelta creditBattleMaterialRewardDelta(ScenePlayer player, BattleSettlementData settlement, long nowMs) {
        boolean lightCardActive = Long.compareUnsigned(player.afkPassExpiresAt(), Long.divideUnsigned(nowMs, 1000L)) > 0;
        return creditBattleMaterialRewardDelta(player, settlement, nowMs, lightCardActive, player.knownAccountStage1TradableUsed());
    }

    public static BattleCreditDelta creditBattleMaterialRewardDelta(ScenePlayer player, BattleSettlementData settlement,
                                                                    long nowMs, boolean lightCardActive,
                                                                    int accountStage1TradableUsed) {
        BattleEvaluation eval = evaluateBattle(settlement);
        if (!eval.eligible()) {
            return new BattleCreditDelta(0, 0, eval.pvpLossIneligible());
        }
        PlayerClientRequestLedger ledger = player.clientRequestLedger();
        if (!ledger.isValid()) {
            return BattleCreditDelta.NONE;
        }
        long[] day = resolveDay(nowMs);
        long[] week = resolveWeek(nowMs);
        if (day == null || week == null) {
            return BattleCreditDelta.NONE;
        }
        long weekStart = week[0];
        EquipmentMaterialRewardLedgerState prev = ledger.materialReward();
        int prevLifetime = prev.getMigratedToV2() ? prev.getLifetimeEarned() : 0;
        int prevTradableTotal = prev.getMigratedToV2() ? prev.getTradableEarnedTotal() : 0;
        long prevAvailableTradable = prev.getMigratedToV2() ? prev.getAvailableTradableUnits() : 0L;
        int grossUnits = eval.baseUnits() + eval.bonusUnits();

        int addTotal;
        int addTradable = 0;
        EquipmentMaterialRewardLedgerState.Builder next = prev.toBuilder();

        if (Integer.compareUnsigned(prevLifetime, LIFETIME_LIMIT) < 0) {
            int stage1Remain = LIFETIME_LIMIT - prevLifetime;
            addTotal = Math.min(grossUnits, stage1Remain);
            addTradable = 0;
            if (Long.compareUnsigned(prev.getAvailableUnits(), -1L - Integer.toUnsignedLong(addTotal)) > 0) {
                return BattleCreditDelta.NONE;
            }
            next.setMigratedToV2(true)
                    .setLifetimeEarned(prevLifetime + addTotal)
                    .setTradableEarnedTotal(prevTradableTotal)
                    .setAvailableUnits(prev.getAvailableUnits() + Integer.toUnsignedLong(addTotal))
                    .setAvailableTradableUnits(prevAvailableTradable);
        } else {
            Stage2WeekState stage2 = resolveStage2WeekState(prev, weekStart);
            if (stage2.clockRollback()) {
                return BattleCreditDelta.NONE;
            }
            if (Integer.compareUnsigned(stage2.earned(), stage2.poolCap()) >= 0) {
                return BattleCreditDelta.NONE;
            }
            addTotal = Math.min(grossUnits, stage2.poolCap() - stage2.earned());
            addTradable = 0;
            if (Long.compareUnsigned(prev.getAvailableUnits(), -1L - Integer.toUnsignedLong(addTotal)) > 0) {
                return BattleCreditDelta.NONE;
            }
            next.setMigratedToV2(true)
                    .setWeekStartsAtMs(weekStart)
                    .setStage2PoolCap(stage2.poolCap())
                    .setEarnedThisWeek(stage2.earned() + addTotal)
                    .setAvailableUnits(prev.getAvailableUnits() + Integer.toUnsignedLong(addTotal));
        }
        EquipmentMaterialRewardLedgerState built = next.build();
        if (!PlayerClientRequestLedger.isMaterialRewardValid(built)) {
            return BattleCreditDelta.NONE;
        }
        ledger.setMaterialReward(built);
        return new BattleCreditDelta(addTotal, addTradable, false);
    }

    public static boolean isEligibleBattle(BattleSettlementData settlement) {
        return evaluateBattle(settlement).eligible();
    }

    private static BattleEvaluation evaluateBattle(BattleSettlementData settlement) {
        if (settlement.getBattleId() == 0 || settlement.getPlayerId() == 0 || settlement.getFled()
                || settlement.getTotalRounds() == 0 || Integer.compareUnsigned(settlement.getPlayerTeamIndex(), 1) > 0
                || com.game.battle.engine.BattleConstants.isNpcIsolatedEncounterKind(settlement.getBossTrialKind())) {
            return BattleEvaluation.INELIGIBLE;
        }
        eBattleOutcome outcome = settlement.getOutcome();
        if (outcome != eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN
                && outcome != eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN
                && outcome != eBattleOutcome.BATTLE_OUTCOME_DRAW) {
            return BattleEvaluation.INELIGIBLE;
        }
        boolean playerWon = (outcome == eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN && settlement.getPlayerTeamIndex() == 0)
                || (outcome == eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN && settlement.getPlayerTeamIndex() == 1);
        return switch (settlement.getMatchMode()) {
            case MatchMode.MATCH_MODE_PVE_SOLO_VALUE, MatchMode.MATCH_MODE_PVE_TEAM_VALUE -> {
                if (!playerWon) {
                    yield BattleEvaluation.INELIGIBLE;
                }
                int bonus = Integer.compareUnsigned(settlement.getBattleDifficulty(), 2) >= 0 ? BONUS_UNITS : 0;
                yield new BattleEvaluation(true, true, false, BATTLE_UNITS, bonus);
            }
            case MatchMode.MATCH_MODE_1V1_VALUE, MatchMode.MATCH_MODE_5V5_VALUE,
                    MatchMode.MATCH_MODE_PVP_TEAM_VALUE, MatchMode.MATCH_MODE_POLARITY_5V5_VALUE,
                    MatchMode.MATCH_MODE_SKILL_CLONE_VALUE,
                    MatchMode.MATCH_MODE_GUILD_WAR_PVP_VALUE, MatchMode.MATCH_MODE_SEASON_TOURNAMENT_VALUE -> {
                if (settlement.getCompetitiveRanked() && !settlement.getParticipated()) {
                    yield new BattleEvaluation(false, false, !playerWon, 0, 0);
                }
                if (playerWon) {
                    yield new BattleEvaluation(true, true, false, BATTLE_UNITS, BONUS_UNITS);
                }
                if (Integer.compareUnsigned(settlement.getTotalRounds(), PVP_MIN_ROUNDS_FOR_LOSS) < 0
                        || Integer.compareUnsigned(settlement.getManualActionRounds(), PVP_MIN_MANUAL_ROUNDS_FOR_LOSS) < 0
                        || !settlement.getEffectiveCombatContribution()) {
                    yield new BattleEvaluation(false, false, true, 0, 0);
                }
                yield new BattleEvaluation(true, false, false, BATTLE_UNITS, 0);
            }
            case MatchMode.MATCH_MODE_GUILD_WAR_SIEGE_VALUE -> {
                if (!playerWon) {
                    yield BattleEvaluation.INELIGIBLE;
                }
                yield new BattleEvaluation(true, true, false, BATTLE_UNITS, 0);
            }
            default -> BattleEvaluation.INELIGIBLE;
        };
    }

    /** 与 go/shared/gameday 同口径的 UTC+8 05:00 游戏日起止毫秒；失败返回 null。 */
    public static long[] resolveDay(long nowMs) {
        long rem = Long.remainderUnsigned(nowMs, DAY_MS);
        long offset = Long.remainderUnsigned(rem + SHIFT_MS, DAY_MS);
        if (Long.compareUnsigned(nowMs, offset) < 0) {
            return null;
        }
        long start = nowMs - offset;
        long next = start + DAY_MS;
        if (Long.compareUnsigned(next, start) <= 0) {
            return null;
        }
        return new long[]{start, next};
    }

    /** UTC+8 每周一 05:00（即 UTC 周日 21:00）切周起止毫秒；失败返回 null。 */
    public static long[] resolveWeek(long nowMs) {
        if (Long.compareUnsigned(nowMs, FIRST_MONDAY_05_UTC8_MS) < 0) {
            return null;
        }
        long offset = Long.remainderUnsigned(nowMs - FIRST_MONDAY_05_UTC8_MS, WEEK_MS);
        long start = nowMs - offset;
        long next = start + WEEK_MS;
        if (Long.compareUnsigned(next, start) <= 0) {
            return null;
        }
        return new long[]{start, next};
    }

    // ------------------------------------------------------------------ 内部辅助

    private int rollBelow(int bound) {
        if (bound <= 1) {
            return 0;
        }
        if (qualityRoll != null) {
            return Integer.remainderUnsigned(qualityRoll.applyAsInt(bound), bound);
        }
        return ThreadLocalRandom.current().nextInt(bound);
    }

    private int rollQualityForMastery(int masteryTier) {
        int[] weights = rules.tables().qualityWeightsForMastery(masteryTier);
        return EquipCraftQualityRules.rollQualityTier(weights, rollBelow(EquipCraftQualityRules.QUALITY_WEIGHT_TOTAL_BPS));
    }

    private int checkWritable(ScenePlayer player, boolean countMetric) {
        if (player.frozen()) {
            return equip_error.kEquipFrozen_VALUE;
        }
        if (player.inBattle() || player.battle().recovery() != com.game.scene.battle.PlayerBattle.Recovery.READY) {
            if (countMetric) {
                metrics.battleGateReject(SceneMetrics.BattleGate.EQUIPMENT);
            }
            return equip_error.kEquipInBattle_VALUE;
        }
        return OK;
    }

    /** 定下这一手按谁的手艺做、收多少代打费；点名宗师时只认这条请求现读到的条款（C++ {@code ResolveProxyMaster}）。 */
    private int resolveProxyMaster(ScenePlayer buyer, long proxyMasterId, SceneWorld world, ProxyOrderReads reads, Prepared prepared) {
        if (proxyMasterId == 0L) {
            prepared.effectiveMasteryTier = EquipCraftQualityRules.masteryTierForExp(buyer.craft().forgeMasteryExp());
            prepared.signerTitleId = EquipCraftQualityRules.activeCraftTitleId(buyer.craft().state());
            return OK;
        }
        CraftProxyStallInfo stall = proxyDirectory == null ? null
                : proxyDirectory.resolve(buyer.playerId(), proxyMasterId, world.playerById(proxyMasterId), reads);
        if (stall == null || stall.getForgeMasteryTier() < EquipCraftQualityRules.MASTERY_MASTER
                || !EquipCraftQualityRules.validProxyFee(stall.getProxyForgeFeeGold())) {
            return equip_error.kEquipProxyMasterUnavailable_VALUE;
        }
        boolean teamFree = stall.getTeamFreeProxy() && reads.isTeammate(proxyMasterId);
        long fee = teamFree ? 0L : stall.getProxyForgeFeeGold();
        if (EquipCraftQualityRules.proxyNetGold(fee) > 0L && (currency == null || currency.isGloballyBlocked(Wallet.GOLD))) {
            return equip_error.kEquipProxyMasterUnavailable_VALUE;
        }
        prepared.proxyMasterPlayerId = proxyMasterId;
        prepared.proxyFeeGold = fee;
        prepared.teamFreeProxyApplied = teamFree;
        prepared.signerTitleId = stall.getEquippedCraftTitleId();
        prepared.proxyMasterName = stall.getMasterName();
        prepared.effectiveMasteryTier = EquipCraftQualityRules.MASTERY_MASTER;
        return OK;
    }

    private static void planBoundPolicy(Bag inventory, EquipmentCraftChoice choice, boolean isCreateNew, Prepared prepared) {
        boolean allTradableEnough = true;
        boolean anyBoundPresent = false;
        for (Map.Entry<Integer, Long> entry : prepared.consumed.entrySet()) {
            long count = entry.getValue();
            if (count <= 0L) {
                continue;
            }
            int configId = entry.getKey();
            if (inventory.plainTradableQuantity(configId) < count) {
                allTradableEnough = false;
            }
            if (inventory.plainQuantity(configId) > inventory.plainTradableQuantity(configId)) {
                anyBoundPresent = true;
            }
        }
        if (isCreateNew) {
            if (!choice.getAllowBoundMaterials() && allTradableEnough) {
                prepared.tradableOnly = true;
                prepared.willBindItem = false;
                prepared.resultBound = false;
                return;
            }
            prepared.tradableOnly = false;
            prepared.willBindItem = anyBoundPresent;
            prepared.resultBound = prepared.willBindItem;
            return;
        }
        if (prepared.originalBound) {
            prepared.tradableOnly = false;
            prepared.willBindItem = false;
            prepared.resultBound = true;
            return;
        }
        // 既有可交易装备：可交易材料充足时一律强制 TRADEABLE_ONLY（哪怕包里另有绑定堆或透传 allow_bound_materials=true，
        // 也绝不误耗绑定堆染毒纯 T 装备）；仅当可交易料不足时，未确认拦 kEquipBindConfirmRequired，确认后由提交段按实际
        // consumedBound 决定是否转绑。
        if (allTradableEnough) {
            prepared.tradableOnly = true;
            prepared.willBindItem = false;
            prepared.resultBound = false;
            return;
        }
        if (!choice.getAllowBoundMaterials()) {
            prepared.tradableOnly = true;
            prepared.willBindItem = true;
            prepared.bindConfirmBlocked = true;
            prepared.resultBound = true;
            return;
        }
        prepared.tradableOnly = false;
        prepared.willBindItem = anyBoundPresent;
        prepared.resultBound = prepared.willBindItem;
    }

    private static BagItem locateEquipment(ScenePlayer player, long itemId, BagType[] holderOut) {
        BagItem found = player.bags().bag(BagType.INVENTORY).item(itemId);
        if (found != null) {
            holderOut[0] = BagType.INVENTORY;
            return found;
        }
        found = player.bags().bag(BagType.EQUIPMENT).item(itemId);
        if (found != null) {
            holderOut[0] = BagType.EQUIPMENT;
            return found;
        }
        return null;
    }

    private Prepared prepareChoice(ScenePlayer player, EquipmentCraftChoice choice, SceneWorld world, ProxyOrderReads reads,
                                   int[] errorOut) {
        if (!choice.getUnknownFields().asMap().isEmpty()) {
            errorOut[0] = FEATURE_UNAVAILABLE;
            return null;
        }
        if (choice.getOperation() != EquipmentCraftChoice.Operation.POLISH_AFFIX
                && (choice.getTargetQualityTier() != 0 || choice.getMaxPolishAttempts() != 0)) {
            errorOut[0] = INVALID_PARAMETER;
            return null;
        }
        EquipmentTables tables = rules.tables();
        Bag inventory = player.bags().bag(BagType.INVENTORY);
        Prepared prepared = new Prepared();

        if (choice.getOperation() == EquipmentCraftChoice.Operation.CREATE_ITEM) {
            if (choice.getItemId() != 0 || choice.getAffixSlot() != 0 || choice.getAffixId() != 0
                    || choice.getUseGuaranteeCharm() || choice.hasExpectedPolishPityCount()) {
                errorOut[0] = INVALID_PARAMETER;
                return null;
            }
            ItemTable row = tables.item(choice.getConfigId());
            if (row == null || row.getEquipProfile() == 0 || !validTemplate(row, tables)) {
                errorOut[0] = INVALID_PARAMETER;
                return null;
            }
            int proxyErr = resolveProxyMaster(player, choice.getProxyMasterPlayerId(), world, reads, prepared);
            if (proxyErr != OK) {
                errorOut[0] = proxyErr;
                return null;
            }
            prepared.configId = row.getId();
            prepared.itemId = 0L;
            prepared.resultEquipment = EquipmentState.getDefaultInstance();
            prepared.holder = BagType.INVENTORY;
            prepared.materialId = row.getForgeMaterialId();
            prepared.materialCount = row.getForgeMaterialCount();
            prepared.consumed.merge(prepared.materialId, Integer.toUnsignedLong(prepared.materialCount), Long::sum);
            planBoundPolicy(inventory, choice, true, prepared);
            return prepared;
        }

        if (choice.getOperation() == EquipmentCraftChoice.Operation.INSTALL_AFFIX) {
            if (choice.getConfigId() != 0 || choice.getItemId() == 0 || choice.getAffixId() == 0
                    || choice.getUseGuaranteeCharm() || choice.hasExpectedPolishPityCount()) {
                errorOut[0] = INVALID_PARAMETER;
                return null;
            }
            BagType[] holderOut = new BagType[1];
            BagItem found = locateEquipment(player, choice.getItemId(), holderOut);
            if (found == null) {
                errorOut[0] = equip_error.kEquipItemNotFound_VALUE;
                return null;
            }
            ItemTable row = tables.item(found.configId());
            EquipV1AffixTable affix = tables.fixedAffix(choice.getAffixId());
            if (row == null || affix == null || !FixedEquipmentEffects.validAffix(affix, tables)
                    || poolFor(row.getEquipProfile(), choice.getAffixSlot()) != affix.getPool()
                    || found.size() != 1 || !FixedEquipmentEffects.validSelections(found, row.getEquipProfile(), tables)) {
                errorOut[0] = INVALID_PARAMETER;
                return null;
            }
            EquipmentState current = found.equipment();
            if (found.carriesNewerVersionFields() || !current.getUnknownFields().asMap().isEmpty()) {
                errorOut[0] = FEATURE_UNAVAILABLE;
                return null;
            }
            for (EquipmentFixedAffixState selected : current.getFixedAffixesList()) {
                if (!selected.getUnknownFields().asMap().isEmpty()) {
                    errorOut[0] = FEATURE_UNAVAILABLE;
                    return null;
                }
                if (selected.getSlot() == choice.getAffixSlot() || selected.getAffixId() == choice.getAffixId()) {
                    errorOut[0] = INVALID_PARAMETER;
                    return null;
                }
            }
            int proxyErr = resolveProxyMaster(player, choice.getProxyMasterPlayerId(), world, reads, prepared);
            if (proxyErr != OK) {
                errorOut[0] = proxyErr;
                return null;
            }
            EquipmentState nextEquip = current.toBuilder()
                    .addFixedAffixes(EquipmentFixedAffixState.newBuilder()
                            .setSlot(choice.getAffixSlot())
                            .setAffixId(choice.getAffixId()))
                    .build();
            prepared.configId = found.configId();
            prepared.itemId = found.guid();
            prepared.originalBound = found.bound();
            prepared.resultEquipment = nextEquip;
            prepared.holder = holderOut[0];
            prepared.targetAffixIndex = nextEquip.getFixedAffixesCount() - 1;
            prepared.polishExempt = EquipCraftQualityRules.isPolishExempt(affix.getEffect());
            prepared.materialId = affix.getMaterialId();
            prepared.materialCount = affix.getMaterialCount();
            prepared.consumed.merge(prepared.materialId, Integer.toUnsignedLong(prepared.materialCount), Long::sum);
            planBoundPolicy(inventory, choice, false, prepared);
            return prepared;
        }

        if (choice.getOperation() == EquipmentCraftChoice.Operation.REFORGE_AFFIX) {
            if (choice.getConfigId() != 0 || choice.getItemId() == 0 || choice.getAffixId() == 0
                    || choice.getUseGuaranteeCharm() || choice.getProxyMasterPlayerId() != 0L
                    || choice.hasExpectedPolishPityCount()) {
                errorOut[0] = INVALID_PARAMETER;
                return null;
            }
            BagType[] holderOut = new BagType[1];
            BagItem found = locateEquipment(player, choice.getItemId(), holderOut);
            if (found == null) {
                errorOut[0] = equip_error.kEquipItemNotFound_VALUE;
                return null;
            }
            ItemTable row = tables.item(found.configId());
            EquipV1AffixTable newAffix = tables.fixedAffix(choice.getAffixId());
            if (row == null || newAffix == null || !FixedEquipmentEffects.validAffix(newAffix, tables)
                    || poolFor(row.getEquipProfile(), choice.getAffixSlot()) != newAffix.getPool()
                    || found.size() != 1 || !FixedEquipmentEffects.validSelections(found, row.getEquipProfile(), tables)) {
                errorOut[0] = INVALID_PARAMETER;
                return null;
            }
            EquipmentState current = found.equipment();
            if (found.carriesNewerVersionFields() || !current.getUnknownFields().asMap().isEmpty()) {
                errorOut[0] = FEATURE_UNAVAILABLE;
                return null;
            }
            int foundIndex = -1;
            for (int i = 0; i < current.getFixedAffixesCount(); i++) {
                EquipmentFixedAffixState selected = current.getFixedAffixes(i);
                if (!selected.getUnknownFields().asMap().isEmpty()) {
                    errorOut[0] = FEATURE_UNAVAILABLE;
                    return null;
                }
                if (selected.getSlot() == choice.getAffixSlot()) {
                    if (selected.getAffixId() == choice.getAffixId()) {
                        errorOut[0] = equip_error.kEquipAffixReforgeSame_VALUE;
                        return null;
                    }
                    foundIndex = i;
                } else if (selected.getAffixId() == choice.getAffixId()) {
                    errorOut[0] = INVALID_PARAMETER;
                    return null;
                }
            }
            if (foundIndex < 0) {
                errorOut[0] = equip_error.kEquipAffixSlotEmpty_VALUE;
                return null;
            }
            EquipmentState.Builder eb = current.toBuilder();
            EquipmentFixedAffixState.Builder target = eb.getFixedAffixesBuilder(foundIndex);
            EquipV1AffixTable oldAffix = tables.fixedAffix(target.getAffixId());
            boolean oldExempt = oldAffix != null && EquipCraftQualityRules.isPolishExempt(oldAffix.getEffect());
            boolean newExempt = EquipCraftQualityRules.isPolishExempt(newAffix.getEffect());
            target.setAffixId(choice.getAffixId());
            if (newExempt) {
                target.setQualityTier(EquipCraftQualityRules.MAX_QUALITY_TIER).setPolishPityCount(0);
            } else if (oldExempt) {
                // 防止先装免随机 G02 速度再重铸成普通词条白嫖极品；提交时按普通首装规则掷品相。
                prepared.rerollQualityOnReforge = true;
                prepared.effectiveMasteryTier = EquipCraftQualityRules.masteryTierForExp(player.craft().forgeMasteryExp());
            }
            // 非豁免 -> 非豁免重铸：100% 原样保留 quality_tier 与 polish_pity_count。
            prepared.configId = found.configId();
            prepared.itemId = found.guid();
            prepared.originalBound = found.bound();
            prepared.resultEquipment = eb.build();
            prepared.holder = holderOut[0];
            prepared.targetAffixIndex = foundIndex;
            prepared.polishExempt = newExempt;
            prepared.materialId = EquipCraftQualityRules.REFORGE_SAND_CONFIG_ID;
            prepared.materialCount = EquipCraftQualityRules.REFORGE_SAND_COUNT;
            prepared.baseGoldCost = EquipCraftQualityRules.REFORGE_GOLD_COST;
            prepared.consumed.merge(prepared.materialId, Integer.toUnsignedLong(prepared.materialCount), Long::sum);
            planBoundPolicy(inventory, choice, false, prepared);
            return prepared;
        }

        if (choice.getOperation() == EquipmentCraftChoice.Operation.POLISH_AFFIX) {
            if (choice.getConfigId() != 0 || choice.getItemId() == 0 || choice.getAffixId() != 0) {
                errorOut[0] = INVALID_PARAMETER;
                return null;
            }
            BagType[] holderOut = new BagType[1];
            BagItem found = locateEquipment(player, choice.getItemId(), holderOut);
            if (found == null) {
                errorOut[0] = equip_error.kEquipItemNotFound_VALUE;
                return null;
            }
            ItemTable row = tables.item(found.configId());
            if (row == null || poolFor(row.getEquipProfile(), choice.getAffixSlot()) == 0
                    || found.size() != 1 || !FixedEquipmentEffects.validSelections(found, row.getEquipProfile(), tables)) {
                errorOut[0] = INVALID_PARAMETER;
                return null;
            }
            EquipmentState current = found.equipment();
            if (found.carriesNewerVersionFields() || !current.getUnknownFields().asMap().isEmpty()) {
                errorOut[0] = FEATURE_UNAVAILABLE;
                return null;
            }
            int foundIndex = -1;
            for (int i = 0; i < current.getFixedAffixesCount(); i++) {
                EquipmentFixedAffixState selected = current.getFixedAffixes(i);
                if (!selected.getUnknownFields().asMap().isEmpty()) {
                    errorOut[0] = FEATURE_UNAVAILABLE;
                    return null;
                }
                if (selected.getSlot() == choice.getAffixSlot()) {
                    foundIndex = i;
                    break;
                }
            }
            if (foundIndex < 0) {
                errorOut[0] = equip_error.kEquipAffixSlotEmpty_VALUE;
                return null;
            }
            EquipmentFixedAffixState curAffixState = current.getFixedAffixes(foundIndex);
            EquipV1AffixTable affix = tables.fixedAffix(curAffixState.getAffixId());
            if (affix == null) {
                errorOut[0] = INVALID_PARAMETER;
                return null;
            }
            if (EquipCraftQualityRules.isPolishExempt(affix.getEffect())) {
                errorOut[0] = equip_error.kEquipAffixPolishExempt_VALUE;
                return null;
            }
            int currentTier = EquipCraftQualityRules.effectiveQualityTier(curAffixState.getQualityTier(), false);
            if (currentTier >= EquipCraftQualityRules.MAX_QUALITY_TIER) {
                errorOut[0] = equip_error.kEquipAffixAlreadyMaxQuality_VALUE;
                return null;
            }
            if (choice.hasExpectedPolishPityCount()
                    && choice.getExpectedPolishPityCount() != curAffixState.getPolishPityCount()) {
                errorOut[0] = equip_error.kEquipPolishPityChanged_VALUE;
                return null;
            }
            int targetTier = choice.getTargetQualityTier();
            int maxAttempts = choice.getMaxPolishAttempts();
            boolean batch = targetTier != 0 || Integer.compareUnsigned(maxAttempts, 1) > 0;
            if (Integer.compareUnsigned(maxAttempts, EquipCraftQualityRules.MAX_BATCH_POLISH_ATTEMPTS) > 0
                    || (targetTier != 0 && (targetTier <= currentTier || targetTier > EquipCraftQualityRules.MAX_QUALITY_TIER))
                    || (batch && choice.getUseGuaranteeCharm())) {
                errorOut[0] = INVALID_PARAMETER;
                return null;
            }
            int proxyErr = resolveProxyMaster(player, choice.getProxyMasterPlayerId(), world, reads, prepared);
            if (proxyErr != OK) {
                errorOut[0] = proxyErr;
                return null;
            }
            prepared.configId = found.configId();
            prepared.itemId = found.guid();
            prepared.originalBound = found.bound();
            prepared.resultEquipment = current;
            prepared.holder = holderOut[0];
            prepared.targetAffixIndex = foundIndex;
            prepared.materialId = EquipCraftQualityRules.POLISH_SAND_CONFIG_ID;
            prepared.materialCount = EquipCraftQualityRules.POLISH_SAND_COUNT;
            prepared.baseGoldCost = EquipCraftQualityRules.POLISH_GOLD_COST;
            prepared.consumed.merge(prepared.materialId, Integer.toUnsignedLong(prepared.materialCount), Long::sum);
            if (choice.getUseGuaranteeCharm()) {
                prepared.extraMaterialId = EquipCraftQualityRules.GUARANTEE_CHARM_CONFIG_ID;
                prepared.extraMaterialCount = 1;
                prepared.consumed.merge(prepared.extraMaterialId, 1L, Long::sum);
            }
            planBoundPolicy(inventory, choice, false, prepared);
            if (batch) {
                prepared.polishTargetTier = targetTier != 0 ? targetTier : EquipCraftQualityRules.MAX_QUALITY_TIER;
                int pity = curAffixState.getPolishPityCount();
                int pityLeft = Integer.compareUnsigned(pity, EquipCraftQualityRules.POLISH_PITY_LIMIT) < 0
                        ? EquipCraftQualityRules.POLISH_PITY_LIMIT - pity : 1;
                long sand = prepared.tradableOnly ? inventory.plainTradableQuantity(prepared.materialId)
                        : inventory.plainQuantity(prepared.materialId);
                long limit = Math.min(sand / EquipCraftQualityRules.POLISH_SAND_COUNT, Math.min(pityLeft,
                        maxAttempts != 0 ? maxAttempts : EquipCraftQualityRules.MAX_BATCH_POLISH_ATTEMPTS));
                while (prepared.maxPolishAttempts < limit && canAfford(player, prepared, prepared.maxPolishAttempts + 1)) {
                    prepared.maxPolishAttempts++;
                }
            }
            return prepared;
        }

        if (choice.getOperation() == EquipmentCraftChoice.Operation.UNSEAL_TO_TRADABLE) {
            if (choice.getConfigId() != 0 || choice.getItemId() == 0 || choice.getAffixSlot() != 0
                    || choice.getAffixId() != 0 || choice.getSourceItemId() != 0
                    || choice.getUseGuaranteeCharm() || choice.getProxyMasterPlayerId() != 0L
                    || choice.hasExpectedPolishPityCount()) {
                errorOut[0] = INVALID_PARAMETER;
                return null;
            }
            if (tables.item(EquipCraftQualityRules.UNSEAL_TALISMAN_CONFIG_ID) == null) {
                errorOut[0] = INVALID_TABLE_DATA;
                return null;
            }
            BagType[] holderOut = new BagType[1];
            BagItem found = locateEquipment(player, choice.getItemId(), holderOut);
            if (found == null) {
                errorOut[0] = equip_error.kEquipItemNotFound_VALUE;
                return null;
            }
            ItemTable row = tables.item(found.configId());
            EquipmentState current = found.equipment();
            if (row == null || row.getEquipKind() == 0 || found.size() != 1 || current == null) {
                errorOut[0] = INVALID_PARAMETER;
                return null;
            }
            if (found.carriesNewerVersionFields() || !current.getUnknownFields().asMap().isEmpty()) {
                errorOut[0] = FEATURE_UNAVAILABLE;
                return null;
            }
            // 只解得开原本可交易、后来才转绑的。一出生就绑定的（绑定材料打造、奖励与礼包、试炼志法宝）解开，
            // 等于把绑定料洗成可交易（章程 equipment-economy-charter.md §2.4）。
            if (!found.bound() || !current.getBoundFromTradable()) {
                errorOut[0] = INVALID_PARAMETER;
                return null;
            }
            // 要求先取下所有宝石，防止剥离过程误销毁玩家宝石。
            for (EquipmentGemState gem : current.getGemsList()) {
                if (gem.getGemConfigId() != 0) {
                    errorOut[0] = INVALID_PARAMETER;
                    return null;
                }
            }
            EquipmentState cleared = current.toBuilder()
                    .setEnhanceLevel(0)
                    .setEnhancePityCount(0)
                    .clearFixedAffixes()
                    .clearCrafterName()
                    .setCrafterPlayerId(0L)
                    .setCrafterTitleId(0)
                    .clearBoundFromTradable()
                    .build();
            prepared.configId = found.configId();
            prepared.itemId = found.guid();
            prepared.originalBound = found.bound();
            prepared.resultBound = false;
            prepared.resultEquipment = cleared;
            prepared.holder = holderOut[0];
            prepared.materialId = EquipCraftQualityRules.UNSEAL_TALISMAN_CONFIG_ID;
            prepared.materialCount = 1;
            prepared.consumed.merge(prepared.materialId, 1L, Long::sum);
            prepared.tradableOnly = false;
            prepared.willBindItem = false;
            return prepared;
        }

        if (choice.getOperation() == EquipmentCraftChoice.Operation.INHERIT_ENHANCE) {
            if (choice.getConfigId() != 0 || choice.getItemId() == 0 || choice.getSourceItemId() == 0
                    || choice.getSourceItemId() == choice.getItemId() || choice.getAffixSlot() != 0
                    || choice.getAffixId() != 0 || choice.getUseGuaranteeCharm()
                    || choice.getProxyMasterPlayerId() != 0L || choice.hasExpectedPolishPityCount()) {
                errorOut[0] = INVALID_PARAMETER;
                return null;
            }
            if (tables.item(EquipCraftQualityRules.INHERIT_TALISMAN_CONFIG_ID) == null) {
                errorOut[0] = INVALID_TABLE_DATA;
                return null;
            }
            BagType[] holderOut = new BagType[1];
            BagItem found = locateEquipment(player, choice.getItemId(), holderOut);
            if (found == null) {
                errorOut[0] = equip_error.kEquipItemNotFound_VALUE;
                return null;
            }
            BagType[] sourceHolderOut = new BagType[1];
            BagItem sourceItem = locateEquipment(player, choice.getSourceItemId(), sourceHolderOut);
            if (sourceItem == null) {
                errorOut[0] = equip_error.kEquipItemNotFound_VALUE;
                return null;
            }
            ItemTable targetRow = tables.item(found.configId());
            ItemTable sourceRow = tables.item(sourceItem.configId());
            EquipmentState targetEquip = found.equipment();
            EquipmentState sourceEquip = sourceItem.equipment();
            if (targetRow == null || sourceRow == null || targetRow.getEquipKind() == 0
                    || targetRow.getEquipKind() != sourceRow.getEquipKind()
                    || targetRow.getEquipProfile() != sourceRow.getEquipProfile()
                    || targetRow.getEquipLevel() != sourceRow.getEquipLevel()
                    || found.size() != 1 || sourceItem.size() != 1
                    || targetEquip == null || sourceEquip == null) {
                errorOut[0] = INVALID_PARAMETER;
                return null;
            }
            if (found.carriesNewerVersionFields() || !targetEquip.getUnknownFields().asMap().isEmpty()
                    || sourceItem.carriesNewerVersionFields() || !sourceEquip.getUnknownFields().asMap().isEmpty()) {
                errorOut[0] = FEATURE_UNAVAILABLE;
                return null;
            }
            int sourceLevel = sourceEquip.getEnhanceLevel();
            int targetLevel = targetEquip.getEnhanceLevel();
            if (sourceLevel == 0 || Integer.compareUnsigned(sourceLevel, targetLevel) <= 0) {
                errorOut[0] = INVALID_PARAMETER;
                return null;
            }
            EquipmentState inherited = targetEquip.toBuilder()
                    .setEnhanceLevel(sourceLevel)
                    .setEnhancePityCount(sourceEquip.getEnhancePityCount())
                    .build();
            prepared.configId = found.configId();
            prepared.itemId = found.guid();
            prepared.originalBound = found.bound();
            prepared.resultBound = true;
            prepared.resultEquipment = inherited;
            prepared.holder = holderOut[0];
            // 目标副套装备强制绑定仅自用，避免通过流派副套继承复制/洗白多件可交易高强成品。
            prepared.willBindItem = !found.bound();
            prepared.materialId = EquipCraftQualityRules.INHERIT_TALISMAN_CONFIG_ID;
            prepared.materialCount = 1;
            prepared.consumed.merge(prepared.materialId, 1L, Long::sum);
            prepared.tradableOnly = false;
            return prepared;
        }

        if (choice.getOperation() == EquipmentCraftChoice.Operation.UPGRADE_TIER) {
            if (choice.getConfigId() == 0 || choice.getItemId() == 0 || choice.getSourceItemId() != 0L
                    || choice.getAffixSlot() != 0 || choice.getAffixId() != 0 || choice.getUseGuaranteeCharm()
                    || choice.getProxyMasterPlayerId() != 0L || choice.hasExpectedPolishPityCount()) {
                errorOut[0] = INVALID_PARAMETER;
                return null;
            }
            BagType[] holderOut = new BagType[1];
            BagItem found = locateEquipment(player, choice.getItemId(), holderOut);
            if (found == null) {
                errorOut[0] = equip_error.kEquipItemNotFound_VALUE;
                return null;
            }
            ItemTable sourceRow = tables.item(found.configId());
            ItemTable targetRow = tables.item(choice.getConfigId());
            EquipmentState currentEquip = found.equipment();
            if (sourceRow == null || targetRow == null
                    || !validTemplate(sourceRow, tables) || !validTemplate(targetRow, tables)
                    || !EquipCraftQualityRules.canUpgradeTier(
                            sourceRow.getEquipProfile(), sourceRow.getEquipKind(),
                            sourceRow.getEquipLevel(), sourceRow.getEquipClass(),
                            targetRow.getEquipProfile(), targetRow.getEquipKind(),
                            targetRow.getEquipLevel(), targetRow.getEquipClass())
                    || found.size() != 1 || currentEquip == null
                    || !FixedEquipmentEffects.validSelections(found, sourceRow.getEquipProfile(), tables)) {
                errorOut[0] = INVALID_PARAMETER;
                return null;
            }
            if (found.carriesNewerVersionFields() || !currentEquip.getUnknownFields().asMap().isEmpty()) {
                errorOut[0] = FEATURE_UNAVAILABLE;
                return null;
            }
            prepared.configId = targetRow.getId();
            prepared.itemId = found.guid();
            prepared.originalBound = found.bound();
            prepared.resultBound = found.bound();
            prepared.resultEquipment = currentEquip;
            prepared.holder = holderOut[0];
            prepared.baseGoldCost = EquipCraftQualityRules.upgradeTierGoldCost(
                    sourceRow.getEquipProfile(), sourceRow.getEquipLevel(), targetRow.getEquipLevel());
            prepared.strictBaseGold = currentEquip.getBoundFromTradable();
            prepared.materialId = 0;
            prepared.materialCount = 0;
            prepared.tradableOnly = false;
            prepared.willBindItem = false;
            return prepared;
        }

        errorOut[0] = INVALID_PARAMETER;
        return null;
    }

    private static boolean canAfford(ScenePlayer player, Prepared prepared, int attempts) {
        return player.wallet().canAffordSplitGold(prepared.strictGold(attempts), prepared.preferBindGold(attempts));
    }

    private int checkAvailability(ScenePlayer player, Prepared prepared, boolean countMetric) {
        int writable = checkWritable(player, countMetric);
        if (writable != OK) {
            return writable;
        }
        PlayerClientRequestLedger ledger = player.clientRequestLedger();
        if (ledger.forgeRevision() == -1L || ledger.nextSeq() == -1L) {
            return SERVICE_UNAVAILABLE;
        }
        ItemTable row = rules.tables().item(prepared.configId);
        if (row == null) {
            return SERVICE_UNAVAILABLE;
        }
        if (Integer.compareUnsigned(PlayerLevels.effective(player.level()), row.getEquipLevel()) < 0) {
            return equip_error.kEquipLevelNotEnough_VALUE;
        }
        Bag inventory = player.bags().bag(BagType.INVENTORY);
        for (Map.Entry<Integer, Long> entry : prepared.consumed.entrySet()) {
            int configId = entry.getKey();
            long needed = entry.getValue();
            if (needed <= 0L) {
                continue;
            }
            if (bags.tables().hasUnknownItemSchema(configId)) {
                return FEATURE_UNAVAILABLE;
            }
            if (inventory.plainQuantity(configId) < needed) {
                return inventory.total(configId) >= needed
                        ? FEATURE_UNAVAILABLE
                        : equip_error.kEquipEnhanceMaterialNotEnough_VALUE;
            }
        }
        if (prepared.bindConfirmBlocked) {
            return equip_error.kEquipBindConfirmRequired_VALUE;
        }
        if (!canAfford(player, prepared, 1)) {
            return equip_error.kEquipCraftGoldNotEnough_VALUE;
        }
        if (prepared.itemId == 0L) {
            if (bags.isItemGainBlocked(player, prepared.configId)) {
                return BagService.ITEM_BLOCKED;
            }
            PlayerBags probe = PlayerBags.restore(player.bags().toState());
            probe.normalize(bags.tables());
            Bag probeInv = probe.bag(BagType.INVENTORY);
            for (Map.Entry<Integer, Long> entry : prepared.consumed.entrySet()) {
                if (entry.getValue() > 0L) {
                    probeInv.drainPlainExact(entry.getKey(), entry.getValue(), prepared.tradableOnly);
                }
            }
            if (probeInv.freeCells() <= 0) {
                return Bag.NO_SPACE;
            }
        }
        return OK;
    }

    private BagItemInfo buildProductPreview(int configId, long itemId, boolean bound, EquipmentState equipmentState) {
        ItemTable row = rules.tables().item(configId);
        if (row == null) {
            return BagItemInfo.getDefaultInstance();
        }
        BagItemInfo.Builder info = BagItemInfo.newBuilder()
                .setItemId(itemId)
                .setConfigId(configId)
                .setCount(1)
                .setMaxStack(row.getMaxStackSize())
                .setEquipKind(row.getEquipKind())
                .setBound(bound);
        PlayerBags tempBags = PlayerBags.restore(com.game.player.store.state.BagState.newBuilder()
                .addItems(com.game.player.store.state.BagItemState.newBuilder()
                        .setItemUuid(itemId == 0 ? 1L : itemId)
                        .setConfigId(configId)
                        .setStackSize(1)
                        .setPos(0)
                        .setBagType(BagType.INVENTORY.code())
                        .setBound(bound)
                        .setEquipment(equipmentState))
                .build());
        tempBags.normalize(bags.tables());
        BagItem synthetic = tempBags.bag(BagType.INVENTORY).item(itemId == 0 ? 1L : itemId);
        if (synthetic != null) {
            display.item(synthetic, info);
        }
        return info.setItemId(itemId).setBound(bound).build();
    }

    private EquipmentCraftMaterial buildMaterial(ScenePlayer player, int materialId, int count, boolean tradableOnly) {
        ItemTable mat = rules.tables().item(materialId);
        Bag inv = player.bags().bag(BagType.INVENTORY);
        EquipmentCraftMaterial.Builder b = EquipmentCraftMaterial.newBuilder()
                .setConfigId(materialId)
                .setCount(count)
                .setOwned(inv.total(materialId))
                .setAvailable(tradableOnly ? inv.plainTradableQuantity(materialId) : inv.plainQuantity(materialId));
        if (mat != null) {
            b.setIconKey(mat.getIconKey());
        }
        return b.build();
    }

    private int fillMaterialSnapshot(ScenePlayer player, long nowMs, EquipmentMaterialRewardSnapshot.Builder out) {
        long[] day = resolveDay(nowMs);
        long[] week = resolveWeek(nowMs);
        if (day == null || week == null) {
            return INVALID_PARAMETER;
        }
        ItemTable craftMat = validMaterialItem(rules.tables().item(CRAFTING_MATERIAL_ID));
        ItemTable enhanceStone = validMaterialItem(rules.tables().item(ENHANCEMENT_STONE_ID));
        if (craftMat == null || enhanceStone == null) {
            return INVALID_TABLE_DATA;
        }
        EquipmentMaterialRewardLedgerState state = player.clientRequestLedger().materialReward();
        int lifetimeEarned = state.getMigratedToV2() ? state.getLifetimeEarned() : 0;
        int tradableEarnedTotal = player.knownAccountStage1TradableUsed();
        long availableUnits = state.getAvailableUnits();
        long availableTradable = state.getMigratedToV2()
                ? Math.min(state.getAvailableTradableUnits(), availableUnits)
                : 0L;
        int batchUnits = (int) Math.min(Integer.toUnsignedLong(MAX_CLAIM_BATCH_UNITS), availableUnits);
        int batchTradable = (int) Math.min(Integer.toUnsignedLong(batchUnits), availableTradable);
        boolean weeklyPhase = Integer.compareUnsigned(lifetimeEarned, LIFETIME_LIMIT) >= 0;
        boolean lightCardActive = Long.compareUnsigned(player.afkPassExpiresAt(), Long.divideUnsigned(nowMs, 1000L)) > 0;
        Stage2WeekState stage2 = weeklyPhase
                ? resolveStage2WeekState(state, week[0])
                : new Stage2WeekState(0, WEEKLY_LIMIT, false);
        int earnedThisWeek = stage2.earned();
        int weeklyLimit = stage2.poolCap();
        int earnedToday = state.getDayStartsAtMs() == day[0] ? state.getEarnedToday() : 0;
        int writable = checkWritable(player, false);
        boolean canClaim = batchUnits > 0 && writable == OK && state.getRevision() != -1L;
        out.setAvailable(true)
                .setDayStartsAtMs(day[0])
                .setNextResetAtMs(day[1])
                .setEarnedToday(earnedToday)
                .setDailyLimit(DAILY_LIMIT)
                .setAvailableUnits(availableUnits)
                .setBatchUnits(batchUnits)
                .setRevision(state.getRevision())
                .setLifetimeEarned(lifetimeEarned)
                .setLifetimeLimit(LIFETIME_LIMIT)
                .setTradableEarnedTotal(tradableEarnedTotal)
                .setTradableLifetimeLimit(TRADABLE_LIFETIME_LIMIT)
                .setAvailableTradableUnits(availableTradable)
                .setBatchTradableUnits(batchTradable)
                .setWeeklyPhaseActive(weeklyPhase)
                .setWeekStartsAtMs(week[0])
                .setNextWeekResetAtMs(week[1])
                .setEarnedThisWeek(earnedThisWeek)
                .setWeeklyLimit(weeklyLimit)
                .setCraftingMaterial(buildMaterial(player, craftMat.getId(), 0, false))
                .setEnhancementStone(buildMaterial(player, enhanceStone.getId(), 0, false))
                .setCanClaim(canClaim);
        if (weeklyPhase) {
            ItemTable refineTalisman = validMaterialItem(rules.tables().item(REFINE_TALISMAN_ID));
            if (refineTalisman != null) {
                out.setRefineTalisman(buildMaterial(player, refineTalisman.getId(), 0, false));
            }
        }
        if (batchUnits == 0) {
            out.setUnavailableReason(ServerTextIds.encode(weeklyPhase
                    ? ServerTextIds.SERVER_MATERIAL_REWARD_WEEKLY_BOUND
                    : ServerTextIds.SERVER_MATERIAL_REWARD_STARTER_POOL));
        } else if (writable == equip_error.kEquipInBattle_VALUE) {
            out.setUnavailableReason(ServerTextIds.encode(ServerTextIds.SERVER_MATERIAL_REWARD_IN_BATTLE));
        } else if (!canClaim) {
            out.setUnavailableReason(ServerTextIds.encode(ServerTextIds.SERVER_MATERIAL_REWARD_UNAVAILABLE));
        }
        return OK;
    }

    /** 首次成交与重发都照回执作答；逐手明细（{@code polishSteps}）不进回执，只有首次应答带。 */
    private CommitEquipmentCraftResponse appliedCraft(ScenePlayer player, ClientRequestRecordState receipt, boolean replayed,
                                                      List<PolishStepTrace> polishSteps, BagFeature bagView) {
        return CommitEquipmentCraftResponse.newBuilder()
                .setErrorMessage(tip(OK))
                .setClientRequestId(receipt.getKey())
                .setOutcome(CommitEquipmentCraftResponse.Outcome.APPLIED)
                .setDurable(isForgeDurable(player, receipt.getForgeRevision()))
                .setReplayed(replayed)
                .setItemId(receipt.getEquipmentItemId())
                .setResultForgeRevision(receipt.getForgeRevision())
                .setCurrentForgeRevision(player.clientRequestLedger().forgeRevision())
                .setResultQualityTier(receipt.getEquipmentQualityTier())
                .setResultPolishPityCount(receipt.getEquipmentPolishPityCount())
                .setGuaranteedByPity(receipt.getEquipmentGuaranteedByPity())
                .setPolishAttemptsUsed(receipt.getEquipmentPolishAttemptsUsed())
                .addAllPolishSteps(polishSteps)
                .setActualGoldSpent(receipt.getEquipmentActualGoldSpent())
                .setForgeMastery(buildForgeMastery(player))
                .setBag(bagView.snapshot(player, BagType.INVENTORY))
                .setEquipment(bagView.snapshot(player, BagType.EQUIPMENT))
                .build();
    }

    private static CommitEquipmentCraftResponse rejectCraft(long reqId, long currentRev, int tipId, boolean known) {
        return CommitEquipmentCraftResponse.newBuilder()
                .setErrorMessage(tip(tipId))
                .setClientRequestId(reqId)
                .setOutcome(known ? CommitEquipmentCraftResponse.Outcome.REJECTED : CommitEquipmentCraftResponse.Outcome.UNKNOWN)
                .setCurrentForgeRevision(currentRev)
                .build();
    }

    private ClaimEquipmentMaterialRewardResponse appliedMaterial(ScenePlayer player, long reqId, long resultRevision,
                                                                 boolean replayed, BagFeature bagView, long nowMs) {
        EquipmentMaterialRewardSnapshot.Builder snap = EquipmentMaterialRewardSnapshot.newBuilder();
        fillMaterialSnapshot(player, nowMs, snap);
        return ClaimEquipmentMaterialRewardResponse.newBuilder()
                .setErrorMessage(tip(OK))
                .setClientRequestId(reqId)
                .setOutcome(ClaimEquipmentMaterialRewardResponse.Outcome.APPLIED)
                .setDurable(isMaterialDurable(player, resultRevision))
                .setReplayed(replayed)
                .setResultRevision(resultRevision)
                .setCurrentRevision(player.clientRequestLedger().materialReward().getRevision())
                .setBag(bagView.snapshot(player, BagType.INVENTORY))
                .setSnapshot(snap)
                .build();
    }

    private static ClaimEquipmentMaterialRewardResponse rejectMaterial(long reqId, long currentRev, int tipId, boolean known) {
        return ClaimEquipmentMaterialRewardResponse.newBuilder()
                .setErrorMessage(tip(tipId))
                .setClientRequestId(reqId)
                .setOutcome(known ? ClaimEquipmentMaterialRewardResponse.Outcome.REJECTED
                        : ClaimEquipmentMaterialRewardResponse.Outcome.UNKNOWN)
                .setCurrentRevision(currentRev)
                .build();
    }

    private static boolean isForgeDurable(ScenePlayer player, long revision) {
        PlayerState persisted = player.persistedState();
        return revision != 0 && persisted != null && persisted.hasClientRequestLedger()
                && Long.compareUnsigned(persisted.getClientRequestLedger().getForgeRevision(), revision) >= 0;
    }

    private static boolean isMaterialDurable(ScenePlayer player, long revision) {
        PlayerState persisted = player.persistedState();
        return revision != 0 && persisted != null && persisted.hasClientRequestLedger()
                && persisted.getClientRequestLedger().hasMaterialReward()
                && Long.compareUnsigned(persisted.getClientRequestLedger().getMaterialReward().getRevision(), revision) >= 0;
    }

    private static int poolFor(int profile, int slot) {
        if (slot < 1 || slot > 2) {
            return 0;
        }
        if (profile == 1) {
            return slot;
        }
        return profile == 2 ? 3 : 0;
    }

    private static ItemTable validMaterialItem(ItemTable row) {
        return row != null && row.getId() != 0 && row.getMaxStackSize() != 0
                && row.getEquipKind() == 0 && row.getBattleUsable() == 0 ? row : null;
    }

    private static boolean validTemplate(ItemTable row, EquipmentTables tables) {
        if (row.getMaxStackSize() != 1 || row.getAffixPool() != 0 || row.getAffixRule() != 0
                || validMaterialItem(tables.item(row.getForgeMaterialId())) == null || row.getForgeMaterialCount() == 0) {
            return false;
        }
        int profile = row.getEquipProfile();
        if (profile == 1) {
            return row.getEquipKind() >= 11 && row.getEquipKind() <= 14 && row.getArtifactId() == 0;
        }
        if (profile == 2) {
            return row.getEquipKind() == 15 && row.getArtifactId() == 0;
        }
        EquipArtifactTable artifact = tables.artifact(row.getArtifactId());
        return profile == 3 && row.getEquipKind() == 16 && FixedEquipmentEffects.validArtifact(artifact);
    }

    private static int buildBaseRules(EquipmentTables tables, EquipmentDisplay display,
                                      GetEquipmentCraftRulesResponse.Builder out) {
        if (!tables.validateQualityTable()) {
            return INVALID_TABLE_DATA;
        }
        if (validMaterialItem(tables.item(EquipCraftQualityRules.POLISH_SAND_CONFIG_ID)) == null
                || validMaterialItem(tables.item(EquipCraftQualityRules.GUARANTEE_CHARM_CONFIG_ID)) == null) {
            return INVALID_TABLE_DATA;
        }
        List<ItemTable> recipes = new ArrayList<>();
        for (ItemTable row : tables.items()) {
            if (row.getEquipProfile() == 0) {
                continue;
            }
            if (!validTemplate(row, tables)) {
                return INVALID_TABLE_DATA;
            }
            recipes.add(row);
        }
        recipes.sort(Comparator.comparing(ItemTable::getId, Integer::compareUnsigned));
        List<EquipV1AffixTable> affixes = new ArrayList<>();
        Map<Long, Integer> caps = new HashMap<>();
        for (EquipV1AffixTable row : tables.fixedAffixes()) {
            if (!FixedEquipmentEffects.validAffix(row, tables)) {
                return INVALID_TABLE_DATA;
            }
            long key = (((long) row.getEffect()) << 32) | Integer.toUnsignedLong(row.getEffectParam());
            Integer prev = caps.putIfAbsent(key, row.getSourceCap());
            if (prev != null && prev != row.getSourceCap()) {
                return INVALID_TABLE_DATA;
            }
            affixes.add(row);
        }
        if (recipes.isEmpty() || affixes.isEmpty()) {
            return FEATURE_UNAVAILABLE;
        }
        affixes.sort(Comparator.comparing(EquipV1AffixTable::getId, Integer::compareUnsigned));
        for (ItemTable row : recipes) {
            BagItemInfo.Builder prod = BagItemInfo.newBuilder()
                    .setConfigId(row.getId())
                    .setCount(1)
                    .setMaxStack(row.getMaxStackSize())
                    .setEquipKind(row.getEquipKind())
                    .setIconKey(row.getIconKey())
                    .setEquipLevel(row.getEquipLevel())
                    .setEquipClass(row.getEquipClass());
            display.fillFixedDisplay(null, row, prod);
            out.addRecipes(EquipmentCraftRecipe.newBuilder()
                    .setProduct(prod)
                    .setMaterialConfigId(row.getForgeMaterialId())
                    .setMaterialCount(row.getForgeMaterialCount()));
        }
        for (EquipV1AffixTable row : affixes) {
            out.addAffixes(EquipmentDisplay.affixInfo(row));
        }
        for (int tier = EquipCraftQualityRules.MIN_QUALITY_TIER; tier <= EquipCraftQualityRules.MAX_QUALITY_TIER; tier++) {
            EquipAffixQualityTable q = tables.affixQuality(tier);
            out.addQualityTiers(EquipAffixQualityInfo.newBuilder()
                    .setQualityTier(q.getId())
                    .setRatioPct(q.getRatioPct())
                    .setApprenticeRateBps(q.getApprenticeWeight())
                    .setArtisanRateBps(q.getArtisanWeight())
                    .setMasterRateBps(q.getMasterWeight()));
        }
        try {
            ByteArrayOutputStream digestBuf = new ByteArrayOutputStream();
            for (ItemTable row : recipes) digestBuf.write(row.toByteArray());
            for (EquipV1AffixTable row : affixes) digestBuf.write(row.toByteArray());
            for (EquipArtifactTable row : tables.artifacts()) digestBuf.write(row.toByteArray());
            for (int tier = EquipCraftQualityRules.MIN_QUALITY_TIER; tier <= EquipCraftQualityRules.MAX_QUALITY_TIER; tier++) {
                digestBuf.write(tables.affixQuality(tier).toByteArray());
            }
            digestBuf.write(out.build().toByteArray());
            out.setRulesFingerprint(PlayerClientRequestLedger.sha256Prefix16(digestBuf.toByteArray()));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return OK;
    }
}
