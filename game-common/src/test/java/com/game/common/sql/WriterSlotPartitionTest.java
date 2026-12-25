package com.game.common.sql;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** 闸门表在 TiDB 上必须一槽一个分区；没有连真 TiDB，读回的形状按 v8.5 的 information_schema.partitions 摆。 */
class WriterSlotPartitionTest {

    private static final String TIDB = "8.0.11-TiDB-v8.5.8";

    private static Connection database(String version, List<String[]> partitions) throws SQLException {
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet rows = mock(ResultSet.class);
        AtomicInteger at = new AtomicInteger(-1);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductVersion()).thenReturn(version);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.next()).thenAnswer(ignored -> at.incrementAndGet() < partitions.size());
        when(rows.getString(1)).thenAnswer(ignored -> partitions.get(at.get())[0]);
        when(rows.getString(2)).thenAnswer(ignored -> partitions.get(at.get())[1]);
        return connection;
    }

    private static List<String[]> hash(String expression, int count) {
        return Collections.nCopies(count, new String[] {"HASH", expression});
    }

    @Test
    void 按槽哈希恰好64区才放行() throws Exception {
        Connection good = database(TIDB, hash("`slot`", 64));
        assertDoesNotThrow(() -> WriterAuthority.requireSlotPartitions(good, "game"));
        // 没分区的表也有一行，方法是 NULL；16 区是旧布局
        for (List<String[]> bad : List.of(List.<String[]>of(new String[] {null, null}), hash("`slot`", 16),
                hash("`writer_key`", 64), List.<String[]>of())) {
            Connection connection = database(TIDB, bad);
            assertThrows(SQLException.class, () -> WriterAuthority.requireSlotPartitions(connection, "game"));
        }
    }

    @Test
    void MySQL与H2没有这种布局_不查() throws Exception {
        for (String version : List.of("8.4.11", "2.3.232 (2024-08-11)")) {
            Connection connection = database(version, List.of());
            assertDoesNotThrow(() -> WriterAuthority.requireSlotPartitions(connection, "game"));
            verify(connection, never()).prepareStatement(anyString());
        }
    }
}
