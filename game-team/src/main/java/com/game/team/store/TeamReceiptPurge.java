package com.game.team.store;

import com.game.common.deadline.Deadline;
import com.game.common.workshard.WorkShard;
import com.game.discovery.sql.AuthorityJdbc;
import com.game.pbmysql.TidbLayout;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * 组队请求回执与整队开战原件的保留期清理（同 mmorpg {@code go/match/internal/authority/request_receipt_purge.go} 的组队部分）。
 *
 * <p>这些行只为一件事留着：同一个请求号重放时回同一个结论。客户端的原件从落盘起只留 7 天（本机时钟被拨回时最多拖到 14 天），
 * 服务端满 {@link #RETENTION} 再删；过了保留期的请求号再来，按新请求办，照常过全部准入。没到终态的、时间列是 0 的多久都不删。
 *
 * <p>幂等，多副本同时跑无害：终态不会变回非终态，删除语句自己带着全部条件。
 */
public final class TeamReceiptPurge {

    /** 要改短，先确认仍远长于客户端那一头，否则删掉的请求号还会重放。 */
    static final Duration RETENTION = Duration.ofDays(30);
    static final int ACTION_ROWS = 500;
    static final int LAUNCH_ROWS = 100;

    private static final String CUTOFF = "(" + SqlTeamAuthority.NOW + "-" + RETENTION.toMillis() + ")";

    private final AuthorityJdbc sql;

    public TeamReceiptPurge(DataSource source) {
        this.sql = new AuthorityJdbc(source);
    }

    /**
     * 删一批请求回执（写入即终态），回「可能还有剩」。{@code owned} 按 {@code player_id} 分片。
     * shortcut: 每批都从最老的找起，TiDB 刚删掉的索引项在 GC 之前仍要跳过；一个副本每分钟要删几十万行时改成游标翻页。
     */
    public boolean purgeActions(WorkShard.SqlFilter owned, Deadline budget) throws SQLException {
        return sql.tx(budget, c -> c.update("DELETE FROM " + owned.from("team_action", "player_id", TidbLayout.onTiDb(c.connection()))
                + " WHERE " + owned.sql() + " AND created_ms>0 AND created_ms<" + CUTOFF + " LIMIT ?", owned.argsThen(ACTION_ROWS))) == ACTION_ROWS;
    }

    /**
     * 删一批整队开战原件，回「可能还有剩」。{@code owned} 按 {@code actor_player_id} 分片；终态 = 恢复游标已清、状态 4（已结束）或 5（已作废）。
     * 三处行在同一事务里删，加锁顺序同业务写（开战原件 → 意图 → 占用行）：占用行只能顺着开战原件找到，留下就再没有人删；
     * 点名成局意图留下的话，同一个请求号重放会新建一份开战原件，再在核对原件时撞上旧意图，永远开不了战。
     */
    public boolean purgeLaunches(WorkShard.SqlFilter owned, Deadline budget) throws SQLException {
        return sql.tx(budget, c -> {
            record Launch(String request, long actor) {
            }
            List<Launch> page = c.list("SELECT request_id,actor_player_id FROM team_launch WHERE " + owned.sql()
                            + " AND active=0 AND state IN (4,5) AND updated_ms>0 AND updated_ms<" + CUTOFF
                            + " ORDER BY updated_ms,request_id LIMIT ? FOR UPDATE",
                    r -> new Launch(r.getString(1), AuthorityJdbc.u64(r, 2)), owned.argsThen(LAUNCH_ROWS));
            for (Launch launch : page) {
                UUID request = UUID.fromString(launch.request());
                c.update("DELETE FROM match_global_direct_intent WHERE kind=1 AND owner_id=? AND request_high=? AND request_low=?"
                                + " AND (battle_id<>0 OR cancelled=1)", AuthorityJdbc.u64(launch.actor()),
                        AuthorityJdbc.u64(request.getMostSignificantBits()), AuthorityJdbc.u64(request.getLeastSignificantBits()));
                c.update("DELETE FROM team_launch_role WHERE request_id=?", launch.request());
                c.update("DELETE FROM team_launch WHERE request_id=?", launch.request());
            }
            return page.size() == LAUNCH_ROWS;
        });
    }
}
