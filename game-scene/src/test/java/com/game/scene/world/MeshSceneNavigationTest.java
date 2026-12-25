package com.game.scene.world;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.navigation.ServerNavMeshQuery;
import com.game.proto.Rotation;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.testing.Contracts;
import com.game.scene.testing.FakePlayerRepository;
import com.game.scene.testing.FakeSceneTables;
import com.game.scene.testing.ManualClock;
import com.game.scene.testing.RecordingSink;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalInt;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 副本网格（{@code dungeon_scene.bin}）接进场景后的裁决。从出生点 (180, 200) 沿 x 走到约 196 是墙，过了约 242 又是地面，
 * 两边连通但要绕路；中间的 (220, 200) 离地面二十多米。
 */
class MeshSceneNavigationTest {

    private static final Vec3 SPAWN = new Vec3(180, 200, 0);
    private static final Vec3 BEYOND_WALL = new Vec3(244, 200, 0);
    private static final Vec3 OFF_MESH = new Vec3(220, 200, 0);

    private static Path file;
    private static ServerNavMeshQuery mesh;
    private static MeshSceneNavigation navigation;

    @BeforeAll
    static void load() {
        file = CurrentMapNavigationTest.configRoot().resolve("navmesh/mset/dungeon_scene.bin");
        mesh = ConfigSceneTables.loadMesh(file);
        navigation = new MeshSceneNavigation(mesh, SPAWN);
    }

    @Test
    void 地面上照走_撞墙退到墙前_起点不在网格上就不动() {
        assertNear(navigation.spawn(), SPAWN);
        SceneNavigation.Move clear = navigation.trace(SPAWN, new Vec3(190, 200, 0));
        assertThat(clear.blocked()).isFalse();
        assertNear(clear.position(), new Vec3(190, 200, 0));

        SceneNavigation.Move wall = navigation.trace(SPAWN, BEYOND_WALL);
        assertThat(wall.blocked()).isTrue();
        assertThat(wall.position().x()).isBetween(195.9, 196.0);

        assertThat(navigation.trace(OFF_MESH, SPAWN)).isEqualTo(new SceneNavigation.Move(OFF_MESH, true));
    }

    @Test
    void 上报时起点不在网格上_上报点能落就落那里_否则回出生点() {
        SceneNavigation.Move guided = navigation.traceReported(OFF_MESH, BEYOND_WALL);
        assertThat(guided.blocked()).isTrue();
        assertNear(guided.position(), BEYOND_WALL);
        assertThat(navigation.traceReported(OFF_MESH, new Vec3(221, 200, 0)))
                .isEqualTo(new SceneNavigation.Move(navigation.spawn(), true));
    }

    @Test
    void 寻路绕过墙_每个拐点都在地面上_走不到就没有路() {
        List<Vec3> path = navigation.findPath(SPAWN, BEYOND_WALL);
        assertNear(path.getFirst(), SPAWN);
        assertNear(path.getLast(), BEYOND_WALL);
        double length = 0;
        for (int i = 1; i < path.size(); i++) {
            length += path.get(i - 1).horizontalDistance(path.get(i));
        }
        assertThat(length).isGreaterThan(64);
        assertThat(path).allMatch(navigation::isWalkable);
        assertThat(navigation.findPath(SPAWN, OFF_MESH)).isEmpty();
    }

    @Test
    void 出生点不在网格上_文件缺失或损坏都拒绝加载(@TempDir Path root) throws Exception {
        assertThatThrownBy(() -> new MeshSceneNavigation(mesh, OFF_MESH)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> ConfigSceneTables.loadMesh(root.resolve("dungeon_scene.bin")))
                .isInstanceOf(UncheckedIOException.class);
        byte[] bytes = Files.readAllBytes(file);
        Path truncated = Files.write(root.resolve("truncated.bin"), Arrays.copyOf(bytes, bytes.length / 2));
        assertThatThrownBy(() -> ConfigSceneTables.loadMesh(truncated)).isInstanceOf(UncheckedIOException.class);
    }

    @Test
    void 副本里进场落位_撞墙纠偏_卡在网格外时外推不动而上报能走出来() {
        FakePlayerRepository repository = new FakePlayerRepository();
        RecordingSink sink = new RecordingSink();
        FakeSceneTables base = new FakeSceneTables();
        SceneTables tables = new SceneTables() {
            @Override public List<Integer> worldSceneConfigIds() { return List.of(1); }
            @Override public Vec3 spawnPoint(int id) { return navigation.spawn(); }
            @Override public SceneNavigation navigation(int id) { return navigation; }
            @Override public List<Integer> initialSkills() { return base.initialSkills(); }
            @Override public boolean mirrorExists(int id) { return base.mirrorExists(id); }
            @Override public OptionalInt dungeonSceneConfigId(int id) { return base.dungeonSceneConfigId(id); }
        };
        SceneWorld world = new SceneWorld(tables, Contracts.IDS, sink, repository, new AtomicLong(1000)::incrementAndGet,
                new ManualClock(), new SceneMetrics(new SimpleMeterRegistry()));
        Scene scene = world.createScene(1);
        repository.put(new PlayerData(1001, 1, 3, 1, "", 10, 1, OFF_MESH));
        world.onPlayerEnter(1, SceneWorldTest.enterFrame(11, 1001, scene.sceneId(), 1));
        repository.completeAll();
        ScenePlayer player = world.playerBySession(new SessionKey(1, 11));
        assertThat(player.position()).as("存档点不在网格上").isEqualTo(navigation.spawn());

        world.applyMove(player, new MoveInput(new Vec3(200, 200, 0), Rotation.getDefaultInstance(), new Vec3(9, 0, 0), 1));
        assertThat(player.position().x()).isBetween(195.9, 196.0);
        assertThat(player.velocity()).isEqualTo(Vec3.ORIGIN);
        assertThat(sink.messageIdsTo(1, 11)).contains(Contracts.IDS.notifyMoveAck());

        scene.relocate(player, OFF_MESH);
        player.moveGuard().correctAnchor(OFF_MESH);
        player.setVelocity(new Vec3(9, 0, 0));
        world.step();
        assertThat(player.position()).isEqualTo(OFF_MESH);
        assertThat(player.velocity()).isEqualTo(Vec3.ORIGIN);

        sink.clear();
        player.moveGuard().reset(OFF_MESH, 0);
        world.applyMove(player, new MoveInput(new Vec3(243, 200, 0), Rotation.getDefaultInstance(), Vec3.ORIGIN, 2));
        assertNear(player.position(), new Vec3(243, 200, 0));
        assertThat(sink.messageIdsTo(1, 11)).doesNotContain(Contracts.IDS.notifyMoveAck());
    }

    private static void assertNear(Vec3 actual, Vec3 expected) {
        assertThat(actual.horizontalDistance(expected)).as("%s vs %s", actual, expected).isLessThan(1e-6);
    }
}
