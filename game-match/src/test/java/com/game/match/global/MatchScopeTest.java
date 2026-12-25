package com.game.match.global;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.match.global.MatchScope.Level;
import com.game.match.global.MatchScope.Member;
import com.game.table.ZoneGroupTable;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 撮合范围逐级放宽，规则同 Go {@code scope}。 */
class MatchScopeTest {

    private static final long NOW = 100_000;
    private static final MatchScope SCOPE = new MatchScope(List.of(range(100, 1, 10), range(200, 11, 20)), 10_000, 20_000);

    private static ZoneGroupTable range(int group, int begin, int end) {
        return ZoneGroupTable.newBuilder().setId(group).setGroupId(group).setZoneBegin(begin).setZoneEnd(end).build();
    }

    private static Member member(int zone, long waitedMs) {
        return new Member(SCOPE.node(zone), NOW - waitedMs);
    }

    @Test
    void 大区表有空行_倒置或重叠时拒启_阈值不能先全服后大区() {
        for (var rows : List.of(List.of(range(0, 1, 2)), List.of(range(1, 0, 2)), List.of(range(1, 3, 2)), List.of(range(1, 5, 9), range(2, 1, 5)))) {
            assertThatThrownBy(() -> new MatchScope(rows, 10_000, 20_000)).isInstanceOf(IllegalStateException.class);
        }
        assertThatThrownBy(() -> new MatchScope(List.of(), 20_001, 20_000)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 没登记大区的区直接从本区放宽到全服_区号按无符号比() {
        assertThat(SCOPE.node(11)).isEqualTo(new MatchScope.Node(11, 200));
        assertThat(SCOPE.node(21)).isEqualTo(new MatchScope.Node(21, 0));
        assertThat(new MatchScope(List.of(range(7, 1, -1)), 0, 0).node(-5).group()).isEqualTo(7);
        assertThat(MatchScope.common(List.of(member(21, 0), member(22, 0)))).as("两个都没登记不算同一个大区").isEqualTo(Level.GLOBAL);
    }

    @Test
    void 一个单位按等得最短的成员放宽_自己本来就跨的范围不用再等() {
        assertThat(SCOPE.allowed(List.of(member(1, 9_999)), NOW)).isEqualTo(Level.ZONE);
        assertThat(SCOPE.allowed(List.of(member(1, 10_000)), NOW)).isEqualTo(Level.GROUP);
        assertThat(SCOPE.allowed(List.of(member(1, 20_000)), NOW)).isEqualTo(Level.GLOBAL);
        assertThat(SCOPE.allowed(List.of(member(1, 60_000), member(1, 0)), NOW)).isEqualTo(Level.ZONE);
        assertThat(SCOPE.allowed(List.of(member(1, 0), member(2, 0)), NOW)).isEqualTo(Level.GROUP);
        assertThat(SCOPE.allowed(List.of(member(0, 60_000)), NOW)).isNull();
    }

    @Test
    void 成局要每个单位都允许这一层_只有一个单位时没有陌生人() {
        assertThat(SCOPE.admit(List.of(List.of(member(1, 0)), List.of(member(1, 0))), NOW)).isEqualTo(Level.ZONE);
        assertThat(SCOPE.admit(List.of(List.of(member(1, 60_000)), List.of(member(2, 9_999))), NOW)).isNull();
        assertThat(SCOPE.admit(List.of(List.of(member(1, 10_000)), List.of(member(2, 10_000))), NOW)).isEqualTo(Level.GROUP);
        assertThat(SCOPE.admit(List.of(List.of(member(1, 0), member(11, 0))), NOW)).isEqualTo(Level.GLOBAL);
        assertThat(SCOPE.admit(List.of(List.of(member(1, 0)), List.of(member(0, 60_000))), NOW)).isNull();
        // 时钟回拨时当作刚入队，不会提前放宽
        assertThat(SCOPE.admit(List.of(List.of(member(1, -5_000)), List.of(member(2, 60_000))), NOW)).isNull();
    }
}
