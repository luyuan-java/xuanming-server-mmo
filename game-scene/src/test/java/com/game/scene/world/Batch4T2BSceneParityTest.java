package com.game.scene.world;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.proto.ExitGameReason;
import com.game.api.proto.PlayerEnter;
import com.game.api.proto.PlayerLeave;
import com.game.discovery.presence.HostedRoles;
import com.game.discovery.proto.TeamInfo;
import com.game.discovery.team.TeamMembership;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.team.TeamFollow;
import com.game.scene.team.TeamFollowService;
import com.game.scene.testing.Contracts;
import com.game.scene.testing.FakePlayerRepository;
import com.game.scene.testing.FakeSceneTables;
import com.game.scene.testing.FakeSwitchTargets;
import com.game.scene.testing.ManualClock;
import com.game.scene.testing.RecordingHostedPlacements;
import com.game.scene.testing.RecordingLocations;
import com.game.scene.testing.RecordingSink;
import com.game.scene.world.HostedPlacements.PlaceResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * 断线保留与离线托管在场景世界里的去留（{@code docs/design/afk-follow-ws-and-clockcheck.md} §1、§7）：
 * 离场原因与同一次登录的判据；托管中的归位记录；跨节点跟随；搬去别的节点的三种结局；目标节点收下他。
 */
class Batch4T2BSceneParityTest {

    private static final long LINK = 1;
    private static final int NODE = 10;
    private static final int OTHER_NODE = 20;
    /** 别的节点上的场景（本节点没有）。 */
    private static final long OTHER_SCENE = 8888;
    private static final long LEADER = 2001;
    private static final long MEMBER = 2002;
    private static final long OWNER_REVISION = 9;

    private final ManualClock clock = new ManualClock();
    private final RecordingSink sink = new RecordingSink();
    private final FakePlayerRepository repo = new FakePlayerRepository();
    private final FakeSwitchTargets targets = new FakeSwitchTargets();
    private final RecordingLocations locations = new RecordingLocations();
    private final RecordingHostedPlacements hosted = new RecordingHostedPlacements();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final SceneMetrics metrics = new SceneMetrics(meters);
    /** 队长的位置记录；空 = 不在线。 */
    private Optional<TeamFollowService.LeaderLocation> leaderAt =
            Optional.of(new TeamFollowService.LeaderLocation(1, OTHER_SCENE, 1));

    private SceneWorld world;
    private Scene scene;

    // ================================================================== 断线保留

    @Test
    void 断线进保留并立刻存盘_租约到点直接退出_重连先请他让出再带下一代进来_托管到此为止() {
        start(TeamFollow.NONE);
        enter(1001, 101, 1, 1);
        leave(1001, 101, ExitGameReason.EXIT_GAME_REASON_LEASE_EXPIRED);
        assertThat(world.playerById(1001)).isNull();

        ScenePlayer player = enter(1002, 102, 51, 50);
        player.setLevel(12); // 有改动，进保留那一刻要存一次
        player.setAfkPassExpiresAt(nowSec() + 600);
        leave(1002, 102, ExitGameReason.EXIT_GAME_REASON_DISCONNECTED);
        assertThat(repo.pendingProgress()).isEqualTo(1);
        repo.takeProgress().complete(PlayerRepository.ProgressResult.SAVED);
        assertThat(player.connectionLostHold().hostingStarted()).isTrue();
        assertThat(player.offlineHosted(clock.epochMillis())).isTrue();

        sink.clear();
        world.onTakeoverRequested(1002, 51);
        assertThat(hosted.writes(1002)).as("重连即结束托管").endsWith("end");
        repo.claim(1002, 52);
        reenter(1002, 102, 52, 51);
        repo.completeAll();
        ScenePlayer back = world.playerById(1002);
        assertThat(back.connectionLostHold()).isNull();
        assertThat(back.loginGeneration()).isEqualTo(51);
        assertThat(back.level()).isEqualTo(12);
        assertThat(sink.results()).hasSize(1);
    }

    @Test
    void 没有月卡满25秒退出_有月卡一直留到到期前5秒_到期当场删归位记录() {
        start(TeamFollow.NONE);
        enter(1001, 101, 1, 1);
        ScenePlayer passHolder = enter(1002, 102, 1, 1);
        passHolder.setAfkPassExpiresAt(nowSec() + 600);
        leave(1001, 101, ExitGameReason.EXIT_GAME_REASON_DISCONNECTED);
        leave(1002, 102, ExitGameReason.EXIT_GAME_REASON_DISCONNECTED);
        assertThat(hosted.writes(1001)).as("普通断线保留没有归位记录").isEmpty();

        clock.advanceSeconds(24);
        assertThat(world.sweepConnectionLostHolds()).isZero();
        clock.advanceSeconds(1);
        assertThat(world.sweepConnectionLostHolds()).isEqualTo(1);
        assertThat(world.playerById(1001)).isNull();

        clock.advanceSeconds(600 - 25 - 6);
        assertThat(world.sweepConnectionLostHolds()).as("离到期还有 6 秒").isZero();
        clock.advanceSeconds(1);
        assertThat(world.sweepConnectionLostHolds()).as("离到期还有 5 秒").isEqualTo(1);
        assertThat(world.playerById(1002)).isNull();
        assertThat(hosted.writes(1002)).endsWith("end");
        assertThat(hostedRoles("started")).isEqualTo(1);
        assertThat(hostedRoles("expired")).isEqualTo(1);
    }

    @Test
    void 可玩时段到点_托管中也退出_到点之后断线的不进保留() {
        start(TeamFollow.NONE);
        ScenePlayer player = enter(1002, 102, 1, 1);
        player.setAfkPassExpiresAt(nowSec() + 600);
        player.setMinorPlayDeadlineMs(clock.epochMillis() + 30_000);
        leave(1002, 102, ExitGameReason.EXIT_GAME_REASON_DISCONNECTED);
        clock.advanceSeconds(29);
        assertThat(world.sweepConnectionLostHolds()).isZero();
        clock.advanceSeconds(1);
        assertThat(world.sweepConnectionLostHolds()).isEqualTo(1);
        assertThat(world.playerById(1002)).isNull();

        ScenePlayer late = enter(1003, 103, 1, 1);
        late.setMinorPlayDeadlineMs(clock.epochMillis());
        leave(1003, 103, ExitGameReason.EXIT_GAME_REASON_DISCONNECTED);
        assertThat(world.playerById(1003)).isNull();
    }

    // ================================================================== 归位记录

    @Test
    void 托管一开始就写心跳与归位信息_每20秒重写_被新的登录接管时删掉() {
        start(TeamFollow.NONE);
        ScenePlayer player = enter(1002, 102, 7, 5);
        WorldTestAccess.bindOwnerRevision(player, OWNER_REVISION);
        long pass = nowSec() + 600;
        player.setAfkPassExpiresAt(pass);
        player.setMinorPlayDeadlineMs(clock.epochMillis() + 900_000);
        leave(1002, 102, ExitGameReason.EXIT_GAME_REASON_DISCONNECTED);

        assertThat(hosted.writes(1002)).containsExactly("presence", "homing");
        assertThat(hosted.homing(1002)).isEqualTo(new HostedRoles.Homing(1, 7, OWNER_REVISION, 102, 5, pass,
                player.minorPlayDeadlineMs()));

        clock.advanceSeconds(19);
        world.sweepConnectionLostHolds();
        assertThat(hosted.writes(1002)).hasSize(2);
        clock.advanceSeconds(1);
        world.sweepConnectionLostHolds();
        assertThat(hosted.writes(1002)).containsExactly("presence", "homing", "presence", "homing");

        world.onTakeoverRequested(1002, 6);
        assertThat(world.playerById(1002)).as("迟到的接管请求碰不到更新的一代").isSameAs(player);
        world.onTakeoverRequested(1002, 7);
        assertThat(world.playerById(1002)).isNull();
        assertThat(hosted.writes(1002)).endsWith("end");
    }

    @Test
    void 停服与失去归属时留着归位记录_等归位对账把他放回世界() {
        start(TeamFollow.NONE);
        hostedRole(1002, 102, 1);
        world.shutdown();
        assertThat(world.playerById(1002)).isNull();
        assertThat(hosted.writes(1002)).doesNotContain("end");
        assertThat(hosted.homing(1002)).isNotNull();
    }

    // ================================================================== 跨节点跟随

    @Test
    void 在线队员跟去队长所在的节点_由scene_manager选目标_没成不提示_跨zone不跟() {
        startWithTeam();
        ScenePlayer member = enter(MEMBER, 202, 1, 1);
        var select = targets.take();
        assertThat(select.playerId()).isEqualTo(MEMBER);
        assertThat(select.wantSceneId()).isEqualTo(OTHER_SCENE);
        assertThat(select.wantSceneConfigId()).isEqualTo(1);
        assertThat(select.clientChannelPick()).as("不占玩家的手动换线冷却").isFalse();

        sink.clear();
        select.complete(new RemoteSwitchTargets.Selection.Refused(3006));
        assertThat(sink.to(LINK, 202)).as("目标满员也不提示").isEmpty();
        assertThat(member.switching()).isNull();

        world.recheckTeamFollow(member);
        targets.take().chosen(OTHER_NODE, OTHER_SCENE, 1);
        sink.clear();
        repo.takeHandOff().complete(new PlayerRepository.HandOffOutcome.LeaseTooShort());
        assertThat(sink.to(LINK, 202)).as("交出没提交也不提示").isEmpty();

        leaderAt = Optional.of(new TeamFollowService.LeaderLocation(2, OTHER_SCENE, 1));
        world.recheckTeamFollow(member);
        assertThat(targets.pendingCount()).as("队长在别的 zone").isZero();
        leaderAt = Optional.empty();
        world.recheckTeamFollow(member);
        assertThat(targets.pendingCount()).as("队长不在线").isZero();
    }

    @Test
    void 普通断线保留的队员不跟_离线托管的跟过去_目标节点收下后接着托管() {
        startWithTeam();
        leaderAt = Optional.empty();
        enter(2003, 203, 1, 1);
        leaderAt = Optional.of(new TeamFollowService.LeaderLocation(1, OTHER_SCENE, 1));
        leave(2003, 203, ExitGameReason.EXIT_GAME_REASON_DISCONNECTED);
        world.recheckTeamFollow(world.playerById(2003));
        assertThat(targets.pendingCount()).as("没有月卡的 25 秒保留").isZero();

        leaderAt = Optional.empty();
        ScenePlayer member = enter(MEMBER, 202, 1, 1);
        WorldTestAccess.bindOwnerRevision(member, OWNER_REVISION);
        long pass = nowSec() + 600;
        member.setAfkPassExpiresAt(pass);
        leaderAt = Optional.of(new TeamFollowService.LeaderLocation(1, OTHER_SCENE, 1));
        leave(MEMBER, 202, ExitGameReason.EXIT_GAME_REASON_DISCONNECTED);
        saveAll();
        targets.take().chosen(OTHER_NODE, OTHER_SCENE, 1);
        repo.takeHandOff().complete(new PlayerRepository.HandOffOutcome.HandedOff(2));

        assertThat(world.playerById(MEMBER)).as("交出一提交就离开本节点").isNull();
        assertThat(sink.transfers()).as("没有 gate 可以改绑").isEmpty();
        var placement = hosted.takePlacement();
        assertThat(placement.targetNodeId()).isEqualTo(OTHER_NODE);
        assertThat(placement.enter()).isEqualTo(PlayerEnter.newBuilder().setPlayerId(MEMBER).setSessionId(202)
                .setSceneId(OTHER_SCENE).setOwnerEpoch(2).setTransfer(true).setAccount("account")
                .setOwnerRevision(OWNER_REVISION).setLoginGeneration(1).setHostedPlacement(true).build());
        assertThat(hosted.homing(MEMBER).ownerEpoch()).as("归位信息跟着换到新的一代").isEqualTo(2);
        placement.complete(PlaceResult.ACCEPTED);
        assertThat(repo.releases()).as("归属交给目标节点了").noneMatch(release -> release.playerId() == MEMBER);
        assertThat(hostedRoles("moved")).isEqualTo(1);

        // 目标节点：没有会话，直接重建托管；同一代的重复落点不再载入
        Batch4T2BSceneParityTest target = new Batch4T2BSceneParityTest();
        target.start(TeamFollow.NONE);
        target.repo.put(data(MEMBER, 2, pass));
        PlayerEnter landing = placement.enter().toBuilder().setSceneId(target.scene.sceneId()).build();
        target.world.onPlayerEnter(0L, landing);
        target.repo.completeAll();
        ScenePlayer landed = target.world.playerById(MEMBER);
        assertThat(landed.session()).isNull();
        assertThat(landed.offlineHosted(target.clock.epochMillis())).isTrue();
        assertThat(target.sink.events()).as("没有客户端").isEmpty();
        assertThat(target.hosted.writes(MEMBER)).contains("presence");
        target.world.onPlayerEnter(0L, landing);
        assertThat(target.repo.pendingLoads()).isZero();
        assertThat(target.world.playerById(MEMBER)).isSameAs(landed);
    }

    @Test
    void 队长离开节点_原来跟着他的队员下一帧改去他的新位置() {
        startWithTeam();
        leaderAt = Optional.empty();
        ScenePlayer leader = enter(LEADER, 201, 1, 1);
        ScenePlayer member = enter(MEMBER, 202, 1, 1);
        world.teamFollowCoordinator().setFollowIntent(world, member, true);
        assertThat(world.teamFollowCoordinator().tryAttach(world, member, leader, true)).isTrue();

        leaderAt = Optional.of(new TeamFollowService.LeaderLocation(1, OTHER_SCENE, 1));
        leave(LEADER, 201, ExitGameReason.EXIT_GAME_REASON_LOGOUT);
        assertThat(world.teamFollowCoordinator().isDriven(member)).isFalse();
        assertThat(targets.pendingCount()).isZero();
        world.step();
        assertThat(targets.pendingCount()).isEqualTo(1);
        assertThat(targets.take().playerId()).isEqualTo(MEMBER);
        world.step();
        assertThat(targets.pendingCount()).as("只再查一次").isZero();
    }

    @Test
    void 队长还在选目标时照常带队_冻结了才解散_没交成就重新接上_等满90秒不再等() {
        startWithTeam();
        leaderAt = Optional.empty();
        ScenePlayer leader = enter(LEADER, 201, 1, 1);
        ScenePlayer member = enter(MEMBER, 202, 1, 1);
        world.teamFollowCoordinator().setFollowIntent(world, member, true);
        world.recheckTeamFollow(member);
        WorldTestAccess.startResolving(leader);
        world.step();
        assertThat(world.teamFollowCoordinator().isDriven(member)).as("多半没成，或者就在本节点").isTrue();

        WorldTestAccess.startFreezing(leader);
        world.step();
        assertThat(world.teamFollowCoordinator().isDriven(member)).isFalse();
        WorldTestAccess.clearSwitch(leader);
        world.step();
        assertThat(world.teamFollowCoordinator().isDriven(member)).as("原地解冻").isTrue();
        assertThat(followEvents("recheck", "leader_settled")).isEqualTo(1);

        WorldTestAccess.startFreezing(leader);
        world.step();
        clock.advanceSeconds(90);
        world.step();
        WorldTestAccess.clearSwitch(leader);
        world.step();
        assertThat(world.teamFollowCoordinator().isDriven(member)).isFalse();
        assertThat(followEvents("await_leader_expired", "none")).isEqualTo(1);
        assertThat(followEvents("dissolved", "leader_gone")).isEqualTo(2);
    }

    /** 交出一提交队长就不在本节点了，新节点载完档才写下他的新位置：这之间读到的还是旧记录。 */
    @Test
    void 队长的位置记录还指着本节点_隔一秒再读_读到新位置就跟过去() {
        startWithTeam();
        leaderAt = Optional.of(new TeamFollowService.LeaderLocation(1, scene.sceneId(), 1));
        enter(MEMBER, 202, 1, 1);
        assertThat(targets.pendingCount()).isZero();

        leaderAt = Optional.of(new TeamFollowService.LeaderLocation(1, OTHER_SCENE, 1));
        world.sweepConnectionLostHolds();
        assertThat(targets.pendingCount()).as("还没到重读的时候").isZero();
        clock.advanceSeconds(1);
        world.sweepConnectionLostHolds();
        assertThat(targets.pendingCount()).isEqualTo(1);
        assertThat(targets.take().playerId()).isEqualTo(MEMBER);
    }

    // ================================================================== 排空

    @Test
    void 节点排空_普通保留的存盘退出_托管的搬走_目标回话之前不算排空() {
        start(TeamFollow.NONE);
        enter(1001, 101, 1, 1);
        leave(1001, 101, ExitGameReason.EXIT_GAME_REASON_DISCONNECTED);
        hostedRole(1002, 102, 1);
        saveAll();

        world.beginNodeEvacuation(NodeEvacuation.Cause.SHUTDOWN, Duration.ofSeconds(20));
        assertThat(world.playerById(1001)).isNull();
        assertThat(sink.kicks()).isEmpty();
        targets.take().chosen(OTHER_NODE, OTHER_SCENE, 1);
        repo.takeHandOff().complete(new PlayerRepository.HandOffOutcome.HandedOff(2));
        assertThat(world.playerById(1002)).isNull();
        assertThat(world.nodeEvacuated()).as("落点请求还没回话").isFalse();
        hosted.takePlacement().complete(PlaceResult.ACCEPTED);
        assertThat(world.nodeEvacuated()).isTrue();
        assertThat(sink.kicks()).isEmpty();
        assertThat(hosted.writes(1002)).as("还该被托管").doesNotContain("end");
    }

    @Test
    void 目标节点没收下_释放新的一代并请归位对账早点来看() {
        moveHostedRole().complete(PlaceResult.NOT_TAKEN);
        assertThat(repo.releases()).contains(new FakePlayerRepository.Release(1002, 2));
        assertThat(hosted.writes(1002)).endsWith("recheck");
        assertThat(hosted.homing(1002).ownerEpoch()).isEqualTo(2);
        assertThat(locations.writes()).last().satisfies(write -> {
            assertThat(write.action()).isEqualTo("disconnected");
            assertThat(write.playerId()).isEqualTo(1002);
        });
        assertThat(hostedRoles("move_refused")).isEqualTo(1);
    }

    @Test
    void 目标节点没回话_不能释放新的一代_只请归位对账早点来看() {
        moveHostedRole().complete(PlaceResult.UNKNOWN);
        assertThat(repo.releases()).as("目标可能已经在用这一代").noneMatch(release -> release.ownerEpoch() == 2);
        assertThat(hosted.writes(1002)).endsWith("recheck");
        assertThat(hostedRoles("move_unknown")).isEqualTo(1);
    }

    @Test
    void 目标节点收下后载不出来_释放并请归位对账早点来看_归位对账自己发的落点不用再请() {
        start(TeamFollow.NONE);
        PlayerEnter landing = PlayerEnter.newBuilder().setPlayerId(1002).setSessionId(102).setSceneId(scene.sceneId())
                .setOwnerEpoch(2).setLoginGeneration(1).setHostedPlacement(true).setTransfer(true).build();
        world.onPlayerEnter(0L, landing);
        repo.completeAll();
        assertThat(world.playerById(1002)).isNull();
        assertThat(repo.releases()).contains(new FakePlayerRepository.Release(1002, 2));
        assertThat(hosted.writes(1002)).containsExactly("recheck");
        assertThat(sink.results()).isEmpty();

        hosted.clearWrites();
        world.onPlayerEnter(0L, landing.toBuilder().setOwnerEpoch(3).setTransfer(false).build());
        repo.completeAll();
        assertThat(repo.releases()).contains(new FakePlayerRepository.Release(1002, 3));
        assertThat(hosted.writes(1002)).as("它自己排着下一次").isEmpty();
    }

    // ================================================================== 小工具

    private void startWithTeam() {
        TeamInfo team = TeamInfo.newBuilder().setTeamId(77).setLeaderId(LEADER)
                .addMembers(LEADER).addMembers(MEMBER).addMembers(2003).build();
        start(new TeamFollowService(playerId -> CompletableFuture.completedFuture(new TeamMembership(77, 1, false, team)),
                Runnable::run, metrics).withCrossNodeFollow(1, leaderId -> CompletableFuture.completedFuture(leaderAt)));
    }

    private void start(TeamFollow follow) {
        world = new SceneWorld(new FakeSceneTables(), Contracts.IDS, sink, repo, new AtomicLong(100)::incrementAndGet, clock,
                metrics, PlayerInitializer.NONE, PlayerSnapshots.NONE, locations, follow,
                new CrossNodeSwitch(NODE, targets, renewed -> { }, Duration.ofSeconds(3), Duration.ofSeconds(30),
                        PlayerChannels.NONE, EvacuationPolicy.DEFAULT))
                .withConnectionLostHold(true)
                .withHostedPlacements(hosted);
        scene = world.createScene(1);
    }

    private ScenePlayer enter(long playerId, int sessionId, long epoch, long loginGeneration) {
        repo.put(data(playerId, epoch, 0));
        reenter(playerId, sessionId, epoch, loginGeneration);
        repo.completeAll();
        return world.playerById(playerId);
    }

    private void reenter(long playerId, int sessionId, long epoch, long loginGeneration) {
        world.onPlayerEnter(LINK, PlayerEnter.newBuilder().setSessionId(sessionId).setPlayerId(playerId)
                .setSceneId(scene.sceneId()).setOwnerEpoch(epoch).setLoginGeneration(loginGeneration).build());
    }

    private static PlayerData data(long playerId, long epoch, long passExpiresAt) {
        return new PlayerData(playerId, epoch, 1, 1, "00_default", 10, 1, new Vec3(10, 10, 0), null, "", 0L, passExpiresAt, 0L);
    }

    private void leave(long playerId, int sessionId, ExitGameReason reason) {
        world.onPlayerLeave(LINK, PlayerLeave.newBuilder().setSessionId(sessionId).setPlayerId(playerId).setReason(reason).build());
    }

    /** 进场后断线、月卡有效：离线托管中，准入原件齐全。 */
    private void hostedRole(long playerId, int sessionId, long epoch) {
        ScenePlayer player = enter(playerId, sessionId, epoch, 1);
        WorldTestAccess.bindOwnerRevision(player, OWNER_REVISION);
        player.setAfkPassExpiresAt(nowSec() + 600);
        leave(playerId, sessionId, ExitGameReason.EXIT_GAME_REASON_DISCONNECTED);
    }

    /** 托管中的 1002 随节点排空交出到新的一代 2，返回挂起的落点请求。 */
    private RecordingHostedPlacements.Placement moveHostedRole() {
        start(TeamFollow.NONE);
        hostedRole(1002, 102, 1);
        saveAll();
        world.beginNodeEvacuation(NodeEvacuation.Cause.SHUTDOWN, Duration.ofSeconds(20));
        targets.take().chosen(OTHER_NODE, OTHER_SCENE, 1);
        repo.takeHandOff().complete(new PlayerRepository.HandOffOutcome.HandedOff(2));
        return hosted.takePlacement();
    }

    private void saveAll() {
        while (repo.pendingProgress() > 0) {
            repo.takeProgress().complete(PlayerRepository.ProgressResult.SAVED);
        }
    }

    private long nowSec() {
        return Math.floorDiv(clock.epochMillis(), 1000L);
    }

    private double followEvents(String event, String reason) {
        return meters.get("game.scene.team.follow.events").tag("event", event).tag("reason", reason).counter().count();
    }

    private double hostedRoles(String event) {
        return meters.get("game.scene.hosted.roles").tag("event", event).counter().count();
    }
}
