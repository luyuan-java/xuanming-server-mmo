package com.game.scene.world;

import static com.game.scene.metrics.SceneMetrics.TeleportReason.ADMIN;
import static com.game.scene.metrics.SceneMetrics.TeleportReason.TEAM_REGROUP;
import static com.game.scene.metrics.SceneMetrics.TeleportResult.INVALID_TARGET;
import static com.game.scene.metrics.SceneMetrics.TeleportResult.TELEPORTED;
import static org.assertj.core.api.Assertions.assertThat;

import com.game.scene.metrics.SceneMetrics;
import com.game.scene.testing.Contracts;
import com.game.scene.testing.FakePlayerRepository;
import com.game.scene.testing.FakeSceneTables;
import com.game.scene.testing.ManualClock;
import com.game.scene.testing.RecordingSink;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.util.List;
import java.util.OptionalInt;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** 从真实进场走统一瞬移入口；失败不能改坐标、移动锚点或发送成功瞬移消息。 */
class FestivalTeleportTest {
    @Test
    void 旧图既有管理落点规则保持() {
        CurrentMapNavigation oldGrid = CurrentMapNavigationTest.wallMap();
        Fixture legacy = enter(1, oldGrid);
        Vec3 oldBlockedTarget = new Vec3(21, 71, 7);
        assertThat(oldGrid.isWalkable(oldBlockedTarget)).isFalse();
        assertThat(legacy.world.teleportWithinScene(legacy.player, oldBlockedTarget, null, ADMIN)).isEqualTo(TELEPORTED);
        assertThat(legacy.player.position()).isEqualTo(oldBlockedTarget);
    }

    @Test
    void 听涛渔寨23007可归队到可走点但阻挡海域与不可走区域() {
        Path root = CurrentMapNavigationTest.navigationRoot();
        CurrentMapNavigation map23007 = CurrentMapNavigation.loadVersionedCurrentMap(
                root, CurrentMapNavigation.MAP23007_FOLDER, 23007);
        Vec3 blocked = new Vec3(44.375, 130.625, 0);
        Fixture hamlet = enter(23007, map23007);
        assertThat(hamlet.world.teleportWithinScene(hamlet.player, blocked, null, ADMIN)).isEqualTo(INVALID_TARGET);
        assertThat(hamlet.sink.to(1, 11)).isEmpty();
        Vec3 plaza = new Vec3(116.875, 72.5, 0.05);
        assertThat(hamlet.world.teleportWithinScene(hamlet.player, plaza, null, TEAM_REGROUP)).isEqualTo(TELEPORTED);
        assertThat(hamlet.player.position()).isEqualTo(new Vec3(plaza.x(), plaza.y(), 0));
    }

    private record Fixture(SceneWorld world, ScenePlayer player, RecordingSink sink) { }

    private Fixture enter(int sceneId, SceneNavigation navigation) {
        FakeSceneTables legacy = new FakeSceneTables();
        SceneTables tables = new SceneTables() {
            @Override public List<Integer> worldSceneConfigIds() { return List.of(sceneId); }
            @Override public Vec3 spawnPoint(int id) {
                return navigation instanceof CurrentMapNavigation grid ? grid.spawn() : legacy.spawnPoint(id);
            }
            @Override public SceneNavigation navigation(int id) { return navigation; }
            @Override public List<Integer> initialSkills() { return legacy.initialSkills(); }
            @Override public boolean skillExists(int id) { return legacy.skillExists(id); }
            @Override public boolean mirrorExists(int id) { return legacy.mirrorExists(id); }
            @Override public OptionalInt dungeonSceneConfigId(int id) { return legacy.dungeonSceneConfigId(id); }
        };
        FakePlayerRepository repository = new FakePlayerRepository();
        RecordingSink sink = new RecordingSink();
        SceneWorld world = new SceneWorld(tables, Contracts.IDS, sink, repository, new AtomicLong(1000)::incrementAndGet,
                new ManualClock(), new SceneMetrics(new SimpleMeterRegistry()));
        Scene scene = world.createScene(sceneId);
        repository.put(new PlayerData(1001, 1, 3, 1, "", 10, sceneId, tables.spawnPoint(sceneId)));
        world.onPlayerEnter(1, SceneWorldTest.enterFrame(11, 1001, scene.sceneId(), 1));
        repository.completeAll();
        ScenePlayer player = world.playerBySession(new SessionKey(1, 11));
        assertThat(player).isNotNull();
        sink.clear();
        return new Fixture(world, player, sink);
    }
}
