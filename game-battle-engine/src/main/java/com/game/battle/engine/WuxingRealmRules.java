package com.game.battle.engine;

import static com.game.battle.engine.WuxingExpansionRules.ELEMENT_EARTH;
import static com.game.battle.engine.WuxingExpansionRules.ELEMENT_FIRE;
import static com.game.battle.engine.WuxingExpansionRules.ELEMENT_METAL;
import static com.game.battle.engine.WuxingExpansionRules.ELEMENT_NONE;
import static com.game.battle.engine.WuxingExpansionRules.ELEMENT_WATER;
import static com.game.battle.engine.WuxingExpansionRules.ELEMENT_WOOD;
import static com.game.battle.engine.WuxingExpansionRules.TOWER_OFFER_COUNT;
import static com.game.battle.engine.WuxingExpansionRules.mixSeed;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Predicate;

/**
 * 五行幻境 V2 纯规则（对齐 C++ {@code wuxing_expansion_rules.h} 的 V2 段）：15 枚五行奇策、三同系共鸣、6 关分岔路线、
 * 怪物倍率与确定性抽策。抽策的种子运算与 C++ 逐位一致，同一局在任一版服务端抽到的候选相同。
 */
public final class WuxingRealmRules {

    public static final int VERSION = 2;
    public static final int MAX_NODES = 6;
    public static final int RESONANCE_THRESHOLD = 3;

    /** 第 2 / 4 关待选分岔。 */
    public static final int NODE_NEED_BRANCH = 0;
    public static final int NODE_NORMAL = 1;
    public static final int NODE_ELITE = 2;
    public static final int NODE_BOSS = 3;
    /** 第 2 关右路：奇遇。 */
    public static final int NODE_EVENT = 4;
    /** 第 4 关右路：休整。 */
    public static final int NODE_REST = 5;

    public static final int EVENT_NONE = 0;
    public static final int EVENT_ENCOUNTER = 1;
    public static final int EVENT_REST = 2;

    /** 左路：精英强敌。 */
    public static final int BRANCH_ELITE = 1;
    /** 右路：奇遇 / 休整。 */
    public static final int BRANCH_SPECIAL = 2;

    public static final int BOON_METAL_BREAK_REFUND = 601;
    public static final int BOON_METAL_CRIT_SPLASH = 602;
    public static final int BOON_METAL_FIRST_PIERCE = 603;
    public static final int BOON_WOOD_DOT_SPREAD = 611;
    public static final int BOON_WOOD_HEAL_EMPOWER = 612;
    public static final int BOON_WOOD_PET_FOLLOW_UP = 613;
    public static final int BOON_WATER_FREE_FIRST_CAST = 621;
    public static final int BOON_WATER_EXTEND_CONTROL = 622;
    public static final int BOON_WATER_SKILL_ECHO = 623;
    public static final int BOON_FIRE_SHIELD_BLAST = 631;
    public static final int BOON_FIRE_LOW_HP_FURY = 632;
    public static final int BOON_FIRE_ROUND_END_BURN = 633;
    public static final int BOON_EARTH_DOUBLE_REFLECT = 641;
    public static final int BOON_EARTH_CLUTCH_SHIELD = 642;
    public static final int BOON_EARTH_SHIELD_STRIKE = 643;

    public static final long SHIELD_SHATTER_DAMAGE_CAP = 1800L;
    public static final long SHIELD_ATTACK_BONUS_CAP = 1200L;
    public static final long ROUND_END_BURN_CAP = 1500L;
    /** 奇策与共鸣派生段的最大嵌套深度，防连招递归。 */
    public static final int MAX_PROC_DEPTH = 1;

    public static final int DEFAULT_FAIR_CHAR_PRESET_ID = 101;
    public static final int DEFAULT_FAIR_PET_PRESET_ID = 201;

    /** rarity：1 = 凡，2 = 灵，3 = 仙。 */
    private record Boon(int id, int element, int rarity) {
    }

    /** 下标就是奇策在位图里的位号。 */
    private static final List<Boon> BOONS = List.of(
            new Boon(BOON_METAL_BREAK_REFUND, ELEMENT_METAL, 1),
            new Boon(BOON_METAL_CRIT_SPLASH, ELEMENT_METAL, 2),
            new Boon(BOON_METAL_FIRST_PIERCE, ELEMENT_METAL, 3),
            new Boon(BOON_WOOD_DOT_SPREAD, ELEMENT_WOOD, 1),
            new Boon(BOON_WOOD_HEAL_EMPOWER, ELEMENT_WOOD, 2),
            new Boon(BOON_WOOD_PET_FOLLOW_UP, ELEMENT_WOOD, 3),
            new Boon(BOON_WATER_FREE_FIRST_CAST, ELEMENT_WATER, 1),
            new Boon(BOON_WATER_EXTEND_CONTROL, ELEMENT_WATER, 2),
            new Boon(BOON_WATER_SKILL_ECHO, ELEMENT_WATER, 3),
            new Boon(BOON_FIRE_SHIELD_BLAST, ELEMENT_FIRE, 1),
            new Boon(BOON_FIRE_LOW_HP_FURY, ELEMENT_FIRE, 2),
            new Boon(BOON_FIRE_ROUND_END_BURN, ELEMENT_FIRE, 3),
            new Boon(BOON_EARTH_DOUBLE_REFLECT, ELEMENT_EARTH, 1),
            new Boon(BOON_EARTH_CLUTCH_SHIELD, ELEMENT_EARTH, 2),
            new Boon(BOON_EARTH_SHIELD_STRIKE, ELEMENT_EARTH, 3));

    private WuxingRealmRules() {
    }

    public static boolean isValidFairCharPresetId(int id) {
        return id >= 101 && id <= 103;
    }

    public static boolean isValidFairPetPresetId(int id) {
        return id >= 201 && id <= 203;
    }

    private static Boon find(int boonId) {
        for (Boon boon : BOONS) {
            if (boon.id() == boonId) {
                return boon;
            }
        }
        return null;
    }

    public static boolean isValidBoonId(int boonId) {
        return find(boonId) != null;
    }

    /** V1 符印（101..503）或 V2 奇策（601..643）。 */
    public static boolean isValidTowerOrBoonId(int id) {
        return WuxingExpansionRules.isValidTowerSigilId(id) || isValidBoonId(id);
    }

    public static int boonBit(int boonId) {
        Boon boon = find(boonId);
        return boon == null ? 0 : 1 << BOONS.indexOf(boon);
    }

    public static int boonMask(Collection<Integer> ids) {
        int mask = 0;
        for (int id : ids) {
            mask |= boonBit(id);
        }
        return mask;
    }

    private static int[] countByElement(Collection<Integer> ids) {
        int[] counts = new int[ELEMENT_EARTH + 1];
        for (int id : ids) {
            Boon boon = find(id);
            if (boon != null) {
                counts[boon.element()]++;
            }
        }
        return counts;
    }

    /** 点亮共鸣的五行：任一五行集齐 3 枚；都没有返回 0，多个时取编号最小的。 */
    public static int activeResonanceElement(Collection<Integer> ids) {
        int[] counts = countByElement(ids);
        for (int element = ELEMENT_METAL; element <= ELEMENT_EARTH; element++) {
            if (counts[element] >= RESONANCE_THRESHOLD) {
                return element;
            }
        }
        return ELEMENT_NONE;
    }

    /** 持有最多的五行（「同源寻策」用）：优先还没集齐共鸣的，全都集齐了才在集齐的里面取。 */
    public static int dominantElement(Collection<Integer> ids) {
        int[] counts = countByElement(ids);
        int best = ELEMENT_NONE;
        int bestCount = 0;
        for (int element = ELEMENT_METAL; element <= ELEMENT_EARTH; element++) {
            if (counts[element] > bestCount && counts[element] < RESONANCE_THRESHOLD) {
                bestCount = counts[element];
                best = element;
            }
        }
        if (best == ELEMENT_NONE) {
            for (int element = ELEMENT_METAL; element <= ELEMENT_EARTH; element++) {
                if (counts[element] > bestCount) {
                    bestCount = counts[element];
                    best = element;
                }
            }
        }
        return best;
    }

    /** 淬炼升品：同五行、更高一档、还没持有的奇策；升不了返回 0。 */
    public static int nextUpgradeBoonId(int boonId, Collection<Integer> owned) {
        Boon current = find(boonId);
        if (current == null) {
            return 0;
        }
        for (int rarity = current.rarity() + 1; rarity <= 3; rarity++) {
            for (Boon boon : BOONS) {
                if (boon.element() == current.element() && boon.rarity() == rarity && !owned.contains(boon.id())) {
                    return boon.id();
                }
            }
        }
        return 0;
    }

    public static int defaultNodeKind(int nodeIndex) {
        return switch (nodeIndex) {
            case 2, 4 -> NODE_NEED_BRANCH;
            case 5 -> NODE_ELITE;
            case 6 -> NODE_BOSS;
            default -> NODE_NORMAL;
        };
    }

    public static boolean isCombatNodeKind(int nodeKind) {
        return nodeKind == NODE_NORMAL || nodeKind == NODE_ELITE || nodeKind == NODE_BOSS;
    }

    public static int nodeDungeonId(int nodeIndex, int nodeKind) {
        if (nodeKind == NODE_BOSS || nodeIndex >= MAX_NODES) {
            return 107;
        }
        if (nodeKind == NODE_ELITE) {
            return nodeIndex <= 2 ? 103 : 105;
        }
        return switch (nodeIndex) {
            case 1 -> 101;
            case 3 -> 105;
            default -> 103;
        };
    }

    public static int monsterHealthPct(int nodeIndex, int nodeKind) {
        int node = nodeIndex >= 1 && nodeIndex <= MAX_NODES ? nodeIndex : 1;
        int pct = 82 + (node - 1) * 10;
        if (nodeKind == NODE_ELITE) {
            pct += 16;
        }
        if (nodeKind == NODE_BOSS || node == MAX_NODES) {
            pct += 16;
        }
        return pct;
    }

    public static int monsterAttackPct(int nodeIndex, int nodeKind) {
        int node = nodeIndex >= 1 && nodeIndex <= MAX_NODES ? nodeIndex : 1;
        int pct = 82 + (node - 1) * 7;
        if (nodeKind == NODE_ELITE) {
            pct += 10;
        }
        if (nodeKind == NODE_BOSS || node == MAX_NODES) {
            pct += 8;
        }
        return pct;
    }

    /**
     * 确定性抽 3 枚没持有的奇策：精英战先从灵 / 仙品里保底；{@code preferredElement} 非 0（同源寻策）时先放至多 2 枚该五行的；
     * 第 1 关普通战不出仙品，除非其余的不够 3 枚。
     */
    public static List<Integer> rollBoonOffer(int weekKey, long runId, int nodeIndex, int nodeKind, int rerollCount,
                                              Collection<Integer> owned, int preferredElement) {
        List<Integer> offers = new ArrayList<>(TOWER_OFFER_COUNT);
        long state = mixSeed((Integer.toUnsignedLong(weekKey) << 32)
                ^ mixSeed(runId)
                ^ (Integer.toUnsignedLong(nodeIndex) * 0x517CC1B727220A95L)
                ^ (Integer.toUnsignedLong(nodeKind) * 0x94D049BB133111EBL)
                ^ (Integer.toUnsignedLong(rerollCount + 1) * 0xBF58476D1CE4E5B9L));
        if (preferredElement >= ELEMENT_METAL && preferredElement <= ELEMENT_EARTH) {
            state = pick(state, notOwned(owned, boon -> boon.element() == preferredElement), 2, offers);
        }
        if (nodeKind == NODE_ELITE) {
            state = pick(state, notOwned(owned, boon -> boon.rarity() >= 2), 2, offers);
        }
        boolean noImmortal = nodeIndex <= 1 && nodeKind == NODE_NORMAL;
        state = pick(state, notOwned(owned, boon -> !noImmortal || boon.rarity() < 3), TOWER_OFFER_COUNT, offers);
        pick(state, notOwned(owned, boon -> true), TOWER_OFFER_COUNT, offers);
        return offers;
    }

    /** 奇遇「道缘寻策」：确定性给 1 枚没持有的灵品；灵品都有了给任意没持有的；全都有了返回 0。 */
    public static int rollEncounterBoon(int weekKey, long runId, Collection<Integer> owned) {
        List<Integer> pool = notOwned(owned, boon -> boon.rarity() == 2);
        if (pool.isEmpty()) {
            pool = notOwned(owned, boon -> true);
        }
        if (pool.isEmpty()) {
            return 0;
        }
        long hash = mixSeed((Integer.toUnsignedLong(weekKey) << 32) ^ mixSeed(runId) ^ 0xA0761D6478BD642FL);
        return pool.get((int) Long.remainderUnsigned(hash, pool.size()));
    }

    private static List<Integer> notOwned(Collection<Integer> owned, Predicate<Boon> filter) {
        List<Integer> ids = new ArrayList<>(BOONS.size());
        for (Boon boon : BOONS) {
            if (filter.test(boon) && !owned.contains(boon.id())) {
                ids.add(boon.id());
            }
        }
        return ids;
    }

    /** 从候选里抽至多 {@code maxAdd} 枚放进 {@code offers}（总数不超过 3，重复的只消耗一次随机），返回推进后的随机状态。 */
    private static long pick(long state, List<Integer> candidates, int maxAdd, List<Integer> offers) {
        int added = 0;
        while (!candidates.isEmpty() && offers.size() < TOWER_OFFER_COUNT && added < maxAdd) {
            state = mixSeed(state);
            Integer chosen = candidates.remove((int) Long.remainderUnsigned(state, candidates.size()));
            if (!offers.contains(chosen)) {
                offers.add(chosen);
                added++;
            }
        }
        return state;
    }
}
