package com.game.data.consistency;

/**
 * Java 终局永久原件的三类积压；一次 SELECT 取得计数、最老发出时间与数据库时钟。
 * 只用于观察，不以 retry_ms、玩家在线状态或重放批次大小缩小库存，也不授予任何投递/销账权。
 */
public final class TerminalOutboxBacklogQueries {
    /** 每类最多数这么多行：积压越重越要靠这份读数，不能让它越重越慢。数到顶说明不止这么多，条数与年龄都是下界（与 match 自己的积压读数同值）。 */
    private static final int BACKLOG_ROWS = 10_000;

    private TerminalOutboxBacklogQueries() { }

    public static String snapshot() {
        return "SELECT backlog.kind,backlog.pending_rows,backlog.oldest_ms," + ConsistencySqlPlans.NOW + " "
                + "FROM ("
                + head("result", "match_battle_completion WHERE terminal_decision=1 AND result_published=0")
                + " UNION ALL "
                + head("first", "match_battle_player_completion WHERE applied=0 AND owner_revision>0 AND inbox_seq=0")
                + " UNION ALL "
                + head("waiting", "match_battle_player_completion WHERE applied=0 AND owner_revision>0 AND inbox_seq>0")
                + ") backlog";
    }

    private static String head(String kind, String pending) {
        return "SELECT '" + kind + "' AS kind,COUNT(*) AS pending_rows,CASE WHEN COUNT(issued_at_ms)=COUNT(*) THEN MIN(issued_at_ms) END AS oldest_ms "
                + "FROM (SELECT issued_at_ms FROM " + pending + " LIMIT " + BACKLOG_ROWS + ") head_" + kind;
    }
}
