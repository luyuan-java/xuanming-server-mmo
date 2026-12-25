package com.game.scene.skill;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.proto.ClientForward;
import com.game.api.proto.PlayerEnter;
import com.game.api.proto.PlayerLeave;
import com.game.common.RunMode;
import com.game.common.combatai.StateMutexMatrix;
import com.game.common.combatai.StateMutexMatrix.StateExitReason;
import com.game.common.combatai.StateMutexMatrix.StateMode;
import com.game.player.store.state.PlayerSkillBookState;
import com.game.player.store.state.PlayerSkillEntry;
import com.game.player.store.state.PlayerState;
import com.game.proto.MessageContent;
import com.game.proto.ReleaseSkillRequest;
import com.game.proto.ReleaseSkillResponse;
import com.game.proto.SelfActorStateFlagsS2C;
import com.game.proto.SkillInterruptedS2C;
import com.game.proto.SkillUsedS2C;
import com.game.proto.Vector3;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.testing.Contracts;
import com.game.scene.testing.FakePlayerRepository;
import com.game.scene.testing.FakeSceneTables;
import com.game.scene.testing.ManualClock;
import com.game.scene.testing.RecordingSink;
import com.game.scene.world.ClientRequestHandler;
import com.game.scene.world.PlayerSnapshots;
import com.game.scene.world.Scene;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.SceneWorld;
import com.game.scene.world.WorldTestAccess;
import com.game.table.ConfigTables;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * 84 ReleaseSkill 走真实分发，前摇 / 后摇 / 冷却用正式技能表的（1 指定目标、前摇 1s 后摇 1s、可打断、冷却 500ms；
 * 2 范围、无前摇无冷却；13 认不出的目标方式、前摇 0.3s、冷却 2s）；归属由 {@link FakeSceneTables} 给成本职业技能——
 * 正式表里 1 / 2 / 13 是旧占位行，谁都放不了，真职业技能又都没有前摇和冷却。时间用手动时钟推进。
 * A（1001）与 B（1002）在场景 1 出生点（互相看得见），C（1003）在场景 2；实时施法只能对自己，所以都是 A 对 A 放。
 */
class SkillFeatureTest {

    private static final long LINK = 1;
    private static final int A = 11;
    private static final int B = 12;
    private static final int C = 13;
    private static final int NOTIFY_USED = Contracts.IDS.notifySkillUsed();
    private static final int NOTIFY_INTERRUPTED = Contracts.IDS.notifySkillInterrupted();
    private static final int NOTIFY_SELF_STATE_FLAGS = Contracts.IDS.notifySelfActorStateFlags();
    private static final int RELEASE = Contracts.IDS.releaseSkill();
    private static SkillTables shipped;
    private static ClassSkillCatalog shippedCatalog;

    private final RecordingSink sink = new RecordingSink();
    private final FakePlayerRepository repo = new FakePlayerRepository();
    private final ManualClock clock = new ManualClock();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private SceneWorld world;
    private SkillService service;
    private ClientRequestHandler handler;
    private Scene scene1;
    private Scene scene2;

    @BeforeAll
    static void loadTables() {
        Path dir = Files.isDirectory(Path.of("../config-data/tables"))
                ? Path.of("../config-data/tables")
                : Path.of("config-data/tables");
        ConfigTables config = ConfigTables.load(dir);
        shipped = SkillTables.from(config);
        shippedCatalog = ClassSkillCatalog.from(config);
    }

    private void start(SkillTables tables) {
        FakeSceneTables sceneTables = new FakeSceneTables();
        world = new SceneWorld(sceneTables, Contracts.IDS, sink, repo, new AtomicLong(5000)::incrementAndGet, clock,
                SceneMetrics.noop(), player -> { }, PlayerSnapshots.NONE);
        service = new SkillService(tables, clock, new SceneMetrics(meters), Contracts.IDS);
        handler = new ClientRequestHandler(world, Contracts.REGISTRY, Contracts.IDS, RunMode.DEV,
                List.of(new SkillFeature(service)));
        scene1 = world.createScene(1);
        scene2 = world.createScene(2);
        enter(A, 1001, scene1);
        enter(B, 1002, scene1);
        enter(C, 1003, scene2);
        sink.clear();
    }

    private void start() {
        start(shipped);
    }

    private void enter(int session, long playerId, Scene scene) {
        enter(session, playerId, scene, 1);
    }

    // 最终退出封闭旧代；重进场夹具显式提供独立夺权所得的新代。
    private void enter(int session, long playerId, Scene scene, long ownerEpoch) {
        repo.putNewPlayer(playerId, ownerEpoch);
        world.onPlayerEnter(LINK, PlayerEnter.newBuilder()
                .setSessionId(session).setPlayerId(playerId).setSceneId(scene.sceneId()).setOwnerEpoch(ownerEpoch).build());
        repo.completeAll();
    }

    private ScenePlayer player(int session) {
        return WorldTestAccess.player(world, LINK, session);
    }

    private long entity(int session) {
        return player(session).entity();
    }

    /** A 放技能，返回应答的提示码。 */
    private int release(int skill, long target) throws Exception {
        handler.onClientForward(LINK, ClientForward.newBuilder()
                .setSessionId(A)
                .setPlayerId(1001)
                .setMessageId(RELEASE)
                .setBody(ReleaseSkillRequest.newBuilder().setSkillTableId(skill).setTargetId(target)
                        .setPosition(Vector3.newBuilder().setX(1).setY(2).setZ(3)).build().toByteString())
                .setRequestId(9)
                .build());
        MessageContent reply = sink.to(LINK, A).getLast();
        assertThat(reply.getMessageId()).isEqualTo(RELEASE);
        ReleaseSkillResponse response = ReleaseSkillResponse.parseFrom(reply.getSerializedMessage());
        assertThat(response.hasErrorMessage()).isTrue();
        return response.getErrorMessage().getId();
    }

    private double counter(String result) {
        Counter c = meters.find("game.scene.skill.releases").tag("result", result).counter();
        return c == null ? 0 : c.count();
    }

    // ------------------------------------------------------------------ 校验

    @Test
    void 技能不存在或未拥有回1001_不广播() throws Exception {
        start();
        assertThat(release(5, entity(B))).as("先于目标判").isEqualTo(1001);
        assertThat(release(99, entity(B))).isEqualTo(1001);
        assertThat(release(0, entity(B))).isEqualTo(1001);
        assertThat(sink.messageIdsTo(LINK, A)).containsExactly(RELEASE, RELEASE, RELEASE);
        assertThat(sink.messageIdsTo(LINK, B)).isEmpty();
        assertThat(counter("unknown_skill")).isEqualTo(3);
    }

    @Test
    void 指定目标的技能没有目标回7001_范围与无目标放行_查无此人的号不广播出去() throws Exception {
        start();
        assertThat(release(1, 0)).as("指定目标 targetId=0 回 7001").isEqualTo(7001);
        assertThat(release(1, 424242)).as("指定目标不存在").isEqualTo(7001);
        assertThat(sink.messageIdsTo(LINK, B)).as("被拒不广播").isEmpty();
        assertThat(player(A).skillState().actionStates()).as("早于状态检查被拒不加战斗状态").isEmpty();
        assertThat(counter("invalid_target")).isEqualTo(2);

        assertThat(release(2, 424242)).as("范围技能不看目标号").isZero();
        assertThat(SkillUsedS2C.parseFrom(sink.to(LINK, B).getLast().getSerializedMessage()).getTargetEntityList())
                .containsExactly(0L);
        assertThat(release(13, 0)).as("无指定目标方式放行 targetId=0").isZero();
        clock.advanceMillis(2_100);
        assertThat(release(1, entity(A))).as("自己是合法目标").isZero();
    }

    /** 主仓 2026-12-24：选得到别的玩家的话，改过的客户端能在主城把人打死（docs/design/class-skills.md §3.4）。 */
    @Test
    void 目标是别的玩家一律7002_不分目标方式与场景_不广播不记冷却不进战斗() throws Exception {
        start();
        for (int skill : new int[] {1, 2, 13}) {
            assertThat(release(skill, entity(B))).as("技能 %s 对同场景的 B", skill).isEqualTo(7002);
            assertThat(release(skill, entity(C))).as("技能 %s 对别的场景的 C", skill).isEqualTo(7002);
        }
        assertThat(counter("invalid_target")).isEqualTo(6);
        assertThat(sink.messageIdsTo(LINK, A)).containsOnly(RELEASE);
        assertThat(sink.messageIdsTo(LINK, B)).isEmpty();
        assertThat(player(A).skillState().actionStates()).isEmpty();
        assertThat(release(1, entity(A))).as("没记冷却，也没占着施法阶段").isZero();
    }

    @Test
    void 被动与回合制技能没有实时施放动作_学会了也回7004() {
        start();
        ScenePlayer caster = WorldTestAccess.playerWithCatalog(1009, 1, 85, PlayerState.newBuilder()
                .setSkills(PlayerSkillBookState.newBuilder()
                        .addEntries(PlayerSkillEntry.newBuilder().setSkillId(1106).setRank(1))
                        .addEntries(PlayerSkillEntry.newBuilder().setSkillId(10010).setRank(1))).build(), shippedCatalog);
        for (int skill : new int[] {1106, 10010}) {
            assertThat(caster.hasSkill(skill)).isTrue();
            assertThat(service.release(world, caster, ReleaseSkillRequest.newBuilder().setSkillTableId(skill).build()))
                    .as("技能 %s", skill).isEqualTo(7004);
        }
        assertThat(counter("state_rejected")).isEqualTo(2);
    }

    @Test
    void 成功先向主角单播状态位图再广播70与应答_旁观者只收70() throws Exception {
        start();

        assertThat(release(1, entity(A))).isZero();

        assertThat(sink.messageIdsTo(LINK, A)).containsExactly(NOTIFY_SELF_STATE_FLAGS, NOTIFY_USED, RELEASE);
        assertThat(sink.messageIdsTo(LINK, B)).containsExactly(NOTIFY_USED);
        assertThat(sink.messageIdsTo(LINK, C)).as("另一个场景看不见").isEmpty();

        SelfActorStateFlagsS2C flags = SelfActorStateFlagsS2C.parseFrom(
                sink.to(LINK, A).getFirst().getSerializedMessage());
        assertThat(flags.getActionStateMask()).isEqualTo(1L << SkillService.STATE_COMBAT);
        assertThat(flags.getCombatStateMask()).isZero();
        assertThat(flags.getStateSeq()).isEqualTo(1L);

        SkillUsedS2C used = SkillUsedS2C.parseFrom(sink.to(LINK, B).getFirst().getSerializedMessage());
        assertThat(used.getEntity()).isEqualTo(entity(A));
        assertThat(used.getTargetEntityList()).containsExactly(entity(A));
        assertThat(used.getSkillTableId()).isEqualTo(1);
        assertThat(used.getPosition()).isEqualTo(Vector3.newBuilder().setX(1).setY(2).setZ(3).build());
        assertThat(player(A).skillState().actionStates()).containsExactly(SkillService.STATE_COMBAT);
        assertThat(counter("ok")).isEqualTo(1);
    }

    /** 有意与 C++ 不同：合法目标只剩自己，命中效果接上去只会把自己打死而没有复活（docs/design/architecture.md §4.9）。 */
    @Test
    void 对自己放攻击技能_前摇走完也不扣血不挂buff() throws Exception {
        start();
        world.attachSkills(service);
        ScenePlayer caster = player(A);
        caster.attributes().setHealth(500);

        assertThat(release(1, entity(A))).isZero();
        clock.advanceMillis(2_000);
        world.step();

        assertThat(caster.skillState().cast()).as("前摇与后摇都走完了").isNull();
        assertThat(caster.attributes().health()).isEqualTo(500);
        assertThat(caster.realtimeBuffs().activeBuffs()).isEmpty();
    }

    // ------------------------------------------------------------------ 施法阶段与冷却

    @Test
    void 前摇中_不可打断的回7000_可打断的推33再成功_新施法从头计() throws Exception {
        start();
        assertThat(release(1, entity(A))).isZero();
        clock.advanceMillis(400);
        assertThat(release(2, entity(A))).as("技能 2 不可打断").isEqualTo(7000);
        assertThat(release(13, entity(A))).isEqualTo(7000);
        clock.advanceMillis(300);
        sink.clear();

        assertThat(release(1, entity(A))).as("700ms：冷却 500ms 已过，前摇 1s 还没完，技能 1 可打断").isZero();

        // 已处于 STATE_COMBAT，不再重复推状态位图
        assertThat(sink.messageIdsTo(LINK, A)).containsExactly(NOTIFY_INTERRUPTED, NOTIFY_USED, RELEASE);
        assertThat(sink.messageIdsTo(LINK, B)).containsExactly(NOTIFY_INTERRUPTED, NOTIFY_USED);
        SkillInterruptedS2C interrupted = SkillInterruptedS2C.parseFrom(
                sink.to(LINK, B).getFirst().getSerializedMessage());
        assertThat(interrupted).isEqualTo(SkillInterruptedS2C.newBuilder()
                .setEntity(entity(A)).setSkillTableId(1).build());
        assertThat(meters.find("game.scene.skill.interrupts").counter().count()).isEqualTo(1);
        assertThat(counter("uninterruptible")).isEqualTo(2);

        clock.advanceMillis(1_400);
        assertThat(release(13, entity(A))).as("2100ms：旧施法（0 起，前摇 + 后摇 2s）早已结束；新施法从 700ms 起算，后摇到 2700ms")
                .isEqualTo(7000);
        clock.advanceMillis(600);
        assertThat(release(13, entity(A))).as("700 + 1s 前摇 + 1s 后摇 = 2700ms 空闲").isZero();
    }

    @Test
    void 两阶段零副作用_状态表拒绝时不提前推33也不取消旧施法() throws Exception {
        StateMutexMatrix action = new StateMutexMatrix();
        SkillTables.compileMatrixRow("test", action, null, SkillService.ACTION_USE_SKILL,
                SkillService.STATE_COMBAT, StateMode.BLOCK.code(), 7777);
        start(withActionMatrix(action));
        assertThat(release(1, entity(A))).as("没有任何状态：加上战斗状态，进入前摇").isZero();
        clock.advanceMillis(700);
        sink.clear();

        assertThat(release(1, entity(A))).as("阶段一状态表拒绝：零副作用，不得提前推 33 取消旧施法").isEqualTo(7777);

        assertThat(sink.messageIdsTo(LINK, A)).containsExactly(RELEASE);
        assertThat(sink.messageIdsTo(LINK, B)).isEmpty();
        assertThat(player(A).skillState().cast()).as("旧施法保持完整").isNotNull();
        assertThat(meters.find("game.scene.skill.interrupts").counter().count()).isZero();
        assertThat(release(2, entity(A))).as("旧施法仍在，技能 2 先被不可打断挡住").isEqualTo(7000);
    }

    @Test
    void 前摇结束进入后摇_后摇里同样不可打断7000_到点结束() throws Exception {
        start();
        assertThat(release(1, entity(A))).isZero();
        clock.advanceMillis(1_000);
        assertThat(release(2, entity(A))).as("前摇刚结束、后摇 1s 开始").isEqualTo(7000);
        clock.advanceMillis(999);
        assertThat(release(13, entity(A))).as("后摇最后 1ms").isEqualTo(7000);
        clock.advanceMillis(1);
        sink.clear();
        assertThat(release(13, entity(A))).as("前摇 + 后摇 = 2s 后空闲").isZero();
        assertThat(sink.messageIdsTo(LINK, A)).doesNotContain(NOTIFY_INTERRUPTED);
    }

    @Test
    void 后摇中技能1可打断_推33() throws Exception {
        start();
        assertThat(release(1, entity(A))).isZero();
        clock.advanceMillis(1_500);
        sink.clear();
        assertThat(release(1, entity(A))).isZero();
        assertThat(sink.messageIdsTo(LINK, A)).containsExactly(NOTIFY_INTERRUPTED, NOTIFY_USED, RELEASE);
    }

    @Test
    void 冷却先于施法阶段判_冷却组按表时长() throws Exception {
        start();
        assertThat(release(1, entity(A))).isZero();
        clock.advanceMillis(300);
        sink.clear();
        assertThat(release(1, entity(A))).as("冷却 500ms 内：7003，不推 33").isEqualTo(7003);
        assertThat(sink.messageIdsTo(LINK, A)).containsExactly(RELEASE);

        clock.advanceMillis(2_000);
        assertThat(release(13, entity(A))).isZero();
        clock.advanceMillis(400);
        assertThat(release(13, entity(A))).as("技能 13 冷却 2s：前摇 0.3s 已过，仍在冷却").isEqualTo(7003);
        clock.advanceMillis(1_599);
        assertThat(release(13, entity(A))).isEqualTo(7003);
        clock.advanceMillis(1);
        assertThat(release(13, entity(A))).isZero();
        assertThat(counter("cooldown")).isEqualTo(3);
    }

    @Test
    void 零冷却技能成功后不登记零号冷却组() throws Exception {
        start();
        assertThat(shipped.skill(2).cooldownId()).isZero();
        assertThat(player(A).skillState().cooldownStart(0)).isNull();

        assertThat(release(2, entity(A))).isZero();

        assertThat(player(A).skillState().cooldownStart(0)).isNull();
    }

    @Test
    void 零冷却技能不污染已有正常冷却组() throws Exception {
        start();
        int group = shipped.skill(1).cooldownId();
        assertThat(group).isNotZero();
        assertThat(shipped.skill(2).cooldownId()).isZero();
        assertThat(player(A).skillState().cooldownStart(0)).isNull();
        assertThat(release(1, entity(A))).isZero();
        Long started = player(A).skillState().cooldownStart(group);
        assertThat(started).isNotNull();

        clock.advanceMillis(2_000);
        assertThat(release(2, entity(A))).isZero();

        assertThat(player(A).skillState().cooldownStart(group)).isEqualTo(started);
        assertThat(player(A).skillState().cooldownStart(0)).isNull();
    }

    @Test
    void 技能2没有前摇没有冷却_连放都成功() throws Exception {
        start();
        assertThat(release(2, entity(A))).isZero();
        assertThat(release(2, entity(A))).isZero();
        assertThat(release(13, entity(A))).isZero();
    }

    @Test
    void 被拒的施法不记冷却不改阶段() throws Exception {
        start();
        assertThat(release(1, 0)).isEqualTo(7001);
        assertThat(release(1, entity(A))).as("7001 没记冷却").isZero();
    }

    @Test
    void 运行态不持久化_重新进场是新的() throws Exception {
        start();
        assertThat(release(1, entity(A))).isZero();
        world.onPlayerLeave(LINK, PlayerLeave.newBuilder().setSessionId(A).setPlayerId(1001).setVoluntary(true)
                .build());
        enter(A, 1001, scene1, 2);
        sink.clear();
        assertThat(release(2, entity(A))).isZero();
        assertThat(release(1, entity(A))).as("冷却也清空了").isZero();
    }

    // ------------------------------------------------------------------ 状态表与即时同步

    @Test
    void 行为互斥表拒绝_回表里的提示码_不广播不记冷却_提示码0按配置错1002() throws Exception {
        StateMutexMatrix blocked = new StateMutexMatrix();
        SkillTables.compileMatrixRow("test", blocked, null, SkillService.ACTION_USE_SKILL,
                SkillService.STATE_COMBAT, StateMode.BLOCK.code(), 7777);
        start(withActionMatrix(blocked));

        assertThat(release(2, entity(A))).as("没有任何状态时直接加上战斗状态").isZero();
        assertThat(release(2, entity(A))).as("战斗状态与放技能互斥").isEqualTo(7777);
        assertThat(counter("state_rejected")).isEqualTo(1);

        StateMutexMatrix zeroTip = new StateMutexMatrix();
        SkillTables.compileMatrixRow("test", zeroTip, null, SkillService.ACTION_USE_SKILL,
                SkillService.STATE_COMBAT, StateMode.BLOCK.code(), 0);
        start(withActionMatrix(zeroTip));
        assertThat(release(2, entity(A))).isZero();
        sink.clear();
        assertThat(release(2, entity(A))).isEqualTo(1002);
        assertThat(sink.messageIdsTo(LINK, B)).isEmpty();
    }

    @Test
    void 放技能自动打断跟随与骑乘_按序触发退出钩子并合并单播一次状态位图() throws Exception {
        start();
        ScenePlayer caster = player(A);
        for (int state : new int[] {SkillService.STATE_TEAM_FOLLOW, SkillService.STATE_MOUNTED}) {
            caster.skillState().addActionState(state);
            world.syncSelfStateFlagsIfChanged(caster);
        }
        sink.clear();

        List<String> exited = new ArrayList<>();
        service.registerActionStateExitHook(SkillService.STATE_TEAM_FOLLOW, (p, reason) -> exited.add("follow:" + reason));
        service.registerActionStateExitHook(SkillService.STATE_MOUNTED, (p, reason) -> exited.add("mounted:" + reason));

        assertThat(release(2, entity(A))).isZero();

        assertThat(exited).containsExactly(
                "follow:" + StateExitReason.INTERRUPTED,
                "mounted:" + StateExitReason.INTERRUPTED);
        assertThat(caster.skillState().actionStates()).containsExactly(SkillService.STATE_COMBAT);

        // 打断 2 个旧态 + 进入 Combat：整轮只向主角单播 1 次合并后的状态位图，旁观者 B 不收该推送。
        assertThat(sink.messageIdsTo(LINK, A)).containsExactly(NOTIFY_SELF_STATE_FLAGS, NOTIFY_USED, RELEASE);
        assertThat(sink.messageIdsTo(LINK, B)).containsExactly(NOTIFY_USED);
        SelfActorStateFlagsS2C flags = SelfActorStateFlagsS2C.parseFrom(
                sink.to(LINK, A).getFirst().getSerializedMessage());
        assertThat(flags.getActionStateMask()).isEqualTo(1L << SkillService.STATE_COMBAT);
        assertThat(flags.getCombatStateMask()).isZero();
        assertThat(flags.getStateSeq()).isEqualTo(3L);
    }

    /** 主仓 SkillPrecheckPolicyTest.CombatStateEndsOnlyAfterCastAndEngagementEnd；以前只进不出，放过一次技能就再也不能跟随。 */
    @Test
    void 战斗状态在施法与交手都结束的下一步离开_冻结中不动_原因是移除_只推主角一次() throws Exception {
        start();
        world.attachSkills(service);
        List<StateExitReason> exits = new ArrayList<>();
        service.registerActionStateExitHook(SkillService.STATE_COMBAT, (p, reason) -> exits.add(reason));
        ScenePlayer caster = player(A);
        assertThat(release(1, entity(A))).isZero();
        sink.clear();

        world.step();
        assertThat(caster.skillState().hasActionState(SkillService.STATE_COMBAT)).as("前摇加后摇 2 秒没走完").isTrue();

        clock.advanceMillis(2_000);
        WorldTestAccess.engage(caster, player(B), clock);
        world.step();
        assertThat(caster.skillState().hasActionState(SkillService.STATE_COMBAT)).as("施法完了，还在交手").isTrue();

        clock.advanceMillis(10_000);
        WorldTestAccess.startFreezing(caster);
        world.step();
        assertThat(caster.skillState().hasActionState(SkillService.STATE_COMBAT)).as("脱战了，但冻结中不动").isTrue();
        assertThat(sink.messageIdsTo(LINK, A)).doesNotContain(NOTIFY_SELF_STATE_FLAGS);

        WorldTestAccess.clearSwitch(caster);
        world.step();
        world.step();
        assertThat(caster.skillState().actionStates()).isEmpty();
        assertThat(exits).containsExactly(StateExitReason.REMOVED);
        List<MessageContent> pushes = sink.to(LINK, A).stream()
                .filter(m -> m.getMessageId() == NOTIFY_SELF_STATE_FLAGS).toList();
        assertThat(pushes).hasSize(1);
        assertThat(SelfActorStateFlagsS2C.parseFrom(pushes.getFirst().getSerializedMessage()).getActionStateMask()).isZero();
        assertThat(sink.messageIdsTo(LINK, B)).doesNotContain(NOTIFY_SELF_STATE_FLAGS);
    }

    @Test
    void 战斗异常状态引用计数_只在位实变时单播主角() throws Exception {
        start();
        ScenePlayer caster = player(A);

        // 叠两个沉默来源：只在 0->1 推一次，第二个来源不推
        assertThat(service.addCombatState(world, caster, SkillService.COMBAT_STATE_SILENCE, 101L)).isTrue();
        assertThat(service.addCombatState(world, caster, SkillService.COMBAT_STATE_SILENCE, 102L)).isFalse();
        assertThat(sink.messageIdsTo(LINK, A)).containsExactly(NOTIFY_SELF_STATE_FLAGS);
        assertThat(sink.messageIdsTo(LINK, B)).isEmpty();
        SelfActorStateFlagsS2C first = SelfActorStateFlagsS2C.parseFrom(
                sink.to(LINK, A).getFirst().getSerializedMessage());
        assertThat(first.getActionStateMask()).isZero();
        assertThat(first.getCombatStateMask()).isEqualTo(1L << SkillService.COMBAT_STATE_SILENCE);
        assertThat(first.getStateSeq()).isEqualTo(1L);

        // 移第一个来源不推，移最后一个来源 (1->0) 立即推一次
        sink.clear();
        assertThat(service.removeCombatState(world, caster, SkillService.COMBAT_STATE_SILENCE, 101L)).isFalse();
        assertThat(sink.messageIdsTo(LINK, A)).isEmpty();
        assertThat(service.removeCombatState(world, caster, SkillService.COMBAT_STATE_SILENCE, 102L)).isTrue();
        assertThat(sink.messageIdsTo(LINK, A)).containsExactly(NOTIFY_SELF_STATE_FLAGS);
        SelfActorStateFlagsS2C cleared = SelfActorStateFlagsS2C.parseFrom(
                sink.to(LINK, A).getFirst().getSerializedMessage());
        assertThat(cleared.getCombatStateMask()).isZero();
        assertThat(cleared.getStateSeq()).isEqualTo(2L);
    }

    private static SkillTables withActionMatrix(StateMutexMatrix action) {
        Map<Integer, SkillTables.SkillDef> skills = new HashMap<>();
        for (int id : new int[] {1, 2, 13}) {
            skills.put(id, shipped.skill(id));
        }
        return new SkillTables(skills, Map.of(1, 500_000_000L, 5, 2_000_000_000L),
                action, new StateMutexMatrix(), Map.of());
    }
}
