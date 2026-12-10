package com.game.scene.world;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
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
    void 新版三张正式主世界导航可加载且出生点与外域阻挡一致() {
        CurrentMapNavigation biyuan = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.BIYUAN_FOLDER, 5);
        assertThat(biyuan.isWalkable(biyuan.spawn())).isTrue();
        assertThat(biyuan.isWalkable(new Vec3(186.0, 116.25, 0))).isTrue();
        assertThat(biyuan.isWalkable(new Vec3(252.0, 160.0, 0))).isFalse();

        CurrentMapNavigation bajing = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.BAJING_FOLDER, 2);
        assertThat(bajing.isWalkable(bajing.spawn())).isTrue();
        assertThat(bajing.isWalkable(new Vec3(200.41666666666666, 166.66666666666669, 0))).isTrue();
        assertThat(bajing.isWalkable(new Vec3(198.33333333333334, -12.5, 0))).isFalse();

        CurrentMapNavigation yuexi = CurrentMapNavigation.loadYuexi(navigationRoot());
        assertThat(yuexi.isWalkable(yuexi.spawn())).isTrue();
        assertThat(yuexi.isWalkable(new Vec3(Double.NaN, 100, 0))).isFalse();

        CurrentMapNavigation qinglan = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.QINGLAN_FOLDER, 4);
        assertThat(qinglan.isWalkable(qinglan.spawn())).isTrue();
        assertThat(qinglan.isWalkable(new Vec3(-14.0615234375, -22.7841796875, 0))).isTrue();
        assertThat(qinglan.isWalkable(new Vec3(40.455078125, 82.865234375, 0))).isTrue();
        assertThat(qinglan.isWalkable(new Vec3(123.921875, 0.0, 0))).isFalse();
        assertThat(qinglan.isWalkable(new Vec3(-27.97265625, -17.14453125, 0))).isFalse();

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
        assertThat(summit.isWalkable(new Vec3(184.21875, 300.78125, 0))).isFalse();
        assertThat(summit.isWalkable(new Vec3(3.359375, 140.625, 0))).isFalse();

        CurrentMapNavigation linghe = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.LINGHE_FERRY_FOLDER, 7);
        assertThat(linghe.isWalkable(linghe.spawn())).isTrue();
        assertThat(linghe.isWalkable(new Vec3(240.26947021484375, 170.00198364257812, 0))).isTrue();
        assertThat(linghe.isWalkable(new Vec3(336.3205909729004, 250.46958923339844, 0))).isTrue();
        assertThat(linghe.isWalkable(new Vec3(323.00376892089844, 164.3352508544922, 0))).isFalse();
        assertThat(linghe.isWalkable(new Vec3(204.00238037109375, 344.0840148925781, 0))).isFalse();
        assertThat(linghe.isWalkable(new Vec3(-28.333663940429688, 170.00198364257812, 0))).isFalse();

        CurrentMapNavigation yunxiao = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.YUNXIAO_PALACE_FOLDER, 8);
        assertThat(yunxiao.isWalkable(yunxiao.spawn())).isTrue();
        assertThat(yunxiao.isWalkable(new Vec3(24.0, 33.25, 0))).isTrue();
        assertThat(yunxiao.isWalkable(new Vec3(149.75, 51.0, 0))).isTrue();
        assertThat(yunxiao.isWalkable(new Vec3(151.0, 159.0, 0))).isTrue();
        assertThat(yunxiao.isWalkable(new Vec3(54.0, 145.0, 0))).isTrue();
        assertThat(yunxiao.isWalkable(new Vec3(94.5, 42.0, 0))).isFalse();
        assertThat(yunxiao.isWalkable(new Vec3(150.0, 62.0, 0))).isFalse();
        assertThat(yunxiao.isWalkable(new Vec3(104.5, 100.0, 0))).isFalse();
        assertThat(yunxiao.isWalkable(new Vec3(153.0, 147.5, 0))).isFalse();

        CurrentMapNavigation guideng = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.GUIDENG_MARKET_FOLDER, 9);
        assertThat(guideng.isWalkable(guideng.spawn())).isTrue();
        assertThat(guideng.isWalkable(new Vec3(24.8828125, 10.3515625, 0))).isTrue();
        assertThat(guideng.isWalkable(new Vec3(102.03125, 150.0, 0))).isTrue();
        assertThat(guideng.isWalkable(new Vec3(41.484375, 111.71875, 0))).isFalse();
        assertThat(guideng.isWalkable(new Vec3(6.71875, 80.0, 0))).isFalse();

        CurrentMapNavigation xuanyuan = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.XUANYUAN_TOMB_F1_FOLDER, 10);
        assertThat(xuanyuan.isWalkable(xuanyuan.spawn())).isTrue();
        assertThat(xuanyuan.isWalkable(new Vec3(101.25, 71.6796875, 0))).isTrue();
        assertThat(xuanyuan.isWalkable(new Vec3(32.890625, 143.75, 0))).isTrue();
        assertThat(xuanyuan.isWalkable(new Vec3(67.65625, 96.875, 0))).isFalse();
        assertThat(xuanyuan.isWalkable(new Vec3(61.40625, 183.59375, 0))).isFalse();

        CurrentMapNavigation map19002 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP19002_FOLDER, 19002);
        assertThat(map19002.isWalkable(map19002.spawn())).isTrue();
        assertThat(map19002.isWalkable(new Vec3(150.0, 175.78125, 0))).isTrue();
        assertThat(map19002.isWalkable(new Vec3(116.015625, 129.6875, 0))).isTrue();
        assertThat(map19002.isWalkable(new Vec3(78.90625, 117.1875, 0))).isFalse();
        assertThat(map19002.isWalkable(new Vec3(106.25, 273.4375, 0))).isFalse();

        CurrentMapNavigation map08100 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP08100_FOLDER, 8100);
        assertThat(map08100.isWalkable(map08100.spawn())).isTrue();
        assertThat(map08100.isWalkable(new Vec3(98.125, 85.0, 0))).isTrue();
        assertThat(map08100.isWalkable(new Vec3(33.75, 170.0, 0))).isTrue();
        assertThat(map08100.isWalkable(new Vec3(42.5, 80.0, 0))).isFalse();
        assertThat(map08100.isWalkable(new Vec3(60.0, 7.5, 0))).isFalse();

        CurrentMapNavigation map10100 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP10100_FOLDER, 10100);
        assertThat(map10100.isWalkable(map10100.spawn())).isTrue();
        assertThat(map10100.isWalkable(new Vec3(36.25, 34.25, 0))).isTrue();
        assertThat(map10100.isWalkable(new Vec3(80.25, 175.25, 0))).isTrue();
        assertThat(map10100.isWalkable(new Vec3(33.25, 34.25, 0))).isFalse();
        assertThat(map10100.isWalkable(new Vec3(83.75, 80.25, 0))).isFalse();
        assertThat(map10100.isWalkable(new Vec3(74.75, 191.25, 0))).isFalse();

        CurrentMapNavigation xuanyuanF2 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.XUANYUAN_TOMB_F2_FOLDER, 11);
        assertThat(xuanyuanF2.isWalkable(xuanyuanF2.spawn())).isTrue();
        assertThat(xuanyuanF2.isWalkable(new Vec3(54.25, 75.25, 0))).isTrue();
        assertThat(xuanyuanF2.isWalkable(new Vec3(61.25, 187.75, 0))).isFalse();

        CurrentMapNavigation hefeng = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.HEFENG_WATER_PAVILION_FOLDER, 12);
        assertThat(hefeng.isWalkable(hefeng.spawn())).isTrue();
        assertThat(hefeng.isWalkable(new Vec3(123.75, 74.25, 0))).isTrue();
        assertThat(hefeng.isWalkable(new Vec3(102.25, 237.75, 0))).isFalse();

        CurrentMapNavigation xuanchao = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.XUANCHAO_MARSH_FOLDER, 13);
        assertThat(xuanchao.isWalkable(xuanchao.spawn())).isTrue();
        assertThat(xuanchao.isWalkable(new Vec3(261.5, 186.5, 0))).isTrue();
        assertThat(xuanchao.isWalkable(new Vec3(94.5, 227.5, 0))).isFalse();

        CurrentMapNavigation tingzhu = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.TINGZHU_VILLAGE_FOLDER, 14);
        assertThat(tingzhu.isWalkable(tingzhu.spawn())).isTrue();
        assertThat(tingzhu.isWalkable(new Vec3(114.647705078125, 127.75, 0))).isTrue();
        assertThat(tingzhu.isWalkable(new Vec3(72.147705078125, 154.25, 0))).isFalse();

        CurrentMapNavigation map19000 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP19000_FOLDER, 19000);
        assertThat(map19000.isWalkable(map19000.spawn())).isTrue();
        assertThat(map19000.isWalkable(new Vec3(117.75, 46.25, 0))).isTrue();
        assertThat(map19000.isWalkable(new Vec3(115.25, 124.25, 0))).isFalse();

        CurrentMapNavigation yunyin = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.YUNYIN_ESTATE_FOLDER, 15);
        assertThat(yunyin.isWalkable(yunyin.spawn())).isTrue();
        assertThat(yunyin.isWalkable(new Vec3(76.75, 53.25, 0))).isTrue();
        assertThat(yunyin.isWalkable(new Vec3(64.25, 232.25, 0))).isFalse();

        CurrentMapNavigation map08000 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP08000_FOLDER, 8000);
        assertThat(map08000.isWalkable(map08000.spawn())).isTrue();
        assertThat(map08000.isWalkable(new Vec3(133.25, 70.75, 0))).isTrue();
        assertThat(map08000.isWalkable(new Vec3(95.25, 132.25, 0))).isFalse();

        CurrentMapNavigation palaceGallery = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.PALACE_GALLERY_FOLDER, 16);
        assertThat(palaceGallery.isWalkable(palaceGallery.spawn())).isTrue();
        assertThat(palaceGallery.isWalkable(new Vec3(90.25, 37.25, 0))).isTrue();
        assertThat(palaceGallery.isWalkable(new Vec3(60.25, 186.25, 0))).isFalse();

        CurrentMapNavigation xuanyuanF3 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.XUANYUAN_TOMB_F3_FOLDER, 22);
        assertThat(xuanyuanF3.isWalkable(xuanyuanF3.spawn())).isTrue();
        assertThat(xuanyuanF3.isWalkable(new Vec3(102.25, 98.25, 0))).isTrue();
        assertThat(xuanyuanF3.isWalkable(new Vec3(60.25, 186.25, 0))).isFalse();

        CurrentMapNavigation beihai = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.BEIHAI_BEACH_FOLDER, 23);
        assertThat(beihai.isWalkable(beihai.spawn())).isTrue();
        assertThat(beihai.isWalkable(new Vec3(94.25, 148.25, 0))).isTrue();
        assertThat(beihai.isWalkable(new Vec3(10.25, 80.25, 0))).isFalse();

        CurrentMapNavigation wuming = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.WUMING_TOWN_FOLDER, 24);
        assertThat(wuming.isWalkable(wuming.spawn())).isTrue();
        assertThat(wuming.isWalkable(new Vec3(198.25, 56.25, 0))).isTrue();
        assertThat(wuming.isWalkable(new Vec3(136.25, 34.25, 0))).isFalse();
        assertThat(wuming.isWalkable(new Vec3(120.25, 196.25, 0))).isFalse();

        CurrentMapNavigation map08200 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP08200_FOLDER, 8200);
        assertThat(map08200.isWalkable(map08200.spawn())).isTrue();
        assertThat(map08200.isWalkable(new Vec3(98.25, 96.25, 0))).isTrue();
        assertThat(map08200.isWalkable(new Vec3(60.25, 188.25, 0))).isFalse();
        assertThat(map08200.isWalkable(new Vec3(71.75, 65.25, 0))).isFalse();
        assertThat(map08200.isWalkable(new Vec3(32.75, 93.25, 0))).isFalse();
        assertThat(map08200.isWalkable(new Vec3(69.25, 115.75, 0))).isFalse();
        assertThat(map08200.isWalkable(new Vec3(54.75, 156.25, 0))).isFalse();

        CurrentMapNavigation taoliu = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.TAOLIU_FOREST_FOLDER, 25);
        assertThat(taoliu.isWalkable(taoliu.spawn())).isTrue();
        assertThat(taoliu.isWalkable(new Vec3(92.875, 68.125, 0))).isTrue();
        assertThat(taoliu.isWalkable(new Vec3(70.375, 71.25, 0))).isFalse();

        CurrentMapNavigation map01007 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP01007_FOLDER, 1007);
        assertThat(map01007.isWalkable(map01007.spawn())).isTrue();
        assertThat(map01007.isWalkable(new Vec3(79.625, 120.0, 0))).isTrue();
        assertThat(map01007.isWalkable(new Vec3(75.25, 92.1875, 0))).isFalse();

        CurrentMapNavigation map09000 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP09000_FOLDER, 9000);
        assertThat(map09000.isWalkable(map09000.spawn())).isTrue();
        assertThat(map09000.isWalkable(new Vec3(288.0, 269.0, 0))).isTrue();
        assertThat(map09000.isWalkable(new Vec3(272.0, 83.00000000000001, 0))).isFalse();

        CurrentMapNavigation map15000 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP15000_FOLDER, 15000);
        assertThat(map15000.isWalkable(map15000.spawn())).isTrue();
        assertThat(map15000.isWalkable(new Vec3(57.1875, 41.875, 0))).isTrue();
        assertThat(map15000.isWalkable(new Vec3(128.75, 75.0, 0))).isFalse();

        CurrentMapNavigation map23007 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP23007_FOLDER, 23007);
        assertThat(map23007.isWalkable(map23007.spawn())).isTrue();
        assertThat(map23007.isWalkable(new Vec3(116.875, 72.5, 0))).isTrue();
        assertThat(map23007.isWalkable(new Vec3(44.375, 130.625, 0))).isFalse();

        CurrentMapNavigation yunqi = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.YUNQI_ISLAND_FOLDER, 26);
        assertThat(yunqi.isWalkable(yunqi.spawn())).isTrue();
        assertThat(yunqi.isWalkable(new Vec3(246.0, 244.0625, 0))).isTrue();
        assertThat(yunqi.isWalkable(new Vec3(70.6875, 241.875, 0))).isTrue();
        assertThat(yunqi.isWalkable(new Vec3(179.125, 127.5, 0))).isFalse();
        assertThat(yunqi.isWalkable(new Vec3(143.5, 285.625, 0))).isFalse();

        CurrentMapNavigation guiyuan = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAIN_GUIYUAN_FOLDER, 1);
        assertThat(guiyuan.isWalkable(guiyuan.spawn())).isTrue();
        assertThat(guiyuan.isWalkable(new Vec3(132.5, 35.0, 0))).isTrue();
        assertThat(guiyuan.isWalkable(new Vec3(96.0, 208.0, 0))).isTrue();
        assertThat(guiyuan.isWalkable(new Vec3(140.625, 273.75, 0))).isTrue();
        assertThat(guiyuan.isWalkable(new Vec3(122.5, 208.0, 0))).isFalse();
        assertThat(guiyuan.isWalkable(new Vec3(96.0, 56.0, 0))).isFalse();
        assertThat(guiyuan.isWalkable(new Vec3(72.0, 240.0, 0))).isFalse();

        CurrentMapNavigation taixuan = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.TAIXUAN_TEMPLE_FOLDER, 27);
        assertThat(taixuan.isWalkable(taixuan.spawn())).isTrue();
        assertThat(taixuan.isWalkable(new Vec3(15.0, 22.5, 0))).isTrue();
        assertThat(taixuan.isWalkable(new Vec3(116.25, 116.25, 0))).isTrue();
        assertThat(taixuan.isWalkable(new Vec3(100.0, 87.5, 0))).isFalse();
        assertThat(taixuan.isWalkable(new Vec3(80.0, 3.90625, 0))).isFalse();

        CurrentMapNavigation map02000 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP02000_FOLDER, 2000);
        assertThat(map02000.isWalkable(map02000.spawn())).isTrue();
        assertThat(map02000.isWalkable(new Vec3(356.0, 225.0, 0))).isTrue();
        assertThat(map02000.isWalkable(new Vec3(56.0, 256.0, 0))).isTrue();
        assertThat(map02000.isWalkable(new Vec3(216.0, 168.0, 0))).isFalse();
        assertThat(map02000.isWalkable(new Vec3(16.0, 160.0, 0))).isFalse();

        CurrentMapNavigation map04000 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP04000_FOLDER, 4000);
        assertThat(map04000.isWalkable(map04000.spawn())).isTrue();
        assertThat(map04000.isWalkable(new Vec3(246.0, 170.0, 0))).isTrue();
        assertThat(map04000.isWalkable(new Vec3(24.0, 168.0, 0))).isTrue();
        assertThat(map04000.isWalkable(new Vec3(124.0, 104.0, 0))).isFalse();
        assertThat(map04000.isWalkable(new Vec3(60.0, 208.0, 0))).isFalse();

        CurrentMapNavigation map06000 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP06000_FOLDER, 6000);
        assertThat(map06000.isWalkable(map06000.spawn())).isTrue();
        assertThat(map06000.isWalkable(new Vec3(86.0, 80.0, 0))).isTrue();
        assertThat(map06000.isWalkable(new Vec3(8.0, 18.0, 0))).isTrue();
        assertThat(map06000.isWalkable(new Vec3(64.0, 80.0, 0))).isFalse();
        assertThat(map06000.isWalkable(new Vec3(48.0, 156.0, 0))).isFalse();

        CurrentMapNavigation map11005 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP11005_FOLDER, 11005);
        assertThat(map11005.isWalkable(map11005.spawn())).isTrue();
        assertThat(map11005.isWalkable(new Vec3(151.9815, 271.9547, 0))).isTrue();
        assertThat(map11005.isWalkable(new Vec3(42.9815, 258.9547, 0))).isTrue();
        assertThat(map11005.isWalkable(new Vec3(119.9815, 166.4547, 0))).isFalse();
        assertThat(map11005.isWalkable(new Vec3(119.9815, 316.4547, 0))).isFalse();

        CurrentMapNavigation map24000 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP24000_FOLDER, 24000);
        assertThat(map24000.isWalkable(map24000.spawn())).isTrue();
        assertThat(map24000.isWalkable(new Vec3(60.5, -63.25, 0))).isTrue();
        assertThat(map24000.isWalkable(new Vec3(-64.625, 0.0, 0))).isTrue();
        assertThat(map24000.isWalkable(new Vec3(11.0, 33.0, 0))).isFalse();
        assertThat(map24000.isWalkable(new Vec3(72.875, 0.0, 0))).isFalse();

        CurrentMapNavigation map60000 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP60000_FOLDER, 60000);
        assertThat(map60000.isWalkable(map60000.spawn())).isTrue();
        assertThat(map60000.isWalkable(new Vec3(50.0, 130.0, 0))).isTrue();
        assertThat(map60000.isWalkable(new Vec3(97.5, 80.0, 0))).isTrue();
        assertThat(map60000.isWalkable(new Vec3(75.0, 90.0, 0))).isFalse();
        assertThat(map60000.isWalkable(new Vec3(25.0, 130.0, 0))).isFalse();

        CurrentMapNavigation map23000 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP23000_FOLDER, 23000);
        assertThat(map23000.isWalkable(map23000.spawn())).isTrue();
        assertThat(map23000.isWalkable(new Vec3(30.5, 64.5, 0))).isTrue();
        assertThat(map23000.isWalkable(new Vec3(212.0, 18.5, 0))).isTrue();
        assertThat(map23000.isWalkable(new Vec3(184.0, 140.0, 0))).isTrue();
        assertThat(map23000.isWalkable(new Vec3(146.5, 62.0, 0))).isFalse();
        assertThat(map23000.isWalkable(new Vec3(112.0, 184.0, 0))).isFalse();
        assertThat(map23000.isWalkable(new Vec3(1.0, 96.0, 0))).isFalse();

        CurrentMapNavigation map11000 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP11000_FOLDER, 11000);
        assertThat(map11000.isWalkable(map11000.spawn())).isTrue();
        assertThat(map11000.isWalkable(new Vec3(145.0, 16.0, 0))).isTrue();
        assertThat(map11000.isWalkable(new Vec3(27.0, 168.0, 0))).isTrue();
        assertThat(map11000.isWalkable(new Vec3(90.0, 108.0, 0))).isFalse();
        assertThat(map11000.isWalkable(new Vec3(80.0, 216.0, 0))).isFalse();

        CurrentMapNavigation wulong = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.WULONG_CAVERN_FOLDER, 28);
        assertThat(wulong.isWalkable(wulong.spawn())).isTrue();
        assertThat(wulong.isWalkable(new Vec3(43.0, 12.0, 0))).isTrue();
        assertThat(wulong.isWalkable(new Vec3(62.0, 138.0, 0))).isTrue();
        assertThat(wulong.isWalkable(new Vec3(44.0, 66.0, 0))).isFalse();
        assertThat(wulong.isWalkable(new Vec3(48.0, 152.0, 0))).isFalse();

        CurrentMapNavigation map01000 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP01000_FOLDER, 1000);
        assertThat(map01000.isWalkable(map01000.spawn())).isTrue();
        assertThat(map01000.isWalkable(new Vec3(4.0, 118.0, 0))).isTrue();
        assertThat(map01000.isWalkable(new Vec3(-86.0, -114.0, 0))).isTrue();
        assertThat(map01000.isWalkable(new Vec3(-8.0, 0.0, 0))).isFalse();
        assertThat(map01000.isWalkable(new Vec3(97.0, 0.0, 0))).isFalse();

        CurrentMapNavigation map50001 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP50001_FOLDER, 50001);
        assertThat(map50001.isWalkable(map50001.spawn())).isTrue();
        assertThat(map50001.isWalkable(new Vec3(12.0, 10.0, 0))).isTrue();
        assertThat(map50001.isWalkable(new Vec3(96.0, 102.0, 0))).isTrue();
        assertThat(map50001.isWalkable(new Vec3(94.0, 122.0, 0))).isFalse();
        assertThat(map50001.isWalkable(new Vec3(64.0, 176.0, 0))).isFalse();

        CurrentMapNavigation fenghuang = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.FENGHUANG_MOUNTAIN_FOLDER, 29);
        assertThat(fenghuang.isWalkable(fenghuang.spawn())).isTrue();
        assertThat(fenghuang.isWalkable(new Vec3(20.0, 104.0, 0))).isTrue();
        assertThat(fenghuang.isWalkable(new Vec3(224.5, 242.0, 0))).isTrue();
        assertThat(fenghuang.isWalkable(new Vec3(174.0, 102.0, 0))).isFalse();
        assertThat(fenghuang.isWalkable(new Vec3(128.0, 253.0, 0))).isFalse();

        CurrentMapNavigation map40140 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP40140_FOLDER, 40140);
        assertThat(map40140.isWalkable(map40140.spawn())).isTrue();
        assertThat(map40140.isWalkable(new Vec3(87.5, 68.5, 0))).isTrue();
        assertThat(map40140.isWalkable(new Vec3(44.0, 118.0, 0))).isTrue();
        assertThat(map40140.isWalkable(new Vec3(34.0, 110.0, 0))).isFalse();
        assertThat(map40140.isWalkable(new Vec3(48.0, 148.0, 0))).isFalse();

        CurrentMapNavigation map14Courtyard = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP14_COURTYARD_FOLDER, 30);
        assertThat(map14Courtyard.isWalkable(map14Courtyard.spawn())).isTrue();
        assertThat(map14Courtyard.isWalkable(new Vec3(136.75, 5.25, 0))).isTrue();
        assertThat(map14Courtyard.isWalkable(new Vec3(6.75, 185.25, 0))).isTrue();
        assertThat(map14Courtyard.isWalkable(new Vec3(88.75, 73.25, 0))).isFalse();
        assertThat(map14Courtyard.isWalkable(new Vec3(142.75, 1.25, 0))).isFalse();

        CurrentMapNavigation dieyunPass = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.DIEYUN_PASS_FOLDER, 31);
        assertThat(dieyunPass.isWalkable(dieyunPass.spawn())).isTrue();
        assertThat(dieyunPass.isWalkable(new Vec3(37.13579, 91.192109, 0))).isTrue();
        assertThat(dieyunPass.isWalkable(new Vec3(94.228201, 74.022903, 0))).isTrue();
        assertThat(dieyunPass.isWalkable(new Vec3(106.0, 72.0, 0))).isFalse();
        assertThat(dieyunPass.isWalkable(new Vec3(-6.0, 72.0, 0))).isFalse();

        CurrentMapNavigation lutingFerry = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.LUTING_FERRY_FOLDER, 32);
        assertThat(lutingFerry.isWalkable(lutingFerry.spawn())).isTrue();
        assertThat(lutingFerry.isWalkable(new Vec3(46.8125, 53.25, 0))).isTrue();
        assertThat(lutingFerry.isWalkable(new Vec3(74.0, 115.3125, 0))).isTrue();
        assertThat(lutingFerry.isWalkable(new Vec3(37.9375, 59.9375, 0))).isFalse();
        assertThat(lutingFerry.isWalkable(new Vec3(6.0, 60.0, 0))).isFalse();

        CurrentMapNavigation chitaoMarket = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.CHITAO_MARKET_FOLDER, 33);
        assertThat(chitaoMarket.isWalkable(chitaoMarket.spawn())).isTrue();
        assertThat(chitaoMarket.isWalkable(new Vec3(107.171875, 73.546875, 0))).isTrue();
        assertThat(chitaoMarket.isWalkable(new Vec3(87.1875, 128.875, 0))).isTrue();
        assertThat(chitaoMarket.isWalkable(new Vec3(74.125, 75.625, 0))).isFalse();
        assertThat(chitaoMarket.isWalkable(new Vec3(7.5, 75.0, 0))).isFalse();

        CurrentMapNavigation waterfallTown = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.WATERFALL_TOWN_FOLDER, 34);
        assertThat(waterfallTown.isWalkable(waterfallTown.spawn())).isTrue();
        assertThat(waterfallTown.isWalkable(new Vec3(134.0, 179.0, 0))).isTrue();
        assertThat(waterfallTown.isWalkable(new Vec3(104.0, 284.0, 0))).isTrue();
        assertThat(waterfallTown.isWalkable(new Vec3(127.125, 200.0, 0))).isFalse();
        assertThat(waterfallTown.isWalkable(new Vec3(76.0, 170.0, 0))).isFalse();
        assertThat(waterfallTown.isWalkable(new Vec3(16.0, 156.5, 0))).isFalse();

        CurrentMapNavigation windmoonGarden = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.WINDMOON_GARDEN_FOLDER, 35);
        assertThat(windmoonGarden.isWalkable(windmoonGarden.spawn())).isTrue();
        assertThat(windmoonGarden.isWalkable(new Vec3(147.75, 130.25, 0))).isTrue();
        assertThat(windmoonGarden.isWalkable(new Vec3(126.75, 215.75, 0))).isTrue();
        assertThat(windmoonGarden.isWalkable(new Vec3(130.25, 129.25, 0))).isFalse();
        assertThat(windmoonGarden.isWalkable(new Vec3(70.25, 42.75, 0))).isFalse();
        assertThat(windmoonGarden.isWalkable(new Vec3(1.75, 130.25, 0))).isFalse();

        CurrentMapNavigation map07000 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP07000_FOLDER, 7000);
        assertThat(map07000.isWalkable(map07000.spawn())).isTrue();
        assertThat(map07000.isWalkable(new Vec3(85.75, 85.25, 0))).isTrue();
        assertThat(map07000.isWalkable(new Vec3(190.75, 173.25, 0))).isTrue();
        assertThat(map07000.isWalkable(new Vec3(118.75, 145.25, 0))).isFalse();
        assertThat(map07000.isWalkable(new Vec3(1.75, 130.25, 0))).isFalse();

        CurrentMapNavigation map03000 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP03000_FOLDER, 3000);
        assertThat(map03000.isWalkable(map03000.spawn())).isTrue();
        assertThat(map03000.isWalkable(new Vec3(150.75, 89.25, 0))).isTrue();
        assertThat(map03000.isWalkable(new Vec3(32.75, 5.25, 0))).isTrue();
        assertThat(map03000.isWalkable(new Vec3(80.75, 79.25, 0))).isFalse();
        assertThat(map03000.isWalkable(new Vec3(158.75, 1.25, 0))).isFalse();

        CurrentMapNavigation map07001 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP07001_FOLDER, 7001);
        assertThat(map07001.isWalkable(map07001.spawn())).isTrue();
        assertThat(map07001.isWalkable(new Vec3(148.75, 79.25, 0))).isTrue();
        assertThat(map07001.isWalkable(new Vec3(42.75, 183.25, 0))).isTrue();
        assertThat(map07001.isWalkable(new Vec3(68.75, 109.25, 0))).isFalse();
        assertThat(map07001.isWalkable(new Vec3(2.75, 189.25, 0))).isFalse();

        CurrentMapNavigation map08001 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP08001_FOLDER, 8001);
        assertThat(map08001.isWalkable(map08001.spawn())).isTrue();
        assertThat(map08001.isWalkable(new Vec3(104.75, 105.25, 0))).isTrue();
        assertThat(map08001.isWalkable(new Vec3(60.75, 177.25, 0))).isTrue();
        assertThat(map08001.isWalkable(new Vec3(98.75, 85.25, 0))).isFalse();
        assertThat(map08001.isWalkable(new Vec3(2.75, 221.25, 0))).isFalse();

        CurrentMapNavigation map33009 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP33009_FOLDER, 33009);
        assertThat(map33009.isWalkable(map33009.spawn())).isTrue();
        assertThat(map33009.isWalkable(new Vec3(120.75, 71.25, 0))).isTrue();
        assertThat(map33009.isWalkable(new Vec3(40.75, 133.25, 0))).isTrue();
        assertThat(map33009.isWalkable(new Vec3(52.75, 93.25, 0))).isFalse();
        assertThat(map33009.isWalkable(new Vec3(2.75, 157.25, 0))).isFalse();

        CurrentMapNavigation map41081 = CurrentMapNavigation.loadVersionedCurrentMap(
                navigationRoot(), CurrentMapNavigation.MAP41081_FOLDER, 41081);
        assertThat(map41081.isWalkable(map41081.spawn())).isTrue();
        assertThat(map41081.isWalkable(new Vec3(88.75, 81.25, 0))).isTrue();
        assertThat(map41081.isWalkable(new Vec3(52.75, 119.25, 0))).isTrue();
        assertThat(map41081.isWalkable(new Vec3(38.75, 79.25, 0))).isFalse();
        assertThat(map41081.isWalkable(new Vec3(2.75, 125.25, 0))).isFalse();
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
                root, CurrentMapNavigation.BIYUAN_FOLDER, 5)).isInstanceOf(RuntimeException.class);
        Path target = Files.createDirectories(root.resolve(CurrentMapNavigation.BIYUAN_FOLDER));
        Files.copy(navigationRoot().resolve(CurrentMapNavigation.BIYUAN_FOLDER).resolve("source.json"),
                target.resolve("source.json"));
        byte[] bytes = Files.readAllBytes(navigationRoot().resolve(CurrentMapNavigation.BIYUAN_FOLDER).resolve("walkmask.txt"));
        bytes[0] = bytes[0] == 'A' ? (byte) 'B' : (byte) 'A';
        Files.write(target.resolve("walkmask.txt"), bytes);
        assertThatThrownBy(() -> CurrentMapNavigation.loadVersionedCurrentMap(
                root, CurrentMapNavigation.BIYUAN_FOLDER, 5))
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
        // 墙在第 10 列把整张 150x150 图切为左右两个不连通域（列 0..9 与 列 11..149）。
        CurrentMapNavigation navigation = wallMap();
        Vec3 start = new Vec3(21, 55, 0);      // 列 2，行 10（左域）
        Vec3 islandTarget = new Vec3(45, 110, 0); // 列 30，行 22（右域孤岛，距墙远超 8 格）
        assertThat(navigation.isWalkable(islandTarget)).isTrue();
        assertThat(navigation.sameConnectedDomain(start, islandTarget)).isFalse();

        // 起点在左域（y∈[50,70)），最近可达格中心应在列 9（y=69）且对齐目标纵向行（x=45）。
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

        // 已经站在最近岸边时再点孤岛，返回单点路径；非法目标返回空。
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
