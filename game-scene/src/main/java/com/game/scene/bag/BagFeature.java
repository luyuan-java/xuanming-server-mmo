package com.game.scene.bag;

import static com.game.scene.world.SceneMessageIds.tip;

import com.game.proto.BagInfo;
import com.game.proto.BagItemInfo;
import com.game.proto.BagLayoutInfo;
import com.game.proto.BagSlotInfo;
import com.game.proto.ExpandBagCapacityRequest;
import com.game.proto.ExpandBagCapacityResponse;
import com.game.proto.GetBagRequest;
import com.game.proto.GetBagResponse;
import com.game.proto.RetrieveTemporaryItemsRequest;
import com.game.proto.RetrieveTemporaryItemsResponse;
import com.game.proto.SortBagRequest;
import com.game.proto.SortBagResponse;
import com.game.scene.player.Bag;
import com.game.scene.player.BagItem;
import com.game.scene.player.BagType;
import com.game.scene.player.ItemCatalog.ItemSpec;
import com.game.scene.player.Wallet;
import com.game.scene.world.BattlePolicy;
import com.game.scene.world.FreezePolicy;
import com.game.scene.world.PlayerCall;
import com.game.scene.world.SceneFeature;
import com.game.scene.world.ScenePlayer;
import com.game.table.CommonErrorTip;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 背包的客户端方法（{@code SceneBagClientPlayer}）：191 GetBag 读取、192 SortBag 整理（基线 player_bag_handler + PlayerBagSystem）。
 *
 * <p>GetBag 纯读取：bag_type（uint32，按无符号看）不是 0–3 回 1005；成功回整包快照——物品按 item_id（无符号）升序、
 * 格子按格子号升序、每格 1×1，表里查得到才填 max_stack / equip_kind 与展示信息；装备属性和孔位纯读现算，{@code layout} 总在
 * （空包也带容量，客户端 / robot 缺了它就当失败），{@code currency} 是当前钱包（同 54）。
 * SortBag 只允许人物背包与仓库（否则 1005），合并 + 重排后回整包快照与 {@code changed}（已经最优时 false、什么都不动）。
 * 失败只回 tip（不带 bag、不带 changed）。成功也带 {@code error_message{id:0}}（同基线线上形态）。
 * 基线还有 1009（实体无效）、1003（背包组件缺失）、1002（两层不一致）——Java 里玩家从会话解析、背包总在、两层由容器保证一致，到不了。
 */
public final class BagFeature implements SceneFeature {

    private static final String SERVICE = "SceneBagClientPlayer";
    static final int INVALID_PARAMETER = CommonErrorTip.common_error.kInvalidParameter_VALUE;

    private final BagService bags;
    private final com.game.scene.currency.CurrencyService currency;
    private final com.game.scene.equip.EquipmentDisplay equipment;

    public BagFeature(BagService bags) {
        this(bags, null);
    }

    public BagFeature(BagService bags, com.game.scene.currency.CurrencyService currency) {
        this.bags = bags;
        this.currency = currency;
        this.equipment = bags.tables().equipmentRules() == null ? null
                : new com.game.scene.equip.EquipmentDisplay(bags.tables().equipmentRules());
    }

    /** 冻结策略（scene-handoff-spec §5.9）：191 只读；192 GATED 回 1005；600 GATED、冻结与战斗中都回 6017；374 临时格取回交接冻结回 6017、战斗中放行。 */
    @Override
    public void register(Registrar r) {
        r.on(SERVICE, "GetBag", GetBagRequest.class, FreezePolicy.READ_ONLY, BattlePolicy.ALLOW, this::getBag);
        r.on(SERVICE, "SortBag", SortBagRequest.class, FreezePolicy.GATED, BattlePolicy.GATED, this::sortBag);
        r.on(SERVICE, "RetrieveTemporaryItems", RetrieveTemporaryItemsRequest.class,
                FreezePolicy.GATED, BattlePolicy.ALLOW, this::retrieveTemporary);
        r.on(SERVICE, "ExpandBagCapacity", ExpandBagCapacityRequest.class,
                FreezePolicy.GATED, BattlePolicy.GATED, this::expandBagCapacity);
    }

    private void expandBagCapacity(PlayerCall call, ExpandBagCapacityRequest request) {
        BagService.ExpandWarehouseOutcome outcome = bags.expandWarehouseCapacity(call.player(), currency, request);
        if (outcome.changed()) {
            call.world().requestSave(call.player());
        }
        ExpandBagCapacityResponse.Builder resp = ExpandBagCapacityResponse.newBuilder()
                .setErrorMessage(tip(outcome.tip()))
                .setReplayed(outcome.replayed())
                .setNewCapacity(outcome.newCapacity())
                .setMaxCapacity(BagService.WAREHOUSE_MAX_CAPACITY)
                .setSpentDiamond(outcome.spentDiamond());
        if (outcome.newCapacity() != 0) {
            // 走到报价这一步的每种结局（成功、重放、已满格、报价变了、灵石不够）都带当前灵石余额，客户端据此刷新界面
            resp.setDiamondBalance(call.player().wallet().balance(Wallet.DIAMOND));
        }
        if (outcome.tip() == 0) {
            resp.setBag(snapshot(call.player(), BagType.WAREHOUSE));
        }
        call.reply(resp.build());
    }

    private void retrieveTemporary(PlayerCall call, RetrieveTemporaryItemsRequest request) {
        int tip = bags.retrieveTemporary(call.player(), request.getItemId(), request.getTakeAll());
        if (tip != 0) {
            call.reply(RetrieveTemporaryItemsResponse.newBuilder().setErrorMessage(tip(tip)).build());
            return;
        }
        call.reply(RetrieveTemporaryItemsResponse.newBuilder()
                .setErrorMessage(tip(0))
                .setBag(snapshot(call.player(), BagType.INVENTORY))
                .setTemporary(snapshot(call.player(), BagType.TEMPORARY))
                .build());
    }

    private void getBag(PlayerCall call, GetBagRequest request) {
        BagType type = BagType.ofCode(request.getBagType());
        if (type == null) {
            call.reply(GetBagResponse.newBuilder().setErrorMessage(tip(INVALID_PARAMETER)).build());
            return;
        }
        call.reply(GetBagResponse.newBuilder().setErrorMessage(tip(0)).setBag(snapshot(call.player(), type)).build());
    }

    private void sortBag(PlayerCall call, SortBagRequest request) {
        BagType type = BagType.ofCode(request.getBagType());
        // 战斗中禁止整理（基线 InBattleComp → 1005，snap.cpp:160-172）：类型合法之后、整理之前判（scene-battle-spec §7.13）；
        // BagService 保持不闸（D48：结算自己扣药会被自己拦住）。冻结中由 BagService 的闸回 null（1005）
        boolean inBattle = type != null && type.sortable() && call.player().inBattle();
        if (inBattle) {
            bags.battleGateRejected();
        }
        Bag.SortResult result = type == null || !type.sortable() || inBattle ? null : bags.sortByPlayer(call.player(), type);
        if (result == null) {
            call.reply(SortBagResponse.newBuilder().setErrorMessage(tip(INVALID_PARAMETER)).build());
            return;
        }
        call.reply(SortBagResponse.newBuilder()
                .setErrorMessage(tip(0))
                .setBag(snapshot(call.player(), type))
                .setChanged(result.changed())
                .build());
    }

    /** 单件物品的展示；强化材料够不够要看整包，由 {@link #snapshot} 另填。 */
    public BagItemInfo.Builder itemView(BagItem item) {
        BagItemInfo.Builder entry = BagItemInfo.newBuilder()
                .setItemId(item.guid())
                .setConfigId(item.configId())
                .setCount((int) item.size())
                .setBound(item.bound());
        ItemSpec spec = bags.tables().item(item.configId());
        if (spec != null) {
            entry.setMaxStack(spec.maxStackSize()).setEquipKind(spec.equipKind());
        }
        if (equipment != null) equipment.item(item, entry);
        return entry;
    }

    public BagInfo snapshot(ScenePlayer player, BagType type) {
        Bag bag = player.bags().bag(type);
        List<BagItem> items = bag.items();
        List<BagItem> byGuid = new ArrayList<>(items);
        byGuid.sort(Comparator.comparing(BagItem::guid, Long::compareUnsigned));
        BagInfo.Builder info = BagInfo.newBuilder();
        for (BagItem item : byGuid) {
            BagItemInfo.Builder entry = itemView(item);
            if (entry.hasEnhanceNext()) {
                boolean hasPrimary = entry.getEnhanceNext().getMaterialConfigId() != 0
                        && entry.getEnhanceNext().getMaterialCount() > 0;
                boolean hasExtra = entry.getEnhanceNext().getExtraMaterialConfigId() != 0
                        && entry.getEnhanceNext().getExtraMaterialCount() > 0;
                if (hasPrimary || hasExtra) {
                    Bag inv = player.bags().bag(BagType.INVENTORY);
                    boolean hasEnoughTotal = true;
                    boolean needsBound = false;
                    if (hasPrimary) {
                        int matId = entry.getEnhanceNext().getMaterialConfigId();
                        long matCount = Integer.toUnsignedLong(entry.getEnhanceNext().getMaterialCount());
                        long tradableAvail = inv.plainTradableQuantity(matId);
                        long totalAvail = inv.plainQuantity(matId);
                        entry.getEnhanceNextBuilder().setTradableMaterialAvailable(tradableAvail);
                        if (totalAvail < matCount) hasEnoughTotal = false;
                        if (tradableAvail < matCount) needsBound = true;
                    }
                    if (hasExtra) {
                        int extraId = entry.getEnhanceNext().getExtraMaterialConfigId();
                        long extraCount = Integer.toUnsignedLong(entry.getEnhanceNext().getExtraMaterialCount());
                        long tradableExtra = inv.plainTradableQuantity(extraId);
                        long totalExtra = inv.plainQuantity(extraId);
                        entry.getEnhanceNextBuilder().setTradableExtraMaterialAvailable(tradableExtra);
                        if (totalExtra < extraCount) hasEnoughTotal = false;
                        if (tradableExtra < extraCount) needsBound = true;
                    }
                    if (!item.bound() && hasEnoughTotal && needsBound) {
                        entry.getEnhanceNextBuilder().setWillBindOnEnhance(true);
                    }
                }
            }
            info.addItems(entry);
        }
        BagLayoutInfo.Builder layout = BagLayoutInfo.newBuilder()
                .setBagType(type.code())
                .setCapacity(bag.capacity())
                .setCanSort(type.sortable());
        for (BagItem item : items) {
            layout.addSlots(BagSlotInfo.newBuilder().setSlot(item.slot()).setItemId(item.guid()).setWidth(1).setHeight(1));
        }
        if (equipment != null && type == BagType.EQUIPMENT) equipment.slots(layout);
        if (type == BagType.INVENTORY) {
            info.addAllHeldItems(player.battleReservations().heldItemsClamped(bag));
        }
        return info.setLayout(layout).setCurrency(player.wallet().toClient()).build();
    }
}
