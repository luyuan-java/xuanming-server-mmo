package com.game.scene.team;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.game.scene.team.TeamFollowFormation.BroadcastState;
import com.game.scene.team.TeamFollowFormation.Member;
import com.game.scene.team.TeamFollowFormation.Step;
import com.game.scene.team.TeamFollowTrail.WalkableCheck;
import com.game.scene.world.Vec3;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 组队跟随纯逻辑（主仓 {@code cpp/tests/aoi_test/team_follow_formation_test.cpp}，同一批用例与期望值）：
 * 只驱动轨迹与队形，可走性用桩注入。20 FPS，队长每帧走 0.45 米（9 米/秒）。
 */
class TeamFollowFormationTest {

    private static final double DT = 0.05;
    private static final double WALK_STEP = 0.45;
    private static final double MAX_STEP = TeamFollowFormation.CATCH_UP_SPEED * DT;
    private static final long FIRST = 100;
    /** 拐角、发夹、补位的期望坐标按间距 1.4 手算；生产间距由直走那条覆盖。 */
    private static final double SPACING = 1.4;

    // ================================================================== 一直走：同动作、同间隔

    @Test
    void 直走时每名队员每帧走的路和队长一样多() {
        TeamFollowFormation formation = columnAt20(4, TeamFollowFormation.DEFAULT_SPACING);
        List<List<Step>> frames = walkLeader(formation, at(20, 0), at(29, 0));
        assertThat(frames).hasSize(20).allSatisfy(steps -> assertThat(steps).hasSize(4).allSatisfy(step -> {
            assertThat(step.placed()).isFalse();
            assertThat(step.suspended()).isFalse();
            assertThat(step.moved()).isCloseTo(WALK_STEP, within(1e-6));
        }));
        for (int rank = 0; rank < 4; rank++) {
            assertAt(memberPosition(formation, FIRST + rank), 29 - TeamFollowFormation.DEFAULT_SPACING * (rank + 1), 0);
        }
    }

    @Test
    void 队长停下和起步的那一帧_队员同一帧停下和起步() {
        TeamFollowFormation formation = columnAt20(4, SPACING);
        walkLeader(formation, at(20, 0), at(24.5, 0));
        for (int i = 0; i < 5; i++) {
            assertThat(tick(formation, at(24.5, 0))).allSatisfy(step -> assertThat(step.moved()).isCloseTo(0, within(1e-9)));
        }
        for (int rank = 0; rank < 4; rank++) {
            assertAt(memberPosition(formation, FIRST + rank), 24.5 - SPACING * (rank + 1), 0);
        }
        assertThat(tick(formation, at(24.5 + WALK_STEP, 0))).hasSize(4)
                .allSatisfy(step -> assertThat(step.moved()).isCloseTo(WALK_STEP, within(1e-6)));
    }

    @Test
    void 队员在队长拐弯的地方拐弯_不抄近路() {
        TeamFollowFormation formation = columnAt20(4, SPACING);
        for (List<Step> steps : walkLeader(formation, at(20, 0), at(20, 5.4))) {
            assertThat(steps).allMatch(step -> {
                Vec3 p = step.position();
                return Math.abs(p.y()) < 1e-6 && p.x() <= 20 + 1e-6 || Math.abs(p.x() - 20) < 1e-6 && p.y() >= -1e-6;
            });
        }
        assertAt(memberPosition(formation, FIRST), 20, 4.0);
        assertAt(memberPosition(formation, FIRST + 1), 20, 2.6);
        assertAt(memberPosition(formation, FIRST + 2), 20, 1.2);
        assertAt(memberPosition(formation, FIRST + 3), 19.8, 0);
    }

    // ================================================================== 队长原地小范围来回走、掉头

    @Test
    void 队长在队伍前面来回晃_谁也不动_轨迹不越积越长() {
        TeamFollowFormation formation = columnAt20(4, SPACING);
        int pointsBefore = formation.trail().pointCount();
        for (int cycle = 0; cycle < 10; cycle++) {
            double back = cycle % 2 == 0 ? 1.0 : 0.8;
            List<List<Step>> frames = new ArrayList<>(walkLeader(formation, at(20, 0), at(20 - back, 0)));
            frames.addAll(walkLeader(formation, at(20 - back, 0), at(20, 0)));
            assertThat(frames).allSatisfy(steps -> assertThat(steps)
                    .allSatisfy(step -> assertThat(step.moved()).isCloseTo(0, within(1e-6))));
        }
        for (int rank = 0; rank < 4; rank++) {
            assertAt(memberPosition(formation, FIRST + rank), 20 - SPACING * (rank + 1), 0);
        }
        assertThat(formation.trail().pointCount()).isLessThanOrEqualTo(pointsBefore + 3);

        walkLeader(formation, at(20, 0), at(23.6, 0));
        for (int rank = 0; rank < 4; rank++) {
            assertAt(memberPosition(formation, FIRST + rank), 23.6 - SPACING * (rank + 1), 0);
        }
    }

    @Test
    void 队长横着来回晃_队伍只被带动第一下() {
        TeamFollowFormation formation = columnAt20(2, SPACING);
        double movedFirst = 0;
        for (List<Step> steps : walkLeader(formation, at(20, 0), at(20, 1))) {
            movedFirst += steps.getFirst().moved();
        }
        assertThat(movedFirst).as("看上去和真的拐弯一样").isCloseTo(1.0, within(1e-6));

        double movedLater = 0;
        for (int cycle = 0; cycle < 5; cycle++) {
            List<List<Step>> frames = new ArrayList<>(walkLeader(formation, at(20, 1), at(20, -1)));
            frames.addAll(walkLeader(formation, at(20, -1), at(20, 1)));
            for (List<Step> steps : frames) {
                movedLater += steps.get(0).moved() + steps.get(1).moved();
            }
        }
        assertThat(movedLater).isLessThan(0.05);
        assertAt(memberPosition(formation, FIRST), 19.6, 0);
    }

    @Test
    void 队长真掉头穿过队伍_队员走到折返点再掉头_顺序不变() {
        TeamFollowFormation formation = columnAt20(4, SPACING);
        for (List<Step> steps : walkLeader(formation, at(20, 0), at(10, 0))) {
            assertThat(steps).allSatisfy(step -> {
                assertThat(step.moved()).isNotNegative();
                assertThat(step.position().y()).isCloseTo(0, within(1e-6));
            });
        }
        for (int rank = 0; rank < 4; rank++) {
            assertAt(memberPosition(formation, FIRST + rank), 10 + SPACING * (rank + 1), 0);
        }
    }

    // ================================================================== 加入、离开、暂停

    @Test
    void 新来的走到队尾停在一个间距之后_前面的人不动() {
        TeamFollowFormation formation = columnAt20(2, SPACING);
        long newcomer = FIRST + 9;
        assertThat(formation.rankFor(3, newcomer)).isEqualTo(2);
        formation.trimTailForNewcomer(2);
        assertAt(formation.trail().tail(), 20 - 3 * SPACING, 0);
        formation.trail().prependPath(List.of(at(16, 2), formation.trail().tail()));
        assertThat(formation.add(new Member(newcomer, 3, formation.trail().tailOdo()))).isTrue();

        for (int i = 0; i < 10; i++) {
            List<Step> steps = tick(formation, at(20, 0));
            assertThat(steps.get(0).moved()).isCloseTo(0, within(1e-9));
            assertThat(steps.get(1).moved()).isCloseTo(0, within(1e-9));
            assertThat(steps.get(2).moved()).isLessThanOrEqualTo(TeamFollowFormation.CATCH_UP_SPEED * DT + 1e-9);
        }
        assertAt(memberPosition(formation, newcomer), 15.8, 0);
    }

    @Test
    void 新来的比槽位离队长还近_原地等队长走远_不往后退() {
        TeamFollowFormation formation = new TeamFollowFormation(at(0, 0), SPACING);
        formation.trimTailForNewcomer(0);
        formation.trail().prependPath(List.of(at(0.8, 0.3), at(0, 0)));
        assertThat(formation.add(new Member(FIRST, 0, formation.trail().tailOdo()))).isTrue();
        for (int i = 0; i < 5; i++) {
            assertThat(tick(formation, at(0, 0)).getFirst().moved()).isCloseTo(0, within(1e-9));
        }
        walkLeader(formation, at(0, 0), at(-3.6, 0));
        assertAt(memberPosition(formation, FIRST), -2.2, 0);
    }

    @Test
    void 前面的人离开_后面的人按追赶速度补位() {
        TeamFollowFormation formation = columnAt20(3, SPACING);
        assertThat(formation.remove(FIRST)).isTrue();
        for (int i = 0; i < 10; i++) {
            assertThat(tick(formation, at(20, 0))).allSatisfy(step -> assertThat(step.moved())
                    .isLessThanOrEqualTo(TeamFollowFormation.CATCH_UP_SPEED * DT + 1e-9));
        }
        assertAt(memberPosition(formation, FIRST + 1), 18.6, 0);
        assertAt(memberPosition(formation, FIRST + 2), 17.2, 0);
    }

    @Test
    void 暂停的人原地留着名次_落后太多不再为他留轨迹_恢复后直接放进槽位() {
        TeamFollowFormation formation = columnAt20(2, SPACING);
        formation.find(FIRST).suspended = true;
        walkLeader(formation, at(20, 0), at(25.4, 0));
        assertAt(memberPosition(formation, FIRST), 18.6, 0);
        assertAt(memberPosition(formation, FIRST + 1), 22.6, 0);

        walkLeader(formation, at(25.4, 0), at(50, 0));
        assertThat(formation.find(FIRST).needsPlacement).isTrue();
        assertThat(formation.trail().tailOdo())
                .isGreaterThanOrEqualTo(formation.trail().headOdo() - TeamFollowFormation.MAX_LAG - 2 * SPACING);

        formation.find(FIRST).suspended = false;
        List<Step> steps = tick(formation, at(50, 0));
        assertThat(steps).hasSize(2);
        assertThat(steps.getFirst().placed()).isTrue();
        assertAt(steps.getFirst().position(), 48.6, 0);
    }

    @Test
    void 名次按入队顺序不按到达先后_队长之外最多四人() {
        TeamFollowFormation formation = new TeamFollowFormation(at(0, 0));
        Member early = new Member(9, 2, 0);
        assertThat(formation.add(new Member(7, 3, 0))).isTrue();
        assertThat(formation.add(early)).isTrue();
        assertThat(formation.rankOf(9)).hasValue(0);
        assertThat(formation.rankOf(7)).hasValue(1);
        assertThat(formation.add(early)).as("同一个人不能进两次").isFalse();
        assertThat(formation.add(new Member(20, 20, 0))).isTrue();
        assertThat(formation.add(new Member(21, 21, 0))).isTrue();
        assertThat(formation.add(new Member(30, 0, 0))).isFalse();
    }

    @Test
    void 走很远_轨迹长度有上限() {
        TeamFollowFormation formation = columnAt20(4, SPACING);
        Vec3 from = at(20, 0);
        for (int leg = 0; leg < 100; leg++) {
            Vec3 to = at(from.x() + 10, leg % 2 == 0 ? 6 : 0);
            walkLeader(formation, from, to);
            from = to;
        }
        assertThat(formation.trail().pointCount()).isLessThanOrEqualTo(40);
        assertThat(formation.trail().headOdo() - formation.trail().tailOdo()).isGreaterThanOrEqualTo(4 * SPACING);
    }

    /** +X 方向的右法向是 (0, -1)，所以负侧移在 +Y。 */
    @Test
    void 雁行与五行左右展开_窄道里收回队长走过的中线() {
        TeamFollowFormation formation = teamAtLeader(TeamFollowFormation.Style.ECHELON);
        assertLateral(spread(formation, 0, 60, WalkableCheck.ALWAYS), 2.0, -2.0, 3.6, -3.6);
        formation.setStyle(TeamFollowFormation.Style.WUXING);
        assertLateral(spread(formation, 15, 20, WalkableCheck.ALWAYS), 2.4, -2.4, 0, 0);
        WalkableCheck narrow = (from, to) -> Math.abs(to.y()) <= 0.5;
        assertLateral(spread(formation, 20, 20, narrow), 0, 0, 0, 0);
    }

    /** 队长拐直角弯时槽位一两帧就甩到弯的另一侧，人不能跟着甩：每帧实际挪动不超过上限，也不倒着走。 */
    @Test
    void 队长拐直角弯_三种阵型谁都不会一帧甩过去() {
        for (TeamFollowFormation.Style style : TeamFollowFormation.Style.values()) {
            for (int turn : new int[]{1, -1}) { // 左转、右转
                for (int phase = 0; phase < 9; phase++) { // 拐角落在队长一步里的不同位置
                    double cornerX = 20 + 0.05 * phase;
                    TeamFollowFormation formation = teamAtLeader(style);
                    List<Vec3> positions = Collections.nCopies(4, at(0, 0));
                    for (int frame = 1; frame <= 140; frame++) {
                        double walked = WALK_STEP * frame;
                        double[] cursors = formation.members().stream().mapToDouble(member -> member.cursorOdo).toArray();
                        List<Step> steps = tick(formation,
                                walked <= cornerX ? at(walked, 0) : at(cornerX, turn * (walked - cornerX)));
                        for (int rank = 0; rank < 4; rank++) {
                            String where = "%s turn=%d phase=%d frame=%d rank=%d".formatted(style, turn, phase, frame, rank);
                            Vec3 from = positions.get(rank);
                            Vec3 to = steps.get(rank).position();
                            assertThat(steps.get(rank).placed()).as(where).isFalse();
                            assertThat(from.horizontalDistance(to)).as(where).isLessThanOrEqualTo(MAX_STEP + 1e-9);
                            Vec3 trailFrom = formation.trail().pointAt(cursors[rank]);
                            Vec3 trailTo = formation.trail().pointAt(formation.members().get(rank).cursorOdo);
                            assertThat((to.x() - from.x()) * (trailTo.x() - trailFrom.x())
                                    + (to.y() - from.y()) * (trailTo.y() - trailFrom.y()))
                                    .as("弯内侧的人原地等槽位过来，不倒着走 " + where).isGreaterThanOrEqualTo(-1e-9);
                        }
                        positions = steps.stream().map(Step::position).toList();
                    }
                    for (int rank = 0; rank < 4; rank++) {
                        Vec3 slot = formation.slotPosition(rank, WalkableCheck.ALWAYS);
                        assertAt(positions.get(rank), slot.x(), slot.y());
                    }
                }
            }
        }
    }

    /** 墙上只有 1 米宽的门：侧翼收到队长走过的路上穿门，过了门再一步步走回翼位，不穿墙也不横跳。 */
    @Test
    void 侧翼穿门时收拢_过了门再走回翼位() {
        // x=20 处一道没有厚度的墙，只有 |y| <= 0.5 能过
        WalkableCheck doorway = (from, to) -> (from.x() < 20) == (to.x() < 20)
                || Math.abs(from.y() + (to.y() - from.y()) * (20 - from.x()) / (to.x() - from.x())) <= 0.5;
        for (TeamFollowFormation.Style style : List.of(TeamFollowFormation.Style.ECHELON, TeamFollowFormation.Style.WUXING)) {
            TeamFollowFormation formation = teamAtLeader(style);
            List<Vec3> positions = Collections.nCopies(4, at(0, 0));
            for (int frame = 1; frame <= 140; frame++) {
                List<Step> steps = formation.tick(at(WALK_STEP * frame, 0), DT, doorway);
                for (int rank = 0; rank < 4; rank++) {
                    String where = "%s frame=%d rank=%d".formatted(style, frame, rank);
                    Vec3 to = steps.get(rank).position();
                    assertThat(steps.get(rank).placed()).as(where).isFalse();
                    assertThat(doorway.walkable(positions.get(rank), to)).as("没有穿墙 " + where).isTrue();
                    assertThat(positions.get(rank).horizontalDistance(to)).as(where).isLessThanOrEqualTo(MAX_STEP + 1e-9);
                }
                positions = steps.stream().map(Step::position).toList();
            }
            for (int rank = 0; rank < 4; rank++) {
                assertAt(positions.get(rank), 63 - formation.slotLag(rank), -formation.targetLateral(rank));
            }
        }
    }

    // ================================================================== 轨迹本身

    @Test
    void 捷径不可走时不剪_轨迹折成发夹() {
        TeamFollowTrail blocked = trail(at(0, 0), at(0.45, 0), at(0.9, 0));
        blocked.feed(at(0.6, 0), -Double.MAX_VALUE, (from, to) -> false);
        assertThat(blocked.headOdo()).isCloseTo(1.2, within(1e-9));

        TeamFollowTrail rewound = trail(at(0, 0), at(0.45, 0), at(0.9, 0));
        rewound.feed(at(0.6, 0), -Double.MAX_VALUE, WalkableCheck.ALWAYS);
        assertThat(rewound.headOdo()).isCloseTo(0.6, within(1e-9));
    }

    @Test
    void 回收不越过队员站的地方() {
        TeamFollowTrail trail = trail(at(0, 0), at(0.45, 0), at(0.9, 0), at(1.35, 0), at(1.8, 0));
        trail.feed(at(1.35, 0), 1.2, WalkableCheck.ALWAYS);
        assertThat(trail.headOdo()).isCloseTo(1.35, within(1e-9));
        trail.feed(at(0.9, 0), 1.2, WalkableCheck.ALWAYS);
        assertAt(trail.pointAt(1.2), 1.2, 0);
        assertAt(trail.head(), 0.9, 0);
        assertThat(trail.headOdo()).isCloseTo(1.5, within(1e-9));
    }

    /** 只在队长脚下 4 米的一段里找回收点：绕一大圈回到远处走过的地方不算来回走。 */
    @Test
    void 离头部四米以外的旧路不参与回收() {
        TeamFollowTrail near = trail(at(0, 0), at(3, 0), at(3, 0.9));
        near.feed(at(0.5, 0.5), -Double.MAX_VALUE, WalkableCheck.ALWAYS);
        assertThat(near.headOdo()).as("轨迹全长 3.9，回到起点附近：剪掉整圈").isCloseTo(1.0, within(1e-9));
        TeamFollowTrail far = trail(at(0, 0), at(3, 0), at(3, 3));
        far.feed(at(0.5, 0.5), -Double.MAX_VALUE, WalkableCheck.ALWAYS);
        assertThat(far.headOdo()).as("那一段已在 4 米以外").isGreaterThan(6);
    }

    @Test
    void 按里程取点夹在头尾之间_就近里程找最近的一段() {
        TeamFollowTrail trail = trail(at(0, 0), at(2, 0), at(2, 2));
        assertAt(trail.pointAt(1), 1, 0);
        assertAt(trail.pointAt(2), 2, 0);
        assertAt(trail.pointAt(3), 2, 1);
        assertAt(trail.pointAt(-5), 0, 0);
        assertAt(trail.pointAt(99), 2, 2);
        assertThat(trail.nearestOdo(at(2.3, 1.5), 0.5).orElseThrow()).isCloseTo(3.5, within(1e-9));
        assertThat(trail.nearestOdo(at(5, 5), 0.5)).isEmpty();
    }

    @Test
    void 剪尾后接上一段路_里程仍然严格递增() {
        TeamFollowTrail trail = new TeamFollowTrail(at(0, 0));
        for (int i = 1; i <= 10; i++) {
            trail.feed(at(0.5 * i, 0), -Double.MAX_VALUE, WalkableCheck.ALWAYS);
        }
        trail.trimTailTo(2.25);
        assertThat(trail.tailOdo()).isCloseTo(2.25, within(1e-9));
        assertAt(trail.tail(), 2.25, 0);
        trail.prependPath(List.of(at(2.25, 3), at(2.25, 1), trail.tail()));
        assertAt(trail.tail(), 2.25, 3);
        assertThat(trail.tailOdo()).isCloseTo(2.25 - 3, within(1e-9));
        assertAt(trail.pointAt(trail.tailOdo() + 1.5), 2.25, 1.5);
        assertThat(trail.headOdo()).isCloseTo(5, within(1e-9));
    }

    // ================================================================== 广播节流

    @Test
    void 起步停步拐弯变速和每250毫秒发一次_匀速直走不发() {
        BroadcastState still = new BroadcastState(false, 0, 0);
        BroadcastState east = new BroadcastState(true, 9, 0);
        assertThat(TeamFollowFormation.shouldBroadcast(still, east, 1)).as("起步").isTrue();
        assertThat(TeamFollowFormation.shouldBroadcast(east, still, 1)).as("停步").isTrue();
        assertThat(TeamFollowFormation.shouldBroadcast(still, still, 100)).isFalse();
        assertThat(TeamFollowFormation.shouldBroadcast(east, east, 1)).isFalse();
        assertThat(TeamFollowFormation.shouldBroadcast(east, east, TeamFollowFormation.BROADCAST_INTERVAL_FRAMES)).isTrue();
        assertThat(TeamFollowFormation.shouldBroadcast(east, heading(30), 1)).as("拐弯").isTrue();
        assertThat(TeamFollowFormation.shouldBroadcast(east, heading(10), 1)).isFalse();
        assertThat(TeamFollowFormation.shouldBroadcast(east, new BroadcastState(true, 10.8, 0), 1)).as("追赶时变速").isTrue();
        assertThat(TeamFollowFormation.shouldBroadcast(east, new BroadcastState(true, 9.5, 0), 1)).isFalse();
    }

    // ================================================================== 小工具

    private static Vec3 at(double x, double y) {
        return new Vec3(x, y, 0);
    }

    private static void assertAt(Vec3 actual, double x, double y) {
        assertThat(actual.x()).isCloseTo(x, within(1e-6));
        assertThat(actual.y()).isCloseTo(y, within(1e-6));
    }

    private static void assertLateral(List<Step> steps, double... expectedY) {
        assertThat(steps).hasSize(expectedY.length);
        for (int i = 0; i < expectedY.length; i++) {
            assertThat(steps.get(i).position().y()).isCloseTo(expectedY[i], within(1e-6));
        }
    }

    private static BroadcastState heading(double degrees) {
        double radians = Math.toRadians(degrees);
        return new BroadcastState(true, 9 * Math.cos(radians), 9 * Math.sin(radians));
    }

    private static TeamFollowTrail trail(Vec3 start, Vec3... points) {
        TeamFollowTrail trail = new TeamFollowTrail(start);
        for (Vec3 point : points) {
            trail.feed(point, -Double.MAX_VALUE, WalkableCheck.ALWAYS);
        }
        return trail;
    }

    private static List<Step> tick(TeamFollowFormation formation, Vec3 leader) {
        return formation.tick(leader, DT, WalkableCheck.ALWAYS);
    }

    private static Vec3 memberPosition(TeamFollowFormation formation, long playerId) {
        return formation.trail().pointAt(formation.find(playerId).cursorOdo);
    }

    /** 已经排好队的队形：队长从 (0,0) 沿 +x 走到 (20,0)，第 k 名在他身后 (k+1) 个间距。 */
    private static TeamFollowFormation columnAt20(int members, double spacing) {
        TeamFollowFormation formation = new TeamFollowFormation(at(0, 0), spacing);
        for (int i = 1; i <= 40; i++) {
            tick(formation, at(0.5 * i, 0));
        }
        for (int rank = 0; rank < members; rank++) {
            assertThat(formation.add(new Member(FIRST + rank, rank + 1, formation.slotOdo(rank)))).isTrue();
        }
        return formation;
    }

    /** 队长从 from 直线走到 to，每帧 {@link #WALK_STEP}（最后一步可短）；返回每帧的结果。 */
    private static List<List<Step>> walkLeader(TeamFollowFormation formation, Vec3 from, Vec3 to) {
        double length = from.horizontalDistance(to);
        int count = (int) Math.ceil(length / WALK_STEP - 1e-9);
        List<List<Step>> frames = new ArrayList<>(count);
        for (int i = 1; i <= count; i++) {
            double t = Math.min(1.0, WALK_STEP * i / length);
            frames.add(tick(formation, at(from.x() + (to.x() - from.x()) * t, from.y() + (to.y() - from.y()) * t)));
        }
        return frames;
    }

    /** 四名队员和队长一起站在 (0,0)，按生产间距。 */
    private static TeamFollowFormation teamAtLeader(TeamFollowFormation.Style style) {
        TeamFollowFormation formation = new TeamFollowFormation(at(0, 0), TeamFollowFormation.DEFAULT_SPACING, style);
        for (int i = 0; i < 4; i++) {
            assertThat(formation.add(new Member(FIRST + i, i + 1, 0))).isTrue();
        }
        return formation;
    }

    /** 队长从 fromX 沿 +x 每帧走 0.25 米；返回最后一帧，途中谁一帧都不许挪得比上限远。 */
    private static List<Step> spread(TeamFollowFormation formation, double fromX, int frames, WalkableCheck walkable) {
        List<Step> steps = List.of();
        for (int i = 1; i <= frames; i++) {
            steps = formation.tick(at(fromX + 0.25 * i, 0), 0.1, walkable);
            assertThat(steps).allMatch(step -> step.moved() <= TeamFollowFormation.CATCH_UP_SPEED * 0.1 + 1e-9);
        }
        return steps;
    }
}
