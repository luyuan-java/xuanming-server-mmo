package com.game.discovery.zone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.game.common.zone.MergedZoneResolver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/** 启动读不到就起不来；之后读失败留着旧映射、换得回新映射。数据库是替身。 */
class MergedZoneCacheTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private long[][] table = {{5, 6}};
    private SQLException down;

    @Test
    void 启动时读不到或表写坏了就起不来() throws Exception {
        down = new SQLException("db down");
        assertThatThrownBy(this::start).isInstanceOf(IllegalStateException.class).hasCause(down);
        down = null;
        table = new long[][]{{5, 6}, {6, 5}};
        assertThatThrownBy(this::start).isInstanceOf(IllegalStateException.class).hasCauseInstanceOf(SQLException.class);
    }

    @Test
    void 重读失败留着旧映射_恢复后换成新的_没变就不换() throws Exception {
        try (MergedZoneCache cache = start()) {
            MergedZoneResolver loaded = cache.current();
            assertThat(loaded.resolveFinalZone(5)).isEqualTo(6);

            down = new SQLException("db down");
            cache.refresh();
            down = null;
            table = new long[][]{{5, 6}, {6, 5}};
            cache.refresh();
            assertThat(cache.current()).isSameAs(loaded);
            assertThat(refreshes("error")).isEqualTo(2);
            assertThat(refreshes("ok")).isZero();

            table = new long[][]{{5, 6}};
            cache.refresh();
            assertThat(cache.current()).as("内容一样就不换").isSameAs(loaded);
            table = new long[][]{{5, 6}, {6, 7}};
            cache.refresh();
            assertThat(cache.current().resolveFinalZone(5)).isEqualTo(7);
            table = new long[0][];
            cache.refresh();
            assertThat(cache.current().resolveFinalZone(5)).as("撤销合服").isEqualTo(5);
            assertThat(refreshes("ok")).isEqualTo(3);
        }
    }

    private double refreshes(String result) {
        return registry.get("game.merged.zone.refreshes").tag("result", result).counter().count();
    }

    private MergedZoneCache start() throws SQLException {
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        when(source.getConnection()).thenAnswer(call -> {
            if (down != null) {
                throw down;
            }
            return connection;
        });
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenAnswer(call -> rows(table));
        return new MergedZoneCache(source, registry);
    }

    private static ResultSet rows(long[][] merges) throws SQLException {
        ResultSet rows = mock(ResultSet.class);
        int[] row = {-1};
        when(rows.next()).thenAnswer(call -> ++row[0] < merges.length);
        when(rows.getLong(1)).thenAnswer(call -> merges[row[0]][0]);
        when(rows.getLong(2)).thenAnswer(call -> merges[row[0]][1]);
        return rows;
    }
}
