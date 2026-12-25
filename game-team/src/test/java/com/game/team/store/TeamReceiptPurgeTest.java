package com.game.team.store;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.deadline.Deadline;
import com.game.common.workshard.WorkShard.SqlFilter;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 组队请求回执与整队开战原件的 30 天清理。 */
class TeamReceiptPurgeTest {

    private static final long EXPIRED = TeamReceiptPurge.RETENTION.toMillis() + 60_000;
    private static final long FRESH = TeamReceiptPurge.RETENTION.toMillis() - 60_000;

    private TeamTestDb.TestDb db;
    private TeamReceiptPurge purge;

    @BeforeEach
    void 建库() throws Exception {
        db = TeamTestDb.createDb(0);
        run("CREATE TABLE match_global_direct_intent(kind INT,owner_id BIGINT,request_high NUMERIC(20),request_low NUMERIC(20),"
                + "battle_id BIGINT,cancelled INT,PRIMARY KEY(kind,owner_id,request_high,request_low))");
        purge = new TeamReceiptPurge(db.normal());
    }

    @Test
    void 回执满30天才删_年龄未知的不删() throws Exception {
        for (String[] row : new String[][] {{"old", ago(EXPIRED)}, {"fresh", ago(FRESH)}, {"unknown", "0"}}) {
            run("INSERT INTO team_action(player_id,request_id,owner_account,created_ms) VALUES(7,'" + row[0] + "','acc'," + row[1] + ")");
        }

        assertThat(purge.purgeActions(SqlFilter.ALL, Deadline.after(5_000))).as("没删满一批，没有剩").isFalse();
        assertThat(count("team_action")).isEqualTo(2);
        assertThat(count("team_action WHERE request_id='old'")).isZero();
        assertThat(purge.purgeActions(SqlFilter.NONE, Deadline.after(5_000))).isFalse();
    }

    @Test
    void 开战原件只删办完的_连占用行与同主键的成局意图一起删() throws Exception {
        String ended = launch(4, 0, EXPIRED, 99, 0);
        String voided = launch(5, 0, EXPIRED, 0, 1);
        String running = launch(3, 1, EXPIRED, 99, 0);
        String recent = launch(4, 0, FRESH, 99, 0);
        String unknownAge = launch(4, 0, -1, 99, 0);

        assertThat(purge.purgeLaunches(SqlFilter.ALL, Deadline.after(5_000))).isFalse();

        for (String gone : new String[] {ended, voided}) {
            assertThat(count("team_launch WHERE request_id='" + gone + "'")).isZero();
            assertThat(count("team_launch_role WHERE request_id='" + gone + "'")).isZero();
        }
        for (String kept : new String[] {running, recent, unknownAge}) {
            assertThat(count("team_launch WHERE request_id='" + kept + "'")).isEqualTo(1);
            assertThat(count("team_launch_role WHERE request_id='" + kept + "'")).isEqualTo(2);
        }
        assertThat(count("match_global_direct_intent")).as("留下的三份开战各有一条意图").isEqualTo(3);
    }

    @Test
    void 没有终态的成局意图不跟着删() throws Exception {
        launch(5, 0, EXPIRED, 0, 0);

        purge.purgeLaunches(SqlFilter.ALL, Deadline.after(5_000));

        assertThat(count("team_launch")).isZero();
        assertThat(count("match_global_direct_intent")).isEqualTo(1);
    }

    /** 一份两人开战原件连它的成局意图；{@code ageMs < 0} = 时间列是 0。回请求号。 */
    private String launch(int state, int active, long ageMs, long battleId, int cancelled) throws Exception {
        UUID id = UUID.randomUUID();
        run("INSERT INTO team_launch(request_id,team_id,actor_player_id,owner_account,state,active,updated_ms) VALUES('" + id + "',100,7,'acc',"
                + state + "," + active + "," + (ageMs < 0 ? "0" : ago(ageMs)) + ")");
        run("INSERT INTO team_launch_role(player_id,request_id,state,owner_account) VALUES(7,'" + id + "',2,'acc'),(8,'" + id + "',2,'acc')");
        run("INSERT INTO match_global_direct_intent VALUES(1,7," + Long.toUnsignedString(id.getMostSignificantBits()) + ","
                + Long.toUnsignedString(id.getLeastSignificantBits()) + "," + battleId + "," + cancelled + ")");
        return id.toString();
    }

    private static String ago(long ms) {
        return SqlTeamAuthority.NOW + "-" + ms;
    }

    private void run(String sql) throws SQLException {
        try (Connection c = db.raw().getConnection(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private long count(String from) throws SQLException {
        try (Connection c = db.raw().getConnection(); Statement s = c.createStatement();
             ResultSet rows = s.executeQuery("SELECT COUNT(*) FROM " + from)) {
            rows.next();
            return rows.getLong(1);
        }
    }
}
