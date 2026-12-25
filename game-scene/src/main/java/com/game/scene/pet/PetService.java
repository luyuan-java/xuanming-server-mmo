package com.game.scene.pet;

import com.game.proto.AscendPetTierRequest;
import com.game.proto.AscendPetTierResponse;
import com.game.proto.BaseAttributesComp;
import com.game.battle.engine.BattleRules;
import com.game.battle.engine.ClassSkillRules;
import com.game.battle.engine.ClassSkillRules.PassiveStat;
import com.game.scene.bag.BagService;
import com.game.scene.player.Bag;
import com.game.scene.player.BagType;
import com.game.scene.player.PlayerBags;
import com.game.scene.skill.ClassSkillCatalog;
import com.game.proto.GetPetShopResponse;
import com.game.proto.PetShopOffer;
import com.game.proto.BattlePetSettlementData;
import com.game.proto.BattlePetSnapshot;
import com.game.proto.PetDerivedInfo;
import com.game.proto.PetDimensionInfo;
import com.game.proto.PetInfo;
import com.game.proto.PetTierAscensionInfo;
import com.game.proto.GetPetEntriesResponse;
import com.game.proto.PreviewPetEntriesRequest;
import com.game.proto.PreviewPetEntriesResponse;
import com.game.proto.SavePetEntriesRequest;
import com.game.proto.SavePetEntriesResponse;
import com.game.proto.SwitchPetEntryPresetRequest;
import com.game.proto.SwitchPetEntryPresetResponse;
import com.game.proto.PetListInfo;
import com.game.scene.attribute.AttributeRules;
import com.game.scene.attribute.AttributeRules.AllocError;
import com.game.scene.attribute.AttributeRules.PoolState;
import com.game.scene.attribute.AttributeRules.Validation;
import com.game.scene.audit.AssetAudit;
import com.game.scene.currency.CurrencyService;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.metrics.SceneMetrics.BattleGate;
import com.game.scene.pet.PetRules.BaseValues;
import com.game.scene.pet.PetRules.Coefficients;
import com.game.scene.pet.PetRules.Derived;
import com.game.scene.pet.PetRules.DimensionInput;
import com.game.scene.player.ItemGuids;
import com.game.scene.player.NameRules;
import com.game.scene.player.PlayerLevels;
import com.game.scene.player.PlayerPets;
import com.game.scene.player.PlayerPets.Pet;
import com.game.scene.player.Wallet;
import com.game.scene.world.SceneClock;
import com.game.scene.world.ScenePlayer;
import com.game.table.AttributeAutoPlanTable;
import com.game.table.AttributeDimensionTable;
import com.game.table.AttributePoolTable;
import com.game.table.CommonErrorTip;
import com.game.table.PetErrorTip;
import com.game.table.PetTable;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.random.RandomGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 宝宝系统（基线 PetSystem，只在场景逻辑线程上调用）：列表、出战 / 收回、加点 / 洗点 / 自动加点、改名、GM 发放、主人升级带动。
 * 宝宝的任何写入只经本类；每个改动点数或等级的写操作之后都重算（同步等级 + 按新上限处理当前气血法力）。
 * 二级属性不落库、不缓存，需要时由资质 + 已分配 + 等级现算。
 *
 * <p>返回值 0 = 成功，否则是提示码（pet_error 26000–26016 等）。写操作的前置闸（基线 CheckWritable）：跨节点换图冻结中 1005
 * （已接入，scene-handoff-spec §5.9）；回合制战斗在途 26008（scene-battle-spec §7.13）。
 */
public final class PetService {

    /** 资产通道接收完整宝宝时沿用同一携带量规则。 */
    public long transferCapacity() { return tables.maxPets(); }

    /** 本节点的宝宝表里有这个种类。表行只增不删，查不到只可能是更新版本或还没热更过来的行。 */
    public boolean isKnownSpecies(int petTableId) { return tables.pet(petTableId) != null; }

    /** true = 该宝宝种类允许单宠交易/寄售/托管转移（transfer_policy == 0）。 */
    public boolean isTransferableSpecies(int petTableId) {
        PetTable row = tables.pet(petTableId);
        return row != null && row.getTransferPolicy() == 0;
    }

    /** true = 该宝宝种类占独占赠送容量，不占普通携带容量。 */
    public boolean isExclusiveGiftSpecies(int petTableId) {
        PetTable row = tables.pet(petTableId);
        return row != null && row.getExclusiveGiftSlots() > 0;
    }

    /** 仅统计占普通携带位的宝宝数量（专属赠送神兽不计入普通格）。 */
    public long countNormalPets(PlayerPets pets) {
        long count = 0;
        for (Pet pet : pets.pets()) {
            if (!isExclusiveGiftSpecies(pet.petTableId())) {
                count++;
            }
        }
        return count;
    }

    /** 统计已拥有的指定种类宝宝数量。 */
    public long countSpeciesPets(PlayerPets pets, int petTableId) {
        long count = 0;
        for (Pet pet : pets.pets()) {
            if (pet.petTableId() == petTableId) {
                count++;
            }
        }
        return count;
    }

    /** 普通携带容量是否仍有空位（普通商店、捕捉、交易均不能占用专属赠送容量）。 */
    public boolean hasNormalPetSlot(PlayerPets pets) {
        return countNormalPets(pets) < tables.maxPets();
    }

    /** 指定专属赠送神兽种类是否还有专属赠送位。 */
    public boolean hasExclusiveGiftSlot(PlayerPets pets, int petTableId) {
        PetTable row = tables.pet(petTableId);
        if (row == null || row.getExclusiveGiftSlots() == 0) {
            return false;
        }
        return countSpeciesPets(pets, petTableId) < Integer.toUnsignedLong(row.getExclusiveGiftSlots());
    }

    private static final Logger log = LoggerFactory.getLogger(PetService.class);

    static final int OK = 0;
    static final int INVALID_TABLE_DATA = CommonErrorTip.common_error.kInvalidTableData_VALUE;
    static final int INVALID_PARAMETER = CommonErrorTip.common_error.kInvalidParameter_VALUE;
    static final int NOT_FOUND = PetErrorTip.pet_error.kPetNotFound_VALUE;
    static final int TABLE_ROW_MISSING = PetErrorTip.pet_error.kPetTableRowMissing_VALUE;
    static final int SLOT_FULL = PetErrorTip.pet_error.kPetSlotFull_VALUE;
    static final int OWNER_LEVEL_NOT_ENOUGH = PetErrorTip.pet_error.kPetOwnerLevelNotEnough_VALUE;
    static final int ALREADY_ACTIVE = PetErrorTip.pet_error.kPetAlreadyActive_VALUE;
    static final int NOT_ACTIVE = PetErrorTip.pet_error.kPetNotActive_VALUE;
    static final int NAME_INVALID = PetErrorTip.pet_error.kPetNameInvalid_VALUE;
    static final int POINTS_NOT_ENOUGH = PetErrorTip.pet_error.kPetPointsNotEnough_VALUE;
    static final int POINTS_CANNOT_DECREASE = PetErrorTip.pet_error.kPetPointsCannotDecrease_VALUE;
    static final int DIMENSION_CAP_EXCEEDED = PetErrorTip.pet_error.kPetDimensionCapExceeded_VALUE;
    static final int DIMENSION_NOT_FOUND = PetErrorTip.pet_error.kPetDimensionNotFound_VALUE;
    static final int GOLD_NOT_ENOUGH = PetErrorTip.pet_error.kPetGoldNotEnough_VALUE;
    static final int NO_AUTO_PLAN = PetErrorTip.pet_error.kPetNoAutoPlan_VALUE;
    static final int NOTHING_TO_CHANGE = PetErrorTip.pet_error.kPetNothingToChange_VALUE;
    static final int ID_GENERATE_FAILED = PetErrorTip.pet_error.kPetIdGenerateFailed_VALUE;
    static final int NAME_SENSITIVE = PetErrorTip.pet_error.kPetNameSensitive_VALUE;
    static final int SERVICE_UNAVAILABLE = CommonErrorTip.common_error.kServiceUnavailable_VALUE;
    static final int FEATURE_UNAVAILABLE = CommonErrorTip.common_error.kFeatureUnavailable_VALUE;
    /** 回合制战斗在途（基线 kPetInBattle）。 */
    static final int IN_BATTLE = PetErrorTip.pet_error.kPetInBattle_VALUE;
    static final int TIER_MAX_REACHED = PetErrorTip.pet_error.kPetTierMaxReached_VALUE;
    static final int TIER_CHANGED = PetErrorTip.pet_error.kPetTierChanged_VALUE;
    static final int TIER_LEVEL_NOT_ENOUGH = PetErrorTip.pet_error.kPetTierLevelNotEnough_VALUE;
    static final int TIER_MATERIAL_NOT_ENOUGH = PetErrorTip.pet_error.kPetTierMaterialNotEnough_VALUE;
    static final int ENTRY_PRESET_INVALID = PetErrorTip.pet_error.kPetEntryPresetInvalid_VALUE;

    /** 重算的原因（同角色）：升级按绝对增量补当前值、降级只夹；其余按比例保持。 */
    enum RecalcReason {
        LOAD, LEVEL_CHANGED, ALLOCATE, RESET
    }

    /** 自动加点的结果：{@code suggested} 是维度号 → 建议的目标已分配点（含已分配）。 */
    public record Suggestion(int tip, Map<Integer, Long> suggested) {
    }

    /** 发放的结果：成功时带新宝宝号。 */
    public record Grant(int tip, long petId) {
    }

    private final PetTables tables;
    private final CurrencyService currency;
    private final ItemGuids guids;
    private final SceneClock clock;
    private final RandomGenerator random;
    private final SceneMetrics metrics;
    private BagService bags;

    /**
     * @param guids  宝宝号源（与物品同一个全服号源，同基线 item 号段）
     * @param random 资质随机数（只在逻辑线程上用）
     */
    public PetService(PetTables tables, CurrencyService currency, ItemGuids guids, SceneClock clock,
                      RandomGenerator random) {
        this(tables, currency, guids, clock, random, SceneMetrics.noop());
    }

    /** @param metrics 战斗在途闸的拒绝计数（{@code game.scene.battle.gate.rejects{gate=pet}}） */
    public PetService(PetTables tables, CurrencyService currency, ItemGuids guids, SceneClock clock,
                      RandomGenerator random, SceneMetrics metrics) {
        this.tables = tables;
        this.currency = currency;
        this.guids = guids;
        this.clock = clock;
        this.random = random;
        this.metrics = metrics;
    }

    /** 装配背包服务，供宝宝五阶突破校验与扣减突破材料。 */
    public PetService withBags(BagService bags) {
        this.bags = bags;
        return this;
    }

    // ------------------------------------------------------------------ 加载与重算

    /**
     * 进场景前：纠正悬空的出战号、同步等级并按新上限处理当前值。已分配点原样带着，本版本解释不了的键不清
     * （{@link AttributeRules#evaluatePool}）。
     */
    public void initializeOnLoad(ScenePlayer player) {
        PlayerPets pets = player.pets();
        for (Pet pet : pets.pets()) if (pet.cultivationTier() == 0) {
            var row = tables.pet(pet.petTableId()); if (row != null) pet.setCultivationTier(row.getCultivationTier());
        }
        if (pets.activePetId() != 0 && pets.find(pets.activePetId()) == null) {
            log.warn("出战号指向不存在的宝宝，已清空 player={} active_pet_id={}", player.playerId(),
                    Long.toUnsignedString(pets.activePetId()));
            pets.setActivePetId(0);
        }
        pets.pruneSquadPresets();
        recalculateAll(player, RecalcReason.LOAD);
    }

    /** 主人等级变化（GM 175 成功后，等级没变也走）：全部宝宝按「升级」重算。推 184 由调用方做。 */
    public void onOwnerLevelChanged(ScenePlayer player) {
        recalculateAll(player, RecalcReason.LEVEL_CHANGED);
    }

    void recalculateAll(ScenePlayer player, RecalcReason reason) {
        PlayerPets pets = player.pets();
        if (pets.size() == 0) {
            return;
        }
        if (tables.pool() == null) {
            log.error("AttributePool 缺 owner_type=1 的宝宝池，宝宝属性无法重算");
            return;
        }
        for (Pet pet : pets.pets()) {
            recalculateOne(player, pet, reason, null);
        }
        // 只在等级真的变化时取消出战：加载时两边的生效等级可能只是这个版本的解读（存储等级超上限），据此改写会随存盘落库；
        // 召唤与战斗快照本来就按同一对生效等级拦着，留着的出战号带不进战斗。
        if (reason == RecalcReason.LEVEL_CHANGED) {
            Pet active = pets.find(pets.activePetId());
            if (active != null && ownerLevel(player) < effectiveLevel(active)) {
                pets.setActivePetId(0);
            }
        }
    }

    /** 加载不改写加点，不生效的加点与不认识的键在线上看得见的痕迹只有这两条告警。 */
    private void warnAllocationNotEffective(ScenePlayer player, Pet pet) {
        PoolState state = poolState(pet);
        if (!state.effective()) {
            log.warn("[PlayerPet] metric=allocation_not_effective kind=pool player_id={} pet_id={} state={} dimension_cap={}; "
                            + "stored allocation carried as-is, pool counts as 0",
                    Long.toUnsignedString(player.playerId()), Long.toUnsignedString(pet.petId()), state,
                    tables.poolRule().dimensionCap());
        }
        List<Integer> unknown = pet.allocatedView().keySet().stream().filter(id -> petPoolIdOf(id) == 0).toList();
        if (!unknown.isEmpty()) {
            log.warn("[PlayerPet] metric=allocation_not_effective kind=unknown_dimension player_id={} pet_id={} dimensions={}; "
                            + "carried as-is, never effective, counted as spent",
                    Long.toUnsignedString(player.playerId()), Long.toUnsignedString(pet.petId()), unknown);
        }
    }

    /**
     * 单只重算：同步等级、按新上限处理当前气血法力。不改写、不返还已分配点。
     *
     * @param previous 加点 / 洗点时调用方在改动之前取的旧二级属性（改完再算旧值就等于新值了）；加载 / 升级传 null，按旧等级现算
     */
    private void recalculateOne(ScenePlayer player, Pet pet, RecalcReason reason, Derived previous) {
        PetTable row = tables.pet(pet.petTableId());
        if (row == null) {
            log.warn("宝宝种类行缺失，跳过重算（实例保留） player={} pet_id={} pet_table_id={}", player.playerId(),
                    Long.toUnsignedString(pet.petId()), Integer.toUnsignedString(pet.petTableId()));
            return;
        }
        // 成长属于实例，换低级主人/主人降级不能删除已取得等级和已分配点。
        long newLevel = Math.max(pet.level(), PetRules.effectiveLevel(ownerLevel(player), Integer.toUnsignedLong(row.getLevelCap())));
        Derived oldDerived = previous != null ? previous : derived(pet, row);
        pet.setLevel(newLevel);
        if (reason == RecalcReason.LOAD) {
            warnAllocationNotEffective(player, pet);
        }
        Derived newDerived = derived(pet, row);
        long health = pet.health();
        long mana = pet.mana();
        if (reason == RecalcReason.LEVEL_CHANGED) {
            if (health > 0 && newDerived.maxHealth() > oldDerived.maxHealth() && oldDerived.maxHealth() > 0) {
                health += newDerived.maxHealth() - oldDerived.maxHealth();
            }
            if (newDerived.maxMana() > oldDerived.maxMana() && oldDerived.maxMana() > 0) {
                mana += newDerived.maxMana() - oldDerived.maxMana();
            }
            health = Math.min(health, newDerived.maxHealth());
            if (newDerived.maxMana() > 0) {
                mana = Math.min(mana, newDerived.maxMana());
            }
        } else {
            health = AttributeRules.rescaleCurrent(health, oldDerived.maxHealth(), newDerived.maxHealth());
            mana = AttributeRules.rescaleCurrent(mana, oldDerived.maxMana(), newDerived.maxMana());
        }
        pet.setHealth(health);
        pet.setMana(mana);
    }

    public GetPetEntriesResponse entries(ScenePlayer player, long petId) {
        var pet = player.pets().find(petId);
        var out = GetPetEntriesResponse.newBuilder();
        if (pet == null) return out.setErrorMessage(com.game.scene.world.SceneMessageIds.tip(NOT_FOUND)).build();
        if (!PetEntries.enabled(tables)) return out.setErrorMessage(com.game.scene.world.SceneMessageIds.tip(INVALID_TABLE_DATA)).build();
        return out.setEntries(PetEntries.info(tables, pet)).build();
    }
    public PreviewPetEntriesResponse previewEntries(ScenePlayer player, PreviewPetEntriesRequest request) {
        var pet = player.pets().find(request.getPetId());
        return pet == null ? PreviewPetEntriesResponse.newBuilder().setErrorMessage(com.game.scene.world.SceneMessageIds.tip(NOT_FOUND)).build()
                : PetEntries.preview(tables, pet, request);
    }
    public SavePetEntriesResponse saveEntries(ScenePlayer player, SavePetEntriesRequest request) {
        var pet = player.pets().find(request.getPetId()); int error = pet == null ? NOT_FOUND : checkWritable(player);
        if (error != 0) {
            var out = SavePetEntriesResponse.newBuilder().setRequestId(request.getRequestId()).setErrorMessage(com.game.scene.world.SceneMessageIds.tip(error));
            if (pet != null && PetEntries.enabled(tables)) out.setEntries(PetEntries.info(tables, pet)); return out.build();
        }
        return PetEntries.save(tables, pet, request);
    }

    public SwitchPetEntryPresetResponse switchEntryPreset(ScenePlayer player, SwitchPetEntryPresetRequest request) {
        var pet = player.pets().find(request.getPetId());
        int error = pet == null ? NOT_FOUND : checkWritable(player);
        if (error != 0) {
            var out = SwitchPetEntryPresetResponse.newBuilder().setRequestId(request.getRequestId())
                    .setErrorMessage(com.game.scene.world.SceneMessageIds.tip(error));
            if (pet != null && PetEntries.enabled(tables)) out.setEntries(PetEntries.info(tables, pet));
            return out.build();
        }
        return PetEntries.switchPreset(tables, pet, request);
    }

    /** 501 宝宝五阶突破（普通→变异→灵兽→神兽→圣兽）：消耗 PetTier 材料与银两，幂等 + 原子提交。 */
    public AscendPetTierResponse ascendTier(ScenePlayer player, AscendPetTierRequest request) {
        long reqId = request.getClientRequestId();
        Pet pet = player.pets().find(request.getPetId());
        if (pet == null) {
            return failAscend(player, reqId, NOT_FOUND);
        }
        if (reqId == 0L) {
            return failAscend(player, reqId, INVALID_PARAMETER);
        }
        if (pet.tierLastRequestId() == reqId) {
            if (pet.tierLastExpectedTier() != request.getExpectedTier()) {
                return failAscend(player, reqId, INVALID_PARAMETER);
            }
            return AscendPetTierResponse.newBuilder()
                    .setErrorMessage(com.game.scene.world.SceneMessageIds.tip(OK))
                    .setClientRequestId(reqId)
                    .setReplayed(true)
                    .setNewTier(pet.tierLastResultTier())
                    .setGold(player.wallet().balance(Wallet.GOLD))
                    .setPets(buildList(player))
                    .build();
        }
        if (player.inBattle()) {
            metrics.battleGateReject(BattleGate.PET);
            return failAscend(player, reqId, IN_BATTLE);
        }
        if (player.frozen()) {
            return failAscend(player, reqId, INVALID_PARAMETER);
        }
        PetTable species = tables.pet(pet.petTableId());
        if (species == null) {
            return failAscend(player, reqId, TABLE_ROW_MISSING);
        }
        int currentTier = PetEntries.effectiveTier(tables, pet);
        if (Integer.compareUnsigned(currentTier, PetEntries.MAX_CULTIVATION_TIER) >= 0) {
            return failAscend(player, reqId, TIER_MAX_REACHED);
        }
        if (request.getExpectedTier() != currentTier) {
            return failAscend(player, reqId, TIER_CHANGED);
        }
        var currentRow = tables.tier(currentTier);
        var nextRow = tables.tier(currentTier + 1);
        if (currentRow == null || nextRow == null) {
            return failAscend(player, reqId, INVALID_TABLE_DATA);
        }
        int effectiveLevel = ClassSkillCatalog.petLevel(pet, species);
        if (Integer.compareUnsigned(effectiveLevel, currentRow.getAscendMinPetLevel()) < 0) {
            return failAscend(player, reqId, TIER_LEVEL_NOT_ENOUGH);
        }
        boolean transferable = species.getTransferPolicy() == 0;
        long costGold = currentRow.getAscendCostGold();
        boolean canAffordGold = transferable
                ? player.wallet().balance(Wallet.GOLD) >= costGold
                : player.wallet().canAffordGoldWithBind(costGold);
        if (costGold != 0L && (costGold < 0L || !canAffordGold)) {
            return failAscend(player, reqId, GOLD_NOT_ENOUGH);
        }
        int costItemId = currentRow.getAscendCostItemId();
        long costItemCount = Integer.toUnsignedLong(currentRow.getAscendCostItemCount());
        PlayerBags candidateBags = null;
        List<Bag.Drawn> drawn = List.of();
        if (costItemId != 0 && costItemCount > 0L) {
            if (bags == null) {
                return failAscend(player, reqId, SERVICE_UNAVAILABLE);
            }
            if (bags.tables().hasUnknownItemSchema(costItemId)) {
                return failAscend(player, reqId, FEATURE_UNAVAILABLE);
            }
            Bag inventory = player.bags().bag(BagType.INVENTORY);
            long availableMat = transferable
                    ? inventory.plainTradableQuantity(costItemId)
                    : inventory.plainQuantity(costItemId);
            if (availableMat < costItemCount) {
                return failAscend(player, reqId,
                        !transferable && inventory.total(costItemId) >= costItemCount ? FEATURE_UNAVAILABLE : TIER_MATERIAL_NOT_ENOUGH);
            }
            candidateBags = PlayerBags.restore(player.bags().toState());
            candidateBags.normalize(bags.tables());
            drawn = candidateBags.bag(BagType.INVENTORY).drainPlainExact(costItemId, costItemCount, transferable).drawn();
        }
        CurrencyService.PreparedDeduction payment = null;
        if (costGold > 0L) {
            payment = transferable
                    ? currency.prepareDeduction(player, Wallet.GOLD, costGold)
                    : currency.prepareGoldPreferBindDeduction(player, costGold);
            if (payment.tipId() != 0) {
                return failAscend(player, reqId, payment.tipId());
            }
        }
        PlayerPets candidatePets = PlayerPets.restore(player.pets().toState());
        candidatePets.find(pet.petId()).commitTierAscension(currentTier + 1, reqId, currentTier);
        if (payment != null) {
            payment.commitPets(candidatePets, AssetAudit.Reason.PET_RESET, Integer.toUnsignedLong(pet.petTableId()));
        } else {
            player.pets().commitPrepared(candidatePets);
        }
        if (candidateBags != null) {
            player.bags().commitPrepared(candidateBags);
            bags.auditEquipment(player, drawn, List.of(), AssetAudit.Reason.ITEM_DESTROY, reqId,
                    "{\"operation\":\"pet_tier_ascend\"}");
        }
        log.info("宝宝灵阶突破 player={} pet_id={} tier={}->{} cost_gold={} cost_item={}x{}",
                Long.toUnsignedString(player.playerId()), Long.toUnsignedString(pet.petId()),
                currentTier, currentTier + 1, costGold, Integer.toUnsignedString(costItemId), costItemCount);
        return AscendPetTierResponse.newBuilder()
                .setErrorMessage(com.game.scene.world.SceneMessageIds.tip(OK))
                .setClientRequestId(reqId)
                .setNewTier(currentTier + 1)
                .setGold(player.wallet().balance(Wallet.GOLD))
                .setPets(buildList(player))
                .build();
    }

    private AscendPetTierResponse failAscend(ScenePlayer player, long reqId, int tipId) {
        return AscendPetTierResponse.newBuilder()
                .setErrorMessage(com.game.scene.world.SceneMessageIds.tip(tipId))
                .setClientRequestId(reqId)
                .setGold(player.wallet().balance(Wallet.GOLD))
                .setPets(buildList(player))
                .build();
    }

    // ------------------------------------------------------------------ 列表

    public static final int FREE_SQUAD_PRESET_SLOTS = 2;
    public static final int MAX_PAID_SQUAD_PRESET_SLOTS = 5;
    public static final long SQUAD_PRESET_SLOT_PRICE_DIAMOND = 60L;
    public static final int MAX_PETS_PER_SQUAD_PRESET = 3;
    static final int MAX_SQUAD_PRESET_TAG = 3;

    public int unlockedSquadSlots(ScenePlayer player) {
        int raw = player.pets().unlockedSquadPresetSlots();
        return Math.max(FREE_SQUAD_PRESET_SLOTS,
                Math.min(MAX_PAID_SQUAD_PRESET_SLOTS, raw == 0 ? FREE_SQUAD_PRESET_SLOTS : raw));
    }

    public int effectiveSquadSlots(ScenePlayer player) {
        int base = unlockedSquadSlots(player);
        long nowSec = clock.epochMillis() / 1000L;
        if (Long.compareUnsigned(player.afkPassExpiresAt(), nowSec) > 0) {
            return Math.min(MAX_PAID_SQUAD_PRESET_SLOTS, base + 1);
        }
        return base;
    }

    private static boolean isSquadSlotId(int slotId) {
        return slotId >= 1 && slotId <= MAX_PAID_SQUAD_PRESET_SLOTS;
    }

    private static boolean isSquadTag(int tag) {
        return tag >= 0 && tag <= MAX_SQUAD_PRESET_TAG;
    }

    private void fillSquadPresets(ScenePlayer player, PetListInfo.Builder list) {
        int unlocked = unlockedSquadSlots(player);
        int effective = effectiveSquadSlots(player);
        list.setUnlockedSquadPresetSlots(unlocked)
                .setEffectiveSquadPresetSlots(effective)
                .setMaxSquadPresetSlots(MAX_PAID_SQUAD_PRESET_SLOTS)
                .setNextSquadSlotPriceDiamond(unlocked < MAX_PAID_SQUAD_PRESET_SLOTS
                        ? SQUAD_PRESET_SLOT_PRICE_DIAMOND : 0L);
        for (var preset : player.pets().squadPresets().values()) {
            if (!isSquadSlotId(preset.getSlotId())) {
                continue;
            }
            var out = com.game.proto.PetSquadPresetInfo.newBuilder()
                    .setSlotId(preset.getSlotId())
                    .setTag(isSquadTag(preset.getTag()) ? preset.getTag() : 0);
            for (long petId : preset.getPetIdsList()) {
                if (player.pets().find(petId) != null) {
                    out.addPetIds(petId);
                }
            }
            list.addSquadPresets(out);
        }
    }

    private static com.game.proto.SavePetSquadPresetResponse squadPresetRejected(int tipId) {
        return com.game.proto.SavePetSquadPresetResponse.newBuilder()
                .setErrorMessage(com.game.scene.world.SceneMessageIds.tip(tipId)).build();
    }

    /**
     * 601 保存灵宠编队快捷预设（2 套免费 + 月卡期 +1 + 真实灵石解锁，最多 5 套）。战斗中与冻结中都回 1005（同基线）；
     * 要求首位出战而召唤被拒时，预设照样留着，应答带召唤的拒绝码。
     */
    public com.game.proto.SavePetSquadPresetResponse saveSquadPreset(ScenePlayer player,
                                                                     com.game.proto.SavePetSquadPresetRequest request) {
        if (checkWritable(player) != OK) {
            return squadPresetRejected(INVALID_PARAMETER);
        }
        int slotId = request.getSlotId();
        if (!isSquadSlotId(slotId) || !isSquadTag(request.getTag())) {
            return squadPresetRejected(INVALID_PARAMETER);
        }
        if (slotId > effectiveSquadSlots(player)) {
            return squadPresetRejected(PetErrorTip.pet_error.kPetSquadSlotLocked_VALUE);
        }
        List<Long> petIds = request.getPetIdsList();
        if (petIds.size() > MAX_PETS_PER_SQUAD_PRESET) {
            return squadPresetRejected(INVALID_PARAMETER);
        }
        java.util.Set<Long> seen = new java.util.HashSet<>();
        for (long petId : petIds) {
            if (player.pets().find(petId) == null) {
                return squadPresetRejected(NOT_FOUND);
            }
            if (!seen.add(petId)) {
                return squadPresetRejected(INVALID_PARAMETER);
            }
        }
        player.pets().putSquadPreset(slotId, request.getTag(), petIds);
        if (request.getSummonFirst() && !petIds.isEmpty() && player.pets().activePetId() != petIds.getFirst()) {
            int summoned = summon(player, petIds.getFirst());
            if (summoned != OK) {
                return squadPresetRejected(summoned);
            }
        }
        return com.game.proto.SavePetSquadPresetResponse.newBuilder()
                .setErrorMessage(com.game.scene.world.SceneMessageIds.tip(OK))
                .setPets(buildList(player))
                .build();
    }

    public record UnlockSquadSlotOutcome(com.game.proto.UnlockPetSquadPresetSlotResponse response, boolean changed) {
    }

    /** 状态对不上或钱不够的拒绝带上权威槽数与灵石余额，客户端据此刷新后再确认（同基线）。 */
    private UnlockSquadSlotOutcome squadSlotRejected(ScenePlayer player, int unlockedSlots, int tipId) {
        return new UnlockSquadSlotOutcome(com.game.proto.UnlockPetSquadPresetSlotResponse.newBuilder()
                .setErrorMessage(com.game.scene.world.SceneMessageIds.tip(tipId))
                .setUnlockedSlots(unlockedSlots)
                .setDiamondBalance(player.wallet().balance(Wallet.DIAMOND))
                .build(), false);
    }

    /** 602 永久解锁下一套灵宠编队快捷预设槽位（3..5 套，每套 60 真实灵石，绝不扣绑石，带幂等账本）。 */
    public UnlockSquadSlotOutcome unlockSquadPresetSlot(ScenePlayer player,
                                                        com.game.proto.UnlockPetSquadPresetSlotRequest request) {
        long reqId = request.getClientRequestId();
        if (reqId == 0L) {
            return new UnlockSquadSlotOutcome(com.game.proto.UnlockPetSquadPresetSlotResponse.newBuilder()
                    .setErrorMessage(com.game.scene.world.SceneMessageIds.tip(INVALID_PARAMETER)).build(), false);
        }
        var ledger = player.clientRequestLedger();
        if (!ledger.isValid()) {
            return new UnlockSquadSlotOutcome(com.game.proto.UnlockPetSquadPresetSlotResponse.newBuilder()
                    .setErrorMessage(com.game.scene.world.SceneMessageIds.tip(SERVICE_UNAVAILABLE)).build(), false);
        }
        var fp = com.game.scene.player.PlayerClientRequestLedger.fingerprint(
                request.toBuilder().clearClientRequestId().build());
        var check = ledger.check(reqId,
                com.game.scene.player.PlayerClientRequestLedger.KIND_UNLOCK_PET_SQUAD_PRESET_SLOT, fp);
        if (check.verdict() == com.game.scene.player.PlayerClientRequestLedger.Verdict.MISMATCH) {
            return new UnlockSquadSlotOutcome(com.game.proto.UnlockPetSquadPresetSlotResponse.newBuilder()
                    .setErrorMessage(com.game.scene.world.SceneMessageIds.tip(INVALID_PARAMETER)).build(), false);
        }
        if (check.verdict() == com.game.scene.player.PlayerClientRequestLedger.Verdict.REPLAY) {
            return new UnlockSquadSlotOutcome(com.game.proto.UnlockPetSquadPresetSlotResponse.newBuilder()
                    .setErrorMessage(com.game.scene.world.SceneMessageIds.tip(OK))
                    .setReplayed(true)
                    .setUnlockedSlots(check.record().getPetSquadUnlockedSlots())
                    .setSpentDiamond(check.record().getPetSquadSpentDiamond())
                    .setDiamondBalance(player.wallet().balance(Wallet.DIAMOND))
                    .setPets(buildList(player))
                    .build(), false);
        }
        if (checkWritable(player) != OK) {
            return new UnlockSquadSlotOutcome(com.game.proto.UnlockPetSquadPresetSlotResponse.newBuilder()
                    .setErrorMessage(com.game.scene.world.SceneMessageIds.tip(INVALID_PARAMETER)).build(), false);
        }
        int curUnlocked = unlockedSquadSlots(player);
        if (curUnlocked >= MAX_PAID_SQUAD_PRESET_SLOTS) {
            return squadSlotRejected(player, curUnlocked, PetErrorTip.pet_error.kPetSquadMaxSlotsReached_VALUE);
        }
        if (request.getExpectedUnlockedSlots() != curUnlocked
                || request.getExpectedPriceDiamond() != SQUAD_PRESET_SLOT_PRICE_DIAMOND) {
            return squadSlotRejected(player, curUnlocked, PetErrorTip.pet_error.kPetSquadPriceChanged_VALUE);
        }
        Wallet.Change deducted = currency.deduct(player, Wallet.DIAMOND, SQUAD_PRESET_SLOT_PRICE_DIAMOND,
                AssetAudit.Reason.PET_SQUAD_SLOT_UNLOCK, reqId);
        if (!deducted.ok()) {
            return squadSlotRejected(player, curUnlocked, deducted.tipId());
        }
        int nextUnlocked = curUnlocked + 1;
        player.pets().setUnlockedSquadPresetSlots(nextUnlocked);
        ledger.remember(com.game.player.store.state.ClientRequestRecordState.newBuilder()
                .setKey(reqId)
                .setKind(com.game.scene.player.PlayerClientRequestLedger.KIND_UNLOCK_PET_SQUAD_PRESET_SLOT)
                .setFingerprint(fp)
                .setPetSquadUnlockedSlots(nextUnlocked)
                .setPetSquadSpentDiamond(SQUAD_PRESET_SLOT_PRICE_DIAMOND));
        return new UnlockSquadSlotOutcome(com.game.proto.UnlockPetSquadPresetSlotResponse.newBuilder()
                .setErrorMessage(com.game.scene.world.SceneMessageIds.tip(OK))
                .setReplayed(false)
                .setUnlockedSlots(nextUnlocked)
                .setSpentDiamond(SQUAD_PRESET_SLOT_PRICE_DIAMOND)
                .setDiamondBalance(player.wallet().balance(Wallet.DIAMOND))
                .setPets(buildList(player))
                .build(), true);
    }

    /** 面板全量（客户端零配表：维度名 / 说明 / 上限 / 剩余点 / 资质 / 成长率都在这里）。 */
    public PetListInfo buildList(ScenePlayer player) {
        PlayerPets pets = player.pets();
        PetListInfo.Builder list = PetListInfo.newBuilder()
                .setActivePetId(pets.activePetId())
                .setMaxPets((int) tables.maxPets());
        fillSquadPresets(player, list);
        if (tables.hasRule()) {
            list.setRenameCostGold(tables.renameCostGold());
        }
        AttributePoolTable pool = tables.pool();
        if (pool == null) {
            return list.build();
        }
        for (Pet pet : pets.pets()) {
            list.addPets(info(player, pets, pet, pool));
        }
        return list.build();
    }

    private PetInfo info(ScenePlayer player, PlayerPets pets, Pet pet, AttributePoolTable pool) {
        long level = effectiveLevel(pet);
        PetInfo.Builder info = PetInfo.newBuilder()
                .setPetId(pet.petId())
                .setPetTableId(pet.petTableId())
                .setLevel((int) level)
                .setIsActive(pets.activePetId() == pet.petId())
                .setPoolId(pool.getId());
        PetTable row = tables.pet(pet.petTableId());
        int tierId = pet.cultivationTier() != 0 ? pet.cultivationTier() : row == null ? 0 : row.getCultivationTier();
        info.setCultivationTier(tierId);
        var tier = tables.tier(tierId);
        if (tier != null) info.setCultivationArtKey(tier.getArtKey());
        if (PetEntries.enabled(tables)) info.setEntries(PetEntries.info(tables, pet));
        fillTierAscension(player, pet, row, info);
        info.setName(pet.name());   // 只发玩家起的名；没起过为空，物种名由客户端按 pet_table_id 查表
        if (row != null) {
            info.setQuality(row.getQuality()).setModelId(row.getModelId());
            info.addAllSkillTableIds(tables.skills.petSkills(pet, row).keySet());
        }
        int resolvedCosmeticId = resolvePetCosmeticId(player, pet);
        if (resolvedCosmeticId != 0) {
            var cosmetic = tables.petCosmetic(resolvedCosmeticId);
            info.setCosmeticId(resolvedCosmeticId);
            if (cosmetic != null && !cosmetic.getVisualArtKey().isEmpty()) {
                info.setCosmeticArtKey(cosmetic.getVisualArtKey());
            }
        }
        PoolState state = poolState(pet);
        info.setTotalPoints((int) state.total())
                .setRemainingPoints((int) state.remaining())
                .setResetCostGold(resetCost(pet, pool, state));
        List<DimensionInput> inputs = inputs(pet);
        info.setGrowth((int) PetRules.growthPermyriad(inputs));
        for (int i = 0; i < inputs.size(); i++) {
            AttributeDimensionTable dimension = tables.dimensions().get(i);
            DimensionInput input = inputs.get(i);
            info.addDimensions(PetDimensionInfo.newBuilder()
                    .setDimensionId(dimension.getId())
                    .setPoolId(dimension.getPoolId())
                    .setAllocated((int) pet.allocated(dimension.getId()))   // 照发存储值；value 只算生效的那部分
                    .setValue(PetRules.dimensionValue(input, level))
                    .setCap(pool.getDimensionCap())
                    .setSort(dimension.getSort())
                    .setAptitude((int) input.aptitude()));
        }
        PetDerivedInfo.Builder derivedInfo = PetDerivedInfo.newBuilder();
        if (row != null) {
            Derived derived = derived(pet, row);
            derivedInfo.setMaxHealth(derived.maxHealth()).setMaxMana(derived.maxMana())
                    .setPhysicalAttack(derived.physicalAttack()).setMagicAttack(derived.magicAttack())
                    .setSpeed(derived.speed()).setDefense(derived.defense());
        }
        derivedInfo.setHealth(pet.health()).setMana(pet.mana());
        return info.setDerived(derivedInfo).build();
    }

    private int resolvePetCosmeticId(ScenePlayer player, Pet pet) {
        int cosmeticId = pet.cosmeticId();
        if (cosmeticId <= 0) {
            return 0;
        }
        var cosmetic = tables.petCosmetic(cosmeticId);
        if (cosmetic == null || !player.appearance().isPetCosmeticOwned(cosmeticId - 1)) {
            return 0;
        }
        if (cosmetic.getTargetPetTableId() != 0 && cosmetic.getTargetPetTableId() != pet.petTableId()) {
            return 0;
        }
        return cosmeticId;
    }

    private void fillTierAscension(ScenePlayer player, Pet pet, PetTable species, PetInfo.Builder info) {
        int currentTier = PetEntries.effectiveTier(tables, pet);
        if (Integer.compareUnsigned(currentTier, PetEntries.MAX_CULTIVATION_TIER) >= 0) {
            return;
        }
        var currentRow = tables.tier(currentTier);
        var nextRow = tables.tier(currentTier + 1);
        if (currentRow == null || nextRow == null) {
            return;
        }
        int effectiveLevel = (int) effectiveLevel(pet);
        int costItemId = currentRow.getAscendCostItemId();
        long ownedMaterial = costItemId != 0
                ? player.bags().bag(BagType.INVENTORY).total(costItemId) : 0L;
        int blockTip = 0;
        if (player.inBattle()) {
            blockTip = IN_BATTLE;
        } else if (player.frozen()) {
            blockTip = INVALID_PARAMETER;
        } else if (Integer.compareUnsigned(effectiveLevel, currentRow.getAscendMinPetLevel()) < 0) {
            blockTip = TIER_LEVEL_NOT_ENOUGH;
        } else if (costItemId != 0 && ownedMaterial < Integer.toUnsignedLong(currentRow.getAscendCostItemCount())) {
            blockTip = TIER_MATERIAL_NOT_ENOUGH;
        } else if (currentRow.getAscendCostGold() != 0L
                && (currentRow.getAscendCostGold() < 0L
                || !player.wallet().canAffordGoldWithBind(currentRow.getAscendCostGold()))) {
            blockTip = GOLD_NOT_ENOUGH;
        }
        info.setNextTier(PetTierAscensionInfo.newBuilder()
                .setNextTier(nextRow.getId())
                .setNextArtKey(nextRow.getArtKey())
                .setMinPetLevel(currentRow.getAscendMinPetLevel())
                .setCostItemId(costItemId)
                .setCostItemCount(currentRow.getAscendCostItemCount())
                .setCostGold(currentRow.getAscendCostGold())
                .setBonusEntryPoints(nextRow.getBonusEntryPoints())
                .setOwnedItemCount(ownedMaterial)
                .setCanAscend(blockTip == 0)
                .setBlockTipId(blockTip));
    }

    // ------------------------------------------------------------------ 写操作

    /** 出战（同时只能一只；max_pets 管的是携带量）。 */
    public int summon(ScenePlayer player, long petId) {
        int writable = checkWritable(player);
        if (writable != OK) {
            return writable;
        }
        PlayerPets pets = player.pets();
        Pet pet = pets.find(petId);
        if (pet == null) {
            return NOT_FOUND;
        }
        if (pets.activePetId() == petId) {
            return ALREADY_ACTIVE;
        }
        PetTable row = tables.pet(pet.petTableId());
        if (row == null) {
            return TABLE_ROW_MISSING;
        }
        if (ownerLevel(player) < Integer.toUnsignedLong(row.getUnlockLevel()) || ownerLevel(player) < effectiveLevel(pet)) {
            return OWNER_LEVEL_NOT_ENOUGH;
        }
        pets.setActivePetId(petId);
        log.info("宝宝出战 player={} pet_id={}", player.playerId(), Long.toUnsignedString(petId));
        return OK;
    }

    public int recall(ScenePlayer player) {
        int writable = checkWritable(player);
        if (writable != OK) {
            return writable;
        }
        PlayerPets pets = player.pets();
        if (pets.activePetId() == 0) {
            return NOT_ACTIVE;
        }
        log.info("宝宝收回 player={} pet_id={}", player.playerId(), Long.toUnsignedString(pets.activePetId()));
        pets.setActivePetId(0);
        return OK;
    }

    /**
     * 确认加点：{@code target} 是该宝宝的「目标已分配」（全量、幂等；缺省维度视为不变），校验同角色（按维度号升序判第一处违规）。
     */
    public int allocate(ScenePlayer player, long petId, Map<Integer, Long> target) {
        int writable = checkWritable(player);
        if (writable != OK) {
            return writable;
        }
        if (tables.pool() == null) {
            return INVALID_TABLE_DATA;
        }
        Pet pet = player.pets().find(petId);
        if (pet == null) {
            return NOT_FOUND;
        }
        PetTable row = tables.pet(pet.petTableId());
        if (row == null) {
            return TABLE_ROW_MISSING;
        }
        Map<Integer, Long> current = new TreeMap<>(Integer::compareUnsigned);
        for (AttributeDimensionTable dimension : tables.dimensions()) {
            current.put(dimension.getId(), pet.allocated(dimension.getId()));
        }
        TreeMap<Integer, Long> ordered = new TreeMap<>(Integer::compareUnsigned);
        ordered.putAll(target);
        Validation validation = AttributeRules.validateAllocation(tables.poolRule(), effectiveLevel(pet), current, ordered,
                poolState(pet).remaining());
        if (validation.error() != AllocError.OK) {
            return allocError(validation.error());
        }
        Derived before = derived(pet, row);
        ordered.forEach(pet::setAllocated);
        recalculateOne(player, pet, RecalcReason.ALLOCATE, before);
        log.info("宝宝加点 player={} pet_id={} delta={}", player.playerId(), Long.toUnsignedString(petId),
                validation.delta());
        return OK;
    }

    /**
     * 洗点：清空本版本认识的维度、点数返还；先扣金币（按宝宝等级，低于免费等级或加点不生效时免费），扣失败什么都不动。
     * 不认识的键原样留着，只剩它们时回「无可洗」。
     */
    public int reset(ScenePlayer player, long petId) {
        int writable = checkWritable(player);
        if (writable != OK) {
            return writable;
        }
        AttributePoolTable pool = tables.pool();
        if (pool == null) {
            return INVALID_TABLE_DATA;
        }
        Pet pet = player.pets().find(petId);
        if (pet == null) {
            return NOT_FOUND;
        }
        PetTable row = tables.pet(pet.petTableId());
        if (row == null) {
            return TABLE_ROW_MISSING;
        }
        PoolState state = poolState(pet);
        if (state.knownUsed() == 0) {
            return NOTHING_TO_CHANGE;
        }
        int paid = payGold(player, resetCost(pet, pool, state), AssetAudit.Reason.PET_RESET);
        if (paid != OK) {
            return paid;
        }
        if (!state.effective()) {
            log.warn("[PlayerPet] metric=allocation_reset_free_ineffective player_id={} pet_id={} state={} dimension_cap={}",
                    Long.toUnsignedString(player.playerId()), Long.toUnsignedString(petId), state, pool.getDimensionCap());
        }
        Derived before = derived(pet, row);
        for (AttributeDimensionTable dimension : tables.dimensions()) {
            pet.setAllocated(dimension.getId(), 0);
        }
        recalculateOne(player, pet, RecalcReason.RESET, before);
        log.info("宝宝洗点 player={} pet_id={}", player.playerId(), Long.toUnsignedString(petId));
        return OK;
    }

    /**
     * 这个种类的自动加点方案：按 {@code Pet.auto_plan_id} 取（法系种类配法系方案，不然推荐加点的宝宝法攻为 0），没配用宝宝池的通用方案；
     * 配了却不是宝宝池的行是坏表，记错误并退回通用方案（同基线）。
     */
    private AttributeAutoPlanTable autoPlanFor(int petTableId) {
        PetTable species = tables.pet(petTableId);
        if (species != null && species.getAutoPlanId() != 0) {
            AttributeAutoPlanTable plan = tables.poolPlan(species.getAutoPlanId());
            if (plan != null) {
                return plan;
            }
            log.error("[PlayerPet] Species auto plan is not a pet pool plan; using the generic plan: pet_table_id={} auto_plan_id={}",
                    Integer.toUnsignedString(petTableId), Integer.toUnsignedString(species.getAutoPlanId()));
        }
        return tables.autoPlan();
    }

    /** 自动加点：按种类的方案算建议「目标已分配」，只算不落（不过写闸，同基线）。 */
    public Suggestion autoAllocate(ScenePlayer player, long petId) {
        if (tables.pool() == null) {
            return new Suggestion(INVALID_TABLE_DATA, Map.of());
        }
        Pet pet = player.pets().find(petId);
        if (pet == null) {
            return new Suggestion(NOT_FOUND, Map.of());
        }
        AttributeAutoPlanTable plan = autoPlanFor(pet.petTableId());
        if (plan == null || plan.getDimensionCount() == 0) {
            return new Suggestion(NO_AUTO_PLAN, Map.of());
        }
        TreeMap<Integer, Long> suggested = new TreeMap<>(Integer::compareUnsigned);
        for (AttributeDimensionTable dimension : tables.dimensions()) {
            suggested.put(dimension.getId(), pet.allocated(dimension.getId()));
        }
        List<Integer> order = new ArrayList<>();
        List<Long> weights = new ArrayList<>();
        for (int i = 0; i < plan.getDimensionCount(); i++) {
            int dimensionId = plan.getDimension(i);
            if (!suggested.containsKey(dimensionId)) {
                continue;
            }
            order.add(dimensionId);
            weights.add(i < plan.getWeightCount() ? Integer.toUnsignedLong(plan.getWeight(i)) : 1L);
        }
        long remaining = poolState(pet).remaining();
        if (remaining == 0) {
            return new Suggestion(NOTHING_TO_CHANGE, Map.of());
        }
        AttributeRules.distributePoints(tables.poolRule(), order, weights, remaining, suggested);
        return new Suggestion(OK, suggested);
    }

    /** 改名纯前置检查（不扣金币、不改名）：供接入内容安全服务前在逻辑线程快速挡掉非法输入与余额不足。 */
    public int checkRename(ScenePlayer player, long petId, String name) {
        int writable = checkWritable(player);
        if (writable != OK) {
            return writable;
        }
        if (!NameRules.isValidDisplayName(name, tables.nameMaxLen())) {
            return NAME_INVALID;
        }
        Pet pet = player.pets().find(petId);
        if (pet == null) {
            return NOT_FOUND;
        }
        // 只比已存的自定义名：物种名随客户端语种显示，服务端不拿某一种语言的表文字当基准。
        if (pet.name().equals(name)) {
            return NOTHING_TO_CHANGE;
        }
        long cost = tables.renameCostGold();
        if (cost > 0 && !player.wallet().canAffordGoldWithBind(cost)) {
            return GOLD_NOT_ENOUGH;
        }
        return OK;
    }

    /** 改名：名字非法 26007 → 找宝宝 → 名字没变 26015（不收钱）→ 扣改名金币 → 改。 */
    public int rename(ScenePlayer player, long petId, String name) {
        int precheck = checkRename(player, petId, name);
        if (precheck != OK) {
            return precheck;
        }
        Pet pet = player.pets().find(petId);
        int paid = payGold(player, tables.renameCostGold(), AssetAudit.Reason.PET_RENAME);
        if (paid != OK) {
            return paid;
        }
        pet.rename(name);
        return OK;
    }

    /** 绛铃：新角色进场景一次性起步首宠模板 ID（对齐 C++ PetSystem::kStarterPetTableId）。 */
    public static final int STARTER_PET_TABLE_ID = 6;

    /** 起步首宠发放判定结果。 */
    public enum StarterGrantResult { SKIPPED, MARKED_EXISTING, GRANTED }

    /**
     * 新角色进场景一次性起步绛铃发放（对齐 C++ {@code PetSystem::EnsureStarterPetGranted}）：
     * <ul>
     *   <li>冻结中、数据含未知字段或已标记 {@code starter_pet_granted} → 直接跳过；</li>
     *   <li>已有宝宝的老号 → 保留原宠、仅置位标记（防止召回/放生后误补发）；</li>
     *   <li>无宠且未领过的角色 → 自动发放 1 只绛铃并设为出战宠、置位标记。</li>
     * </ul>
     */
    public StarterGrantResult ensureStarterPetGranted(ScenePlayer player) {
        if (player.frozen() || player.inBattle()) {
            return StarterGrantResult.SKIPPED;
        }
        PlayerPets pets = player.pets();
        if (!pets.acquisitionStateValid() || pets.starterPetGranted()) {
            return StarterGrantResult.SKIPPED;
        }
        if (pets.size() > 0) {
            pets.markStarterPetGranted();
            return StarterGrantResult.MARKED_EXISTING;
        }
        PetTable row = tables.pet(STARTER_PET_TABLE_ID);
        if (row == null || tables.pool() == null) {
            log.warn("起步首宠跳过：缺少宝宝表行或宝宝池 pet_table_id={} player={}", STARTER_PET_TABLE_ID,
                    Long.toUnsignedString(player.playerId()));
            return StarterGrantResult.SKIPPED;
        }
        long[] minted = guids.tryMint(1);
        if (minted == null) {
            log.warn("起步首宠延迟：全服号源暂不可用 player={}", Long.toUnsignedString(player.playerId()));
            return StarterGrantResult.SKIPPED;
        }
        Pet starter = newPet(player, row, minted[0]);
        pets.add(starter);
        pets.setActivePetId(starter.petId());
        pets.markStarterPetGranted();
        log.info("自动发放起步首宠并出战 player={} pet_id={} pet_table_id={}", Long.toUnsignedString(player.playerId()),
                Long.toUnsignedString(starter.petId()), STARTER_PET_TABLE_ID);
        return StarterGrantResult.GRANTED;
    }

    /** GM 发放（基线 GrantPet）：铸号、掷资质、按主人等级定级、满血满蓝出生。 */
    public Grant grant(ScenePlayer player, int petTableId) {
        int writable = checkWritable(player);
        if (writable != OK) {
            return new Grant(writable, 0);
        }
        PetTable row = tables.pet(petTableId);
        if (row == null) {
            return new Grant(TABLE_ROW_MISSING, 0);
        }
        if (tables.pool() == null) {
            return new Grant(INVALID_TABLE_DATA, 0);
        }
        PlayerPets pets = player.pets();
        boolean exclusive = isExclusiveGiftSpecies(petTableId);
        if (exclusive ? !hasExclusiveGiftSlot(pets, petTableId) : !hasNormalPetSlot(pets)) {
            return new Grant(SLOT_FULL, 0);
        }
        long[] minted = guids.tryMint(1);
        if (minted == null) {
            log.error("铸宝宝号失败（全服号源不可用） player={}", player.playerId());
            return new Grant(ID_GENERATE_FAILED, 0);
        }
        Pet pet = newPet(player, row, minted[0]);
        pets.add(pet);
        log.info("发放宝宝 player={} pet_id={} pet_table_id={} level={}", player.playerId(),
                Long.toUnsignedString(pet.petId()), Integer.toUnsignedString(petTableId), pet.level());
        return new Grant(OK, pet.petId());
    }

    private Pet newPet(ScenePlayer player, PetTable row, long petId) {
        Pet pet = new Pet(petId, row.getId(),
                PetRules.effectiveLevel(ownerLevel(player), Integer.toUnsignedLong(row.getLevelCap())),
                clock.epochMillis() / 1000);
        pet.setCultivationTier(row.getCultivationTier());
        List<AttributeDimensionTable> dimensions = tables.dimensions();
        for (int i = 0; i < dimensions.size(); i++) {
            pet.setAptitude(dimensions.get(i).getId(), rollAptitude(row, i));
        }
        Derived derived = derived(pet, row);
        pet.setHealth(derived.maxHealth());
        pet.setMana(derived.maxMana());
        return pet;
    }

    public long nextPurchaseSequence(ScenePlayer player) {
        long sequence = player.pets().lastPurchaseSequence();
        return sequence == -1L ? 0 : sequence + 1;
    }

    public GetPetShopResponse shop(ScenePlayer player) {
        var response = GetPetShopResponse.newBuilder();
        if (!player.pets().acquisitionStateValid()) {
            return response.setErrorMessage(com.game.scene.world.SceneMessageIds.tip(
                    CommonErrorTip.common_error.kServiceUnavailable_VALUE)).build();
        }
        if (tables.pool() == null || !tables.pool().getUnknownFields().asMap().isEmpty()) {
            return response.setErrorMessage(com.game.scene.world.SceneMessageIds.tip(INVALID_TABLE_DATA)).build();
        }
        for (PetTable row : tables.shopRows()) {
            response.addOffers(PetShopOffer.newBuilder().setPetTableId(row.getId())
                    .setModelId(row.getModelId()).setUnlockLevel(row.getUnlockLevel()).setPriceGold(row.getShopPriceGold()));
        }
        return response.setGold(player.wallet().balance(Wallet.GOLD))
                .setNextPurchaseSequence(nextPurchaseSequence(player)).build();
    }

    /** 成功的同序号同参数重试复用持久回执，报价变化必须重新查询。 */
    public Grant buy(ScenePlayer player, int petTableId, long sequence, long priceGold) {
        int writable = checkWritable(player);
        if (writable != OK) return new Grant(writable, 0);
        PlayerPets current = player.pets();
        if (!current.acquisitionStateValid()) return new Grant(CommonErrorTip.common_error.kServiceUnavailable_VALUE, 0);
        if (sequence == 0) return new Grant(INVALID_PARAMETER, 0);
        if (sequence == current.lastPurchaseSequence()) {
            if (petTableId != current.lastPurchasePetTableId() || priceGold != current.lastPurchasePriceGold())
                return new Grant(INVALID_PARAMETER, 0);
            return new Grant(current.lastPurchasePetId() != 0 ? OK : CommonErrorTip.common_error.kServiceUnavailable_VALUE,
                    current.lastPurchasePetId());
        }
        if (sequence != nextPurchaseSequence(player)) return new Grant(INVALID_PARAMETER, 0);
        PetTable row = tables.pet(petTableId);
        if (row == null) return new Grant(TABLE_ROW_MISSING, 0);
        if (!row.getUnknownFields().asMap().isEmpty()) return new Grant(INVALID_TABLE_DATA, 0);
        if (row.getAcquisitionTier() != 0 || row.getShopPriceGold() == 0
                || row.getTransferPolicy() != 0 || row.getExclusiveGiftSlots() > 0)
            return new Grant(CommonErrorTip.common_error.kFeatureUnavailable_VALUE, 0);
        if (priceGold != row.getShopPriceGold()) return new Grant(INVALID_PARAMETER, 0);
        if (priceGold < 0 || tables.pool() == null || !tables.pool().getUnknownFields().asMap().isEmpty())
            return new Grant(INVALID_TABLE_DATA, 0);
        if (ownerLevel(player) < Integer.toUnsignedLong(row.getUnlockLevel())) return new Grant(OWNER_LEVEL_NOT_ENOUGH, 0);
        if (!hasNormalPetSlot(current)) return new Grant(SLOT_FULL, 0);
        // 可交易宠物商店直购严禁消耗绑定银两（防激励视频等绑定产出洗白为可交易宠物）
        if (player.wallet().balance(Wallet.GOLD) < priceGold)
            return new Grant(GOLD_NOT_ENOUGH, 0);
        var deduction = currency.prepareDeduction(player, Wallet.GOLD, priceGold);
        if (deduction.tipId() != 0) return new Grant(deduction.tipId(), 0);
        long[] minted = guids.tryMint(1);
        if (minted == null) return new Grant(ID_GENERATE_FAILED, 0);
        Pet pet = newPet(player, row, minted[0]);
        PlayerPets candidate = PlayerPets.restore(current.toState());
        candidate.add(pet);
        candidate.recordPurchase(sequence, petTableId, pet.petId(), priceGold);
        deduction.commitPets(candidate, pet.petId());
        return new Grant(OK, pet.petId());
    }

    public int availableCaptureSlots(ScenePlayer player) {
        if (!player.pets().acquisitionStateValid() || tables.pool() == null
                || !tables.pool().getUnknownFields().asMap().isEmpty()) return 0;
        return (int) Math.max(0, Math.min(Integer.MAX_VALUE, tables.maxPets() - countNormalPets(player.pets())));
    }

    /** 完整候选由结算调用方在全部资产校验后提交。 */
    public record PreparedCaptures(int tip, List<Pet> pets) { }

    /** 专属限时活动神兽领奖候选：先分配永久 pet_id，提交前不改玩家状态。 */
    public record PreparedActivityPet(int tip, Pet pet) { }

    public PreparedActivityPet prepareExclusiveActivityPet(ScenePlayer player, int petTableId) {
        int writable = checkWritable(player);
        if (writable != OK) {
            return new PreparedActivityPet(writable, null);
        }
        PetTable row = tables.pet(petTableId);
        if (row == null || !com.game.scene.festivalbeast.FestivalBeastRules.isValidRewardPetRow(row)) {
            return new PreparedActivityPet(INVALID_TABLE_DATA, null);
        }
        if (tables.pool() == null) {
            return new PreparedActivityPet(INVALID_TABLE_DATA, null);
        }
        if (!hasExclusiveGiftSlot(player.pets(), petTableId)) {
            return new PreparedActivityPet(SLOT_FULL, null);
        }
        long[] minted = guids.tryMint(1);
        if (minted == null) {
            log.error("铸活动专属神兽号失败（全服号源不可用） player={} pet_table_id={}",
                    Long.toUnsignedString(player.playerId()), Integer.toUnsignedString(petTableId));
            return new PreparedActivityPet(ID_GENERATE_FAILED, null);
        }
        Pet pet = newPet(player, row, minted[0]);
        return new PreparedActivityPet(OK, pet);
    }

    public void commitPreparedActivityPet(ScenePlayer player, Pet pet) {
        if (pet == null || pet.petId() == 0) {
            throw new IllegalArgumentException("invalid activity pet candidate");
        }
        player.pets().add(pet);
        log.info("发放专属活动神兽 player={} pet_id={} pet_table_id={} level={}",
                Long.toUnsignedString(player.playerId()), Long.toUnsignedString(pet.petId()),
                Integer.toUnsignedString(pet.petTableId()), pet.level());
    }

    public PreparedCaptures prepareCapturedPets(ScenePlayer player, List<Integer> tableIds) {
        if (tableIds.isEmpty()) return new PreparedCaptures(OK, List.of());
        if (!player.pets().acquisitionStateValid())
            return new PreparedCaptures(CommonErrorTip.common_error.kServiceUnavailable_VALUE, List.of());
        if (tables.pool() == null || !tables.pool().getUnknownFields().asMap().isEmpty())
            return new PreparedCaptures(INVALID_TABLE_DATA, List.of());
        if (tableIds.size() > availableCaptureSlots(player)) return new PreparedCaptures(SLOT_FULL, List.of());
        for (int id : tableIds) {
            PetTable row = tables.pet(id);
            if (row == null) return new PreparedCaptures(TABLE_ROW_MISSING, List.of());
            if (!row.getUnknownFields().asMap().isEmpty()) return new PreparedCaptures(INVALID_TABLE_DATA, List.of());
            if (row.getAcquisitionTier() != 0 || row.getTransferPolicy() != 0 || row.getExclusiveGiftSlots() > 0)
                return new PreparedCaptures(CommonErrorTip.common_error.kFeatureUnavailable_VALUE, List.of());
            if (ownerLevel(player) < Integer.toUnsignedLong(row.getUnlockLevel()))
                return new PreparedCaptures(OWNER_LEVEL_NOT_ENOUGH, List.of());
        }
        long[] minted = guids.tryMint(tableIds.size());
        if (minted == null) return new PreparedCaptures(ID_GENERATE_FAILED, List.of());
        List<Pet> candidates = new ArrayList<>();
        for (int i = 0; i < tableIds.size(); i++) candidates.add(newPet(player, tables.pet(tableIds.get(i)), minted[i]));
        return new PreparedCaptures(OK, List.copyOf(candidates));
    }

    public void commitCapturedPets(ScenePlayer player, PreparedCaptures prepared) {
        if (prepared.tip() != OK) throw new IllegalArgumentException("invalid capture candidate");
        for (Pet pet : prepared.pets()) player.pets().add(pet);
    }

    /**
     * 资质：第 i 个宝宝维度在 [aptitude_min[i], aptitude_max[i]] 闭区间独立随机。两边都缺配 → 基准 10000；
     * 单边缺配 → 取另一边的定值（0 资质等于这一维完全不产出，不会是策划想要的）；配反了交换。
     */
    private long rollAptitude(PetTable row, int index) {
        long low = index < row.getAptitudeMinCount() ? Integer.toUnsignedLong(row.getAptitudeMin(index))
                : PetRules.APTITUDE_BASE;
        long high = index < row.getAptitudeMaxCount() ? Integer.toUnsignedLong(row.getAptitudeMax(index))
                : PetRules.APTITUDE_BASE;
        if (low == 0 && high == 0) {
            low = PetRules.APTITUDE_BASE;
            high = PetRules.APTITUDE_BASE;
        } else if (low == 0) {
            low = high;
        } else if (high == 0) {
            high = low;
        }
        if (low > high) {
            long swap = low;
            low = high;
            high = swap;
        }
        return low == high ? low : random.nextLong(low, high + 1);
    }

    // ------------------------------------------------------------------ 回合制战斗（scene-battle-spec §5、§7.14）

    /**
     * 出战宝宝的战斗快照（基线 {@code PetSystem::BuildBattleSnapshot}，{@code pet.cpp:867-912}）：没有出战宝宝、宝宝找不到、缺表行或缺池（WARN）、
     * 宝宝气血为 0（死宝宝不参战）→ 空表；否则恰好一只。属性按现算的二级属性：{@code base_attributes} 只填气血（夹到上限）、法力（上限 &gt; 0 才夹）、
     * 速度；技能按宝宝主体、等级和生效重数投影，主动可施放列表与开场被动的重数分别下发。
     */
    public List<BattlePetSnapshot> buildBattleSnapshot(ScenePlayer player) {
        PlayerPets pets = player.pets();
        long activeId = pets.activePetId();
        if (activeId == 0) {
            return List.of();
        }
        Pet pet = pets.find(activeId);
        if (pet == null) {
            return List.of();
        }
        BattlePetSnapshot snap = buildSingleBattleSnapshot(player, pet, false);
        return snap == null ? List.of() : List.of(snap);
    }

    /** 论剑 V3 战前备战备用宝宝快照列表（排除当前首发 petId，按拥有顺序最多返回 maxCount 只）。 */
    public List<BattlePetSnapshot> buildStandbyBattleSnapshots(ScenePlayer player, long excludePetId,
                                                               int maxCount, boolean fullResources) {
        if (maxCount <= 0 || tables.pool() == null) {
            return List.of();
        }
        List<BattlePetSnapshot> out = new ArrayList<>();
        for (Pet pet : player.pets().pets()) {
            if (out.size() >= maxCount) {
                break;
            }
            if (pet.petId() == 0 || pet.petId() == excludePetId) {
                continue;
            }
            BattlePetSnapshot snap = buildSingleBattleSnapshot(player, pet, fullResources);
            if (snap != null) {
                out.add(snap);
            }
        }
        return out;
    }

    private BattlePetSnapshot buildSingleBattleSnapshot(ScenePlayer player, Pet pet, boolean fullResources) {
        PetTable row = tables.pet(pet.petTableId());
        if (row == null || tables.pool() == null) {
            log.warn("宝宝缺种类行或宝宝池，不带进战斗 player={} pet_id={} pet_table_id={}", Long.toUnsignedString(player.playerId()),
                    Long.toUnsignedString(pet.petId()), Integer.toUnsignedString(pet.petTableId()));
            return null;
        }
        int effectiveLevel = ClassSkillCatalog.petLevel(pet, row);
        if (ownerLevel(player) < Integer.toUnsignedLong(effectiveLevel)) {
            return null;
        }
        if (!fullResources && pet.health() == 0) {
            return null;
        }
        Derived derived = derived(pet, row);
        long health = fullResources ? derived.maxHealth() : Math.min(pet.health(), derived.maxHealth());
        long mana = fullResources ? derived.maxMana()
                : (derived.maxMana() > 0 ? Math.min(pet.mana(), derived.maxMana()) : pet.mana());
        var snapshot = BattlePetSnapshot.newBuilder()
                .setPetId(pet.petId())
                .setOwnerPlayerId(player.playerId())
                .setPetName(pet.name())   // 只带玩家起的名，战斗端为空时按 pet_table_id 发 Pet 表令牌
                .setPetTableId(pet.petTableId())
                .setLevel(effectiveLevel)
                .setBaseAttributes(BaseAttributesComp.newBuilder().setHealth(health).setMana(mana).setSpeed(derived.speed()))
                .setMaxHealth(derived.maxHealth())
                .setMaxMana(derived.maxMana())
                .setPhysicalAttack(derived.physicalAttack())
                .setMagicAttack(derived.magicAttack())
                .setDefense(derived.defense());
        if (PetEntries.enabled(tables)) snapshot.setPetCultivation(PetEntries.info(tables, pet).getEffects());
        int resolvedCosmeticId = resolvePetCosmeticId(player, pet);
        if (resolvedCosmeticId != 0) {
            var cosmetic = tables.petCosmetic(resolvedCosmeticId);
            snapshot.setCosmeticId(resolvedCosmeticId);
            if (cosmetic != null && !cosmetic.getVisualArtKey().isEmpty()) {
                snapshot.setCosmeticArtKey(cosmetic.getVisualArtKey());
            }
        }
        tables.skills.petSkills(pet, row).forEach((id, rank) -> {
            var skill = tables.skills.row(id);
            if (BattleRules.isTurnBattleCastableSkill(skill)) snapshot.addSkillTableIds(id);
            if (skill.getBattleModel() == 1) snapshot.putSkillRanks(id, rank);
        });
        return snapshot.build();
    }

    /**
     * 战斗结算回写宝宝（基线 {@code PetSystem::ApplyBattleSettlement}，{@code pet.cpp:914-941}）：找不到 pet_id → WARN 忽略；缺表行 / 缺池 → 静默跳过；
     * 气血按现算上限夹，法力上限 &gt; 0 才夹；{@code is_dead} 或夹后气血为 0 → 回满（气血、法力回到上限）。
     * <b>不经过 {@link #checkWritable}</b>（结算应用时战斗冻结还没摘，§7.11 f 步）。推 184 由调用方做（有条目时一次）。
     */
    public void applyBattleSettlement(ScenePlayer player, List<BattlePetSettlementData> entries) {
        PlayerPets pets = player.pets();
        for (BattlePetSettlementData entry : entries) {
            Pet pet = pets.find(entry.getPetId());
            if (pet == null) {
                log.warn("战斗结算里的宝宝不在玩家名下，忽略 player={} pet_id={}", Long.toUnsignedString(player.playerId()),
                        Long.toUnsignedString(entry.getPetId()));
                continue;
            }
            PetTable row = tables.pet(pet.petTableId());
            if (row == null || tables.pool() == null) {
                continue;
            }
            Derived derived = derived(pet, row);
            long settled = entry.getHealth() < 0 ? Long.MAX_VALUE : entry.getHealth();
            long settledMana = entry.getMana() < 0 ? Long.MAX_VALUE : entry.getMana();
            long health = Math.min(settled, derived.maxHealth());
            long mana = derived.maxMana() > 0 ? Math.min(settledMana, derived.maxMana()) : settledMana;
            if (entry.getIsDead() || health == 0) {
                health = derived.maxHealth();
                mana = derived.maxMana();
            }
            pet.setHealth(health);
            pet.setMana(mana);
        }
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 写操作统一前置（基线 CheckWritable）：跨节点换图的交出事务在途（{@link ScenePlayer#frozen()}）回 1005——客户端入口已按冻结策略
     * 收拢（scene-handoff-spec §5.9），这里是纵深防御；选目标中（RESOLVING）不冻结。回合制战斗在途回 26008（scene-battle-spec §7.13）。
     * 自动加点只算不落，不过这道闸（同基线）。战斗结算的宝宝回写（{@link #applyBattleSettlement}）不经过这里：应用时战斗冻结还没摘。
     */
    private int checkWritable(ScenePlayer player) {
        if (player.frozen()) {
            return INVALID_PARAMETER;
        }
        if (player.inBattle()) {
            metrics.battleGateReject(BattleGate.PET);
            return IN_BATTLE;
        }
        return OK;
    }

    /** 扣银两（优先消耗绑定银两，不足由流通银两补齐）：0 不扣；余额不足回 26013。 */
    private int payGold(ScenePlayer player, long cost, AssetAudit.Reason reason) {
        if (cost == 0) {
            return OK;
        }
        if (cost < 0 || !player.wallet().canAffordGoldWithBind(cost)) {
            return GOLD_NOT_ENOUGH;
        }
        Wallet.SplitDeduction change = currency.deductGoldPreferBind(player, cost, reason);
        return change.ok() ? OK : change.tipId();
    }

    private static long ownerLevel(ScenePlayer player) {
        return PlayerLevels.effective(player.level());
    }

    /**
     * 宝宝的生效等级：存储等级按本版本种类上限封顶，存储值不改（宝宝等级只升不降，调高上限后回滚、交易带入时会超出）。
     * 只有成长的只升不降比较读存储值。种类查不到时没有上限可依，按存储值。
     */
    private long effectiveLevel(Pet pet) {
        PetTable row = tables.pet(pet.petTableId());
        return row != null ? ClassSkillCatalog.petLevel(pet, row) : Math.max(1, pet.level());
    }

    private int petPoolIdOf(int dimensionId) {
        return tables.dimensions().stream().anyMatch(dimension -> dimension.getId() == dimensionId)
                ? tables.poolRule().poolId() : 0;
    }

    private PoolState poolState(Pet pet) {
        return AttributeRules.evaluatePool(tables.poolRule(), effectiveLevel(pet), pet.allocatedView(), this::petPoolIdOf);
    }

    /** 洗点金币：宝宝等级低于免费等级免费（0 = 不设免费等级）；加点不生效时也免费（那不是玩家的操作造成的）。 */
    private long resetCost(Pet pet, AttributePoolTable pool, PoolState state) {
        long freeBelow = Integer.toUnsignedLong(pool.getResetFreeBelowLevel());
        if (!state.effective() || (freeBelow > 0 && effectiveLevel(pet) < freeBelow)) {
            return 0;
        }
        return pool.getResetCostGold();
    }

    /** 表行 + 实例 → 纯规则输入，宝宝生效加点的唯一出处：加点不生效时已分配一律按 0，不认识的键不进输入。 */
    private List<DimensionInput> inputs(Pet pet) {
        boolean effective = poolState(pet).effective();
        List<DimensionInput> inputs = new ArrayList<>(tables.dimensions().size());
        for (AttributeDimensionTable dimension : tables.dimensions()) {
            long aptitude = pet.hasAptitude(dimension.getId()) ? pet.aptitude(dimension.getId()) : PetRules.APTITUDE_BASE;
            inputs.add(new DimensionInput(dimension.getId(), new Coefficients(
                    Integer.toUnsignedLong(dimension.getBasePerLevel()), dimension.getMaxHealth(), dimension.getMaxMana(),
                    dimension.getPhysicalAttack(), dimension.getMagicAttack(), dimension.getSpeed(), dimension.getDefense()),
                    effective ? pet.allocated(dimension.getId()) : 0, aptitude));
        }
        return inputs;
    }

    private Derived derived(Pet pet, PetTable row) {
        var base = PetRules.computeDerived(new BaseValues(row.getInitHealth(), row.getInitMana(), row.getInitSpeed()),
                inputs(pet), ClassSkillCatalog.petLevel(pet, row));
        var bonus = new java.util.EnumMap<PassiveStat,Double>(PassiveStat.class);
        tables.skills.petSkills(pet, row).forEach((id, rank) -> {
            var skill = tables.skills.row(id);
            if (ClassSkillCatalog.forSubject(skill, 2) && !skill.getPassiveStat().isEmpty())
                bonus.merge(ClassSkillRules.parsePassiveStat(skill.getPassiveStat()),
                        skill.getPassivePercent() * ClassSkillRules.passiveRankFactor(rank), Double::sum);
        });
        return new Derived(Math.max(1, boosted(base.maxHealth(), bonus, PassiveStat.MAX_HEALTH)),
                boosted(base.maxMana(), bonus, PassiveStat.MAX_MANA), boosted(base.physicalAttack(), bonus, PassiveStat.PHYSICAL_ATTACK),
                boosted(base.magicAttack(), bonus, PassiveStat.MAGIC_ATTACK), boosted(base.speed(), bonus, PassiveStat.SPEED),
                boosted(base.defense(), bonus, PassiveStat.DEFENSE));
    }

    /** 校验宝宝是否可从技能书永久解锁一项技能（不发生任何写入，避免半写）。 */
    public int checkCanUnlockSkillFromBook(ScenePlayer player, long petId) {
        Pet pet = player.pets().find(petId);
        if (pet == null) {
            return NOT_FOUND;
        }
        PetTable species = tables.pet(pet.petTableId());
        if (species == null || tables.pool() == null) {
            return INVALID_TABLE_DATA;
        }
        return OK;
    }

    /** 研习技能书为指定宝宝永久解锁一重技能（绝不顶掉任何已有技能）并重算属性。 */
    public int unlockSkillFromBook(ScenePlayer player, long petId, int skillTableId) {
        int err = checkCanUnlockSkillFromBook(player, petId);
        if (err != OK) {
            return err;
        }
        Pet pet = player.pets().find(petId);
        PetTable species = tables.pet(pet.petTableId());
        Derived before = derived(pet, species);
        if (pet.skillRanks().getOrDefault(skillTableId, 0) == 0) {
            pet.setSkillRank(skillTableId, 1);
        }
        recalculateOne(player, pet, RecalcReason.ALLOCATE, before);
        return OK;
    }

    /** 在候选宝宝上先重算上限和当前值，再与主人钱包一次提交。 */
    public int commitSkillUpgrade(ScenePlayer player, long petId, int skillId, int rank, long cost) {
        var candidate = PlayerPets.restore(player.pets().toState());
        var pet = candidate.find(petId);
        var species = pet == null ? null : tables.pet(pet.petTableId());
        if (species == null || tables.pool() == null) return INVALID_TABLE_DATA;
        var before = derived(pet, species);
        pet.setSkillRank(skillId, rank);
        recalculateOne(player, pet, RecalcReason.ALLOCATE, before);
        var payment = species.getTransferPolicy() == 0
                ? currency.prepareDeduction(player, Wallet.GOLD, cost)
                : currency.prepareGoldPreferBindDeduction(player, cost);
        if (payment.tipId() != 0) return payment.tipId();
        payment.commitPets(candidate, AssetAudit.Reason.SKILL_UPGRADE, Integer.toUnsignedLong(skillId));
        return OK;
    }

    private static long boosted(long amount, Map<PassiveStat,Double> bonuses, PassiveStat stat) {
        return ClassSkillRules.floorRatio(amount, 1 + bonuses.getOrDefault(stat, 0.0));
    }

    private static int allocError(AllocError error) {
        return switch (error) {
            case OK -> OK;
            case POOL_LOCKED -> OWNER_LEVEL_NOT_ENOUGH;
            case DIMENSION_NOT_IN_POOL -> DIMENSION_NOT_FOUND;
            case CANNOT_DECREASE -> POINTS_CANNOT_DECREASE;
            case CAP_EXCEEDED -> DIMENSION_CAP_EXCEEDED;
            case NOT_ENOUGH_POINTS -> POINTS_NOT_ENOUGH;
            case NOTHING_TO_CHANGE -> NOTHING_TO_CHANGE;
        };
    }
}
