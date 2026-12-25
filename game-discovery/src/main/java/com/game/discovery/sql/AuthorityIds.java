package com.game.discovery.sql;

import com.game.common.deadline.Deadline;
import com.game.common.id.Snowflake;
import java.sql.SQLException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * SQL号源：领域自己的计数表里一次登记一段，进程内逐个发，发出去之前统一打散（{@link Snowflake#mix}）。
 * 计数表只有一行：逐个去领，全服发信和领附件都要在这一行上排队；不打散，新行总写在主键末尾。
 * 响应未知、进程退出只会留下空号，不回退到另一号源。
 */
public final class AuthorityIds {
    /** 一段多少个号。 */
    private static final int BLOCK = 1024;
    private final AuthorityJdbc jdbc;
    private final String table;
    private final ReentrantLock lock = new ReentrantLock();
    /** 手里还没发的一段 [next, end)，由 lock 保护。 */
    private long next;
    private long end;
    public AuthorityIds(AuthorityJdbc jdbc, String table) {
        if (!table.matches("(?:mail|rank)_id_sequence"))
            throw new IllegalArgumentException("未知领域号源");
        this.jdbc = jdbc;
        this.table = table;
    }
    public long next(Deadline budget) throws SQLException {
        try {
            if (!lock.tryLock(budget.remainingMillis(), TimeUnit.MILLISECONDS))
                throw new SQLException("timed out waiting for another request to reserve an id block");
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            throw new SQLException("id allocation interrupted", cancelled);
        }
        try {
            if (next == end) {
                next = reserveBlock(budget);
                end = next + BLOCK;
            }
            return Snowflake.mix(next++);
        } finally {
            lock.unlock();
        }
    }
    private long reserveBlock(Deadline budget) throws SQLException {
        return jdbc.tx(budget, s -> {
            s.update("INSERT IGNORE INTO " + table + " (sequence_key,next_value) VALUES (1,1)");
            Long value = s.one("SELECT next_value FROM " + table + " WHERE sequence_key=1 FOR UPDATE", r -> AuthorityJdbc.u64(r, 1));
            if (value == null || value <= 0 || value > Long.MAX_VALUE - BLOCK) // 打散函数的定义域是 63 位
                throw new SQLException("领域ID号源耗尽");
            s.update("UPDATE " + table + " SET next_value=? WHERE sequence_key=1", AuthorityJdbc.u64(value + BLOCK));
            return value;
        });
    }
}
