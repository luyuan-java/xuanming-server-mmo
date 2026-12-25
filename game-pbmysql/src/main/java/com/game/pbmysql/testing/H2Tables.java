package com.game.pbmysql.testing;

import com.game.pbmysql.PbMysql;
import com.game.pbmysql.TableSchema;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * 把登记的表按生产那份建表语句建进 H2 内存库（{@code MODE=MySQL}），只给单测用；放在主代码的理由同 {@link PartitionedStatements}。
 * 列名、主键、唯一键、索引原样；H2 不认的三样换掉：无符号整数换成放得下的类型，字符集与表尾选项去掉（TiDB 专用注释 H2 当普通注释）。
 */
public final class H2Tables {

    private H2Tables() {
    }

    public static void create(Connection connection, PbMysql registry) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            for (TableSchema table : registry.tables()) {
                statement.execute(table.createTableSql()
                        .replace(" bigint unsigned ", " NUMERIC(20) ").replace(" int unsigned ", " BIGINT ")
                        .replaceAll(" CHARACTER SET [^ ]+ COLLATE [^ ]+", "")
                        .replaceAll("(?s)\\) ENGINE=InnoDB.*$", ")"));
            }
        }
    }
}
