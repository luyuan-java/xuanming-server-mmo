package com.game.scene.attribute;

import com.game.localization.ServerTextIds;
import com.game.proto.AttributeDimensionInfo;
import com.game.proto.AttributePanelInfo;
import com.game.proto.AttributePoolInfo;
import com.game.proto.AttributeSchemeInfo;
import com.game.proto.DerivedAttributeInfo;
import com.game.scene.attribute.AttributeRules.AllocError;
import com.game.scene.attribute.AttributeRules.PoolRule;
import com.game.scene.attribute.AttributeRules.PoolState;
import com.game.scene.attribute.AttributeRules.Validation;
import com.game.scene.audit.AssetAudit;
import com.game.scene.currency.CurrencyService;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.metrics.SceneMetrics.BattleGate;
import com.game.scene.player.PlayerAttributes;
import com.game.scene.player.PlayerAttributes.Derived;
import com.game.scene.player.PlayerAttributes.Scheme;
import com.game.scene.player.PlayerLevels;
import com.game.scene.player.PlayerRevive;
import com.game.scene.player.Wallet;
import com.game.scene.world.SceneClock;
import com.game.scene.world.ScenePlayer;
import com.game.table.AttributeAllocRatioTable;
import com.game.table.AttributeAutoPlanTable;
import com.game.table.AttributeDimensionTable;
import com.game.table.AttributeErrorTip;
import com.game.table.AttributePoolTable;
import com.game.table.ClassTable;
import com.game.table.CommonErrorTip;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 角色属性加点（同 mmorpg {@code PlayerAttributeSystem}，设计见其 {@code docs/design/player-attribute-allocation.md}）。
 * 只在场景逻辑线程上调用；{@link PlayerAttributes} 的任何写入只经本类，每个改变数值的写操作之后都重算二级属性。
 * 返回值是 tip：0 = 成功，否则是拒绝码（处理器原样放进应答的 {@code error_message}）。
 *
 * <pre>
 * 二级属性 = 职业初值（只有气血上限 / 法力上限 / 速度）
 *          + Σ（每级自然成长 × 等级）× 该维度每点系数                    ← 所有角色维度
 *          + Σ 玩家分配点的增量：有收益比例行的维度走百分比 + 集中投资公式，没有的按每点系数
 * 增量 = 85 级标准基础属性 × 比例 × E(n) ÷ E(满投点数)，E(n) = n × (1 + bonus × n ÷ 满投点数)
 * </pre>
 * 浮点按基线同序累加，六项各自累加完再向下取整（气血上限至少 1），与基线逐值一致。
 */
public final class AttributeService {

    private static final Logger log = LoggerFactory.getLogger(AttributeService.class);

    static final int INVALID_PARAMETER = CommonErrorTip.common_error.kInvalidParameter_VALUE;
    static final int SERVICE_UNAVAILABLE = CommonErrorTip.common_error.kServiceUnavailable_VALUE;
    /** 回合制战斗在途（基线 kAttributeInBattle）。 */
    static final int IN_BATTLE = AttributeErrorTip.attribute_error.kAttributeInBattle_VALUE;
    static final int POOL_NOT_FOUND = AttributeErrorTip.attribute_error.kAttributePoolNotFound_VALUE;
    static final int POOL_LOCKED = AttributeErrorTip.attribute_error.kAttributePoolLocked_VALUE;
    static final int DIMENSION_NOT_FOUND = AttributeErrorTip.attribute_error.kAttributeDimensionNotFound_VALUE;
    static final int POINTS_NOT_ENOUGH = AttributeErrorTip.attribute_error.kAttributePointsNotEnough_VALUE;
    static final int CANNOT_DECREASE = AttributeErrorTip.attribute_error.kAttributePointsCannotDecrease_VALUE;
    static final int CAP_EXCEEDED = AttributeErrorTip.attribute_error.kAttributeDimensionCapExceeded_VALUE;
    static final int SCHEME_NOT_FOUND = AttributeErrorTip.attribute_error.kAttributeSchemeNotFound_VALUE;
    static final int SCHEME_LIMIT = AttributeErrorTip.attribute_error.kAttributeSchemeLimitReached_VALUE;
    static final int SWITCH_COOLDOWN = AttributeErrorTip.attribute_error.kAttributeSchemeSwitchCooldown_VALUE;
    static final int SCHEME_NAME_INVALID = AttributeErrorTip.attribute_error.kAttributeSchemeNameInvalid_VALUE;
    static final int SCHEME_ALREADY_ACTIVE = AttributeErrorTip.attribute_error.kAttributeSchemeAlreadyActive_VALUE;
    static final int GOLD_NOT_ENOUGH = AttributeErrorTip.attribute_error.kAttributeGoldNotEnough_VALUE;
    static final int NO_AUTO_PLAN = AttributeErrorTip.attribute_error.kAttributeNoAutoPlan_VALUE;
    static final int NOTHING_TO_CHANGE = AttributeErrorTip.attribute_error.kAttributeNothingToChange_VALUE;

    /** 方案自动命名：方案一 ~ 方案九，再往后用数字（统一编码为 @@i18n: 令牌，对齐 C++ schemename::DefaultSchemeName）。 */

    /**
     * 重算的原因：决定当前气血 / 法力怎么跟随上限变化。
     * <ul>
     *   <li>{@code LEVEL_CHANGED}（升级 / 降级）：上限抬高按绝对增量补当前值，降级只夹；</li>
     *   <li>其它：按比例保持（{@link AttributeRules#rescaleCurrent}），切方案 / 洗点 / 重新加点都不能当回血手段。</li>
     * </ul>
     */
    enum RecalcReason { LOAD, LEVEL_CHANGED, ALLOCATE, SCHEME_SWITCH, RESET, EQUIPMENT, SKILL }

    /** 自动加点结果：成功时 {@code suggested} 是该池全部维度的建议目标已分配（含已分配部分）。 */
    public record AutoAllocation(int tipId, Map<Integer, Long> suggested) {
    }

    /** 开新方案结果：成功时带新方案 id 与是否幂等重放标记。 */
    public record SchemeCreation(int tipId, int schemeId, boolean replayed) {
    }

    /** 一体化战法·加点方案快照中某套方案的四维加点摘要。 */
    public record SchemeAllocationSummary(Map<Integer, Integer> allocated, int remaining, int totalPoints) {
    }

    /** 一体化战法·加点方案保存的纯预检结果（不扣费不改状态）。 */
    public record PreparedSchemeAllocation(int tipError, int poolId, long resetCostGold, boolean needsReset,
                                           Map<Integer, Long> target) {
        public boolean ok() {
            return tipError == 0;
        }
    }

    /** 一体化属性方案提交与切换结果。 */
    public record UnifiedCommitResult(int tipError, String notice) {
        public boolean ok() {
            return tipError == 0;
        }
    }

    private final AttributeTables tables;
    private final SceneClock clock;
    private final CurrencyService currency;
    private final SceneMetrics metrics;
    private final com.game.scene.equip.EquipmentRules equipment;
    private java.util.function.BiConsumer<ScenePlayer, com.game.proto.EquipmentEffects.Builder> seasonEffects;
    private java.util.function.IntSupplier activeSeason = () -> 0;
    private com.game.scene.progression.BattleProgressionTables progressionTables =
            com.game.scene.progression.BattleProgressionTables.EMPTY;

    public AttributeService(AttributeTables tables, SceneClock clock, CurrencyService currency) {
        this(tables, clock, currency, SceneMetrics.noop());
    }

    /** @param metrics 战斗在途闸的拒绝计数（{@code game.scene.battle.gate.rejects{gate=attribute}}） */
    public AttributeService(AttributeTables tables, SceneClock clock, CurrencyService currency, SceneMetrics metrics) {
        this(tables, clock, currency, metrics, new com.game.scene.equip.EquipmentRules(
                com.game.scene.equip.EquipmentTables.empty(), bound -> 0));
    }

    public AttributeService(AttributeTables tables, SceneClock clock, CurrencyService currency, SceneMetrics metrics,
                            com.game.scene.equip.EquipmentRules equipment) {
        this.tables = tables;
        this.clock = clock;
        this.currency = currency;
        this.metrics = metrics;
        this.equipment = equipment;
    }

    /** 装备变更保持当前血蓝比例，不提供穿脱回血入口。 */
    public void equipmentChanged(ScenePlayer player) { recalculate(player, RecalcReason.EQUIPMENT); }

    /** 绑定平滑升级曲线表视图（供面板经验展示与战斗结算升级使用）。 */
    public AttributeService withProgressionTables(com.game.scene.progression.BattleProgressionTables progressionTables) {
        this.progressionTables = progressionTables == null
                ? com.game.scene.progression.BattleProgressionTables.EMPTY
                : progressionTables;
        return this;
    }

    /** 修习被动与换装同样按比例保留当前血蓝。 */
    public void skillsChanged(ScenePlayer player) { recalculate(player, RecalcReason.SKILL); }

    /** 装配赛季轻属性与当季免费技能被动来源（场景逻辑线程调用）。 */
    public AttributeService withSeason(
            java.util.function.BiConsumer<ScenePlayer, com.game.proto.EquipmentEffects.Builder> seasonEffects,
            java.util.function.IntSupplier activeSeason) {
        this.seasonEffects = seasonEffects;
        this.activeSeason = activeSeason == null ? () -> 0 : activeSeason;
        return this;
    }

    // ------------------------------------------------------------------ 加载

    /**
     * 玩家实例建好后调用一次（进场与接管都会走到）：算出二级属性；已分配点原样带着，不清不返还（{@link AttributeRules#evaluatePool}）。
     * 当前气血 / 法力按新上限往下夹（存档值，登录时旧上限视为 0，同基线 RescaleCurrent），
     * 阵亡或没有记录（新号 / 满血时不写）的按上限回满（基线 ApplyClassInitialAttributesOrRevive + TopUpToDerivedMax）。
     */
    public void initializeOnLoad(ScenePlayer player) {
        PlayerAttributes attributes = player.attributes();
        warnAllocationsNotEffective(player);
        recalculate(player, RecalcReason.LOAD);
        Derived derived = attributes.derived();
        PlayerRevive.Result vitals = PlayerRevive.reviveIfDead(attributes.health(), attributes.mana(),
                derived.maxHealth(), derived.maxMana());
        attributes.setHealth(vitals.health());
        attributes.setMana(vitals.mana());
    }

    /** 加载不改写加点，改表缩点、降级、版本回滚在线上看得见的痕迹只有这两条告警；只在加载时打，免得每次写操作重复刷。 */
    private void warnAllocationsNotEffective(ScenePlayer player) {
        int level = level(player);
        String playerId = Long.toUnsignedString(player.playerId());
        for (Scheme scheme : player.attributes().schemes()) {
            for (AttributePoolTable pool : tables.playerPools()) {
                PoolState state = poolState(scheme, pool, level);
                if (!state.effective()) {
                    log.warn("[PlayerAttribute] metric=allocation_not_effective kind=pool player_id={} scheme={} pool={} state={} "
                                    + "dimension_cap={}; stored allocation carried as-is, pool counts as 0",
                            playerId, scheme.id(), pool.getId(), state, pool.getDimensionCap());
                }
            }
            List<Integer> unknown = scheme.allocatedView().keySet().stream()
                    .filter(dimensionId -> tables.playerPoolIdOf(dimensionId) == 0).toList();
            if (!unknown.isEmpty()) {
                log.warn("[PlayerAttribute] metric=allocation_not_effective kind=unknown_dimension player_id={} scheme={} "
                                + "dimensions={}; carried as-is, never effective, counted as spent",
                        playerId, scheme.id(), unknown);
            }
        }
    }

    // ------------------------------------------------------------------ 重算

    void recalculate(ScenePlayer player, RecalcReason reason) {
        PlayerAttributes attributes = player.attributes();
        int level = level(player);
        Scheme scheme = attributes.activeScheme();
        ClassTable classRow = tables.classRow(player.classId());

        Accumulator acc = Accumulator.classInitial(classRow);
        Accumulator standard = standardBaseAtLevelCap(classRow);
        var equipmentBonus = com.game.scene.equip.EquipmentBonuses.collect(player.bags(), equipment);
        if (seasonEffects != null) {
            var mergedEffects = equipmentBonus.effects().toBuilder();
            seasonEffects.accept(player, mergedEffects);
            equipmentBonus = new com.game.scene.equip.EquipmentBonuses(
                    equipmentBonus.primary(), equipmentBonus.allPrimary(), equipmentBonus.flat(),
                    equipmentBonus.combat(), mergedEffects.build());
        }
        attributes.setEquipment(equipmentBonus);
        for (AttributeDimensionTable dimension : tables.playerDimensions()) {
            double natural = (double) Integer.toUnsignedLong(dimension.getBasePerLevel()) * level;
            if (natural > 0.0) {
                acc.addLinear(dimension, natural);
            }
            acc.addLinear(dimension, equipmentBonus.primary(dimension.getId()));
            long allocated = effectiveAllocated(scheme, dimension, level);
            if (allocated == 0) {
                continue;
            }
            AttributeAllocRatioTable ratio = tables.allocRatio(dimension.getId(), player.classId());
            AttributePoolTable pool = tables.poolOf(dimension);
            if (ratio != null && pool != null) {
                acc.addAllocatedByFormula(standard, ratio, allocated, tables.formulaRule(pool, PlayerLevels.MAX_LEVEL));
            } else {
                acc.addLinear(dimension, (double) allocated);
            }
        }

        Derived flat = equipmentBonus.flat();
        acc.maxHealth += flat.maxHealth(); acc.maxMana += flat.maxMana();
        acc.physicalAttack += flat.physicalAttack(); acc.magicAttack += flat.magicAttack();
        acc.speed += flat.speed(); acc.defense += flat.defense();
        var catalog = player.skillCatalog();
        var learned = player.learnedSkills();
        int currentSeasonId = activeSeason.getAsInt();
        java.util.function.ToDoubleFunction<com.game.battle.engine.ClassSkillRules.PassiveStat> passive =
                stat -> catalog.passive(player.classId(), player.level(), learned, stat, currentSeasonId);
        var effects = equipmentBonus.effects();
        acc.maxHealth *= 1 + passive.applyAsDouble(com.game.battle.engine.ClassSkillRules.PassiveStat.MAX_HEALTH)
                + (effects.getMaxHealthBps() + effects.getSeasonMaxHealthBps()) / 10000.0;
        acc.maxMana *= 1 + passive.applyAsDouble(com.game.battle.engine.ClassSkillRules.PassiveStat.MAX_MANA);
        acc.physicalAttack *= 1 + passive.applyAsDouble(com.game.battle.engine.ClassSkillRules.PassiveStat.PHYSICAL_ATTACK) + effects.getPhysicalAttackBps() / 10000.0;
        acc.magicAttack *= 1 + passive.applyAsDouble(com.game.battle.engine.ClassSkillRules.PassiveStat.MAGIC_ATTACK) + effects.getMagicAttackBps() / 10000.0;
        acc.speed *= 1 + passive.applyAsDouble(com.game.battle.engine.ClassSkillRules.PassiveStat.SPEED) + effects.getSpeedBps() / 10000.0;
        acc.defense *= 1 + passive.applyAsDouble(com.game.battle.engine.ClassSkillRules.PassiveStat.DEFENSE)
                + effects.getSeasonDefenseBps() / 10000.0;
        long crit = floor(passive.applyAsDouble(com.game.battle.engine.ClassSkillRules.PassiveStat.CRIT) * 100 + 1e-9);
        var combat = equipmentBonus.combat();
        if (crit > 0) combat = combat.toBuilder()
                .setPhysicalCritRate(addUnsignedSaturating(combat.getPhysicalCritRate(), crit))
                .setMagicCritRate(addUnsignedSaturating(combat.getMagicCritRate(), crit)).build();
        attributes.setCombat(combat);
        Derived old = attributes.derived();
        Derived derived = new Derived(Math.max(floor(acc.maxHealth), 1), floor(acc.maxMana),
                floor(acc.physicalAttack), floor(acc.magicAttack), floor(acc.speed), floor(acc.defense));
        attributes.setDerived(derived);

        long health = attributes.health();
        long mana = attributes.mana();
        if (reason == RecalcReason.LEVEL_CHANGED) {
            if (health > 0 && derived.maxHealth() > old.maxHealth() && old.maxHealth() > 0) {
                health += derived.maxHealth() - old.maxHealth();
            }
            if (derived.maxMana() > old.maxMana() && old.maxMana() > 0) {
                mana += derived.maxMana() - old.maxMana();
            }
            health = Math.min(health, derived.maxHealth());
            if (derived.maxMana() > 0) {
                mana = Math.min(mana, derived.maxMana());
            }
        } else {
            health = AttributeRules.rescaleCurrent(health, old.maxHealth(), derived.maxHealth());
            mana = AttributeRules.rescaleCurrent(mana, old.maxMana(), derived.maxMana());
        }
        attributes.setHealth(health);
        attributes.setMana(mana);
    }

    /**
     * 85 级标准基础属性 = 职业初值 + 每个角色维度的自然成长 × 等级上限（不含加点、不含装备）。加点公式的基准，
     * 按表现算而不单独配（改职业初值或自然成长时自动跟着变）。
     */
    private Accumulator standardBaseAtLevelCap(ClassTable classRow) {
        Accumulator acc = Accumulator.classInitial(classRow);
        for (AttributeDimensionTable dimension : tables.playerDimensions()) {
            if (dimension.getBasePerLevel() == 0) {
                continue;
            }
            acc.addLinear(dimension, (double) Integer.toUnsignedLong(dimension.getBasePerLevel()) * PlayerLevels.MAX_LEVEL);
        }
        return acc;
    }

    private static long addUnsignedSaturating(long value, long addition) {
        long sum = value + addition;
        return Long.compareUnsigned(sum, value) < 0 ? -1L : sum;
    }

    private static long floor(double value) {
        return value <= 0.0 ? 0 : (long) Math.floor(value);
    }

    /** 六项二级属性的临时累加器。 */
    private static final class Accumulator {
        double maxHealth;
        double maxMana;
        double physicalAttack;
        double magicAttack;
        double speed;
        double defense;

        static Accumulator classInitial(ClassTable classRow) {
            Accumulator acc = new Accumulator();
            if (classRow != null) {
                acc.maxHealth = (double) classRow.getInitHealth();
                acc.maxMana = (double) classRow.getInitMana();
                acc.speed = (double) classRow.getInitSpeed();
            }
            return acc;
        }

        void addLinear(AttributeDimensionTable dimension, double points) {
            maxHealth += dimension.getMaxHealth() * points;
            maxMana += dimension.getMaxMana() * points;
            physicalAttack += dimension.getPhysicalAttack() * points;
            magicAttack += dimension.getMagicAttack() * points;
            speed += dimension.getSpeed() * points;
            defense += dimension.getDefense() * points;
        }

        void addAllocatedByFormula(Accumulator standard, AttributeAllocRatioTable ratio, long allocated,
                                   AttributeRules.FormulaRule rule) {
            maxHealth += AttributeRules.allocatedIncrement(standard.maxHealth, ratio.getMaxHealth(), allocated, rule);
            maxMana += AttributeRules.allocatedIncrement(standard.maxMana, ratio.getMaxMana(), allocated, rule);
            physicalAttack += AttributeRules.allocatedIncrement(standard.physicalAttack, ratio.getPhysicalAttack(),
                    allocated, rule);
            magicAttack += AttributeRules.allocatedIncrement(standard.magicAttack, ratio.getMagicAttack(), allocated, rule);
            speed += AttributeRules.allocatedIncrement(standard.speed, ratio.getSpeed(), allocated, rule);
            defense += AttributeRules.allocatedIncrement(standard.defense, ratio.getDefense(), allocated, rule);
        }
    }

    // ------------------------------------------------------------------ 面板

    private int maxSchemesFor(ScenePlayer player) {
        long nowSec = Math.floorDiv(clock.epochMillis(), 1000L);
        int freeSchemes = com.game.scene.skill.SkillLoadoutRules.freeSchemesForLevel(level(player));
        boolean lightCard = com.game.scene.afkpass.AfkPassRules.isActive(player.afkPassExpiresAt(), nowSec);
        int loadoutUnlocked = com.game.scene.skill.SkillLoadoutRules.unlockedSchemes(
                freeSchemes,
                lightCard,
                player.learnedSkills().rentedExtraSlots(),
                player.learnedSkills().rentExpiresAtSec(),
                nowSec);
        return Math.max(tables.maxSchemes(), loadoutUnlocked);
    }

    private AttributePoolTable primaryPlayerPool() {
        List<AttributePoolTable> pools = tables.playerPools();
        return pools.isEmpty() ? null : pools.get(0);
    }

    public SchemeAllocationSummary schemeAllocationSummary(ScenePlayer player, int schemeId) {
        AttributePoolTable pool = primaryPlayerPool();
        if (pool == null) {
            return null;
        }
        Scheme scheme = player.attributes().scheme(schemeId);
        PoolState state = poolState(scheme, pool, level(player));
        Map<Integer, Integer> alloc = new LinkedHashMap<>();
        for (AttributeDimensionTable dim : tables.dimensionsOf(pool.getId())) {
            long pts = scheme != null ? scheme.allocated(dim.getId()) : 0L;
            alloc.put(dim.getId(), (int) Math.min(pts, AttributeRules.UINT32_MAX));
        }
        return new SchemeAllocationSummary(alloc, (int) state.remaining(), (int) state.total());
    }

    public long playerPoolResetCostGold(ScenePlayer player) {
        AttributePoolTable pool = primaryPlayerPool();
        int level = level(player);
        return pool == null ? 0L : resetCost(pool, level, poolState(player.attributes().activeScheme(), pool, level));
    }

    public long switchCooldownUntil(ScenePlayer player) {
        long cooldown = tables.switchCooldownSeconds();
        if (cooldown <= 0) {
            return 0L;
        }
        return player.attributes().lastSwitchTime() + cooldown;
    }

    public PreparedSchemeAllocation prepareSchemeAllocation(ScenePlayer player, int schemeId,
                                                            Map<Integer, Integer> target, boolean resetIfNeeded) {
        int writable = checkWritable(player);
        if (writable != 0) {
            return new PreparedSchemeAllocation(writable, 0, 0L, false, Map.of());
        }
        AttributePoolTable pool = primaryPlayerPool();
        if (pool == null) {
            return new PreparedSchemeAllocation(POOL_NOT_FOUND, 0, 0L, false, Map.of());
        }
        Scheme existing = player.attributes().scheme(schemeId);
        Map<Integer, Long> current = new LinkedHashMap<>();
        for (AttributeDimensionTable dim : tables.dimensionsOf(pool.getId())) {
            current.put(dim.getId(), existing != null ? existing.allocated(dim.getId()) : 0L);
        }
        long cap = Integer.toUnsignedLong(pool.getDimensionCap());
        for (Map.Entry<Integer, Integer> e : target.entrySet()) {
            if (!current.containsKey(e.getKey())) {
                return new PreparedSchemeAllocation(
                        com.game.table.SkillErrorTip.skill_error.kSkillLoadoutAttributeInvalid_VALUE, 0, 0L, false, Map.of());
            }
            long want = Integer.toUnsignedLong(e.getValue());
            if (cap > 0 && want > cap) {
                return new PreparedSchemeAllocation(
                        com.game.table.SkillErrorTip.skill_error.kSkillLoadoutAttributeInvalid_VALUE, 0, 0L, false, Map.of());
            }
        }
        int level = level(player);
        PoolState state = poolState(existing, pool, level);
        Map<Integer, Long> finalTarget = new LinkedHashMap<>();
        long newUsed = 0L;
        boolean decreased = false;
        boolean changed = false;
        for (Map.Entry<Integer, Long> e : current.entrySet()) {
            int dimId = e.getKey();
            long curVal = e.getValue();
            long want = target.containsKey(dimId) ? Integer.toUnsignedLong(target.get(dimId)) : 0L;
            newUsed += want;
            decreased |= want < curVal;
            changed |= want != curVal;
            finalTarget.put(dimId, want);
        }
        if (!AttributeRules.isUnlocked(AttributeTables.toRule(pool), level) && newUsed > 0) {
            return new PreparedSchemeAllocation(
                    com.game.table.SkillErrorTip.skill_error.kSkillLoadoutAttributeInvalid_VALUE, 0, 0L, false, Map.of());
        }
        if (newUsed + state.foreignUsed() > state.total()) {
            return new PreparedSchemeAllocation(
                    com.game.table.SkillErrorTip.skill_error.kSkillLoadoutAttributeInvalid_VALUE, 0, 0L, false, Map.of());
        }
        // 不生效的池改动任何一项都算洗点重配（免费），不能当成「在原加点上只增不减」
        boolean needsReset = decreased || (!state.effective() && changed);
        long resetGold = 0L;
        if (needsReset) {
            if (!resetIfNeeded) {
                return new PreparedSchemeAllocation(
                        com.game.table.SkillErrorTip.skill_error.kSkillLoadoutAttributeResetRequired_VALUE, 0, 0L, false, Map.of());
            }
            resetGold = state.knownUsed() > 0 ? resetCost(pool, level, state) : 0L;
            if (resetGold > 0 && !player.wallet().canAffordGoldWithBind(resetGold)) {
                return new PreparedSchemeAllocation(GOLD_NOT_ENOUGH, 0, 0L, false, Map.of());
            }
        }
        return new PreparedSchemeAllocation(0, pool.getId(), resetGold, needsReset, finalTarget);
    }

    public UnifiedCommitResult commitSchemeAllocationAndSwitch(ScenePlayer player, int schemeId, String schemeName,
                                                               boolean applyAllocation, PreparedSchemeAllocation prepared) {
        if (applyAllocation && prepared.needsReset() && prepared.resetCostGold() > 0) {
            int paid = payGold(player, prepared.resetCostGold(), AssetAudit.Reason.ATTRIBUTE_RESET);
            if (paid != 0) {
                return new UnifiedCommitResult(paid, "");
            }
        }
        PlayerAttributes attrs = player.attributes();
        Scheme scheme = attrs.ensureScheme(schemeId, schemeName.isEmpty() ? defaultSchemeName(schemeId) : schemeName);
        if (!schemeName.isEmpty()) {
            scheme.rename(schemeName);
        }
        if (applyAllocation) {
            prepared.target().forEach(scheme::setAllocated);
        }
        String notice = "";
        if (attrs.activeSchemeId() != schemeId) {
            long now = Math.floorDiv(clock.epochMillis(), 1000L);
            long cooldown = tables.switchCooldownSeconds();
            if (cooldown > 0 && attrs.lastSwitchTime() + cooldown > now) {
                notice = ServerTextIds.encode(ServerTextIds.SERVER_ATTR_UNIFIED_SAVE_COOLDOWN_NOTICE);
            } else {
                attrs.switchTo(schemeId, now);
            }
        }
        return new UnifiedCommitResult(0, notice);
    }

    public String trySyncLinkedScheme(ScenePlayer player, int schemeId, String schemeName) {
        PlayerAttributes attrs = player.attributes();
        Scheme scheme = attrs.ensureScheme(schemeId, schemeName.isEmpty() ? defaultSchemeName(schemeId) : schemeName);
        if (!schemeName.isEmpty() && scheme.name().isEmpty()) {
            scheme.rename(schemeName);
        }
        if (attrs.activeSchemeId() == schemeId) {
            return "";
        }
        long now = Math.floorDiv(clock.epochMillis(), 1000L);
        long cooldown = tables.switchCooldownSeconds();
        if (cooldown > 0 && attrs.lastSwitchTime() + cooldown > now) {
            return ServerTextIds.encode(ServerTextIds.SERVER_ATTR_SYNC_LINKED_COOLDOWN_NOTICE);
        }
        attrs.switchTo(schemeId, now);
        return "";
    }

    /** 全量面板（客户端零配表：维度名 / 说明 / 上限 / 剩余点 / 二级属性都在这里）。只读，不改状态。 */
    public AttributePanelInfo buildPanel(ScenePlayer player) {
        PlayerAttributes attributes = player.attributes();
        Scheme scheme = attributes.activeScheme();
        int level = level(player);
        var expDisplay = com.game.scene.progression.BattleProgressionRules.computeLevelExpDisplay(
                level, player.progression().totalExp(), progressionTables.levelExpRows());
        AttributePanelInfo.Builder panel = AttributePanelInfo.newBuilder()
                .setSupportEffects(com.game.scene.skill.CharacterSupport.build(player, activeSeason.getAsInt()))
                .setEquipmentEffects(attributes.equipment().effects())
                .setLevel(level)
                .setTotalExp(expDisplay.totalExp())
                .setCurrentLevelExp(expDisplay.currentLevelExp())
                .setNextLevelExp(expDisplay.nextLevelExp())
                .setIsMaxLevel(expDisplay.isMaxLevel())
                .setActiveSchemeId(attributes.activeSchemeId())
                .setMaxSchemes(maxSchemesFor(player))
                .setCreateSchemeCostGold(tables.createSchemeCost(attributes.schemes().size()));
        long cooldown = tables.switchCooldownSeconds();
        if (cooldown > 0) {
            panel.setSwitchCooldownUntil(attributes.lastSwitchTime() + cooldown);
        }
        for (AttributePoolTable pool : tables.playerPools()) {
            PoolState state = poolState(scheme, pool, level);
            panel.addPools(AttributePoolInfo.newBuilder()
                    .setPoolId(pool.getId())
                    .setTotal((int) state.total())
                    .setRemaining((int) state.remaining())
                    .setDimensionCap(pool.getDimensionCap())
                    .setUnlocked(AttributeRules.isUnlocked(AttributeTables.toRule(pool), level))
                    .setUnlockLevel(pool.getUnlockLevel())
                    .setResetCostGold(resetCost(pool, level, state)));
        }
        for (AttributeDimensionTable dimension : tables.playerDimensions()) {
            // 已分配照发存储值（池不生效时玩家也看得到自己的加点还在），value 只算生效的那部分
            long allocated = scheme != null ? scheme.allocated(dimension.getId()) : 0;
            AttributeDimensionInfo.Builder info = AttributeDimensionInfo.newBuilder()
                    .setDimensionId(dimension.getId())
                    .setPoolId(dimension.getPoolId())
                    .setAllocated((int) allocated)
                    .setBonus((int) Math.min(0xffff_ffffL, attributes.equipment().primary(dimension.getId())))
                    .setValue(com.game.scene.equip.EquipmentRules.add(
                            Integer.toUnsignedLong(dimension.getBasePerLevel()) * level + effectiveAllocated(scheme, dimension, level),
                            attributes.equipment().primary(dimension.getId())))
                    .setSort(dimension.getSort());
            AttributePoolTable pool = tables.poolOf(dimension);
            if (pool != null) {
                info.setCap(pool.getDimensionCap());
            }
            panel.addDimensions(info);
        }
        for (Scheme s : attributes.schemes()) {
            panel.addSchemes(AttributeSchemeInfo.newBuilder().setSchemeId(s.id()).setName(s.name()));
        }
        Derived derived = attributes.derived();
        panel.setDerived(DerivedAttributeInfo.newBuilder()
                .setMaxHealth(derived.maxHealth())
                .setMaxMana(derived.maxMana())
                .setPhysicalAttack(derived.physicalAttack())
                .setMagicAttack(derived.magicAttack())
                .setSpeed(derived.speed())
                .setDefense(derived.defense())
                .setHealth(attributes.health())
                .setMana(attributes.mana()));
        var classRow = tables.classRow(player.classId());
        var displayOrder = java.util.Comparator.comparing(com.game.table.EquipAttributeTable::getSort, Integer::compareUnsigned)
                .thenComparing(com.game.table.EquipAttributeTable::getId, Integer::compareUnsigned);
        Map<Integer, com.game.table.EquipAttributeTable> combatRows = new java.util.HashMap<>();
        equipment.tables().attributes().stream().filter(a -> a.getEffect() == 5 && com.game.scene.equip.EquipmentRules.accepted(a))
                .forEach(a -> combatRows.merge(a.getEffectParam(), a, (left, right) -> displayOrder.compare(left, right) <= 0 ? left : right));
        var effects = attributes.equipment().effects();
        combatRows.values().stream()
                .sorted(java.util.Comparator.comparing(com.game.table.EquipAttributeTable::getSort, Integer::compareUnsigned)
                        .thenComparingInt(com.game.table.EquipAttributeTable::getEffectParam)).forEach(a -> {
                    int id = a.getEffectParam();
                    var field = com.game.proto.CombatAttributes.getDescriptor().findFieldByNumber(id);
                    long value = (long) attributes.combat().getField(field);
                    long base = classRow == null ? 0 : (id == 1 || id == 2) ? classRow.getInitCritchance()
                            : (id == 14 || id == 15) ? classRow.getInitResistance() : 0;
                    // 这一行是整数百分点；固定词条的万分比折进来，细数在 equipment_effects 里全量下发。
                    int fixedBps = switch (id) {
                        case 1 -> effects.getPhysicalCritBps();
                        case 2 -> effects.getMagicCritBps();
                        case 14 -> effects.getMagicResistBps();
                        case 15 -> effects.getPhysicalResistBps();
                        default -> 0;
                    };
                    long total = com.game.scene.equip.EquipmentRules.add(
                            com.game.scene.equip.EquipmentRules.add(value, base < 0 ? Long.MAX_VALUE : base), fixedBps / 100);
                    panel.addCombat(com.game.proto.CombatAttributeInfo.newBuilder().setCombatId(id).setAttributeId(a.getId())
                            .setValue(a.getPercent() != 0 ? Math.min(100, total) : total)
                            .setPercent(a.getPercent() != 0).setSort(a.getSort()));
                });
        return panel.build();
    }

    // ------------------------------------------------------------------ 写操作

    /**
     * 确认加点：{@code target} 是该池「目标已分配」（全量、幂等；缺省维度视为不变；值按 uint32 原样传入）。
     * 拒绝码按基线顺序：池 25000 → 方案 25006 → 未解锁 25001 → 逐维（维度号升序）不属本池 25002 / 减少 25004 / 超上限 25005
     * → 无变化 25014 → 超剩余 25003。
     */
    public int allocate(ScenePlayer player, int poolId, Map<Integer, Integer> target) {
        int writable = checkWritable(player);
        if (writable != 0) {
            return writable;
        }
        AttributePoolTable pool = tables.playerPool(poolId);
        if (pool == null) {
            return POOL_NOT_FOUND;
        }
        Scheme scheme = player.attributes().activeScheme();
        if (scheme == null) {
            return SCHEME_NOT_FOUND;
        }
        Map<Integer, Long> current = new LinkedHashMap<>();
        for (AttributeDimensionTable dimension : tables.dimensionsOf(poolId)) {
            current.put(dimension.getId(), scheme.allocated(dimension.getId()));
        }
        // 基线按 std::map（维度号的无符号升序）逐项校验，第一处违规定拒绝码
        Map<Integer, Long> sortedTarget = new TreeMap<>(Integer::compareUnsigned);
        target.forEach((dimension, points) -> sortedTarget.put(dimension, Integer.toUnsignedLong(points)));
        int level = level(player);
        long remaining = poolState(scheme, pool, level).remaining();
        Validation validation = AttributeRules.validateAllocation(AttributeTables.toRule(pool), level, current,
                sortedTarget, remaining);
        if (validation.error() != AllocError.OK) {
            return tipOf(validation.error());
        }
        sortedTarget.forEach(scheme::setAllocated);
        recalculate(player, RecalcReason.ALLOCATE);
        log.debug("加点 player={} pool={} scheme={} delta={} remaining={}", player.playerId(), poolId, scheme.id(),
                validation.delta(), remaining - validation.delta());
        return 0;
    }

    /**
     * 洗点：清空当前方案里该池本版本认识的维度，点数返还；按表扣金币（先扣费成功再清点，扣费失败什么都不动），池不生效时免费。
     * 不认识的键不归这个池，原样留着；只剩这种键时回「无可洗」，不能收了钱却什么都没清。
     */
    public int reset(ScenePlayer player, int poolId) {
        int writable = checkWritable(player);
        if (writable != 0) {
            return writable;
        }
        AttributePoolTable pool = tables.playerPool(poolId);
        if (pool == null) {
            return POOL_NOT_FOUND;
        }
        Scheme scheme = player.attributes().activeScheme();
        if (scheme == null) {
            return SCHEME_NOT_FOUND;
        }
        int level = level(player);
        PoolState state = poolState(scheme, pool, level);
        if (state.knownUsed() == 0) {
            return NOTHING_TO_CHANGE;
        }
        long cost = resetCost(pool, level, state);
        int paid = payGold(player, cost, AssetAudit.Reason.ATTRIBUTE_RESET);
        if (paid != 0) {
            return paid;
        }
        if (!state.effective()) {
            log.warn("[PlayerAttribute] metric=allocation_reset_free_ineffective player_id={} pool={} scheme={} state={} dimension_cap={}",
                    Long.toUnsignedString(player.playerId()), poolId, scheme.id(), state, pool.getDimensionCap());
        }
        for (AttributeDimensionTable dimension : tables.dimensionsOf(poolId)) {
            scheme.setAllocated(dimension.getId(), 0);
        }
        recalculate(player, RecalcReason.RESET);
        log.debug("洗点 player={} pool={} scheme={} cost_gold={}", player.playerId(), poolId, scheme.id(), cost);
        return 0;
    }

    /**
     * 自动加点：按职业方案（缺则通用兜底）把该池剩余点算成建议「目标已分配」，只算不落。不受写前置约束（同基线）。
     * 拒绝码顺序：池 25000 → 未解锁 25001 → 方案 25006 → 没有可用方案 25013 → 没有剩余点 25014。
     */
    public AutoAllocation autoAllocate(ScenePlayer player, int poolId) {
        AttributePoolTable pool = tables.playerPool(poolId);
        if (pool == null) {
            return new AutoAllocation(POOL_NOT_FOUND, Map.of());
        }
        int level = level(player);
        PoolRule rule = AttributeTables.toRule(pool);
        if (!AttributeRules.isUnlocked(rule, level)) {
            return new AutoAllocation(POOL_LOCKED, Map.of());
        }
        Scheme scheme = player.attributes().activeScheme();
        if (scheme == null) {
            return new AutoAllocation(SCHEME_NOT_FOUND, Map.of());
        }
        AttributeAutoPlanTable plan = tables.autoPlan(player.classId(), poolId);
        if (plan == null || plan.getDimensionCount() == 0) {
            return new AutoAllocation(NO_AUTO_PLAN, Map.of());
        }
        Map<Integer, Long> suggested = new LinkedHashMap<>();
        for (AttributeDimensionTable dimension : tables.dimensionsOf(poolId)) {
            suggested.put(dimension.getId(), scheme.allocated(dimension.getId()));
        }
        List<Integer> order = new ArrayList<>();
        List<Long> weights = new ArrayList<>();
        for (int i = 0; i < plan.getDimensionCount(); i++) {
            int dimensionId = plan.getDimension(i);
            if (!suggested.containsKey(dimensionId)) {
                continue; // 表配错池的维度直接忽略
            }
            order.add(dimensionId);
            weights.add(i < plan.getWeightCount() ? Integer.toUnsignedLong(plan.getWeight(i)) : 1L);
        }
        long remaining = poolState(scheme, pool, level).remaining();
        if (remaining == 0) {
            return new AutoAllocation(NOTHING_TO_CHANGE, Map.of());
        }
        AttributeRules.distributePoints(rule, order, weights, remaining, suggested);
        return new AutoAllocation(0, suggested);
    }

    /** 开新方案（无幂等键旧入口，保留兼容测试与内部调用）。 */
    public SchemeCreation createScheme(ScenePlayer player, String name) {
        return createScheme(player, com.game.proto.CreateAttributeSchemeRequest.newBuilder().setName(name == null ? "" : name).build());
    }

    /**
     * 开新方案（174，接入 {@link com.game.scene.player.PlayerClientRequestLedger} 幂等去重）：
     * 查账排在冻结、战斗、上限、命名、扣费等一切状态校验之前；同键同参数重放回首次方案号并标 {@code replayed=true}，
     * 同键换参数或跨接口复用回 1005，账本损坏 fail-closed 回 1003；仅成功后记键，业务拒绝不记。
     */
    public SchemeCreation createScheme(ScenePlayer player, com.game.proto.CreateAttributeSchemeRequest request) {
        long requestId = request.getClientRequestId();
        com.google.protobuf.ByteString fingerprint = null;
        if (requestId != 0) {
            var ledger = player.clientRequestLedger();
            if (!ledger.isValid()) {
                return new SchemeCreation(SERVICE_UNAVAILABLE, 0, false);
            }
            fingerprint = com.game.scene.player.PlayerClientRequestLedger.fingerprint(
                    request.toBuilder().clearClientRequestId().build());
            var check = ledger.check(requestId,
                    com.game.scene.player.PlayerClientRequestLedger.KIND_CREATE_ATTRIBUTE_SCHEME, fingerprint);
            if (check.verdict() == com.game.scene.player.PlayerClientRequestLedger.Verdict.REPLAY) {
                return new SchemeCreation(0, check.record().getCreatedSchemeId(), true);
            }
            if (check.verdict() == com.game.scene.player.PlayerClientRequestLedger.Verdict.MISMATCH) {
                return new SchemeCreation(INVALID_PARAMETER, 0, false);
            }
        }
        int writable = checkWritable(player);
        if (writable != 0) {
            return new SchemeCreation(writable, 0, false);
        }
        PlayerAttributes attributes = player.attributes();
        int count = attributes.schemes().size();
        if (count >= maxSchemesFor(player)) {
            return new SchemeCreation(SCHEME_LIMIT, 0, false);
        }
        String name = request.getName();
        String finalName;
        if (name.isEmpty()) {
            finalName = defaultSchemeName(count + 1);
        } else {
            if (!isSchemeNameValid(name)) {
                return new SchemeCreation(SCHEME_NAME_INVALID, 0, false);
            }
            finalName = name;
        }
        long cost = tables.createSchemeCost(count);
        int paid = payGold(player, cost, AssetAudit.Reason.ATTRIBUTE_SCHEME_CREATE);
        if (paid != 0) {
            return new SchemeCreation(paid, 0, false);
        }
        int schemeId = attributes.addScheme(finalName);
        if (requestId != 0) {
            player.clientRequestLedger().remember(com.game.player.store.state.ClientRequestRecordState.newBuilder()
                    .setKey(requestId)
                    .setKind(com.game.scene.player.PlayerClientRequestLedger.KIND_CREATE_ATTRIBUTE_SCHEME)
                    .setFingerprint(fingerprint)
                    .setCreatedSchemeId(schemeId));
        }
        log.debug("开新方案 player={} scheme={} cost_gold={}", player.playerId(), schemeId, cost);
        return new SchemeCreation(0, schemeId, false);
    }

    /** 切换方案：不存在 25006 → 已是当前 25010 → 冷却中 25008（按墙钟 Unix 秒）→ 切换并按比例重算。 */
    public int switchScheme(ScenePlayer player, int schemeId) {
        int writable = checkWritable(player);
        if (writable != 0) {
            return writable;
        }
        PlayerAttributes attributes = player.attributes();
        if (attributes.scheme(schemeId) == null) {
            return SCHEME_NOT_FOUND;
        }
        if (attributes.activeSchemeId() == schemeId) {
            return SCHEME_ALREADY_ACTIVE;
        }
        long now = Math.floorDiv(clock.epochMillis(), 1000);
        long cooldown = tables.switchCooldownSeconds();
        if (cooldown > 0 && attributes.lastSwitchTime() + cooldown > now) {
            return SWITCH_COOLDOWN;
        }
        attributes.switchTo(schemeId, now);
        recalculate(player, RecalcReason.SCHEME_SWITCH);
        log.debug("切换方案 player={} scheme={}", player.playerId(), schemeId);
        return 0;
    }

    /** 改名：先校验名字（不合法 25009，不做默认命名）再找方案（25006）；不查重名。 */
    public int renameScheme(ScenePlayer player, int schemeId, String name) {
        int writable = checkWritable(player);
        if (writable != 0) {
            return writable;
        }
        if (!isSchemeNameValid(name)) {
            return SCHEME_NAME_INVALID;
        }
        Scheme scheme = player.attributes().scheme(schemeId);
        if (scheme == null) {
            return SCHEME_NOT_FOUND;
        }
        scheme.rename(name);
        return 0;
    }

    /**
     * GM 设等级（1..85，越界 1005）。等级不变也照常走一遍（同基线）。成功后已按「等级变化」重算；
     * 推 170 等连带由调用方按基线顺序做（见 {@code AttributeFeature}）。
     */
    public int gmSetLevel(ScenePlayer player, int level) {
        int writable = checkWritable(player);
        if (writable != 0) {
            return writable;
        }
        if (!PlayerLevels.isValid(level)) {
            return INVALID_PARAMETER;
        }
        int old = player.level();
        if (old < 0 || old > PlayerLevels.MAX_LEVEL) {
            log.warn("[PlayerAttribute] GM level set overwrites a carried stored level above the cap: player_id={} stored_level={} cap={} new_level={}",
                    Long.toUnsignedString(player.playerId()), Integer.toUnsignedString(old), PlayerLevels.MAX_LEVEL, level);
        }
        player.setLevel(level);
        log.info("GM 设等级 player={} {} -> {}", player.playerId(), old, level);
        recalculate(player, RecalcReason.LEVEL_CHANGED);
        return 0;
    }

    /**
     * 战斗结算经验入账与平滑升级（不推面板、不额外触发存盘，由收件箱确认落盘后统一公开）。
     * 严守混版本超上限与 GM 调高级号只升不降保护；total_exp 无符号溢出返回 null。
     */
    public com.game.scene.progression.BattleProgressionRules.LevelProgressResult applyBattleExpAndLevelUp(
            ScenePlayer player, long expGain,
            com.game.scene.pet.PetService pets,
            com.game.scene.mission.MissionService missions) {
        var result = com.game.scene.progression.BattleProgressionRules.resolveLevelForExp(
                player.level(), player.progression().totalExp(), expGain, progressionTables.levelExpRows());
        if (result == null) {
            return null;
        }
        player.progression().setTotalExp(result.totalExpAfter());
        if (result.leveledUp()) {
            player.setLevel(result.storedLevelAfter());
            recalculate(player, RecalcReason.LEVEL_CHANGED);
            if (pets != null) {
                pets.onOwnerLevelChanged(player);
            }
            if (missions != null) {
                for (int lvl = result.levelBefore() + 1; lvl <= result.levelAfter(); lvl++) {
                    missions.onLevelReached(player, lvl);
                }
            }
            log.info("战斗经验升级 player={} {} -> {} total_exp={}",
                    Long.toUnsignedString(player.playerId()), result.levelBefore(), result.levelAfter(),
                    Long.toUnsignedString(result.totalExpAfter()));
        }
        return result;
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 写操作统一前置（基线 CheckWritable，加点 / 洗点 / 开方案 / 切方案 / 改名 / GM 设等级都过这里，自动加点不过）。
     * 基线在这里拒绝两种情形：跨 zone / 跨节点交接冻结中（1005）与回合制战斗在途（25011 kAttributeInBattle）。
     * 冻结已接入：跨节点换图的交出事务在途（{@link ScenePlayer#frozen()}）回 1005（客户端入口另按冻结策略收拢，scene-handoff-spec §5.9，
     * 这里是纵深防御；选目标中不冻结）。173 自动加点只算不落、不过这道闸，冻结中由分发入口回 1005（D9）。
     * 回合制战斗在途（{@link ScenePlayer#inBattle()}，备战或战斗中）回 25011（scene-battle-spec §7.13）。战斗结算的气血回写不经过这里
     * （结算应用时战斗冻结还没摘，§7.11 e 步）。
     */
    private int checkWritable(ScenePlayer player) {
        if (player.frozen()) {
            return INVALID_PARAMETER;
        }
        if (player.inBattle()) {
            metrics.battleGateReject(BattleGate.ATTRIBUTE);
            return IN_BATTLE;
        }
        return 0;
    }

    /** 扣银两（优先消耗绑定银两，不足由流通银两补齐）：0 不扣；余额不足回 25012。 */
    private int payGold(ScenePlayer player, long cost, AssetAudit.Reason reason) {
        if (cost == 0) {
            return 0;
        }
        if (cost < 0 || !player.wallet().canAffordGoldWithBind(cost)) {
            return GOLD_NOT_ENOUGH;
        }
        Wallet.SplitDeduction change = currency.deductGoldPreferBind(player, cost, reason);
        return change.ok() ? 0 : change.tipId();
    }

    /**
     * 当前等级下重置本池的金币：低于免费等级免费（0 = 不设免费等级）。池不生效时也免费：不生效来自改表缩点、降级或混版本，
     * 不是玩家的操作，不能让玩家为一份没有生效的加点付费。
     */
    private static long resetCost(AttributePoolTable pool, int level, PoolState state) {
        long freeBelow = Integer.toUnsignedLong(pool.getResetFreeBelowLevel());
        if (!state.effective() || (freeBelow > 0 && level < freeBelow)) {
            return 0;
        }
        return pool.getResetCostGold();
    }

    /** @param scheme 为 null（当前方案指向不存在的方案）按没有加点算 */
    private PoolState poolState(Scheme scheme, AttributePoolTable pool, int level) {
        return AttributeRules.evaluatePool(AttributeTables.toRule(pool), level,
                scheme == null ? Map.of() : scheme.allocatedView(), tables::playerPoolIdOf);
    }

    /** 维度的生效加点：所属池生效时取存储值，否则为 0。 */
    private long effectiveAllocated(Scheme scheme, AttributeDimensionTable dimension, int level) {
        if (scheme == null) {
            return 0;
        }
        AttributePoolTable pool = tables.playerPool(dimension.getPoolId());
        return pool != null && poolState(scheme, pool, level).effective() ? scheme.allocated(dimension.getId()) : 0;
    }

    private static int level(ScenePlayer player) {
        return PlayerLevels.effective(player.level());
    }

    private static int tipOf(AllocError error) {
        return switch (error) {
            case OK -> 0;
            case POOL_LOCKED -> AttributeService.POOL_LOCKED;
            case DIMENSION_NOT_IN_POOL -> DIMENSION_NOT_FOUND;
            case CANNOT_DECREASE -> AttributeService.CANNOT_DECREASE;
            case CAP_EXCEEDED -> AttributeService.CAP_EXCEEDED;
            case NOT_ENOUGH_POINTS -> POINTS_NOT_ENOUGH;
            case NOTHING_TO_CHANGE -> AttributeService.NOTHING_TO_CHANGE;
        };
    }

    static String defaultSchemeName(int ordinal) {
        return switch (ordinal) {
            case 1 -> ServerTextIds.encode(ServerTextIds.SERVER_SCHEME_DEFAULT_1);
            case 2 -> ServerTextIds.encode(ServerTextIds.SERVER_SCHEME_DEFAULT_2);
            case 3 -> ServerTextIds.encode(ServerTextIds.SERVER_SCHEME_DEFAULT_3);
            case 4 -> ServerTextIds.encode(ServerTextIds.SERVER_SCHEME_DEFAULT_4);
            case 5 -> ServerTextIds.encode(ServerTextIds.SERVER_SCHEME_DEFAULT_5);
            case 6 -> ServerTextIds.encode(ServerTextIds.SERVER_SCHEME_DEFAULT_6);
            case 7 -> ServerTextIds.encode(ServerTextIds.SERVER_SCHEME_DEFAULT_7);
            case 8 -> ServerTextIds.encode(ServerTextIds.SERVER_SCHEME_DEFAULT_8);
            case 9 -> ServerTextIds.encode(ServerTextIds.SERVER_SCHEME_DEFAULT_9);
            default -> ServerTextIds.encode(ServerTextIds.SERVER_SCHEME_DEFAULT_FMT, Integer.toUnsignedString(ordinal));
        };
    }

    /** 方案名：和战法、装备方案名同一份规则（含底线词表与尖括号），码点数上限取表。 */
    boolean isSchemeNameValid(String name) {
        return com.game.scene.skill.SkillLoadoutRules.validateSchemeName(name, tables.schemeNameMaxLen());
    }
}
