package com.game.login;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.game.api.proto.SessionContext;
import com.game.common.GameNamespace;
import com.game.common.id.Snowflake;
import com.game.common.zone.MergedZoneResolver;
import com.game.discovery.RedisKeys;
import com.game.discovery.zone.MergedZoneCache;
import com.game.login.account.AccountLogin;
import com.game.login.auth.LoginAuthenticator;
import com.game.login.character.CharacterRules;
import com.game.login.character.PlayerIdGenerator;
import com.game.login.character.RoleNameRules;
import com.game.login.handler.CreatePlayerHandler;
import com.game.login.handler.ZoneCreateRolePolicy;
import com.game.login.metrics.LoginMetrics;
import com.game.login.testing.InMemoryLoginDevices;
import com.game.login.testing.InMemoryLoginTokens;
import com.game.player.store.PlayerRow;
import com.game.player.store.PlayerStore;
import com.game.player.store.PlayerStore.CreateOutcome;
import com.game.player.store.PlayerStore.CreateStatus;
import com.game.proto.content_guard.CheckTextResponse;
import com.game.proto.content_guard.TextVerdict;
import com.game.proto.login.CreatePlayerRequest;
import com.game.proto.login.CreatePlayerResponse;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ObjectProvider;

/**
 * 建角 bean 的装配（X16）：归属区来自会话、不来自 login 进程的 {@code game.zone-id}；合服映射是注入进来的 bean。
 * 只调装配方法、不起容器。
 */
class LoginHomeZoneWiringTest {

    private static final RedisKeys REDIS_KEYS = new RedisKeys(GameNamespace.of("game"));

    private static final String ACCOUNT = "robot_0001";

    private final LoginConfiguration configuration = new LoginConfiguration();
    private final PlayerStore store = mock(PlayerStore.class);
    private final CharacterRules rules = mock(CharacterRules.class);
    private final InMemoryLoginTokens tokens = new InMemoryLoginTokens();
    private final InMemoryLoginDevices devices = new InMemoryLoginDevices(3);
    private final AccountLogin accountLogin =
            new AccountLogin(LoginAuthenticator.passwordDisabled(tokens), store, tokens, devices);
    private final PlayerIdGenerator ids = new PlayerIdGenerator(new Snowflake(3), () -> true);
    private final LoginProperties props = new LoginProperties(null, null, null, null, null, null, null, null, null, null, null, null);

    private static SessionContext sessionIn(int zoneId) {
        return SessionContext.newBuilder().setGateNodeId(7).setGateInstanceId("gate-z" + zoneId)
                .setSessionId((7 << 17) | 5).setZoneId(zoneId).setAccount(ACCOUNT).build();
    }

    private CreatePlayerHandler handlerWith(Map<Integer, Integer> mergedInto) {
        when(rules.defaultClassId()).thenReturn(1);
        when(rules.roleNameRules()).thenReturn(new RoleNameRules(2, 12, "道友", 6, 5));
        when(store.listPlayers(ACCOUNT)).thenReturn(List.of());
        when(store.createPlayerWithinCap(any(), anyInt(), anyList(), any(Duration.class))).thenAnswer(inv -> {
            PlayerRow row = inv.getArgument(0);
            row.setName(inv.<List<String>>getArgument(2).get(0));
            return new CreateOutcome(CreateStatus.CREATED, List.of());
        });
        // 审核端口固定放行：没配审核时生产模式一律拒收，由最后一条用例单独核。
        ObjectProvider<CreatePlayerHandler.TextGuard> textGuard = mock();
        when(textGuard.getIfAvailable()).thenReturn((account, displayName) ->
                CheckTextResponse.newBuilder().setVerdict(TextVerdict.TEXT_VERDICT_PASS).build());
        ObjectProvider<ZoneCreateRolePolicy> createRolePolicy = mock();
        when(createRolePolicy.getIfAvailable(any())).thenReturn(ZoneCreateRolePolicy.OPEN);
        MergedZoneCache mergedZones = mock(MergedZoneCache.class);
        when(mergedZones.current()).thenReturn(MergedZoneResolver.of(mergedInto));
        return configuration.createPlayerHandler(store, rules, ids, props, new LoginMetrics(new SimpleMeterRegistry()),
                accountLogin, mock(RedissonClient.class), REDIS_KEYS, textGuard, createRolePolicy, mergedZones);
    }

    private static CreatePlayerResponse create(CreatePlayerHandler handler, SessionContext session) throws Exception {
        var reply = handler.handle(session, CreatePlayerRequest.getDefaultInstance()).get(5, TimeUnit.SECONDS);
        assertThat(reply.body()).isPresent();
        return CreatePlayerResponse.parseFrom(reply.body().get().toByteString());
    }

    @Test
    void 建角bean的归属区取会话zone_装配里没有进程zone() throws Exception {
        CreatePlayerHandler handler = handlerWith(Map.of());

        CreatePlayerResponse fromZone2 = create(handler, sessionIn(2));
        CreatePlayerResponse fromZone3 = create(handler, sessionIn(3));

        assertThat(fromZone2.hasErrorMessage()).isFalse();
        assertThat(fromZone3.hasErrorMessage()).isFalse();
        ArgumentCaptor<PlayerRow> inserted = ArgumentCaptor.forClass(PlayerRow.class);
        verify(store, org.mockito.Mockito.times(2)).createPlayerWithinCap(inserted.capture(), anyInt(), anyList(), any(Duration.class));
        assertThat(inserted.getAllValues()).extracting(PlayerRow::getZoneId).containsExactly(2, 3);
        assertThat(fromZone2.getPlayers(0).getPlayer().getZoneId()).isEqualTo(2);
        assertThat(fromZone3.getPlayers(0).getPlayer().getZoneId()).isEqualTo(3);
        // 建角前的设备数续期照旧接着（accountLogin::renewDevice）：两个区的 gate 各登记了一个设备。
        assertThat(devices.of(ACCOUNT)).hasSize(2);
    }

    @Test
    void 从已经合走的区建角照常_落库记会话的区_回包给合服之后的最终区() throws Exception {
        CreatePlayerResponse response = create(handlerWith(Map.of(2, 3)), sessionIn(2));

        ArgumentCaptor<PlayerRow> inserted = ArgumentCaptor.forClass(PlayerRow.class);
        verify(store).createPlayerWithinCap(inserted.capture(), anyInt(), anyList(), any(Duration.class));
        assertThat(inserted.getValue().getZoneId()).isEqualTo(2);
        assertThat(response.getPlayers(0).getPlayer().getZoneId()).isEqualTo(3);
    }

    @Test
    void 生产模式未启用内容安全时建角审核必须fail_closed_开发模式保持可选() {
        var prodGuard = LoginConfiguration.resolveTextGuard(null, props);
        assertThat(prodGuard).isNotNull();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> prodGuard.checkRoleName("acc", "道友"))
                .isInstanceOf(IllegalStateException.class);
        LoginProperties devProps = new LoginProperties("dev", null, null, null, null, null, null, null, null, null, null, null);
        assertThat(LoginConfiguration.resolveTextGuard(null, devProps)).isNull();
    }
}
