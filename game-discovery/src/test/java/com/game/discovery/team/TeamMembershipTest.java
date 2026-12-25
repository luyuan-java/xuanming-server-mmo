package com.game.discovery.team;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.discovery.proto.TeamInfo;
import org.junit.jupiter.api.Test;

/** {@link TeamMembership} 的不变量。从库里读的用例在 game-team（那里有内存库夹具）。 */
class TeamMembershipTest {

    @Test
    void 记录不变量() {
        assertThatThrownBy(() -> new TeamMembership(1, 0, true, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TeamMembership(0, 1, false, TeamInfo.getDefaultInstance()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new TeamMembership(0, 3, false, null).inTeam()).as("离了队，成员行还在").isFalse();
        assertThat(TeamMembership.KEY_MISSING.inTeam()).isFalse();
    }
}
