package com.game.scene.bag;

import com.game.scene.audit.AssetAudit;
import com.game.scene.audit.GainAnomalyDetector;
import com.game.scene.gainblock.GlobalGainBlocks;
import com.game.scene.gainblock.RedisGainBlockSource;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.player.Bag;
import com.game.scene.player.BagType;
import com.game.scene.player.ItemGuids;
import com.game.scene.world.ScenePlayer;
import com.game.table.CommonErrorTip;
import java.util.Map;
import java.util.TreeMap;

/**
 * 背包读写的唯一入口（场景逻辑线程上调用；基线 BagService）：先过闸（冻结、全服禁发），再调容器（{@link Bag}），
 * 成功后连带记资产流水、做获取异常检测。各玩法不直接改背包。
 *
 * <p>闸只在这一层和更外面的入口：战斗中禁止扣减之类的闸放在各玩法的入口（基线 D48：战斗结算是在战斗标记还挂着时应用的，
 * 闸下沉到这里会把结算自己拦住）。跨节点换图冻结中（交出事务在途，{@link ScenePlayer#frozen()}）一切写都回 1005（基线 BagService
 * 同码）：客户端入口已按冻结策略收拢（scene-handoff-spec §5.9），这里是纵深防御，挡住经内部路径（任务领奖、资产通道）漏进来的写。
 */
public final class BagService {

    /** 玩家冻结 / 非法参数拒绝码（1005）。 */
    public static final int REFUSED = CommonErrorTip.common_error.kInvalidParameter_VALUE;
    /** 物品产出封禁（全服或个人 GM 封禁，PARITY 2026-11-06 统一改为 27005 {@code kAssetBlocked}）。 */
    public static final int ITEM_BLOCKED = com.game.table.AssetErrorTip.asset_error.kAssetBlocked_VALUE;
    private static final int INVALID_BUNDLE = com.game.table.AssetErrorTip.asset_error.kAssetInvalidBundle_VALUE;
    /** 要扣的单位押在一局未结算的战斗里：结算或作废之后自己消失。 */
    public static final int HELD_FOR_BATTLE = com.game.table.AssetErrorTip.asset_error.kAssetInBattle_VALUE;
    /** 版本错位：要扣的单位带着本版本不认识的字段，等玩家落到认识它们的节点再办。 */
    public static final int VERSION_SKEW = CommonErrorTip.common_error.kFeatureUnavailable_VALUE;

    /** 跨包拿走资产的包序：背包 → 仓库 → 临时格 → 装备栏，穿在身上的最后才动（基线 RecallBagOrder；Java 没有动态包）。 */
    private static final java.util.List<BagType> CLAWBACK_ORDER = java.util.List.of(
            BagType.INVENTORY, BagType.WAREHOUSE, BagType.TEMPORARY, BagType.EQUIPMENT);

    private final BagTables tables;
    private final ItemGuids guids;
    private final AssetAudit audit;
    private final GainAnomalyDetector anomalies;
    private final SceneMetrics metrics;
    /** 当前生效的全服产出封禁名单（只在逻辑线程上读写）。 */
    private GlobalGainBlocks globalBlocks = GlobalGainBlocks.NONE;
    /** 人物背包或临时格腾出空位时的唤醒回调（用于立即唤醒因包满而延后的收件箱域，不等退避）。 */
    private java.util.function.Consumer<ScenePlayer> onInventorySpaceFreed = player -> { };

    public BagService(BagTables tables, ItemGuids guids, AssetAudit audit, GainAnomalyDetector anomalies,
                      SceneMetrics metrics) {
        this.tables = tables;
        this.guids = guids;
        this.audit = audit;
        this.anomalies = anomalies;
        this.metrics = metrics;
    }

    public BagService withOnInventorySpaceFreed(java.util.function.Consumer<ScenePlayer> hook) {
        this.onInventorySpaceFreed = hook == null ? player -> { } : hook;
        return this;
    }

    /** 人物背包空出一格之后叫一次；本类之外把实例搬出背包的（穿上身、换整套）由它们自己在成功之后叫。 */
    public void notifySpaceFreed(ScenePlayer player) {
        try {
            onInventorySpaceFreed.accept(player);
        } catch (RuntimeException failure) {
            org.slf4j.LoggerFactory.getLogger(BagService.class).warn(
                    "bag_space_freed_wakeup_failed player={} reason={}",
                    Long.toUnsignedString(player.playerId()), failure.getClass().getSimpleName());
        }
    }

    public BagTables tables() {
        return tables;
    }

    /** 装备打造 / 材料自选候选入包，沿用封禁、铸号与容量规则；此处不写玩家、不发审计。 */
    public Bag.AddResult prepareEquipmentGrant(ScenePlayer player, com.game.scene.player.PlayerBags candidate, Map<Integer, Long> counts) {
        return prepareEquipmentGrant(player, candidate, counts, false);
    }

    /** 装备打造 / 取石 / 材料自选 / 试炼志发奖候选入包，支持按 {@code bound} 隔离入绑定堆或可交易堆。 */
    public Bag.AddResult prepareEquipmentGrant(ScenePlayer player, com.game.scene.player.PlayerBags candidate,
                                               Map<Integer, Long> counts, boolean bound) {
        if (!writable(player)) return new Bag.AddResult(REFUSED, java.util.List.of(), java.util.List.of());
        for (int config : counts.keySet()) {
            if (isItemGainBlocked(player, config)) return new Bag.AddResult(ITEM_BLOCKED, java.util.List.of(), java.util.List.of());
        }
        return candidate.bag(BagType.INVENTORY).add(counts, bound, tables, guids);
    }

    /** 完整候选已提交后的材料/宝石流水与腾位通知；旁路失败不能把成功的资产变更误报成可重试。 */
    public void auditEquipment(ScenePlayer player, java.util.List<Bag.Drawn> removed, java.util.List<Bag.Written> gained,
                               AssetAudit.Reason reason, long equipmentId, String extra) {
        for (var row : removed) try {
            audit.itemDestroyed(player.playerId(), row.guid(), row.configId(), row.count(), reason, equipmentId, extra);
        } catch (RuntimeException failure) { transferAuditFailure(equipmentId, failure); }
        for (var row : gained) try {
            recordGained(player, row, reason, equipmentId, extra);
            anomalies.itemGained(player, row.configId(), row.count());
        } catch (RuntimeException failure) { transferAuditFailure(equipmentId, failure); }
        if (!removed.isEmpty()) {
            notifySpaceFreed(player);
        }
    }

    /** 多种叠加物和完整唯一实例一起规划；失败不改变玩家，成功后由资产通道在同一逻辑线程提交。 */
    public final class PreparedTransfer {
        private final ScenePlayer player;
        private final com.game.scene.player.PlayerBags candidate;
        private final java.util.List<com.game.player.store.state.BagItemState> instances;
        private final java.util.List<Bag.Drawn> removed;
        private final java.util.List<Bag.Written> gained;
        private final int tip;
        private final boolean removesWorn;
        private boolean committed;

        private PreparedTransfer(ScenePlayer player, com.game.scene.player.PlayerBags candidate,
                                 java.util.List<com.game.player.store.state.BagItemState> instances,
                                 java.util.List<Bag.Drawn> removed, java.util.List<Bag.Written> gained, int tip) {
            this.player = player; this.candidate = candidate; this.instances = java.util.List.copyOf(instances);
            this.removed = java.util.List.copyOf(removed); this.gained = java.util.List.copyOf(gained); this.tip = tip;
            this.removesWorn = this.removed.stream()
                    .anyMatch(item -> player.bags().bag(BagType.EQUIPMENT).item(item.guid()) != null);
        }
        public int tip() { return tip; }
        /** 拿走的东西里有穿在身上的：提交之后要重算属性、推面板。 */
        public boolean removesWorn() { return removesWorn; }
        public java.util.List<com.game.player.store.state.BagItemState> instances() { return instances; }
        public void commit(AssetAudit.Reason reason, long correlationId) {
            commit(reason,reason,correlationId);
        }
        public void commitBattle(long battleId) {
            commit(AssetAudit.Reason.ITEM_DESTROY,AssetAudit.Reason.ITEM_AWARD,battleId);
        }
        private void commit(AssetAudit.Reason removedReason,AssetAudit.Reason gainedReason,long correlationId) {
            if (tip != 0 || committed || !writable(player)) throw new IllegalStateException("资产背包候选不能提交");
            player.bags().commitPrepared(candidate);
            committed = true;
            for (var item : removed) {
                try { audit.itemDestroyed(player.playerId(), item.guid(), item.configId(), item.count(), removedReason, correlationId, ""); }
                catch (RuntimeException failure) { transferAuditFailure(correlationId, failure); }
            }
            for (var item : gained) {
                try {
                    recordGained(player, item, gainedReason, correlationId, "");
                    if (gainedReason == null || gainedReason.countsAsGain()) {
                        anomalies.itemGained(player, item.configId(), item.count());
                    }
                } catch (RuntimeException failure) { transferAuditFailure(correlationId, failure); }
            }
            if (!removed.isEmpty()) {
                notifySpaceFreed(player);
            }
        }
    }

    public PreparedTransfer prepareDebit(ScenePlayer player, Map<Integer, Long> counts, java.util.List<Long> guidsToTake) {
        var snapshot = player.bags().toState();
        var candidate = com.game.scene.player.PlayerBags.restore(snapshot);
        candidate.normalize(tables);
        var bag = candidate.bag(BagType.INVENTORY);
        var removed = new java.util.ArrayList<Bag.Drawn>();
        var instances = new java.util.ArrayList<com.game.player.store.state.BagItemState>();
        java.util.Set<Long> unique = new java.util.HashSet<>();
        if (!writable(player)) return failedTransfer(player, REFUSED);
        // 任何版本都不会成功的先判完；只差带新版本字段的单位、只差押在战斗里的记下来最后答（同基线 ApplyDebit），
        // 免得同包里的坏条目被一直重投
        boolean versionSkew = false;
        boolean held = false;
        for (var entry : counts.entrySet()) {
            int config = entry.getKey();
            long need = entry.getValue();
            var spec = tables.item(config);
            if (spec == null || !spec.stackable() || need <= 0
                    || bag.items().stream().anyMatch(item -> item.configId() == config && item.equipment() != null)) {
                return failedTransfer(player, INVALID_BUNDLE);
            }
            long plain = bag.plainQuantity(config);
            if (plain < need) {
                if (bag.total(config) < need) return failedTransfer(player, INVALID_BUNDLE);
                versionSkew = true;
                continue;
            }
            // 交易/寄售资产通道只允许扣纯可交易堆，严禁扣减 bound=true 仅自用物品。
            if (bag.plainTradableQuantity(config) < need) return failedTransfer(player, INVALID_BUNDLE);
            held |= plain - player.battleReservations().totalReserved(config) < need;
        }
        Map<Integer, Long> instanceCountsByConfig = new java.util.HashMap<>();
        for (long guid : guidsToTake) {
            var item = bag.item(guid);
            if (!unique.add(guid) || item == null || item.bound() || item.size() != 1) return failedTransfer(player, INVALID_BUNDLE);
            var spec = tables.item(item.configId());
            if (spec == null) {
                // 物品表行只增不删，查不到只可能是更新版本或还没热更到本节点的行
                versionSkew = true;
            } else if (spec.maxStackSize() != 1) {
                return failedTransfer(player, INVALID_BUNDLE);
            }
            instanceCountsByConfig.merge(item.configId(), 1L, Long::sum);
            var raw = snapshot.getItemsList().stream().filter(stored -> stored.getItemUuid() == guid).findFirst().orElseThrow();
            instances.add(raw.toBuilder().clearPos().clearBagType().clearAcquireSeq().build());
        }
        for (var entry : instanceCountsByConfig.entrySet()) {
            long reserved = player.battleReservations().totalReserved(entry.getKey());
            held |= reserved > 0L && bag.total(entry.getKey()) - reserved < entry.getValue();
        }
        if (versionSkew || held) return failedTransfer(player, versionSkew ? VERSION_SKEW : HELD_FOR_BATTLE);
        for (var entry : new TreeMap<>(counts).entrySet()) removed.addAll(bag.drainPlainExact(entry.getKey(), entry.getValue(), true).drawn());
        for (var instance : instances) {
            bag.takeInstance(instance.getItemUuid());
            removed.add(new Bag.Drawn(instance.getItemUuid(), instance.getConfigId(), 1));
        }
        return new PreparedTransfer(player, candidate, instances, removed, java.util.List.of(), 0);
    }

    /**
     * 付款撤销扣回（{@code TX_PAYMENT_REVERSAL}）：按配置号与数量跨全部包（{@link #CLAWBACK_ORDER}）拿回，绑定的、不可叠加的、穿在身上的都算，
     * 免得把刚充值得来的东西存进仓库或穿上身就扣不到。真不够是终局拒绝（转人工，不透支）；只差带新版本字段的单位回 {@link #VERSION_SKEW}，
     * 只差押在战斗里的回 {@link #HELD_FOR_BATTLE}。同基线 asset_op_system.cpp ApplyDebit 的 isPaymentReversal 分支。
     *
     * @param counts 配置号 → 数量；配置号都查得到表行（资产通道先挡掉版本错位）
     */
    public PreparedTransfer preparePaymentReversal(ScenePlayer player, Map<Integer, Long> counts) {
        if (!writable(player)) return failedTransfer(player, REFUSED);
        var candidate = com.game.scene.player.PlayerBags.restore(player.bags().toState());
        candidate.normalize(tables);
        var removed = new java.util.ArrayList<Bag.Drawn>();
        boolean versionSkew = false;
        boolean held = false;
        for (var entry : new TreeMap<>(counts).entrySet()) {
            var taken = takeAcrossBags(player, candidate, entry.getKey(), entry.getValue(), guid -> true);
            if (taken.stream().mapToLong(Bag.Drawn::count).sum() < entry.getValue()) {
                switch (shortageReason(player, entry.getKey())) {
                    case VERSION_SKEW -> versionSkew = true;
                    case HELD_FOR_BATTLE -> held = true;
                    default -> {
                        return failedTransfer(player, INVALID_BUNDLE);
                    }
                }
            }
            removed.addAll(taken);
        }
        if (versionSkew || held) return failedTransfer(player, versionSkew ? VERSION_SKEW : HELD_FOR_BATTLE);
        return new PreparedTransfer(player, candidate, java.util.List.of(), removed, java.util.List.of(), 0);
    }

    /**
     * 从候选背包里按 {@link #CLAWBACK_ORDER} 拿走某配置至多 {@code want} 个：可叠加的普通物按数量抽（绑定堆优先），不可叠加物与装备逐件拿
     * （guid 无符号升序）。押在战斗里的数量留在人物背包不动，带新版本字段的单位不碰。
     *
     * @param pickable 逐件拿时哪些实例可以拿
     */
    private java.util.List<Bag.Drawn> takeAcrossBags(ScenePlayer player, com.game.scene.player.PlayerBags candidate, int config,
                                                     long want, java.util.function.LongPredicate pickable) {
        var spec = tables.item(config);
        boolean byQuantity = spec.stackable() && spec.equipKind() == 0;
        var taken = new java.util.ArrayList<Bag.Drawn>();
        long remaining = want;
        for (BagType type : CLAWBACK_ORDER) {
            Bag bag = candidate.bag(type);
            var instances = byQuantity ? java.util.List.<Long>of() : bag.items().stream()
                    .filter(item -> item.configId() == config && item.size() == 1 && !item.carriesNewerVersionFields())
                    .map(com.game.scene.player.BagItem::guid).sorted(Long::compareUnsigned).toList();
            long available = byQuantity ? bag.plainQuantity(config) : instances.size();
            if (type == BagType.INVENTORY) {
                available = Math.max(0L, available - player.battleReservations().totalReserved(config));
            }
            long take = Math.min(available, remaining);
            if (byQuantity) {
                taken.addAll(bag.drainPlainExact(config, take));
                remaining -= take;
                continue;
            }
            for (long guid : instances.stream().filter(pickable::test).limit(take).toList()) {
                bag.takeInstance(guid);
                taken.add(new Bag.Drawn(guid, config, 1));
                remaining--;
            }
        }
        return taken;
    }

    /** 跨包拿不够时差在哪：带新版本字段（或放在更新版本才有的包里）的单位、押在战斗里的单位，都没有就是真不够（0）。 */
    private static int shortageReason(ScenePlayer player, int config) {
        boolean newer = player.bags().toState().getItemsList().stream().anyMatch(item -> item.getConfigId() == config
                && (!item.getUnknownFields().asMap().isEmpty() || BagType.ofCode(item.getBagType()) == null));
        if (newer) return VERSION_SKEW;
        return player.battleReservations().totalReserved(config) > 0L ? HELD_FOR_BATTLE : 0;
    }

    /** 角色本人消费可叠加消耗品（支持绑定仅自用券与可交易堆，用于易容卡、灵宠幻化符、技能特效卷等自用解锁）；押在战斗里的不算。 */
    public PreparedTransfer prepareSelfConsume(ScenePlayer player, Map<Integer, Long> counts) {
        if (!writable(player)) return failedTransfer(player, REFUSED);
        var snapshot = player.bags().toState();
        var candidate = com.game.scene.player.PlayerBags.restore(snapshot);
        candidate.normalize(tables);
        var bag = candidate.bag(BagType.INVENTORY);
        var removed = new java.util.ArrayList<Bag.Drawn>();
        for (var entry : counts.entrySet()) {
            var spec = tables.item(entry.getKey());
            if (spec == null || !spec.stackable() || entry.getValue() <= 0
                    || bag.plainQuantity(entry.getKey()) - player.battleReservations().totalReserved(entry.getKey()) < entry.getValue()
                    || bag.items().stream().anyMatch(item -> item.configId() == entry.getKey() && item.equipment() != null)) {
                return failedTransfer(player, INVALID_BUNDLE);
            }
        }
        for (var entry : new TreeMap<>(counts).entrySet()) removed.addAll(bag.drainPlainExact(entry.getKey(), entry.getValue()));
        return new PreparedTransfer(player, candidate, java.util.List.of(), removed, java.util.List.of(), 0);
    }

    /** 规划资产通道入包；交易退回本人托管资产（{@code !reason.countsAsGain()}）不受全服与单人获取封禁约束。 */
    public PreparedTransfer prepareCredit(ScenePlayer player, Map<Integer, Long> counts,
                                           java.util.List<com.game.player.store.state.BagItemState> instances,
                                           AssetAudit.Reason reason) {
        if (!writable(player)) return failedTransfer(player, REFUSED);
        boolean countsAsGain = reason == null || reason.countsAsGain();
        var candidate = com.game.scene.player.PlayerBags.restore(player.bags().toState());
        candidate.normalize(tables);
        var bag = candidate.bag(BagType.INVENTORY);
        var gained = new java.util.ArrayList<Bag.Written>();
        if (countsAsGain) {
            for (int config : counts.keySet()) if (isItemGainBlocked(player, config)) return failedTransfer(player, ITEM_BLOCKED);
            for (var instance : instances) if (isItemGainBlocked(player, instance.getConfigId())) return failedTransfer(player, ITEM_BLOCKED);
        }
        if (!counts.isEmpty()) {
            var result = bag.add(counts, tables, guids);
            if (!result.ok()) return failedTransfer(player, result.tip());
            gained.addAll(result.written());
        }
        for (var instance : instances) {
            if (candidate.toState().getItemsList().stream().anyMatch(existing -> existing.getItemUuid() == instance.getItemUuid())) return failedTransfer(player, Bag.INVALID_PARAM);
            int tip = bag.putInstance(instance, tables);
            if (tip != 0) return failedTransfer(player, tip);
            gained.add(new Bag.Written(instance.getConfigId(), 1, java.util.List.of(instance.getItemUuid())));
        }
        return new PreparedTransfer(player, candidate, java.util.List.of(), java.util.List.of(), gained, 0);
    }

    private PreparedTransfer failedTransfer(ScenePlayer player, int tip) {
        return new PreparedTransfer(player, null, java.util.List.of(), java.util.List.of(), java.util.List.of(), tip);
    }

    /** 消耗、主包掉落和临时格溢出一起规划；包满/封禁/铸号失败时原玩家零改动。 */
    public PreparedTransfer prepareBattle(ScenePlayer player,Map<Integer,Long> consumed,Map<Integer,Long> gained) {
        return prepareBattle(player, 0L, consumed, gained);
    }

    /** 消耗（扣减上限保留别的局预留数量）、主包掉落和临时格溢出一起规划；包满/封禁/铸号失败时原玩家零改动。 */
    public PreparedTransfer prepareBattle(ScenePlayer player, long battleId, Map<Integer,Long> consumed, Map<Integer,Long> gained) {
        if(!writable(player))return failedTransfer(player,REFUSED);
        var snapshot=player.bags().toState();
        if(!snapshot.getUnknownFields().asMap().isEmpty())return failedTransfer(player,Bag.INVALID_PARAM);
        for(var request:consumed.entrySet()){
            var spec=tables.item(request.getKey());
            if(request.getKey()==0||request.getValue()<=0||spec==null||spec.maxStack()==0||tables.hasUnknownItemSchema(request.getKey()))
                return failedTransfer(player,Bag.INVALID_PARAM);
        }
        // 不把未来版本实例当普通数量扣减；无关opaque实例仍由原候选逐字保留。
        for(var item:snapshot.getItemsList())if(consumed.containsKey(item.getConfigId())
                &&(item.hasEquipment()||item.hasSealedSkillBook()||!item.getUnknownFields().asMap().isEmpty()||item.getItemUuid()==0||item.getItemUuid()==-1L||item.getStackSize()==0))
            return failedTransfer(player,Bag.INVALID_PARAM);
        var candidate=com.game.scene.player.PlayerBags.restore(snapshot);candidate.normalize(tables);
        var inventory=candidate.bag(BagType.INVENTORY);
        var removed=new java.util.ArrayList<Bag.Drawn>();var written=new java.util.ArrayList<Bag.Written>();
        for(var entry:consumed.entrySet()) {
            long otherReserved = battleId == 0L ? 0L : player.battleReservations().reservedByOtherBattles(battleId, entry.getKey());
            long maxDeductible = Math.max(0L, inventory.total(entry.getKey()) - otherReserved);
            long toDrain = Math.min(entry.getValue(), maxDeductible);
            if (toDrain > 0L) {
                removed.addAll(inventory.drainClamped(entry.getKey(), toDrain));
            }
        }
        for(var entry:new TreeMap<>(gained).entrySet()) {
            if(isItemGainBlocked(player, entry.getKey()))return failedTransfer(player,ITEM_BLOCKED);
            long before=inventory.total(entry.getKey());
            var first=inventory.add(Map.of(entry.getKey(),entry.getValue()),tables,guids);written.addAll(first.written());
            long credited=inventory.total(entry.getKey())-before;
            long remaining=entry.getValue()-credited;
            if(remaining<0)throw new IllegalStateException("战斗背包候选数量超过原件");
            if(remaining>0){
                var overflow=candidate.bag(BagType.TEMPORARY).add(Map.of(entry.getKey(),remaining),tables,guids);
                if(!overflow.ok())return failedTransfer(player,overflow.tip());written.addAll(overflow.written());
            }else if(!first.ok())return failedTransfer(player,first.tip());
        }
        return new PreparedTransfer(player,candidate,java.util.List.of(),removed,written,0);
    }

    private static void transferAuditFailure(long correlationId, RuntimeException failure) {
        // 玩家状态已原子提交，不能因旁路审计异常跳过同SQL存档的幂等账本、导致重投二次扣发。
        org.slf4j.LoggerFactory.getLogger(BagService.class).error("资产转移审计失败，需按操作号对账 correlation={} reason={}",
                Long.toUnsignedString(correlationId), failure.getClass().getSimpleName());
    }

    /** 换上新的全服产出封禁名单（逻辑线程上调用）。 */
    public void applyGlobalBlocks(GlobalGainBlocks blocks) {
        globalBlocks = blocks;
    }

    /** 全服封禁或本玩家个人物品获取封禁（GM 收件箱类型 5 / 6）统一判定入口。 */
    public boolean isItemGainBlocked(ScenePlayer player, int configId) {
        return globalBlocks.blocksItem(configId) || player.itemGainBlock().isBlocked(configId);
    }

    /** 封锁指定玩家今后获得某物品配置号（GM 收件箱类型 5；幂等，允许配置号暂未出现在本节点物品表中）。 */
    public int blockItemGain(ScenePlayer player, int itemConfigId) {
        if (!writable(player) || itemConfigId == 0) {
            return REFUSED;
        }
        if (tables.item(itemConfigId) == null) {
            org.slf4j.LoggerFactory.getLogger(BagService.class).warn(
                    "封锁物品获取的配置号不在本节点物品表中，仍照常落盘 player={} item_config_id={}",
                    Long.toUnsignedString(player.playerId()), Integer.toUnsignedString(itemConfigId));
        }
        player.itemGainBlock().block(itemConfigId);
        return 0;
    }

    /** 解除指定玩家对某物品配置号的获取封锁（GM 收件箱类型 6；幂等）。 */
    public int unblockItemGain(ScenePlayer player, int itemConfigId) {
        if (!writable(player) || itemConfigId == 0) {
            return REFUSED;
        }
        player.itemGainBlock().unblock(itemConfigId);
        return 0;
    }

    /**
     * 进场景前规整存档（{@code PlayerInitializer}）：结构性损坏抛异常，按进场失败处理（不会把坏档当成空包存回去）。
     */
    public void initializeOnLoad(ScenePlayer player) {
        player.bags().normalize(tables);
    }

    /**
     * 入包流水。不可叠加物一件一条：{@code item_uuid} 是回收与追溯的键，只记第一件的话其余几件无从点名，批量回收也动不了它们；
     * 可叠加物的实例号会随并堆变，记一条总量（同基线 bag_service.cpp LogItemsCreated）。
     */
    private void recordGained(ScenePlayer player, Bag.Written written, AssetAudit.Reason reason, long correlationId, String extra) {
        var spec = tables.item(written.configId());
        if (spec != null && !spec.stackable() && written.guids().size() == written.count()) {
            for (long guid : written.guids()) {
                audit.itemGained(player.playerId(), guid, written.configId(), 1, reason, correlationId, extra);
            }
            return;
        }
        audit.itemGained(player.playerId(), written.guids().getFirst(), written.configId(), written.count(), reason,
                correlationId, extra);
    }

    /**
     * 批量入包（基线 BagService::AddItems(map)）：闸 → 容器整批原子写入 → 入包流水（{@link #recordGained}）+ 异常检测，每个被淘汰的实例一条销毁流水。
     *
     * @param counts        配置号 → 数量
     * @param correlationId 流水关联号（0 = 无）
     * @param extra         流水附加信息 JSON（空 = 无）
     * @return 0 成功；1005 被封禁 / 冻结；其余见 {@link Bag#add}（批量满包是 {@link Bag#NO_SPACE}）
     */
    public Bag.AddResult addItems(ScenePlayer player, BagType type, Map<Integer, Long> counts, AssetAudit.Reason reason,
                                  long correlationId, String extra) {
        return addItems(player, type, counts, false, reason, correlationId, extra);
    }

    /** 批量入包，支持按 {@code bound} 隔离入绑定堆或可交易堆。 */
    public Bag.AddResult addItems(ScenePlayer player, BagType type, Map<Integer, Long> counts, boolean bound,
                                  AssetAudit.Reason reason, long correlationId, String extra) {
        if (!writable(player)) {
            return new Bag.AddResult(REFUSED, java.util.List.of(), java.util.List.of());
        }
        boolean countsAsGain = reason == null || reason.countsAsGain();
        TreeMap<Integer, Long> ordered = new TreeMap<>(Integer::compareUnsigned);
        ordered.putAll(counts);
        if (countsAsGain) {
            for (int configId : ordered.keySet()) {
                if (isItemGainBlocked(player, configId)) {
                    metrics.gainBlocked(RedisGainBlockSource.ITEM);
                    return new Bag.AddResult(ITEM_BLOCKED, java.util.List.of(), java.util.List.of());
                }
            }
        }
        Bag.AddResult result = player.bags().bag(type).add(ordered, bound, tables, guids);
        for (Bag.Removed evicted : result.evicted()) {
            audit.itemDestroyed(player.playerId(), evicted.guid(), evicted.configId(), evicted.size(),
                    AssetAudit.Reason.ITEM_DESTROY, 0, "");
        }
        for (Bag.Written written : result.written()) {
            recordGained(player, written, reason, correlationId, extra);
            if (countsAsGain) {
                anomalies.itemGained(player, written.configId(), written.count());
            }
        }
        return result;
    }

    /**
     * 玩家整理（192 SortBag；基线 SortByPlayerRequest = MergeAndCompact(kMergeAndReorder)）。合并掉的空实例各记一条数量 0 的销毁流水。
     * 调用方先判背包是否可整理（只允许人物背包与仓库）。
     *
     * @return null = 被闸拒绝（1005）；否则整理结果
     */
    public Bag.SortResult sortByPlayer(ScenePlayer player, BagType type) {
        if (!writable(player)) {
            return null;
        }
        Bag.SortResult result = player.bags().bag(type).mergeAndCompact(true, tables);
        for (Bag.Removed retired : result.retired()) {
            audit.itemDestroyed(player.playerId(), retired.guid(), retired.configId(), 0, AssetAudit.Reason.ITEM_DESTROY,
                    0, "");
        }
        if ((type == BagType.INVENTORY || type == BagType.TEMPORARY) && !result.retired().isEmpty()) {
            notifySpaceFreed(player);
        }
        return result;
    }

    /** 192 在回合制战斗中被挡（{@code game.scene.battle.gate.rejects{gate=bag_sort}}；闸在入口 BagFeature，这里只计数）。 */
    public void battleGateRejected() {
        metrics.battleGateReject(SceneMetrics.BattleGate.BAG_SORT);
    }

    /**
     * 374 从临时格取回到人物背包（全或无；对齐 C++ {@code PlayerBagSystem::RetrieveTemporary}）。
     * 参数二选一先于状态校验；只拦交接冻结（6017），战斗中放行以便两包满延后结算时腾位补发。
     */
    public int retrieveTemporary(ScenePlayer player, long itemId, boolean takeAll) {
        if ((itemId != 0) == takeAll) {
            return REFUSED;
        }
        if (player.frozen()) {
            return com.game.table.BagErrorTip.bag_error.kBagTemporaryRetrieveBusy_VALUE;
        }
        Bag temporary = player.bags().bag(BagType.TEMPORARY);
        java.util.List<Long> targetGuids = new java.util.ArrayList<>();
        if (takeAll) {
            for (com.game.scene.player.BagItem item : temporary.itemsByAcquireOrder()) {
                targetGuids.add(item.guid());
            }
            if (targetGuids.isEmpty()) {
                return 0;
            }
        } else {
            if (temporary.item(itemId) == null) {
                return com.game.table.BagErrorTip.bag_error.kBagTemporaryItemNotFound_VALUE;
            }
            targetGuids.add(itemId);
        }
        com.game.scene.player.PlayerBags candidate = com.game.scene.player.PlayerBags.restore(player.bags().toState());
        candidate.normalize(tables);
        Bag candTemp = candidate.bag(BagType.TEMPORARY);
        Bag candInv = candidate.bag(BagType.INVENTORY);
        for (long guid : targetGuids) {
            com.game.scene.player.BagItem pulled = candTemp.takeAny(guid);
            if (pulled == null) {
                return com.game.table.BagErrorTip.bag_error.kBagTemporaryItemNotFound_VALUE;
            }
            int tip = candInv.moveInFromTemporary(pulled, tables);
            if (tip != 0) {
                return tip == Bag.NO_SPACE || tip == com.game.table.BagErrorTip.bag_error.kBagAddItemBagFull_VALUE
                        ? com.game.table.BagErrorTip.bag_error.kBagTemporaryRetrieveBagFull_VALUE
                        : tip;
            }
        }
        player.bags().commitPrepared(candidate);
        notifySpaceFreed(player);
        return 0;
    }

    /**
     * 按持有夹紧的批量扣除（回合制战斗结算的消耗，scene-battle-spec §7.11 h 步；基线 {@code RemoveItemsClamped}）：每个配置（无符号升序）
     * 按<b>格子号升序</b>抽取（D22），扣不满不报错；每个被抽到的实例记一条销毁流水（{@code reason}、关联号、附加信息由调用方给）。
     * 闸：冻结中什么都不扣（返回空表；调用方已排除冻结）。<b>不判战斗在途</b>（D48）。
     *
     * @param counts 配置号 → 请求扣除的数量（每项 1 .. 2^32−1）
     * @return 配置号 → 实扣数量（扣到 0 的配置不出现）
     */
    public Map<Integer, Long> removeClamped(ScenePlayer player, BagType type, Map<Integer, Long> counts,
                                            AssetAudit.Reason reason, long correlationId, String extra) {
        if (!writable(player)) {
            return Map.of();
        }
        TreeMap<Integer, Long> ordered = new TreeMap<>(Integer::compareUnsigned);
        ordered.putAll(counts);
        Map<Integer, Long> removed = new TreeMap<>(Integer::compareUnsigned);
        Bag bag = player.bags().bag(type);
        for (Map.Entry<Integer, Long> e : ordered.entrySet()) {
            long total = 0;
            for (Bag.Drawn drawn : bag.drainClamped(e.getKey(), e.getValue())) {
                audit.itemDestroyed(player.playerId(), drawn.guid(), drawn.configId(), drawn.count(), reason, correlationId,
                        extra);
                total += drawn.count();
            }
            if (total > 0) {
                removed.put(e.getKey(), total);
            }
        }
        if ((type == BagType.INVENTORY || type == BagType.TEMPORARY) && !removed.isEmpty()) {
            notifySpaceFreed(player);
        }
        return removed;
    }

    /**
     * 只合并、不重排（基线 {@code MergeAndCompact(kMergeOnly)}，结算扣药之后用）。合并掉的空实例各记一条数量 0 的销毁流水。
     */
    public void mergeOnly(ScenePlayer player, BagType type) {
        if (!writable(player)) {
            return;
        }
        Bag.SortResult result = player.bags().bag(type).mergeAndCompact(false, tables);
        for (Bag.Removed retired : result.retired()) {
            audit.itemDestroyed(player.playerId(), retired.guid(), retired.configId(), 0, AssetAudit.Reason.ITEM_DESTROY, 0, "");
        }
        if ((type == BagType.INVENTORY || type == BagType.TEMPORARY) && !result.retired().isEmpty()) {
            notifySpaceFreed(player);
        }
    }

    /** 冻结闸：跨节点换图的交出事务在途（{@link ScenePlayer#frozen()}）时拒绝写（基线回 1005）——冻结快照已在写库，之后的改动会随实例移除而丢。
     * 选目标中（RESOLVING）不冻结，照常写。跨 zone 交接（5.4）共用同一个冻结状态。
     */
    private static boolean writable(ScenePlayer player) {
        return !player.frozen();
    }

    public static final int WAREHOUSE_DEFAULT_CAPACITY = 200;
    public static final int WAREHOUSE_EXPAND_STEP = 20;
    public static final int WAREHOUSE_MAX_CAPACITY = 300;
    public static final long WAREHOUSE_EXPAND_PRICE_DIAMOND = 60L;

    public record ExpandWarehouseOutcome(int tip, boolean replayed, int newCapacity, long spentDiamond, boolean changed) {
    }

    /**
     * 600 仓库永久扩容（+20 格，最高 300 格，60 真实灵石，绝不扣绑石，带 client_request_id 幂等）。冻结或战斗中回 6017，重放不受这道闸影响。
     * {@code newCapacity} 为 0 = 没走到报价这一步（请求非法、忙）；其余结局都带当前或扩容后的格数。
     */
    public ExpandWarehouseOutcome expandWarehouseCapacity(ScenePlayer player,
                                                          com.game.scene.currency.CurrencyService currency,
                                                          com.game.proto.ExpandBagCapacityRequest request) {
        long reqId = request.getClientRequestId();
        if (reqId == 0L || request.getBagType() != BagType.WAREHOUSE.code()) {
            return new ExpandWarehouseOutcome(REFUSED, false, 0, 0L, false);
        }
        var ledger = player.clientRequestLedger();
        if (!ledger.isValid()) {
            return new ExpandWarehouseOutcome(com.game.table.CommonErrorTip.common_error.kServiceUnavailable_VALUE,
                    false, 0, 0L, false);
        }
        var fp = com.game.scene.player.PlayerClientRequestLedger.fingerprint(
                request.toBuilder().clearClientRequestId().build());
        var check = ledger.check(reqId, com.game.scene.player.PlayerClientRequestLedger.KIND_EXPAND_BAG_CAPACITY, fp);
        if (check.verdict() == com.game.scene.player.PlayerClientRequestLedger.Verdict.MISMATCH) {
            return new ExpandWarehouseOutcome(REFUSED, false, 0, 0L, false);
        }
        if (check.verdict() == com.game.scene.player.PlayerClientRequestLedger.Verdict.REPLAY) {
            return new ExpandWarehouseOutcome(0, true, check.record().getBagExpandNewCapacity(),
                    check.record().getBagExpandSpentDiamond(), false);
        }
        if (!writable(player) || player.inBattle()) {
            if (player.inBattle()) {
                battleGateRejected();
            }
            return new ExpandWarehouseOutcome(com.game.table.BagErrorTip.bag_error.kBagTemporaryRetrieveBusy_VALUE,
                    false, 0, 0L, false);
        }
        Bag warehouse = player.bags().bag(BagType.WAREHOUSE);
        int curCap = Math.max(WAREHOUSE_DEFAULT_CAPACITY, warehouse.capacity());
        if (curCap >= WAREHOUSE_MAX_CAPACITY) {
            return new ExpandWarehouseOutcome(com.game.table.BagErrorTip.bag_error.kBagExpandMaxReached_VALUE,
                    false, curCap, 0L, false);
        }
        if (request.getExpectedCapacity() != curCap
                || request.getExpectedPriceDiamond() != WAREHOUSE_EXPAND_PRICE_DIAMOND) {
            return new ExpandWarehouseOutcome(com.game.table.BagErrorTip.bag_error.kBagExpandPriceChanged_VALUE,
                    false, curCap, 0L, false);
        }
        if (player.wallet().balance(com.game.scene.player.Wallet.DIAMOND) < WAREHOUSE_EXPAND_PRICE_DIAMOND) {
            return new ExpandWarehouseOutcome(com.game.table.AssetErrorTip.asset_error.kAssetCurrencyInsufficient_VALUE,
                    false, curCap, 0L, false);
        }
        var deducted = currency.deduct(player, com.game.scene.player.Wallet.DIAMOND, WAREHOUSE_EXPAND_PRICE_DIAMOND,
                AssetAudit.Reason.BAG_EXPAND, reqId);
        if (!deducted.ok()) {
            return new ExpandWarehouseOutcome(deducted.tipId(), false, curCap, 0L, false);
        }
        int nextCap = Math.min(WAREHOUSE_MAX_CAPACITY, curCap + WAREHOUSE_EXPAND_STEP);
        warehouse.ensureCapacity(nextCap);
        ledger.remember(com.game.player.store.state.ClientRequestRecordState.newBuilder()
                .setKey(reqId)
                .setKind(com.game.scene.player.PlayerClientRequestLedger.KIND_EXPAND_BAG_CAPACITY)
                .setFingerprint(fp)
                .setBagExpandNewCapacity(nextCap)
                .setBagExpandSpentDiamond(WAREHOUSE_EXPAND_PRICE_DIAMOND));
        return new ExpandWarehouseOutcome(0, false, nextCap, WAREHOUSE_EXPAND_PRICE_DIAMOND, true);
    }
}
