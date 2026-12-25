package com.game.battle.engine;

import static com.game.battle.engine.EquipmentCombatRules.addSaturated;
import static com.game.battle.engine.WuxingExpansionRules.ELEMENT_EARTH;
import static com.game.battle.engine.WuxingExpansionRules.ELEMENT_FIRE;
import static com.game.battle.engine.WuxingExpansionRules.ELEMENT_METAL;
import static com.game.battle.engine.WuxingExpansionRules.ELEMENT_WATER;
import static com.game.battle.engine.WuxingExpansionRules.ELEMENT_WOOD;
import static com.game.battle.engine.WuxingRealmRules.*;
import static com.game.common.math.Unsigned.minUnsigned;
import static com.game.proto.eBattleHitKind.BATTLE_HIT_NORMAL;
import static com.game.proto.eBattleHitKind.BATTLE_HIT_REFLECT;

import com.game.battle.engine.BattleEffect.Hit;
import com.game.common.math.Unsigned;
import com.game.proto.eBattleEventType;
import com.game.proto.eBattleHitKind;
import com.game.table.BuffTable;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 五行幻境的局内效果：V1 符印的受击联动，加 V2 的 15 枚奇策与三同系共鸣（C++ {@code WuxingBoonRuntime} 与 {@code ApplyWuxing*}）。
 *
 * <p>各结算点只在自己的位置上调这里一次，数值与先后都写在这里。奇策只帮玩家方（team 0），敌方固定是 team 1。
 * 派生段最深 1 层（{@link WuxingRealmRules#MAX_PROC_DEPTH}）：奇策打出的伤害直接扣血，不再触发奇策，连招不会循环。
 */
final class WuxingRealmBattle {

    private static final int FIRST_PIERCE_DAMAGE_PCT = 35;
    private static final int EMPOWERED_DAMAGE_PCT = 20;
    private static final int VULNERABLE_DAMAGE_PCT = 18;
    private static final int ARMOR_BROKEN_DAMAGE_PCT = 15;
    /** 易伤、破甲从挂上的那一回合起再持续这么多回合。 */
    private static final int WEAKENED_EXTRA_ROUNDS = 2;
    /** 632：气血低于这个百分比才开始加成，气血归零时加满。 */
    private static final long FURY_HEALTH_PCT = 60L;
    private static final long FURY_MAX_DAMAGE_PCT = 35L;
    private static final long FURY_MAX_CRIT_PCT = 20L;
    private static final int MAX_BURN_STACKS = 3;
    private static final long BURN_PCT_PER_STACK = 4L;

    /** 一次出手 = 同一回合的同一个事件组：群攻、多段命中只数一次。 */
    private record OffensiveCasts(int count, int round, int groupId) {
    }

    private final BattleContext ctx;
    private boolean v2;
    private int boonMask;
    private int resonanceElement;
    private int procDepth;
    private final Set<Long> castThisRound = new HashSet<>();
    private final Set<Long> struckThisRound = new HashSet<>();
    private final Set<Long> petAssistedThisRound = new HashSet<>();
    private final Set<Long> empoweredActors = new HashSet<>();
    private final Set<Long> clutchShieldUsed = new HashSet<>();
    private final Map<Long, OffensiveCasts> offensiveCasts = new HashMap<>();
    private final Map<Long, Integer> burnStacks = new HashMap<>();
    private final Map<Long, Integer> vulnerableUntilRound = new HashMap<>();
    private final Map<Long, Integer> armorBrokenUntilRound = new HashMap<>();

    WuxingRealmBattle(BattleContext ctx) {
        this.ctx = ctx;
    }

    /** 开局校验通过后启用 V2；id 里混着的 V1 符印在这里不起作用。返回点亮的共鸣五行，没有为 0。 */
    int enableV2(Collection<Integer> activeIds) {
        v2 = true;
        boonMask = WuxingRealmRules.boonMask(activeIds);
        resonanceElement = WuxingRealmRules.activeResonanceElement(activeIds);
        return resonanceElement;
    }

    private boolean hasBoon(int boonId) {
        return v2 && (boonMask & boonBit(boonId)) != 0;
    }

    private boolean hasResonance(int element) {
        return v2 && resonanceElement == element;
    }

    // ---- 开局与回合边界 ----

    /** 本关怪物气血百分比：V2 看关卡与种类，V1 只看层数。 */
    int monsterHealthPct() {
        var tower = ctx.towerContext();
        return v2 ? WuxingRealmRules.monsterHealthPct(tower.getFloor(), tower.getNodeKind())
                : WuxingExpansionRules.towerMonsterHealthPct(tower.getFloor());
    }

    /** 本关怪物攻击百分比，口径同 {@link #monsterHealthPct}。 */
    int monsterAttackPct() {
        var tower = ctx.towerContext();
        return v2 ? WuxingRealmRules.monsterAttackPct(tower.getFloor(), tower.getNodeKind())
                : WuxingExpansionRules.towerMonsterAttackPct(tower.getFloor());
    }

    /** 开局护盾的加成百分点：643 坤元借力 +18，三土共鸣 +10。 */
    int openingShieldPct() {
        return (hasBoon(BOON_EARTH_SHIELD_STRIKE) ? 18 : 0) + (hasResonance(ELEMENT_EARTH) ? 10 : 0);
    }

    /** 每回合一次的奇策在回合初清零。 */
    void beginRound() {
        castThisRound.clear();
        struckThisRound.clear();
        petAssistedThisRound.clear();
    }

    /** 三木共鸣：己方每回合初回 6% 最大气血。 */
    int roundHealthRegenPct() {
        return hasResonance(ELEMENT_WOOD) ? 6 : 0;
    }

    /** 三木共鸣：敌方身上的灼伤层数、毒与灼烧在回合初额外结算一次，威力减半。 */
    void strikePeriodicAtRoundStart() {
        if (!hasResonance(ELEMENT_WOOD) || procDepth >= MAX_PROC_DEPTH) {
            return;
        }
        long sourceId = firstHeroId();
        procDepth++;
        for (BattleUnit enemy : ctx.units()) {
            if (enemy.teamIndex() != 1 || !enemy.isActive()) {
                continue;
            }
            int stacks = burnStacks.getOrDefault(enemy.actorId(), 0);
            long extra = stacks == 0 ? 0L : half(burnDamage(enemy, stacks));
            for (var entry : enemy.state().getBuffsList()) {
                BuffTable row = ctx.data().buff(entry.getBuffTableId()).orElse(null);
                if (row == null || (row.getBuffType() != BattleConstants.BUFF_TYPE_POISON
                        && row.getBuffType() != BattleConstants.BUFF_TYPE_BURN
                        && row.getBattleOp() != BattleEffect.PERIODIC)) {
                    continue;
                }
                long tick = entry.getSnapshotValue();
                if (tick == 0L && row.getIntervalEffectCount() > 0) {
                    tick = Unsigned.fromDoubleSaturating(Math.max(1.0, row.getIntervalEffect(0)));
                }
                if (tick != 0L) {
                    extra = addSaturated(extra, half(tick));
                }
            }
            dealTrueDamage(sourceId, enemy, minUnsigned(ROUND_END_BURN_CAP, extra), BATTLE_HIT_NORMAL);
        }
        procDepth--;
    }

    /** 633 离火燃魂：回合末给当前气血最高的敌人叠一层灼伤并立即烧一次。 */
    void burnHealthiestAtRoundEnd() {
        if (!hasBoon(BOON_FIRE_ROUND_END_BURN) || procDepth >= MAX_PROC_DEPTH) {
            return;
        }
        BattleUnit healthiest = null;
        for (BattleUnit unit : ctx.units()) {
            if (unit.teamIndex() != 1 || !unit.isActive()) {
                continue;
            }
            int byHealth = healthiest == null ? 1 : Long.compareUnsigned(unit.health(), healthiest.health());
            if (byHealth > 0 || (byHealth == 0
                    && Long.compareUnsigned(unit.actorId(), healthiest.actorId()) < 0)) {
                healthiest = unit;
            }
        }
        if (healthiest == null) {
            return;
        }
        int stacks = burnStacks.merge(healthiest.actorId(), 1, (held, added) -> Math.min(MAX_BURN_STACKS, held + added));
        long sourceId = firstHeroId();
        long dealt = dealTrueDamage(sourceId, healthiest, burnDamage(healthiest, stacks), BATTLE_HIT_NORMAL);
        spreadPeriodic(sourceId, healthiest, dealt);
    }

    private static long burnDamage(BattleUnit target, int stacks) {
        return minUnsigned(ROUND_END_BURN_CAP, percentAtLeastOne(target.maxHealth(), BURN_PCT_PER_STACK * stacks));
    }

    // ---- 法力与冷却 ----

    /** 三水共鸣：己方主动技能冷却少 1 回合，最低 1 回合；挂冷却时就减好，回合末照常每回合减 1。 */
    int cooldownRounds(BattleUnit actor, int rounds) {
        return Integer.compareUnsigned(rounds, 1) > 0 && actor.teamIndex() == 0 && hasResonance(ELEMENT_WATER)
                ? rounds - 1 : rounds;
    }

    /** 三水共鸣：己方法力「回复」多三成（回合初、受击、技能、药品、防御、赛季印）；返还耗蓝的不算。 */
    long manaRegen(BattleUnit receiver, long amount) {
        return receiver.teamIndex() == 0 && hasResonance(ELEMENT_WATER)
                ? percent(minUnsigned(amount, Long.divideUnsigned(-1L, 130L)), 130L) : amount;
    }

    /** 621 润脉免耗：己方每回合第一次放技能不耗蓝。 */
    boolean firstCastFree(BattleUnit actor) {
        return actor.teamIndex() == 0 && hasBoon(BOON_WATER_FREE_FIRST_CAST) && !castThisRound.contains(actor.actorId());
    }

    void markCast(BattleUnit actor) {
        castThisRound.add(actor.actorId());
    }

    // ---- 治疗、护盾与控制留下的标记 ----

    /** 612 生机反哺：己方得到治疗或护盾后，下一次攻击增伤。 */
    void markEmpowered(BattleUnit target) {
        if (target.teamIndex() == 0 && hasBoon(BOON_WOOD_HEAL_EMPOWER)) {
            empoweredActors.add(target.actorId());
        }
    }

    /** 622 寒渊延控：己方给敌方挂的硬控多持续 1 回合，没挂上就改挂易伤（{@link #markVulnerable}）。 */
    boolean extendsControl(BattleUnit caster, BattleUnit target) {
        return caster.teamIndex() == 0 && target.teamIndex() != 0 && hasBoon(BOON_WATER_EXTEND_CONTROL);
    }

    void markVulnerable(BattleUnit target) {
        vulnerableUntilRound.put(target.actorId(), ctx.roundIndex() + WEAKENED_EXTRA_ROUNDS);
    }

    // ---- 直伤加成 ----

    /** 暴击掷骰前的增伤百分点，与阵法、符印的百分点相加后只乘一次。 */
    int damageBonusPct(BattleUnit caster, BattleUnit target) {
        if (!v2) {
            return 0;
        }
        int pct = 0;
        if (caster.teamIndex() == 0) {
            if (hasBoon(BOON_METAL_FIRST_PIERCE) && !struckThisRound.contains(caster.actorId())) {
                pct += FIRST_PIERCE_DAMAGE_PCT;
            }
            if (empoweredActors.contains(caster.actorId())) {
                pct += EMPOWERED_DAMAGE_PCT;
            }
            pct += (int) furyPct(caster, FURY_MAX_DAMAGE_PCT);
        }
        if (stillWeakened(vulnerableUntilRound, target)) {
            pct += VULNERABLE_DAMAGE_PCT;
        }
        if (stillWeakened(armorBrokenUntilRound, target)) {
            pct += ARMOR_BROKEN_DAMAGE_PCT;
        }
        return pct;
    }

    /** 632 孤注焚天给的暴击率百分点。 */
    long critBonusPct(BattleUnit caster) {
        return caster.teamIndex() == 0 ? furyPct(caster, FURY_MAX_CRIT_PCT) : 0L;
    }

    private long furyPct(BattleUnit caster, long maxPct) {
        if (!hasBoon(BOON_FIRE_LOW_HP_FURY) || caster.maxHealth() == 0L) {
            return 0L;
        }
        long healthPct = Long.divideUnsigned(caster.health() * 100L, caster.maxHealth());
        return Long.compareUnsigned(healthPct, FURY_HEALTH_PCT) < 0
                ? (FURY_HEALTH_PCT - healthPct) * maxPct / FURY_HEALTH_PCT : 0L;
    }

    private boolean stillWeakened(Map<Long, Integer> untilRound, BattleUnit target) {
        Integer until = untilRound.get(target.actorId());
        return until != null && until >= ctx.roundIndex();
    }

    /** 643 坤元借力：身上护盾余量的 25% 附加成伤害，加在百分比增伤之后、受击减伤之前。 */
    long shieldStrikeBonus(BattleUnit caster) {
        if (caster.teamIndex() != 0 || !hasBoon(BOON_EARTH_SHIELD_STRIKE)) {
            return 0L;
        }
        long shield = ctx.shieldTotals(caster).remaining();
        return shield == 0L ? 0L : minUnsigned(SHIELD_ATTACK_BONUS_CAP, percentAtLeastOne(shield, 25L));
    }

    /** 641 镇岳倍反：己方弹回的伤害翻倍，被弹的一方破甲。返回伤害倍率。 */
    double reflectMultiplier(BattleUnit reflector, BattleUnit target) {
        if (reflector.teamIndex() != 0 || !hasBoon(BOON_EARTH_DOUBLE_REFLECT)) {
            return 1.0;
        }
        breakArmor(target);
        return 2.0;
    }

    private void breakArmor(BattleUnit target) {
        armorBrokenUntilRound.put(target.actorId(), ctx.roundIndex() + WEAKENED_EXTRA_ROUNDS);
    }

    // ---- 掉血与破盾之后 ----

    /** 身上护盾的上限合计，打之前减打之后就是这一下打碎的护盾上限；只有 V2 用得到，其余局恒为 0。 */
    long shieldCapacity(BattleUnit target) {
        return v2 ? ctx.shieldTotals(target).capacity() : 0L;
    }

    /** 642 绝境磐石：己方单位每战首次气血跌破 35% 得 25% 最大气血的护盾；直伤、持续伤害、付气血放招都算。 */
    void grantClutchShield(BattleUnit target) {
        if (target.teamIndex() != 0 || !target.isActive() || !hasBoon(BOON_EARTH_CLUTCH_SHIELD)
                || Long.compareUnsigned(target.health() * 100L, target.maxHealth() * 35L) >= 0
                || !clutchShieldUsed.add(target.actorId())) {
            return;
        }
        target.addTournamentEarthShield(percentAtLeastOne(target.maxHealth(), 25L));
        markEmpowered(target);
    }

    /** 631 焚盾爆炎：场上任意一面护盾被打碎，敌方全体受该护盾上限 30% 的真伤。 */
    void blastBrokenShield(BattleUnit attacker, BattleUnit target, long brokenCapacity) {
        if (brokenCapacity == 0L || !hasBoon(BOON_FIRE_SHIELD_BLAST)) {
            return;
        }
        long blast = minUnsigned(SHIELD_SHATTER_DAMAGE_CAP, percentAtLeastOne(brokenCapacity, 30L));
        long sourceId = attacker.teamIndex() == 0 ? attacker.actorId() : target.actorId();
        for (BattleUnit enemy : ctx.units()) {
            if (enemy.teamIndex() == 1) {
                dealTrueDamage(sourceId, enemy, blast, BATTLE_HIT_NORMAL);
            }
        }
    }

    /** 611 玄毒蔓延：敌人受到的持续伤害有一半溅给其余敌人。 */
    void spreadPeriodic(long sourceId, BattleUnit victim, long dealt) {
        if (dealt == 0L || victim.teamIndex() != 1 || !hasBoon(BOON_WOOD_DOT_SPREAD) || procDepth >= MAX_PROC_DEPTH) {
            return;
        }
        long spread = minUnsigned(ROUND_END_BURN_CAP, half(dealt));
        procDepth++;
        for (BattleUnit other : ctx.units()) {
            if (other != victim && other.teamIndex() == 1) {
                dealTrueDamage(sourceId, other, spread, BATTLE_HIT_NORMAL);
            }
        }
        procDepth--;
    }

    /**
     * 一段直接命中落地之后（反击、追击、反弹、镜像等派生伤害不算），依次：V1 403 暴击灼伤 → V1 302 受击回蓝 → 反震 → V2 派生段
     * 601 → 602 → 613 → 623 → 三火溅射 → 三金斩杀。
     *
     * @param dealt          实扣气血
     * @param absorbed       护盾接住的量，含首领灵障
     * @param brokenCapacity 这一下打碎的护盾上限合计
     */
    void afterDirectHit(BattleUnit attacker, BattleUnit target, long dealt, long absorbed, long brokenCapacity, Hit hit) {
        if (!ctx.hasTowerContext() || (dealt == 0L && absorbed == 0L)) {
            return;
        }
        boolean heroSide = attacker.teamIndex() == 0;
        if (heroSide && procDepth == 0) {
            struckThisRound.add(attacker.actorId());
            empoweredActors.remove(attacker.actorId());
        }
        var sigils = ctx.towerSigilTotals();
        if (dealt != 0L && heroSide && hit.critical && sigils.critBurnMaxHpPct > 0) {
            dealTrueDamage(attacker.actorId(), target, minUnsigned(WuxingExpansionRules.FIRE_CRIT_BURN_CAP_PER_HIT,
                    percentAtLeastOne(target.maxHealth(), sigils.critBurnMaxHpPct)), BATTLE_HIT_NORMAL);
        }
        if (dealt != 0L && target.teamIndex() == 0 && sigils.onHitManaRegenPct > 0) {
            target.restoreMana(manaRegen(target, percentAtLeastOne(target.maxMana(), sigils.onHitManaRegenPct)));
        }
        reflect(attacker, target, dealt, absorbed, sigils.reflectPct);
        if (!v2 || procDepth >= MAX_PROC_DEPTH) {
            return;
        }
        procDepth++;
        if (heroSide) {
            strikeAfterHeroHit(attacker, target, dealt, brokenCapacity, hit);
        }
        procDepth--;
    }

    /** V1 502 / 503 反震；三土共鸣时护盾接住的也算，641 再加 12 个百分点、翻倍并破甲。 */
    private void reflect(BattleUnit attacker, BattleUnit target, long dealt, long absorbed, int sigilReflectPct) {
        boolean doubled = hasBoon(BOON_EARTH_DOUBLE_REFLECT);
        long base = hasResonance(ELEMENT_EARTH) ? addSaturated(dealt, absorbed) : dealt;
        int pct = sigilReflectPct + (doubled ? 12 : 0);
        if (target.teamIndex() != 0 || !target.isActive() || attacker.teamIndex() == 0 || !attacker.isActive()
                || base == 0L || pct == 0) {
            return;
        }
        long reflected = percentAtLeastOne(base, pct);
        if (doubled) {
            reflected = addSaturated(reflected, reflected);
            breakArmor(attacker);
        }
        dealTrueDamage(target.actorId(), attacker, reflected, BATTLE_HIT_REFLECT);
    }

    private void strikeAfterHeroHit(BattleUnit attacker, BattleUnit target, long dealt, long brokenCapacity, Hit hit) {
        long attackerId = attacker.actorId();
        // 601 破盾返元：返还一半最大法力，再补一刀 60% 攻击。
        if (brokenCapacity != 0L && target.teamIndex() == 1 && attacker.isActive() && hasBoon(BOON_METAL_BREAK_REFUND)) {
            attacker.restoreMana(half(attacker.maxMana()));
            dealTrueDamage(attackerId, target, percentAtLeastOne(higherAttack(attacker), 60L), BATTLE_HIT_NORMAL);
        }
        // 602 绝锋连斩：单体暴击溅到另一个敌人。
        if (dealt != 0L && hit.critical && !hit.isMultiTargetSkill && hasBoon(BOON_METAL_CRIT_SPLASH)) {
            splash(attackerId, target, percentAtLeastOne(dealt, 40L));
        }
        // 613 灵宠协战：主角普攻或单体技能后，自己的宝宝追一刀，每回合一次。
        if (attacker.isPlayer() && !hit.isMultiTargetSkill && hasBoon(BOON_WOOD_PET_FOLLOW_UP)
                && !petAssistedThisRound.contains(attackerId)) {
            BattleUnit pet = activePetOf(attackerId);
            BattleUnit victim = target.isActive() ? target : firstOtherEnemy(target);
            if (pet != null && victim != null) {
                petAssistedThisRound.add(attackerId);
                dealTrueDamage(pet.actorId(), victim, percentAtLeastOne(higherAttack(pet), 70L), BATTLE_HIT_NORMAL);
            }
        }
        // 623 镜花水月：主角每第 3 次用技能出手，这一次的每段命中都再打 55%。
        if (dealt != 0L && attacker.isPlayer() && hit.skill != 0 && hasBoon(BOON_WATER_SKILL_ECHO)
                && countCast(attackerId) % 3 == 0) {
            dealTrueDamage(attackerId, target, percentAtLeastOne(dealt, 55L), BATTLE_HIT_NORMAL);
        }
        if (dealt != 0L && hasResonance(ELEMENT_FIRE)) {
            splash(attackerId, target, percentAtLeastOne(dealt, 15L));
        }
        // 三金共鸣：打到斩杀线（首领 12%，其余 20%）以下直接斩杀。
        if (target.teamIndex() == 1 && hasResonance(ELEMENT_METAL) && Long.compareUnsigned(
                target.health() * 100L, target.maxHealth() * (target.isBoss() ? 12L : 20L)) <= 0) {
            dealTrueDamage(attackerId, target, target.health(), BATTLE_HIT_NORMAL);
        }
    }

    private int countCast(long playerId) {
        int round = ctx.roundIndex();
        int groupId = ctx.events().groupId();
        OffensiveCasts last = offensiveCasts.get(playerId);
        if (last == null || last.round() != round || last.groupId() != groupId) {
            last = new OffensiveCasts(last == null ? 1 : last.count() + 1, round, groupId);
            offensiveCasts.put(playerId, last);
        }
        return last.count();
    }

    // ---- 公用 ----

    /** 派生的真伤：直接扣血，不过护盾与减伤，也不再触发别的奇策；返回实扣，没扣到就不出事件。 */
    private long dealTrueDamage(long sourceId, BattleUnit target, long damage, eBattleHitKind kind) {
        long dealt = target.isActive() ? minUnsigned(target.health(), damage) : 0L;
        if (dealt == 0L) {
            return 0L;
        }
        target.setHealth(target.health() - dealt);
        ctx.events().append(eBattleEventType.BATTLE_EVENT_DAMAGE, sourceId, target.actorId())
                .setValue(dealt)
                .setHitKind(kind)
                .setTargetHealthAfter(target.health())
                .setTargetManaAfter(target.mana());
        if (target.health() == 0L) {
            ctx.handleDeath(target, sourceId);
        }
        return dealt;
    }

    private void splash(long sourceId, BattleUnit target, long damage) {
        BattleUnit other = firstOtherEnemy(target);
        if (other != null) {
            dealTrueDamage(sourceId, other, damage, BATTLE_HIT_NORMAL);
        }
    }

    private BattleUnit firstOtherEnemy(BattleUnit target) {
        for (BattleUnit unit : ctx.units()) {
            if (unit != target && unit.teamIndex() == 1 && unit.isActive()) {
                return unit;
            }
        }
        return null;
    }

    private BattleUnit activePetOf(long playerId) {
        for (BattleUnit unit : ctx.units()) {
            if (unit.isPet() && unit.ownerPlayerId() == playerId && unit.isActive()) {
                return unit;
            }
        }
        return null;
    }

    /** 不属于哪一次出手的伤害（回合初、回合末）记在玩家方第一个人物头上。 */
    private long firstHeroId() {
        for (BattleUnit unit : ctx.units()) {
            if (unit.teamIndex() == 0 && unit.isPlayer()) {
                return unit.actorId();
            }
        }
        return 0L;
    }

    private long higherAttack(BattleUnit unit) {
        long physical = ctx.effectivePhysicalAttack(unit);
        long magic = ctx.effectiveMagicAttack(unit);
        return Long.compareUnsigned(physical, magic) >= 0 ? physical : magic;
    }

    private static long percent(long value, long pct) {
        return Long.divideUnsigned(value * pct, 100L);
    }

    private static long percentAtLeastOne(long value, long pct) {
        long part = percent(value, pct);
        return part == 0L ? 1L : part;
    }

    private static long half(long value) {
        long part = Long.divideUnsigned(value, 2L);
        return part == 0L ? 1L : part;
    }
}
