package com.game.scene.equip;

import com.game.player.store.state.BagItemState;
import com.game.player.store.state.ClientRequestRecordState;
import com.game.player.store.state.EquipmentGemState;
import com.game.proto.EnhanceEquipRequest;
import com.game.scene.attribute.AttributeService;
import com.game.scene.audit.AssetAudit;
import com.game.scene.bag.BagService;
import com.game.scene.currency.CurrencyService;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.metrics.SceneMetrics.BattleGate;
import com.game.scene.player.*;
import com.game.scene.world.ScenePlayer;
import com.game.table.CommonErrorTip;
import com.game.table.EquipErrorTip.equip_error;
import com.game.table.ItemTable;
import com.google.protobuf.ByteString;
import java.util.*;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 装备命令的单线程领域服务。先验证并准备完整候选，提交后才做属性重算与旁路审计。 */
public final class EquipmentService {
    private static final Logger log = LoggerFactory.getLogger(EquipmentService.class);
    private static final int FEATURE_UNAVAILABLE = CommonErrorTip.common_error.kFeatureUnavailable_VALUE;
    public record Outcome(int tip, boolean success, int enhanceLevel, boolean attributesChanged,
                          boolean replayed, int enhancePityCount, int enhancePityLimit) {
        public Outcome(int tip, boolean success, int enhanceLevel, boolean attributesChanged) {
            this(tip, success, enhanceLevel, attributesChanged, false, 0, 0);
        }
        static Outcome refused(int tip) { return new Outcome(tip, false, 0, false); }
    }
    private record Located(BagItem item, ItemTable row, boolean worn, int tip) { }
    private final EquipmentRules rules;
    private final BagService bags;
    private final CurrencyService currency;
    private final AttributeService attributes;
    private final SceneMetrics metrics;

    public EquipmentService(EquipmentRules rules, BagService bags, CurrencyService currency,
                            AttributeService attributes, SceneMetrics metrics) {
        this.rules = Objects.requireNonNull(rules);
        this.bags = Objects.requireNonNull(bags);
        this.currency = Objects.requireNonNull(currency);
        this.attributes = Objects.requireNonNull(attributes);
        this.metrics = Objects.requireNonNull(metrics);
    }
    public EquipmentRules rules() { return rules; }
    int writable(ScenePlayer p) {
        if (p.frozen()) {
            return equip_error.kEquipFrozen_VALUE;
        }
        if (p.inBattle() || p.battle().recovery() != com.game.scene.battle.PlayerBattle.Recovery.READY) {
            metrics.battleGateReject(BattleGate.EQUIPMENT);
            return equip_error.kEquipInBattle_VALUE;
        }
        return 0;
    }
    private PlayerBags candidate(ScenePlayer p) {
        PlayerBags copy = PlayerBags.restore(p.bags().toState()); copy.normalize(bags.tables()); return copy;
    }
    private Located locate(PlayerBags source, long id) {
        BagItem item = source.bag(BagType.INVENTORY).item(id); boolean worn = false;
        if (item == null) { item = source.bag(BagType.EQUIPMENT).item(id); worn = true; }
        if (item == null) return new Located(null, null, false, equip_error.kEquipItemNotFound_VALUE);
        ItemTable row = rules.tables().item(item.configId());
        if (row == null || row.getEquipKind() == 0 || row.getMaxStackSize() != 1)
            return new Located(item, row, worn, equip_error.kEquipNotEquipment_VALUE);
        return new Located(item, row, worn, item.size() == 1 ? 0 : equip_error.kEquipItemNotFound_VALUE);
    }
    private Outcome commit(ScenePlayer p, PlayerBags candidate, boolean worn, boolean success, int level) {
        p.bags().commitPrepared(candidate);
        if (worn) attributes.equipmentChanged(p);
        return new Outcome(0, success, level, worn);
    }
    /** 没点名槽位：放进第一个空槽，都占着就换下最小号槽里的那件。 */
    public Outcome equip(ScenePlayer p, long id) { return equip(p, id, null); }
    /** {@code requestedSlot} 点名了槽位就只用那一格，占着就换下那件。 */
    public Outcome equip(ScenePlayer p, long id, Integer requestedSlot) {
        int gate = writable(p); if (gate != 0) return Outcome.refused(gate);
        Bag inventory = p.bags().bag(BagType.INVENTORY), equipped = p.bags().bag(BagType.EQUIPMENT);
        BagItem item = inventory.item(id);
        if (item == null) return Outcome.refused(equip_error.kEquipItemNotFound_VALUE);
        int refusal = wearTip(p, item); if (refusal != 0) return Outcome.refused(refusal);
        var slots = slotsFor(item, equipped);
        if (slots.isEmpty() || requestedSlot != null && !slots.contains(requestedSlot)) return Outcome.refused(equip_error.kEquipNoSlot_VALUE);
        if (heldForBattle(p, List.of(item))) return Outcome.refused(FEATURE_UNAVAILABLE);
        int slot = requestedSlot != null ? requestedSlot
                : slots.stream().filter(s -> occupant(equipped, s) == null).findFirst().orElse(slots.getFirst());
        BagItem replaced = occupant(equipped, slot);
        if (replaced != null && !carriable(replaced)) return Outcome.refused(equip_error.kEquipInternalError_VALUE);
        relocate(p, Map.of(id, slot), replaced == null ? Map.of()
                : Map.of(replaced.guid(), firstFreeCell(occupiedCells(inventory, List.of(id)))));
        attributes.equipmentChanged(p);
        if (replaced == null) bags.notifySpaceFreed(p);
        return new Outcome(0, true, 0, true);
    }
    /** 搬得动的装备回 0；不是装备、更新版本才有的装备类型、数量不是 1（对玩家而言这件不存在）各回各的码。 */
    int equipmentTip(BagItem item) {
        ItemTable row = rules.tables().item(item.configId());
        if (row == null || row.getEquipKind() == 0 || row.getMaxStackSize() != 1) return equip_error.kEquipNotEquipment_VALUE;
        if (!EquipmentRules.knownProfile(row.getEquipProfile())) return FEATURE_UNAVAILABLE;
        return item.size() == 1 ? 0 : equip_error.kEquipItemNotFound_VALUE;
    }
    /** {@link #equipmentTip} 再加等级与职业门槛：能穿上身回 0。 */
    int wearTip(ScenePlayer p, BagItem item) {
        int refusal = equipmentTip(item); if (refusal != 0) return refusal;
        ItemTable row = rules.tables().item(item.configId());
        if (Integer.compareUnsigned(PlayerLevels.effective(p.level()), row.getEquipLevel()) < 0) return equip_error.kEquipLevelNotEnough_VALUE;
        return row.getEquipClass() != 0 && row.getEquipClass() != p.classId() ? equip_error.kEquipClassMismatch_VALUE : 0;
    }
    /** 装备栏里收这件装备的槽，按槽号升序。 */
    List<Integer> slotsFor(BagItem item, Bag equipped) {
        return bags.tables().equipSlots(rules.tables().item(item.configId()).getEquipKind()).stream()
                .filter(s -> Integer.compareUnsigned(s, equipped.capacity()) < 0).sorted(Integer::compareUnsigned).toList();
    }
    static BagItem occupant(Bag equipped, int slot) {
        return equipped.items().stream().filter(i -> i.slot() == slot).findFirst().orElse(null);
    }
    /** 这些实例离开人物背包以后，剩下的够不够未结算战斗押着的数量；不够就不许搬（基线 {@code CheckRemovableInstances}）。 */
    static boolean heldForBattle(ScenePlayer p, Collection<BagItem> leaving) {
        Bag inventory = p.bags().bag(BagType.INVENTORY);
        return leaving.stream().collect(Collectors.groupingBy(BagItem::configId, Collectors.counting())).entrySet().stream()
                .anyMatch(e -> {
                    long reserved = p.battleReservations().totalReserved(e.getKey());
                    return reserved > 0L && inventory.total(e.getKey()) - e.getValue() < reserved;
                });
    }
    /** 人物背包里占着的格子；{@code leaving} 这些实例马上搬走，它们的格子算空的。 */
    static Set<Integer> occupiedCells(Bag inventory, Collection<Long> leaving) {
        return inventory.items().stream().filter(i -> !leaving.contains(i.guid())).map(BagItem::slot)
                .collect(Collectors.toCollection(HashSet::new));
    }
    static int firstFreeCell(Set<Integer> occupied) {
        int cell = 0;
        while (occupied.contains(cell)) cell++;
        return cell;
    }
    /** 整件实例一次搬齐：guid → 装备槽、guid → 背包格；目标格由调用方先算好、互不冲突。 */
    void relocate(ScenePlayer p, Map<Long, Integer> toEquipment, Map<Long, Integer> toInventory) {
        var snapshot = p.bags().toState().toBuilder();
        for (int i = 0; i < snapshot.getItemsCount(); i++) {
            BagItemState stored = snapshot.getItems(i);
            Integer slot = toEquipment.get(stored.getItemUuid()), cell = toInventory.get(stored.getItemUuid());
            if (slot != null) snapshot.setItems(i, stored.toBuilder().setBagType(BagType.EQUIPMENT.code()).setPos(slot));
            else if (cell != null) snapshot.setItems(i, stored.toBuilder().setBagType(BagType.INVENTORY.code()).setPos(cell));
        }
        PlayerBags next = PlayerBags.restore(snapshot.build()); next.normalize(bags.tables());
        p.bags().commitPrepared(next);
    }
    public Outcome unequip(ScenePlayer p, long id) {
        int gate = writable(p); if (gate != 0) return Outcome.refused(gate);
        BagItem item = p.bags().bag(BagType.EQUIPMENT).item(id);
        if (item == null) return Outcome.refused(equip_error.kEquipNotEquipped_VALUE);
        if (!carriable(item)) return Outcome.refused(equip_error.kEquipInternalError_VALUE);
        Bag inventory = p.bags().bag(BagType.INVENTORY);
        if (inventory.freeCells() == 0) return Outcome.refused(equip_error.kEquipBagFull_VALUE);
        relocate(p, Map.of(), Map.of(id, firstFreeCell(occupiedCells(inventory, List.of()))));
        attributes.equipmentChanged(p);
        return new Outcome(0, true, 0, true);
    }
    boolean carriable(BagItem item) {
        var row = rules.tables().item(item.configId());
        return row != null && row.getMaxStackSize() == 1 && item.size() == 1;
    }
    private int quantityTip(ScenePlayer p, int config, long count, int insufficient) {
        Bag inventory = p.bags().bag(BagType.INVENTORY);
        if (bags.tables().hasUnknownItemSchema(config)) return FEATURE_UNAVAILABLE;
        long plain = inventory.plainQuantity(config);
        // 押在未结算战斗里的、只剩更新版本堆的，都是等一等就能用，不能说成「不够」
        if (plain >= count) return plain - p.battleReservations().totalReserved(config) >= count ? 0 : FEATURE_UNAVAILABLE;
        return inventory.total(config) >= count ? FEATURE_UNAVAILABLE : insufficient;
    }
    public Outcome grant(ScenePlayer p, int config, int count) {
        int gate = writable(p); if (gate != 0) return Outcome.refused(gate);
        if (config == 0 || count == 0 || Integer.compareUnsigned(count, 99) > 0 || rules.tables().item(config) == null)
            return Outcome.refused(equip_error.kEquipGrantInvalid_VALUE);
        var result = bags.addItems(p, BagType.INVENTORY, Map.of(config, Integer.toUnsignedLong(count)), AssetAudit.Reason.GM_GRANT, 0, "");
        return new Outcome(result.tip(), result.ok(), 0, false);
    }
    public Outcome enhance(ScenePlayer p, long id) {
        return enhanceCore(p, id, null, null, false, 0L, null);
    }

    /** RPC 强化入口：先按 client_request_id 幂等查账，再校乐观等级/保底次数与 profile 规则。 */
    public Outcome enhance(ScenePlayer p, EnhanceEquipRequest request) {
        if (request.getItemId() == 0) {
            return Outcome.refused(CommonErrorTip.common_error.kInvalidParameter_VALUE);
        }
        long reqId = request.getClientRequestId();
        ByteString fingerprint = null;
        if (reqId != 0) {
            PlayerClientRequestLedger ledger = p.clientRequestLedger();
            if (!ledger.isValid()) {
                return Outcome.refused(CommonErrorTip.common_error.kServiceUnavailable_VALUE);
            }
            fingerprint = PlayerClientRequestLedger.fingerprint(request.toBuilder().clearClientRequestId().build());
            var check = ledger.check(reqId, PlayerClientRequestLedger.KIND_ENHANCE_EQUIP, fingerprint);
            if (check.verdict() == PlayerClientRequestLedger.Verdict.MISMATCH) {
                return Outcome.refused(CommonErrorTip.common_error.kInvalidParameter_VALUE);
            }
            if (check.verdict() == PlayerClientRequestLedger.Verdict.REPLAY) {
                ClientRequestRecordState rec = check.record();
                return new Outcome(0, rec.getEnhanceSuccess(), rec.getEnhanceLevel(), false, true,
                        rec.getEnhancePityCount(), resolvePityLimitForReplay(p, request.getItemId()));
            }
        }
        Integer expectedPity = request.hasExpectedPityCount() ? request.getExpectedPityCount() : null;
        return enhanceCore(p, request.getItemId(), request.getExpectedLevel(), expectedPity,
                request.getAllowBoundMaterials(), reqId, fingerprint);
    }

    private int resolvePityLimitForReplay(ScenePlayer p, long itemId) {
        Located found = locate(p.bags(), itemId);
        if (found.tip() != 0 || found.item().equipment() == null) return 0;
        int profile = found.row().getEquipProfile();
        int level = rules.level(found.item());
        if (level >= rules.tables().maxEnhance(profile)) return 0;
        var next = rules.tables().enhance(profile, level + 1);
        return next != null && rules.isEnhanceRowAvailable(next) ? next.getPityLimit() : 0;
    }

    private Outcome enhanceCore(ScenePlayer p, long id, Integer expectedLevel, Integer expectedPity,
                                boolean allowBoundMaterials, long clientRequestId, ByteString fingerprint) {
        int gate = writable(p); if (gate != 0) return Outcome.refused(gate);
        Located found = locate(p.bags(), id); if (found.tip() != 0) return Outcome.refused(found.tip());
        int profile = found.row().getEquipProfile();
        int maxEnhance = rules.tables().maxEnhance(profile);
        if (found.item().equipment() == null || maxEnhance == 0) return Outcome.refused(equip_error.kEquipEnhanceUnavailable_VALUE);
        int current = rules.level(found.item());
        int currentPity = found.item().equipment().getEnhancePityCount();
        if (expectedLevel != null && (expectedLevel != current || (expectedPity != null && expectedPity != currentPity))) {
            return Outcome.refused(equip_error.kEquipEnhanceLevelChanged_VALUE);
        }
        if (current >= maxEnhance) return Outcome.refused(equip_error.kEquipEnhanceMaxLevel_VALUE);
        var row = rules.tables().enhance(profile, current + 1);
        if (row == null) return Outcome.refused(equip_error.kEquipInternalError_VALUE);
        if (!rules.isEnhanceRowAvailable(row)) return Outcome.refused(equip_error.kEquipEnhanceUnavailable_VALUE);
        boolean material = row.getMaterialId() != 0 && row.getMaterialCount() != 0;
        boolean hasExtraId = row.getExtraMaterialId() != 0;
        boolean hasExtraCount = row.getExtraMaterialCount() != 0;
        if (hasExtraId != hasExtraCount) return Outcome.refused(equip_error.kEquipInternalError_VALUE);
        boolean extraMaterial = hasExtraId;
        if (extraMaterial && row.getExtraMaterialId() == row.getMaterialId())
            return Outcome.refused(equip_error.kEquipInternalError_VALUE);
        ItemTable materialRow = rules.tables().item(row.getMaterialId());
        if (material && (materialRow == null || materialRow.getEquipKind() != 0
                || (profile != 0 && materialRow.getBattleUsable() != 0)))
            return Outcome.refused(equip_error.kEquipInternalError_VALUE);
        ItemTable extraMaterialRow = extraMaterial ? rules.tables().item(row.getExtraMaterialId()) : null;
        if (extraMaterial && (extraMaterialRow == null || extraMaterialRow.getEquipKind() != 0
                || (profile != 0 && extraMaterialRow.getBattleUsable() != 0)))
            return Outcome.refused(equip_error.kEquipInternalError_VALUE);
        long count = Integer.toUnsignedLong(row.getMaterialCount());
        long extraCount = Integer.toUnsignedLong(row.getExtraMaterialCount());
        int materialTip = material ? quantityTip(p, row.getMaterialId(), count, equip_error.kEquipEnhanceMaterialNotEnough_VALUE) : 0;
        if (materialTip != 0) return Outcome.refused(materialTip);
        int extraMaterialTip = extraMaterial ? quantityTip(p, row.getExtraMaterialId(), extraCount, equip_error.kEquipEnhanceMaterialNotEnough_VALUE) : 0;
        if (extraMaterialTip != 0) return Outcome.refused(extraMaterialTip);
        // 可交易装备强化 T/B 隔离（同 C++）：所需材料的可交易库存全都够，就只扣可交易堆，不把装备染绑；
        // 有一样不够须先确认。确认之后装备反正要转绑，各样材料都先扣绑定堆，把可交易的给玩家留着。
        boolean equipCurrentlyBound = found.item().bound();
        boolean tradableOnly = false;
        if (!equipCurrentlyBound) {
            Bag inventory = p.bags().bag(BagType.INVENTORY);
            tradableOnly = (!material || inventory.plainTradableQuantity(row.getMaterialId()) >= count)
                    && (!extraMaterial || inventory.plainTradableQuantity(row.getExtraMaterialId()) >= extraCount);
            if (!tradableOnly && !allowBoundMaterials) {
                return Outcome.refused(equip_error.kEquipBindConfirmRequired_VALUE);
            }
        }
        if (row.getCostGold() < 0) return Outcome.refused(equip_error.kEquipEnhanceGoldNotEnough_VALUE);
        // 已绑定(B)装备强化允许优先消耗绑定银两；可交易(T)装备严格只扣流通银两(防绑定染毒与洗白)。
        var debit = equipCurrentlyBound
                ? currency.prepareGoldPreferBindDeduction(p, row.getCostGold())
                : currency.prepareDeduction(p, Wallet.GOLD, row.getCostGold());
        if (debit.tipId() != 0) return Outcome.refused(equip_error.kEquipEnhanceGoldNotEnough_VALUE);
        int pityLimit = row.getPityLimit();
        var roll = rules.rollEnhanceWithPity(row.getSuccessRate(), currentPity, pityLimit);
        boolean success = roll.success();
        int level = success ? current + 1 : (int) Math.max(0, current - Integer.toUnsignedLong(row.getFailLevelLoss()));
        PlayerBags next = candidate(p);
        List<Bag.Drawn> removed = new ArrayList<>();
        boolean consumedBound = false;
        if (material) {
            Bag.DrainOutcome drain = next.bag(BagType.INVENTORY).drainPlainExact(row.getMaterialId(), count, tradableOnly);
            removed.addAll(drain.drawn());
            consumedBound |= drain.consumedBound();
        }
        if (extraMaterial) {
            Bag.DrainOutcome extraDrain = next.bag(BagType.INVENTORY).drainPlainExact(row.getExtraMaterialId(), extraCount, tradableOnly);
            removed.addAll(extraDrain.drawn());
            consumedBound |= extraDrain.consumedBound();
        }
        BagItem target = locate(next, id).item();
        target.equipment(target.equipment().toBuilder()
                .setEnhanceLevel(level)
                .setEnhancePityCount(roll.nextPityCount())
                .build());
        if (consumedBound) {
            target.bindExisting();
        }
        String extra = "{\"success\":" + success + ",\"from\":" + current + ",\"to\":" + level
                + (pityLimit > 0 ? ",\"pity\":" + roll.nextPityCount() + ",\"pity_triggered\":" + roll.triggeredByPity() : "")
                + "}";
        debit.commit(next, AssetAudit.Reason.EQUIP_ENHANCE, id, extra);
        if (clientRequestId != 0 && fingerprint != null) {
            p.clientRequestLedger().remember(ClientRequestRecordState.newBuilder()
                    .setKey(clientRequestId)
                    .setKind(PlayerClientRequestLedger.KIND_ENHANCE_EQUIP)
                    .setFingerprint(fingerprint)
                    .setEnhanceSuccess(success)
                    .setEnhanceLevel(level)
                    .setEnhancePityCount(roll.nextPityCount()));
        }
        bags.auditEquipment(p, removed, List.of(), AssetAudit.Reason.EQUIP_ENHANCE, id, extra);
        boolean changed = found.worn() && level != current;
        if (changed) attributes.equipmentChanged(p);
        return new Outcome(0, success, level, changed, false, roll.nextPityCount(), pityLimit);
    }
    public Outcome inlay(ScenePlayer p, long id, int socket, int config) {
        int gate = writable(p); if (gate != 0) return Outcome.refused(gate);
        Located found = locate(p.bags(), id); if (found.tip() != 0) return Outcome.refused(found.tip());
        // 对齐 C++ player_equip.cpp:1466：V1 装备（equip_profile != 0）未开放旧孔位镶嵌。
        if (found.row().getEquipProfile() != 0) return Outcome.refused(equip_error.kEquipGemSocketInvalid_VALUE);
        var state = found.item().equipment();
        if (state == null) return Outcome.refused(equip_error.kEquipGemSocketInvalid_VALUE);
        var gem = rules.tables().gem(config); ItemTable gemItem = rules.tables().item(config);
        if (gem == null || gemItem == null || gemItem.getEquipKind() != 0)
            return Outcome.refused(equip_error.kEquipGemNotGem_VALUE);
        var definition = rules.tables().sockets(found.row().getEquipKind()).stream().filter(s -> s.getSocket() == socket).findFirst().orElse(null);
        if (definition == null) return Outcome.refused(equip_error.kEquipGemSocketInvalid_VALUE);
        if (state.getGemsList().stream().anyMatch(g -> g.getSocket() == socket && g.getGemConfigId() != 0))
            return Outcome.refused(equip_error.kEquipGemSocketOccupied_VALUE);
        if (gem.getGemType() == 0 || definition.getGemType() != 0 && definition.getGemType() != gem.getGemType())
            return Outcome.refused(equip_error.kEquipGemTypeMismatch_VALUE);
        if (state.getGemsCount() >= 8) return Outcome.refused(equip_error.kEquipInternalError_VALUE);
        int gemTip = quantityTip(p, config, 1, equip_error.kEquipGemNotOwned_VALUE);
        if (gemTip != 0) return Outcome.refused(gemTip);
        // 绑定宝石只能镶进绑定装备，并按颗记下绑定态，取下时按它退回（同 C++）。
        boolean tradableOnly = !found.item().bound();
        if (tradableOnly && p.bags().bag(BagType.INVENTORY).plainTradableQuantity(config) < 1L)
            return Outcome.refused(equip_error.kEquipGemNotOwned_VALUE);
        PlayerBags next = candidate(p);
        Bag.DrainOutcome drain = next.bag(BagType.INVENTORY).drainPlainExact(config, 1, tradableOnly);
        locate(next, id).item().equipment(state.toBuilder().addGems(EquipmentGemState.newBuilder()
                .setSocket(socket).setGemConfigId(config).setBound(drain.consumedBound())).build());
        Outcome result = commit(p, next, found.worn(), true, 0);
        bags.auditEquipment(p, drain.drawn(), List.of(), AssetAudit.Reason.EQUIP_INLAY, id, "{\"socket\":" + Integer.toUnsignedString(socket) + "}");
        return result;
    }
    public Outcome removeGem(ScenePlayer p, long id, int socket) {
        int gate = writable(p); if (gate != 0) return Outcome.refused(gate);
        Located found = locate(p.bags(), id); if (found.tip() != 0) return Outcome.refused(found.tip());
        var state = found.item().equipment();
        var gem = state == null ? null : state.getGemsList().stream().filter(g -> g.getSocket() == socket && g.getGemConfigId() != 0).findFirst().orElse(null);
        if (gem == null) return Outcome.refused(equip_error.kEquipGemSocketEmpty_VALUE);
        ItemTable row = rules.tables().item(gem.getGemConfigId());
        if (row == null || row.getEquipKind() != 0) return Outcome.refused(equip_error.kEquipInternalError_VALUE);
        PlayerBags next = candidate(p);
        var added = bags.prepareEquipmentGrant(p, next, Map.of(gem.getGemConfigId(), 1L), gem.getBound());
        if (!added.ok()) return Outcome.refused(added.tip() == Bag.NO_SPACE ? equip_error.kEquipGemBagFull_VALUE : equip_error.kEquipInternalError_VALUE);
        locate(next, id).item().equipment(state.toBuilder().clearGems().addAllGems(state.getGemsList().stream().filter(g -> g.getSocket() != socket).toList()).build());
        Outcome result = commit(p, next, found.worn(), true, 0);
        bags.auditEquipment(p, List.of(), added.written(), AssetAudit.Reason.EQUIP_GEM_REMOVE, id, "{\"socket\":" + Integer.toUnsignedString(socket) + "}");
        boolean refunded = false;
        for (var record : state.getGemsList()) if (record.getSocket() == socket) {
            if (!refunded && record.getGemConfigId() == gem.getGemConfigId()) refunded = true;
            else log.error("取石清理同孔多余记录，未退还 player={} guid={} socket={} gem={}",
                    Long.toUnsignedString(p.playerId()), Long.toUnsignedString(id), Integer.toUnsignedString(socket), record);
        }
        return result;
    }
}
