package com.game.battle.engine;

import static com.game.battle.engine.TestBattles.action;
import static com.game.battle.engine.TestBattles.addPlayer;
import static com.game.battle.engine.TestBattles.countEvents;
import static com.game.battle.engine.TestBattles.stateActor;
import static com.game.battle.engine.TestTables.ITEM_POTION;
import static com.game.battle.engine.TestTables.PLAYER_A;
import static com.game.battle.engine.TestTables.PLAYER_B;
import static com.game.battle.engine.TestTables.PLAYER_C;
import static com.game.battle.engine.TestTables.SKILL_DAMAGE;
import static com.game.battle.engine.TestTables.SKILL_NUKE;
import static com.game.battle.engine.TestTables.SKILL_POISON;
import static com.game.battle.engine.TestTables.SUCCESS;
import static com.game.battle.engine.TestTables.standard;
import static com.game.proto.eBattleActionType.BATTLE_ACTION_ATTACK;
import static com.game.proto.eBattleActionType.BATTLE_ACTION_DEFEND;
import static com.game.proto.eBattleActionType.BATTLE_ACTION_ITEM;
import static com.game.proto.eBattleActionType.BATTLE_ACTION_SKILL;
import static com.game.proto.eBattleEventType.BATTLE_EVENT_ATTACK;
import static com.game.proto.eBattleEventType.BATTLE_EVENT_BUFF_TICK;
import static com.game.proto.eBattleEventType.BATTLE_EVENT_DEFEND;
import static com.game.proto.eBattleEventType.BATTLE_EVENT_ITEM;
import static com.game.proto.eBattleEventType.BATTLE_EVENT_SKILL;
import static org.assertj.core.api.Assertions.assertThat;

import com.game.proto.BattleAutoCommand;
import com.game.proto.BattleEventItem;
import com.game.proto.BattleItemEntry;
import com.game.proto.CreateBattleRequest;
import com.game.proto.TurnResultS2C;
import com.game.proto.eBattleActorType;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/**
 * 自动指令与出手次数（规格 §2.3.1、§3；方案见 C++ 仓 {@code docs/planning/battle-round-flow-and-auto-command-v1.md}）。
 *
 * <p>逐条移植 C++ {@code turn_battle_engine_test.cpp} 的对应用例；剧本、治疗选人、付气血技能这几条要用别的夹具，
 * 在 {@link BattleScriptEvaluatorTest} 与 {@link ConfiguredBattleCatalogTest}。
 */
class AutoCommandBattleEngineTest {

    // C++ AutoCommandRepeatsLastManualSkillAndAttacksSameTargetDuringCooldown
    @Test
    void 点自动后每回合重复最近一次手动技能_冷却中改普攻同一个目标() {
        TurnBattleEngine engine = TestBattles.start(oneAgainstTwo(), standard());
        engine.submitAction(PLAYER_A, action(BATTLE_ACTION_SKILL, PLAYER_C, SKILL_DAMAGE));
        engine.resolveCurrentRound();

        enableAuto(engine, List.of());
        assertThat(engine.autoCommands(PLAYER_A)).singleElement().satisfies(saved -> {
            assertThat(saved.getActorType()).isEqualTo(eBattleActorType.BATTLE_ACTOR_TYPE_PLAYER);
            assertThat(saved.getPetId()).isZero();
            assertThat(saved.getAction().getSkillTableId()).isEqualTo(SKILL_DAMAGE);
            assertThat(saved.getAction().getTargetId()).isEqualTo(PLAYER_C);
        });
        assertThat(engine.autoCommands(PLAYER_B)).as("别人的自动指令看不到").isEmpty();

        for (boolean onCooldown : new boolean[]{true, false, true, false}) {
            BattleEventItem act = actOf(engine.resolveCurrentRound(), PLAYER_A);
            assertThat(act.getEventType()).isEqualTo(onCooldown ? BATTLE_EVENT_ATTACK : BATTLE_EVENT_SKILL);
            assertThat(act.getTargetId()).isEqualTo(PLAYER_C);
        }
    }

    // C++ AutoCommandSavesOnlyRepeatableActionsAndIsDroppedOnCancel
    @Test
    void 只存可重复的指令_手动只改那一回合_取消自动就删掉() {
        CreateBattleRequest.Builder request = oneAgainstTwo();
        request.getPlayersBuilder(0).addItems(BattleItemEntry.newBuilder().setItemTableId(ITEM_POTION).setCount(5));
        TurnBattleEngine engine = TestBattles.start(request, standard());
        engine.submitAction(PLAYER_A, action(BATTLE_ACTION_ATTACK, PLAYER_B));
        engine.resolveCurrentRound();
        var potion = action(BATTLE_ACTION_ITEM, PLAYER_A, 0, ITEM_POTION);
        assertThat(engine.validateAction(PLAYER_A, potion)).isEqualTo(SUCCESS);
        engine.submitAction(PLAYER_A, potion);

        enableAuto(engine, List.of());
        assertThat(engine.autoCommands(PLAYER_A)).singleElement()
                .satisfies(saved -> assertThat(saved.getAction().getActionType()).isEqualTo(BATTLE_ACTION_ATTACK));
        assertThat(countEvents(engine.resolveCurrentRound(), BATTLE_EVENT_ITEM)).as("这回合手动选的药照喝").isEqualTo(1);

        engine.submitAction(PLAYER_A, action(BATTLE_ACTION_DEFEND));
        engine.saveAutoCommands(PLAYER_A, List.of()); // 重连后客户端会再发一次开启
        assertThat(actOf(engine.resolveCurrentRound(), PLAYER_A).getEventType()).isEqualTo(BATTLE_EVENT_DEFEND);
        BattleEventItem next = actOf(engine.resolveCurrentRound(), PLAYER_A);
        assertThat(next.getEventType()).as("手动只改那一回合，存下的指令不变").isEqualTo(BATTLE_EVENT_ATTACK);
        assertThat(next.getTargetId()).isEqualTo(PLAYER_B);

        assertThat(engine.setActorAuto(PLAYER_A, false)).isEqualTo(SUCCESS);
        assertThat(engine.autoCommands(PLAYER_A)).isEmpty();
        enableAuto(engine, List.of());
        assertThat(engine.autoCommands(PLAYER_A)).singleElement()
                .satisfies(saved -> assertThat(saved.getAction().getActionType()).isEqualTo(BATTLE_ACTION_DEFEND));
    }

    // C++ AutoCommandPicksAnotherEnemyWhenSavedTargetFell
    @Test
    void 存下的目标倒了就另选一个活着的敌人_存下的指令不变() {
        CreateBattleRequest.Builder request = oneAgainstTwo();
        request.getPlayersBuilder(1).getBaseAttributesBuilder().setHealth(1);
        TurnBattleEngine engine = TestBattles.start(request, standard());
        engine.submitAction(PLAYER_A, action(BATTLE_ACTION_SKILL, PLAYER_B, SKILL_NUKE));
        TurnResultS2C first = engine.resolveCurrentRound();
        assertThat(stateActor(first.getState(), PLAYER_B).getIsDead()).isTrue();

        enableAuto(engine, List.of());
        BattleEventItem act = actOf(engine.resolveCurrentRound(), PLAYER_A);
        assertThat(act.getSkillTableId()).isEqualTo(SKILL_NUKE);
        assertThat(act.getTargetId()).isEqualTo(PLAYER_C);
        assertThat(engine.autoCommands(PLAYER_A)).singleElement()
                .satisfies(saved -> assertThat(saved.getAction().getTargetId()).isEqualTo(PLAYER_B));
    }

    // C++ CarriedAutoCommandIsValidatedAndYieldsToThisBattlesManualCommand
    @Test
    void 上一局带来的指令要过校验且不带目标_本局手动过就以本局为准() {
        assertThat(savedWithCarried(SKILL_POISON, false)).singleElement().satisfies(saved -> {
            assertThat(saved.getAction().getSkillTableId()).isEqualTo(SKILL_POISON);
            assertThat(saved.getAction().getTargetId()).as("上一局的目标在这一局没有意义").isZero();
        });
        assertThat(savedWithCarried(999_999, false)).as("不会的技能不存").isEmpty();
        assertThat(savedWithCarried(SKILL_POISON, true)).singleElement()
                .satisfies(saved -> assertThat(saved.getAction().getActionType()).isEqualTo(BATTLE_ACTION_DEFEND));
    }

    // Java 追加：只托管、没有存过指令时照旧由系统替他选，断线托管走的就是这条路
    @Test
    void 只开自动不存指令时_看不到自动指令_照旧由系统选行动() {
        TurnBattleEngine engine = TestBattles.start(oneAgainstTwo(), standard());
        engine.submitAction(PLAYER_A, action(BATTLE_ACTION_DEFEND));
        engine.resolveCurrentRound();
        assertThat(engine.setActorAuto(PLAYER_A, true)).isEqualTo(SUCCESS);

        assertThat(engine.autoCommands(PLAYER_A)).isEmpty();
        assertThat(actOf(engine.resolveCurrentRound(), PLAYER_A).getEventType())
                .as("系统替他普攻，不是重复上一回合的防御").isEqualTo(BATTLE_EVENT_ATTACK);
    }

    // C++ ActedCountSkipsFallenActorsAndRoundEndEventsComeAfterTheFight
    @Test
    void 出手次数不算没轮到就倒下的单位_回合末事件排在交手之后() {
        CreateBattleRequest.Builder request = oneAgainstTwo();
        request.getPlayersBuilder(1).getBaseAttributesBuilder().setHealth(1);
        TurnBattleEngine engine = TestBattles.start(request, standard());
        engine.submitAction(PLAYER_A, action(BATTLE_ACTION_SKILL, PLAYER_B, SKILL_NUKE));
        engine.submitAction(PLAYER_B, action(BATTLE_ACTION_DEFEND));
        engine.submitAction(PLAYER_C, action(BATTLE_ACTION_DEFEND));
        TurnResultS2C first = engine.resolveCurrentRound();
        assertThat(engine.lastActionOrder()).hasSize(3);
        assertThat(engine.lastActedCount()).isEqualTo(2);
        assertThat(first.getRoundEndEventBegin()).as("没有回合末事件").isEqualTo(first.getEventsCount());

        engine.submitAction(PLAYER_A, action(BATTLE_ACTION_SKILL, PLAYER_C, SKILL_POISON));
        engine.submitAction(PLAYER_C, action(BATTLE_ACTION_DEFEND));
        TurnResultS2C second = engine.resolveCurrentRound();
        assertThat(engine.lastActedCount()).isEqualTo(2);
        assertThat(IntStream.range(0, second.getEventsCount())
                .filter(index -> second.getEvents(index).getEventType() == BATTLE_EVENT_BUFF_TICK).boxed().toList())
                .singleElement()
                .satisfies(index -> assertThat(index).isGreaterThanOrEqualTo(second.getRoundEndEventBegin()));
    }

    /** A 对 B、C 的 PVP，血厚打不死。 */
    private static CreateBattleRequest.Builder oneAgainstTwo() {
        CreateBattleRequest.Builder request = TestBattles.request(9040, 3 /* PVP */, 1);
        addPlayer(request, PLAYER_A, 0, 100_000, 100_000, 0, 100, 0, 120);
        addPlayer(request, PLAYER_B, 1, 100_000, 100_000, 0, 100, 0, 60);
        addPlayer(request, PLAYER_C, 1, 100_000, 100_000, 0, 100, 0, 60);
        return request;
    }

    /** A 点自动：开挂机并存自动指令，次序与战斗节点一致。 */
    private static void enableAuto(TurnBattleEngine engine, List<BattleAutoCommand> carried) {
        assertThat(engine.setActorAuto(PLAYER_A, true)).isEqualTo(SUCCESS);
        engine.saveAutoCommands(PLAYER_A, carried);
    }

    private static List<BattleAutoCommand> savedWithCarried(int carriedSkill, boolean manualFirst) {
        TurnBattleEngine engine = TestBattles.start(oneAgainstTwo(), standard());
        if (manualFirst) {
            engine.submitAction(PLAYER_A, action(BATTLE_ACTION_DEFEND));
        }
        enableAuto(engine, List.of(BattleAutoCommand.newBuilder()
                .setActorType(eBattleActorType.BATTLE_ACTOR_TYPE_PLAYER)
                .setAction(action(BATTLE_ACTION_SKILL, 777, carriedSkill))
                .build()));
        return engine.autoCommands(PLAYER_A);
    }

    /** {@code sourceId} 这一回合的出手（普攻 / 技能 / 防御）；没出手返回默认值。 */
    private static BattleEventItem actOf(TurnResultS2C result, long sourceId) {
        return result.getEventsList().stream()
                .filter(event -> event.getSourceId() == sourceId && (event.getEventType() == BATTLE_EVENT_ATTACK
                        || event.getEventType() == BATTLE_EVENT_SKILL || event.getEventType() == BATTLE_EVENT_DEFEND))
                .findFirst().orElse(BattleEventItem.getDefaultInstance());
    }
}
