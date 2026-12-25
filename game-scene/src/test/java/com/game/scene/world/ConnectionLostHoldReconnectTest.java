package com.game.scene.world;

import static com.game.scene.world.SceneWorldTest.enterFrame;
import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.proto.ExitGameReason;
import com.game.api.proto.PlayerLeave;
import com.game.proto.ActorDestroyS2C;
import com.game.scene.testing.RecordingSink;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 重连、顶号、换 gate 是同一条路：login 请旧实例让出，他带着新的一代重新加载。旁人看不出他换过实例
 * （主仓 {@code player-connection-lost-hold.md} §5 第 3 步：接回时他不离场，只有新客户端重新拿一遍进场画面）。
 */
class ConnectionLostHoldReconnectTest extends MovementFixture {

    private static final long RETURNING = 1001;
    private static final long NEIGHBOUR = 1002;

    @BeforeEach
    void holdLostConnections() {
        world.withConnectionLostHold(true);
    }

    @Test
    void 断线重连回到原处_旁人什么也收不到_实体号与朝向不变_新客户端拿到整套进场画面() {
        ScenePlayer before = enterNew(11, RETURNING);
        ScenePlayer neighbour = enterNew(12, NEIGHBOUR);
        moveStop(11, RETURNING, new Vec3(181, 200, 0), FACING, 1);
        world.step();
        disconnect(11, RETURNING);
        sink.clear();

        takeOver(RETURNING, 1);
        ScenePlayer after = comeBack(21, RETURNING, 2, scene);

        assertThat(after).isNotSameAs(before);
        assertThat(after.entity()).isEqualTo(before.entity());
        assertThat(after.position()).isEqualTo(new Vec3(181, 200, 0));
        assertThat(after.rotation()).isEqualTo(FACING);
        assertThat(after.connectionLostHold()).isNull();
        assertThat(sink.messageIdsTo(LINK, 21)).startsWith(79, 21, 47);
        assertThat(scene.watchers(after)).containsExactly(neighbour);

        steps(2);
        clock.advanceSeconds(10);
        world.sweepConnectionLostHolds();
        assertThat(sink.to(LINK, 12)).isEmpty();
    }

    @Test
    void 在线被顶号时正在走_旁人只看到他停下() {
        ScenePlayer before = enterNew(11, RETURNING);
        enterNew(12, NEIGHBOUR);
        moveStart(11, RETURNING, SPAWN, FACING, new Vec3(1, 0, 0), 1);
        world.step();
        sink.clear();

        takeOver(RETURNING, 1);
        WorldTestAccess.assertStoppedMove(sink.to(LINK, 12), before);
        assertThat(sink.kicks()).extracting(RecordingSink.Kicked::sessionId).containsExactly(11);

        ScenePlayer after = comeBack(21, RETURNING, 2, scene);
        assertThat(after.entity()).isEqualTo(before.entity());
        assertThat(sink.to(LINK, 12)).hasSize(1);
    }

    @Test
    void 没有回来_满5秒旁人才收到51_之后再登录是新的实体号() throws Exception {
        ScenePlayer before = enterNew(11, RETURNING);
        enterNew(12, NEIGHBOUR);
        sink.clear();
        takeOver(RETURNING, 1);

        clock.advanceMillis(4_999);
        world.sweepConnectionLostHolds();
        assertThat(sink.to(LINK, 12)).isEmpty();
        clock.advanceMillis(1);
        world.sweepConnectionLostHolds();
        assertThat(sink.messageIdsTo(LINK, 12)).containsExactly(51);
        assertThat(ActorDestroyS2C.parseFrom(sink.to(LINK, 12).getFirst().getSerializedMessage()).getEntity())
                .isEqualTo(before.entity());

        ScenePlayer after = comeBack(21, RETURNING, 2, scene);
        assertThat(after.entity()).isNotEqualTo(before.entity());
        assertThat(sink.messageIdsTo(LINK, 12)).containsExactly(51, 21);
    }

    @Test
    void 回到别的场景_原来的旁人收到51_那边的人收到21_实体号沿用() {
        Scene second = world.createScene(2);
        ScenePlayer before = enterNew(11, RETURNING);
        enterNew(12, NEIGHBOUR);
        world.switchScene(enterNew(13, 1003), second);
        sink.clear();

        takeOver(RETURNING, 1);
        ScenePlayer after = comeBack(21, RETURNING, 2, second);

        assertThat(after.entity()).isEqualTo(before.entity());
        assertThat(sink.messageIdsTo(LINK, 12)).containsExactly(51);
        assertThat(sink.messageIdsTo(LINK, 13)).containsExactly(21);
        clock.advanceSeconds(5);
        world.sweepConnectionLostHolds();
        assertThat(sink.messageIdsTo(LINK, 12)).as("51 只发一次").containsExactly(51);
    }

    /** 他不在的几秒里旁人照常走动、换场景、新来；回来那一刻按每个人的客户端还显示着什么来补。 */
    @Test
    void 空档里旁人走远_换过场景_新来_回来时各得其所() {
        enterNew(11, RETURNING);
        ScenePlayer near = enterNew(12, NEIGHBOUR);
        ScenePlayer far = enterNew(13, 1003);
        ScenePlayer switched = enterNew(14, 1004);
        Scene second = world.createScene(2);
        takeOver(RETURNING, 1);

        scene.relocate(near, new Vec3(SPAWN.x() + 60, SPAWN.y(), SPAWN.z()));
        scene.relocate(far, new Vec3(SPAWN.x() + 120, SPAWN.y(), SPAWN.z()));
        world.switchScene(switched, second);
        world.switchScene(switched, scene);
        ScenePlayer newcomer = enterNew(15, 1005);
        sink.clear();
        ScenePlayer after = comeBack(21, RETURNING, 2, scene);

        assertThat(sink.to(LINK, 12)).as("60 米：没到出视野的距离，接着看得见").isEmpty();
        assertThat(sink.messageIdsTo(LINK, 13)).as("120 米：看不见了").containsExactly(51);
        assertThat(sink.messageIdsTo(LINK, 14)).as("换过场景，客户端的画面是新的").containsExactly(21);
        assertThat(sink.messageIdsTo(LINK, 15)).containsExactly(21);
        assertThat(scene.watchers(after)).containsExactlyInAnyOrder(near, switched, newcomer);
        assertThat(scene.watching(after)).containsExactlyInAnyOrder(near, switched, newcomer);
    }

    @Test
    void 回来时进场失败_到点照样给旁人发51() {
        enterNew(11, RETURNING);
        enterNew(12, NEIGHBOUR);
        sink.clear();
        takeOver(RETURNING, 1);

        world.onPlayerEnter(LINK, enterFrame(21, RETURNING, scene.sceneId(), 2));
        repo.takeLoad().complete(new PlayerRepository.LoadResult.NotFound());
        assertThat(sink.to(LINK, 12)).isEmpty();
        clock.advanceSeconds(5);
        world.sweepConnectionLostHolds();
        assertThat(sink.messageIdsTo(LINK, 12)).containsExactly(51);
    }

    @Test
    void 重连用的会话上还挂着别的角色_先请那个角色离场() {
        enterNew(11, RETURNING);
        disconnect(11, RETURNING);
        enterNew(22, NEIGHBOUR);

        takeOver(RETURNING, 1);
        ScenePlayer after = comeBack(22, RETURNING, 2, scene);

        assertThat(world.playerById(NEIGHBOUR)).isNull();
        assertThat(after.session()).isEqualTo(new SessionKey(LINK, 22));
    }

    private void disconnect(int sessionId, long playerId) {
        world.onPlayerLeave(LINK, PlayerLeave.newBuilder().setSessionId(sessionId).setPlayerId(playerId)
                .setReason(ExitGameReason.EXIT_GAME_REASON_DISCONNECTED).build());
        assertThat(world.playerById(playerId).connectionLostHold()).isNotNull();
    }

    /** login 请旧实例让出，再夺到下一代。 */
    private void takeOver(long playerId, long epoch) {
        world.onTakeoverRequested(playerId, epoch);
        assertThat(world.playerById(playerId)).isNull();
        repo.claim(playerId, epoch + 1);
    }

    private ScenePlayer comeBack(int sessionId, long playerId, long epoch, Scene target) {
        world.onPlayerEnter(LINK, enterFrame(sessionId, playerId, target.sceneId(), epoch));
        repo.completeAll();
        return world.playerById(playerId);
    }
}
