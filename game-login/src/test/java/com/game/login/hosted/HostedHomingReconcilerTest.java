package com.game.login.hosted;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.game.api.SceneDirectoryService;
import com.game.api.SceneHostedPlacementService;
import com.game.api.proto.AssignSceneRequest;
import com.game.api.proto.AssignSceneResponse;
import com.game.api.proto.HostedPlacementReply;
import com.game.api.proto.HostedPlacementRequest;
import com.game.api.proto.PlayerEnter;
import com.game.api.proto.SceneNodeInfo;
import com.game.api.rpc.NodeRpcClients;
import com.game.common.release.ReleaseTrack;
import com.game.common.zone.MergedZoneResolver;
import com.game.discovery.NodeDirectory;
import com.game.discovery.presence.HostedRoles;
import com.game.discovery.presence.HostedRoles.Homing;
import com.game.login.metrics.LoginMetrics;
import com.game.player.store.AccountLifecycle;
import com.game.player.store.PlayerRow;
import com.game.player.store.PlayerStore;
import com.game.player.store.PlayerStore.ClaimResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 离线托管归位：从每轮的入口调，看它对库、scene-manager 与目标 scene 各做了什么。 */
class HostedHomingReconcilerTest {

    private static final long NOW = 1_800_000_000_000L;
    private static final long PLAYER = 7001L;
    private static final int ZONE = 3;
    private static final Homing HOMING = new Homing(ZONE, 8, 5, 205, 6, NOW / 1000 + 3600, 0);
    private static final SceneNodeInfo NODE = SceneNodeInfo.newBuilder().setZoneId(ZONE).setNodeId(4)
            .setInstanceId("scene-4-a").setRpcHost("10.0.0.4").setRpcPort(21000).build();

    private final HostedRoles hostedRoles = mock(HostedRoles.class);
    private final PlayerStore store = mock(PlayerStore.class);
    private final SceneDirectoryService scenes = mock(SceneDirectoryService.class);
    @SuppressWarnings("unchecked")
    private final NodeDirectory<SceneNodeInfo> nodes = mock(NodeDirectory.class);
    @SuppressWarnings("unchecked")
    private final NodeRpcClients<SceneHostedPlacementService> clients = mock(NodeRpcClients.class);
    private final SceneHostedPlacementService scene = mock(SceneHostedPlacementService.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final PlayerRow row = new PlayerRow();
    private MergedZoneResolver mergedZones = MergedZoneResolver.of(Map.of());
    private final HostedHomingReconciler reconciler = new HostedHomingReconciler(hostedRoles, store, scenes, nodes,
            clients, new LoginMetrics(meters), () -> mergedZones, () -> NOW);

    @BeforeEach
    void setUp() {
        row.setPlayerId(PLAYER);
        row.setAccount("acc");
        row.setZoneId(ZONE);
        row.setOwnerRevision(5);
        row.setOwnerEpoch(8);
        row.setSceneConfigId(12);
        when(store.findPlayer(PLAYER)).thenReturn(Optional.of(row));
        when(store.readAccountLifecycle("acc", false)).thenReturn(Optional.empty());
        claims(new ClaimResult.Claimed(9));
        when(hostedRoles.writeHomingAsync(anyLong(), any(), anyLong())).thenReturn(CompletableFuture.completedFuture(null));
        when(scenes.assign(any())).thenReturn(CompletableFuture.completedFuture(AssignSceneResponse.newBuilder()
                .setSceneNodeId(4).setSceneId(99_000_001L).setSceneConfigId(12).build()));
        when(nodes.findAsync(ZONE, 4)).thenReturn(CompletableFuture.completedFuture(Optional.of(NODE)));
        when(clients.call(eq(new NodeRpcClients.Target("10.0.0.4", 21000, "scene-4-a")), any(), any())).thenAnswer(
                call -> call.<Function<SceneHostedPlacementService, Object>>getArgument(2).apply(scene));
        replies(CompletableFuture.completedFuture(HostedPlacementReply.newBuilder().setAccepted(true).build()));
    }

    private void claims(ClaimResult result) {
        when(store.claimOwnership(PLAYER, "acc", 5, HostedHomingReconciler.CALL_TIMEOUT)).thenReturn(result);
    }

    private void replies(CompletableFuture<HostedPlacementReply> reply) {
        when(scene.place(any())).thenReturn(reply);
    }

    private void run(Homing homing) {
        when(hostedRoles.takeLost(NOW, HostedHomingReconciler.BATCH))
                .thenReturn(new HostedRoles.Batch(1, List.of(new HostedRoles.Lost(PLAYER, homing))));
        reconciler.runOnce();
    }

    private double count(String result) {
        return meters.get("game.login.hosted.homings").tag("result", result).counter().count();
    }

    @Test
    void 没有节点负责的托管角色_按存档的地图在所在区要落点_带断开那次登录的身份放回去() {
        run(HOMING);

        verify(scenes).assign(AssignSceneRequest.newBuilder().setZoneId(ZONE).setPlayerId(PLAYER)
                .setPreferredSceneConfigId(12).build());
        verify(scene).place(HostedPlacementRequest.newBuilder().setTargetInstanceId("scene-4-a")
                .setEnter(PlayerEnter.newBuilder().setSessionId(205).setPlayerId(PLAYER).setSceneId(99_000_001L)
                        .setOwnerEpoch(9).setAccount("acc").setOwnerRevision(5).setLoginGeneration(6)
                        .setHostedPlacement(true)).build());
        verify(hostedRoles).writeHomingAsync(PLAYER, HOMING.withOwnerEpoch(9), NOW);
        verify(hostedRoles, never()).forget(anyLong());
        verify(store, never()).releaseOwnership(anyLong(), anyLong());
        assertThat(count("placed")).isEqualTo(1);
    }

    @Test
    void 所在区已经并进别的区_放到并入的区() {
        mergedZones = MergedZoneResolver.of(Map.of(ZONE, 9));
        when(nodes.findAsync(9, 4)).thenReturn(CompletableFuture.completedFuture(Optional.of(NODE)));
        run(HOMING);

        verify(scenes).assign(AssignSceneRequest.newBuilder().setZoneId(9).setPlayerId(PLAYER)
                .setPreferredSceneConfigId(12).build());
        assertThat(count("placed")).isEqualTo(1);
    }

    @Test
    void 归位信息作废的_清掉且不夺权() {
        row.setOwnerEpoch(9);
        run(HOMING);
        row.setOwnerEpoch(8);
        row.setOwnerRevision(6);
        run(HOMING);
        row.setOwnerRevision(5);
        row.setTradeListingId(1);
        run(HOMING);
        row.setTradeListingId(0);
        run(new Homing(ZONE, 8, 5, 205, 6, NOW / 1000 + 59, 0));
        run(new Homing(ZONE, 8, 5, 205, 6, NOW / 1000 + 3600, NOW));
        when(store.readAccountLifecycle("acc", false)).thenReturn(Optional.of(new AccountLifecycle("acc", "",
                AccountLifecycle.DELETION_PENDING, 0, 0, 0, AccountLifecycle.SOURCE_USER, 0)));
        run(HOMING);
        when(store.findPlayer(PLAYER)).thenReturn(Optional.empty());
        run(HOMING);

        verify(hostedRoles, times(7)).forget(PLAYER);
        verify(store, never()).claimOwnership(anyLong(), anyString(), anyLong(), any());
        assertThat(count("outdated")).isEqualTo(7);
    }

    @Test
    void 归属还有节点持有_不动他() {
        claims(new ClaimResult.Held(8));
        run(HOMING);

        verify(scene, never()).place(any());
        verify(hostedRoles, never()).forget(anyLong());
        assertThat(count("held")).isEqualTo(1);
    }

    @Test
    void 读角色与夺权之间他登录过又退出了_释放夺到的归属() {
        claims(new ClaimResult.Claimed(10));
        run(HOMING);

        verify(store).releaseOwnership(PLAYER, 10);
        verify(hostedRoles).forget(PLAYER);
        verify(scene, never()).place(any());
    }

    @Test
    void 没有场景_目标节点已不在目录里_都不夺权() throws Exception {
        when(nodes.findAsync(ZONE, 4)).thenReturn(CompletableFuture.completedFuture(Optional.empty()));
        run(HOMING);
        when(scenes.assign(any())).thenReturn(CompletableFuture.completedFuture(
                AssignSceneResponse.newBuilder().setTipId(3023).build()));
        run(HOMING);

        verify(store, never()).claimOwnership(anyLong(), anyString(), anyLong(), any());
        verify(hostedRoles, never()).forget(anyLong());
        assertThat(count("no_scene")).isEqualTo(2);
    }

    @Test
    void 目标没受理就释放归属_没有回音就留给租约到期() {
        replies(CompletableFuture.completedFuture(HostedPlacementReply.getDefaultInstance()));
        run(HOMING);
        verify(store).releaseOwnership(PLAYER, 9);
        assertThat(count("no_scene")).isEqualTo(1);

        replies(CompletableFuture.failedFuture(new TimeoutException()));
        run(HOMING);
        verify(store, times(1)).releaseOwnership(anyLong(), anyLong());
        assertThat(count("error")).isEqualTo(1);
    }

    @Test
    void 归位对账是全服的后台工作_金丝雀副本不跑() {
        reconciler.start(ReleaseTrack.CANARY);
        assertThat(reconciler.isRunning()).isFalse();

        reconciler.start(ReleaseTrack.STABLE);
        assertThat(reconciler.isRunning()).isTrue();
        reconciler.stop();
    }

    @Test
    void 一批取满就接着取() {
        when(hostedRoles.takeLost(NOW, HostedHomingReconciler.BATCH))
                .thenReturn(new HostedRoles.Batch(HostedHomingReconciler.BATCH, List.of()))
                .thenReturn(new HostedRoles.Batch(0, List.of()));
        reconciler.runOnce();
        verify(hostedRoles, times(2)).takeLost(NOW, HostedHomingReconciler.BATCH);
    }
}
