package com.game.scene.player;

import com.game.scene.player.ItemCatalog.ItemSpec;
import com.game.table.BagErrorTip;
import com.game.table.CommonErrorTip;
import com.google.protobuf.UnknownFieldSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 一个背包（只在场景逻辑线程上读写）：实例（guid → 物品）+ 格子（格子号 → 物品），两层始终一致，实例数 ≤ 容量。
 * 规则同 mmorpg {@code bag_system.cpp}，入口只有生产在用的那几个：批量入包（规划 → 铸号 → 淘汰 → 写入）、整理（合并 + 重排）。
 *
 * <ul>
 *   <li>堆叠：同配置先填既有未满堆，剩余按堆叠上限切新实例；不可叠加物品每件一个实例。</li>
 *   <li>扁平布局一个实例一格、first-fit；装备栏按部位分桶（Item.equip_kind ↔ EquipSlot 行，槽号 &lt; 容量且空着），
 *       同部位的几种配置共享槽位预算，部位为 0 的物品进不了装备栏。</li>
 *   <li>临时格满了淘汰最早入包的实例：先算到不动点（被挤掉的可能正是要并入的未满堆）再动手；腾不够一件都不动。</li>
 *   <li>整批原子：任何检查不过都在改状态之前返回（零写入、零淘汰）。号先一次铸齐，铸不出来回 6004。</li>
 * </ul>
 *
 * <p>与基线的差异（有意）：遍历顺序确定（基线依赖 EnTT 遍历序，未定义）——并堆、合并分组、淘汰都按 {@link BagItem#ACQUIRE_ORDER}，
 * 批量按配置号升序；扣空的实例当场回收，不留数量为 0 的「僵尸堆」。
 */
public final class Bag {

    static final int OK = 0;
    /** 物品表里没有这个配置（基线 LookupItemOrReturnError 回的码）。 */
    public static final int INVALID_TABLE_ID = CommonErrorTip.common_error.kInvalidTableId_VALUE;
    /** 表数据错误（堆叠上限为 0）。 */
    public static final int INVALID_TABLE_DATA = CommonErrorTip.common_error.kInvalidTableData_VALUE;
    /** 参数错误（数量为 0 或越界）、物品 guid 发不出来。 */
    public static final int INVALID_PARAM = BagErrorTip.bag_error.kBagAddItemInvalidParam_VALUE;
    /** 放不下（基线批量入包的满包码，名字起错了但语义就是空间不足）。 */
    public static final int NO_SPACE = BagErrorTip.bag_error.kBagInsufficientBagSpace_VALUE;

    private static final long MAX_COUNT = 0xFFFF_FFFFL;

    private final BagType type;
    private BagItem[] cells;
    private final Map<Long, BagItem> byGuid = new HashMap<>();
    private long nextAcquireSeq = 1;

    Bag(BagType type, int capacity) {
        this.type = type;
        this.cells = new BagItem[capacity];
    }

    public BagType type() {
        return type;
    }

    public void ensureCapacity(int minimum) {
        if (cells.length < minimum) cells = java.util.Arrays.copyOf(cells, minimum);
    }

    public int capacity() {
        return cells.length;
    }

    public int itemCount() {
        return byGuid.size();
    }

    public int freeCells() {
        return cells.length - byGuid.size();
    }

    public BagItem item(long guid) {
        return byGuid.get(guid);
    }

    /** 托管已预检的非叠加实例；调用者在候选背包上操作，统一提交后才对玩家可见。 */
    public void takeInstance(long guid) {
        BagItem item = byGuid.get(guid);
        if (item == null || item.size() != 1) throw new IllegalArgumentException("待托管实例不存在或数量非法");
        remove(item);
    }

    /** 恢复既有实例，保留unknown字段；目标布局/入包序重新分配，绝不按模板重铸。 */
    public int putInstance(com.game.player.store.state.BagItemState source, ItemCatalog catalog) {
        var spec = catalog.item(source.getConfigId());
        if (source.getItemUuid() == 0 || source.getItemUuid() == -1L || source.getStackSize() != 1
                || spec == null || spec.maxStackSize() != 1 || byGuid.containsKey(source.getItemUuid()) || nextAcquireSeq == 0) {
            return INVALID_PARAM;
        }
        int slot = slotForNew(spec, catalog);
        if (slot < 0) return NO_SPACE;
        BagItem restored = new BagItem(source.getItemUuid(), source.getConfigId(), 1, nextAcquireSeq++,
                source.getBound(), source.getUnknownFields());
        if (source.hasEquipment()) restored.equipment(source.getEquipment());
        if (source.hasSealedSkillBook()) restored.sealedSkillBook(source.getSealedSkillBook());
        place(restored, slot);
        return OK;
    }

    /** 按入包先后（{@link BagItem#ACQUIRE_ORDER}）返回全部实例。 */
    public List<BagItem> itemsByAcquireOrder() {
        List<BagItem> out = new ArrayList<>(byGuid.values());
        out.sort(BagItem.ACQUIRE_ORDER);
        return out;
    }

    /** 从当前背包取出任意实例（用于临时格向人物背包搬运的候选副本）。 */
    public BagItem takeAny(long guid) {
        BagItem item = byGuid.get(guid);
        if (item == null) {
            return null;
        }
        remove(item);
        return item;
    }

    /**
     * 将临时格中的实例原样搬入本包（在候选背包上调用）：可叠加且无装备/未知字段的物品先并入既有未满堆，
     * 剩余数量仍沿用原 guid 落空位；装备或不可叠加实例整件保留 guid、词条、强化、宝石与未知字段。
     */
    public int moveInFromTemporary(BagItem source, ItemCatalog catalog) {
        ItemSpec spec = catalog.item(source.configId());
        if (spec == null) {
            return INVALID_TABLE_ID;
        }
        if (spec.maxStackSize() == 0) {
            return INVALID_TABLE_DATA;
        }
        if (source.guid() == 0 || source.guid() == -1L || source.size() <= 0 || byGuid.containsKey(source.guid()) || nextAcquireSeq == 0) {
            return INVALID_PARAM;
        }
        boolean plainStackable = spec.stackable() && plain(source);
        if (plainStackable) {
            long maxStack = Integer.toUnsignedLong(spec.maxStackSize());
            List<BagItem> partials = new ArrayList<>();
            long mergeCap = 0;
            for (BagItem existing : itemsByAcquireOrder()) {
                if (existing.configId() == source.configId() && existing.bound() == source.bound()
                        && plain(existing) && existing.size() < maxStack) {
                    partials.add(existing);
                    mergeCap += maxStack - existing.size();
                }
            }
            long remaining = Math.max(0L, source.size() - mergeCap);
            int slot = -1;
            if (remaining > 0) {
                slot = slotForNew(spec, catalog);
                if (slot < 0) {
                    return NO_SPACE;
                }
            }
            long left = source.size();
            for (BagItem target : partials) {
                if (left == 0) {
                    break;
                }
                long add = Math.min(left, maxStack - target.size());
                target.size(target.size() + add);
                left -= add;
            }
            if (left > 0) {
                BagItem placed = new BagItem(source.guid(), source.configId(), left, nextAcquireSeq++,
                        source.bound(), source.unknownFields());
                place(placed, slot);
            }
            return OK;
        }
        int slot = slotForNew(spec, catalog);
        if (slot < 0) {
            return NO_SPACE;
        }
        BagItem moved = new BagItem(source.guid(), source.configId(), source.size(), nextAcquireSeq++,
                source.bound(), source.unknownFields());
        moved.equipment(source.equipment());
        moved.sealedSkillBook(source.sealedSkillBook());
        place(moved, slot);
        return OK;
    }

    /** 全部实例，按格子号升序。 */
    public List<BagItem> items() {
        List<BagItem> out = new ArrayList<>(byGuid.size());
        for (BagItem item : cells) {
            if (item != null) {
                out.add(item);
            }
        }
        return out;
    }

    /** 某配置的持有总量。 */
    public long total(int configId) {
        long total = 0;
        for (BagItem item : byGuid.values()) {
            if (item.configId() == configId) {
                total += item.size();
            }
        }
        return total;
    }

    /** 某配置的可交易（bound=false）持有总量。 */
    public long totalTradable(int configId) {
        long total = 0;
        for (BagItem item : byGuid.values()) {
            if (item.configId() == configId && !item.bound()) {
                total += item.size();
            }
        }
        return total;
    }

    // ================================================================ 入包

    /**
     * 一个配置的写入回执。
     *
     * @param guids 写到的实例：先是并入的既有堆（按实例序），再是新切出来的实例；第一个即基线 PrimaryWrittenGuid
     */
    public record Written(int configId, long count, List<Long> guids) {
    }

    /** 被淘汰（销毁）的实例：数量是销毁前的真实堆叠数。 */
    public record Removed(long guid, int configId, long size) {
    }

    /** 入包结果：{@code tip} 为 0 表示整批写入；否则什么都没改（{@code written} 与 {@code evicted} 都为空）。 */
    public record AddResult(int tip, List<Written> written, List<Removed> evicted) {

        static AddResult rejected(int tip) {
            return new AddResult(tip, List.of(), List.of());
        }

        public boolean ok() {
            return tip == OK;
        }
    }

    /** 一个配置的规划：并入哪些既有堆、切几个新实例。 */
    private record Need(int configId, long count, ItemSpec spec, List<BagItem> fillTargets, int newInstances) {
    }

    private record Plan(int tip, List<Need> needs, int newInstances) {
    }

    /**
     * 批量入包（基线 BagService::AddItems 的容器部分：ReserveForBatchAdd + 逐配置 AddItem）。整批原子。
     *
     * @param counts 配置号 → 数量（每项 1 .. 2^32−1）
     * @return 0 = 成功；6004 数量非法或发不出号；1001 表里没有；1002 堆叠上限为 0；{@link #NO_SPACE} 放不下（含装备栏部位不符）
     */
    public AddResult add(Map<Integer, Long> counts, ItemCatalog catalog, ItemGuids guids) {
        return add(counts, false, catalog, guids);
    }

    /** 批量入包，按 {@code bound} 隔离堆叠（绑定与可交易绝不跨堆合并）。 */
    public AddResult add(Map<Integer, Long> counts, boolean bound, ItemCatalog catalog, ItemGuids guids) {
        TreeMap<Integer, Long> ordered = new TreeMap<>(Integer::compareUnsigned);
        for (Map.Entry<Integer, Long> e : counts.entrySet()) {
            long count = e.getValue();
            if (count <= 0 || count > MAX_COUNT) {
                return AddResult.rejected(INVALID_PARAM);
            }
            ordered.put(e.getKey(), count);
        }
        if (ordered.isEmpty()) {
            return new AddResult(OK, List.of(), List.of());
        }
        Map<Integer, ItemSpec> specs = new LinkedHashMap<>();
        for (int configId : ordered.keySet()) {
            ItemSpec spec = catalog.item(configId);
            if (spec == null) {
                return AddResult.rejected(INVALID_TABLE_ID);
            }
            if (spec.maxStackSize() == 0) {
                return AddResult.rejected(INVALID_TABLE_DATA);
            }
            specs.put(configId, spec);
        }
        if (type.layout() == BagType.Layout.SLOTTED) {
            // 部位为 0 的物品进不了装备栏（基线 CanReserve 判否 → NO_SPACE）；同基线排在全部查表（1001 / 1002）之后
            for (ItemSpec spec : specs.values()) {
                if (spec.equipKind() == 0) {
                    return AddResult.rejected(NO_SPACE);
                }
            }
        }

        // 淘汰的不动点：先假设不淘汰；放不下时挤掉最早的若干个再重新规划（被挤掉的未满堆不能再并入），直到够用或无可再挤
        List<BagItem> fifo = type.evictsOldest() ? sortedItems(BagItem.ACQUIRE_ORDER) : List.of();
        int victimCount = 0;
        Plan plan;
        while (true) {
            Set<BagItem> victims = identitySet(fifo.subList(0, victimCount));
            plan = plan(ordered, specs, victims, bound);
            if (fits(plan, victims.size(), catalog)) {
                break;
            }
            if (!type.evictsOldest()) {
                return AddResult.rejected(NO_SPACE);
            }
            int deficit = plan.newInstances() - freeCells();
            if (deficit > fifo.size() || deficit <= victimCount) {
                return AddResult.rejected(NO_SPACE);
            }
            victimCount = deficit;
        }

        long[] minted = new long[0];
        if (plan.newInstances() > 0) {
            minted = guids.tryMint(plan.newInstances());
            if (minted == null || minted.length != plan.newInstances()) {
                return AddResult.rejected(INVALID_PARAM);
            }
        }

        // 掷值也先完成；随机源或规则抛错时不能留下部分淘汰、并堆或新实例。
        List<com.game.player.store.state.EquipmentState> equipment = new ArrayList<>(plan.newInstances());
        for (Need need : plan.needs()) {
            for (int i = 0; i < need.newInstances(); i++) equipment.add(catalog.createEquipment(need.configId()));
        }
        // 以下才改状态：先淘汰，再并堆，再切新实例
        List<Removed> evicted = new ArrayList<>(victimCount);
        for (BagItem victim : fifo.subList(0, victimCount)) {
            evicted.add(new Removed(victim.guid(), victim.configId(), victim.size()));
            remove(victim);
        }
        List<Written> written = new ArrayList<>(plan.needs().size());
        int nextGuid = 0;
        for (Need need : plan.needs()) {
            List<Long> touched = new ArrayList<>();
            long remaining = need.count();
            long max = need.spec().maxStack();
            for (BagItem target : need.fillTargets()) {
                if (remaining == 0) {
                    break;
                }
                long add = Math.min(max - target.size(), remaining);
                target.size(target.size() + add);
                remaining -= add;
                touched.add(target.guid());
            }
            while (remaining > 0) {
                long size = Math.min(max, remaining);
                BagItem item = new BagItem(minted[nextGuid], need.configId(), size, nextAcquireSeq++,
                        bound, UnknownFieldSet.getDefaultInstance());
                item.equipment(equipment.get(nextGuid++));
                place(item, slotForNew(need.spec(), catalog));
                remaining -= size;
                touched.add(item.guid());
            }
            written.add(new Written(need.configId(), need.count(), List.copyOf(touched)));
        }
        return new AddResult(OK, List.copyOf(written), List.copyOf(evicted));
    }

    private Plan plan(TreeMap<Integer, Long> counts, Map<Integer, ItemSpec> specs, Set<BagItem> excluded, boolean bound) {
        List<Need> needs = new ArrayList<>(counts.size());
        long total = 0;
        for (Map.Entry<Integer, Long> e : counts.entrySet()) {
            ItemSpec spec = specs.get(e.getKey());
            long max = spec.maxStack();
            List<BagItem> targets = new ArrayList<>();
            long room = 0;
            if (spec.stackable()) {
                for (BagItem item : sortedItems(BagItem.ACQUIRE_ORDER)) {
                    if (item.configId() == e.getKey() && item.bound() == bound && plain(item)
                            && item.size() < max && !excluded.contains(item)) {
                        targets.add(item);
                        room += max - item.size();
                    }
                }
            }
            long overflow = Math.max(0, e.getValue() - room);
            long instances = (overflow + max - 1) / max;
            total += instances;
            needs.add(new Need(e.getKey(), e.getValue(), spec, targets, (int) Math.min(instances, Integer.MAX_VALUE)));
        }
        return new Plan(OK, needs, (int) Math.min(total, Integer.MAX_VALUE));
    }

    private boolean fits(Plan plan, int victims, ItemCatalog catalog) {
        if (plan.newInstances() > freeCells() + victims) {
            return false;
        }
        if (type.layout() != BagType.Layout.SLOTTED) {
            return true;
        }
        // 装备栏：按部位汇总需求，每个部位的空槽要够（同部位的几种配置共享预算；不能用空格数判满）
        Map<Integer, Integer> demand = new HashMap<>();
        for (Need need : plan.needs()) {
            demand.merge(need.spec().equipKind(), need.newInstances(), Integer::sum);
        }
        for (Map.Entry<Integer, Integer> e : demand.entrySet()) {
            if (freeSlotsOfKind(e.getKey(), catalog) < e.getValue()) {
                return false;
            }
        }
        return true;
    }

    private int slotForNew(ItemSpec spec, ItemCatalog catalog) {
        if (type.layout() == BagType.Layout.SLOTTED) {
            return firstFreeSlotOfKind(spec.equipKind(), catalog);
        }
        return firstFreeCell();
    }

    // ================================================================ 按持有夹紧扣除

    /** 一个实例被抽走的部分（{@code count} 是这次抽走的数量；实例被抽空时当场回收）。 */
    public record Drawn(long guid, int configId, long count) {
    }

    /** 能安全按数量消费的普通单位；带装备段或更新版本字段的实例必须整件搬运。 */
    public long plainQuantity(int configId) {
        return byGuid.values().stream().filter(i -> i.configId() == configId && plain(i)).mapToLong(BagItem::size).sum();
    }

    /** 能安全按数量消费的纯可交易普通单位（不含 bound=true 堆）。 */
    public long plainTradableQuantity(int configId) {
        return byGuid.values().stream().filter(i -> i.configId() == configId && !i.bound() && plain(i)).mapToLong(BagItem::size).sum();
    }

    /** 普通单位精确扣减结果：附带是否实际消耗过绑定堆（用于防染毒绑定传导）。 */
    public record DrainOutcome(List<Drawn> drawn, boolean consumedBound) {
    }

    private static boolean plain(BagItem item) {
        return item.equipment() == null && item.sealedSkillBook() == null && item.unknownFields().asMap().isEmpty();
    }

    /** 装备材料的候选扣除：先问足量，再只抽普通单位（优先扣绑定堆，保留可交易堆），版本不认识的整实例保持原样。 */
    public List<Drawn> drainPlainExact(int configId, long count) {
        return drainPlainExact(configId, count, false).drawn();
    }

    /**
     * 按精确数量扣减普通单位；{@code tradableOnly=true} 时仅从可交易堆扣减，{@code false} 时优先扣绑定堆。
     */
    public DrainOutcome drainPlainExact(int configId, long count, boolean tradableOnly) {
        long available = tradableOnly ? plainTradableQuantity(configId) : plainQuantity(configId);
        if (count < 0 || available < count) throw new IllegalArgumentException("普通物品数量不足");
        List<BagItem> candidates = new ArrayList<>();
        for (BagItem item : items()) {
            if (item.configId() == configId && plain(item) && item.size() > 0 && (!tradableOnly || !item.bound())) {
                candidates.add(item);
            }
        }
        // 优先扣绑定堆，同绑定态按格子号升序（与 C++ ItemStore::DrainStacks 同口径）。
        candidates.sort(Comparator.comparing(BagItem::bound).reversed().thenComparingInt(BagItem::slot));
        List<Drawn> drawn = new ArrayList<>();
        boolean consumedBound = false;
        long remaining = count;
        for (BagItem item : candidates) {
            if (remaining == 0) break;
            long take = Math.min(item.size(), remaining);
            if (item.bound()) consumedBound = true;
            item.size(item.size() - take);
            remaining -= take;
            drawn.add(new Drawn(item.guid(), configId, take));
            if (item.size() == 0) remove(item);
        }
        return new DrainOutcome(List.copyOf(drawn), consumedBound);
    }

    /**
     * 按持有夹紧扣除某配置（回合制战斗结算的消耗；基线 {@code RemoveItemsClamped}）：优先扣绑定堆、同绑定态按<b>格子号升序</b>
     * 逐个实例抽取，直到抽满 {@code count} 或没有了；抽空的实例当场回收。扣不满不报错。
     * 带更新版本字段的实例不当普通单位抽（同基线 {@code ItemStore::DrainStacks}）。
     *
     * @return 被抽到的实例（按抽取顺序）；没有持有为空表
     */
    public List<Drawn> drainClamped(int configId, long count) {
        return drainClamped(configId, count, false);
    }

    /** 按持有夹紧扣除某配置，{@code tradableOnly=true} 时仅扣可交易堆（交易/寄售资产扣减专用）。 */
    public List<Drawn> drainClamped(int configId, long count, boolean tradableOnly) {
        if (count <= 0) {
            return List.of();
        }
        List<BagItem> candidates = new ArrayList<>();
        for (BagItem item : items()) {
            if (item.configId() == configId && item.size() > 0 && !item.carriesNewerVersionFields()
                    && (!tradableOnly || !item.bound())) {
                candidates.add(item);
            }
        }
        candidates.sort(Comparator.comparing(BagItem::bound).reversed().thenComparingInt(BagItem::slot));
        List<Drawn> drawn = new ArrayList<>();
        long remaining = count;
        for (BagItem item : candidates) {
            if (remaining == 0) {
                break;
            }
            long take = Math.min(item.size(), remaining);
            item.size(item.size() - take);
            remaining -= take;
            drawn.add(new Drawn(item.guid(), configId, take));
            if (item.size() == 0) {
                remove(item);
            }
        }
        return List.copyOf(drawn);
    }

    // ================================================================ 整理

    /**
     * 整理结果。
     *
     * @param retired 合并后变空、被回收的实例（数量恒为 0，同基线：堆叠量并进了别的实例，没有资产损失）
     */
    public record SortResult(boolean changed, List<Removed> retired) {

        static final SortResult UNCHANGED = new SortResult(false, List.of());
    }

    /**
     * 合并同配置的零头堆、回收空实例，{@code reorder} 时再按（配置号升序、堆叠数降序）重铺到 0..n-1（基线 MergeAndCompact）。
     * 装备栏不重排。已经最优时什么都不改、返回 changed=false（狂点整理不刷流水、不触发存盘）。
     */
    private record StackKey(int configId, boolean bound) implements Comparable<StackKey> {
        @Override
        public int compareTo(StackKey o) {
            int c = Integer.compareUnsigned(configId, o.configId);
            return c != 0 ? c : Boolean.compare(bound, o.bound);
        }
    }

    public SortResult mergeAndCompact(boolean reorder, ItemCatalog catalog) {
        boolean willReorder = reorder && type.compactable();
        Map<StackKey, List<BagItem>> partials = partialStacks(catalog);
        boolean mergeable = partials.values().stream().anyMatch(group -> group.size() >= 2);
        boolean hasEmpty = byGuid.values().stream().anyMatch(item -> item.size() == 0);
        if (!mergeable && !hasEmpty && (!willReorder || isCompactAndOrdered())) {
            return SortResult.UNCHANGED;
        }
        for (Map.Entry<StackKey, List<BagItem>> e : partials.entrySet()) {
            long max = catalog.item(e.getKey().configId()).maxStack();
            long pool = 0;
            for (BagItem item : e.getValue()) {
                pool += item.size();
            }
            for (BagItem item : e.getValue()) {
                long size = Math.min(max, pool);
                item.size(size);
                pool -= size;
            }
        }
        List<Removed> retired = new ArrayList<>();
        for (BagItem item : sortedItems(BagItem.ACQUIRE_ORDER)) {
            if (item.size() == 0) {
                retired.add(new Removed(item.guid(), item.configId(), 0));
                remove(item);
            }
        }
        if (willReorder) {
            Comparator<BagItem> byConfig = Comparator.comparing(BagItem::configId, Integer::compareUnsigned);
            Comparator<BagItem> bySizeDesc = Comparator.comparingLong(BagItem::size);
            List<BagItem> order = sortedItems(byConfig.thenComparing(bySizeDesc.reversed())
                    .thenComparing(BagItem.ACQUIRE_ORDER));
            java.util.Arrays.fill(cells, null);
            for (int slot = 0; slot < order.size(); slot++) {
                order.get(slot).slot(slot);
                cells[slot] = order.get(slot);
            }
        }
        return new SortResult(true, List.copyOf(retired));
    }

    /** 可叠加、表里有、未满（含空）的堆，按 (配置号, 绑定态) 严格分组，绑定与可交易绝不跨组并堆。 */
    private Map<StackKey, List<BagItem>> partialStacks(ItemCatalog catalog) {
        Map<StackKey, List<BagItem>> groups = new TreeMap<>();
        for (BagItem item : sortedItems(BagItem.ACQUIRE_ORDER)) {
            ItemSpec spec = catalog.item(item.configId());
            if (spec != null && spec.stackable() && plain(item) && item.size() < spec.maxStack()) {
                groups.computeIfAbsent(new StackKey(item.configId(), item.bound()), k -> new ArrayList<>()).add(item);
            }
        }
        return groups;
    }

    /** 格子正好占满 0..n-1，且相邻格满足「配置号不降、同配置堆叠数不升」（基线 IsCompact + IsOrderedByConfigThenSize）。 */
    private boolean isCompactAndOrdered() {
        int n = byGuid.size();
        for (int slot = 0; slot < n; slot++) {
            if (cells[slot] == null) {
                return false;
            }
            if (slot > 0) {
                BagItem prev = cells[slot - 1];
                BagItem cur = cells[slot];
                int byConfig = Integer.compareUnsigned(prev.configId(), cur.configId());
                if (byConfig > 0 || (byConfig == 0 && prev.size() < cur.size())) {
                    return false;
                }
            }
        }
        return true;
    }

    // ================================================================ 格子（包内可见：还原规整用）

    /** 物品能否放进 {@code slot}（在容量内且空着）。 */
    boolean isFree(int slot) {
        return slot >= 0 && slot < cells.length && cells[slot] == null;
    }

    /** 第一个空格；没有为 -1。 */
    int firstFreeCell() {
        for (int slot = 0; slot < cells.length; slot++) {
            if (cells[slot] == null) {
                return slot;
            }
        }
        return -1;
    }

    /** 某部位第一个空槽（按 EquipSlot 表序，槽号 &lt; 容量）；部位 0 或没有空槽为 -1。 */
    int firstFreeSlotOfKind(int equipKind, ItemCatalog catalog) {
        if (equipKind == 0) {
            return -1;
        }
        for (int slot : catalog.equipSlots(equipKind)) {
            if (isFree(slot)) {
                return slot;
            }
        }
        return -1;
    }

    int freeSlotsOfKind(int equipKind, ItemCatalog catalog) {
        int free = 0;
        for (int slot : catalog.equipSlots(equipKind)) {
            if (isFree(slot)) {
                free++;
            }
        }
        return free;
    }

    /** 放进一个新实例（调用方保证格子可用）。 */
    void place(BagItem item, int slot) {
        if (!isFree(slot) || byGuid.containsKey(item.guid())) {
            throw new IllegalStateException("背包两层不一致：放不进 " + item + " 到格子 " + slot);
        }
        item.slot(slot);
        cells[slot] = item;
        byGuid.put(item.guid(), item);
    }

    /** 还原时用：入包序号水位抬到已有序号之后。 */
    void raiseAcquireSeq(long seq) {
        if (Long.compareUnsigned(seq, nextAcquireSeq) >= 0) {
            nextAcquireSeq = seq + 1;
        }
    }

    private void remove(BagItem item) {
        cells[item.slot()] = null;
        byGuid.remove(item.guid());
        item.slot(-1);
    }

    private List<BagItem> sortedItems(Comparator<BagItem> order) {
        List<BagItem> list = new ArrayList<>(byGuid.values());
        list.sort(order);
        return list;
    }

    private static Set<BagItem> identitySet(List<BagItem> items) {
        Set<BagItem> set = Collections.newSetFromMap(new IdentityHashMap<>());
        set.addAll(items);
        return set;
    }
}
