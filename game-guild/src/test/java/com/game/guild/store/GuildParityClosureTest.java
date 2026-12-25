package com.game.guild.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import com.game.common.deadline.Deadline;
import com.game.common.player.PlayerRouteAuthority;
import com.game.guild.rules.GuildRoles;
import com.game.guild.rules.GuildTips;
import com.game.proto.TipInfoMessage;
import com.game.proto.match.ActivityBattleReject;
import com.game.proto.match.StartActivityBattleResponse;
import com.google.protobuf.ByteString;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

/** 帮会残余收口校验：历练作废 14042 与转让帮主的目标护栏；注销收尾见 {@code GuildRolePurgeTest}。 */
class GuildParityClosureTest {

    @Test
    void 历练取消后的结束原因_作废14042_没开成用拒绝原因_没有就14041() throws Exception {
        StartActivityBattleResponse offline = StartActivityBattleResponse.newBuilder()
                .setReject(ActivityBattleReject.ACTIVITY_BATTLE_REJECT_MEMBER_OFFLINE).setOffenderPlayerId(-1L).build();
        TipInfoMessage reason = GuildActivityStore.rejectTip(offline);
        assertThat(reason.getId()).isEqualTo(GuildTips.TRIAL_TEAM_INVALID);
        assertThat(reason.getParametersList()).containsExactly("offline", "18446744073709551615");

        assertThat(GuildActivityStore.cancelledLobbyEndTip(0L, reason.toByteString())).isEqualTo(reason);
        assertThat(GuildActivityStore.cancelledLobbyEndTip(99001L, reason.toByteString()).getId()).isEqualTo(GuildTips.TRIAL_BATTLE_ABORTED);
        assertThat(GuildActivityStore.cancelledLobbyEndTip(0L, ByteString.EMPTY).getId()).isEqualTo(GuildTips.TRIAL_SERVICE_BUSY);
        assertThat(GuildActivityStore.cancelledLobbyEndTip(0L, ByteString.copyFrom(new byte[] {(byte) 0x80})).getId())
                .as("原因坏了只影响显示").isEqualTo(GuildTips.TRIAL_SERVICE_BUSY);
    }

    @Test
    void 结局未知和对端内部故障没有拒绝原因() {
        assertThat(GuildActivityStore.rejectTip(null)).isNull();
        for (ActivityBattleReject reject : List.of(ActivityBattleReject.ACTIVITY_BATTLE_REJECT_NONE,
                ActivityBattleReject.ACTIVITY_BATTLE_REJECT_INTERNAL, ActivityBattleReject.ACTIVITY_BATTLE_REJECT_OUTSIDE_WINDOW)) {
            assertThat(GuildActivityStore.rejectTip(StartActivityBattleResponse.newBuilder().setReject(reject).build())).isNull();
        }
    }

    @Test
    void 积分读不加锁_帮主让位排序形状符合索引规范() {
        assertThat(JdbcGuildStore.SELECT_ALL_VERSIONED_SCORES).doesNotContain("FOR UPDATE");
        assertThat(JdbcGuildStore.SELECT_SUCCESSOR_MEMBER)
                .contains("ORDER BY role DESC, contribution_total DESC, join_time_ms ASC, player_id ASC LIMIT 1");
    }

    @Test
    void 转让帮主拒绝冻结中与已注销目标() throws Exception {
        try (MockedStatic<PlayerRouteAuthority> route = mockStatic(PlayerRouteAuthority.class)) {
            route.when(() -> PlayerRouteAuthority.requireMeta(any(Connection.class), anyInt(), anyBoolean()))
                    .thenAnswer(inv -> null);
            for (var fenceState : List.of(
                    com.game.guild.war.GuildWarStore.CreditFenceState.FROZEN,
                    com.game.guild.war.GuildWarStore.CreditFenceState.DELETED)) {
                Connection conn = mock(Connection.class);
                when(conn.getAutoCommit()).thenReturn(true);
                when(conn.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);

                PreparedStatement lockGuild = mock(PreparedStatement.class);
                ResultSet guildRs = mock(ResultSet.class);
                when(guildRs.next()).thenReturn(true, false);
                when(guildRs.getLong(1)).thenReturn(1L);    // level
                when(guildRs.getObject(2)).thenReturn(10L); // leader_id
                when(guildRs.getLong(3)).thenReturn(1L);    // zone_id
                when(guildRs.getLong(4)).thenReturn(50L);   // max_members
                when(lockGuild.executeQuery()).thenReturn(guildRs);

                PreparedStatement lockMember = mock(PreparedStatement.class);
                ResultSet memberRs = mock(ResultSet.class);
                when(memberRs.next()).thenReturn(true, true, false);
                when(memberRs.getLong(1)).thenReturn((long) GuildRoles.LEADER, (long) GuildRoles.OFFICER);
                when(lockMember.executeQuery()).thenReturn(memberRs);

                when(conn.prepareStatement(JdbcGuildStore.LOCK_GUILD)).thenReturn(lockGuild);
                when(conn.prepareStatement(JdbcGuildStore.LOCK_MEMBER_ROLE)).thenReturn(lockMember);

                JdbcGuildStore store = new JdbcGuildStore(new GuildTx(w -> conn, 1, GuildTxListener.NONE), GuildTxHooks.NONE)
                        .withTargetFence((c, pid) -> fenceState);
                var outcome = store.transferLeader(500L, 10L, 20L, lvl -> java.util.OptionalInt.of(2), Deadline.after(5_000));
                assertThat(outcome.rejection()).isEqualTo(com.game.guild.rules.GuildReject.TARGET_NOT_MEMBER);
            }
        }
    }
}
