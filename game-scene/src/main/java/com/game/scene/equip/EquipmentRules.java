package com.game.scene.equip;

import com.game.player.store.state.EquipmentAffixState;
import com.game.player.store.state.EquipmentState;
import com.game.scene.player.BagItem;
import com.game.table.EquipAttributeTable;
import java.util.*;
import java.util.function.LongUnaryOperator;

/** 新装备掷值与现算有效值。随机源构造注入，任何读档、搬运或展示都不掷骰。 */
public final class EquipmentRules {
    public record AttributeValue(int attributeId, long value, long cap, int tier, int sequence) { }
    private record Candidate(int id, long weight, long min, long cap) { }
    private final EquipmentTables tables;
    private final LongUnaryOperator random;
    public EquipmentRules(EquipmentTables tables, LongUnaryOperator random) {
        this.tables = Objects.requireNonNull(tables); this.random = Objects.requireNonNull(random);
    }
    public EquipmentTables tables() { return tables; }
    private long below(long bound) {
        long value = random.applyAsLong(bound);
        return value < 0 || value >= bound ? bound - 1 : value;
    }
    public boolean enhanceSuccess(int rate) { return rate != 0 && below(10_000) < Integer.toUnsignedLong(rate); }

    /** 带硬保底的强化掷骰结果（对齐 C++ {@code equiprules::RollEnhanceWithPity}）。 */
    public record EnhanceRoll(boolean success, int nextPityCount, boolean triggeredByPity) { }

    /**
     * 含保底的强化判定：{@code pityLimit > 0} 且 {@code currentPity + 1 >= pityLimit} 时 100% 必成且不消耗随机源；
     * 否则按万分比 {@code successRate} 掷骰，成功归零，失败且有保底时计数 +1。
     */
    public EnhanceRoll rollEnhanceWithPity(int successRate, int currentPity, int pityLimit) {
        if (pityLimit > 0 && Integer.compareUnsigned(currentPity + 1, pityLimit) >= 0) {
            return new EnhanceRoll(true, 0, true);
        }
        if (enhanceSuccess(successRate)) {
            return new EnhanceRoll(true, 0, false);
        }
        int nextPity = pityLimit > 0 ? currentPity + 1 : 0;
        return new EnhanceRoll(false, nextPity, false);
    }

    public EquipmentState newInstance(int configId) {
        var item = tables.item(configId);
        if (item == null || item.getEquipKind() == 0 || item.getMaxStackSize() != 1) return null;
        var result = EquipmentState.newBuilder();
        var rule = tables.rule(item.getAffixRule());
        if (rule == null || item.getAffixRule() == 0 || item.getAffixPool() == 0) return result.build();
        Map<Integer, Candidate> byId = new LinkedHashMap<>();
        for (var entry : tables.pool(item.getAffixPool())) {
            var cap = tables.cap(entry.getAttrId(), item.getEquipLevel());
            if (tables.attribute(entry.getAttrId()) == null || entry.getWeight() == 0 || cap == null || cap.getCap() == 0) continue;
            Candidate old = byId.get(entry.getAttrId());
            long weight = Integer.toUnsignedLong(entry.getWeight()) + (old == null ? 0 : old.weight());
            long upper = Integer.toUnsignedLong(cap.getCap());
            byId.put(entry.getAttrId(), new Candidate(entry.getAttrId(), weight,
                    Math.max(1, Math.min(Integer.toUnsignedLong(cap.getMinValue()), upper)), upper));
        }
        List<Candidate> all = List.copyOf(byId.values());
        if (all.isEmpty()) return result.build();
        List<Candidate> remaining = new ArrayList<>(all);
        long min = Integer.toUnsignedLong(rule.getBlueMin()), max = Integer.toUnsignedLong(rule.getBlueMax());
        int count = (int) Math.min(all.size(), min + below(max > min ? max - min + 1 : 1));
        for (int i = 0; i < count; i++) {
            Candidate chosen = pick(remaining); remaining.remove(chosen); append(result, chosen, 1, i);
        }
        if (rule.getPinkRate() != 0 && below(10_000) < Integer.toUnsignedLong(rule.getPinkRate())) append(result, pick(all), 2, 0);
        if (rule.getYellowRate() != 0 && below(10_000) < Integer.toUnsignedLong(rule.getYellowRate())) append(result, pick(all), 3, 0);
        return result.build();
    }
    private Candidate pick(List<Candidate> rows) {
        long ticket = below(rows.stream().mapToLong(Candidate::weight).sum());
        for (Candidate row : rows) { if (ticket < row.weight()) return row; ticket -= row.weight(); }
        throw new IllegalStateException("装备权重选择失败");
    }
    private void append(EquipmentState.Builder out, Candidate row, int tier, int sequence) {
        out.addAffixes(EquipmentAffixState.newBuilder().setAttrId(row.id()).setTier(tier).setSeq(sequence)
                .setValue((int) (row.min() + below(row.cap() - row.min() + 1))));
    }
    public static final int V1_GUARANTEED_MAX_ENHANCE_LEVEL = 10;
    public static final int V1_MAX_ENHANCE_LEVEL = 15;
    public static final int V1_ENHANCE_BONUS_PER_LEVEL = 200;
    public static final int V1_HIGH_ENHANCE_BONUS_PER_LEVEL = 100;
    public static final int V1_TOP_ENHANCE_BONUS_PERMYRIAD = 2500;
    /** 控辅强化公平受益份额（万分比，对齐 C++ equip_attribute_rules.h）：奶盾 50%、控场命中 25%、速度永不缩放。 */
    public static final int V1_SUPPORT_ENHANCE_SHARE_PERMYRIAD = 5000;
    public static final int V1_CONTROL_ENHANCE_SHARE_PERMYRIAD = 2500;

    public static int v1ExpectedEnhanceBonusPermyriad(int level) {
        if (level <= 0 || level > V1_MAX_ENHANCE_LEVEL) return 0;
        if (level <= V1_GUARANTEED_MAX_ENHANCE_LEVEL) return V1_ENHANCE_BONUS_PER_LEVEL * level;
        return V1_ENHANCE_BONUS_PER_LEVEL * V1_GUARANTEED_MAX_ENHANCE_LEVEL
                + V1_HIGH_ENHANCE_BONUS_PER_LEVEL * (level - V1_GUARANTEED_MAX_ENHANCE_LEVEL);
    }

    public int level(BagItem item) {
        if (item.equipment() == null) return 0;
        var row = tables.item(item.configId());
        int profile = row == null ? 0 : row.getEquipProfile();
        return (int) Math.min(Integer.toUnsignedLong(item.equipment().getEnhanceLevel()), tables.maxEnhance(profile));
    }
    /** V1 强化行契约：+1..+10 100% 必成零金币无保底无副材；+11..+15 概率提前成+硬保底必成（每级 +1% 至 +25%，不掉级，零金币，双材 3002+3421）。 */
    public boolean isEnhanceRowAvailable(com.game.table.EquipEnhanceTable row) {
        if (row == null) return false;
        int profile = row.getProfileId();
        if (profile == 0) return row.getSuccessRate() != 0;
        if (profile != 1) return false;
        int level = row.getLevel();
        var material = tables.item(row.getMaterialId());
        boolean baseMaterialOk = row.getFailLevelLoss() == 0 && row.getCostGold() == 0
                && row.getMaterialId() != 0 && row.getMaterialCount() > 0
                && material != null && material.getEquipKind() == 0 && material.getBattleUsable() == 0;
        if (!baseMaterialOk || level <= 0 || level > V1_MAX_ENHANCE_LEVEL) return false;
        if (level <= V1_GUARANTEED_MAX_ENHANCE_LEVEL) {
            return row.getBonusPermyriad() == v1ExpectedEnhanceBonusPermyriad(level)
                    && row.getSuccessRate() == 10_000 && row.getPityLimit() == 0
                    && row.getExtraMaterialId() == 0 && row.getExtraMaterialCount() == 0;
        }
        var extraMaterial = tables.item(row.getExtraMaterialId());
        boolean extraMaterialOk = row.getExtraMaterialId() != 0 && row.getExtraMaterialCount() > 0
                && row.getExtraMaterialId() != row.getMaterialId()
                && extraMaterial != null && extraMaterial.getEquipKind() == 0 && extraMaterial.getBattleUsable() == 0;
        return extraMaterialOk
                && row.getBonusPermyriad() == v1ExpectedEnhanceBonusPermyriad(level)
                && row.getSuccessRate() > 0 && row.getSuccessRate() < 10_000
                && row.getPityLimit() > 0;
    }
    public long bonus(int level) { return bonus(0, level); }
    public long bonus(int profileId, int level) {
        var row = tables.enhance(profileId, level);
        return row != null && (profileId == 0 || isEnhanceRowAvailable(row))
                ? Integer.toUnsignedLong(row.getBonusPermyriad()) : 0;
    }
    public static long add(long a, long b) { return b > Long.MAX_VALUE - a ? Long.MAX_VALUE : a + b; }
    public static long scale(long base, long permyriad) {
        long whole = base / 10_000;
        long inc = whole != 0 && permyriad > Long.MAX_VALUE / whole ? Long.MAX_VALUE : whole * permyriad;
        return add(base, add(inc, base % 10_000 * permyriad / 10_000));
    }
    public static boolean accepted(EquipAttributeTable row) {
        if (row == null) return false;
        return switch (row.getEffect()) {
            case 1 -> row.getEffectParam() != 0;
            case 2, 4 -> true;
            case 3 -> row.getEffectParam() >= 1 && row.getEffectParam() <= 6;
            case 5 -> row.getEffectParam() >= 1 && row.getEffectParam() <= 15;
            default -> false;
        };
    }

    /**
     * 某条基础属性是否随强化放大（对齐 C++ {@code equiprules::EnhancesBaseAttribute}）：
     * V1 基础装放大基础气血(1)、物攻(3)、法攻(4)、双攻(effect=4)、防御(6)；速度(5)永不随强化放大。
     */
    public static boolean enhancesBaseAttribute(int equipProfile, EquipAttributeTable row) {
        if (!accepted(row)) return false;
        if (equipProfile == 0) return true;
        if (equipProfile != 1) return false;
        if (row.getEffect() == 4) return true;
        if (row.getEffect() != 3) return false;
        int param = row.getEffectParam();
        return param == 1 || param == 3 || param == 4 || param == 6;
    }

    /** V1 基础装固定词条享受强化的克制份额（万分比）：施放治疗(5)/护盾(6)=5000(50%)，控场命中(11)=2500(25%)，其余含速度(4)=0。 */
    public static int v1FixedAffixEnhanceSharePermyriad(int equipProfile, int effect) {
        if (equipProfile != 1) return 0;
        if (effect == 5 || effect == 6) return V1_SUPPORT_ENHANCE_SHARE_PERMYRIAD;
        if (effect == 11) return V1_CONTROL_ENHANCE_SHARE_PERMYRIAD;
        return 0;
    }

    public static long v1FixedAffixEnhanceBonusPermyriad(int equipProfile, int effect, long itemEnhanceBonusPermyriad) {
        int share = v1FixedAffixEnhanceSharePermyriad(equipProfile, effect);
        if (share == 0 || itemEnhanceBonusPermyriad <= 0) return 0L;
        return itemEnhanceBonusPermyriad * share / 10_000L;
    }

    public static int scaleV1FixedAffixByEnhance(int equipProfile, int effect, int valueBps, long itemEnhanceBonusPermyriad) {
        long affixBonus = v1FixedAffixEnhanceBonusPermyriad(equipProfile, effect, itemEnhanceBonusPermyriad);
        if (affixBonus <= 0 || valueBps <= 0) return valueBps;
        return (int) Math.min(Integer.MAX_VALUE, scale(Integer.toUnsignedLong(valueBps), affixBonus));
    }

    public static int maxV1FixedAffixEffectiveCap(int effect, int baseCapBps) {
        return scaleV1FixedAffixByEnhance(1, effect, baseCapBps, V1_TOP_ENHANCE_BONUS_PERMYRIAD);
    }

    public long v1ItemEnhanceBonusPermyriad(BagItem item) {
        if (item == null || item.equipment() == null) return 0L;
        var row = tables.item(item.configId());
        if (row == null || row.getEquipProfile() != 1) return 0L;
        return bonus(1, level(item));
    }

    public List<AttributeValue> values(BagItem item) {
        var row = tables.item(item.configId());
        if (row == null || row.getEquipKind() == 0) return List.of();
        List<AttributeValue> out = new ArrayList<>();
        int profile = row.getEquipProfile();
        long itemBonus = bonus(profile, level(item));
        for (var base : row.getBaseAttrList()) {
            var attr = tables.attribute(base.getBaseAttrId());
            if (!accepted(attr)) continue;
            long appliedBonus = enhancesBaseAttribute(profile, attr) ? itemBonus : 0L;
            out.add(new AttributeValue(base.getBaseAttrId(), scale(Integer.toUnsignedLong(base.getBaseAttrValue()), appliedBonus), 0, 0, 0));
        }
        if (item.equipment() == null) return List.copyOf(out);
        for (var affix : item.equipment().getAffixesList()) {
            if (affix.getTier() < 1 || affix.getTier() > 4 || !accepted(tables.attribute(affix.getAttrId()))) continue;
            var capRow = tables.cap(affix.getAttrId(), row.getEquipLevel());
            long cap = capRow == null ? 0 : Integer.toUnsignedLong(capRow.getCap());
            out.add(new AttributeValue(affix.getAttrId(), Math.min(Integer.toUnsignedLong(affix.getValue()), cap), cap, affix.getTier(), affix.getSeq()));
        }
        out.addAll(gemValues(item).values());
        return List.copyOf(out);
    }
    public Map<Integer, AttributeValue> gemValues(BagItem item) {
        var row = tables.item(item.configId());
        if (row == null || item.equipment() == null) return Map.of();
        Map<Integer, AttributeValue> out = new TreeMap<>(); Set<Integer> seen = new HashSet<>();
        var records = item.equipment().getGemsList();
        for (int i = 0; i < Math.min(8, records.size()); i++) {
            var record = records.get(i);
            if (record.getGemConfigId() == 0 || !seen.add(record.getSocket())) continue;
            var gem = tables.gem(record.getGemConfigId());
            if (gem == null || !accepted(tables.attribute(gem.getAttrId()))
                    || tables.sockets(row.getEquipKind()).stream().noneMatch(s -> s.getSocket() == record.getSocket())) continue;
            out.put(record.getSocket(), new AttributeValue(gem.getAttrId(), Integer.toUnsignedLong(gem.getValue()), 0, 0, 0));
        }
        return Collections.unmodifiableMap(out);
    }
}
