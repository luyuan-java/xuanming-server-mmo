package com.game.scene.team;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.api.proto.ChannelKind;
import com.game.api.proto.ChannelState;
import com.game.api.proto.ExitGameReason;
import com.game.api.proto.PlayerEnter;
import com.game.api.proto.PlayerLeave;
import com.game.api.proto.WorldChannel;
import com.game.discovery.proto.TeamInfo;
import com.game.discovery.team.TeamMembership;
import com.game.proto.Rotation;
import com.game.proto.TeleportS2C;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.metrics.SceneMetrics.TeamFollowResult;
import com.game.scene.metrics.SceneMetrics.TeleportReason;
import com.game.scene.skill.SkillService;
import com.game.scene.skill.SkillTables;
import com.game.scene.testing.Contracts;
import com.game.scene.testing.FakePlayerRepository;
import com.game.scene.testing.FakeSceneTables;
import com.game.scene.testing.ManualClock;
import com.game.scene.testing.RecordingSink;
import com.game.scene.world.PlayerInitializer;
import com.game.scene.world.PlayerLocations;
import com.game.scene.world.PlayerSnapshots;
import com.game.scene.world.Scene;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.SceneWorld;
import com.game.scene.world.Vec3;
import com.game.scene.world.WorldTestAccess;
import com.game.table.ConfigTables;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 组队场景跟随（team-spec §10.4）：假的成员关系读（测试决定何时、以什么结果完成）+ 手动执行的「逻辑线程」队列——
 * 读回来的结果只投递进队列，由测试在本线程上依次执行，与生产中投递回场景逻辑线程同序。场景用真的 {@link SceneWorld}。
 */
class TeamFollowServiceTest {

    private static final long LINK = 3;
    private static final long TEAM = 0x8000_0000_0000_0007L;   // ≥ 2^63：id 一律按无符号处理
    private static final long LEADER = 0x8000_0000_0000_1001L;
    private static final long M1 = 0x8000_0000_0000_1002L;
    private static final long M2 = 0x8000_0000_0000_1003L;
    private static final long OTHER_NODE_MEMBER = 0x8000_0000_0000_1004L;

    /** 一次挂起的读。 */
    private record PendingRead(long playerId, CompletableFuture<TeamMembership> future) {
    }

    /** 「Redis 里」此刻的成员关系（没有 = 索引键缺失）。 */
    private final Map<Long, TeamMembership> memberships = new HashMap<>();
    private final Set<Long> failing = new HashSet<>();
    private final Deque<PendingRead> pendingReads = new ArrayDeque<>();
    /** 发起过读的玩家（按发起顺序）。 */
    private final List<Long> readLog = new ArrayList<>();
    private final Deque<Runnable> logicQueue = new ArrayDeque<>();
    private final Executor logic = logicQueue::add;

    private final ManualClock clock = new ManualClock();
    private SimpleMeterRegistry meters;
    private FakePlayerRepository repo;
    private final RecordingSink sink = new RecordingSink();
    private SceneWorld world;
    private Scene map1;
    /** 与 map1 同配置的另一条频道（另一个场景实例）：跟随必须精确到实例，不是只到配置。 */
    private Scene map1b;
    private Scene map2;
    private int nextSession = 10;

    @BeforeEach
    void setUp() {
        meters = new SimpleMeterRegistry();
        repo = new FakePlayerRepository();
        SceneMetrics metrics = new SceneMetrics(meters);
        TeamFollowService follow = new TeamFollowService(this::read, logic, metrics);
        world = newWorld(follow, metrics);
        map1 = world.createScene(1);
        map1b = world.createScene(1);
        map2 = world.createScene(2);
    }

    private SceneWorld newWorld(TeamFollow follow, SceneMetrics metrics) {
        return new SceneWorld(new FakeSceneTables(), Contracts.IDS, sink, repo,
                new AtomicLong(1000)::incrementAndGet, clock, metrics, PlayerInitializer.NONE,
                PlayerSnapshots.NONE, PlayerLocations.NONE, follow);
    }

    private CompletableFuture<TeamMembership> read(long playerId) {
        CompletableFuture<TeamMembership> future = new CompletableFuture<>();
        pendingReads.add(new PendingRead(playerId, future));
        readLog.add(playerId);
        return future;
    }

    // ------------------------------------------------------------------ 驱动

    /** 按「Redis」此刻的内容完成全部挂起的读（结果只进逻辑队列）。 */
    private void completeReads() {
        while (!pendingReads.isEmpty()) {
            PendingRead r = pendingReads.poll();
            if (failing.contains(r.playerId())) {
                r.future().completeExceptionally(new IllegalStateException("模拟 Redis 故障"));
            } else {
                r.future().complete(memberships.getOrDefault(r.playerId(), TeamMembership.KEY_MISSING));
            }
        }
    }

    private void runLogic() {
        while (!logicQueue.isEmpty()) {
            logicQueue.poll().run();
        }
    }

    /** 读与逻辑任务交替跑到稳定；超过上限说明在循环。 */
    private void settle() {
        for (int round = 0; round < 50; round++) {
            if (pendingReads.isEmpty() && logicQueue.isEmpty()) {
                return;
            }
            completeReads();
            runLogic();
        }
        throw new AssertionError("跟随检查没有收敛（循环了）");
    }

    private ScenePlayer enter(long playerId, Scene scene) {
        int session = nextSession++;
        repo.putNewPlayer(playerId, 1);
        world.onPlayerEnter(LINK, PlayerEnter.newBuilder().setSessionId(session).setPlayerId(playerId)
                .setSceneId(scene.sceneId()).setOwnerEpoch(1).build());
        repo.completeAll();
        ScenePlayer player = world.playerById(playerId);
        assertThat(player).isNotNull();
        return player;
    }

    /** 组一支队：每个成员的索引都指向它，投影里是这份名单。 */
    private void team(long leader, long... members) {
        TeamInfo.Builder info = TeamInfo.newBuilder().setTeamId(TEAM).setLeaderId(leader);
        for (long m : members) {
            info.addMembers(m);
        }
        for (long m : members) {
            memberships.put(m, new TeamMembership(TEAM, 5, false, info.build()));
        }
    }

    private Scene sceneOf(long playerId) {
        return world.playerById(playerId).scene();
    }

    private double count(TeamFollowResult result) {
        return meters.get("game.scene.team.follow").tag("result", result.name().toLowerCase(java.util.Locale.ROOT))
                .counter().count();
    }

    private Map<TeamFollowResult, Integer> counts() {
        Map<TeamFollowResult, Integer> out = new EnumMap<>(TeamFollowResult.class);
        for (TeamFollowResult r : TeamFollowResult.values()) {
            int c = (int) count(r);
            if (c > 0) {
                out.put(r, c);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ 用例

    @Test
    void 指标启动即注册_全部结局初值为0() {
        for (TeamFollowResult r : TeamFollowResult.values()) {
            assertThat(count(r)).as(r.name()).isZero();
        }
    }

    @Test
    void 非队长进场_跟随到队长所在的场景实例() {
        team(LEADER, LEADER, M1);
        enter(LEADER, map1b);
        settle();
        readLog.clear();

        enter(M1, map1);
        settle();

        assertThat(sceneOf(M1)).as("精确到实例：同配置的另一条频道").isSameAs(map1b);
        assertThat(readLog).as("自己进场读一次，被跟随换场景后再读一次").containsExactly(M1, M1);
        assertThat(counts()).isEqualTo(Map.of(
                TeamFollowResult.IS_LEADER, 1,        // 队长进场时 M1 还不在本节点，扇出没人
                TeamFollowResult.FOLLOWED, 1,
                TeamFollowResult.SAME_SCENE, 1));     // 被跟随后的那次检查：已同场景，不再动
    }

    @Test
    void 队长进场_扇出给本节点成员_各读自己的_不循环() {
        enter(M1, map1);
        enter(M2, map1b);
        settle();
        team(LEADER, LEADER, M1, M2, OTHER_NODE_MEMBER);
        readLog.clear();

        enter(LEADER, map2);
        settle();

        assertThat(sceneOf(M1)).isSameAs(map2);
        assertThat(sceneOf(M2)).isSameAs(map2);
        assertThat(sceneOf(LEADER)).isSameAs(map2);
        assertThat(readLog).as("队长一次；成员被扇出一次、被跟随换场景后一次；不在本节点的成员不读")
                .containsExactlyInAnyOrder(LEADER, M1, M2, M1, M2);
        assertThat(count(TeamFollowResult.IS_LEADER)).isEqualTo(1);
        assertThat(count(TeamFollowResult.FOLLOWED)).isEqualTo(2);
        assertThat(count(TeamFollowResult.SAME_SCENE)).isEqualTo(2);
    }

    @Test
    void 队长不在本节点_不跟随() {
        team(LEADER, LEADER, M1);

        enter(M1, map1);
        settle();

        assertThat(sceneOf(M1)).isSameAs(map1);
        assertThat(counts()).isEqualTo(Map.of(TeamFollowResult.LEADER_NOT_ON_NODE, 1));
    }

    @Test
    void 已与队长同场景_什么都不做() {
        team(LEADER, LEADER, M1);
        enter(LEADER, map1);
        settle();

        enter(M1, map1);
        settle();

        assertThat(sceneOf(M1)).isSameAs(map1);
        assertThat(count(TeamFollowResult.SAME_SCENE)).isEqualTo(1);
        assertThat(count(TeamFollowResult.FOLLOWED)).isZero();
    }

    @Test
    void 自己有在途的跨节点换图_不跟随_计switching() {
        team(LEADER, LEADER, M1);
        enter(LEADER, map2);
        settle();
        ScenePlayer m1 = enter(M1, map1);
        WorldTestAccess.startResolving(m1);

        settle();

        assertThat(sceneOf(M1)).as("换图的结局优先（scene-handoff-spec §5.5）").isSameAs(map1);
        assertThat(count(TeamFollowResult.SWITCHING)).isEqualTo(1);
        assertThat(count(TeamFollowResult.FOLLOWED)).isZero();
    }

    @Test
    void 读回来前已离开_丢弃() {
        team(LEADER, LEADER, M1);
        enter(LEADER, map2);
        settle();
        enter(M1, map1);
        ScenePlayer m1 = world.playerById(M1);

        world.onPlayerLeave(LINK, PlayerLeave.newBuilder().setSessionId(nextSession - 1).setPlayerId(M1)
                .setVoluntary(true).build());
        settle();

        assertThat(world.playerById(M1)).isNull();
        assertThat(m1.scene()).as("离开时所在的场景，没被挪动").isSameAs(map1);
        assertThat(count(TeamFollowResult.STALE)).isEqualTo(1);
        assertThat(count(TeamFollowResult.FOLLOWED)).isZero();
    }

    @Test
    void 读回来前已重新进场_旧实例的结果丢弃_新实例照常跟随() {
        team(LEADER, LEADER, M1);
        enter(LEADER, map2);
        settle();
        int session = nextSession;
        enter(M1, map1);
        ScenePlayer first = world.playerById(M1);
        // 同一会话、同一 epoch 的重复进场：换成新实例（SceneWorld 的接管旧实例路径）
        world.onPlayerEnter(LINK, PlayerEnter.newBuilder().setSessionId(session).setPlayerId(M1)
                .setSceneId(map1.sceneId()).setOwnerEpoch(1).build());
        repo.completeAll();
        ScenePlayer second = world.playerById(M1);
        assertThat(second).isNotSameAs(first);

        settle();

        assertThat(count(TeamFollowResult.STALE)).as("旧实例那次").isEqualTo(1);
        assertThat(count(TeamFollowResult.FOLLOWED)).as("新实例那次").isEqualTo(1);
        assertThat(sceneOf(M1)).isSameAs(map2);
    }

    @Test
    void 无队_键缺失_投影缺失_投影对不上_不在名单_队长为0_读失败_都不跟随() {
        long tidZero = 0x8000_0000_0000_2001L;
        long keyMissing = 0x8000_0000_0000_2002L;
        long noProjection = 0x8000_0000_0000_2003L;
        long wrongTeam = 0x8000_0000_0000_2004L;
        long notMember = 0x8000_0000_0000_2005L;
        long noLeader = 0x8000_0000_0000_2006L;
        long broken = 0x8000_0000_0000_2007L;
        TeamInfo info = TeamInfo.newBuilder().setTeamId(TEAM).setLeaderId(LEADER).addMembers(LEADER).build();
        memberships.put(tidZero, new TeamMembership(0, 9, false, null));
        memberships.put(noProjection, new TeamMembership(TEAM, 9, false, null));
        memberships.put(wrongTeam, new TeamMembership(TEAM + 1, 9, false,
                info.toBuilder().setTeamId(TEAM + 1 + 1).addMembers(wrongTeam).build()));
        memberships.put(notMember, new TeamMembership(TEAM, 9, false, info));
        memberships.put(noLeader, new TeamMembership(TEAM, 9, false,
                info.toBuilder().setLeaderId(0).addMembers(noLeader).build()));
        failing.add(broken);

        for (long p : List.of(tidZero, keyMissing, noProjection, wrongTeam, notMember, noLeader, broken)) {
            enter(p, map1);
        }
        settle();

        for (long p : List.of(tidZero, keyMissing, noProjection, wrongTeam, notMember, noLeader, broken)) {
            assertThat(sceneOf(p)).isSameAs(map1);
        }
        assertThat(counts()).isEqualTo(Map.of(
                TeamFollowResult.NOT_IN_TEAM, 2,          // tid=0 + 键缺失
                TeamFollowResult.PROJECTION_MISSING, 3,   // 投影缺失 + team_id 对不上 + leader_id=0
                TeamFollowResult.NOT_MEMBER, 1,
                TeamFollowResult.READ_ERROR, 1));
    }

    @Test
    void 队员自己换图后被拉回队长身边() {
        team(LEADER, LEADER, M1);
        enter(LEADER, map1);
        enter(M1, map1);
        settle();
        readLog.clear();

        world.switchScene(world.playerById(M1), map2);
        assertThat(sceneOf(M1)).as("换图是同步的，拉回要等读回来").isSameAs(map2);
        settle();

        assertThat(sceneOf(M1)).isSameAs(map1);
        assertThat(readLog).as("自己换图后一次，被拉回后一次").containsExactly(M1, M1);
        assertThat(count(TeamFollowResult.FOLLOWED)).isEqualTo(1);
    }

    @Test
    void 无进场或组队提示_不自行轮询拉人() {
        enter(LEADER, map1);
        enter(M1, map2);
        settle();
        readLog.clear();

        team(LEADER, LEADER, M1);   // 只更新权威数据，尚未送入队提示；定期对账也只刷新、不拉人（见下）。
        settle();

        assertThat(readLog).isEmpty();
        assertThat(sceneOf(M1)).isSameAs(map2);
    }

    // ---- 缓存的成员关系自己收敛（主仓 docs/design/team-system.md §F.2 末「组队读什么时候再读」）

    /** 过 {@code millis} 之后走一次每秒巡检（生产由 SceneNode 的每秒任务调用）。 */
    private void sweepAfter(long millis) {
        clock.advanceMillis(millis);
        world.sweepConnectionLostHolds();
    }

    @Test
    void 没读成_按1_2_4_8_16_30秒一直重试_读成的那次补做跟随() {
        team(LEADER, LEADER, M1);
        enter(LEADER, map1);
        settle();
        failing.add(M1);
        ScenePlayer member = enter(M1, map2);
        settle();
        readLog.clear();

        for (int seconds : new int[] {1, 2, 4, 8, 16, 30, 30, 30}) {
            sweepAfter(seconds * 1000L - 1);
            assertThat(readLog).as("不满 %s 秒不读", seconds).isEmpty();
            sweepAfter(1);
            assertThat(readLog).as("满 %s 秒读一次", seconds).containsExactly(M1);
            settle();
            readLog.clear();
        }
        assertThat(member.scene()).isSameAs(map2);

        failing.clear();
        sweepAfter(30_000);
        settle();
        assertThat(member.scene()).as("没有新提示，也补上了进场时没做成的跟随").isSameAs(map1);
    }

    @Test
    void 读成后约5分钟对账_提示丢了也收敛到权威_只改缓存不拉人() {
        enter(LEADER, map1);
        ScenePlayer member = enter(M1, map2);
        settle();
        team(LEADER, LEADER, M1);           // 入队提示丢了
        readLog.clear();

        long delayMillis = (300 + Long.remainderUnsigned(M1, 60)) * 1000;
        sweepAfter(delayMillis - 1);
        assertThat(readLog).doesNotContain(M1);
        sweepAfter(1);
        settle();

        assertThat(member.teamId()).isEqualTo(TEAM);
        assertThat(member.scene()).isSameAs(map2);
    }

    @Test
    void 重试排着时来的提示_没读成不推后重试_读成就结清并补做跟随() {
        team(LEADER, LEADER, M1);
        enter(LEADER, map1);
        settle();
        failing.add(M1);
        ScenePlayer member = enter(M1, map2);   // 第 1 次没读成
        settle();
        sweepAfter(1000);                       // 第 2 次没读成：2 秒后再读
        settle();
        sweepAfter(1500);
        world.refreshTeam(M1, false);           // 提示触发的这次也没读成：不推后、不算第 3 次
        settle();
        readLog.clear();
        sweepAfter(500);
        assertThat(readLog).containsExactly(M1);
        settle();                               // 第 3 次没读成：4 秒后再读
        failing.clear();
        world.refreshTeam(M1, false);           // 「仅刷新」的提示读成了：连同没做成的跟随一起结清
        settle();
        assertThat(member.scene()).isSameAs(map1);
        readLog.clear();
        sweepAfter(4000);
        assertThat(readLog).as("已结清，原来排着的重试作废").isEmpty();
    }

    @Test
    void 队长的成员关系一直没读成_队员也按退避重试_读成后补做跟随() {
        enter(LEADER, map1);
        ScenePlayer member = enter(M1, map2);
        settle();
        team(LEADER, LEADER, M1);
        failing.add(LEADER);
        world.refreshTeam(M1, true);            // 自己读成了，队长没读成：跟随没做成
        settle();
        readLog.clear();

        for (int second = 1; second <= 31; second++) {
            sweepAfter(1000);
            settle();
        }
        assertThat(readLog.stream().filter(id -> id == M1)).as("第 1、3、7、15、31 秒").hasSize(5);
        assertThat(member.scene()).isSameAs(map2);

        failing.clear();
        for (int second = 1; second <= 30; second++) {
            sweepAfter(1000);
            settle();
        }
        assertThat(member.scene()).isSameAs(map1);
    }

    @Test
    void 离开本节点后_排着的重读作废() {
        failing.add(M1);
        ScenePlayer member = enter(M1, map1);
        settle();
        world.onPlayerLeave(LINK, PlayerLeave.newBuilder().setSessionId(member.session().sessionId()).setPlayerId(M1)
                .setVoluntary(true).build());
        readLog.clear();

        sweepAfter(1000);

        assertThat(readLog).isEmpty();
    }

    /** 队伍服务给留队的人只发刷新提示：队形按队长建，所以换了队长要当场重建（主仓 {@code Decision.LeaderChanged}）。 */
    @Test
    void 队长换人_旧队形解散_新队长不再被带着走_其他人接到新队长身后() {
        team(LEADER, LEADER, M1, M2);
        for (long id : List.of(LEADER, M1, M2)) {
            world.teamFollowCoordinator().setFollowIntent(world, enter(id, map1), true);
        }
        settle();
        assertThat(List.of(LEADER, M1, M2)).filteredOn(world.teamFollowCoordinator()::isDriven).containsExactly(M1, M2);

        team(M1, LEADER, M1, M2);               // 名单与成员 epoch 都不变，只有队长变
        for (long id : List.of(LEADER, M1, M2)) {
            world.refreshTeam(id, false);
        }
        settle();

        assertThat(List.of(LEADER, M1, M2)).filteredOn(world.teamFollowCoordinator()::isDriven).containsExactly(LEADER, M2);
        assertThat(world.teamFollowCoordinator().activeFormationCount()).isEqualTo(1);
    }

    @Test
    void 存储队列积压过线_组队读当场拒收_存取档照常排队() {
        ThreadPoolExecutor storage = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        CountDownLatch release = new CountDownLatch(1);
        try {
            Executor teamReads = TeamFollowService.yieldingReads(storage, 1);
            storage.execute(() -> {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            teamReads.execute(() -> { });
            teamReads.execute(() -> { });
            assertThatThrownBy(() -> teamReads.execute(() -> { })).isInstanceOf(RejectedExecutionException.class);
            storage.execute(() -> { });
            assertThat(storage.getQueue()).hasSize(3);
        } finally {
            release.countDown();
            storage.shutdownNow();
        }
    }

    @Test
    void 被跟随触发的检查_即使此刻自己成了队长也不扇出() {
        team(LEADER, LEADER, M1, M2);
        enter(LEADER, map1);
        enter(M2, map1);
        settle();
        enter(M1, map2);
        completeReads();
        runLogic();                         // M1 读回来：跟随到 map1，换完立即发起 M1 的「被跟随」检查
        assertThat(sceneOf(M1)).isSameAs(map1);
        assertThat(pendingReads).extracting(PendingRead::playerId).containsExactly(M1);
        team(M1, LEADER, M1, M2);           // 这之间队长转让给了 M1
        readLog.clear();

        settle();

        assertThat(readLog).as("被跟随触发的检查只跟随、不扇出").isEmpty();
        assertThat(sceneOf(M2)).isSameAs(map1);
        assertThat(count(TeamFollowResult.IS_LEADER)).isEqualTo(2);   // 队长 LEADER 进场一次 + 这次
    }

    @Test
    void 被扇出的成员读到自己是队长_也不再扇出() {
        enter(M1, map1);
        enter(M2, map1);
        settle();
        team(LEADER, LEADER, M1, M2);
        enter(LEADER, map2);
        completeReads();
        runLogic();                         // 队长读回来：扇出给 M1、M2
        assertThat(pendingReads).extracting(PendingRead::playerId).containsExactlyInAnyOrder(M1, M2);
        team(M1, LEADER, M1, M2);           // 读回来之前队长转让给了 M1
        readLog.clear();

        settle();

        assertThat(readLog).as("M1 的被扇出检查不再扇出（否则会读 LEADER 与 M2）；M2 已与新队长 M1 同场景").isEmpty();
        assertThat(sceneOf(M1)).isSameAs(map1);
        assertThat(sceneOf(M2)).isSameAs(map1);
        assertThat(sceneOf(LEADER)).isSameAs(map2);
    }

    @Test
    void 读同步抛出_记读失败_不影响进场() {
        SceneMetrics metrics = new SceneMetrics(meters);
        world = newWorld(new TeamFollowService(id -> {
            throw new IllegalStateException("Redisson 已关闭");
        }, logic, metrics), metrics);
        map1 = world.createScene(1);

        enter(M1, map1);

        assertThat(world.playerById(M1).scene()).isSameAs(map1);
        assertThat(count(TeamFollowResult.READ_ERROR)).isEqualTo(1);
    }

    @Test
    void 逻辑线程已停_读回来的结果丢弃_不抛() {
        SceneMetrics metrics = new SceneMetrics(meters);
        Executor stopped = task -> {
            throw new RejectedExecutionException("逻辑线程已停止");
        };
        world = newWorld(new TeamFollowService(this::read, stopped, metrics), metrics);
        map1 = world.createScene(1);
        team(LEADER, LEADER, M1);

        enter(M1, map1);
        completeReads();

        assertThat(logicQueue).isEmpty();
        assertThat(counts()).isEmpty();
    }

    @Test
    void 入队提示强读自己与尚未刷新的队长_同节点换场景后归队_不扇出其他队员() {
        ScenePlayer leader = enter(LEADER, map1);
        ScenePlayer member = enter(M1, map2);
        ScenePlayer other = enter(M2, map1b);
        settle();
        team(LEADER, LEADER, M1, M2);
        readLog.clear();
        world.refreshTeam(M1, true);
        settle();
        assertThat(member.scene()).isSameAs(leader.scene());
        assertThat(member.teamId()).isEqualTo(TEAM);
        assertThat(leader.teamId()).isEqualTo(TEAM);
        assertThat(other.scene()).isSameAs(map1b);
        assertThat(readLog).containsExactly(M1, LEADER, M1, M1).doesNotContain(M2);
        assertThat(count(TeamFollowResult.FOLLOWED)).isEqualTo(1);
    }

    @Test
    void 保留成员的提示只刷新_离队清掉提示_不产生移动() {
        ScenePlayer leader = enter(LEADER, map1);
        ScenePlayer member = enter(M1, map2);
        settle();
        team(LEADER, LEADER, M1);
        world.refreshTeam(M1, false);
        world.refreshTeam(LEADER, false);
        settle();
        assertThat(member.teamId()).isEqualTo(TEAM);
        assertThat(leader.teamId()).isEqualTo(TEAM);
        world.refreshTeam(M1, false);
        settle();
        assertThat(leader.scene()).isSameAs(map1);
        assertThat(member.scene()).isSameAs(map2);
        memberships.put(M1, new TeamMembership(0, 6, false, null));
        world.refreshTeam(M1, false);
        settle();
        assertThat(member.teamId()).isZero();
        assertThat(count(TeamFollowResult.FOLLOWED)).isZero();
        assertThat(count(TeamFollowResult.REGROUPED)).isZero();
    }

    /** 主仓 Decision.LeaderChanged：留在队里的全员各做一次跟随检查，旧队长也接到新队长那里。 */
    @Test
    void 队长换人后旧队长接到新队长所在的场景_新队长自己不动() {
        ScenePlayer oldLeader = enter(LEADER, map1);
        ScenePlayer newLeader = enter(M1, map2);
        settle();
        team(LEADER, LEADER, M1);
        world.refreshTeam(LEADER, false);
        world.refreshTeam(M1, false);
        settle();
        team(M1, LEADER, M1);
        world.refreshTeam(LEADER, false);
        world.refreshTeam(M1, false);
        settle();
        assertThat(oldLeader.scene()).isSameAs(map2);
        assertThat(newLeader.scene()).isSameAs(map2);
        assertThat(count(TeamFollowResult.FOLLOWED)).isEqualTo(1);
    }

    /** 主仓 Decision.FormationChanged：队长没换、只换了队形，留队的人同样做一次跟随检查；队形没变就只刷新。 */
    @Test
    void 换跟随队形后留队的人做一次跟随检查_没变就不拉人() {
        enter(LEADER, map1);
        ScenePlayer member = enter(M1, map2);
        settle();
        team(LEADER, LEADER, M1);
        world.refreshTeam(M1, false);
        settle();
        assertThat(member.scene()).isSameAs(map2);
        memberships.computeIfPresent(M1, (id, old) -> new TeamMembership(old.teamId(), old.epoch(), false,
                old.info().toBuilder().setFollowFormation(1).build()));
        world.refreshTeam(M1, false);
        settle();
        assertThat(member.scene()).isSameAs(map1);
        assertThat(count(TeamFollowResult.FOLLOWED)).isEqualTo(1);
    }

    @Test
    void 同场景超过8米_130原因5与队长朝向_落位等待生效_不触发79或51() throws Exception {
        team(LEADER, LEADER, M1);
        ScenePlayer leader = enter(LEADER, map1);
        ScenePlayer member = enter(M1, map1);
        settle();
        Rotation facing = Rotation.newBuilder().setX(10).setY(20).setZ(135).build();
        world.teleportWithinScene(leader, leader.position(), facing, TeleportReason.ADMIN);
        world.teleportWithinScene(member, leader.position().plus(new Vec3(50, 0, 0)), null, TeleportReason.ADMIN);
        sink.clear();
        world.refreshTeam(M1, true);
        settle();
        assertThat(member.position()).isEqualTo(leader.position());
        assertThat(member.rotation()).isEqualTo(facing);
        assertThat(member.velocity()).isEqualTo(Vec3.ORIGIN);
        assertThat(WorldTestAccess.teleportSettling(member)).isTrue();
        assertThat(sink.messageIdsTo(LINK, member.session().sessionId())).contains(130).doesNotContain(79, 51);
        var frame = sink.to(LINK, member.session().sessionId()).stream().filter(f -> f.getMessageId() == 130).findFirst().orElseThrow();
        TeleportS2C teleport = TeleportS2C.parseFrom(frame.getSerializedMessage());
        assertThat(teleport.getReason()).isEqualTo(5);
        assertThat(teleport.getEntity()).isEqualTo(member.entity());
        assertThat(teleport.getTransform().getLocation()).isEqualTo(leader.position().toProto());
        assertThat(teleport.getTransform().getRotation()).isEqualTo(facing);
        assertThat(count(TeamFollowResult.REGROUPED)).isEqualTo(1);
    }

    @Test
    void 恰好24米且互相可见不瞬移_超过24或只有高度导致不可见就归队() {
        team(LEADER, LEADER, M1);
        ScenePlayer leader = enter(LEADER, map1);
        ScenePlayer member = enter(M1, map1);
        settle();
        world.teleportWithinScene(member, leader.position().plus(new Vec3(24, 0, 0)), null, TeleportReason.ADMIN);
        world.refreshTeam(M1, true);
        settle();
        assertThat(member.position().horizontalDistance(leader.position())).isEqualTo(24);
        assertThat(count(TeamFollowResult.REGROUPED)).isZero();
        world.teleportWithinScene(member, leader.position().plus(new Vec3(24.000001, 0, 0)), null, TeleportReason.ADMIN);
        world.refreshTeam(M1, true);
        settle();
        assertThat(member.position()).isEqualTo(leader.position());
        world.teleportWithinScene(member, leader.position().plus(new Vec3(0, 0, 51)), null, TeleportReason.ADMIN);
        assertThat(world.mutuallyVisible(leader, member)).isFalse();
        world.refreshTeam(M1, true);
        settle();
        assertThat(member.position()).isEqualTo(leader.position());
        assertThat(count(TeamFollowResult.REGROUPED)).isEqualTo(2);
        assertThat(TeamFollowService.shouldRegroup(24, true)).isFalse();
        assertThat(TeamFollowService.shouldRegroup(24.000001, true)).isTrue();
        assertThat(TeamFollowService.shouldRegroup(0, false)).isTrue();
    }

    /** 正式互斥表里「加入跟随」与「战斗」互斥（主仓 team-follow-server-trail.md §3.4、§3.5）。 */
    @Test
    void 声明了跟随的队员还在战斗中_不接上也不瞬移到队长脚下_离开战斗后接上() {
        java.nio.file.Path tables = java.nio.file.Path.of("../config-data/tables");
        SkillService skills = new SkillService(SkillTables.from(ConfigTables.load(tables)), new ManualClock(),
                SceneMetrics.noop(), Contracts.IDS);
        world.attachSkills(skills);
        team(LEADER, LEADER, M1);
        ScenePlayer leader = enter(LEADER, map1);
        ScenePlayer member = enter(M1, map1);
        settle();
        world.teamFollowCoordinator().setFollowIntent(world, member, true);
        Vec3 far = leader.position().plus(new Vec3(50, 0, 0));
        world.teleportWithinScene(member, far, null, TeleportReason.ADMIN);
        member.skillState().addActionState(SkillService.STATE_COMBAT);

        world.refreshTeam(M1, true);
        settle();
        assertThat(member.position()).isEqualTo(far);
        assertThat(world.teamFollowCoordinator().isDriven(member)).isFalse();
        assertThat(count(TeamFollowResult.REGROUPED)).isZero();

        world.step(); // 没有施法、没有交手：离开「战斗」
        world.refreshTeam(M1, true);
        settle();
        assertThat(world.teamFollowCoordinator().isDriven(member)).isTrue();
        assertThat(member.skillState().actionStates()).containsExactly(SkillService.STATE_TEAM_FOLLOW);
    }

    @Test
    void 没声明跟随的队员断线后不再瞬移到队长脚下() {
        world.withConnectionLostHold(true);
        team(LEADER, LEADER, M1);
        ScenePlayer leader = enter(LEADER, map1);
        ScenePlayer member = enter(M1, map1);
        settle();
        Vec3 far = leader.position().plus(new Vec3(50, 0, 0));
        world.teleportWithinScene(member, far, null, TeleportReason.ADMIN);
        world.onPlayerLeave(LINK, PlayerLeave.newBuilder().setSessionId(member.session().sessionId()).setPlayerId(M1)
                .setReason(ExitGameReason.EXIT_GAME_REASON_DISCONNECTED).build());
        assertThat(member.session()).isNull();
        world.refreshTeam(M1, true);
        settle();
        assertThat(member.position()).isEqualTo(far);
        assertThat(count(TeamFollowResult.REGROUPED)).isZero();
    }

    @Test
    void 队长冻结时拒绝归队_队长只是RESOLVING则仍允许() {
        team(LEADER, LEADER, M1);
        ScenePlayer leader = enter(LEADER, map1);
        ScenePlayer member = enter(M1, map1);
        settle();
        Vec3 far = leader.position().plus(new Vec3(50, 0, 0));
        world.teleportWithinScene(member, far, null, TeleportReason.ADMIN);
        WorldTestAccess.startFreezing(leader);
        world.refreshTeam(M1, true);
        settle();
        assertThat(member.position()).isEqualTo(far);
        assertThat(count(TeamFollowResult.LEADER_FROZEN)).isEqualTo(1);
        WorldTestAccess.clearSwitch(leader);
        WorldTestAccess.startResolving(leader);
        world.refreshTeam(M1, true);
        settle();
        assertThat(member.position()).isEqualTo(leader.position());
        assertThat(count(TeamFollowResult.REGROUPED)).isEqualTo(1);
    }

    @Test
    void 同一实例单飞_提示标脏丢弃旧结果_同epoch转让按最新队长跟随() {
        enter(LEADER, map1);
        ScenePlayer member = enter(M1, map2);
        ScenePlayer newLeader = enter(M2, map1b);
        settle();
        team(LEADER, LEADER, M1, M2);
        readLog.clear();
        world.refreshTeam(M1, true);
        completeReads(); // 旧投影已读完，逻辑线程尚未应用。
        team(M2, LEADER, M1, M2); // team id / membership epoch 不变，只有队长变。
        world.refreshTeam(M1, false);
        world.refreshTeam(M1, false);
        assertThat(readLog).containsExactly(M1);
        runLogic();
        assertThat(member.teamId()).as("标脏的旧结果不能先更新 AOI 缓存").isZero();
        assertThat(readLog).containsExactly(M1, M1);
        settle();
        assertThat(member.scene()).isSameAs(newLeader.scene());
        assertThat(count(TeamFollowResult.FOLLOWED)).isEqualTo(1);
    }

    @Test
    void 离队后的旧epoch和键缺失都不能恢复旧队友优先级或跟随() {
        team(LEADER, LEADER, M1);
        ScenePlayer leader = enter(LEADER, map1);
        ScenePlayer member = enter(M1, map1);
        settle();
        TeamMembership old = memberships.get(M1);
        memberships.put(M1, new TeamMembership(0, 6, false, null));
        world.refreshTeam(M1, false);
        settle();
        Vec3 far = leader.position().plus(new Vec3(50, 0, 0));
        world.teleportWithinScene(member, far, null, TeleportReason.ADMIN);
        memberships.put(M1, old);
        world.refreshTeam(M1, true);
        settle();
        memberships.remove(M1);
        world.refreshTeam(M1, true);
        settle();
        assertThat(member.teamId()).isZero();
        assertThat(member.position()).isEqualTo(far);
        assertThat(count(TeamFollowResult.STALE)).isEqualTo(2);
        assertThat(count(TeamFollowResult.REGROUPED)).isZero();
    }

    @Test
    void 等待队长强读时自己收到离队提示_旧归队决定失效() {
        enter(LEADER, map1);
        ScenePlayer member = enter(M1, map2);
        settle();
        team(LEADER, LEADER, M1);
        world.refreshTeam(M1, true);
        completeReads();
        runLogic();
        assertThat(pendingReads).extracting(PendingRead::playerId).containsExactly(LEADER);
        memberships.put(M1, new TeamMembership(0, 6, false, null));
        world.refreshTeam(M1, false);
        settle();
        assertThat(member.teamId()).isZero();
        assertThat(member.scene()).isSameAs(map2);
        assertThat(count(TeamFollowResult.FOLLOWED)).isZero();
    }

    @Test
    void 等待队长补读期间战斗锁出现_重新读取自己后拒绝跟随() {
        var locked = new java.util.concurrent.atomic.AtomicBoolean();
        SceneMetrics metrics = new SceneMetrics(meters);
        world = newWorld(new TeamFollowService(this::read,
                id -> CompletableFuture.completedFuture(id == M1 && locked.get()), logic, metrics), metrics);
        map1 = world.createScene(1);
        map2 = world.createScene(2);
        enter(LEADER, map1);
        ScenePlayer member = enter(M1, map2);
        settle();
        team(LEADER, LEADER, M1);
        readLog.clear();
        world.refreshTeam(M1, true);
        completeReads();
        runLogic();
        assertThat(pendingReads).extracting(PendingRead::playerId).containsExactly(LEADER);
        locked.set(true);
        settle();
        assertThat(member.scene()).isSameAs(map2);
        assertThat(readLog).containsExactly(M1, LEADER, M1);
        assertThat(count(TeamFollowResult.BATTLE_LOCK)).isEqualTo(1);
        assertThat(count(TeamFollowResult.FOLLOWED)).isZero();
    }

    @Test
    void 零epoch与超过5人和重复成员投影拒绝_不能建立队友提示() {
        long zeroEpoch = 21, oversized = 22, duplicate = 23;
        TeamInfo base = TeamInfo.newBuilder().setTeamId(TEAM).setLeaderId(LEADER).addMembers(LEADER).build();
        memberships.put(zeroEpoch, new TeamMembership(TEAM, 0, false, base.toBuilder().addMembers(zeroEpoch).build()));
        memberships.put(oversized, new TeamMembership(TEAM, 1, false,
                base.toBuilder().addMembers(oversized).addMembers(31).addMembers(32).addMembers(33).addMembers(34).build()));
        memberships.put(duplicate, new TeamMembership(TEAM, 1, false,
                base.toBuilder().addMembers(duplicate).addMembers(duplicate).build()));
        for (long id : List.of(zeroEpoch, oversized, duplicate)) enter(id, map1);
        settle();
        for (long id : List.of(zeroEpoch, oversized, duplicate)) {
            assertThat(world.playerById(id).teamMembershipKnown()).isFalse();
            assertThat(world.playerById(id).teamId()).isZero();
        }
        assertThat(count(TeamFollowResult.PROJECTION_MISSING)).isEqualTo(3);
    }

    // ------------------------------------------------------------------ 主世界频道的排空（批次 5.1，scene-channels-spec §4.13）

    private static final long L1 = 0x8000_0000_0000_0B01L;
    private static final long L1B = 0x8000_0000_0000_0B02L;
    private static final long L1C = 0x8000_0000_0000_0B03L;
    private static final long M2S = 0x8000_0000_0000_0B04L;

    private static WorldChannel channel(long sceneId, int configId, ChannelState state) {
        return WorldChannel.newBuilder().setSceneId(sceneId).setSceneConfigId(configId).setNodeId(1).setState(state)
                .setKind(ChannelKind.CHANNEL_KIND_WORLD).build();
    }

    private ScenePlayer enterChannel(long playerId, long sceneId) {
        int session = nextSession++;
        repo.putNewPlayer(playerId, 1);
        world.onPlayerEnter(LINK, PlayerEnter.newBuilder().setSessionId(session).setPlayerId(playerId)
                .setSceneId(sceneId).setOwnerEpoch(1).build());
        repo.completeAll();
        return world.playerById(playerId);
    }

    @Test
    void 队长所在频道在排空_不跟进去_队长被改派后扇出把队员收拢到新频道() {
        // 计划接管场景：setUp 里本地自建的三个空场景不在计划里，转排空后立即销毁
        world.applyChannelPlan(1, List.of(channel(L1, 1, ChannelState.CHANNEL_ACTIVE),
                channel(M2S, 2, ChannelState.CHANNEL_ACTIVE)));
        team(LEADER, LEADER, M1);
        enterChannel(LEADER, L1);
        settle();
        // 本节点没有别的图 1 频道、默认大世界就是图 1：队长原地不动（blocked）
        world.applyChannelPlan(2, List.of(channel(L1, 1, ChannelState.CHANNEL_DRAINING),
                channel(M2S, 2, ChannelState.CHANNEL_ACTIVE)));
        assertThat(sceneOf(LEADER).sceneId()).isEqualTo(L1);

        enterChannel(M1, M2S);
        settle();

        assertThat(sceneOf(M1).sceneId()).as("不跟进排空中的频道（基线会跟进，B5）").isEqualTo(M2S);
        assertThat(count(TeamFollowResult.LEADER_SCENE_DRAINING)).isEqualTo(1);

        world.applyChannelPlan(3, List.of(channel(L1, 1, ChannelState.CHANNEL_DRAINING),
                channel(L1B, 1, ChannelState.CHANNEL_ACTIVE), channel(M2S, 2, ChannelState.CHANNEL_ACTIVE)));
        assertThat(sceneOf(LEADER).sceneId()).as("应用计划后立即改派").isEqualTo(L1B);
        settle();

        assertThat(sceneOf(M1).sceneId()).as("队长改派后以「自己进场」扇出，队员跟到新频道").isEqualTo(L1B);
        assertThat(count(TeamFollowResult.FOLLOWED)).isEqualTo(1);
        assertThat(count(TeamFollowResult.LEADER_SCENE_DRAINING)).isEqualTo(1);
    }

    @Test
    void 同一排空频道里的队伍_被改派到不同兄弟后收拢到队长那里_不被拉回排空频道() {
        world.applyChannelPlan(1, List.of(channel(L1, 1, ChannelState.CHANNEL_ACTIVE),
                channel(L1B, 1, ChannelState.CHANNEL_ACTIVE), channel(L1C, 1, ChannelState.CHANNEL_ACTIVE)));
        team(LEADER, LEADER, M1);
        enterChannel(LEADER, L1);
        enterChannel(M1, L1);
        settle();

        // 队长先进场先被改派：L1B、L1C 都空，并列取号小的 L1B；队员去更空的 L1C
        world.applyChannelPlan(2, List.of(channel(L1, 1, ChannelState.CHANNEL_DRAINING),
                channel(L1B, 1, ChannelState.CHANNEL_ACTIVE), channel(L1C, 1, ChannelState.CHANNEL_ACTIVE)));
        assertThat(sceneOf(LEADER).sceneId()).isEqualTo(L1B);
        assertThat(sceneOf(M1).sceneId()).isEqualTo(L1C);
        settle();

        assertThat(sceneOf(LEADER).sceneId()).isEqualTo(L1B);
        assertThat(sceneOf(M1).sceneId()).isEqualTo(L1B);
        assertThat(world.sceneEntries()).extracting(e -> e.getSceneId()).containsExactlyInAnyOrder(L1B, L1C);
        assertThat(count(TeamFollowResult.LEADER_SCENE_DRAINING)).isZero();
    }

    @Test
    void 队长进镜像_本节点队员跟进同一个镜像_取号或换图在途的队员跳过() {
        // 批次 5.3（dungeon-mirror-spec §6.7、§12.2 第 12 条）：同基线，同节点队员按队长所在的场景实例跟进镜像（player_team.cpp:442-491）
        team(LEADER, LEADER, M1, M2);
        ScenePlayer leader = enter(LEADER, map1);
        enter(M1, map1);
        ScenePlayer m2 = enter(M2, map1);
        settle();
        WorldTestAccess.startResolving(m2);
        Scene mirror = world.createInstance(com.game.scene.world.InstanceSpec.mirror(0x8000_0000_0000_5001L, 1,
                map1.sceneId(), 1, LEADER));
        assertThat(mirror).isNotNull();

        world.switchScene(leader, mirror);
        settle();

        assertThat(sceneOf(LEADER)).isSameAs(mirror);
        assertThat(sceneOf(M1)).as("精确到镜像实例，不是同图的频道").isSameAs(mirror);
        assertThat(sceneOf(M2)).as("在途的不跟").isSameAs(map1);
        assertThat(count(TeamFollowResult.SWITCHING)).isEqualTo(1);
        assertThat(mirror.info().getCreatorsMap()).as("跟进的人不改 creators").containsOnlyKeys(LEADER);
    }
}
