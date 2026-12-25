package com.game.guild.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.game.api.proto.ClientCall;
import com.game.api.proto.ClientReply;
import com.game.api.proto.SessionContext;
import com.game.common.player.PlayerSessionAuthority;
import com.game.contract.MessageIdRegistry;
import com.game.guild.activity.GuildActivityService;
import com.game.guild.jianghu.GuildJianghuGrudgeService;
import com.game.guild.metrics.GuildMetrics;
import com.game.guild.rules.GuildTips;
import com.game.guild.service.GuildEconomyService;
import com.game.guild.service.GuildManageService;
import com.game.guild.service.GuildRankService;
import com.game.guild.service.GuildService;
import com.game.guild.war.GuildWarService;
import com.game.proto.guild.GetGuildRequest;
import com.game.proto.guild.GetGuildResponse;
import com.game.proto.guild.GetPlayerGuildRequest;
import com.game.proto.guild.GetPlayerGuildResponse;
import com.game.proto.guild.StartGuildWarBattleRequest;
import com.game.proto.guild.StartGuildWarBattleResponse;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

/** 帮会私有只读方法与帮战开战先核归属，公开帮会信息不核。 */
class GuildReadOnlyOwnershipTest {

    @Test
    void 帮会私有只读接口拒绝过户旧会话_公开GetGuild照常放行() {
        MessageIdRegistry registry = MessageIdRegistry.loadFromClasspath();
        GuildService guilds = mock(GuildService.class);
        when(guilds.forActor(any())).thenReturn(guilds);
        when(guilds.getGuild(anyLong(), any(), any())).thenReturn(GetGuildResponse.getDefaultInstance());
        when(guilds.getPlayerGuild(anyLong(), any(), any())).thenReturn(GetPlayerGuildResponse.getDefaultInstance());

        PlayerSessionAuthority.ReadOnlyOwnerCheck check = (pid, acc, rev) ->
                pid == 1001L && "acc-new".equals(acc) && rev == 2L;

        GuildDispatcher dispatcher = new GuildDispatcher(
                registry, guilds, mock(GuildManageService.class), mock(GuildRankService.class),
                mock(GuildEconomyService.class), mock(GuildActivityService.class), mock(GuildWarService.class),
                mock(GuildJianghuGrudgeService.class), Runnable::run, new GuildMetrics(new SimpleMeterRegistry()), 3500L)
                .withReadOnlyOwnerCheck(check);

        SessionContext stale = SessionContext.newBuilder().setPlayerId(1001L).setAccount("acc-old").setOwnerRevision(1L).build();
        SessionContext current = SessionContext.newBuilder().setPlayerId(1001L).setAccount("acc-new").setOwnerRevision(2L).build();

        // 公开 GetGuild 不核归属
        int getGuildId = registry.requireId(GuildMethods.SERVICE, GuildMethods.GET_GUILD);
        ClientReply pubReply = dispatcher.dispatch(ClientCall.newBuilder()
                .setSession(stale).setMessageId(getGuildId)
                .setBody(GetGuildRequest.newBuilder().setGuildId(10L).build().toByteString()).build()).join();
        assertThat(pubReply.getTipId()).isZero();

        // 私有 GetPlayerGuild 拒绝旧会话、放行现主
        int getPlayerGuildId = registry.requireId(GuildMethods.SERVICE, GuildMethods.GET_PLAYER_GUILD);
        ClientReply staleReply = dispatcher.dispatch(ClientCall.newBuilder()
                .setSession(stale).setMessageId(getPlayerGuildId)
                .setBody(GetPlayerGuildRequest.getDefaultInstance().toByteString()).build()).join();
        assertThat(staleReply.getTipId()).isEqualTo(GuildTips.SERVICE_UNAVAILABLE);
        verify(guilds, never()).getPlayerGuild(anyLong(), any(), any());

        ClientReply okReply = dispatcher.dispatch(ClientCall.newBuilder()
                .setSession(current).setMessageId(getPlayerGuildId)
                .setBody(GetPlayerGuildRequest.getDefaultInstance().toByteString()).build()).join();
        assertThat(okReply.getTipId()).isZero();
    }

    @Test
    void 帮战开战先核归属_放行后以会话身份调用() {
        MessageIdRegistry registry = MessageIdRegistry.loadFromClasspath();
        GuildWarService war = mock(GuildWarService.class);
        GuildWarService bound = mock(GuildWarService.class);
        SessionContext stale = SessionContext.newBuilder().setPlayerId(1001L).setAccount("acc-old").setOwnerRevision(1L).build();
        SessionContext current = SessionContext.newBuilder().setPlayerId(1001L).setAccount("acc-new").setOwnerRevision(2L).build();
        when(war.forActor(current)).thenReturn(bound);
        when(bound.startGuildWarBattle(anyLong(), any(), any())).thenReturn(StartGuildWarBattleResponse.getDefaultInstance());
        GuildDispatcher dispatcher = new GuildDispatcher(registry, mock(GuildService.class), mock(GuildManageService.class),
                mock(GuildRankService.class), mock(GuildEconomyService.class), mock(GuildActivityService.class), war,
                mock(GuildJianghuGrudgeService.class), Runnable::run, new GuildMetrics(new SimpleMeterRegistry()), 3500L)
                .withReadOnlyOwnerCheck((pid, acc, rev) -> "acc-new".equals(acc) && rev == 2L);
        ClientCall.Builder call = ClientCall.newBuilder()
                .setMessageId(registry.requireId(GuildMethods.SERVICE, GuildMethods.START_GUILD_WAR_BATTLE))
                .setBody(StartGuildWarBattleRequest.getDefaultInstance().toByteString());

        assertThat(dispatcher.dispatch(call.setSession(stale).build()).join().getTipId()).isEqualTo(GuildTips.SERVICE_UNAVAILABLE);
        verify(war, never()).forActor(any());

        assertThat(dispatcher.dispatch(call.setSession(current).build()).join().getTipId()).isZero();
        verify(bound).startGuildWarBattle(anyLong(), any(), any());
    }
}
