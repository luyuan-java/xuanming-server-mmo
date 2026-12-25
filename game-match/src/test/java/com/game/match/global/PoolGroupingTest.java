package com.game.match.global;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.match.global.PoolGrouping.Group;
import com.game.match.global.PoolGrouping.Passes;
import com.game.match.global.PoolGrouping.Policy;
import com.game.match.global.PoolGrouping.Unit;
import com.game.match.matcher.Tolerance;
import com.game.table.ZoneGroupTable;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

/** 一页排队单位里怎么切组，规则同 Go {@code poolgroup}。 */
class PoolGroupingTest {

    private static final long NOW = 1_000_000;
    private static final Map<Integer, Integer> NORTH = Map.of(1, 20, 2, 100);
    private static final Map<Integer, Integer> SOUTH = Map.of(1, 100, 2, 20);
    /** 1 到 10 区一个大区，11 到 20 区另一个。 */
    private static final MatchScope SCOPE = new MatchScope(List.of(
            ZoneGroupTable.newBuilder().setId(1).setGroupId(100).setZoneBegin(1).setZoneEnd(10).build(),
            ZoneGroupTable.newBuilder().setId(2).setGroupId(200).setZoneBegin(11).setZoneEnd(20).build()), 10_000, 20_000);

    private static Unit unit(long firstPlayer, int size, int zone, long waitedMs, long ratingCenti, Map<Integer, Integer> rtt) {
        List<Long> players = LongStream.range(firstPlayer, firstPlayer + size).boxed().toList();
        int preferred = rtt.entrySet().stream().min(Map.Entry.comparingByValue()).orElseThrow().getKey();
        return new Unit(new PvpTeamMatchPlanner.Unit("unit-" + firstPlayer, size, ratingCenti, NOW - waitedMs, players),
                Collections.nCopies(size, new MatchScope.Member(SCOPE.node(zone), NOW - waitedMs)), preferred, rtt);
    }

    private static Unit party(long firstPlayer, int size) {
        return unit(firstPlayer, size, 1, 0, 150_000, NORTH);
    }

    private static Unit solo(long player, int zone, long waitedMs, Map<Integer, Integer> rtt) {
        return unit(player, 1, zone, waitedMs, 150_000, rtt);
    }

    private static List<Group> form(int target, Passes passes, Unit... units) {
        return PoolGrouping.form(List.of(units), Set.of(1, 2), NOW,
                new Policy(target, SCOPE, 30_000, false, false, waited -> Tolerance.UNBOUNDED, passes));
    }

    private static List<Group> rated(int target, boolean sides, Unit... units) {
        return PoolGrouping.form(List.of(units), Set.of(1, 2), NOW, new Policy(target, SCOPE, 30_000, true, sides, waited -> 10_000, Passes.BOTH));
    }

    @Test
    void 队伍整体进出_先用排在前面的_凑不满就不成() {
        assertThat(form(5, Passes.BOTH, party(1, 2), party(11, 2), party(21, 1), party(31, 3))).extracting(Group::units).containsExactly(List.of(0, 1, 2));
        assertThat(form(5, Passes.BOTH, party(31, 3), party(1, 2), party(11, 2))).extracting(Group::units).containsExactly(List.of(0, 1));
        assertThat(form(5, Passes.BOTH, party(1, 2), party(11, 2))).isEmpty();
        assertThat(form(5, Passes.BOTH, party(1, 5))).extracting(Group::units).containsExactly(List.of(0));
        assertThat(form(6, Passes.BOTH, party(1, 5), party(11, 2))).as("两队加起来超员，谁也不拆").isEmpty();
    }

    @Test
    void 一页二百人一次切成四十局_每人只进一局() {
        var groups = form(5, Passes.BOTH, LongStream.rangeClosed(1, 200).mapToObj(player -> party(player * 10, 1)).toArray(Unit[]::new));
        assertThat(groups).hasSize(40);
        assertThat(groups.getFirst().units()).containsExactly(0, 1, 2, 3, 4);
        assertThat(groups.stream().flatMap(group -> group.units().stream()).toList()).hasSize(200).doesNotHaveDuplicates();
    }

    @Test
    void 跨区要双方都等到那一层_同大区十秒_全服二十秒_没有归属区的不参加() {
        assertThat(form(2, Passes.BOTH, solo(1, 1, 9_999, NORTH), solo(2, 2, 60_000, NORTH))).isEmpty();
        assertThat(form(2, Passes.BOTH, solo(1, 1, 10_000, NORTH), solo(2, 2, 10_000, NORTH))).extracting(Group::level).containsExactly(MatchScope.Level.GROUP);
        assertThat(form(2, Passes.BOTH, solo(1, 1, 19_999, NORTH), solo(2, 11, 60_000, NORTH))).isEmpty();
        assertThat(form(2, Passes.BOTH, solo(1, 1, 20_000, NORTH), solo(2, 11, 20_000, NORTH))).extracting(Group::level).containsExactly(MatchScope.Level.GLOBAL);
        assertThat(form(2, Passes.BOTH, solo(1, 0, 60_000, NORTH), solo(2, 0, 60_000, NORTH))).isEmpty();
        // 有同区的就不等外区的，哪怕外区那个排得更早
        assertThat(form(2, Passes.BOTH, solo(1, 1, 60_000, NORTH), solo(2, 11, 50_000, NORTH), solo(3, 1, 0, NORTH)))
                .extracting(Group::units, Group::level).containsExactly(org.assertj.core.groups.Tuple.tuple(List.of(0, 2), MatchScope.Level.ZONE));
    }

    @Test
    void 跨机房要全员等满三十秒_选最差延迟最小的机房() {
        assertThat(form(2, Passes.BOTH, solo(1, 1, 60_000, NORTH), solo(2, 1, 29_999, SOUTH))).isEmpty();
        var formed = form(2, Passes.BOTH, solo(1, 1, 30_000, Map.of(1, 20, 2, 60)), solo(2, 1, 30_000, SOUTH));
        assertThat(formed).hasSize(1);
        assertThat(formed.getFirst().region()).isEqualTo(2);
        assertThat(formed.getFirst().cross()).isTrue();
    }

    @Test
    void 跨机房段把能在首选机房成局的人让出来_机房段不碰跨机房的() {
        Unit[] page = {solo(1, 1, 60_000, NORTH), solo(2, 1, 60_000, SOUTH), solo(3, 1, 60_000, NORTH), solo(4, 1, 60_000, Map.of(1, 30, 2, 31))};
        assertThat(form(2, Passes.BOTH, page)).extracting(Group::units).containsExactly(List.of(0, 2), List.of(1, 3));
        assertThat(form(2, Passes.LOCAL, page)).extracting(Group::units).containsExactly(List.of(0, 2));
        assertThat(form(2, Passes.CROSS, page)).extracting(Group::units).containsExactly(List.of(1, 3));
    }

    @Test
    void 首选机房没有可用节点时只有满员的单位能去别处() {
        var policy = new Policy(2, SCOPE, 30_000, false, false, waited -> Tolerance.UNBOUNDED, Passes.BOTH);
        assertThat(PoolGrouping.form(List.of(solo(1, 1, 0, NORTH), solo(2, 1, 0, NORTH)), Set.of(2), NOW, policy)).isEmpty();
        assertThat(PoolGrouping.form(List.of(party(1, 2)), Set.of(2), NOW, policy)).extracting(Group::region).containsExactly(2);
        assertThat(PoolGrouping.form(List.of(party(1, 2)), Set.of(), NOW, policy)).isEmpty();
    }

    @Test
    void 计分单排挑分差最小的_超出容差的不成() {
        var anchor = unit(1, 1, 1, 0, 150_000, NORTH);
        var far = unit(2, 1, 1, 0, 170_000, NORTH);
        var near = unit(3, 1, 1, 0, 155_000, NORTH);
        assertThat(rated(2, false, anchor, far, near)).extracting(Group::units).containsExactly(List.of(0, 2));
        assertThat(rated(2, false, anchor, far)).isEmpty();
    }

    @Test
    void 对战队伍落在同一侧_两侧人数相等_一侧装不下的队伍不参加() {
        var groups = rated(6, true, unit(1, 3, 1, 10_000, 150_000, NORTH), unit(11, 1, 1, 10_000, 155_000, NORTH),
                unit(12, 1, 1, 10_000, 155_000, NORTH), unit(13, 1, 1, 10_000, 155_000, NORTH));
        assertThat(groups).hasSize(1);
        Map<Long, Integer> sides = groups.getFirst().sides();
        assertThat(sides).hasSize(6);
        assertThat(sides.get(1L)).isEqualTo(sides.get(2L)).isEqualTo(sides.get(3L)).isNotEqualTo(sides.get(11L));
        assertThat(sides.values().stream().filter(side -> side == 0).count()).isEqualTo(3);
        assertThat(rated(2, true, unit(1, 2, 1, 60_000, 150_000, NORTH))).isEmpty();
    }

    @Test
    void 同一个人出现在两个单位里_两个这一轮都不参加() {
        assertThat(form(2, Passes.BOTH, solo(1, 1, 0, NORTH), solo(1, 1, 0, NORTH), solo(2, 1, 0, NORTH))).isEmpty();
    }
}
