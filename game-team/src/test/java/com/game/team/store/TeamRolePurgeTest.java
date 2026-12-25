package com.game.team.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.common.deadline.Deadline;
import com.game.common.player.PlayerRouteAuthority;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 组队的删角收尾：7 号已经删掉，8 号还在。 */
class TeamRolePurgeTest {

    private final JdbcDataSource db = new JdbcDataSource();
    private final TeamRolePurge purge = new TeamRolePurge(db);

    @BeforeEach
    void 建库() throws SQLException {
        db.setURL("jdbc:h2:mem:team_role_purge_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        for (var table : TeamTables.registry().tables()) {
            run(TeamTestDb.h2Ddl(table.createTableSql()));
        }
        run("CREATE TABLE route_meta(id INT PRIMARY KEY,generation VARCHAR(36),writable INT,fence_shards INT)");
        run("INSERT INTO route_meta VALUES(1,'" + UUID.randomUUID() + "',1," + PlayerRouteAuthority.FENCE_SHARDS + ")");
        run("CREATE TABLE player(player_id BIGINT PRIMARY KEY)");
        run("INSERT INTO player VALUES(8)");
        for (long player : new long[] {7, 8}) {
            for (String request : new String[] {"a", "b", "c"}) {
                run("INSERT INTO team_action(player_id,request_id,owner_account) VALUES(" + player + ",'" + request + "','acc')");
            }
            run("INSERT INTO team_invite_authority(invitee_id,team_id,owner_account) VALUES(" + player + ",1,'acc')");
            run("INSERT INTO team_application_authority(player_id,team_id,owner_account) VALUES(" + player + ",2,'acc')");
            run("INSERT INTO team_member_authority(player_id,team_id,epoch,owner_account) VALUES(" + player + ",0,5,'acc')");
            run("INSERT INTO team_launch_role(player_id,request_id,state,owner_account) VALUES(" + player + ",'r',2,'acc')");
        }
    }

    @Test
    void 分批删干净_成员行只清账号串_别人的行与开战原件不动() throws SQLException {
        assertThat(purge.purge(7, Deadline.after(5_000), 2)).as("回执删满一批，还有剩").isFalse();
        assertThat(count("team_action WHERE player_id=7")).isEqualTo(1);

        assertThat(purge.purge(7, Deadline.after(5_000), 2)).isTrue();
        assertThat(count("team_action WHERE player_id=7")).isZero();
        assertThat(count("team_invite_authority WHERE invitee_id=7")).isZero();
        assertThat(count("team_application_authority WHERE player_id=7")).isZero();
        assertThat(count("team_member_authority WHERE player_id=7 AND epoch=5 AND owner_account=''")).isEqualTo(1);
        assertThat(count("team_launch_role WHERE player_id=7 AND owner_account='acc'")).isEqualTo(1);

        assertThat(purge.purge(7, Deadline.after(5_000), 2)).as("重复调用幂等").isTrue();
        assertThat(count("team_action WHERE player_id=8")).isEqualTo(3);
        assertThat(count("team_member_authority WHERE player_id=8 AND owner_account='acc'")).isEqualTo(1);
    }

    @Test
    void 角色还在就拒绝_一行不动() throws SQLException {
        assertThatThrownBy(() -> purge.purge(8, Deadline.after(5_000))).isInstanceOf(IllegalStateException.class);
        assertThat(count("team_action WHERE player_id=8")).isEqualTo(3);
        assertThat(count("team_invite_authority WHERE invitee_id=8")).isEqualTo(1);
    }

    private void run(String sql) throws SQLException {
        try (Connection c = db.getConnection(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private long count(String from) throws SQLException {
        try (Connection c = db.getConnection(); Statement s = c.createStatement();
             ResultSet rows = s.executeQuery("SELECT COUNT(*) FROM " + from)) {
            rows.next();
            return rows.getLong(1);
        }
    }
}
