package com.game.team.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.discovery.proto.TeamInfo;
import com.game.discovery.team.TeamMembership;
import com.game.discovery.team.TeamMembershipReader;
import com.game.team.store.TeamTestDb.TestDb;
import java.sql.SQLException;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 场景读成员关系：读的是组队服务真写出来的行。被测的类在 game-discovery，那里没有内存库，用例放在写这些行的服务里。 */
class TeamMembershipReaderTest {

    private static final long TEAM = 500;
    private static final long LEADER = 1;
    private static final long MEMBER = 2;
    private static final long LONER = 3;

    private TestDb db;
    private TeamMembershipReader reader;

    @BeforeEach
    void 建两人队() throws Exception {
        db = TeamTestDb.createDb(0);
        TeamTestDb.seedPlayers(db.raw(), LEADER, MEMBER, LONER);
        TeamTestDb.createParty(db.normal(), TEAM, TeamTestDb.RULES, LEADER, MEMBER);
        reader = new TeamMembershipReader(db.normal(), Runnable::run);
    }

    @Test
    void 在队的带投影与成员epoch_没进过队的没有成员行_离了队的留着epoch() {
        TeamMembership member = reader.readAsync(MEMBER).join();
        assertThat(member.teamId()).isEqualTo(TEAM);
        assertThat(member.epoch()).isEqualTo(1);
        assertThat(member.info().getLeaderId()).isEqualTo(LEADER);
        assertThat(member.info().getMembersList()).containsExactly(LEADER, MEMBER);

        assertThat(reader.readAsync(LONER).join()).isEqualTo(TeamMembership.KEY_MISSING);

        db.update("UPDATE team_member_authority SET team_id=0,epoch=2 WHERE player_id=?", MEMBER);
        assertThat(reader.readAsync(MEMBER).join()).isEqualTo(new TeamMembership(0, 2, false, null));
    }

    @Test
    void 成员行与队伍原件对不上_异常完成_不当成无队() {
        byte[] withoutMember = TeamInfo.newBuilder().setTeamId(TEAM).setLeaderId(LEADER).addMembers(LEADER).build().toByteArray();
        db.update("UPDATE team_authority SET projection_proto=? WHERE team_id=?", withoutMember, TEAM);
        assertUnreadable(MEMBER);
        assertThat(reader.readAsync(LEADER).join().teamId()).as("投影里有的人照常读").isEqualTo(TEAM);

        db.update("UPDATE team_authority SET projection_proto=? WHERE team_id=?", new byte[] {(byte) 0xFF}, TEAM);
        assertUnreadable(LEADER);
        db.update("UPDATE team_authority SET projection_proto=?,tombstone=1 WHERE team_id=?", withoutMember, TEAM);
        assertUnreadable(LEADER);
        db.update("DELETE FROM team_authority WHERE team_id=?", TEAM);
        assertUnreadable(LEADER);
    }

    private void assertUnreadable(long player) {
        assertThatThrownBy(() -> reader.readAsync(player).join()).hasCauseInstanceOf(SQLException.class);
    }

    @Test
    void 执行器已满_异常完成而不是同步抛出() {
        TeamMembershipReader full = new TeamMembershipReader(db.normal(), task -> {
            throw new RejectedExecutionException("full");
        });
        assertThat(full.readAsync(MEMBER)).isCompletedExceptionally();
    }
}
