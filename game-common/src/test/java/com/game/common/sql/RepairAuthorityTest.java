package com.game.common.sql;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 人工修复身份的闸门：连错账号进不来；写之前锁住全局写闸；冻结期间改不了、但查得了。 */
class RepairAuthorityTest {

    private static final String PRINCIPAL = "game_repair@%";
    private static final String GATE = "SELECT writable FROM route_meta WHERE id=1 FOR UPDATE";
    private static final String READ = "SELECT status FROM trade_asset_op WHERE op_id=7";
    private static final String WRITE = "UPDATE trade_asset_op SET status=3 WHERE op_id=7";

    @Test
    void 连上的不是声明的那个账号_拒绝() throws Exception {
        Connection raw = connectedAs("game_app@%");

        SQLException refused = assertThrows(SQLException.class, () -> AuthorityConnection.wrap(raw, new RepairAuthority(PRINCIPAL)));

        assertTrue(refused.getMessage().contains("different SQL account"));
    }

    @Test
    void 写之前先锁住全局写闸_事务外的查询不碰它() throws Exception {
        Connection raw = connectedAs(PRINCIPAL);
        PreparedStatement gate = gate(raw, 1);
        PreparedStatement write = mock(PreparedStatement.class);
        when(raw.prepareStatement(WRITE)).thenReturn(write);
        Connection repair = AuthorityConnection.wrap(raw, new RepairAuthority(PRINCIPAL));

        query(raw, repair);
        verify(gate, never()).executeQuery();

        repair.setAutoCommit(false);
        repair.prepareStatement(WRITE).executeUpdate();
        repair.commit();
        var order = inOrder(raw, gate, write);
        order.verify(raw).setAutoCommit(false);
        order.verify(gate).executeQuery();
        order.verify(write).executeUpdate();
        order.verify(raw).commit();
    }

    @Test
    void 冻结写入期间_改不了并且连接已回滚复位_照样查得了() throws Exception {
        Connection raw = connectedAs(PRINCIPAL);
        gate(raw, 0);
        PreparedStatement write = mock(PreparedStatement.class);
        when(raw.prepareStatement(WRITE)).thenReturn(write);
        Connection repair = AuthorityConnection.wrap(raw, new RepairAuthority(PRINCIPAL));
        repair.setAutoCommit(false);
        PreparedStatement attempt = repair.prepareStatement(WRITE);

        SQLException frozen = assertThrows(SQLException.class, attempt::executeUpdate);

        assertTrue(frozen.getMessage().contains("frozen"));
        verify(write, never()).executeUpdate();
        verify(raw).rollback();
        verify(raw).setAutoCommit(true);
        repair.setAutoCommit(true);
        query(raw, repair);
    }

    @Test
    void 缺变量或连接串里带账号口令_连库之前就拒绝() {
        String url = "jdbc:mysql://127.0.0.1:4000/game";
        // 本机的 root 没有口令，空串是合法的
        Map<String, String> env = Map.of("MMORPG_SQL_REPAIR_USER", "root", "MMORPG_SQL_REPAIR_PASSWORD", "", "MMORPG_SQL_REPAIR_PRINCIPAL", "root@%");
        assertDoesNotThrow(() -> AuthorityDataSource.fromEnvironment(url, env));

        for (String name : env.keySet()) {
            Map<String, String> incomplete = new HashMap<>(env);
            incomplete.remove(name);
            SQLException refused = assertThrows(SQLException.class, () -> AuthorityDataSource.fromEnvironment(url, incomplete), name);
            assertTrue(refused.getMessage().contains(name));
        }
        for (String leaking : List.of(url + "?user=root", url + "?sslMode=DISABLED&password=x")) {
            assertThrows(SQLException.class, () -> AuthorityDataSource.fromEnvironment(leaking, env), leaking);
        }
    }

    private static Connection connectedAs(String principal) throws SQLException {
        Connection raw = mock(Connection.class);
        when(raw.getAutoCommit()).thenReturn(true);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(metadata.getDatabaseProductName()).thenReturn("MySQL");
        when(raw.getMetaData()).thenReturn(metadata);
        Statement statement = mock(Statement.class);
        ResultSet session = mock(ResultSet.class);
        when(session.next()).thenReturn(true);
        when(session.getString(1)).thenReturn(principal);
        when(session.getString(2)).thenReturn("STRICT_TRANS_TABLES");
        when(statement.executeQuery("SELECT CURRENT_USER(),@@SESSION.sql_mode")).thenReturn(session);
        when(raw.createStatement()).thenReturn(statement);
        return raw;
    }

    private static PreparedStatement gate(Connection raw, int writable) throws SQLException {
        PreparedStatement gate = mock(PreparedStatement.class);
        ResultSet row = mock(ResultSet.class);
        when(row.next()).thenReturn(true);
        when(row.getInt(1)).thenReturn(writable);
        when(gate.executeQuery()).thenReturn(row);
        when(raw.prepareStatement(GATE)).thenReturn(gate);
        return gate;
    }

    private static void query(Connection raw, Connection repair) throws SQLException {
        PreparedStatement read = mock(PreparedStatement.class);
        ResultSet rows = mock(ResultSet.class);
        when(rows.next()).thenReturn(true, false);
        when(read.executeQuery()).thenReturn(rows);
        when(raw.prepareStatement(READ)).thenReturn(read);
        try (var statement = repair.prepareStatement(READ); var result = statement.executeQuery()) {
            assertTrue(result.next());
        }
    }
}
