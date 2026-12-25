package com.game.scene.skill;

import static com.game.scene.world.SceneMessageIds.tip;
import static com.game.table.SkillErrorTip.skill_error.*;

import com.game.battle.engine.ClassSkillRules;
import com.game.battle.engine.SeasonRules;
import com.game.localization.ServerTextIds;
import com.game.player.store.state.ClientRequestRecordState;
import com.game.player.store.state.SkillLoadoutSchemeState;
import com.game.proto.ListSkillsResponse;
import com.game.proto.PlayerSkillComp;
import com.game.proto.PlayerSkillListComp;
import com.game.proto.RentSkillLoadoutSlotsRequest;
import com.game.proto.RentSkillLoadoutSlotsResponse;
import com.game.proto.SaveSkillLoadoutRequest;
import com.game.proto.SaveSkillLoadoutResponse;
import com.game.proto.SkillCatalogEntry;
import com.game.proto.SwitchSkillLoadoutRequest;
import com.game.proto.SwitchSkillLoadoutResponse;
import com.game.proto.UpgradeSkillRequest;
import com.game.proto.UpgradeSkillResponse;
import com.game.scene.attribute.AttributeService;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.pet.PetService;
import com.game.scene.player.PlayerClientRequestLedger;
import com.game.table.PetErrorTip;
import com.game.table.SeasonErrorTip;
import com.game.proto.SupportSkillPreview;
import com.game.scene.audit.AssetAudit;
import com.game.scene.currency.CurrencyService;
import com.game.scene.player.PlayerLevels;
import com.game.scene.player.PlayerSkills;
import com.game.scene.player.Wallet;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.SwitchPhase;
import com.game.table.CommonErrorTip;
import com.game.table.SkillTable;
import com.google.protobuf.ByteString;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** 技能书与修习用例。同步在场景线程执行，扣款和存储重数共用整份存档的归属围栏。 */
public final class ClassSkillService {
    private final CurrencyService currency;
    private final AttributeService attributes;
    private final PetService pets;
    private SceneMetrics metrics = SceneMetrics.noop();
    private com.game.scene.world.SceneClock clock = com.game.scene.world.SceneClock.SYSTEM;
    private java.util.function.IntSupplier activeSeason = () -> 0;
    private java.util.function.BooleanSupplier craftUnlockGate = () -> true;

    public ClassSkillService(CurrencyService currency, AttributeService attributes) {
        this(currency, attributes, null);
    }

    public ClassSkillService(CurrencyService currency, AttributeService attributes, PetService pets) {
        this.pets = pets;
        this.currency = currency;
        this.attributes = attributes;
    }

    public ClassSkillService withMetrics(SceneMetrics metrics) {
        this.metrics = metrics == null ? SceneMetrics.noop() : metrics;
        return this;
    }

    public ClassSkillService withClock(com.game.scene.world.SceneClock clock) {
        this.clock = clock == null ? com.game.scene.world.SceneClock.SYSTEM : clock;
        return this;
    }

    private static int freeSchemesFor(ScenePlayer player) {
        return SkillLoadoutRules.freeSchemesForLevel(PlayerLevels.effective(player.level()));
    }

    /** 现在开着几套流派席位（2..7）；战法、加点、装备方案共用这一个数。 */
    public static int unlockedSchemesFor(ScenePlayer player, long nowSec) {
        boolean active = com.game.scene.afkpass.AfkPassRules.isActive(player.afkPassExpiresAt(), nowSec);
        PlayerSkills owned = player.learnedSkills();
        return SkillLoadoutRules.unlockedSchemes(freeSchemesFor(player), active, owned.rentedExtraSlots(), owned.rentExpiresAtSec(), nowSec);
    }

    private long nowSeconds() {
        return Math.floorDiv(clock.epochMillis(), 1000L);
    }

    public ClassSkillService withActiveSeason(java.util.function.IntSupplier activeSeason) {
        this.activeSeason = activeSeason == null ? () -> 0 : activeSeason;
        return this;
    }

    public ClassSkillService withCraftUnlockGate(java.util.function.BooleanSupplier craftUnlockGate) {
        this.craftUnlockGate = craftUnlockGate == null ? () -> true : craftUnlockGate;
        return this;
    }

    static int busy(ScenePlayer player) {
        return player.inBattle() || player.frozen() || player.switchPhase() != SwitchPhase.NONE
                ? kSkillUpgradeBusy_VALUE : 0;
    }

    /** 可写回 {@code kSuccess}，否则回 {@code kSkillUpgradeBusy}（目录用的 {@link #busy} 是另一种约定：0 = 不阻挡）。 */
    private int checkWritable(ScenePlayer player) {
        if (player.inBattle()) {
            metrics.battleGateReject(SceneMetrics.BattleGate.SKILL);
            return kSkillUpgradeBusy_VALUE;
        }
        return player.frozen() || player.switchPhase() != SwitchPhase.NONE
                ? kSkillUpgradeBusy_VALUE : CommonErrorTip.common_error.kSuccess_VALUE;
    }

    static int stop(ClassSkillRules.UpgradeStop stop) {
        return switch (stop) {
            case NONE -> 0;
            case MAX_RANK -> kSkillMaxRankReached_VALUE;
            case LEVEL_LIMIT -> kSkillLevelNotEnough_VALUE;
            case GOLD -> kSkillGoldNotEnough_VALUE;
        };
    }

    /** 显式客户端投影，绝不把内部持久未知字段或未来技能传出。 */
    public static ListSkillsResponse book(ScenePlayer player) {
        return book(player, 0);
    }

    /** 显式客户端投影：按当季 activeSeasonId 自动并入本季免费技能，不写入永久存档。 */
    public static ListSkillsResponse book(ScenePlayer player, int activeSeasonId) {
        return book(player, activeSeasonId, false);
    }

    public static ListSkillsResponse book(ScenePlayer player, int activeSeasonId, boolean craftGateEnabled) {
        return book(player, activeSeasonId, craftGateEnabled, Math.floorDiv(System.currentTimeMillis(), 1000L));
    }

    public static ListSkillsResponse book(ScenePlayer player, int activeSeasonId, boolean craftGateEnabled, long nowSec) {
        return book(player, activeSeasonId, craftGateEnabled, nowSec, null);
    }

    public static ListSkillsResponse book(ScenePlayer player, int activeSeasonId, boolean craftGateEnabled, long nowSec,
                                          AttributeService attributes) {
        var catalog = player.skillCatalog();
        var owned = player.learnedSkills();
        int level = PlayerLevels.effective(player.level());
        long balance = player.wallet().spendableGoldWithBind();
        var list = PlayerSkillListComp.newBuilder();
        for (int id : player.skills()) {
            SkillTable row = catalog.row(id);
            if (row != null && row.getSeasonId() != 0) continue;
            list.addSkillList(PlayerSkillComp.newBuilder().setSkillTableId(id).setRank(owned.rank(id)));
        }
        var rows = new java.util.ArrayList<SkillTable>();
        for (SkillTable row : catalog.classRows(player.classId())) {
            if (row.getSeasonId() != 0 && !SeasonRules.isSkillActiveInSeason(row.getSeasonId(), activeSeasonId)) {
                continue;
            }
            rows.add(row);
        }
        // 当季免费赛季技能按 skill_table_id 升序并入已拥有列表（不落库）
        for (SkillTable row : rows) {
            if (row.getSeasonId() == 0 || !ClassSkillCatalog.forSubject(row, 1)) continue;
            int effRank = SeasonRules.effectiveSeasonalSkillRank(level, row.getUnlockLevel(), row.getMaxRank());
            if (effRank > 0) {
                list.addSkillList(PlayerSkillComp.newBuilder().setSkillTableId(row.getId()).setRank(effRank));
            }
        }
        boolean lightCardActive = com.game.scene.afkpass.AfkPassRules.isActive(player.afkPassExpiresAt(), nowSec);
        java.util.function.IntFunction<AttributeService.SchemeAllocationSummary> attrProvider = attributes != null
                ? sid -> attributes.schemeAllocationSummary(player, sid)
                : sid -> {
                    var sc = player.attributes().scheme(sid);
                    if (sc == null) return new AttributeService.SchemeAllocationSummary(java.util.Map.of(), 0, 0);
                    var alloc = new java.util.LinkedHashMap<Integer, Integer>();
                    int sum = 0;
                    for (var e : sc.allocatedView().entrySet()) {
                        int v = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, e.getValue()));
                        if (v > 0) {
                            alloc.put(e.getKey(), v);
                            sum += v;
                        }
                    }
                    return new AttributeService.SchemeAllocationSummary(alloc, 0, sum);
                };
        var loadoutCtx = new SkillLoadoutRules.SnapshotContext(
                lightCardActive,
                nowSec,
                player.wallet().balance(Wallet.DIAMOND),
                attributes != null ? attributes.playerPoolResetCostGold(player) : 0L,
                attributes != null ? attributes.switchCooldownUntil(player) : 0L,
                player.attributes().activeSchemeId(),
                attrProvider);
        var result = ListSkillsResponse.newBuilder().setErrorMessage(tip(0)).setSkillList(list)
                .setClassId(player.classId()).setPlayerLevel(level).setCurrencyBalance(balance)
                .setLoadout(SkillLoadoutRules.buildSnapshot(catalog, player.classId(), level, owned, loadoutCtx));
        Set<Integer> equippedNonActive = SkillLoadoutRules.collectEquippedNonActiveSkills(
                catalog, player.classId(), level, owned);
        var previews = new java.util.HashMap<Integer, SupportSkillPreview>();
        CharacterSupport.build(player, activeSeasonId).getPreviewsList().forEach(preview -> previews.put(preview.getSkillTableId(), preview));
        int busyTip = busy(player);
        for (SkillTable row : rows) {
            int rank = row.getSeasonId() != 0
                    ? SeasonRules.effectiveSeasonalSkillRank(level, row.getUnlockLevel(), row.getMaxRank())
                    : owned.rank(row.getId());
            boolean craftRequired = craftGateEnabled && row.getSeasonId() == 0 && row.getScrollId() > 0;
            boolean unlockedByBook = player.craft().isSkillBookUnlocked(row.getId());
            boolean equipped = rank > 0 && (row.getSeasonId() != 0 || row.getBattleModel() != 1
                    || row.getAbilityKind() == 1 || equippedNonActive.contains(row.getId()));
            var view = catalogEntry(catalog, row, rank, level, balance, busyTip, false, craftRequired, unlockedByBook, equipped);
            var preview = previews.get(row.getId());
            if (preview != null) view.setSupportPreview(preview);
            result.addCatalog(view);
        }
        return result.build();
    }

    /** 实例查询接口：绑定本服务持有的 AttributeService 与时钟，供 ListSkills 入口产出完整一体化快照。 */
    public ListSkillsResponse bookFor(ScenePlayer player, long petId) {
        if (petId != 0) return book(player, petId, activeSeason.getAsInt(), craftUnlockGate.getAsBoolean());
        return book(player, activeSeason.getAsInt(), craftUnlockGate.getAsBoolean(), nowSeconds(), attributes);
    }

    public static ListSkillsResponse book(ScenePlayer player, long petId) {
        return book(player, petId, 0, false);
    }

    public static ListSkillsResponse book(ScenePlayer player, long petId, int activeSeasonId) {
        return book(player, petId, activeSeasonId, false);
    }

    public static ListSkillsResponse book(ScenePlayer player, long petId, int activeSeasonId, boolean craftGateEnabled) {
        if (petId == 0) return book(player, activeSeasonId, craftGateEnabled);
        var result = ListSkillsResponse.newBuilder().setPetId(petId);
        var pet = player.pets().find(petId);
        if (pet == null) return result.setErrorMessage(tip(PetErrorTip.pet_error.kPetNotFound_VALUE)).build();
        var catalog = player.skillCatalog();
        var species = catalog.species(pet.petTableId());
        if (species == null) return result.setErrorMessage(tip(PetErrorTip.pet_error.kPetTableRowMissing_VALUE)).build();
        int level = ClassSkillCatalog.petLevel(pet, species);
        long balance = player.wallet().spendableGoldWithBind();
        result.setPlayerLevel(level).setCurrencyBalance(balance).setErrorMessage(tip(0));
        var owned = result.getSkillListBuilder();
        catalog.petSkills(pet, species).forEach((id, rank) -> owned.addSkillList(PlayerSkillComp.newBuilder()
                .setSkillTableId(id).setRank(ClassSkillCatalog.petStoredRank(pet, species, id))));
        int blocked = busy(player);
        if (blocked == 0 && PlayerLevels.effective(player.level()) < level) blocked = PetErrorTip.pet_error.kPetOwnerLevelNotEnough_VALUE;
        for (var row : catalog.petRows()) {
            if (row.getSeasonId() != 0 && !SeasonRules.isSkillActiveInSeason(row.getSeasonId(), activeSeasonId)) continue;
            boolean craftRequired = craftGateEnabled && row.getSeasonId() == 0 && row.getScrollId() > 0;
            boolean unlockedByBook = player.craft().isSkillBookUnlocked(row.getId());
            result.addCatalog(catalogEntry(catalog, row, ClassSkillCatalog.petStoredRank(pet, species, row.getId()),
                    level, balance, blocked, true, craftRequired, unlockedByBook, true));
        }
        return result.build();
    }

    private static SkillCatalogEntry.Builder catalogEntry(ClassSkillCatalog catalog, SkillTable row, int rank,
            int level, long balance, int blocked, boolean pet, boolean craftRequired, boolean unlockedByBook,
            boolean equipped) {
        int limit = ClassSkillRules.rankLimit(level, row.getUnlockLevel(), row.getMaxRank());
        boolean seasonal = row.getSeasonId() != 0;
        boolean full = Integer.compareUnsigned(rank, row.getMaxRank()) >= 0;
        long cost = (!seasonal && !full) ? ClassSkillRules.upgradeCost(rank + 1, row.getUnlockLevel()) : 0;
        boolean blockedByBook = craftRequired && !unlockedByBook && rank == 0;
        int blockTip = seasonal ? SeasonErrorTip.season_error.kSeasonSkillNoUpgrade_VALUE
                : blocked != 0 ? blocked
                : blockedByBook ? kSkillCraftBookRequired_VALUE
                : full ? kSkillMaxRankReached_VALUE
                : Integer.compareUnsigned(rank, limit) >= 0 ? kSkillLevelNotEnough_VALUE
                : Long.compareUnsigned(cost, balance) > 0 ? kSkillGoldNotEnough_VALUE : 0;
        return SkillCatalogEntry.newBuilder().setSkillTableId(row.getId())
                .setIconKey(row.getIconKey()).setClassId(row.getClassId())
                .setPassive(ClassSkillCatalog.passive(row))
                .setTargetTeam(row.getTargetTeam()).setMaxTargets(pet ? row.getPetMaxTargets() : row.getMaxTargets())
                .setUnlockLevel(row.getUnlockLevel()).setMaxRank(row.getMaxRank()).setRank(rank).setRankLimit(limit)
                .setManaPercent(row.getManaPercent()).setCooldownRounds(row.getCooldownRounds()).setNextRankCost(cost)
                .setUpgradeBlockTipId(blockTip).setDurationRounds(catalog.durationRounds(row)).setAllowDeadTarget(row.getAllowDeadTarget() != 0)
                .setAbilityKind(row.getAbilityKind()).setCasterMask(row.getCasterMask()).setActionTags(row.getActionTags())
                .setSeasonId(row.getSeasonId())
                .setScrollId(row.getScrollId())
                .setRarityTier(row.getRarityTier())
                .setCraftUnlockRequired(craftRequired)
                .setUnlockedByBook(unlockedByBook)
                .setSecondaryTargetPolicy(row.getSecondaryTargetPolicy())
                .setExclusiveGroup(row.getExclusiveGroup())
                .setEquipped(equipped);
    }

    public UpgradeSkillResponse upgrade(ScenePlayer player, UpgradeSkillRequest request) {
        if (request.getPetId() != 0) return upgradePet(player, request);
        if (!ClassSkillRules.isValidUpgradeCount(request.getCount()))
            return rejected(player, kSkillUpgradeCountInvalid_VALUE);
        SkillTable row = player.skillCatalog().row(request.getSkillTableId());
        if (row == null) return rejected(player, CommonErrorTip.common_error.kInvalidTableId_VALUE);
        if (row.getSeasonId() != 0) return rejected(player, SeasonErrorTip.season_error.kSeasonSkillNoUpgrade_VALUE);
        if (!ClassSkillCatalog.characterCanLearn(row, player.classId()))
            return rejected(player, kSkillNotInClass_VALUE);
        int busy = checkWritable(player);
        if (busy != CommonErrorTip.common_error.kSuccess_VALUE) return rejected(player, busy);
        int oldRank = player.learnedSkills().rank(row.getId());
        if (oldRank == 0 && craftUnlockGate.getAsBoolean() && row.getScrollId() > 0
                && !player.craft().isSkillBookUnlocked(row.getId())) {
            return rejected(player, kSkillCraftBookRequired_VALUE);
        }
        if (oldRank != request.getExpectedRank()) return rejected(player, kSkillRankChanged_VALUE);
        int limit = ClassSkillRules.rankLimit(PlayerLevels.effective(player.level()), row.getUnlockLevel(), row.getMaxRank());
        var plan = ClassSkillRules.planUpgrade(oldRank, row.getMaxRank(), limit, row.getUnlockLevel(),
                player.wallet().spendableGoldWithBind(), request.getCount());
        if (plan.steps() == 0) return rejected(player, stop(plan.stop()));

        PlayerSkills candidate = PlayerSkills.restore(player.learnedSkills().toState());
        candidate.setRank(row.getId(), plan.finalRank());
        if (oldRank == 0) {
            SkillLoadoutRules.tryAutoSlotNewlyLearned(player.skillCatalog(), candidate, row);
        }
        var payment = currency.prepareGoldPreferBindDeduction(player, plan.totalCost());
        if (payment.tipId() != 0) return rejected(player, payment.tipId());
        payment.commitSkills(candidate, AssetAudit.Reason.SKILL_UPGRADE, Integer.toUnsignedLong(row.getId()));
        if (ClassSkillCatalog.passive(row)) attributes.skillsChanged(player);
        return UpgradeSkillResponse.newBuilder().setErrorMessage(tip(0))
                .setState(bookForService(player))
                .setUpgradedCount(plan.steps()).setStopTipId(plan.steps() < request.getCount() ? stop(plan.stop()) : 0).build();
    }

    /** 502 保存人物「战法·加点」一体化流派方案（1..7，乐观锁 + 幂等回执 + 自定义命名 + 四维加点）。 */
    public SaveSkillLoadoutResponse saveLoadout(ScenePlayer player, SaveSkillLoadoutRequest request) {
        String reqId = request.getRequestId();
        if (!SkillLoadoutRules.validRequestId(reqId)) {
            return failSaveLoadout(player, reqId, CommonErrorTip.common_error.kInvalidParameter_VALUE);
        }
        PlayerSkills owned = player.learnedSkills();
        if (owned.loadoutLastRequestId().equals(reqId)) {
            boolean same = owned.loadoutLastBaseVersion() == request.getStateVersion()
                    && owned.loadoutLastSchemeId() == request.getSchemeId();
            if (!same) {
                return failSaveLoadout(player, reqId, CommonErrorTip.common_error.kInvalidParameter_VALUE);
            }
            return SaveSkillLoadoutResponse.newBuilder()
                    .setErrorMessage(tip(0))
                    .setRequestId(reqId)
                    .setReplayed(true)
                    .setState(bookForService(player))
                    .build();
        }
        int busy = checkWritable(player);
        if (busy != CommonErrorTip.common_error.kSuccess_VALUE) {
            return failSaveLoadout(player, reqId, busy);
        }
        long currentVersion = SkillLoadoutRules.version(owned.loadoutStateVersion());
        if (request.getStateVersion() != currentVersion || owned.loadoutStateVersion() == -1L) {
            return failSaveLoadout(player, reqId, kSkillLoadoutVersionChanged_VALUE);
        }
        if (!request.getName().isEmpty() && !SkillLoadoutRules.validateSchemeName(request.getName())) {
            return failSaveLoadout(player, reqId, kSkillLoadoutNameInvalid_VALUE);
        }
        List<Integer> passiveIds = new ArrayList<>(request.getPassiveSkillIdsList());
        List<Integer> pursuitIds = new ArrayList<>(request.getPursuitSkillIdsList());
        List<Integer> openingIds = new ArrayList<>(request.getOpeningSkillIdsList());
        int unlocked = unlockedSchemesFor(player, nowSeconds());
        int err = SkillLoadoutRules.validateScheme(request.getSchemeId(), request.getRoleTag(),
                passiveIds, pursuitIds, openingIds,
                player.skillCatalog(), player.classId(), PlayerLevels.effective(player.level()), owned, unlocked);
        if (err != 0) {
            return failSaveLoadout(player, reqId, err);
        }
        AttributeService.PreparedSchemeAllocation preparedAttr = null;
        if (request.getUpdateAttributeAllocation()) {
            preparedAttr = attributes.prepareSchemeAllocation(player, request.getSchemeId(),
                    request.getAttributeAllocatedMap(), request.getResetAttributeIfNeeded());
            if (!preparedAttr.ok()) {
                return failSaveLoadout(player, reqId, preparedAttr.tipError());
            }
        }
        SkillLoadoutSchemeState existing = owned.loadoutScheme(request.getSchemeId());
        String finalName = !request.getName().isEmpty()
                ? request.getName()
                : (existing != null && !existing.getName().isEmpty()
                        ? existing.getName()
                        : SkillLoadoutRules.defaultSchemeName(request.getSchemeId()));
        var attrCommit = attributes.commitSchemeAllocationAndSwitch(player, request.getSchemeId(), finalName,
                request.getUpdateAttributeAllocation(), preparedAttr);
        if (!attrCommit.ok()) {
            return failSaveLoadout(player, reqId, attrCommit.tipError());
        }
        passiveIds.sort(Integer::compareUnsigned);
        pursuitIds.sort(Integer::compareUnsigned);
        openingIds.sort(Integer::compareUnsigned);
        SkillLoadoutSchemeState updated = (existing == null
                ? SkillLoadoutSchemeState.newBuilder().setSchemeId(request.getSchemeId())
                : existing.toBuilder().clearPassiveSkillIds().clearPursuitSkillIds().clearOpeningSkillIds())
                .setName(finalName)
                .setRoleTag(request.getRoleTag())
                .addAllPassiveSkillIds(passiveIds)
                .addAllPursuitSkillIds(pursuitIds)
                .addAllOpeningSkillIds(openingIds)
                .build();
        owned.putLoadoutScheme(updated);
        owned.commitLoadout(request.getSchemeId(), currentVersion + 1, reqId, request.getStateVersion(), request.getSchemeId());
        attributes.skillsChanged(player);
        var out = SaveSkillLoadoutResponse.newBuilder()
                .setErrorMessage(tip(0))
                .setRequestId(reqId)
                .setState(bookForService(player));
        if (!attrCommit.notice().isEmpty()) {
            out.setAttributeSyncNotice(attrCommit.notice());
        }
        return out.build();
    }

    /** 503 一键切换人物「战法·加点」流派方案（1..7，乐观锁 + 幂等回执 + 联动切换加点）。 */
    public SwitchSkillLoadoutResponse switchLoadout(ScenePlayer player, SwitchSkillLoadoutRequest request) {
        String reqId = request.getRequestId();
        if (!SkillLoadoutRules.validRequestId(reqId)) {
            return failSwitchLoadout(player, reqId, CommonErrorTip.common_error.kInvalidParameter_VALUE);
        }
        if (!SkillLoadoutRules.validSchemeId(request.getSchemeId(), SkillLoadoutRules.MAX_SCHEMES)) {
            return failSwitchLoadout(player, reqId, kSkillLoadoutSchemeInvalid_VALUE);
        }
        PlayerSkills owned = player.learnedSkills();
        if (owned.loadoutLastRequestId().equals(reqId)) {
            boolean same = owned.loadoutLastBaseVersion() == request.getStateVersion()
                    && owned.loadoutLastSchemeId() == request.getSchemeId();
            if (!same) {
                return failSwitchLoadout(player, reqId, CommonErrorTip.common_error.kInvalidParameter_VALUE);
            }
            return SwitchSkillLoadoutResponse.newBuilder()
                    .setErrorMessage(tip(0))
                    .setRequestId(reqId)
                    .setReplayed(true)
                    .setState(bookForService(player))
                    .build();
        }
        if (!SkillLoadoutRules.validSchemeId(request.getSchemeId(), unlockedSchemesFor(player, nowSeconds()))) {
            return failSwitchLoadout(player, reqId, kSkillLoadoutSchemeInvalid_VALUE);
        }
        int busy = checkWritable(player);
        if (busy != CommonErrorTip.common_error.kSuccess_VALUE) {
            return failSwitchLoadout(player, reqId, busy);
        }
        long currentVersion = SkillLoadoutRules.version(owned.loadoutStateVersion());
        if (request.getStateVersion() != currentVersion || owned.loadoutStateVersion() == -1L) {
            return failSwitchLoadout(player, reqId, kSkillLoadoutVersionChanged_VALUE);
        }
        SkillLoadoutSchemeState existing = findOrCreateScheme(owned, request.getSchemeId());
        String schemeName = existing.getName().isEmpty()
                ? SkillLoadoutRules.defaultSchemeName(request.getSchemeId())
                : existing.getName();
        owned.commitLoadout(request.getSchemeId(), currentVersion + 1, reqId, request.getStateVersion(), request.getSchemeId());
        String attrNotice = request.getSkipAttributeSync()
                ? ""
                : attributes.trySyncLinkedScheme(player, request.getSchemeId(), schemeName);
        attributes.skillsChanged(player);
        var out = SwitchSkillLoadoutResponse.newBuilder()
                .setErrorMessage(tip(0))
                .setRequestId(reqId)
                .setState(bookForService(player));
        if (!attrNotice.isEmpty()) {
            out.setAttributeSyncNotice(attrNotice);
        }
        return out.build();
    }

    private static SkillLoadoutSchemeState findOrCreateScheme(PlayerSkills owned, int schemeId) {
        SkillLoadoutSchemeState existing = owned.loadoutScheme(schemeId);
        if (existing == null) {
            existing = SkillLoadoutSchemeState.newBuilder()
                    .setSchemeId(schemeId)
                    .setName(SkillLoadoutRules.defaultSchemeName(schemeId))
                    .build();
            owned.putLoadoutScheme(existing);
        }
        return existing;
    }

    /**
     * 换整套装备时带着切的战法方案（基线 {@code TrySwitchLinkedLoadout}）：不动战法自己的幂等回执，也不重算属性，
     * 由换装在全部联动做完之后统一算一次。
     *
     * @return 给玩家看的提示令牌；空串 = 切好了，或本来就是它
     */
    public static String switchLinkedLoadout(ScenePlayer player, int schemeId, long nowSec) {
        if (!SkillLoadoutRules.validSchemeId(schemeId, unlockedSchemesFor(player, nowSec))) {
            return ServerTextIds.encode(ServerTextIds.SERVER_LOADOUT_LINKED_SKILL_LOCKED);
        }
        PlayerSkills owned = player.learnedSkills();
        if (owned.activeLoadoutSchemeId() == schemeId) {
            return "";
        }
        findOrCreateScheme(owned, schemeId);
        long version = owned.loadoutStateVersion();
        owned.commitLoadout(schemeId, version == -1L ? version : SkillLoadoutRules.version(version) + 1,
                owned.loadoutLastRequestId(), owned.loadoutLastBaseVersion(), owned.loadoutLastSchemeId());
        return "";
    }

    /** 565 按套按月灵石租用 / 补差价扩容 / 续期流派方案槽位（仅扣真实灵石，持久化幂等键去重）。 */
    public RentSkillLoadoutSlotsResponse rentLoadoutSlots(ScenePlayer player, RentSkillLoadoutSlotsRequest request) {
        long clientRequestId = request.getClientRequestId();
        if (clientRequestId == 0L) {
            return failRentLoadout(player, 0L, CommonErrorTip.common_error.kInvalidParameter_VALUE);
        }
        ByteString fp = PlayerClientRequestLedger.fingerprint(
                request.toBuilder().clearClientRequestId().build());
        PlayerClientRequestLedger ledger = player.clientRequestLedger();
        if (!ledger.isValid()) {
            return failRentLoadout(player, clientRequestId, CommonErrorTip.common_error.kServiceUnavailable_VALUE);
        }
        var check = ledger.check(clientRequestId, PlayerClientRequestLedger.KIND_RENT_SKILL_LOADOUT_SLOTS, fp);
        if (check.verdict() == PlayerClientRequestLedger.Verdict.REPLAY) {
            var rec = check.record();
            return RentSkillLoadoutSlotsResponse.newBuilder()
                    .setErrorMessage(tip(0))
                    .setClientRequestId(clientRequestId)
                    .setReplayed(true)
                    .setRentedExtraSlots(rec.getSkillLoadoutRentedSlots())
                    .setRentExpiresAtSec(rec.getSkillLoadoutRentExpiresAtSec())
                    .setSpentDiamond(rec.getSkillLoadoutRentSpentDiamond())
                    .setState(bookForService(player))
                    .build();
        }
        if (check.verdict() == PlayerClientRequestLedger.Verdict.MISMATCH) {
            return failRentLoadout(player, clientRequestId, CommonErrorTip.common_error.kInvalidParameter_VALUE);
        }
        int busy = checkWritable(player);
        if (busy != CommonErrorTip.common_error.kSuccess_VALUE) {
            return failRentLoadout(player, clientRequestId, busy);
        }
        long nowSec = nowSeconds();
        int freeSchemes = freeSchemesFor(player);
        boolean lightCardActive = com.game.scene.afkpass.AfkPassRules.isActive(player.afkPassExpiresAt(), nowSec);
        PlayerSkills owned = player.learnedSkills();
        var plan = SkillLoadoutRules.planRent(freeSchemes, lightCardActive, owned.rentedExtraSlots(), owned.rentExpiresAtSec(),
                nowSec, request.getTargetRentedSlots(), request.getAddPeriods());
        if (!plan.ok()) {
            return failRentLoadout(player, clientRequestId, plan.tipError());
        }
        if (request.getExpectedCostDiamond() != plan.totalCostDiamond()) {
            return failRentLoadout(player, clientRequestId, kSkillLoadoutRentPriceChanged_VALUE);
        }
        if (plan.totalCostDiamond() <= 0
                || Long.compareUnsigned(player.wallet().balance(Wallet.DIAMOND), plan.totalCostDiamond()) < 0) {
            return failRentLoadout(player, clientRequestId, kSkillLoadoutRentDiamondNotEnough_VALUE);
        }
        PlayerSkills candidate = PlayerSkills.restore(owned.toState());
        candidate.setRental(plan.newRentedSlots(), plan.newExpiresAtSec());
        var payment = currency.prepareDeduction(player, Wallet.DIAMOND, plan.totalCostDiamond());
        if (payment.tipId() != 0) {
            return failRentLoadout(player, clientRequestId, payment.tipId());
        }
        payment.commitSkills(candidate, AssetAudit.Reason.SKILL_LOADOUT_RENT, clientRequestId);
        ledger.remember(ClientRequestRecordState.newBuilder()
                .setKey(clientRequestId)
                .setKind(PlayerClientRequestLedger.KIND_RENT_SKILL_LOADOUT_SLOTS)
                .setFingerprint(fp)
                .setSkillLoadoutRentedSlots(plan.newRentedSlots())
                .setSkillLoadoutRentExpiresAtSec(plan.newExpiresAtSec())
                .setSkillLoadoutRentSpentDiamond(plan.totalCostDiamond()));
        return RentSkillLoadoutSlotsResponse.newBuilder()
                .setErrorMessage(tip(0))
                .setClientRequestId(clientRequestId)
                .setReplayed(false)
                .setRentedExtraSlots(plan.newRentedSlots())
                .setRentExpiresAtSec(plan.newExpiresAtSec())
                .setSpentDiamond(plan.totalCostDiamond())
                .setState(bookForService(player))
                .build();
    }

    private ListSkillsResponse bookForService(ScenePlayer player) {
        return book(player, activeSeason.getAsInt(), craftUnlockGate.getAsBoolean(), nowSeconds(), attributes);
    }

    private RentSkillLoadoutSlotsResponse failRentLoadout(ScenePlayer player, long clientRequestId, int error) {
        return RentSkillLoadoutSlotsResponse.newBuilder()
                .setErrorMessage(tip(error))
                .setClientRequestId(clientRequestId)
                .setState(bookForService(player))
                .build();
    }

    private SaveSkillLoadoutResponse failSaveLoadout(ScenePlayer player, String reqId, int error) {
        return SaveSkillLoadoutResponse.newBuilder()
                .setErrorMessage(tip(error))
                .setRequestId(reqId)
                .setState(bookForService(player))
                .build();
    }

    private SwitchSkillLoadoutResponse failSwitchLoadout(ScenePlayer player, String reqId, int error) {
        return SwitchSkillLoadoutResponse.newBuilder()
                .setErrorMessage(tip(error))
                .setRequestId(reqId)
                .setState(bookForService(player))
                .build();
    }

    private UpgradeSkillResponse upgradePet(ScenePlayer player, UpgradeSkillRequest request) {
        var response = UpgradeSkillResponse.newBuilder();
        long petId = request.getPetId();
        var pet = player.pets().find(petId);
        var catalog = player.skillCatalog();
        var species = pet == null ? null : catalog.species(pet.petTableId());
        var row = catalog.row(request.getSkillTableId());
        int error;
        if (!ClassSkillRules.isValidUpgradeCount(request.getCount())) error = kSkillUpgradeCountInvalid_VALUE;
        else if (pet == null) error = PetErrorTip.pet_error.kPetNotFound_VALUE;
        else if (species == null || pets == null) error = CommonErrorTip.common_error.kInvalidTableData_VALUE;
        else if (row == null) error = CommonErrorTip.common_error.kInvalidTableId_VALUE;
        else if (row.getSeasonId() != 0) error = SeasonErrorTip.season_error.kSeasonSkillNoUpgrade_VALUE;
        else if (!ClassSkillCatalog.forSubject(row, 2)) error = kSkillNotInClass_VALUE;
        else if (busy(player) != 0) error = kSkillUpgradeBusy_VALUE;
        else {
            int level = ClassSkillCatalog.petLevel(pet, species);
            int rank = ClassSkillCatalog.petStoredRank(pet, species, row.getId());
            if (PlayerLevels.effective(player.level()) < level) error = PetErrorTip.pet_error.kPetOwnerLevelNotEnough_VALUE;
            else if (rank == 0 && craftUnlockGate.getAsBoolean() && row.getScrollId() > 0
                    && !player.craft().isSkillBookUnlocked(row.getId())) error = kSkillCraftBookRequired_VALUE;
            else if (rank != request.getExpectedRank()) error = kSkillRankChanged_VALUE;
            else {
                int limit = ClassSkillRules.rankLimit(level, row.getUnlockLevel(), row.getMaxRank());
                var plan = ClassSkillRules.planUpgrade(rank, row.getMaxRank(), limit, row.getUnlockLevel(),
                        player.wallet().spendableGoldWithBind(), request.getCount());
                error = plan.steps() == 0 ? stop(plan.stop()) : pets.commitSkillUpgrade(player, petId, row.getId(), plan.finalRank(), plan.totalCost());
                if (error == 0) response.setUpgradedCount(plan.steps()).setStopTipId(plan.steps() < request.getCount() ? stop(plan.stop()) : 0);
            }
        }
        var state = book(player, petId, activeSeason.getAsInt(), craftUnlockGate.getAsBoolean());
        if (state.getErrorMessage().getId() == 0) response.setState(state);
        return response.setErrorMessage(tip(error)).build();
    }

    private UpgradeSkillResponse rejected(ScenePlayer player, int error) {
        return UpgradeSkillResponse.newBuilder().setErrorMessage(tip(error))
                .setState(book(player, activeSeason.getAsInt(), craftUnlockGate.getAsBoolean())).build();
    }
}
