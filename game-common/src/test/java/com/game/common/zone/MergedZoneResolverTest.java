package com.game.common.zone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 与 mmorpg {@code go/shared/placement/merged_zone_test.go} 同一组判定。 */
class MergedZoneResolverTest {

    @Test
    void 沿链解析到最终区_成员集无论从哪个区问都是完整一组() {
        var zones = MergedZoneResolver.of(Map.of(5, 6, 6, 7, 3, 7, 8, 9));
        for (int zone : new int[]{3, 5, 6, 7}) {
            assertThat(zones.resolveFinalZone(zone)).isEqualTo(7);
            assertThat(zones.memberZonesOf(zone)).containsExactly(3, 5, 6, 7);
        }
        assertThat(zones.memberZonesOf(8)).containsExactly(8, 9);
        assertThat(zones.resolveFinalZone(100)).isEqualTo(100);
        assertThat(zones.memberZonesOf(100)).containsExactly(100);
        assertThat(zones.sameFinalZone(5, 3)).isTrue();
        assertThat(zones.sameFinalZone(5, 8)).isFalse();
        assertThat(zones).hasToString("3->7, 5->6, 6->7, 8->9");
        assertThatThrownBy(() -> zones.memberZonesOf(7).add(1)).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void 没合过服时每个区都是自己() {
        var none = MergedZoneResolver.of(Map.of());
        assertThat(none.resolveFinalZone(5)).isEqualTo(5);
        assertThat(none.memberZonesOf(5)).containsExactly(5);
        assertThat(none.resolveFinalZone(0)).isZero();
    }

    @Test
    void 区号按无符号排序() {
        int high = 0x8000_0001;
        assertThat(MergedZoneResolver.of(Map.of(high, 7)).memberZonesOf(7)).containsExactly(7, high);
    }

    @Test
    void 恰好16跳成功_再多一跳或成环或碰到0区都拒绝() {
        assertThat(MergedZoneResolver.of(chain(MergedZoneResolver.MAX_HOPS)).resolveFinalZone(1))
                .isEqualTo(MergedZoneResolver.MAX_HOPS + 1);
        for (Map<Integer, Integer> broken : List.of(chain(MergedZoneResolver.MAX_HOPS + 1), Map.of(5, 5), Map.of(5, 6, 6, 5),
                Map.of(4, 5, 5, 6, 6, 5), Map.of(1, 2, 5, 6, 6, 5), Map.of(5, 0), Map.of(0, 5))) {
            assertThatThrownBy(() -> MergedZoneResolver.of(broken)).as("%s", broken).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void 读表_写坏的表按读失败处理_不当成没合过服() throws Exception {
        assertThat(MergedZoneResolver.read(table(new long[]{5, 6}, new long[]{0xffff_ffffL, 5}), 3).rawMappings())
                .containsExactlyInAnyOrderEntriesOf(Map.of(5, 6, -1, 5));
        assertThat(MergedZoneResolver.read(table(), 3).rawMappings()).isEmpty();
        assertThatThrownBy(() -> MergedZoneResolver.read(table(new long[]{5, 6}, new long[]{6, 5}), 3))
                .isInstanceOf(SQLException.class).hasMessageContaining("zone_merged_into is broken");
    }

    @Test
    void 读表带查询时限() throws Exception {
        Connection connection = table();
        MergedZoneResolver.read(connection, 2);
        verify(connection.prepareStatement("")).setQueryTimeout(2);
    }

    /** 1→2→…→hops+1。 */
    private static Map<Integer, Integer> chain(int hops) {
        Map<Integer, Integer> chain = new HashMap<>();
        for (int zone = 1; zone <= hops; zone++) {
            chain.put(zone, zone + 1);
        }
        return chain;
    }

    private static Connection table(long[]... merges) throws SQLException {
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet rows = mock(ResultSet.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rows);
        int[] row = {-1};
        when(rows.next()).thenAnswer(call -> ++row[0] < merges.length);
        when(rows.getLong(1)).thenAnswer(call -> merges[row[0]][0]);
        when(rows.getLong(2)).thenAnswer(call -> merges[row[0]][1]);
        return connection;
    }
}
