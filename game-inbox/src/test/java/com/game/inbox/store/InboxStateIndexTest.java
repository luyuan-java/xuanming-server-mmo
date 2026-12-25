package com.game.inbox.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.game.common.inbox.InboxShards;
import com.game.proto.player_inbox.PlayerInboxDomain;
import com.game.proto.player_inbox.player_inbox_item_row;
import java.sql.Connection;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;

/**
 * 取一名玩家没终结的条目不翻他的历史：终态行永久留着，而这两条读每次拉取、确认、入箱都要跑。语句按名字钉住索引，所以名字对应哪几列要核对；
 * 真起没起作用看真库的执行计划（{@code -Dinbox.it.tidb=127.0.0.1:24000}）。
 */
final class InboxStateIndexTest {

    private static final long PLAYER = 1;
    private static final int SHARD = InboxShards.rowShard(PLAYER);

    @Test
    void 语句钉住的那条索引带着状态_域和序号() {
        assertThat(InboxTables.registry().createTableSql(player_inbox_item_row.class))
                .contains("INDEX `idx_player_inbox_item_1` (`shard`,`player_id`,`state`,`domain`,`seq`)");
    }

    @Test
    void 真库上只读没终结的条目() throws Exception {
        try (var f = new InboxRouteFenceTest.Fixture(true)) {
            assumeTrue(f.fixture != null, "needs a real TiDB");
            try (var connection = f.schemaConnection()) {
                assertStateRange(connection, InboxSql.PENDING_ITEMS_SQL, SHARD, PLAYER,
                        PlayerInboxDomain.PLAYER_INBOX_DOMAIN_SCENE_GM_SANCTION_VALUE, InboxSql.PENDING, 17);
                assertStateRange(connection, InboxSql.OPEN_ITEM_OWNERS_SQL, SHARD, PLAYER, 17);
            }
        }
    }

    /** 走钉住的索引，扫描范围还要收到 state 上；范围里只有片号和玩家号，就是把他的历史翻了一遍。 */
    private static void assertStateRange(Connection connection, String sql, Object... args) throws SQLException {
        var plan = new StringBuilder();
        try (var explain = connection.prepareStatement("EXPLAIN " + sql)) {
            for (int i = 0; i < args.length; i++) {
                explain.setObject(i + 1, args[i]);
            }
            try (var rows = explain.executeQuery()) {
                while (rows.next()) {
                    for (int column = 1; column <= rows.getMetaData().getColumnCount(); column++) {
                        plan.append(rows.getString(column)).append(' ');
                    }
                    plan.append('\n');
                }
            }
        }
        assertThat(plan.toString()).contains("idx_player_inbox_item_1").doesNotContain("range:[" + SHARD + " " + PLAYER + "," + SHARD + " " + PLAYER + "]");
    }
}
