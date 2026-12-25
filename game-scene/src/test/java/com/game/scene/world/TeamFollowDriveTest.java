package com.game.scene.world;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.game.proto.TeamFollowC2S;
import com.game.scene.battle.BattleFreezeTestAccess;
import com.game.scene.team.TeamFollowFormation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 场景帧里带着队员走（流程见 {@code docs/design/afk-follow-ws-and-clockcheck.md} §8）；队形怎么算在 TeamFollowFormationTest。 */
class TeamFollowDriveTest extends MovementFixture {

    private static final int LEADER_SESSION = 11;
    private static final int MEMBER_SESSION = 12;
    private static final long MEMBER_ID = 1002;
    /** 队长 9 米/秒走一帧。 */
    private static final double WALK_STEP = 0.45;

    private ScenePlayer leader;
    private ScenePlayer member;

    @BeforeEach
    void 队员接到队长身后() {
        leader = enterNew(LEADER_SESSION, 1001);
        member = enterNew(MEMBER_SESSION, MEMBER_ID);
        world.applyTeamMembership(leader, 88, 1);
        world.applyTeamMembership(member, 88, 1);
        world.teamFollowCoordinator().setFollowIntent(world, member, true);
        assertThat(world.teamFollowCoordinator().tryAttach(world, member, leader, true)).isTrue();
    }

    @Test
    void 每帧只走一次_匀速直走每5帧发一条_不按挂机停下() {
        walkLeader(20);
        sink.clear();
        int frames = (int) MovementRules.AFK_FRAMES + 100;
        for (int i = 0; i < frames; i++) {
            double before = member.position().x();
            walkLeader(1);
            assertThat(member.position().x() - before).isCloseTo(WALK_STEP, within(1e-6));
            assertThat(member.velocity().x()).isCloseTo(9, within(1e-3));
        }
        assertThat(sink.messageIdsTo(LINK, LEADER_SESSION)).filteredOn(id -> id == IDS.notifyActorMove())
                .hasSize(frames / TeamFollowFormation.BROADCAST_INTERVAL_FRAMES);
    }

    @Test
    void 队长被瞬移到远处_同一帧把队员放到他身边_接着带() {
        walkLeader(20);
        world.relocateTeamFollower(leader, leader.position().plus(new Vec3(40, 0, 0)));
        long frame = world.currentFrame();
        sink.clear();
        world.step();
        assertThat(world.currentFrame()).isEqualTo(frame + 1);
        assertThat(member.position()).isEqualTo(leader.position());
        assertThat(sink.messageIdsTo(LINK, MEMBER_SESSION)).contains(IDS.notifyTeleport(), IDS.notifyTeamFollowState());
        assertThat(attached("snap")).isEqualTo(1);
        assertThat(attached("teleport")).isEqualTo(1);
        assertThat(followEvents("restarted", "none")).isEqualTo(1);

        walkLeader(20);
        assertThat(leader.position().x() - member.position().x())
                .isCloseTo(TeamFollowFormation.DEFAULT_SPACING, within(1e-6));
    }

    @Test
    void 战斗里原地留着名次_落下太远打完直接放进槽位() {
        walkLeader(20);
        BattleFreezeTestAccess.freeze(member);
        Vec3 held = member.position();
        walkLeader(80);
        assertThat(member.position()).isEqualTo(held);
        assertThat(world.teamFollowCoordinator().isDriven(member)).isTrue();

        BattleFreezeTestAccess.clear(member);
        walkLeader(1);
        assertThat(leader.position().x() - member.position().x())
                .isCloseTo(TeamFollowFormation.DEFAULT_SPACING, within(1e-6));
        assertThat(followEvents("placed", "fell_behind")).isEqualTo(1);
    }

    @Test
    void 暂离后客户端从此刻的位置接着走_不被拉回_瞬移落位等待作废() {
        walkLeader(100);
        world.relocateTeamFollower(leader, leader.position().plus(new Vec3(40, 0, 0)));
        world.step();
        assertThat(WorldTestAccess.teleportSettling(member)).isTrue();
        walkLeader(100);
        forward(MEMBER_SESSION, MEMBER_ID, IDS.teamFollow(), TeamFollowC2S.newBuilder().setFollow(false).build(), 0);
        assertThat(world.teamFollowCoordinator().isDriven(member)).isFalse();
        assertThat(WorldTestAccess.teleportSettling(member)).isFalse();
        assertThat(followEvents("detached", "left_follow")).isEqualTo(1);
        assertThat(followEvents("intent", "client_leave")).isEqualTo(1);

        sink.clear();
        Vec3 next = member.position().plus(new Vec3(0.5, 0, 0));
        moveSync(MEMBER_SESSION, MEMBER_ID, next, FACING, Vec3.ORIGIN, 1);
        assertThat(member.position()).isEqualTo(next);
        assertThat(sink.messageIdsTo(LINK, MEMBER_SESSION)).doesNotContain(IDS.notifyMoveAck());
    }

    private void walkLeader(int frames) {
        for (int i = 0; i < frames; i++) {
            world.relocateTeamFollower(leader, leader.position().plus(new Vec3(WALK_STEP, 0, 0)));
            world.step();
        }
    }

    private double followEvents(String event, String reason) {
        return meters.get("game.scene.team.follow.events").tag("event", event).tag("reason", reason).counter().count();
    }

    private double attached(String placement) {
        return meters.get("game.scene.team.follow.attached").tag("placement", placement).counter().count();
    }
}
