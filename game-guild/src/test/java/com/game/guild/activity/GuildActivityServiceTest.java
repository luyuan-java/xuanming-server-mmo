package com.game.guild.activity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.game.common.deadline.Deadline;
import com.game.guild.store.GuildActivityStore;
import com.game.guild.store.GuildActivityStore.Participated;
import com.game.proto.guild.ClaimGuildReunionRequest;
import com.game.proto.guild.GuildActivityView;
import com.game.proto.guild.GuildTrialLobbyView;
import com.game.proto.guild.LightGuildLanternRequest;
import com.game.proto.guild.RespondGuildTrialInviteRequest;
import com.game.proto.guild.StartGuildTrialRequest;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 活动入口提交之后告诉别人的时机：看得见的状态没变（重发、重复同意）就不推。 */
class GuildActivityServiceTest {

    private static final long GUILD = 11;
    private static final long PLAYER = 7;
    private static final long PARTNER = 8;
    private static final int LANTERN = 101;
    private static final int REUNION = 102;
    private static final int TRIAL = 103;

    private final GuildActivityStore store = mock(GuildActivityStore.class);
    private final ActivityEffects effects = mock(ActivityEffects.class);
    private final GuildActivityService service = new GuildActivityService(store, (players, d) -> Set.copyOf(players),
            (players, d) -> Map.of(), effects, () -> 1_700_000_000_000L, true);

    private static Deadline d() {
        return Deadline.after(3_000);
    }

    private static GuildTrialLobbyView lobby(long id, long... accepted) {
        GuildTrialLobbyView.Builder lobby = GuildTrialLobbyView.newBuilder().setLobbyId(id).setStateValue(1)
                .addMemberPlayerIds(PLAYER).addMemberPlayerIds(PARTNER);
        for (long player : accepted) {
            lobby.addAcceptedPlayerIds(player);
        }
        return lobby.build();
    }

    private static GuildActivityView trial(GuildTrialLobbyView lobby) {
        return GuildActivityView.newBuilder().setActivityId(TRIAL).setTypeValue(3).setTrialLobby(lobby).build();
    }

    @BeforeEach
    void bothInGuild() throws Exception {
        when(store.member(anyLong(), any())).thenReturn(new GuildActivityStore.Member(GUILD, 1, 0));
    }

    @Test
    void 点灯把这次的结果交给提交后处理() throws Exception {
        GuildActivityView lit = GuildActivityView.newBuilder().setActivityId(LANTERN).setProgress(3).build();
        when(store.participate(eq(PLAYER), eq(GUILD), eq(1), eq(LANTERN), eq(0), anyLong(), any()))
                .thenReturn(new Participated(lit, true, false));
        assertEquals(lit, service.lantern(PLAYER, LightGuildLanternRequest.newBuilder().setActivityId(LANTERN).build(), d()).getActivity());
        verify(effects).participated(GUILD, PLAYER, true, false);
    }

    @Test
    void 团圆凑齐过就不再数在线_在线读不到也领得到() throws Exception {
        GuildActivityView latched = GuildActivityView.newBuilder().setActivityId(REUNION).setTypeValue(2).setThresholdReached(true).build();
        when(store.views(eq(PLAYER), anyLong(), any())).thenReturn(List.of(latched));
        when(store.participate(eq(PLAYER), eq(GUILD), eq(2), eq(REUNION), eq(0), anyLong(), any()))
                .thenReturn(new Participated(latched, false, false));
        GuildActivityService blind = new GuildActivityService(store, (players, d) -> {
            throw new IllegalStateException("presence is down");
        }, (players, d) -> Map.of(), effects, () -> 1_700_000_000_000L, true);
        assertEquals(latched, blind.reunion(PLAYER, ClaimGuildReunionRequest.newBuilder().setActivityId(REUNION).build(), d()).getActivity());
    }

    @Test
    void 新开的历练房间才弹邀请_重发拿回原房间不再弹() throws Exception {
        StartGuildTrialRequest request = StartGuildTrialRequest.newBuilder().setActivityId(TRIAL)
                .addMemberPlayerIds(PLAYER).addMemberPlayerIds(PARTNER).build();
        when(store.start(eq(PLAYER), eq(GUILD), eq(request), anyLong(), any())).thenReturn(lobby(5, PLAYER));
        when(store.views(eq(PLAYER), anyLong(), any()))
                .thenReturn(List.of(trial(lobby(4, PLAYER))), List.of(trial(lobby(5, PLAYER))));
        service.start(PLAYER, request, d());
        service.start(PLAYER, request, d());
        verify(effects).trialInvited(GUILD, List.of(PLAYER, PARTNER));
        verifyNoMoreInteractions(effects);
    }

    @Test
    void 应答改了房间才告诉其他人() throws Exception {
        RespondGuildTrialInviteRequest accept = RespondGuildTrialInviteRequest.newBuilder().setLobbyId(5).setAccept(true).build();
        when(store.views(eq(PARTNER), anyLong(), any())).thenReturn(List.of(trial(lobby(5, PLAYER, PARTNER))));
        when(store.respond(eq(PARTNER), eq(accept), anyLong(), any())).thenReturn(lobby(5, PLAYER, PARTNER));
        service.respond(PARTNER, accept, d());
        verifyNoInteractions(effects);

        when(store.views(eq(PARTNER), anyLong(), any())).thenReturn(List.of(trial(lobby(5, PLAYER))));
        service.respond(PARTNER, accept, d());
        verify(effects).trialRosterChanged(GUILD, PARTNER, List.of(PLAYER, PARTNER));
    }
}
