package com.game.team.store;

import com.game.common.deadline.Deadline;
import com.game.discovery.sql.AuthorityJdbc;
import java.sql.SQLException;
import java.util.List;
import javax.sql.DataSource;

/**
 * 组队的删角收尾（同 mmorpg {@code go/match/internal/authority/role_fence_purge.go} 的组队部分，归类见
 * docs/design/real-name-deletion-and-role-fence.md「注销清单」）。玩家行删掉之后才跑；之后没有组队写入进得来，它们都要先锁到玩家行。
 */
public final class TeamRolePurge {

    /** 一条语句最多清多少行，同基线 PurgeBatchRows。 */
    static final int BATCH_ROWS = 500;

    private static final List<String> DELETES = List.of(
            "DELETE FROM team_action WHERE player_id=? LIMIT ?",
            "DELETE FROM team_invite_authority WHERE invitee_id=? LIMIT ?",
            "DELETE FROM team_application_authority WHERE player_id=? LIMIT ?");

    private final AuthorityJdbc sql;

    public TeamRolePurge(DataSource source) {
        this.sql = new AuthorityJdbc(source);
    }

    /** 清一批，回「没有剩」；玩家行还在就抛异常，一行不动。 */
    public boolean purge(long playerId, Deadline budget) throws SQLException {
        return purge(playerId, budget, BATCH_ROWS);
    }

    boolean purge(long playerId, Deadline budget, int batchRows) throws SQLException {
        Object player = AuthorityJdbc.u64(playerId);
        return sql.tx(budget, c -> {
            if (c.count("SELECT COUNT(*) FROM player WHERE player_id=?", player) != 0) {
                throw new IllegalStateException("role row still exists, refusing to purge team data player=" + Long.toUnsignedString(playerId));
            }
            for (String delete : DELETES) {
                if (c.update(delete, player, batchRows) == batchRows) {
                    return false;
                }
            }
            // 成员行不能删：epoch 只增不减，删掉再入队会从头数
            c.update("UPDATE team_member_authority SET owner_account='' WHERE player_id=? AND owner_account<>''", player);
            return true;
        });
    }
}
