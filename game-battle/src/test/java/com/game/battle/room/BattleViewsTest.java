package com.game.battle.room;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.proto.BattleAction;
import com.game.proto.BattleActorState;
import com.game.proto.BattleAutoCommand;
import com.game.proto.BattleBuffEntry;
import com.game.proto.BattleItemEntry;
import com.game.proto.BattlePrepPetOption;
import com.game.proto.BattleStateS2C;
import com.game.proto.CombatAttributes;
import com.game.proto.TurnResultS2C;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 视角裁剪（基线 {@code room.cpp:1250-1281}；battle-node-spec §5.6、§13.1）。 */
class BattleViewsTest {

    private static final long A = 5001;
    private static final long B = 5002;
    private static final long PET_OF_A = Long.MIN_VALUE | (2L << 32);
    private static final long PET_OF_B = PET_OF_A + 1;
    private static final long MONSTER = Long.MIN_VALUE | (1L << 32);

    private static BattleActorState actor(long actorId, long owner, int cooldownSkill) {
        return BattleActorState.newBuilder()
                .setActorId(actorId)
                .setOwnerPlayerId(owner)
                .setCombat(CombatAttributes.newBuilder().setCounterRate(75).setResistAllAilment(80))
                .putSkillCooldownRounds(cooldownSkill, 2)
                .addRuntimeSkills(cooldownSkill)
                .putSkillRanks(cooldownSkill, 7)
                .putSkillBlockReasons(cooldownSkill, com.game.proto.eBattleSkillBlockReason.BATTLE_SKILL_BLOCK_COOLDOWN)
                .addBuffs(BattleBuffEntry.newBuilder().setBuffId(actorId).setBuffTableId(201).setRemainRounds(2))
                .build();
    }

    /** 全知快照：A、A 的宝宝、B、B 的宝宝、怪物，人人有冷却与 buff；还混进了一条不该出现的 self_items。 */
    private static BattleStateS2C full() {
        return BattleStateS2C.newBuilder()
                .setBattleId(9)
                .setRoundIndex(3)
                .setActionWindowStartMs(100)
                .setActionDeadlineMs(123)
                .addActors(actor(A, 0, 101))
                .addActors(actor(PET_OF_A, A, 102))
                .addActors(actor(B, 0, 103))
                .addActors(actor(PET_OF_B, B, 104))
                .addActors(actor(MONSTER, 0, 105))
                .addSelfItems(BattleItemEntry.newBuilder().setItemTableId(999).setCount(1))
                .build();
    }

    private static BattleActorState find(BattleStateS2C state, long actorId) {
        return state.getActorsList().stream().filter(a -> a.getActorId() == actorId).findFirst().orElseThrow();
    }

    private static ViewerState participant(BattleStateS2C full, long viewer, List<BattleItemEntry> items) {
        return BattleViews.forParticipant(full, viewer, items, List.of(), null, null, List.of(), List.of(), 0, state -> { });
    }

    @Test
    void 参战者只保留本人与本人宝宝的冷却_buff原样保留() {
        BattleStateS2C original = full();
        List<BattleItemEntry> items = List.of(BattleItemEntry.newBuilder().setItemTableId(301).setCount(2).build());

        BattleStateS2C view = participant(original, A, items).state();

        assertThat(find(view, A).getSkillCooldownRoundsMap()).containsEntry(101, 2);
        assertThat(find(view, PET_OF_A).getSkillCooldownRoundsMap()).containsEntry(102, 2);
        assertThat(find(view, B).getSkillCooldownRoundsMap()).isEmpty();
        assertThat(find(view, PET_OF_B).getSkillCooldownRoundsMap()).isEmpty();
        assertThat(find(view, MONSTER).getSkillCooldownRoundsMap()).isEmpty();
        for (BattleActorState actor : view.getActorsList()) {
            assertThat(actor.getBuffsCount()).as("buff 不裁剪").isEqualTo(1);
            assertThat(actor.hasCombat()).as("本人和宝宝也不在战斗状态下发装备概率").isFalse();
        }
        assertThat(view.getSelfItemsList()).as("先清空再只填本人的").containsExactlyElementsOf(items);
        assertThat(view.getBattleId()).isEqualTo(9);
        assertThat(view.getActionWindowStartMs()).isEqualTo(100);
        assertThat(view.getActionDeadlineMs()).isEqualTo(123);
    }

    @Test
    void 观众全员冷却清空且不带道具与投降态() {
        BattleStateS2C withVote = full().toBuilder()
                .setSurrenderVote(com.game.proto.BattleSurrenderVoteState.newBuilder()
                        .setActive(true).setTeamIndex(0).setInitiatorPlayerId(A).setRequiredAgrees(2).addAgreedPlayerIds(A))
                .setPrepState(com.game.proto.BattlePrepState.newBuilder().setActive(true).setDurationSeconds(15))
                .build();
        BattleStateS2C view = BattleViews.forObserver(withVote).state();

        for (BattleActorState actor : view.getActorsList()) {
            assertThat(actor.getSkillCooldownRoundsMap()).isEmpty();
            assertThat(actor.getBuffsCount()).isEqualTo(1);
            assertThat(actor.hasCombat()).isFalse();
        }
        assertThat(view.getSelfItemsList()).isEmpty();
        assertThat(view.hasSurrenderVote()).isFalse();
        assertThat(view.hasPrepState()).isFalse();
    }

    @Test
    void viewer为0时按观众处理() {
        BattleStateS2C view = participant(full(), 0,
                List.of(BattleItemEntry.newBuilder().setItemTableId(301).setCount(2).build())).state();

        assertThat(view.getActorsList()).allSatisfy(actor -> assertThat(actor.getSkillCooldownRoundsMap()).isEmpty());
        assertThat(view.getSelfItemsList()).isEmpty();
    }

    // 对齐 C++ RedactStateForViewer：被动清单与技能等级会暴露配装，逐技能禁用原因会暴露蓝量与封印
    @Test
    void 被动清单与技能等级只留本人与本人宝宝_禁用原因先全清再由引擎只给本人回填() {
        java.util.concurrent.atomic.AtomicInteger fills = new java.util.concurrent.atomic.AtomicInteger();
        java.util.function.Consumer<BattleStateS2C.Builder> fill = state -> {
            fills.incrementAndGet();
            assertThat(state.getActorsList()).as("回填之前全员已清").allMatch(actor -> actor.getSkillBlockReasonsCount() == 0);
            state.getActorsBuilder(0).putSkillBlockReasons(101, com.game.proto.eBattleSkillBlockReason.BATTLE_SKILL_BLOCK_MANA);
        };

        BattleStateS2C self = BattleViews.forParticipant(full(), A, List.of(), List.of(), null, null, List.of(), List.of(), 0, fill).state();
        BattleStateS2C observer = BattleViews.forObserver(full()).state();
        BattleStateS2C nobody = BattleViews.forParticipant(full(), 0, List.of(), List.of(), null, null, List.of(), List.of(), 0, fill).state();

        for (long own : new long[] {A, PET_OF_A}) {
            assertThat(find(self, own).getRuntimeSkillsCount()).isEqualTo(1);
            assertThat(find(self, own).getSkillRanksCount()).isEqualTo(1);
        }
        for (long foreign : new long[] {B, PET_OF_B, MONSTER}) {
            assertThat(find(self, foreign).getRuntimeSkillsCount()).isZero();
            assertThat(find(self, foreign).getSkillRanksCount()).isZero();
            assertThat(find(self, foreign).getSkillBlockReasonsCount()).isZero();
        }
        assertThat(find(self, A).getSkillBlockReasonsMap())
                .containsOnly(java.util.Map.entry(101, com.game.proto.eBattleSkillBlockReason.BATTLE_SKILL_BLOCK_MANA));
        assertThat(List.of(observer, nobody)).allSatisfy(view -> assertThat(view.getActorsList()).allSatisfy(actor -> {
            assertThat(actor.getRuntimeSkillsCount()).isZero();
            assertThat(actor.getSkillRanksCount()).isZero();
            assertThat(actor.getSkillBlockReasonsCount()).isZero();
        }));
        assertThat(fills).as("没有本人的视角不回填").hasValue(1);
    }

    /** 自动指令等于「下一手出什么」：混进全知快照也先清掉，只填引擎给本人的那份。 */
    @Test
    void 自动指令只给本人_对手与观众一律清空() {
        BattleAutoCommand leaked = BattleAutoCommand.newBuilder().setAction(BattleAction.newBuilder().setTargetId(B)).build();
        BattleAutoCommand own = BattleAutoCommand.newBuilder().setAction(BattleAction.newBuilder().setTargetId(MONSTER)).build();
        BattleStateS2C polluted = full().toBuilder().addSelfAutoCommands(leaked).build();

        BattleStateS2C self = BattleViews.forParticipant(polluted, A, List.of(), List.of(own), null, null, List.of(), List.of(), 0, state -> { }).state();
        BattleStateS2C nobody = BattleViews.forParticipant(polluted, 0, List.of(), List.of(own), null, null, List.of(), List.of(), 0, state -> { }).state();

        assertThat(self.getSelfAutoCommandsList()).containsExactly(own);
        assertThat(participant(polluted, B, List.of()).state().getSelfAutoCommandsList()).isEmpty();
        assertThat(nobody.getSelfAutoCommandsList()).isEmpty();
        assertThat(BattleViews.forObserver(polluted).state().getSelfAutoCommandsList()).isEmpty();
    }

    @Test
    void 输入快照不被改动() {
        BattleStateS2C original = full();
        BattleStateS2C copy = original.toBuilder().build();

        participant(original, B, List.of());
        BattleViews.forObserver(original);

        assertThat(original).isEqualTo(copy);
        assertThat(original.getActorsList()).allMatch(BattleActorState::hasCombat);
    }

    @Test
    void 回合结果只换state_事件与出手序原样() {
        TurnResultS2C result = TurnResultS2C.newBuilder()
                .setBattleId(9)
                .setRoundIndex(2)
                .setState(full())
                .addActionOrder(A)
                .addActionOrder(B)
                .build();

        TurnResultS2C personal = participant(result.getState(), B, List.of()).toTurnResult(result);

        assertThat(personal.getActionOrderList()).containsExactly(A, B);
        assertThat(personal.getRoundIndex()).isEqualTo(2);
        assertThat(find(personal.getState(), A).getSkillCooldownRoundsMap()).isEmpty();
        assertThat(find(personal.getState(), B).getSkillCooldownRoundsMap()).containsEntry(103, 2);
        assertThat(personal.getState().getActorsList()).noneMatch(BattleActorState::hasCombat);
    }

    @Test
    void 临阵唤灵私有备选宠仅本人可见_对手与观众清空() {
        BattlePrepPetOption opt = BattlePrepPetOption.newBuilder()
                .setPetId(99001L).setPetTableId(12).setPetName("苍嶂麟").setLevel(30).build();
        BattleStateS2C polluted = full().toBuilder()
                .setSummonPetUnlockRound(2)
                .setSelfSummonPetRemaining(1)
                .addSelfStandbyPets(opt)
                .build();

        BattleStateS2C selfView = BattleViews.forParticipant(polluted, A, List.of(), List.of(), null, null, List.of(),
                List.of(opt), 1, state -> { }).state();
        BattleStateS2C enemyView = BattleViews.forParticipant(polluted, B, List.of(), List.of(), null, null, List.of(),
                List.of(), 0, state -> { }).state();
        BattleStateS2C obsView = BattleViews.forObserver(polluted).state();

        assertThat(selfView.getSummonPetUnlockRound()).isEqualTo(2);
        assertThat(selfView.getSelfSummonPetRemaining()).isEqualTo(1);
        assertThat(selfView.getSelfStandbyPetsList()).extracting(BattlePrepPetOption::getPetId).containsExactly(99001L);

        assertThat(enemyView.getSummonPetUnlockRound()).isEqualTo(2);
        assertThat(enemyView.getSelfSummonPetRemaining()).isZero();
        assertThat(enemyView.getSelfStandbyPetsList()).isEmpty();

        assertThat(obsView.getSummonPetUnlockRound()).isEqualTo(2);
        assertThat(obsView.getSelfSummonPetRemaining()).isZero();
        assertThat(obsView.getSelfStandbyPetsList()).isEmpty();
    }
}
