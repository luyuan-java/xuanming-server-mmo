package com.game.scene.world;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CurrentMapNavigationTest {
    static Path configRoot() {
        String override = System.getProperty("game.currentMapsTestConfigDir");
        if (override != null) return Path.of(override);
        // surefire 的工作目录是模块目录；从仓库根目录跑时也能找到。
        return Files.isDirectory(Path.of("../config-data/tables")) ? Path.of("../config-data") : Path.of("config-data");
    }

    static Path navigationRoot() {
        return configRoot().resolve("navmesh/current_maps");
    }

    static boolean yuexiDataPresent() {
        return System.getProperty("game.currentMapsTestConfigDir") != null
                || Files.isRegularFile(navigationRoot().resolve(CurrentMapNavigation.YUEXI_FOLDER).resolve("source.json"));
    }

    @Test
    void 现役14张正式主世界导航可加载且出生点与外域阻挡一致() {
        CurrentMapNavigation guiyuan = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAIN_GUIYUAN_FOLDER, 1);
        assertThat(guiyuan.isWalkable(guiyuan.spawn())).isTrue();
        assertThat(guiyuan.isWalkable(new Vec3(Double.NaN, 100, 0))).isFalse();

        CurrentMapNavigation waterwheel = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.WATERWHEEL_FOLDER, 20000);
        assertThat(waterwheel.isWalkable(waterwheel.spawn())).isTrue();
        assertThat(waterwheel.isWalkable(new Vec3(87.1875, 148.4375, 0))).isTrue();
        assertThat(waterwheel.isWalkable(new Vec3(314.53125, 126.5625, 0))).isTrue();
        assertThat(waterwheel.isWalkable(new Vec3(273.125, 22.65625, 0))).isFalse();
        assertThat(waterwheel.isWalkable(new Vec3(16.0, 160.0, 0))).isFalse();

        CurrentMapNavigation canglan = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.CANGLAN_FOLDER, 6);
        assertThat(canglan.isWalkable(canglan.spawn())).isTrue();
        assertThat(canglan.isWalkable(new Vec3(120.533616179, 148.266339535, 0))).isTrue();
        assertThat(canglan.isWalkable(new Vec3(242.844505022, 239.644502001, 0))).isTrue();
        assertThat(canglan.isWalkable(new Vec3(159.99997509270906, 270.22177312672136, 0))).isFalse();
        assertThat(canglan.isWalkable(new Vec3(256.84799844026566, 331.99881315231323, 0))).isFalse();

        CurrentMapNavigation summit = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.SUMMIT_SNOW_FOLDER, 18000);
        assertThat(summit.isWalkable(summit.spawn())).isTrue();
        assertThat(summit.isWalkable(new Vec3(335.0, 153.125, 0))).isTrue();
        assertThat(summit.isWalkable(new Vec3(35.78125, 197.65625, 0))).isTrue();
        assertThat(summit.isWalkable(new Vec3(268.59375, 182.8125, 0))).isFalse();
        assertThat(summit.isWalkable(new Vec3(58.4375, 203.125, 0))).isFalse();

        CurrentMapNavigation yunyin = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.YUNYIN_ESTATE_FOLDER, 15);
        assertThat(yunyin.isWalkable(yunyin.spawn())).isTrue();
        assertThat(yunyin.isWalkable(new Vec3(64.25, 232.25, 0))).isFalse();

        CurrentMapNavigation map08000 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP08000_FOLDER, 8000);
        assertThat(map08000.isWalkable(map08000.spawn())).isTrue();
        assertThat(map08000.isWalkable(new Vec3(95.25, 132.25, 0))).isFalse();

        CurrentMapNavigation map09000 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP09000_FOLDER, 9000);
        assertThat(map09000.isWalkable(map09000.spawn())).isTrue();
        assertThat(map09000.isWalkable(new Vec3(288.0, 269.0, 0))).isTrue();
        assertThat(map09000.isWalkable(new Vec3(272.0, 83.00000000000001, 0))).isFalse();

        CurrentMapNavigation map19000 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP19000_FOLDER, 19000);
        assertThat(map19000.isWalkable(map19000.spawn())).isTrue();
        assertThat(map19000.isWalkable(new Vec3(122.25, 76.75, 0))).isFalse();

        CurrentMapNavigation map23007 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP23007_FOLDER, 23007);
        assertThat(map23007.isWalkable(map23007.spawn())).isTrue();
        assertThat(map23007.isWalkable(new Vec3(116.875, 72.5, 0))).isTrue();
        assertThat(map23007.isWalkable(new Vec3(44.375, 130.625, 0))).isFalse();

        CurrentMapNavigation map40140 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP40140_FOLDER, 40140);
        assertThat(map40140.isWalkable(map40140.spawn())).isTrue();
        assertThat(map40140.isWalkable(new Vec3(46.0, 92.0, 0))).isFalse();

        CurrentMapNavigation map50001 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP50001_FOLDER, 50001);
        assertThat(map50001.isWalkable(map50001.spawn())).isTrue();
        assertThat(map50001.isWalkable(new Vec3(94.0, 122.0, 0))).isFalse();

        CurrentMapNavigation map14Courtyard = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP14_COURTYARD_FOLDER, 30);
        assertThat(map14Courtyard.isWalkable(map14Courtyard.spawn())).isTrue();
        assertThat(map14Courtyard.isWalkable(new Vec3(88.75, 73.25, 0))).isFalse();

        CurrentMapNavigation waterfallTown = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.WATERFALL_TOWN_FOLDER, 34);
        assertThat(waterfallTown.isWalkable(waterfallTown.spawn())).isTrue();
        assertThat(waterfallTown.isWalkable(new Vec3(134.0, 179.0, 0))).isTrue();
        assertThat(waterfallTown.isWalkable(new Vec3(127.125, 200.0, 0))).isFalse();

        CurrentMapNavigation map07000 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP07000_FOLDER, 7000);
        assertThat(map07000.isWalkable(map07000.spawn())).isTrue();
        assertThat(map07000.isWalkable(new Vec3(85.75, 85.25, 0))).isTrue();
        assertThat(map07000.isWalkable(new Vec3(118.75, 145.25, 0))).isFalse();
    }

    @Test
    void 两端可走仍不能穿过中间墙_撞墙前退回并停步() {
        CurrentMapNavigation navigation = wallMap();
        Vec3 from = new Vec3(21, 69, 0), to = new Vec3(21, 73, 0);
        assertThat(navigation.isWalkable(to)).isTrue();
        SceneNavigation.Move result = navigation.trace(from, to);
        assertThat(result.blocked()).isTrue();
        assertThat(result.position().y()).isBetween(69.9, 70.0);
        assertThat(navigation.isWalkable(result.position())).isTrue();
        assertThat(navigation.trace(to, from).blocked()).isTrue();
    }

    @Test
    void 斜角不能从两个障碍之间穿过去_负零分量不漏查() {
        byte[] mask = fullMask();
        block(mask, 1, 0);
        block(mask, 0, 1);
        CurrentMapNavigation navigation = new CurrentMapNavigation(mask, new Vec3(1, 51, 0));
        assertThat(navigation.trace(new Vec3(1, 51, 0), new Vec3(3, 53, 0)).blocked()).isTrue();
        assertThat(navigation.trace(new Vec3(0.0, 51, 0), new Vec3(-0.0, 55, 0)).blocked()).isTrue();
    }

    @Test
    void 平面地图归零高度_非法旧位置回出生_离开边界被夹住() {
        CurrentMapNavigation navigation = new CurrentMapNavigation(fullMask(), new Vec3(1, 51, 0));
        assertThat(navigation.trace(new Vec3(21, 69, 3), new Vec3(25, 73, 9)).position())
                .isEqualTo(new Vec3(25, 73, 0));
        assertThat(navigation.velocity(new Vec3(3, 4, 5))).isEqualTo(new Vec3(3, 4, 0));
        assertThat(navigation.trace(new Vec3(999, 100, 0), new Vec3(25, 73, 0)).position())
                .isEqualTo(navigation.spawn());
        SceneNavigation.Move result = navigation.trace(new Vec3(299, 349, 0), new Vec3(310, 360, 0));
        assertThat(result.blocked()).isTrue();
        assertThat(navigation.isWalkable(result.position())).isTrue();
    }

    @Test
    void 合同缺失或遮罩被改动就拒绝加载(@TempDir Path root) throws Exception {
        assertThatThrownBy(() -> CurrentMapNavigation.loadVersionedCurrentMap(
                root, CurrentMapNavigation.MAP23007_FOLDER, 23007)).isInstanceOf(RuntimeException.class);
        Path target = Files.createDirectories(root.resolve(CurrentMapNavigation.MAP23007_FOLDER));
        Files.copy(navigationRoot().resolve(CurrentMapNavigation.MAP23007_FOLDER).resolve("source.json"),
                target.resolve("source.json"));
        byte[] bytes = Files.readAllBytes(navigationRoot().resolve(CurrentMapNavigation.MAP23007_FOLDER).resolve("walkmask.txt"));
        bytes[0] = bytes[0] == 'A' ? (byte) 'B' : (byte) 'A';
        Files.write(target.resolve("walkmask.txt"), bytes);
        assertThatThrownBy(() -> CurrentMapNavigation.loadVersionedCurrentMap(
                root, CurrentMapNavigation.MAP23007_FOLDER, 23007))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("SHA256");
    }

    @Test
    void 旧无导航地图保留坐标高度及速度语义() {
        Vec3 to = new Vec3(999, -500, 30);
        assertThat(SceneNavigation.NONE.trace(Vec3.ORIGIN, to)).isEqualTo(new SceneNavigation.Move(to, false));
        assertThat(SceneNavigation.NONE.velocity(to)).isSameAs(to);
    }

    @Test
    void 贴近寻路在大阻挡与不连通孤岛均走向起点连通域内欧氏最近点且每段不穿墙() {
        CurrentMapNavigation navigation = wallMap();
        Vec3 start = new Vec3(21, 55, 0);
        Vec3 islandTarget = new Vec3(45, 110, 0);
        assertThat(navigation.isWalkable(islandTarget)).isTrue();
        assertThat(navigation.sameConnectedDomain(start, islandTarget)).isFalse();

        var path = navigation.findApproachPath(start, islandTarget);
        assertThat(path).hasSizeGreaterThanOrEqualTo(2);
        Vec3 end = path.getLast();
        assertThat(navigation.isWalkable(end)).isTrue();
        assertThat(navigation.sameConnectedDomain(start, end)).isTrue();
        assertThat(end.y()).isCloseTo(69.0, org.assertj.core.data.Offset.offset(0.01));
        assertThat(end.x()).isCloseTo(45.0, org.assertj.core.data.Offset.offset(0.01));
        for (int i = 1; i < path.size(); i++) {
            assertThat(navigation.trace(path.get(i - 1), path.get(i)).blocked()).isFalse();
        }

        assertThat(navigation.findApproachPath(end, islandTarget)).containsExactly(end);
        assertThat(navigation.findApproachPath(start, new Vec3(Double.NaN, 0, 0))).isEmpty();
    }

    static byte[] fullMask() {
        byte[] mask = new byte[2813];
        Arrays.fill(mask, (byte) 0xff);
        mask[2812] = (byte) 0xf0;
        return mask;
    }

    static void block(byte[] mask, int col, int bottomRow) {
        int bit = (149 - bottomRow) * 150 + col;
        mask[bit / 8] &= (byte) ~(1 << (7 - bit % 8));
    }

    static CurrentMapNavigation wallMap() {
        byte[] mask = fullMask();
        for (int row = 0; row < 150; row++) block(mask, 10, row);
        return new CurrentMapNavigation(mask, new Vec3(21, 69, 0));
    }
}
