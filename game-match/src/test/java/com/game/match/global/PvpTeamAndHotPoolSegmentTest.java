package com.game.match.global;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.common.workshard.WorkShard;
import com.game.match.global.PoolSegmentPlanner.Role;
import com.game.match.global.PoolSegmentPlanner.Segment;
import com.game.match.global.PoolSegmentPlanner.Window;
import com.game.match.global.PvpTeamMatchPlanner.MatchPlan;
import com.game.match.global.PvpTeamMatchPlanner.Unit;
import com.game.match.ranked.PlayModeCatalog.Pool;
import com.game.match.support.MatchModes;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 人数档真人对战的计分组排（{@link PvpTeamMatchPlanner}）与全服匹配队列的分段（{@link PoolSegmentPlanner}）。 */
class PvpTeamAndHotPoolSegmentTest {

    @Test
    void 队伍分加成_车队对等曲线_分边最优化与提交点极差复核() {
        long now = 100_000L;
        long bonus = PvpTeamMatchPlanner.DEFAULT_TEAM_BONUS_CENTI; // +25 分/多一人
        long step = PvpTeamMatchPlanner.DEFAULT_PREMADE_STEP_MS;   // 10s

        // 1. 队伍分 = 成员平均分 + (size - 1) * 2500
        Unit threeStack = new Unit("u3", 3, 150_000L, now - 20_000L, List.of(1L, 2L, 3L));
        assertThat(threeStack.teamRatingCenti(bonus)).isEqualTo(155_000L);

        // 2. 3V3 车队对等：3 人车队 vs 3 名单排（diff = 2）
        //    单排仅等 5 秒 -> allowedDiff = 1 + 5000/10000 = 1 < 2 -> 拒绝成局
        Unit s1Early = new Unit("s1", 1, 154_000L, now - 5_000L, List.of(4L));
        Unit s2Early = new Unit("s2", 1, 154_500L, now - 5_000L, List.of(5L));
        Unit s3Early = new Unit("s3", 1, 155_000L, now - 5_000L, List.of(6L));
        assertThat(PvpTeamMatchPlanner.planMatch(3, threeStack, List.of(s1Early, s2Early, s3Early),
                now, bonus, step, w -> 20_000L)).isEmpty();

        //    单排均等满 10 秒 -> allowedDiff = 1 + 10000/10000 = 2 >= 2 -> 允许成局且 3 人车队不可拆保持同侧
        Unit s1Ready = new Unit("s1", 1, 154_000L, now - 10_000L, List.of(4L));
        Unit s2Ready = new Unit("s2", 1, 154_500L, now - 12_000L, List.of(5L));
        Unit s3Ready = new Unit("s3", 1, 155_000L, now - 15_000L, List.of(6L));
        MatchPlan plan = PvpTeamMatchPlanner.planMatch(3, threeStack, List.of(s1Ready, s2Ready, s3Ready),
                now, bonus, step, w -> 20_000L).orElseThrow();
        assertThat(plan.premadeDiff()).isEqualTo(2);
        var teams = plan.memberTeams();
        assertThat(teams.get(1L)).isEqualTo(teams.get(2L)).isEqualTo(teams.get(3L));
        assertThat(teams.get(4L)).isNotEqualTo(teams.get(1L));

        // 3. 2V2 车队对等 diff <= 1 立即可成（2人队 vs 2单排，diff=1，等 0 秒即成）
        Unit twoStack = new Unit("u2", 2, 150_000L, now, List.of(10L, 11L));
        Unit soloA = new Unit("sa", 1, 152_000L, now, List.of(12L));
        Unit soloB = new Unit("sb", 1, 153_000L, now, List.of(13L));
        MatchPlan p2v2 = PvpTeamMatchPlanner.planMatch(2, twoStack, List.of(soloA, soloB),
                now, bonus, step, w -> 10_000L).orElseThrow();
        assertThat(p2v2.premadeDiff()).isEqualTo(1);

        // 4. 提交点极差复核：组内极差超出最长等待者容差被拒
        Unit high = new Unit("hi", 1, 180_000L, now - 1_000L, List.of(20L));
        Unit low = new Unit("lo", 1, 150_000L, now - 5_000L, List.of(21L));
        assertThat(PvpTeamMatchPlanner.commitSpreadValid(List.of(high, low), now, bonus, w -> 10_000L)).isFalse();
        assertThat(PvpTeamMatchPlanner.commitSpreadValid(List.of(high, low), now, bonus, w -> 30_000L)).isTrue();
    }

    private static GlobalMatchProperties split(int crossSeconds, int mergeSeconds, GlobalMatchProperties.SubPool... rows) {
        return new GlobalMatchProperties(true, false, crossSeconds, 180, 120, "fixture-only-probe-key-00000000000", null, null, null, null,
                mergeSeconds, List.of(rows));
    }

    @Test
    void 子池配置越界拒启_没配的队列不拆() {
        var parties = new GlobalMatchProperties.SubPool(MatchModes.PVP_TEAM, 5, 4);
        for (int count : new int[] {0, 65}) {
            assertThatThrownBy(() -> split(30, 5, new GlobalMatchProperties.SubPool(MatchModes.PVP_TEAM, 5, count))).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> split(30, 30, parties)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> split(30, 5, parties, parties)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> split(30, 5, new GlobalMatchProperties.SubPool(MatchModes.PVE_SOLO, 1, 2))).isInstanceOf(IllegalArgumentException.class);
        assertThat(split(30, 5, parties).subPools(new Pool(MatchModes.PVP_TEAM, 5, 6))).isEqualTo(4);
        assertThat(split(30, 5, parties).subPools(new Pool(MatchModes.ONE_V_ONE, 1, 2))).isEqualTo(1);
    }

    @Test
    void 一条队列按机房分段再加跨机房一段_拆了子池的各管还没等满合并时长的() {
        Pool solo = new Pool(MatchModes.PVE_SOLO, 1, 1);
        Pool duel = new Pool(MatchModes.ONE_V_ONE, 1, 2);
        assertThat(PoolSegmentPlanner.segments(List.of(solo, duel), List.of(2, 1, 2, 0), pool -> 1)).extracting(Segment::key)
                .containsExactly("pool:4:1:1", "pool:3:1:2:region:1", "pool:3:1:2:region:2", "pool:3:1:2:cross");

        List<Segment> split = PoolSegmentPlanner.segments(List.of(duel), List.of(1), pool -> 2);
        assertThat(split).extracting(Segment::role).containsExactly(Role.REGION, Role.SUB, Role.SUB, Role.CROSS);
        assertThat(split).extracting(segment -> segment.window(100_000, 5_000, 30_000))
                .containsExactly(new Window(0, 95_000), new Window(95_000, 0), new Window(95_000, 0), new Window(0, 70_000));
        assertThat(split.getFirst().window(5_000, 5_000, 30_000)).as("还没有人等满合并时长").isNull();
        assertThat(split.getLast().window(30_000, 5_000, 30_000)).as("还没有人等满跨机房时长").isNull();
        assertThat(PoolSegmentPlanner.segments(List.of(duel), List.of(1), pool -> 1).getFirst().window(100_000, 5_000, 30_000)).isEqualTo(new Window(0, 0));
    }

    @Test
    void 两个副本分完全部段不重不漏_不在成员表的一段都不做_成员表为空时单副本全做() {
        List<Segment> segments = PoolSegmentPlanner.segments(List.of(new Pool(MatchModes.PVP_TEAM, 5, 6), new Pool(MatchModes.PVE_TEAM, 1, 5)),
                List.of(1, 2, 3), pool -> 4);
        List<String> members = List.of("match-1", "match-2");
        List<List<Segment>> owned = List.of("match-1", "match-2", "match-canary").stream()
                .map(self -> segments.stream().filter(segment -> membership(self, members).owns(segment.key())).toList()).toList();
        assertThat(owned.get(0)).isNotEmpty().doesNotContainAnyElementsOf(owned.get(1));
        assertThat(owned.get(1)).isNotEmpty();
        assertThat(owned.get(0).size() + owned.get(1).size()).isEqualTo(segments.size());
        assertThat(owned.get(2)).isEmpty();
        assertThat(segments).allMatch(segment -> membership("match-1", List.of()).owns(segment.key()));
    }

    private static WorkShard.Membership membership(String self, List<String> members) {
        WorkShard.Membership membership = new WorkShard.Membership(30_000L, () -> 1_700_000_000_000L);
        membership.setSelf(self);
        membership.updateMembers(members);
        return membership;
    }

    @Test
    void 读预算用完下一轮从停下的那一段接着读_后面的队列不会一直挨饿() {
        List<Segment> segments = PoolSegmentPlanner.segments(List.of(new Pool(MatchModes.ONE_V_ONE, 1, 2)), List.of(1, 2, 3, 4), pool -> 1);
        PoolSegmentPlanner.Rotation rotation = new PoolSegmentPlanner.Rotation();
        List<Segment> read = new ArrayList<>();
        assertThat(rotation.each(segments, () -> read.size() >= 2, read::add)).isEqualTo(1);
        assertThat(read).containsExactly(segments.get(0), segments.get(1));
        read.clear();
        rotation.each(segments, () -> read.size() >= 2, read::add);
        assertThat(read).as("上一轮读到一半的那段重读").containsExactly(segments.get(1), segments.get(2));
        read.clear();
        assertThat(rotation.each(segments, () -> false, read::add)).isEqualTo(segments.size());
        assertThat(read).containsExactly(segments.get(2), segments.get(3), segments.get(4), segments.get(0), segments.get(1));
    }
}
