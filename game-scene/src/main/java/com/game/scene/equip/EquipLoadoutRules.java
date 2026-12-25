package com.game.scene.equip;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.LongPredicate;

/** 装备流派方案的纯规则（基线 {@code equip_loadout_rules.h}）：哪些槽进方案、换整套怎么搬。 */
final class EquipLoadoutRules {

    /** EquipSlot 表的正式 8 槽：3 武器、4 帽、5 衣、6 鞋、7/8 首饰、9/10 法宝。 */
    static final List<Integer> FORMAL_SLOTS = List.of(3, 4, 5, 6, 7, 8, 9, 10);

    /**
     * 换整套要搬的实例，都是「正式槽 → 实例」、按槽升序。
     *
     * @param incoming 从人物背包穿上，键是要去的槽
     * @param shifted  已经穿着、只换一个槽，键是要去的槽
     * @param outgoing 卸回人物背包，键是现在的槽
     * @param missing  方案点了名、身上和人物背包里都找不到的槽；这些槽保持原样
     */
    record SwapPlan(SortedMap<Integer, Long> incoming, SortedMap<Integer, Long> shifted,
                    SortedMap<Integer, Long> outgoing, List<Integer> missing) {
        /** 换完以后人物背包还要多占几格；穿上的比卸下的多时为 0。 */
        int extraBagCells() {
            return Math.max(0, outgoing.size() - incoming.size());
        }
    }

    private EquipLoadoutRules() { }

    /**
     * @param worn   现在穿着的「正式槽 → 实例」
     * @param wanted 方案里的「正式槽 → 实例」，同一件不重复（调用方已判）；没列出来的槽要脱掉
     */
    static SwapPlan plan(Map<Integer, Long> worn, Map<Integer, Long> wanted, LongPredicate inInventory) {
        Map<Long, Integer> wornSlots = new HashMap<>();
        worn.forEach((slot, guid) -> wornSlots.put(guid, slot));
        SortedMap<Integer, Long> target = new TreeMap<>(wanted);
        List<Integer> missing = new ArrayList<>();
        target.entrySet().removeIf(entry -> {
            boolean gone = !wornSlots.containsKey(entry.getValue()) && !inInventory.test(entry.getValue());
            if (gone) missing.add(entry.getKey());
            return gone;
        });
        // 缺件的槽留着原来那件，除非方案把它挪去了别的槽
        Set<Long> claimed = new HashSet<>(target.values());
        for (int slot : missing) {
            Long current = worn.get(slot);
            if (current != null && !claimed.contains(current)) target.put(slot, current);
        }
        SortedMap<Integer, Long> incoming = new TreeMap<>(), shifted = new TreeMap<>(), outgoing = new TreeMap<>(worn);
        target.forEach((slot, guid) -> {
            Integer from = wornSlots.get(guid);
            if (from == null) incoming.put(slot, guid);
            else if (!from.equals(slot)) shifted.put(slot, guid);
        });
        outgoing.values().removeAll(target.values());
        return new SwapPlan(Collections.unmodifiableSortedMap(incoming), Collections.unmodifiableSortedMap(shifted),
                Collections.unmodifiableSortedMap(outgoing), List.copyOf(missing));
    }
}
