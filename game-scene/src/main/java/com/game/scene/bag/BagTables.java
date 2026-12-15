package com.game.scene.bag;

import com.game.scene.player.BagType;
import com.game.scene.player.ItemCatalog;
import com.game.table.ConfigTables;
import com.game.table.EquipSlotTable;
import com.game.table.ItemTable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 背包用到的配表视图（Item / EquipSlot）。不可变，加载后任意线程可读。
 *
 * <p>EquipSlot 每行一个装备槽（{@code id} = 槽号 = 存档里的格子号，{@code equip_kind} = 部位），同部位多行 = 多个槽；
 * 按部位建索引、保持表序（同基线 FindFreeSlotForKind 按表文件行序取第一个空槽）。槽号不小于装备栏缺省容量、部位为 0 的行
 * 永远用不上——同基线静默不用，只在加载时告警（不拒绝启动：表是从 mmorpg 同步来的契约）。
 */
public final class BagTables implements ItemCatalog {

    private static final Logger log = LoggerFactory.getLogger(BagTables.class);

    private final Map<Integer, ItemSpec> items;
    private final java.util.Set<Integer> unknownItemSchemas;
    private final Map<Integer, List<Integer>> slotsByKind;
    private final int minimumEquipmentCapacity;
    private final com.game.scene.equip.EquipmentRules equipment;

    BagTables(Map<Integer, ItemSpec> items, Map<Integer, List<Integer>> slotsByKind) {
        this(items, slotsByKind, java.util.Set.of());
    }

    private BagTables(Map<Integer, ItemSpec> items, Map<Integer, List<Integer>> slotsByKind, java.util.Set<Integer> unknownItemSchemas) {
        this(items, slotsByKind, unknownItemSchemas, null);
    }

    BagTables(Map<Integer, ItemSpec> items, Map<Integer, List<Integer>> slotsByKind,
                      java.util.Set<Integer> unknownItemSchemas, com.game.scene.equip.EquipmentRules equipment) {
        this(items, slotsByKind, unknownItemSchemas, equipment, 0);
    }

    private BagTables(Map<Integer, ItemSpec> items, Map<Integer, List<Integer>> slotsByKind,
                      java.util.Set<Integer> unknownItemSchemas, com.game.scene.equip.EquipmentRules equipment, int minimumEquipmentCapacity) {
        this.minimumEquipmentCapacity = minimumEquipmentCapacity;
        this.equipment = equipment;
        this.unknownItemSchemas = java.util.Set.copyOf(unknownItemSchemas);
        this.items = Map.copyOf(items);
        Map<Integer, List<Integer>> slots = new HashMap<>();
        slotsByKind.forEach((kind, list) -> slots.put(kind, List.copyOf(list)));
        this.slotsByKind = Map.copyOf(slots);
    }

    public static BagTables from(ConfigTables tables) {
        // Temurin 21 JRE 镜像不含 jdk.random（L32X64MixRandom），改用 java.base 内建的 ThreadLocalRandom。
        return from(tables, new com.game.scene.equip.EquipmentRules(com.game.scene.equip.EquipmentTables.from(tables),
                bound -> java.util.concurrent.ThreadLocalRandom.current().nextLong(bound)));
    }

    public static BagTables from(ConfigTables tables, com.game.scene.equip.EquipmentRules equipment) {
        Map<Integer, ItemSpec> items = new HashMap<>();
        java.util.Set<Integer> unknownItemSchemas = new java.util.HashSet<>();
        for (ItemTable row : tables.item().all()) {
            items.put(row.getId(), new ItemSpec(row.getId(), row.getMaxStackSize(), row.getEquipKind()));
            if (!row.getUnknownFields().asMap().isEmpty()) unknownItemSchemas.add(row.getId());
            if (row.getMaxStackSize() == 0) {
                log.warn("物品表 max_stack_size 为 0，这种物品入包一律回 1002 id={}", Integer.toUnsignedString(row.getId()));
            }
        }
        Map<Integer, List<Integer>> slotsByKind = new HashMap<>();
        long minimumCapacity = BagType.EQUIPMENT.defaultCapacity();
        for (EquipSlotTable row : tables.equipSlot().all()) {
            if (row.getEquipKind() != 0) {
                if (!row.getName().isEmpty()) minimumCapacity = Math.max(minimumCapacity, Integer.toUnsignedLong(row.getId()) + 1);
                slotsByKind.computeIfAbsent(row.getEquipKind(), k -> new ArrayList<>()).add(row.getId());
            }
        }
        return new BagTables(items, slotsByKind, unknownItemSchemas, equipment, Math.toIntExact(minimumCapacity));
    }

    @Override public int minimumEquipmentCapacity() { return minimumEquipmentCapacity; }

    @Override
    public com.game.player.store.state.EquipmentState createEquipment(int configId) {
        return equipment == null ? null : equipment.newInstance(configId);
    }

    public com.game.scene.equip.EquipmentRules equipmentRules() { return equipment; }

    /** 数量语义仍有未知字段的表行不能用于新扣减；已知投影和装备布局保持原样。 */
    public boolean hasUnknownItemSchema(int configId) {
        return unknownItemSchemas.contains(configId);
    }

    @Override
    public ItemSpec item(int configId) {
        return items.get(configId);
    }

    @Override
    public List<Integer> equipSlots(int equipKind) {
        return slotsByKind.getOrDefault(equipKind, List.of());
    }
}
