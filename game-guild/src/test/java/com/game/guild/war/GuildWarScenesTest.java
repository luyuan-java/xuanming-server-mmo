package com.game.guild.war;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.api.asset.SceneAssetEndpoint;
import com.game.api.proto.SceneBattleCall;
import com.game.api.proto.SceneBattleReply;
import com.game.api.proto.SceneBattleStatus;
import com.game.common.deadline.Deadline;
import com.game.discovery.location.PlayerLocationDirectory.HolderRead;
import com.game.discovery.location.PlayerLocationDirectory.LocationStatus;
import com.game.discovery.location.SceneAssetLocator.Failure;
import com.game.discovery.location.SceneAssetLocator.Found;
import com.game.discovery.location.SceneAssetLocator.NoHolder;
import com.game.discovery.location.SceneAssetLocator.Resolution;
import com.game.discovery.location.SceneAssetLocator.ResolveResult;
import com.game.discovery.proto.PlayerLocation;
import com.game.guild.war.GuildWarService.RecommendedChannel;
import com.game.guild.war.GuildWarService.SceneLocation;
import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.CaptureGarrisonSnapshotRequest;
import com.game.proto.CaptureGarrisonSnapshotResponse;
import com.game.proto.SceneChannelDirectory;
import com.game.proto.SceneChannelInfo;
import com.game.proto.SceneChannelState;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** 帮战的场景侧端口：分线号与推荐线怎么从目录里挑、读不到时整批作废、抓拍应答怎么分「稍后再试」与「故障」。 */
class GuildWarScenesTest {

    private static final long PLAYER = 101L;
    private static final long OTHER = 202L;
    private static final PlayerLocation AT = PlayerLocation.newBuilder().setPlayerId(PLAYER).setZoneId(2).setSceneNodeId(7)
            .setSceneId(9002L).setSceneConfigId(3).build();
    private static final SceneAssetEndpoint NODE = new SceneAssetEndpoint(2, 7, "inst-a", "127.0.0.1", 21001);

    private byte[] directory = SceneChannelDirectory.newBuilder().setZoneId(2).setSceneConfigId(3)
            .addChannels(channel(9001L, 1, SceneChannelState.SCENE_CHANNEL_STATE_FULL))
            .addChannels(channel(9002L, 2, SceneChannelState.SCENE_CHANNEL_STATE_BUSY)).build().toByteArray();
    private final Map<Long, CompletableFuture<HolderRead>> holders = new HashMap<>(Map.of(PLAYER, online(AT)));
    private final Map<Long, CompletableFuture<Long>> locks = new HashMap<>();
    private Resolution resolution = new Found(AT, NODE);
    private SceneBattleReply reply = SceneBattleReply.getDefaultInstance();
    private final AtomicReference<SceneBattleCall> sent = new AtomicReference<>();

    private final GuildWarScenes scenes = new GuildWarScenes(
            pid -> holders.getOrDefault(pid, read(LocationStatus.MISSING, null)),
            pid -> locks.getOrDefault(pid, CompletableFuture.completedFuture(0L)),
            pid -> CompletableFuture.completedFuture(resolution),
            (zone, config) -> zone == 2 && config == 3 ? directory : null,
            (endpoint, call, timeout) -> {
                sent.set(call);
                return CompletableFuture.completedFuture(reply);
            });

    private static SceneChannelInfo channel(long sceneId, int no, SceneChannelState state) {
        return SceneChannelInfo.newBuilder().setSceneId(sceneId).setChannelNo(no).setState(state).build();
    }

    private static CompletableFuture<HolderRead> online(PlayerLocation at) {
        return read(LocationStatus.ONLINE, at);
    }

    private static CompletableFuture<HolderRead> read(LocationStatus status, PlayerLocation at) {
        return CompletableFuture.completedFuture(new HolderRead(status, at, status == LocationStatus.ERROR ? "broken" : null));
    }

    private static Deadline budget() {
        return Deadline.after(3_000);
    }

    private Map<Long, SceneLocation> locate() {
        return scenes.locate(2, List.of(PLAYER, OTHER, PLAYER, 0L), budget());
    }

    @Test
    void 在线玩家带真实图号与所在分线_目录里没有这条线时线号为0_记录没带区号按请求的区() {
        holders.put(OTHER, online(AT.toBuilder().setPlayerId(OTHER).setZoneId(0).setSceneId(9001L).build()));
        assertThat(locate()).containsOnly(Map.entry(PLAYER, new SceneLocation(3, 2, 9002L, 2)), Map.entry(OTHER, new SceneLocation(3, 1, 9001L, 2)));
        holders.put(OTHER, online(AT.toBuilder().setPlayerId(OTHER).setZoneId(5).build()));
        assertThat(locate()).as("分线按他此刻所在的区找，不按请求的区").containsEntry(OTHER, new SceneLocation(3, 0, 9002L, 5));
        directory = null;
        assertThat(locate()).containsEntry(PLAYER, new SceneLocation(3, 0, 9002L, 2));
    }

    @Test
    void 不在线与记录损坏的人不在结果里_不影响同批的别人() {
        for (LocationStatus status : List.of(LocationStatus.MISSING, LocationStatus.RECONNECT_LEASE, LocationStatus.LOGGED_OUT, LocationStatus.ERROR)) {
            holders.put(OTHER, read(status, null));
            assertThat(locate()).as(status.name()).containsOnlyKeys(PLAYER);
        }
    }

    @Test
    void 位置_战斗锁_分线目录任何一处读不到都抛出_不当成不在线或没在打() {
        locks.put(OTHER, CompletableFuture.completedFuture(77L));
        assertThat(scenes.battlesOf(List.of(PLAYER, OTHER), budget())).containsOnly(Map.entry(OTHER, 77L));
        locks.put(PLAYER, CompletableFuture.failedFuture(new IllegalStateException("redis down")));
        assertThatThrownBy(() -> scenes.battlesOf(List.of(PLAYER, OTHER), budget())).isInstanceOf(RuntimeException.class);

        directory = new byte[] {(byte) 0xFF};
        assertThatThrownBy(this::locate).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> scenes.recommendedChannel(2, 3)).isInstanceOf(IllegalStateException.class);

        holders.put(OTHER, CompletableFuture.failedFuture(new IllegalStateException("redis down")));
        assertThatThrownBy(this::locate).isInstanceOf(RuntimeException.class);
    }

    @Test
    void 推荐线先挑畅通或繁忙的_都不是就给第一条_没有目录就没有推荐() {
        assertThat(scenes.recommendedChannel(2, 3)).isEqualTo(new RecommendedChannel(9002L, 2));
        directory = SceneChannelDirectory.newBuilder()
                .addChannels(channel(9001L, 1, SceneChannelState.SCENE_CHANNEL_STATE_FULL))
                .addChannels(channel(9003L, 3, SceneChannelState.SCENE_CHANNEL_STATE_CLOSING)).build().toByteArray();
        assertThat(scenes.recommendedChannel(2, 3)).isEqualTo(new RecommendedChannel(9001L, 1));
        assertThat(scenes.recommendedChannel(2, 4)).isEqualTo(RecommendedChannel.NONE);
        assertThat(scenes.recommendedChannel(0, 3)).isEqualTo(RecommendedChannel.NONE);
    }

    @Test
    void 抓拍发给持有者节点并原样交回应答() throws Exception {
        CaptureGarrisonSnapshotResponse body = CaptureGarrisonSnapshotResponse.newBuilder()
                .setSnapshot(BattlePlayerSnapshot.newBuilder().setPlayerId(PLAYER)).build();
        reply = SceneBattleReply.newBuilder().setStatus(SceneBattleStatus.SCENE_BATTLE_HANDLED).setBody(body.toByteString()).build();

        assertThat(scenes.captureGarrisonSnapshot(PLAYER, budget())).contains(body);
        assertThat(sent.get().getTargetInstanceId()).isEqualTo("inst-a");
        assertThat(sent.get().getPlayerId()).isEqualTo(PLAYER);
        assertThat(CaptureGarrisonSnapshotRequest.parseFrom(sent.get().getBody()).getPlayerId()).isEqualTo(PLAYER);
    }

    @Test
    void 没有节点持有与实例不符回空_定位故障过载与坏应答都抛出() {
        reply = SceneBattleReply.newBuilder().setStatus(SceneBattleStatus.SCENE_BATTLE_NOT_HERE).build();
        assertThat(scenes.captureGarrisonSnapshot(PLAYER, budget())).isEmpty();
        for (SceneBattleStatus status : new SceneBattleStatus[] {SceneBattleStatus.SCENE_BATTLE_OVERLOADED,
                SceneBattleStatus.SCENE_BATTLE_STATUS_UNSPECIFIED}) {
            reply = SceneBattleReply.newBuilder().setStatus(status).build();
            assertThatThrownBy(() -> scenes.captureGarrisonSnapshot(PLAYER, budget())).isInstanceOf(IllegalStateException.class);
        }
        resolution = new NoHolder(ResolveResult.LEASE);
        assertThat(scenes.captureGarrisonSnapshot(PLAYER, budget())).isEmpty();
        resolution = new Failure("redis down");
        assertThatThrownBy(() -> scenes.captureGarrisonSnapshot(PLAYER, budget())).isInstanceOf(IllegalStateException.class);
    }
}
