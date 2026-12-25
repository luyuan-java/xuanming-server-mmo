package com.game.robot.scenario;

import com.game.contract.MessageIdRegistry;
import com.game.proto.ActorCreateS2C;
import com.game.proto.ReleaseSkillRequest;
import com.game.proto.ReleaseSkillResponse;
import com.game.proto.SelfActorStateFlagsS2C;
import com.game.proto.SkillUsedS2C;
import com.game.proto.Vector3;
import com.game.robot.client.GameConnection;
import com.game.robot.client.Received;
import com.game.robot.client.RobotException;
import com.game.robot.flow.EnteredPlayer;
import com.game.robot.flow.PlayerFlow;
import com.game.robot.flow.Timings;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 放技能端到端（84 ReleaseSkill、70 SkillUsed、440 自身状态位）。两个新号 A、B 落在同一出生点（互相看得见），都是缺省的 1 号职业，
 * 种子技能是主动 1101 与被动 1106。A 放技能：
 * <ul>
 *   <li>拒绝码：不存在的技能与旧占位技能 1 都是 1001；被动 1106 是 7004；1101 对 B 是 7002（实时施法只能对自己）；
 *       1101 没有目标或查无此人是 7001；</li>
 *   <li>1101 对自己成功：B 收到 70；A 进「战斗」状态，之后要离开——只进不出的话，这次在线期间就再也不能跟随。</li>
 * </ul>
 * 前摇、后摇、冷却与打断由 game-scene 的 SkillFeatureTest 覆盖：现表的职业技能全是零前摇、零后摇、零冷却，线上走不到。
 */
public final class SkillScenario {

    private static final String SERVICE = "SceneSkillClientPlayer";
    private static final String REF = "PARITY「放技能」行；mmorpg docs/design/class-skills.md §3.3、§3.4";
    /** 1 号职业的两个种子：主动、单体、无冷却；被动。 */
    private static final int ACTIVE_SKILL = 1101;
    private static final int PASSIVE_SKILL = 1106;
    /** 1～14 号旧占位技能，谁都没有。 */
    private static final int RETIRED_SKILL = 1;
    /** gate 对 84 取缺省限频（每秒 3 条），相邻两次至少隔这么久，且任何 1 秒内不超过 3 条。 */
    private static final Duration MIN_SPACING = Duration.ofMillis(400);
    /** 等「战斗」状态离开：脱战计时 10s，加施法过程与推送的余量（同 Go robot 的 combatExitTimeout）。 */
    private static final Duration COMBAT_EXIT_TIMEOUT = Duration.ofSeconds(20);
    /** action_state_mask 的「战斗」位（eActorState 0）。 */
    private static final long COMBAT_BIT = 1L;
    /** 不存在的实体号（场景实体号是雪花，不会是 1）。 */
    private static final long BOGUS_ENTITY = 1;

    private final PlayerFlow flow;
    private final String accountA;
    private final String accountB;
    private final Duration requestTimeout;
    private final Duration observeTimeout;
    private final int releaseSkill;
    private final int notifySkillUsed;
    private final int notifySelfStateFlags;
    private long lastSendNanos;

    public SkillScenario(PlayerFlow flow, MessageIdRegistry registry, String accountPrefix, String runTag,
                         Duration requestTimeout, Duration observeTimeout) {
        this.flow = flow;
        this.accountA = accountName(accountPrefix, runTag, "a");
        this.accountB = accountName(accountPrefix, runTag, "b");
        this.requestTimeout = requestTimeout;
        this.observeTimeout = observeTimeout;
        this.releaseSkill = registry.requireId(SERVICE, "ReleaseSkill");
        this.notifySkillUsed = registry.requireId(SERVICE, "NotifySkillUsed");
        this.notifySelfStateFlags = registry.requireId("SceneClientPlayerCommon", "NotifySelfActorStateFlags");
    }

    public static String accountName(String prefix, String runTag, String role) {
        return prefix + "sk" + runTag + role;
    }

    public String accountA() {
        return accountA;
    }

    public CheckReport run() {
        CheckReport report = new CheckReport();
        List<GameConnection> opened = new ArrayList<>();
        try {
            EnteredPlayer a = flow.enter(accountA, new Timings());
            opened.add(a.connection());
            ActorCreateS2C selfA = flow.awaitSelfActor(a, observeTimeout);
            EnteredPlayer b = flow.enter(accountB, new Timings());
            opened.add(b.connection());
            ActorCreateS2C selfB = flow.awaitSelfActor(b, observeTimeout);
            if (a.sceneInfo().getSceneId() != b.sceneInfo().getSceneId()) {
                throw new RobotException("A、B 没有分到同一场景实例，无法验证广播；稍后重试或只起一个 scene 节点");
            }
            long entityA = selfA.getEntity();
            long entityB = selfB.getEntity();
            GameConnection c = a.connection();
            GameConnection watcher = b.connection();

            int watcherMark = watcher.inbox().size();
            expect(report, release(c, 99, entityA), 1001, "不存在的技能 99");
            expect(report, release(c, RETIRED_SKILL, entityA), 1001, "旧占位技能 1");
            expect(report, release(c, PASSIVE_SKILL, entityA), 7004, "被动 1106");
            expect(report, release(c, ACTIVE_SKILL, entityB), 7002, "1101 对别的玩家");
            expect(report, release(c, ACTIVE_SKILL, 0), 7001, "1101 没有目标");
            expect(report, release(c, ACTIVE_SKILL, BOGUS_ENTITY), 7001, "1101 对不存在的实体");

            int selfMark = c.inbox().size();
            expect(report, release(c, ACTIVE_SKILL, entityA), 0, "1101 对自己");
            Optional<Received> used = watcher.await(watcherMark, r -> r.messageId() == notifySkillUsed, observeTimeout);
            SkillUsedS2C usedBody = used.isPresent() ? used.get().parseOrNull(SkillUsedS2C.parser()) : null;
            report.check(usedBody != null && usedBody.getEntity() == entityA && usedBody.getSkillTableId() == ACTIVE_SKILL
                            && usedBody.getTargetEntityList().equals(List.of(entityA)),
                    "被拒的都不广播：B 收到的第一条 70 就是 {entity=A, target=A, skill=1101}",
                    usedBody == null ? "没收到" : usedBody.toString().replace('\n', ' '), REF);
            Optional<Received> entered = c.await(selfMark, r -> inCombat(r, true), observeTimeout);
            Optional<Received> left = c.await(selfMark, r -> inCombat(r, false), COMBAT_EXIT_TIMEOUT);
            report.check(entered.isPresent() && left.isPresent() && entered.get().index() < left.get().index(),
                    "A 先进「战斗」状态，之后离开", "进=" + entered.isPresent() + " 出=" + left.isPresent(), REF);
        } catch (RobotException e) {
            report.fail("流程", e.getMessage(), REF);
        } finally {
            for (GameConnection connection : opened) {
                connection.close();
            }
        }
        return report;
    }

    /** 是不是一条「战斗」位为 {@code expected} 的 440。 */
    private boolean inCombat(Received received, boolean expected) {
        if (received.messageId() != notifySelfStateFlags) {
            return false;
        }
        SelfActorStateFlagsS2C flags = received.parseOrNull(SelfActorStateFlagsS2C.parser());
        return flags != null && ((flags.getActionStateMask() & COMBAT_BIT) != 0) == expected;
    }

    private static void expect(CheckReport report, int actual, int expected, String name) {
        report.check(actual == expected, name + " 回 " + expected, "tip=" + actual, REF);
    }

    /** A 放一次技能（与上一次至少隔 {@link #MIN_SPACING}），返回应答的提示码。 */
    private int release(GameConnection c, int skill, long target) throws RobotException {
        sleepUntil(lastSendNanos + MIN_SPACING.toNanos());
        lastSendNanos = System.nanoTime();
        ReleaseSkillResponse response = c.call(releaseSkill, ReleaseSkillRequest.newBuilder()
                .setSkillTableId(skill)
                .setTargetId(target)
                .setPosition(Vector3.newBuilder().setX(1).setY(0).setZ(1))
                .build(), ReleaseSkillResponse.parser(), requestTimeout);
        return response.getErrorMessage().getId();
    }

    private static void sleepUntil(long deadlineNanos) throws RobotException {
        long wait = deadlineNanos - System.nanoTime();
        if (wait <= 0) {
            return;
        }
        try {
            Thread.sleep(Duration.ofNanos(wait));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RobotException("等待被中断", e);
        }
    }
}
