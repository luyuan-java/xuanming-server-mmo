package com.game.battle.engine;

import static com.game.battle.engine.TestBattles.action;
import static com.game.proto.eBattleActionType.BATTLE_ACTION_DEFEND;
import static com.game.proto.eBattleActionType.BATTLE_ACTION_SKILL;
import static com.game.proto.eBattleEventType.BATTLE_EVENT_BUFF_ADD;
import static com.game.proto.eBattleEventType.BATTLE_EVENT_DAMAGE;
import static com.game.proto.eBattleEventType.BATTLE_EVENT_RESIST;

import com.game.common.combat.CombatDamageRules;
import com.game.proto.BattleAction;
import com.game.proto.BattleActorState;
import com.game.proto.BattleEventItem;
import com.game.proto.BattlePetSnapshot;
import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.BattleStateS2C;
import com.game.proto.CreateBattleRequest;
import com.game.proto.TurnResultS2C;
import com.game.proto.eBattleEventType;
import com.game.table.BuffTable;
import com.game.table.SkillTable;
import java.util.List;

/**
 * C++ {@code season_battle_test.cpp} 的公共夹具：30 级一对一对人局、单人首领试炼，以及只带一条效果的配置化技能
 * （效果编号恒为技能编号 × 10）。
 */
final class SeasonBattleFixture {

    static final long HERO = 101;
    static final long ENEMY = 201;
    static final long TRIAL_HERO = 30001;

    private SeasonBattleFixture() {
    }

    // ---- 开局请求 ----

    /** C++ {@code SeasonBattleTest::SetUp}：双方属性相同，HERO 先手，都没有技能。 */
    static CreateBattleRequest.Builder duel() {
        CreateBattleRequest.Builder request = TestBattles.request(91001, 3, 7);
        addDuelist(request, HERO, 0, 300);
        addDuelist(request, ENEMY, 1, 200);
        return request;
    }

    static BattlePlayerSnapshot.Builder addDuelist(CreateBattleRequest.Builder request, long playerId, int team, long speed) {
        BattlePlayerSnapshot.Builder player = request.addPlayersBuilder().setPlayerId(playerId).setTeamIndex(team).setLevel(30)
                .setMaxHealth(10_000).setMaxMana(10_000).setPhysicalAttack(1000).setMagicAttack(1000).setDefense(100);
        player.getBaseAttributesBuilder().setHealth(10_000).setMana(10_000).setSpeed(speed);
        return player;
    }

    static BattlePlayerSnapshot.Builder player(CreateBattleRequest.Builder request, long playerId) {
        return request.getPlayersBuilderList().stream().filter(p -> p.getPlayerId() == playerId).findFirst().orElseThrow();
    }

    /** C++ {@code AddTestPet}。 */
    static BattlePetSnapshot.Builder addPet(BattlePlayerSnapshot.Builder owner, long petId, long speed) {
        BattlePetSnapshot.Builder pet = owner.addPetsBuilder().setPetId(petId).setOwnerPlayerId(owner.getPlayerId())
                .setLevel(30).setMaxHealth(5000);
        pet.getBaseAttributesBuilder().setHealth(5000).setSpeed(speed);
        return pet;
    }

    /** C++ {@code SetupBossTrialData}：首领 101（6000 / 300）带护卫 102（3000 / 120），首领比玩家快。 */
    static MemoryBattleData trialData(int dungeonId, int trialKind, int difficulty, int roundLimit, long bossHealth) {
        MemoryBattleData data = new MemoryBattleData();
        data.addDungeon(dungeonId).setBossTrialKind(trialKind).setDifficulty(difficulty).setRoundLimit(roundLimit);
        data.setDungeonMonsters(dungeonId, 101, 102);
        data.setDungeonMonstersPerPlayer(dungeonId, 2);
        data.addMonster(101).setIsBoss(1).setHealth(bossHealth).setStrength(300).setArmor(100).setSpeed(900);
        data.addMonster(102).setHealth(3000).setStrength(120).setArmor(80).setSpeed(600);
        return data;
    }

    /** C++ {@code MakeBossTrialRequest} 的单人局。 */
    static CreateBattleRequest.Builder trial(long battleId, int dungeonId, long speed) {
        CreateBattleRequest.Builder request =
                TestBattles.request(battleId, BattleConstants.MATCH_MODE_PVE_SOLO, 20261124L + battleId).setBattleConfigId(dungeonId);
        BattlePlayerSnapshot.Builder hero = request.addPlayersBuilder().setPlayerId(TRIAL_HERO).setLevel(60)
                .setMaxHealth(20_000).setMaxMana(5000).setPhysicalAttack(500).setMagicAttack(500).setDefense(200);
        hero.getBaseAttributesBuilder().setHealth(20_000).setMana(5000).setSpeed(speed);
        return request;
    }

    // ---- 配置化技能 ----

    static void learn(BattlePlayerSnapshot.Builder player, int... skillIds) {
        for (int skillId : skillIds) {
            player.addSkillTableIds(skillId).putSkillRanks(skillId, 1);
        }
    }

    /** 清掉旧行重建：同一个用例换参数重跑时，重复字段不会越加越多。 */
    static SkillTable.Builder configuredSkill(MemoryBattleData data, int skillId, int targetTeam, int maxTargets) {
        data.addSkill(skillId).clear();
        return data.addSkill(skillId).setBattleModel(1).setCasterMask(1).setAbilityKind(1).setUnlockLevel(1).setMaxRank(10)
                .setTargetTeam(targetTeam).setMaxTargets(maxTargets).setPetMaxTargets(1)
                .addSkillType(BattleConstants.SKILL_TYPE_BIT_GENERAL).setManaPercent(0.01).addEffect(skillId * 10);
    }

    static BuffTable.Builder effect(MemoryBattleData data, int skillId, int battleOp) {
        data.addBuff(skillId * 10).clear();
        return data.addBuff(skillId * 10).setBattleOp(battleOp);
    }

    /** 群体行动控制：最多 5 个目标、冰冻 1 回合。 */
    static void addGroupFreezeSkill(MemoryBattleData data, int skillId, double chance) {
        configuredSkill(data, skillId, 1, 5);
        effect(data, skillId, BattleEffect.CONTROL).setStateKind(BattleEffect.FREEZE).setApplicationChance(chance).setDurationRounds(1);
    }

    /** 单体封灵 2 回合，带 Control 标签。 */
    static void addSealSkill(MemoryBattleData data, int skillId, double chance) {
        configuredSkill(data, skillId, 1, 1);
        effect(data, skillId, BattleEffect.CONTROL).setStateKind(BattleEffect.SEAL_ACTIVE).setApplicationChance(chance)
                .setDurationRounds(2).putTag("Control", true);
    }

    /** 单体物理伤害技，固定伤害 2000。 */
    static SkillTable.Builder addDamageSkill(MemoryBattleData data, int skillId) {
        effect(data, skillId, BattleEffect.DAMAGE);
        data.setSkillDamage(skillId, 2000);
        return configuredSkill(data, skillId, 1, 1).setDamageType(CombatDamageRules.PHYSICAL_DAMAGE);
    }

    /** 单体技能，唯一效果持续 5 回合；返回这条效果供用例补字段。 */
    static BuffTable.Builder addLastingSkill(MemoryBattleData data, int skillId, int battleOp, int targetTeam) {
        configuredSkill(data, skillId, targetTeam, 1);
        return effect(data, skillId, battleOp).setDurationRounds(5).setEffectPriority(20);
    }

    // ---- 行动与取数 ----

    static BattleAction cast(long targetId, int skillId) {
        return action(BATTLE_ACTION_SKILL, targetId, skillId);
    }

    /** HERO 出这一手、ENEMY 防御，结算一回合。 */
    static TurnResultS2C heroRound(TurnBattleEngine engine, BattleAction heroAction) {
        engine.submitAction(HERO, heroAction);
        engine.submitAction(ENEMY, action(BATTLE_ACTION_DEFEND));
        return engine.resolveCurrentRound();
    }

    static BattleActorState boss(BattleStateS2C state) {
        return monster(state, true);
    }

    static BattleActorState monster(BattleStateS2C state, boolean isBoss) {
        return state.getActorsList().stream()
                .filter(actor -> actor.getMonsterTableId() != 0 && actor.getIsBoss() == isBoss).findFirst().orElseThrow();
    }

    /** 落地出 BUFF_ADD、没落地出 RESIST：两者都算这个目标被判定过一次。 */
    static List<Long> rolledTargets(TurnResultS2C turn, long casterId, int skillId) {
        return turn.getEventsList().stream()
                .filter(e -> (e.getEventType() == BATTLE_EVENT_BUFF_ADD || e.getEventType() == BATTLE_EVENT_RESIST)
                        && e.getSourceId() == casterId && e.getBuffTableId() == skillId * 10)
                .map(BattleEventItem::getTargetId).distinct().toList();
    }

    /** 这个技能的效果有没有挂到目标身上。 */
    static boolean landed(TurnResultS2C turn, long targetId, int buffId) {
        return turn.getEventsList().stream().anyMatch(e -> e.getEventType() == BATTLE_EVENT_BUFF_ADD
                && e.getTargetId() == targetId && e.getBuffTableId() == buffId);
    }

    static long sum(TurnResultS2C turn, eBattleEventType type, long sourceId, long targetId) {
        return turn.getEventsList().stream()
                .filter(e -> e.getEventType() == type && e.getSourceId() == sourceId && e.getTargetId() == targetId)
                .mapToLong(BattleEventItem::getValue).sum();
    }

    /** 这个技能（0 = 普攻）打在目标身上的第一段伤害，没有为 0。 */
    static long skillDamage(TurnResultS2C turn, long targetId, int skillId) {
        return turn.getEventsList().stream()
                .filter(e -> e.getEventType() == BATTLE_EVENT_DAMAGE && e.getTargetId() == targetId && e.getSkillTableId() == skillId)
                .mapToLong(BattleEventItem::getValue).findFirst().orElse(0L);
    }
}
