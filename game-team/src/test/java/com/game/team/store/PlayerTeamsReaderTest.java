package com.game.team.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.api.proto.PlayerTeam;
import com.game.common.deadline.Deadline;
import com.game.common.player.PlayerRouteAuthority;
import com.game.team.proto.TeamMemberRecord;
import com.game.team.proto.TeamRecord;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 批量读队伍：7、8 同队（8 先入队、7 是队长），9 离了队，10 的队伍已解散，11 从没组过队。 */
class PlayerTeamsReaderTest {

    private final JdbcDataSource db = new JdbcDataSource();
    private final PlayerTeamsReader reader = new PlayerTeamsReader(db);

    @BeforeEach
    void 建库() throws SQLException {
        db.setURL("jdbc:h2:mem:player_teams_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        for (var table : TeamTables.registry().tables()) {
            run(TeamTestDb.h2Ddl(table.createTableSql()));
        }
        run("CREATE TABLE route_meta(id INT PRIMARY KEY,generation VARCHAR(36),writable INT,fence_shards INT)");
        run("INSERT INTO route_meta VALUES(1,'" + UUID.randomUUID() + "',1," + PlayerRouteAuthority.FENCE_SHARDS + ")");
        team(100, false, TeamRecord.newBuilder().setTeamId(100).setLeaderId(7)
                .addMembers(TeamMemberRecord.newBuilder().setPlayerId(7).setJoinSeq(2))
                .addMembers(TeamMemberRecord.newBuilder().setPlayerId(8).setJoinSeq(1)).build().toByteArray());
        team(200, true, new byte[0]);
        member(7, 100);
        member(8, 100);
        member(9, 0);
        member(10, 200);
    }

    @Test
    void 有队伍的给出队长与按入队先后的全体成员_没有的不在结果里() throws SQLException {
        PlayerTeam team = PlayerTeam.newBuilder().setLeaderId(7).addMemberIds(8).addMemberIds(7).build();
        assertThat(reader.read(List.of(7L, 8L, 9L, 10L, 11L), Deadline.after(5_000))).isEqualTo(Map.of(7L, team, 8L, team));
    }

    @Test
    void 原件损坏就抛_不当成没有队伍() throws SQLException {
        run("UPDATE team_authority SET record_proto=X'FF' WHERE team_id=100");
        assertThatThrownBy(() -> reader.read(List.of(9L, 7L), Deadline.after(5_000))).isInstanceOf(SQLException.class);
    }

    @Test
    void 名单不合规就拒绝() {
        for (List<Long> bad : List.of(List.<Long>of(), List.of(7L, 0L), Collections.nCopies(PlayerTeamsReader.MAX_PLAYERS + 1, 7L))) {
            assertThatThrownBy(() -> reader.read(bad, Deadline.after(5_000))).isInstanceOf(IllegalArgumentException.class);
        }
    }

    private void member(long player, long team) throws SQLException {
        run("INSERT INTO team_member_authority(player_id,team_id,epoch,owner_account) VALUES(" + player + "," + team + ",1,'acc')");
    }

    private void team(long id, boolean dead, byte[] record) throws SQLException {
        run("INSERT INTO team_authority(team_id,version,record_proto,tombstone,active_launch_id) VALUES(" + id + ",1,?," + dead + ",'')", record);
    }

    private void run(String sql, Object... args) throws SQLException {
        try (Connection c = db.getConnection(); PreparedStatement s = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                s.setObject(i + 1, args[i]);
            }
            s.execute();
        }
    }
}
