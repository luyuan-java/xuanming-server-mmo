package com.game.scene.battle;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.proto.PlayerLeave;
import com.game.api.proto.SceneBattleCall;
import com.game.api.proto.SceneBattleReply;
import com.game.api.proto.SceneBattleStatus;
import com.game.player.store.state.BagItemState;
import com.game.player.store.state.BagState;
import com.game.player.store.state.PetEntry;
import com.game.player.store.state.PetState;
import com.game.player.store.state.PlayerState;
import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.CaptureGarrisonSnapshotRequest;
import com.game.proto.CaptureGarrisonSnapshotResponse;
import com.game.scene.player.BagType;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.WorldTestAccess;
import com.google.protobuf.ByteString;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/** 帮战守旗阵抓拍（基线用例 {@code GarrisonSnapshotKeepsOnlyTheBuildAndChangesNothing}）：只读、只留养成；拒绝时回原因、不填快照。 */
class GarrisonSnapshotTest {

    private static final int SESSION = 11;
    private static final long PLAYER = 1001;
    private static final int BATTLE_ITEM = 11;
    private static final int TIMED_BUFF = 11103;

    private final BattleFixture f = new BattleFixture();

    private CaptureGarrisonSnapshotResponse capture(long playerId) {
        return f.battle.captureGarrisonSnapshot(CaptureGarrisonSnapshotRequest.newBuilder().setPlayerId(playerId).build());
    }

    private void assertRefused(long playerId, int tip) {
        CaptureGarrisonSnapshotResponse response = capture(playerId);
        assertThat(response.getErrorMessage().getId()).isEqualTo(tip);
        assertThat(response.hasSnapshot()).isFalse();
    }

    @Test
    void 只留养成_满血满蓝不带场外状态_战斗中也给且什么都不改() {
        ScenePlayer player = f.enter(SESSION, PLAYER, PlayerState.newBuilder()
                .setBag(BagState.newBuilder().addItems(BagItemState.newBuilder().setItemUuid(501).setConfigId(BATTLE_ITEM)
                        .setStackSize(2).setPos(0).setBagType(BagType.INVENTORY.code()).setAcquireSeq(501)))
                .setPets(PetState.newBuilder().setActivePetId(9_001)
                        .addPets(PetEntry.newBuilder().setPetId(9_001).setPetTableId(6).setLevel(1).setHealth(1).setMana(1)))
                .build());
        player.attributes().setHealth(40);
        player.attributes().setMana(10);
        assertThat(player.realtimeBuffs().apply(BattleFixture.CONFIG.buff().find(TIMED_BUFF).orElseThrow(), player.entity(),
                f.clock.epochMillis(), id -> BattleFixture.CONFIG.buff().find(id).orElse(null))).isNotNull();

        // 夹具前提：同一名玩家的备战快照确实带着这些场外状态
        BattlePlayerSnapshot live = f.prepared(PLAYER, 7).getSnapshot();
        assertThat(live.getItemsCount()).isEqualTo(1);
        assertThat(live.getBuffsCount()).isEqualTo(1);
        assertThat(live.hasRouting()).isTrue();
        assertThat(live.getTableFingerprint()).isNotEmpty();
        assertThat(live.getBaseAttributes().getHealth()).isEqualTo(40);
        assertThat(live.getPets(0).getBaseAttributes().getHealth()).isLessThan(live.getPets(0).getMaxHealth());
        BattleFreeze freeze = player.battle().freeze();
        f.locks.clearCalls();

        BattlePlayerSnapshot build = capture(PLAYER).getSnapshot();

        BattlePlayerSnapshot.Builder expected = live.toBuilder().clearItems().clearBuffs().clearRouting().clearTableFingerprint()
                .setPetCaptureSlots(0).setAiControlled(true).setTeamIndex(1);
        expected.getBaseAttributesBuilder().setHealth(live.getMaxHealth()).setMana(live.getMaxMana());
        expected.getPetsBuilder(0).getBaseAttributesBuilder()
                .setHealth(live.getPets(0).getMaxHealth()).setMana(live.getPets(0).getMaxMana());
        assertThat(build).as("除了隔离掉的场外状态，养成与备战快照逐字段相同").isEqualTo(expected.build());

        assertThat(player.battle().freeze()).as("原来那局的冻结不动").isSameAs(freeze);
        assertThat(f.locks.calls()).as("只读：零 Redis 调用").isEmpty();
        assertThat(player.attributes().health()).isEqualTo(40);
        assertThat(player.realtimeBuffs().activeBuffs()).hasSize(1);
    }

    @Test
    void 拒绝时回原因_不填快照() {
        ScenePlayer player = f.enter(SESSION, PLAYER);
        assertRefused(0, PlayerBattleService.INVALID_PARAMETER);
        assertRefused(PLAYER + 1, PlayerBattleService.ENTITY_NULL);

        f.routingAvailable = false;
        assertRefused(PLAYER, PlayerBattleService.SERVICE_UNAVAILABLE);
        f.routingAvailable = true;

        WorldTestAccess.startEvacuating(player);
        assertRefused(PLAYER, PlayerBattleService.ENTITY_NULL);
        WorldTestAccess.clearSwitch(player);

        f.world.withConnectionLostHold(true);
        f.world.onPlayerLeave(BattleFixture.LINK, PlayerLeave.newBuilder().setSessionId(SESSION).setPlayerId(PLAYER).build());
        assertThat(player.session()).as("断线保留中：没有活会话").isNull();
        assertRefused(PLAYER, PlayerBattleService.FEATURE_UNAVAILABLE);

        ScenePlayer hosted = f.enter(SESSION + 1, PLAYER + 2);
        hosted.setAfkPassExpiresAt(f.clock.epochMillis() / 1000 + 3_600);
        f.world.onPlayerLeave(BattleFixture.LINK, PlayerLeave.newBuilder().setSessionId(SESSION + 1).setPlayerId(PLAYER + 2).build());
        assertThat(hosted.connectionLostHold().hostingStarted()).as("离线托管能参战").isTrue();
        assertRefused(PLAYER + 2, PlayerBattleService.FEATURE_UNAVAILABLE);
    }

    @Test
    void 提供方_正常回契约应答_解析失败回1005_实例不符回NOT_HERE() throws Exception {
        f.enter(SESSION, PLAYER);
        SceneBattleProvider provider = new SceneBattleProvider(() -> f.battle, BattleFixture.SCENE_INSTANCE, f.logic, 1, Runnable::run,
                f.battleMetrics);
        ByteString request = CaptureGarrisonSnapshotRequest.newBuilder().setPlayerId(PLAYER).build().toByteString();

        CompletableFuture<SceneBattleReply> captured = provider.captureGarrisonSnapshot(call(BattleFixture.SCENE_INSTANCE, request));
        assertThat(captured).as("在逻辑线程上拍").isNotDone();
        f.drain();
        assertThat(captured.join().getStatus()).isEqualTo(SceneBattleStatus.SCENE_BATTLE_HANDLED);
        assertThat(CaptureGarrisonSnapshotResponse.parseFrom(captured.join().getBody()).getSnapshot().getPlayerId()).isEqualTo(PLAYER);

        SceneBattleReply garbage = provider.captureGarrisonSnapshot(
                call(BattleFixture.SCENE_INSTANCE, ByteString.copyFrom(new byte[] {(byte) 0xFF, (byte) 0xFF}))).join();
        assertThat(CaptureGarrisonSnapshotResponse.parseFrom(garbage.getBody()).getErrorMessage().getId())
                .isEqualTo(PlayerBattleService.INVALID_PARAMETER);
        assertThat(provider.captureGarrisonSnapshot(call("scene-instance-old", request)).join().getStatus())
                .isEqualTo(SceneBattleStatus.SCENE_BATTLE_NOT_HERE);
        assertThat(provider.inFlight()).isZero();
        assertThat(f.count("game.scene.battle.rpc", "method", "garrison_snapshot", "result", "handled")).isEqualTo(2);
    }

    private static SceneBattleCall call(String instance, ByteString body) {
        return SceneBattleCall.newBuilder().setTargetInstanceId(instance).setPlayerId(PLAYER).setBody(body).build();
    }
}
