package com.game.scene.world;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.table.ConfigTables;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** 用仓库里同步来的真实配置表（config-data/tables）核对 14 张现役地图的出生点与导航。 */
class ConfigSceneTablesTest {

    private static final int[] ACTIVE_WORLD_IDS = {
            1, 6, 15, 30, 34, 7000, 8000, 9000, 18000, 19000, 20000, 23007, 40140, 50001
    };

    private static ConfigSceneTables tables;

    @BeforeAll
    static void load() {
        Path dir = CurrentMapNavigationTest.configRoot().resolve("tables");
        tables = ConfigSceneTables.from(ConfigTables.load(dir), CurrentMapNavigationTest.navigationRoot());
    }

    @Test
    void 初始技能保留表并集查询_实际发放按当前职业() {
        assertThat(tables.initialSkills()).containsExactly(1101, 1106, 1201, 1206, 1301, 1306, 1401, 1406, 1);
        assertThat(tables.initialSkills(1)).containsExactly(1101, 1106);
        assertThat(tables.initialSkills(2)).containsExactly(1201, 1206);
        assertThat(tables.initialSkills(0)).isEmpty();
        assertThat(tables.initialSkills(987654)).isEmpty();
    }

    @Test
    void 首登主世界与14张现役地图出生点一致() {
        assertThat(tables.worldSceneConfigIds()).first().isEqualTo(1);
        assertThat(tables.worldSceneConfigIds()).containsExactlyInAnyOrder(
                1, 6, 15, 30, 34, 7000, 8000, 9000, 18000, 19000, 20000, 23007, 40140, 50001);
        assertThat(tables.worldSceneConfigIds()).doesNotContain(3, 4, 25, 1007, 3000, 8100, 15000);

        assertThat(tables.spawnPoint(1)).isEqualTo(new Vec3(64.0, 150.0, 0));
        assertThat(tables.spawnPoint(6).horizontalDistance(new Vec3(129.4218017965555, 23.110906512290242, 0))).isLessThan(1e-9);
        assertThat(tables.spawnPoint(15)).isEqualTo(new Vec3(65.25, 125.25, 0));
        assertThat(tables.spawnPoint(30)).isEqualTo(new Vec3(52.0, 116.0, 0));
        assertThat(tables.spawnPoint(34)).isEqualTo(new Vec3(111.0, 167.5, 0));
        assertThat(tables.spawnPoint(7000)).isEqualTo(new Vec3(123.75, 110.25, 0));
        assertThat(tables.spawnPoint(8000)).isEqualTo(new Vec3(82.75, 134.25, 0));
        assertThat(tables.spawnPoint(9000).horizontalDistance(new Vec3(85.0, 172.0, 0))).isLessThan(1e-9);
        assertThat(tables.spawnPoint(18000)).isEqualTo(new Vec3(249.84375, 148.4375, 0));
        assertThat(tables.spawnPoint(19000)).isEqualTo(new Vec3(87.75, 75.25, 0));
        assertThat(tables.spawnPoint(20000)).isEqualTo(new Vec3(140.0, 160.0, 0));
        assertThat(tables.spawnPoint(23007)).isEqualTo(new Vec3(75.625, 108.75, 0));
        assertThat(tables.spawnPoint(40140)).isEqualTo(new Vec3(48.0, 64.0, 0));
        assertThat(tables.spawnPoint(50001)).isEqualTo(new Vec3(44.0, 68.0, 0));

        for (int id : ACTIVE_WORLD_IDS) {
            assertThat(tables.navigation(id)).isInstanceOf(CurrentMapNavigation.class);
            assertThat(tables.navigation(id).isWalkable(tables.spawnPoint(id))).isTrue();
            if (id != 1) {
                assertThat(tables.navigation(id)).isNotSameAs(tables.navigation(1));
            }
        }
        assertThat(tables.navigation(17)).isSameAs(SceneNavigation.NONE);
    }

    @Test
    void 现役主世界地图均加载新版严格导航并阻挡水域建筑与填充边() {
        CurrentMapNavigation guiyuan = (CurrentMapNavigation) tables.navigation(1);
        assertThat(guiyuan.spawn()).isEqualTo(tables.spawnPoint(1));
        assertThat(guiyuan.isWalkable(new Vec3(132.5, 35.0, 0))).isTrue();
        assertThat(guiyuan.isWalkable(new Vec3(96.0, 208.0, 0))).isTrue();
        assertThat(guiyuan.isWalkable(new Vec3(122.5, 208.0, 0))).isFalse();
        assertThat(guiyuan.isWalkable(new Vec3(96.0, 56.0, 0))).isFalse();

        CurrentMapNavigation canglan = (CurrentMapNavigation) tables.navigation(6);
        assertThat(canglan.spawn().horizontalDistance(tables.spawnPoint(6))).isLessThan(1e-9);
        assertThat(canglan.isWalkable(new Vec3(120.533616179, 148.266339535, 0))).isTrue();
        assertThat(canglan.isWalkable(new Vec3(242.844505022, 239.644502001, 0))).isTrue();
        assertThat(canglan.isWalkable(new Vec3(159.99997509270906, 270.22177312672136, 0))).isFalse();

        CurrentMapNavigation waterwheel = (CurrentMapNavigation) tables.navigation(20000);
        assertThat(waterwheel.spawn()).isEqualTo(tables.spawnPoint(20000));
        assertThat(waterwheel.isWalkable(new Vec3(87.1875, 148.4375, 0))).isTrue();
        assertThat(waterwheel.isWalkable(new Vec3(273.125, 22.65625, 0))).isFalse();

        CurrentMapNavigation summit = (CurrentMapNavigation) tables.navigation(18000);
        assertThat(summit.spawn()).isEqualTo(tables.spawnPoint(18000));
        assertThat(summit.isWalkable(new Vec3(335.0, 153.125, 0))).isTrue();
        assertThat(summit.isWalkable(new Vec3(58.4375, 203.125, 0))).isFalse();

        CurrentMapNavigation map23007 = (CurrentMapNavigation) tables.navigation(23007);
        assertThat(map23007.spawn()).isEqualTo(tables.spawnPoint(23007));
        assertThat(map23007.isWalkable(new Vec3(116.875, 72.5, 0))).isTrue();
        assertThat(map23007.isWalkable(new Vec3(44.375, 130.625, 0))).isFalse();

        CurrentMapNavigation map14Courtyard = (CurrentMapNavigation) tables.navigation(30);
        assertThat(map14Courtyard.spawn()).isEqualTo(tables.spawnPoint(30));
        assertThat(map14Courtyard.isWalkable(new Vec3(136.75, 5.25, 0))).isTrue();
        assertThat(map14Courtyard.isWalkable(new Vec3(88.75, 73.25, 0))).isFalse();

        CurrentMapNavigation map07000 = (CurrentMapNavigation) tables.navigation(7000);
        assertThat(map07000.spawn()).isEqualTo(tables.spawnPoint(7000));
        assertThat(map07000.isWalkable(new Vec3(85.75, 85.25, 0))).isTrue();
        assertThat(map07000.isWalkable(new Vec3(118.75, 145.25, 0))).isFalse();

        CurrentMapNavigation waterfallTown = (CurrentMapNavigation) tables.navigation(34);
        assertThat(waterfallTown.spawn()).isEqualTo(tables.spawnPoint(34));
        assertThat(waterfallTown.isWalkable(new Vec3(134.0, 179.0, 0))).isTrue();
        assertThat(waterfallTown.isWalkable(new Vec3(127.125, 200.0, 0))).isFalse();

        CurrentMapNavigation map09000 = (CurrentMapNavigation) tables.navigation(9000);
        assertThat(map09000.spawn().horizontalDistance(tables.spawnPoint(9000))).isLessThan(1e-9);
        assertThat(map09000.isWalkable(new Vec3(288.0, 269.0, 0))).isTrue();
        assertThat(map09000.isWalkable(new Vec3(272.0, 83.00000000000001, 0))).isFalse();
    }

    @Test
    void 没有BaseScene行的配置_用基线兜底出生点() {
        assertThat(tables.spawnPoint(987654)).isEqualTo(ConfigSceneTables.DEFAULT_SPAWN);
    }

    @Test
    void 技能存在性按Skill表() {
        assertThat(tables.skillExists(13)).isTrue();
        assertThat(tables.skillExists(0)).isFalse();
        assertThat(tables.skillExists(987654)).isFalse();
    }
}
