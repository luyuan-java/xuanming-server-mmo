package com.game.common.combatai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.common.combatai.BehaviorTree.Blackboard;
import com.game.common.combatai.BehaviorTree.Builder;
import com.game.common.combatai.BehaviorTree.Status;
import com.game.common.combatai.BehaviorTree.TreeDef;
import com.game.common.combatai.Hfsm.EventOutcome;
import com.game.common.combatai.Hfsm.StateConfig;
import com.game.common.combatai.MonsterUtilityAi.LinearModel;
import com.game.common.combatai.MonsterUtilityAi.PairwiseSample;
import com.game.common.combatai.MonsterUtilityAi.TrainConfig;
import com.game.common.combatai.MonsterUtilityAi.TrainResult;
import com.game.common.combatai.StateMutexMatrix.StateExitHookRegistry;
import com.game.common.combatai.StateMutexMatrix.StateExitReason;
import com.game.common.combatai.StateMutexMatrix.StateMode;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;
import org.junit.jupiter.api.Test;

/** 纯 JDK 21 战斗 AI 与状态机原语自检（对齐 C++ combat_ai_test 与 Go combatai_test 里两边都在用的部分）。 */
class CombatAiTest {

    @Test
    void 状态互斥矩阵_先校验再打断再入态_被拒时零副作用() {
        int combat = 0;
        int teamFollow = 1;
        int mounted = 2;
        int silence = 3;
        int stateCount = 4;

        int useSkill = 0;
        int mount = 2;

        int tipSuccess = 1000;
        int tipSilenced = 1001;
        int tipInCombat = 1002;
        int tipUnknownAction = 9001;
        int tipInvalidState = 9002;

        StateMutexMatrix matrix = new StateMutexMatrix();
        assertThat(matrix.setRule(useSkill, combat, StateMode.ALLOW, 0)).isTrue();
        assertThat(matrix.setRule(useSkill, teamFollow, StateMode.INTERRUPT, 0)).isTrue();
        assertThat(matrix.setRule(useSkill, mounted, StateMode.INTERRUPT, 0)).isTrue();
        assertThat(matrix.setRule(useSkill, silence, StateMode.BLOCK, tipSilenced)).isTrue();
        assertThat(matrix.setRule(mount, combat, StateMode.BLOCK, tipInCombat)).isTrue();
        assertThat(matrix.setRule(useSkill, StateMutexMatrix.MAX_MUTEX_STATES, StateMode.BLOCK, 1)).as("状态号越界").isFalse();

        long[] mask = {(1L << teamFollow) | (1L << mounted) | (1L << silence)};
        List<Integer> exited = new ArrayList<>();
        StateExitHookRegistry<Long> hooks = new StateExitHookRegistry<>();
        for (int state : List.of(teamFollow, mounted)) {
            hooks.register(state, (actor, reason) -> {
                assertThat(actor).isEqualTo(100L);
                assertThat(reason).isEqualTo(StateExitReason.INTERRUPTED);
                exited.add(state);
            });
        }
        IntConsumer interrupt = state -> {
            mask[0] &= ~(1L << state);
            hooks.notifyExited(100L, state, StateExitReason.INTERRUPTED);
        };
        IntConsumer enter = state -> mask[0] |= 1L << state;

        // 被沉默时直接拒绝，不得提前打断跟随与骑乘。
        assertThat(matrix.tryPerform(mask[0], useSkill, combat, stateCount,
                tipSuccess, tipUnknownAction, tipInvalidState, interrupt, enter)).isEqualTo(tipSilenced);
        assertThat(mask[0]).isEqualTo((1L << teamFollow) | (1L << mounted) | (1L << silence));
        assertThat(exited).isEmpty();

        // 沉默解除后施法：先按状态号升序打断跟随与骑乘并派发退出钩子，再入战斗态。
        mask[0] &= ~(1L << silence);
        assertThat(matrix.tryPerform(mask[0], useSkill, combat, stateCount,
                tipSuccess, tipUnknownAction, tipInvalidState, interrupt, enter)).isEqualTo(tipSuccess);
        assertThat(mask[0]).isEqualTo(1L << combat);
        assertThat(exited).containsExactly(teamFollow, mounted);

        assertThat(matrix.canPerform(mask[0], mount, tipSuccess, tipUnknownAction)).isEqualTo(tipInCombat);
        assertThat(matrix.canPerform(mask[0], 999, tipSuccess, tipUnknownAction)).isEqualTo(tipUnknownAction);
        assertThat(matrix.tryPerform(mask[0], useSkill, stateCount, stateCount,
                tipSuccess, tipUnknownAction, tipInvalidState,
                s -> { throw new AssertionError("不应打断"); },
                s -> { throw new AssertionError("不应入态"); })).isEqualTo(tipInvalidState);
    }

    @Test
    void 有限状态机_一个事件可以有多个源状态_没有登记就不迁移() {
        Fsm<String, String> cast = new Fsm<>("Idle");
        cast.addEvent("start", List.of("Idle"), "Casting");
        cast.addEvent("recover", List.of("Casting", "Channeling"), "Recovery");
        cast.addEvent("interrupt", List.of("Casting", "Channeling", "Recovery"), "Idle");
        cast.addEvent("start", List.of("Idle"), "Channeling");

        assertThat(cast.trigger("interrupt")).as("空闲时没有可打断的").isFalse();
        assertThat(cast.current()).isEqualTo("Idle");
        assertThat(cast.trigger("start")).isTrue();
        assertThat(cast.current()).as("同一 (源状态, 事件) 以先登记的为准").isEqualTo("Casting");
        assertThat(cast.trigger("start")).as("施法中不能再起手").isFalse();
        assertThat(cast.trigger("recover")).isTrue();
        assertThat(cast.current()).isEqualTo("Recovery");
        assertThat(cast.trigger("interrupt")).isTrue();
        assertThat(cast.current()).isEqualTo("Idle");
    }

    @Test
    void 分层状态机_LCA切换保留共享父态与事件向上冒泡() {
        int root = 0;
        int patrol = 1;
        int combat = 2;
        int phase1 = 3;
        int phase2Enrage = 4;
        int dead = 5;

        final class BossCtx {
            int hpPercent = 100;
            int combatEnterCount;
            int combatExitCount;
        }

        Hfsm<BossCtx, Integer> hfsm = new Hfsm<>();
        hfsm.addState(root, StateConfig.<BossCtx, Integer>create()
                .initialChild(patrol)
                .onEvent((ev, c) -> ev == 3 ? EventOutcome.transitionTo(dead) : EventOutcome.ignored()));
        hfsm.addState(patrol, StateConfig.<BossCtx, Integer>create()
                .parent(root)
                .onEvent((ev, c) -> ev == 1 ? EventOutcome.transitionTo(combat) : EventOutcome.ignored()));
        hfsm.addState(combat, StateConfig.<BossCtx, Integer>create()
                .parent(root)
                .initialChild(phase1)
                .onEnter(c -> c.combatEnterCount++)
                .onExit(c -> c.combatExitCount++));
        hfsm.addState(phase1, StateConfig.<BossCtx, Integer>create()
                .parent(combat)
                .onUpdate((c, dt) -> c.hpPercent <= 50 ? phase2Enrage : Hfsm.INVALID_STATE));
        hfsm.addState(phase2Enrage, StateConfig.<BossCtx, Integer>create().parent(combat));
        hfsm.addState(dead, StateConfig.<BossCtx, Integer>create().parent(root));

        BossCtx ctx = new BossCtx();
        assertThat(hfsm.start(root, ctx)).isTrue();
        assertThat(hfsm.currentLeaf()).isEqualTo(patrol);
        assertThat(hfsm.isInState(root)).isTrue();
        assertThat(hfsm.isInState(combat)).isFalse();

        assertThat(hfsm.dispatch(1, ctx)).isTrue();
        assertThat(hfsm.currentLeaf()).isEqualTo(phase1);
        assertThat(hfsm.isInState(combat)).isTrue();
        assertThat(ctx.combatEnterCount).isEqualTo(1);

        ctx.hpPercent = 40;
        hfsm.update(ctx, 50);
        assertThat(hfsm.currentLeaf()).isEqualTo(phase2Enrage);
        assertThat(hfsm.isInState(combat)).isTrue();
        assertThat(ctx.combatEnterCount).isEqualTo(1);
        assertThat(ctx.combatExitCount).isZero();

        assertThat(hfsm.dispatch(3, ctx)).isTrue();
        assertThat(hfsm.currentLeaf()).isEqualTo(dead);
        assertThat(hfsm.isInState(combat)).isFalse();
        assertThat(ctx.combatExitCount).isEqualTo(1);
    }

    @Test
    void 成对排序训练_损失下降且全部判对_量化权重能给没见过的候选排序() {
        List<PairwiseSample> samples = List.of(
                new PairwiseSample(new int[] {10000, 7000, 10000, 10000}, new int[] {0, 2000, 0, 0}, 1.0),
                new PairwiseSample(new int[] {10000, 6000, 10000, 0}, new int[] {0, 3000, 0, 0}, 1.0),
                new PairwiseSample(new int[] {0, 8500, 10000, 10000}, new int[] {0, 1500, 10000, 0}, 1.0),
                new PairwiseSample(new int[] {10000, 5000, 10000, 0}, new int[] {0, 5000, 0, 0}, 1.0),
                new PairwiseSample(new int[] {0, 9000, 0, 10000}, new int[] {0, 1000, 0, 0}, 1.0),
                new PairwiseSample(new int[] {10000, 4000, 10000, 0}, new int[] {0, 4000, 10000, 0}, 1.0)
        );
        TrainResult trained = MonsterUtilityAi.trainPairwiseLinearModel(4, samples, TrainConfig.defaults());
        assertThat(trained.metrics().finalLoss()).isLessThan(trained.metrics().initialLoss());
        assertThat(trained.metrics().accuracyPermyriad()).isEqualTo(10000);

        LinearModel model = trained.model();
        assertThat(model.score(new int[] {10000, 7500, 10000, 10000})).isGreaterThan(model.score(new int[] {0, 1000, 0, 0}));
    }

    @Test
    void 行为树_共享拓扑_每次推进都按优先级重选_各实体的黑板互不影响() {
        final class MonsterCtx {
            boolean emergency;
            int shieldCasts;
            int attacks;
        }
        final int lastAction = 1;

        Builder<MonsterCtx> b = new Builder<>();
        int shieldBranch = b.sequence(
                b.condition((m, bb) -> m.emergency && bb.getLongOr(lastAction, 0L) != 900L),
                b.action((m, bb) -> {
                    m.shieldCasts++;
                    bb.setLong(lastAction, 900L);
                    return Status.SUCCESS;
                }));
        int attackBranch = b.sequence(
                b.condition((m, bb) -> m.attacks < 2),
                b.action((m, bb) -> {
                    m.attacks++;
                    bb.setLong(lastAction, 101L);
                    return Status.SUCCESS;
                }));
        TreeDef<MonsterCtx> tree = b.build(b.reactiveSelector(shieldBranch, attackBranch));

        MonsterCtx mobA = new MonsterCtx();
        MonsterCtx mobB = new MonsterCtx();
        Blackboard boardA = new Blackboard();
        Blackboard boardB = new Blackboard();

        assertThat(tree.tick(mobA, boardA)).isEqualTo(Status.SUCCESS);
        assertThat(mobA.attacks).isEqualTo(1);
        mobA.emergency = true;
        assertThat(tree.tick(mobA, boardA)).isEqualTo(Status.SUCCESS);
        assertThat(mobA.shieldCasts).as("高优先级分支的条件成立就抢先").isEqualTo(1);
        assertThat(mobA.attacks).isEqualTo(1);
        assertThat(tree.tick(mobA, boardA)).isEqualTo(Status.SUCCESS);
        assertThat(mobA.shieldCasts).as("黑板记着刚套过盾，条件不成立").isEqualTo(1);
        assertThat(mobA.attacks).isEqualTo(2);

        mobB.emergency = true;
        assertThat(boardB.getLongOr(lastAction, -1L)).isEqualTo(-1L);
        assertThat(tree.tick(mobB, boardB)).isEqualTo(Status.SUCCESS);
        assertThat(mobB.shieldCasts).as("另一只怪的黑板是空的").isEqualTo(1);

        mobA.emergency = false;
        assertThat(tree.tick(mobA, boardA)).as("没有分支成立").isEqualTo(Status.FAILURE);
        assertThatThrownBy(() -> b.sequence(999)).as("只能引用已加入的节点").isInstanceOf(IndexOutOfBoundsException.class);
    }
}
