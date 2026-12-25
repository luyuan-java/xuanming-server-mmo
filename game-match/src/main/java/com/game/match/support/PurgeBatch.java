package com.game.match.support;

import com.game.pbmysql.PbMysql;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

/** 按批删行：一个事务删不完的数据每次删一批，清满一批就先提交、回头再来。上限同 Go {@code rolefence}：调用方一批要在两秒半内做完。 */
public final class PurgeBatch {

    /** 一条语句最多动几行。 */
    public static final int ROWS = 500;
    /** 逐行处理时，一批最多几条语句。 */
    public static final int STATEMENTS = 200;

    private PurgeBatch() {
    }

    /** 按一个 ID 删一批，回是不是删满了（可能还有剩）。{@code delete} 不带 LIMIT。 */
    public static boolean full(Connection c, String delete, long id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(delete + " LIMIT ?")) {
            ps.setObject(1, PbMysql.uint64(id));
            ps.setInt(2, ROWS);
            return ps.executeUpdate() == ROWS;
        }
    }
}
