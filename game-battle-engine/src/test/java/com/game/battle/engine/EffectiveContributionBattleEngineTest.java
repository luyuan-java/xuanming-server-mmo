package com.game.battle.engine;

import static com.game.battle.engine.SeasonBattleFixture.*;
import static com.game.battle.engine.TestBattles.action;
import static com.game.proto.TournamentLeylineElement.TOURNAMENT_LEYLINE_EARTH;
import static com.game.proto.TournamentLeylineElement.TOURNAMENT_LEYLINE_UNSPECIFIED;
import static com.game.proto.eBattleActionType.BATTLE_ACTION_ATTACK;
import static com.game.proto.eBattleActionType.BATTLE_ACTION_DEFEND;
import static com.game.proto.eBattleEventType.BATTLE_EVENT_DAMAGE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.game.common.combat.CombatDamageRules;
import com.game.proto.BattleAction;
import com.game.proto.BattleEventItem;
import com.game.proto.CreateBattleRequest;
import com.game.proto.TournamentBattleContext;
import com.game.proto.TournamentLeylineElement;
import com.game.proto.TrialBattleContext;
import com.game.proto.TurnResultS2C;
import com.game.proto.eBattleOutcome;
import com.game.table.BuffTable;
import com.game.table.SkillTable;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 有效贡献怎么记（PVP 负平局的保底奖励按它判），以及普攻、旧式技能、职业技能与配置化技能共用的同一条落血路径。
 * 逐条移植 C++ {@code season_battle_test.cpp}。
 */
class EffectiveContributionBattleEngineTest {

    private static final int SEAL = 8953;
    private static final int SHIELD = 8955;
    private static final int CARRIER = 8956;

    private static final int SLOW = 8971;
    private static final int STUN = 8972;
    private static final int BURN = 8973;
    private static final int REGEN = 8974;
    /** {@code eBuffType} 移速类：挂上去不改任何战斗数值。 */
    private static final int BUFF_TYPE_MOVEMENT_SPEED_BOOST = 13;

    /** 0 表示普攻；另两个是旧式技能与职业技能。 */
    private static final int PLAIN_STRIKE = 8981;
    private static final int CLASS_STRIKE = 8982;
    private static final int CLASS_ID = 2;
    /** 战意渐盛起算回合 = 20 回合上限 - 7。 */
    private static final int FIRST_ESCALATION_ROUND = 13;

    // ---- 有效贡献 ----

    @Test
    void 控制命中才算贡献_护盾真正挡下伤害才算() {
        MemoryBattleData data = new MemoryBattleData();
        addSealSkill(data, SEAL, 0.6);
        addLastingSkill(data, SHIELD, BattleEffect.SHIELD, 2).setFlatValue(100_000);
        CreateBattleRequest.Builder request = duel();
        learn(player(request, HERO), SEAL, SHIELD);

        boolean sawLanded = false;
        boolean sawResisted = false;
        for (int seed = 1; seed <= 20; seed++) {
            TurnBattleEngine sealed = TestBattles.start(request.setSeed(seed), data);
            boolean hit = landed(heroRound(sealed, cast(ENEMY, SEAL)), ENEMY, SEAL * 10);
            sawLanded |= hit;
            sawResisted |= !hit;
            assertThat(contributed(sealed)).as("种子 %s", seed).isEqualTo(hit);
        }
        assertThat(sawLanded).isTrue();
        assertThat(sawResisted).isTrue();

        TurnBattleEngine shielded = TestBattles.start(request, data);
        heroRound(shielded, cast(HERO, SHIELD));
        assertThat(contributed(shielded)).as("护盾光挂着不算").isFalse();
        shielded.submitAction(HERO, action(BATTLE_ACTION_DEFEND));
        shielded.submitAction(ENEMY, action(BATTLE_ACTION_ATTACK, HERO));
        shielded.resolveCurrentRound();
        assertThat(contributed(shielded)).isTrue();
    }

    @Test
    void 旧式状态只有真正起效才算贡献() {
        MemoryBattleData data = new MemoryBattleData();
        addLegacySkill(data, SLOW, BUFF_TYPE_MOVEMENT_SPEED_BOOST);
        addLegacySkill(data, STUN, BattleConstants.BUFF_TYPE_STUN);
        BuffTable.Builder burn = addLegacySkill(data, BURN, BattleConstants.BUFF_TYPE_BURN);
        addLegacySkill(data, REGEN, BattleConstants.BUFF_TYPE_HEALTH_REGENERATION);
        CreateBattleRequest.Builder request = duel();
        player(request, HERO).addAllSkillTableIds(List.of(SLOW, STUN, BURN, REGEN)).getBaseAttributesBuilder().setHealth(5000);

        assertThat(contributesWith(request, data, SLOW, ENEMY)).isFalse();
        assertThat(contributesWith(request, data, STUN, ENEMY)).isTrue();

        assertThat(contributesWith(request, data, BURN, ENEMY)).as("还没配每跳伤害").isFalse();
        burn.addIntervalEffect(10);
        assertThat(contributesWith(request, data, BURN, ENEMY)).isTrue();

        assertThat(contributesWith(request, data, REGEN, HERO)).as("还没配每跳恢复").isFalse();
        data.setBuffRegen(REGEN, 25);
        assertThat(contributesWith(request, data, REGEN, HERO)).isTrue();

        request.setMatchMode(BattleConstants.MATCH_MODE_SEASON_TOURNAMENT).setTournamentContext(tournament(TOURNAMENT_LEYLINE_EARTH));
        assertThat(contributesWith(request, data, BURN, ENEMY)).as("跳出来的伤害全被开局护盾接住").isTrue();
    }

    private static boolean contributed(TurnBattleEngine engine) {
        return engine.buildSettlement(HERO).getEffectiveCombatContribution();
    }

    private static boolean contributesWith(CreateBattleRequest.Builder request, MemoryBattleData data, int skillId, long targetId) {
        TurnBattleEngine engine = TestBattles.start(request, data);
        assertThat(landed(heroRound(engine, cast(targetId, skillId)), targetId, skillId)).as("技能 %s 挂上了状态", skillId).isTrue();
        return contributed(engine);
    }

    /** 旧式技能（battle_model 0）：没有伤害，唯一效果是一条同号的旧式状态，持续 2 回合、每回合跳一次。 */
    private static BuffTable.Builder addLegacySkill(MemoryBattleData data, int skillId, int buffType) {
        data.addSkill(skillId).addSkillType(BattleConstants.SKILL_TYPE_BIT_GENERAL).addTargetingMode(1).addEffect(skillId);
        return data.addBuff(skillId).setBuffType(buffType).setDuration(12).setInterval(6);
    }

    // ---- 誓约「禁控硬破」----

    /** 子效果或被动带出的控制不经过选技能，施加时也要拦下；带出它的那条效果本身照常挂上。 */
    @Test
    void 禁控誓约连子效果带出的控制也拦下() {
        MemoryBattleData data = trialData(101, BattleConstants.BOSS_TRIAL_KIND_BREAK_REJUV, 1, 12, 500_000);
        addSealSkill(data, SEAL, 0.8);
        addLastingSkill(data, CARRIER, BattleEffect.MODIFIER, 1).addSubBuff(SEAL * 10);
        assertThat(landedSeals(data, TrialJournalRules.VOW_NONE)).isPositive();
        assertThat(landedSeals(data, TrialJournalRules.VOW_BAN_CONTROL)).isZero();
    }

    private static int landedSeals(MemoryBattleData data, int vowMask) {
        int count = 0;
        for (int seed = 1; seed <= 10; seed++) {
            CreateBattleRequest.Builder request = trial(6813, 101, 2000).setSeed(seed).setTrialContext(
                    TrialBattleContext.newBuilder().setJournalEntryId(401).setTrialRuleVersion(1).setChallengeVowMask(vowMask));
            learn(request.getPlayersBuilder(0), CARRIER);
            TurnBattleEngine engine = TestBattles.start(request, data);
            long bossId = boss(engine.buildStateSnapshot()).getActorId();
            engine.submitAction(TRIAL_HERO, cast(bossId, CARRIER));
            TurnResultS2C turn = engine.resolveCurrentRound();
            assertThat(landed(turn, bossId, CARRIER * 10)).isTrue();
            count += landed(turn, bossId, SEAL * 10) ? 1 : 0;
        }
        return count;
    }

    // ---- 共用的落血路径 ----

    @ParameterizedTest
    @ValueSource(ints = {0, PLAIN_STRIKE, CLASS_STRIKE})
    void 普攻和旧式技能先打开局护盾再扣气血(int skillId) {
        MemoryBattleData data = strikeData();
        BattleEventItem open = strikeOnce(tournamentDuel(TOURNAMENT_LEYLINE_UNSPECIFIED, 10_000, data), skillId);
        assertThat(open.getValue()).isBetween(55L, 799L);
        assertThat(open.getAbsorbed()).isZero();

        // 土厚灵脉给 8% 最大气血的开局护盾（800），整下接住；灵脉本身还让伤害 -5%。
        TurnBattleEngine shielded = tournamentDuel(TOURNAMENT_LEYLINE_EARTH, 10_000, data);
        BattleEventItem blocked = strikeOnce(shielded, skillId);
        assertThat(blocked.getValue()).isZero();
        assertThat((double) blocked.getAbsorbed() / open.getValue()).isCloseTo(0.95, within(0.01));
        assertThat(contributed(shielded)).as("打在护盾上也算贡献").isTrue();

        // 50 点气血加 4 点护盾挡不住这一下；先按气血截到 50 再吸盾的话，会剩 4 点气血活下来。
        TurnBattleEngine fatal = tournamentDuel(TOURNAMENT_LEYLINE_EARTH, 50, data);
        strikeOnce(fatal, skillId);
        assertThat(fatal.outcome()).isEqualTo(eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, PLAIN_STRIKE, CLASS_STRIKE})
    void 战意渐盛对普攻和旧式技能一样加成(int skillId) {
        long before = damageInRound(skillId, FIRST_ESCALATION_ROUND - 1);
        assertThat(before).isPositive();
        assertThat((double) damageInRound(skillId, FIRST_ESCALATION_ROUND) / before).isCloseTo(1.10, within(0.01));
    }

    private static long damageInRound(int skillId, int strikeRound) {
        TurnBattleEngine engine = tournamentDuel(TOURNAMENT_LEYLINE_UNSPECIFIED, 10_000, strikeData());
        assertThat(engine.escalationStartRound()).isEqualTo(FIRST_ESCALATION_ROUND);
        for (int round = 1; round < strikeRound; round++) {
            heroRound(engine, action(BATTLE_ACTION_DEFEND));
        }
        return strikeOnce(engine, skillId).getValue();
    }

    /** HERO 用这一招打 ENEMY 一下，返回唯一的那条伤害事件。 */
    private static BattleEventItem strikeOnce(TurnBattleEngine engine, int skillId) {
        BattleAction strike = skillId == 0 ? action(BATTLE_ACTION_ATTACK, ENEMY) : cast(ENEMY, skillId);
        TurnResultS2C turn = heroRound(engine, strike);
        assertThat(TestBattles.countEvents(turn, BATTLE_EVENT_DAMAGE)).isEqualTo(1);
        BattleEventItem hit = TestBattles.firstEvent(turn, BATTLE_EVENT_DAMAGE);
        assertThat(hit.getTargetId()).isEqualTo(ENEMY);
        assertThat(hit.getSkillTableId()).isEqualTo(skillId);
        return hit;
    }

    /** 双方都没有配置化状态、装备和宝宝培养的锦标赛单挑，HERO 会一个旧式技能、一个职业技能。 */
    private static TurnBattleEngine tournamentDuel(TournamentLeylineElement leyline, long enemyHealth, MemoryBattleData data) {
        CreateBattleRequest.Builder request = duel().setBattleConfigId(5)
                .setMatchMode(BattleConstants.MATCH_MODE_SEASON_TOURNAMENT).setTournamentContext(tournament(leyline));
        learn(player(request, HERO).setClassId(CLASS_ID), PLAIN_STRIKE, CLASS_STRIKE);
        player(request, ENEMY).setMaxHealth(enemyHealth).getBaseAttributesBuilder().setHealth(enemyHealth);
        return TestBattles.start(request, data);
    }

    private static TournamentBattleContext.Builder tournament(TournamentLeylineElement leyline) {
        return TournamentBattleContext.newBuilder().setMatchId(88001).setLeylineElement(leyline);
    }

    private static MemoryBattleData strikeData() {
        MemoryBattleData data = new MemoryBattleData();
        addStrike(data, PLAIN_STRIKE).addTargetingMode(1);
        addStrike(data, CLASS_STRIKE).setClassId(CLASS_ID).setTargetTeam(1).setMaxTargets(1).setUnlockLevel(1).setMaxRank(10);
        data.addDungeon(5).setRoundLimit(20);
        return data;
    }

    /** 旧式单体物理技（battle_model 0），基础伤害 500。 */
    private static SkillTable.Builder addStrike(MemoryBattleData data, int skillId) {
        data.setSkillDamage(skillId, 500);
        return data.addSkill(skillId).addSkillType(BattleConstants.SKILL_TYPE_BIT_GENERAL)
                .setDamageType(CombatDamageRules.PHYSICAL_DAMAGE).setAttackMultiplier(1);
    }
}
