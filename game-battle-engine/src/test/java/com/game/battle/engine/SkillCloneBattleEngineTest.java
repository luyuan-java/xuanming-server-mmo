package com.game.battle.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.proto.BaseAttributesComp;
import com.game.proto.BattleAction;
import com.game.proto.BattlePetSnapshot;
import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.BattlePrepState;
import com.game.proto.BattleStateS2C;
import com.game.proto.CreateBattleRequest;
import com.game.proto.CustomDuelRules;
import com.game.proto.RankedMatchContext;
import com.game.proto.SkillCloneRuleKind;
import com.game.proto.eBattleActionType;
import com.game.proto.match.MatchMode;
import com.game.table.ConfigTables;
import com.game.table.SkillTable;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** 万法同源 · 技能克隆（镜像百法 / 暗弈共池 / 万法归一）Java 引擎权威闭环测试。 */
final class SkillCloneBattleEngineTest {

    private static ConfigTables tables;
    private static TableBattleData data;

    @BeforeAll
    static void loadTables() {
        tables = ConfigTables.load(Path.of("../config-data/tables"));
        data = new TableBattleData(tables, TestTables.rewardConfig());
    }

    private static BattlePlayerSnapshot makeClonePlayer(long playerId, int team, long patk, long matk,
                                                        int formationId, boolean captain) {
        return BattlePlayerSnapshot.newBuilder()
                .setPlayerId(playerId)
                .setTeamIndex(team)
                .setPlayerName("P" + playerId)
                .setLevel(40)
                .setFormationId(formationId)
                .setIsTeamCaptain(captain)
                .setMaxHealth(5000)
                .setMaxMana(1500)
                .setPhysicalAttack(patk)
                .setMagicAttack(matk)
                .setDefense(120)
                .setBaseAttributes(BaseAttributesComp.newBuilder().setHealth(5000).setMana(1500).setSpeed(200))
                .addSkillTableIds(10002)
                .putSkillRanks(10002, 1)
                .build();
    }

    @Test
    void globalSetMirrorsDualAttackVotesTop4AndAppendsBaselineManaSkill() {
        List<Integer> generalPool = data.cloneEligibleSkillIds(0, BattleConstants.CLONE_POOL_MASK_GENERAL);
        assertThat(generalPool.size()).isGreaterThanOrEqualTo(50);
        assertThat(generalPool).doesNotContain(BattleConstants.SKILL_CLONE_BASE_MANA_RESTORE_SKILL_ID, 10041);
        assertThat(generalPool).as("配表误把限次、耗血或灵宠专属的技能标进池也不收").allSatisfy(id -> {
            SkillTable row = tables.skill().find(id).orElseThrow();
            assertThat(row.getCasterMask() & 1).isEqualTo(1);
            assertThat(row.getMaxBattleUses()).isZero();
            assertThat(row.getHealthCostMode()).isZero();
        });

        int s1 = generalPool.get(0);
        int s2 = generalPool.get(1);
        int s3 = generalPool.get(2);
        int s4 = generalPool.get(3);
        int s5 = generalPool.get(4);

        CreateBattleRequest req = CreateBattleRequest.newBuilder()
                .setBattleId(88101L)
                .setBattleConfigId(116)
                .setMatchMode(MatchMode.MATCH_MODE_SKILL_CLONE_VALUE)
                .setSeed(20261207L)
                .setRankedContext(RankedMatchContext.newBuilder()
                        .setUseFreePreset(true)
                        .setSeasonId(0)
                        .setSkillCloneRule(SkillCloneRuleKind.SKILL_CLONE_GLOBAL_SET))
                .addPlayers(makeClonePlayer(7001L, 0, 500, 180, 1, true))
                .addPlayers(makeClonePlayer(7002L, 1, 200, 500, 2, true))
                .build();

        BattleStart started = TurnBattleEngine.start(req, data);
        assertThat(started).isInstanceOf(BattleStart.Started.class);
        TurnBattleEngine engine = ((BattleStart.Started) started).engine();
        assertThat(engine.isInPrepPhase()).isTrue();
        assertThat(engine.prepDurationSeconds()).isEqualTo(25);

        // 双攻镜像对齐 + 清零阵法差异
        BattleStateS2C pre = engine.buildStateSnapshot();
        assertThat(pre.getTeamAFormationId()).isZero();
        assertThat(pre.getTeamBFormationId()).isZero();
        for (var actor : pre.getActorsList()) {
            assertThat(actor.getPhysicalAttack()).isEqualTo(500L);
            assertThat(actor.getMagicAttack()).isEqualTo(500L);
        }

        // 双方投票：s1/s2/s3/s4 各得 2 票胜出，s5 仅 0 票落选
        var r1 = engine.updateBattlePrep(7001L, 0, 0L, true, false, List.of(), false, 0,
                true, List.of(s1, s2, s3, s4));
        assertThat(r1.errorTip()).isEqualTo(ActionChecks.SUCCESS);
        assertThat(r1.prepState().getCloneCandidateSkillIdsList()).contains(s1, s5);
        assertThat(r1.prepState().getTeamStatesCount()).isEqualTo(1); // 敌方严格盲选隐藏

        var r2 = engine.updateBattlePrep(7002L, 0, 0L, true, false, List.of(), false, 0,
                true, List.of(s4, s3, s2, s1));
        assertThat(r2.errorTip()).isEqualTo(ActionChecks.SUCCESS);
        assertThat(engine.allPrepPlayersReady()).isTrue();
        assertThat(engine.finalizePrepPhase()).isTrue();

        BattleStateS2C after = engine.buildStateSnapshot();
        assertThat(after.getSkillCloneRule()).isEqualTo(SkillCloneRuleKind.SKILL_CLONE_GLOBAL_SET);
        assertThat(after.getClonedSkillIdsList()).contains(s1, s2, s3, s4);
        assertThat(after.getClonedSkillIdsList()).doesNotContain(s5);
        for (var actor : after.getActorsList()) {
            assertThat(actor.getSkillTableIdsList()).contains(s1, s2, s3, s4, BattleConstants.SKILL_CLONE_BASE_MANA_RESTORE_SKILL_ID);
        }
        assertThat(engine.replayActorBuilds()).hasSize(2).allSatisfy(build -> {
            assertThat(build.getFormationId()).as("克隆局清空阵法，战报不能还写入场时的").isZero();
            assertThat(build.getSkillTableIdsList()).contains(s1, s2, s3, s4);
            assertThat(build.getUsedFreePreset()).isTrue();
        });
    }

    @Test
    void teamSplitHidesEnemyVotesAndMergesDeduplicatedSharedPool() {
        List<Integer> generalPool = data.cloneEligibleSkillIds(0, BattleConstants.CLONE_POOL_MASK_GENERAL);
        int a1 = generalPool.get(0);
        int a2 = generalPool.get(1);
        int b1 = generalPool.get(1);
        int b2 = generalPool.get(2);

        CreateBattleRequest req = CreateBattleRequest.newBuilder()
                .setBattleId(88102L)
                .setBattleConfigId(117)
                .setMatchMode(MatchMode.MATCH_MODE_SKILL_CLONE_VALUE)
                .setSeed(20261208L)
                .setRankedContext(RankedMatchContext.newBuilder()
                        .setUseFreePreset(true)
                        .setSeasonId(0)
                        .setSkillCloneRule(SkillCloneRuleKind.SKILL_CLONE_TEAM_SPLIT))
                .addPlayers(makeClonePlayer(7101L, 0, 420, 420, 0, true))
                .addPlayers(makeClonePlayer(7102L, 1, 420, 420, 0, true))
                .build();

        TurnBattleEngine engine = ((BattleStart.Started) TurnBattleEngine.start(req, data)).engine();
        engine.updateBattlePrep(7101L, 0, 0L, false, false, List.of(), false, 0, true, List.of(a1, a2));
        BattlePrepState prepB = engine.prepStateForViewer(7102L, 0L);
        assertThat(prepB.getTeamStatesList()).hasSize(1);
        assertThat(prepB.getTeamStates(0).getPlayerId()).isEqualTo(7102L);
        assertThat(prepB.getTeamStates(0).getNominatedCloneSkillIdsList()).isEmpty();

        engine.updateBattlePrep(7102L, 0, 0L, true, false, List.of(), false, 0, true, List.of(b1, b2));
        assertThat(engine.finalizePrepPhase()).isTrue();

        BattleStateS2C after = engine.buildStateSnapshot();
        assertThat(after.getTeamAClonedSkillIdsList()).containsExactly(a1, a2);
        assertThat(after.getTeamBClonedSkillIdsList()).containsExactly(b1, b2);
        assertThat(after.getClonedSkillIdsList()).contains(a1, a2, b2);
    }

    @Test
    void singleSkillFiltersDamagePoolCompressesCooldownAndHalvesMana() {
        List<Integer> singlePool = data.cloneEligibleSkillIds(0, BattleConstants.CLONE_POOL_MASK_SINGLE);
        assertThat(singlePool.size()).isGreaterThanOrEqualTo(20);

        // 找一个原始冷却 >= 3 且有法力消耗的单技池技能验证急律（冷却存储 <=2 回合末减 1 后剩余 <=1；法力消耗减半）
        SkillTable targetSkill = null;
        for (int sid : singlePool) {
            SkillTable row = data.skill(sid).orElse(null);
            if (row != null && row.getCooldownRounds() >= 3 && row.getManaPercent() > 0) {
                targetSkill = row;
                break;
            }
        }
        assertThat(targetSkill).isNotNull();
        int chosenId = targetSkill.getId();

        CreateBattleRequest req = CreateBattleRequest.newBuilder()
                .setBattleId(88103L)
                .setBattleConfigId(118)
                .setMatchMode(MatchMode.MATCH_MODE_SKILL_CLONE_VALUE)
                .setSeed(20261209L)
                .setRankedContext(RankedMatchContext.newBuilder()
                        .setUseFreePreset(true)
                        .setSeasonId(0)
                        .setSkillCloneRule(SkillCloneRuleKind.SKILL_CLONE_SINGLE_SKILL))
                .addPlayers(makeClonePlayer(7201L, 0, 450, 450, 0, true))
                .addPlayers(makeClonePlayer(7202L, 1, 450, 450, 0, true))
                .build();

        TurnBattleEngine engine = ((BattleStart.Started) TurnBattleEngine.start(req, data)).engine();
        assertThat(engine.prepDurationSeconds()).isEqualTo(20);
        engine.updateBattlePrep(7201L, 0, 0L, true, false, List.of(), false, 0, true, List.of(chosenId));
        engine.updateBattlePrep(7202L, 0, 0L, true, false, List.of(), false, 0, true, List.of(chosenId));
        assertThat(engine.finalizePrepPhase()).isTrue();

        BattleStateS2C start = engine.buildStateSnapshot();
        assertThat(start.getRoundLimit()).isEqualTo(12);
        assertThat(start.getClonedSkillIdsList()).containsExactly(chosenId);

        long fullCost = ClassSkillRules.manaCost(1500L, targetSkill.getManaPercent());
        long expectedHalfCost = Long.divideUnsigned(fullCost, 2L);

        BattleAction castA = BattleAction.newBuilder()
                .setActionType(eBattleActionType.BATTLE_ACTION_SKILL)
                .setSkillTableId(chosenId)
                .setTargetId(7202L)
                .build();
        BattleAction defB = BattleAction.newBuilder().setActionType(eBattleActionType.BATTLE_ACTION_DEFEND).build();
        assertThat(engine.validateAction(7201L, castA)).isEqualTo(ActionChecks.SUCCESS);
        engine.submitAction(7201L, castA);
        engine.submitAction(7202L, defB);
        engine.resolveCurrentRound();

        BattleStateS2C afterR1 = engine.buildStateSnapshot();
        var actorA = afterR1.getActorsList().stream().filter(a -> a.getActorId() == 7201L).findFirst().orElseThrow();
        assertThat(actorA.getSkillCooldownRoundsOrDefault(chosenId, 0)).isLessThanOrEqualTo(1);
        assertThat(1500L - actorA.getAttributes().getMana()).isEqualTo(expectedHalfCost);
    }

    @Test
    void skillCloneRejectsInvalidPreconditionsFailClosed() {
        // 1. 携带灵宠拒绝
        BattlePlayerSnapshot withPet = makeClonePlayer(7301L, 0, 400, 400, 0, true).toBuilder()
                .addPets(BattlePetSnapshot.newBuilder()
                        .setPetId(9001L).setOwnerPlayerId(7301L).setPetTableId(6).setLevel(30)
                        .setCompetitiveTemporary(true))
                .build();
        CreateBattleRequest reqWithPet = CreateBattleRequest.newBuilder()
                .setBattleId(88104L)
                .setBattleConfigId(116)
                .setMatchMode(MatchMode.MATCH_MODE_SKILL_CLONE_VALUE)
                .setSeed(1L)
                .setRankedContext(RankedMatchContext.newBuilder()
                        .setUseFreePreset(true)
                        .setSkillCloneRule(SkillCloneRuleKind.SKILL_CLONE_GLOBAL_SET))
                .addPlayers(withPet)
                .addPlayers(makeClonePlayer(7302L, 1, 400, 400, 0, true))
                .build();
        assertThat(TurnBattleEngine.start(reqWithPet, data)).isInstanceOf(BattleStart.Rejected.class);

        // 2. 切磋自定义规则开启技能克隆但未开免费预设拒绝
        CreateBattleRequest badDuel = CreateBattleRequest.newBuilder()
                .setBattleId(88105L)
                .setBattleConfigId(5)
                .setMatchMode(MatchMode.MATCH_MODE_PVP_CHALLENGE_VALUE)
                .setSeed(2L)
                .setCustomDuelRules(CustomDuelRules.newBuilder()
                        .setUseFreePreset(false)
                        .setSkillCloneRule(SkillCloneRuleKind.SKILL_CLONE_GLOBAL_SET))
                .addPlayers(makeClonePlayer(7301L, 0, 400, 400, 0, true))
                .addPlayers(makeClonePlayer(7302L, 1, 400, 400, 0, true))
                .build();
        assertThat(TurnBattleEngine.start(badDuel, data)).isInstanceOf(BattleStart.Rejected.class);
    }
}
