package com.game.common.sql;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;

/**
 * 人工修复工具的闸门。工具不是登记在册的写者：写者启动授权只发给部署流程登记过的 Pod，每份只能用一次，人临时起的进程拿不到。
 * 它用专门的修复账号，能写哪几张表全看库里给这个账号的授权（game-data 的 {@code WriterTableGrants}）；这里只管两件事：
 * 连上的确实是声明的那个账号，写的时候全局写闸开着。
 *
 * <p>每笔事务一开头就锁住 {@code route_meta} 那一行，持到提交：维护要冻结全服写入，得先等手上这笔结束，不会出现「已经冻结了还有人在改」。
 * 线上写者只普通读这一行，不受影响；两个人同时修东西会排队。
 */
final class RepairAuthority implements AuthorityConnection.Gate {

    private static final int GATE_TIMEOUT_SECONDS = 3;

    private final byte[] principal;

    /** @param principal 修复账号，{@code user@host}，与 {@code CURRENT_USER()} 逐字相同 */
    RepairAuthority(String principal) {
        this.principal = principal.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public void verifyPhysical(Connection raw) throws SQLException {
        if (!raw.getAutoCommit()) {
            throw new SQLException("a new connection must not already be in a transaction");
        }
        WriterAuthority.requireSession(raw, principal);
    }

    @Override
    public void begin(Connection raw) throws SQLException {
        raw.setAutoCommit(false);
        try (var gate = raw.prepareStatement("SELECT writable FROM route_meta WHERE id=1 FOR UPDATE")) {
            gate.setQueryTimeout(GATE_TIMEOUT_SECONDS);
            try (var rows = gate.executeQuery()) {
                if (!rows.next() || rows.getInt(1) != 1) {
                    throw new SQLException("database writes are frozen for maintenance (route_meta.writable is not 1), nothing was changed");
                }
            }
        } catch (SQLException | RuntimeException | Error failure) {
            WriterAuthority.undoEntry(raw, failure);
            throw failure;
        }
    }

    /** 冻结期间照样要能查：先看清楚，解冻后再改。 */
    @Override
    public void verifyReadGate(Connection raw) {
    }
}
