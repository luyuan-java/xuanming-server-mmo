package com.game.scene.equip;

import static com.game.scene.world.SceneMessageIds.tip;

import com.game.battle.engine.WuxingExpansionRules;
import com.game.localization.ServerTextIds;
import com.game.player.store.state.EquipLoadoutSchemeState;
import com.game.player.store.state.EquipLoadoutSlotState;
import com.game.player.store.state.PlayerEquipLoadoutState;
import com.game.player.store.state.SkillLoadoutSchemeState;
import com.game.proto.EquipLoadoutLinkedOption;
import com.game.proto.EquipLoadoutLinkedPetOption;
import com.game.proto.EquipLoadoutSchemeInfo;
import com.game.proto.EquipLoadoutSlotBinding;
import com.game.proto.EquipLoadoutSlotStatus;
import com.game.proto.EquipLoadoutSlotView;
import com.game.proto.EquipLoadoutSnapshot;
import com.game.proto.EquipWuxingFormationRequest;
import com.game.proto.GetEquipLoadoutsResponse;
import com.game.proto.SaveEquipLoadoutRequest;
import com.game.proto.SaveEquipLoadoutResponse;
import com.game.proto.SwitchEquipLoadoutRequest;
import com.game.proto.SwitchEquipLoadoutResponse;
import com.game.proto.UnlockEquipLoadoutRequest;
import com.game.proto.UnlockEquipLoadoutResponse;
import com.game.scene.afkpass.AfkPassRules;
import com.game.scene.attribute.AttributeService;
import com.game.scene.bag.BagFeature;
import com.game.scene.bag.BagService;
import com.game.scene.pet.PetService;
import com.game.scene.player.Bag;
import com.game.scene.player.BagItem;
import com.game.scene.player.BagType;
import com.game.scene.player.PlayerLevels;
import com.game.scene.player.PlayerSkills;
import com.game.scene.player.Wallet;
import com.game.scene.season.SeasonService;
import com.game.scene.skill.ClassSkillService;
import com.game.scene.skill.SkillLoadoutRules;
import com.game.scene.world.SceneClock;
import com.game.scene.world.ScenePlayer;
import com.game.table.AttributeErrorTip.attribute_error;
import com.game.table.CommonErrorTip.common_error;
import com.game.table.EquipErrorTip.equip_error;
import com.game.table.EquipSlotTable;
import com.game.table.PetErrorTip.pet_error;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 装备流派方案（基线 {@code player_equip_loadout.cpp}）：一套方案只记「正式槽穿哪一件」，切换时一次换齐，并可带着切战法、加点、首发灵宠与阵法。
 *
 * <p>席位与战法、加点共用同一个数（{@link ClassSkillService#unlockedSchemesFor}）；席位到期只锁不删。装备卖掉或存进仓库后，
 * 方案里那一格显示「缺失」，切换时那一格保持原样。全部在场景逻辑线程上调用。
 */
public final class EquipLoadoutService {

    private static final Logger log = LoggerFactory.getLogger(EquipLoadoutService.class);

    private static final int INVALID_PARAMETER = common_error.kInvalidParameter_VALUE;
    private static final int SLOT_UNAVAILABLE = equip_error.kEquipLoadoutSlotUnavailable_VALUE;
    /** {@link #admit} 的结论：这个请求已经做过，照原样回成功。 */
    private static final int REPLAYED = -1;
    /** 早先单独扩容用的符。入口已退役，契约仍要报它的数量。 */
    private static final int UNLOCK_ITEM_CONFIG_ID = 3413;

    private static final int[] SKILL_SCHEME_NAMES = {
            ServerTextIds.SERVER_SKILL_SCHEME_DEFAULT_1, ServerTextIds.SERVER_SKILL_SCHEME_DEFAULT_2,
            ServerTextIds.SERVER_SKILL_SCHEME_DEFAULT_3, ServerTextIds.SERVER_SKILL_SCHEME_DEFAULT_4,
            ServerTextIds.SERVER_SKILL_SCHEME_DEFAULT_5, ServerTextIds.SERVER_SKILL_SCHEME_DEFAULT_6,
            ServerTextIds.SERVER_SKILL_SCHEME_DEFAULT_7};
    private static final int[] FORMATION_NAMES = {
            ServerTextIds.SERVER_FORMATION_TIANFU, ServerTextIds.SERVER_FORMATION_DIZAI,
            ServerTextIds.SERVER_FORMATION_FENGYANG, ServerTextIds.SERVER_FORMATION_YUNCHUI,
            ServerTextIds.SERVER_FORMATION_HUYI};

    public record SaveOutcome(SaveEquipLoadoutResponse response, boolean changed) {
    }

    /** @param petsChanged 联动换了首发灵宠，要另推一次灵宠列表 */
    public record SwitchOutcome(SwitchEquipLoadoutResponse response, boolean changed, boolean petsChanged) {
    }

    private final EquipmentService equipment;
    private final BagService bags;
    private final BagFeature views;
    private final AttributeService attributes;
    private final PetService pets;
    private final SeasonService season;
    private final SceneClock clock;

    /** @param season 没装配赛季时为 null：联动阵法按「用不了」提示 */
    public EquipLoadoutService(EquipmentService equipment, BagService bags, BagFeature views, AttributeService attributes,
                               PetService pets, SeasonService season, SceneClock clock) {
        this.equipment = equipment;
        this.bags = bags;
        this.views = views;
        this.attributes = attributes;
        this.pets = pets;
        this.season = season;
        this.clock = clock;
    }

    public GetEquipLoadoutsResponse get(ScenePlayer player) {
        return GetEquipLoadoutsResponse.newBuilder().setErrorMessage(tip(0)).setSnapshot(snapshot(player, nowSeconds())).build();
    }

    /** 保存一套方案；失败也带最新快照，客户端据此刷新。 */
    public SaveOutcome save(ScenePlayer player, SaveEquipLoadoutRequest request) {
        long nowSec = nowSeconds();
        int result = admit(player, request.getRequestId(), request.getSchemeId(), request.getStateVersion(), nowSec);
        if (result == 0) {
            result = store(player, request, nowSec);
        }
        return new SaveOutcome(SaveEquipLoadoutResponse.newBuilder()
                .setErrorMessage(tip(result == REPLAYED ? 0 : result))
                .setSnapshot(snapshot(player, nowSec))
                .setRequestId(request.getRequestId())
                .setReplayed(result == REPLAYED)
                .build(), result == 0);
    }

    /** 切到一套方案：先只读校验完整套，再一次搬齐；没存过的方案等于全脱。 */
    public SwitchOutcome switchTo(ScenePlayer player, SwitchEquipLoadoutRequest request) {
        long nowSec = nowSeconds();
        long activePetBefore = player.pets().activePetId();
        SwitchEquipLoadoutResponse.Builder reply = SwitchEquipLoadoutResponse.newBuilder().setRequestId(request.getRequestId());
        int result = admit(player, request.getRequestId(), request.getSchemeId(), request.getStateVersion(), nowSec);
        if (result == 0) {
            result = swap(player, request, nowSec, reply);
        }
        boolean replayed = result == REPLAYED;
        if (result == 0 || replayed) {
            reply.setBag(views.snapshot(player, BagType.INVENTORY)).setEquipment(views.snapshot(player, BagType.EQUIPMENT));
        }
        reply.setErrorMessage(tip(replayed ? 0 : result)).setReplayed(replayed).setSnapshot(snapshot(player, nowSec));
        return new SwitchOutcome(reply.build(), result == 0, player.pets().activePetId() != activePetBefore);
    }

    /** 单独买断装备方案位的入口：席位并进战法·加点那一套之后退役，恒拒绝，免得同一个席位收两次钱。 */
    public UnlockEquipLoadoutResponse unlock(ScenePlayer player, UnlockEquipLoadoutRequest request) {
        long nowSec = nowSeconds();
        int gate = equipment.writable(player);
        return UnlockEquipLoadoutResponse.newBuilder()
                .setErrorMessage(tip(gate != 0 ? gate : common_error.kFeatureUnavailable_VALUE))
                .setClientRequestId(request.getClientRequestId())
                .setOutcome(UnlockEquipLoadoutResponse.Outcome.REJECTED)
                .setCurrentUnlockedCount(ClassSkillService.unlockedSchemesFor(player, nowSec))
                .setSnapshot(snapshot(player, nowSec))
                .build();
    }

    /** 保存与切换共同的前置，次序同基线：请求号、同号重发、可写、席位、版本。 */
    private int admit(ScenePlayer player, String requestId, int schemeId, long stateVersion, long nowSec) {
        if (!SkillLoadoutRules.validRequestId(requestId)) {
            return INVALID_PARAMETER;
        }
        PlayerEquipLoadoutState stored = player.equipLoadout();
        if (stored.getLastRequestId().equals(requestId)) {
            return stored.getLastBaseVersion() == stateVersion && stored.getLastSchemeId() == schemeId ? REPLAYED : INVALID_PARAMETER;
        }
        int gate = equipment.writable(player);
        if (gate != 0) {
            return gate;
        }
        if (!SkillLoadoutRules.validSchemeId(schemeId, ClassSkillService.unlockedSchemesFor(player, nowSec))) {
            return equip_error.kEquipLoadoutSchemeInvalid_VALUE;
        }
        long version = SkillLoadoutRules.version(stored.getStateVersion());
        return stateVersion != version || version == -1L ? equip_error.kEquipLoadoutVersionChanged_VALUE : 0;
    }

    private int store(ScenePlayer player, SaveEquipLoadoutRequest request, long nowSec) {
        if (!SkillLoadoutRules.validRoleTag(request.getRoleTag())) {
            return INVALID_PARAMETER;
        }
        if (!request.getName().isEmpty() && !SkillLoadoutRules.validateSchemeName(request.getName())) {
            return equip_error.kEquipLoadoutNameInvalid_VALUE;
        }
        int skillScheme = request.getLinkedSkillSchemeId();
        int attributeScheme = request.getLinkedAttributeSchemeId();
        long pet = request.getLinkedPetId();
        if (skillScheme != 0 && !SkillLoadoutRules.validSchemeId(skillScheme, ClassSkillService.unlockedSchemesFor(player, nowSec))
                || attributeScheme != 0 && player.attributes().scheme(attributeScheme) == null
                || pet != 0 && player.pets().find(pet) == null
                || !WuxingExpansionRules.isValidFormationId(request.getLinkedFormationId())) {
            return INVALID_PARAMETER;
        }
        SortedMap<Integer, Long> slots;
        if (request.getCaptureCurrentEquipped()) {
            slots = worn(player);
        } else {
            slots = new TreeMap<>();
            int refusal = collectSlots(player, request.getSlotsList(), slots);
            if (refusal != 0) {
                return refusal;
            }
        }
        PlayerEquipLoadoutState stored = player.equipLoadout();
        EquipLoadoutSchemeState.Builder scheme = scheme(stored, request.getSchemeId()).toBuilder()
                .setSchemeId(request.getSchemeId())
                .setName(request.getName())
                .setRoleTag(request.getRoleTag())
                .setLinkedSkillSchemeId(skillScheme)
                .setLinkedAttributeSchemeId(attributeScheme)
                .setLinkedPetId(pet)
                .setLinkedFormationId(request.getLinkedFormationId())
                .clearSlots();
        slots.forEach((slot, guid) -> scheme.addSlots(EquipLoadoutSlotState.newBuilder().setSlot(slot).setItemGuid(guid)));
        PlayerEquipLoadoutState.Builder next = stamped(stored, request.getRequestId(), request.getSchemeId());
        int index = 0;
        while (index < next.getSchemesCount() && next.getSchemes(index).getSchemeId() != request.getSchemeId()) {
            index++;
        }
        if (index < next.getSchemesCount()) {
            next.setSchemes(index, scheme);
        } else {
            next.addSchemes(scheme);
        }
        player.setEquipLoadout(next.build());
        log.info("Equip loadout saved: player={} scheme={} slots={} capture_current={} version={}", player.playerId(),
                request.getSchemeId(), slots.size(), request.getCaptureCurrentEquipped(), Long.toUnsignedString(next.getStateVersion()));
        return 0;
    }

    /** 校验客户端逐槽点名的装备，合格的收进 {@code slots}（0 = 这一格留空，不收）。 */
    private int collectSlots(ScenePlayer player, List<EquipLoadoutSlotBinding> bindings, Map<Integer, Long> slots) {
        Bag worn = player.bags().bag(BagType.EQUIPMENT);
        for (EquipLoadoutSlotBinding binding : bindings) {
            int slot = binding.getSlot();
            long guid = binding.getItemGuid();
            if (!EquipLoadoutRules.FORMAL_SLOTS.contains(slot)) {
                return SLOT_UNAVAILABLE;
            }
            if (slots.containsKey(slot)) {
                return INVALID_PARAMETER;
            }
            if (guid != 0) {
                if (slots.containsValue(guid)) {
                    return equip_error.kEquipLoadoutDuplicateItem_VALUE;
                }
                BagItem item = worn.item(guid) != null ? worn.item(guid) : player.bags().bag(BagType.INVENTORY).item(guid);
                if (item == null) {
                    return equip_error.kEquipItemNotFound_VALUE;
                }
                if (equipment.equipmentTip(item) != 0 || !equipment.slotsFor(item, worn).contains(slot)) {
                    return SLOT_UNAVAILABLE;
                }
            }
            slots.put(slot, guid);
        }
        slots.values().removeIf(guid -> guid == 0);
        return 0;
    }

    private int swap(ScenePlayer player, SwitchEquipLoadoutRequest request, long nowSec, SwitchEquipLoadoutResponse.Builder reply) {
        PlayerEquipLoadoutState stored = player.equipLoadout();
        EquipLoadoutSchemeState scheme = scheme(stored, request.getSchemeId());
        Map<Integer, Long> wanted = new HashMap<>();
        for (EquipLoadoutSlotState slot : scheme.getSlotsList()) {
            if (!EquipLoadoutRules.FORMAL_SLOTS.contains(slot.getSlot())) {
                return SLOT_UNAVAILABLE;
            }
            if (slot.getItemGuid() == 0) {
                continue;
            }
            if (wanted.containsValue(slot.getItemGuid())) {
                return equip_error.kEquipLoadoutDuplicateItem_VALUE;
            }
            wanted.put(slot.getSlot(), slot.getItemGuid());
        }
        Bag inventory = player.bags().bag(BagType.INVENTORY);
        Bag worn = player.bags().bag(BagType.EQUIPMENT);
        EquipLoadoutRules.SwapPlan plan = EquipLoadoutRules.plan(worn(player), wanted, guid -> inventory.item(guid) != null);

        List<BagItem> leaving = new ArrayList<>();
        for (Map.Entry<Integer, Long> move : plan.incoming().entrySet()) {
            BagItem item = inventory.item(move.getValue());
            int refusal = slotTip(player, item, worn, move.getKey());
            if (refusal != 0) {
                return refusal;
            }
            leaving.add(item);
        }
        for (Map.Entry<Integer, Long> move : plan.shifted().entrySet()) {
            int refusal = slotTip(player, worn.item(move.getValue()), worn, move.getKey());
            if (refusal != 0) {
                return refusal;
            }
        }
        if (EquipmentService.heldForBattle(player, leaving)) {
            log.info("Equip loadout switch refused, equipment held for an unsettled battle: player={} scheme={}",
                    player.playerId(), request.getSchemeId());
            return SLOT_UNAVAILABLE;
        }
        for (long guid : plan.outgoing().values()) {
            if (!equipment.carriable(worn.item(guid))) {
                log.error("Equip loadout switch refused, worn item is not carriable: player={} guid={}",
                        player.playerId(), Long.toUnsignedString(guid));
                return equip_error.kEquipInternalError_VALUE;
            }
        }
        if (inventory.freeCells() < plan.extraBagCells()) {
            return SLOT_UNAVAILABLE;
        }

        Map<Long, Integer> toEquipment = new HashMap<>();
        plan.incoming().forEach((slot, guid) -> toEquipment.put(guid, slot));
        plan.shifted().forEach((slot, guid) -> toEquipment.put(guid, slot));
        Set<Integer> occupied = EquipmentService.occupiedCells(inventory, plan.incoming().values());
        Map<Long, Integer> toInventory = new HashMap<>();
        plan.outgoing().forEach((slot, guid) -> {
            // 同一个槽有新件穿上来：旧件先试新件腾出的那一格
            Long incoming = plan.incoming().get(slot);
            int cell = incoming == null ? EquipmentService.firstFreeCell(occupied) : inventory.item(incoming).slot();
            if (!occupied.add(cell)) {
                cell = EquipmentService.firstFreeCell(occupied);
                occupied.add(cell);
            }
            toInventory.put(guid, cell);
        });
        equipment.relocate(player, toEquipment, toInventory);
        if (plan.incoming().size() > plan.outgoing().size()) {
            bags.notifySpaceFreed(player);
        }

        PlayerEquipLoadoutState next = stamped(stored, request.getRequestId(), request.getSchemeId())
                .setActiveSchemeId(request.getSchemeId()).build();
        player.setEquipLoadout(next);
        if (request.getApplyLinkedSchemes()) {
            applyLinked(player, scheme, nowSec, reply);
        }
        attributes.equipmentChanged(player);
        reply.addAllMissingSlots(plan.missing());
        log.info("Equip loadout switched: player={} scheme={} equipped={} moved={} unequipped={} missing={} linked_notices={} version={}",
                player.playerId(), request.getSchemeId(), plan.incoming().size(), plan.shifted().size(), plan.outgoing().size(),
                plan.missing().size(), reply.getLinkedNoticesCount(), Long.toUnsignedString(next.getStateVersion()));
        return 0;
    }

    /** 联动的四样各切各的：哪样切不了就给一句提示，不影响已经换好的装备。 */
    private void applyLinked(ScenePlayer player, EquipLoadoutSchemeState scheme, long nowSec, SwitchEquipLoadoutResponse.Builder reply) {
        if (scheme.getLinkedSkillSchemeId() != 0) {
            String notice = ClassSkillService.switchLinkedLoadout(player, scheme.getLinkedSkillSchemeId(), nowSec);
            if (!notice.isEmpty()) {
                reply.addLinkedNotices(notice);
            }
        }
        if (scheme.getLinkedAttributeSchemeId() != 0) {
            notice(reply, switch (attributes.switchScheme(player, scheme.getLinkedAttributeSchemeId())) {
                case 0, attribute_error.kAttributeSchemeAlreadyActive_VALUE -> 0;
                case attribute_error.kAttributeSchemeSwitchCooldown_VALUE -> ServerTextIds.SERVER_LOADOUT_LINKED_ATTR_COOLDOWN;
                case attribute_error.kAttributeSchemeNotFound_VALUE -> ServerTextIds.SERVER_LOADOUT_LINKED_ATTR_NOT_FOUND;
                default -> ServerTextIds.SERVER_LOADOUT_LINKED_ATTR_UNAVAILABLE;
            });
        }
        if (scheme.getLinkedPetId() != 0) {
            notice(reply, switch (pets.summon(player, scheme.getLinkedPetId())) {
                case 0, pet_error.kPetAlreadyActive_VALUE -> 0;
                case pet_error.kPetNotFound_VALUE -> ServerTextIds.SERVER_LOADOUT_LINKED_PET_NOT_FOUND;
                case pet_error.kPetOwnerLevelNotEnough_VALUE -> ServerTextIds.SERVER_LOADOUT_LINKED_PET_LEVEL_LOW;
                default -> ServerTextIds.SERVER_LOADOUT_LINKED_PET_UNAVAILABLE;
            });
        }
        if (scheme.getLinkedFormationId() != 0) {
            boolean equipped = season != null && season.equipWuxingFormation(player, EquipWuxingFormationRequest.newBuilder()
                    .setFormationId(scheme.getLinkedFormationId()).build(), clock.epochMillis())
                    .response().getErrorMessage().getId() == 0;
            notice(reply, equipped ? 0 : ServerTextIds.SERVER_LOADOUT_LINKED_FORMATION_UNAVAILABLE);
        }
    }

    private static void notice(SwitchEquipLoadoutResponse.Builder reply, int textId) {
        if (textId != 0) {
            reply.addLinkedNotices(ServerTextIds.encode(textId));
        }
    }

    /** 这件能不能穿进这个槽；0 = 能。 */
    private int slotTip(ScenePlayer player, BagItem item, Bag worn, int slot) {
        int refusal = equipment.wearTip(player, item);
        return refusal != 0 ? refusal : equipment.slotsFor(item, worn).contains(slot) ? 0 : SLOT_UNAVAILABLE;
    }

    private static PlayerEquipLoadoutState.Builder stamped(PlayerEquipLoadoutState stored, String requestId, int schemeId) {
        long version = SkillLoadoutRules.version(stored.getStateVersion());
        return stored.toBuilder().setStateVersion(version + 1)
                .setLastRequestId(requestId).setLastBaseVersion(version).setLastSchemeId(schemeId);
    }

    /** 存着的那套方案；没存过回缺省（空方案、不联动）。 */
    private static EquipLoadoutSchemeState scheme(PlayerEquipLoadoutState stored, int schemeId) {
        return stored.getSchemesList().stream().filter(scheme -> scheme.getSchemeId() == schemeId).findFirst()
                .orElse(EquipLoadoutSchemeState.getDefaultInstance());
    }

    /** 正式槽里现在穿着的「槽 → 实例」。 */
    private static SortedMap<Integer, Long> worn(ScenePlayer player) {
        SortedMap<Integer, Long> slots = new TreeMap<>();
        for (BagItem item : player.bags().bag(BagType.EQUIPMENT).items()) {
            if (EquipLoadoutRules.FORMAL_SLOTS.contains(item.slot())) {
                slots.put(item.slot(), item.guid());
            }
        }
        return slots;
    }

    private EquipLoadoutSnapshot snapshot(ScenePlayer player, long nowSec) {
        PlayerEquipLoadoutState stored = player.equipLoadout();
        PlayerSkills skills = player.learnedSkills();
        int unlocked = ClassSkillService.unlockedSchemesFor(player, nowSec);
        long unlockItems = player.bags().bag(BagType.INVENTORY).plainQuantity(UNLOCK_ITEM_CONFIG_ID)
                - player.battleReservations().totalReserved(UNLOCK_ITEM_CONFIG_ID);
        EquipLoadoutSnapshot.Builder out = EquipLoadoutSnapshot.newBuilder()
                .setUnlockedSchemeCount(unlocked)
                .setMaxSchemeCount(SkillLoadoutRules.MAX_SCHEMES)
                // 激活的那套席位到期了也照报，不替玩家切回第一套
                .setActiveSchemeId(SkillLoadoutRules.validSchemeId(stored.getActiveSchemeId()) ? stored.getActiveSchemeId() : 1)
                .setStateVersion(SkillLoadoutRules.version(stored.getStateVersion()))
                .setUnlockItemConfigId(UNLOCK_ITEM_CONFIG_ID)
                .setUnlockItemOwned(Math.max(0L, unlockItems))
                .setDiamondBalance(player.wallet().balance(Wallet.DIAMOND))
                .setBindDiamondBalance(player.wallet().balance(Wallet.BOUND_DIAMOND))
                .setFreeSchemes(SkillLoadoutRules.freeSchemesForLevel(PlayerLevels.effective(player.level())))
                .setLightCardBonusSchemes(AfkPassRules.isActive(player.afkPassExpiresAt(), nowSec)
                        ? SkillLoadoutRules.LIGHT_CARD_BONUS_SCHEMES : 0)
                .setRentedExtraSlots(SkillLoadoutRules.activeRentedSlots(skills.rentedExtraSlots(), skills.rentExpiresAtSec(), nowSec))
                .setServerNowSec(nowSec)
                .setRentUnitPriceDiamond(SkillLoadoutRules.RENT_UNIT_PRICE_DIAMOND)
                .setRentPeriodDays(SkillLoadoutRules.RENT_PERIOD_DAYS)
                .setRentMaxRemainingDays(SkillLoadoutRules.RENT_MAX_REMAINING_DAYS);
        for (int id = 1; id <= SkillLoadoutRules.MAX_SCHEMES; id++) {
            out.addSchemes(schemeView(player, scheme(stored, id), id, id <= unlocked));
        }
        for (int id = 1; id <= unlocked; id++) {
            SkillLoadoutSchemeState scheme = skills.loadoutScheme(id);
            out.addSkillSchemes(EquipLoadoutLinkedOption.newBuilder().setSchemeId(id)
                    .setName(scheme == null || scheme.getName().isEmpty()
                            ? ServerTextIds.encode(SKILL_SCHEME_NAMES[id - 1]) : scheme.getName()));
        }
        player.attributes().schemes().forEach(scheme -> out.addAttributeSchemes(EquipLoadoutLinkedOption.newBuilder()
                .setSchemeId(scheme.id())
                .setName(scheme.name().isEmpty() ? ServerTextIds.encode(ServerTextIds.SERVER_ATTR_SCHEME_DEFAULT_FMT,
                        Integer.toUnsignedString(scheme.id())) : scheme.name())));
        long activePet = player.pets().activePetId();
        player.pets().pets().forEach(pet -> out.addPets(EquipLoadoutLinkedPetOption.newBuilder()
                .setPetId(pet.petId()).setPetTableId(pet.petTableId())
                .setName(pet.name())   // 只发玩家起的名；物种名由客户端按 pet_table_id 查表
                .setActive(pet.petId() == activePet)));
        for (int id = 1; id <= WuxingExpansionRules.MAX_FORMATION_ID; id++) {
            out.addFormations(EquipLoadoutLinkedOption.newBuilder().setSchemeId(id)
                    .setName(ServerTextIds.encode(FORMATION_NAMES[id - 1]))
                    .setRoleTag(WuxingExpansionRules.formationOf(id).element()));
        }
        return out.build();
    }

    private EquipLoadoutSchemeInfo schemeView(ScenePlayer player, EquipLoadoutSchemeState stored, int schemeId, boolean unlocked) {
        EquipLoadoutSchemeInfo.Builder out = EquipLoadoutSchemeInfo.newBuilder()
                .setSchemeId(schemeId)
                .setUnlocked(unlocked)
                .setName(stored.getName().isEmpty() ? SkillLoadoutRules.defaultSchemeName(schemeId) : stored.getName())
                .setRoleTag(stored.getRoleTag())
                .setLinkedSkillSchemeId(stored.getLinkedSkillSchemeId())
                .setLinkedAttributeSchemeId(stored.getLinkedAttributeSchemeId())
                .setLinkedPetId(stored.getLinkedPetId())
                .setLinkedFormationId(stored.getLinkedFormationId());
        Map<Integer, Long> bound = new HashMap<>();
        stored.getSlotsList().forEach(slot -> bound.put(slot.getSlot(), slot.getItemGuid()));
        int missing = 0;
        for (int slot : EquipLoadoutRules.FORMAL_SLOTS) {
            EquipLoadoutSlotView.Builder view = EquipLoadoutSlotView.newBuilder().setSlot(slot).setEquipKind(equipKind(slot));
            long guid = bound.getOrDefault(slot, 0L);
            if (guid != 0) {
                BagItem worn = player.bags().bag(BagType.EQUIPMENT).item(guid);
                BagItem item = worn != null ? worn : player.bags().bag(BagType.INVENTORY).item(guid);
                view.setItemGuid(guid);
                if (item == null) {
                    view.setStatus(EquipLoadoutSlotStatus.EQUIP_LOADOUT_SLOT_MISSING_OR_STORED);
                    missing++;
                } else {
                    view.setStatus(worn != null ? EquipLoadoutSlotStatus.EQUIP_LOADOUT_SLOT_EQUIPPED
                            : EquipLoadoutSlotStatus.EQUIP_LOADOUT_SLOT_IN_BAG).setItem(views.itemView(item));
                }
            }
            out.addSlots(view);
        }
        return out.setMissingCount(missing).build();
    }

    private int equipKind(int slot) {
        return equipment.rules().tables().slots().stream().filter(row -> row.getId() == slot)
                .mapToInt(EquipSlotTable::getEquipKind).findFirst().orElse(0);
    }

    private long nowSeconds() {
        return Math.floorDiv(clock.epochMillis(), 1000L);
    }
}
