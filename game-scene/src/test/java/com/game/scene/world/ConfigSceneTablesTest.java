package com.game.scene.world;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.table.ConfigTables;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** 用仓库里同步来的真实配置表（config-data/tables）核对契约文档给出的数值。 */
class ConfigSceneTablesTest {

    private static ConfigSceneTables tables;

    @BeforeAll
    static void load() {
        Path dir = CurrentMapNavigationTest.configRoot().resolve("tables");
        tables = ConfigSceneTables.from(ConfigTables.load(dir), CurrentMapNavigationTest.navigationRoot());
    }

    @Test
    void 初始技能保留表并集查询_实际发放按当前职业() {
        // Class.xlsx 四职业各有主动/被动初始技能；其余职业的重复普攻仍只保留一次，顺序来自正式表。
        assertThat(tables.initialSkills()).containsExactly(1101, 1106, 1201, 1206, 1301, 1306, 1401, 1406, 1);
        assertThat(tables.initialSkills(1)).containsExactly(1101, 1106);
        assertThat(tables.initialSkills(2)).containsExactly(1201, 1206);
        assertThat(tables.initialSkills(0)).isEmpty();
        assertThat(tables.initialSkills(987654)).isEmpty();
    }

    @Test
    void 首登主世界与当前地图出生点一致() {
        assertThat(tables.worldSceneConfigIds()).first().isEqualTo(1);
        assertThat(tables.spawnPoint(1)).isEqualTo(new Vec3(64.0, 150.0, 0));
        assertThat(tables.spawnPoint(2).horizontalDistance(new Vec3(70.0, 205.0, 0))).isLessThan(1e-9);
        assertThat(tables.spawnPoint(3)).isEqualTo(new Vec3(152.0, 67.0, 0));
        assertThat(tables.spawnPoint(4)).isEqualTo(new Vec3(-65.1943359375, -83.6923828125, 0));
        assertThat(tables.spawnPoint(5)).isEqualTo(new Vec3(58.5, 222.5, 0));
        assertThat(tables.spawnPoint(6).horizontalDistance(new Vec3(129.4218017965555, 23.110906512290242, 0))).isLessThan(1e-9);
        assertThat(tables.spawnPoint(7).horizontalDistance(new Vec3(134.8682403564453, 56.667327880859375, 0))).isLessThan(1e-9);
        assertThat(tables.spawnPoint(8)).isEqualTo(new Vec3(73.0, 80.0, 0));
        assertThat(tables.spawnPoint(9)).isEqualTo(new Vec3(62.96875, 85.15625, 0));
        assertThat(tables.spawnPoint(10)).isEqualTo(new Vec3(55.0, 90.0, 0));
        assertThat(tables.spawnPoint(11)).isEqualTo(new Vec3(77.75, 93.75, 0));
        assertThat(tables.spawnPoint(12)).isEqualTo(new Vec3(70.25, 80.25, 0));
        assertThat(tables.spawnPoint(13)).isEqualTo(new Vec3(174.5, 199.5, 0));
        assertThat(tables.spawnPoint(14).horizontalDistance(new Vec3(49.147705078125, 78.75, 0))).isLessThan(1e-9);
        assertThat(tables.spawnPoint(15)).isEqualTo(new Vec3(65.25, 125.25, 0));
        assertThat(tables.spawnPoint(16)).isEqualTo(new Vec3(58.25, 100.25, 0));
        assertThat(tables.spawnPoint(22)).isEqualTo(new Vec3(58.25, 74.25, 0));
        assertThat(tables.spawnPoint(23)).isEqualTo(new Vec3(78.25, 58.25, 0));
        assertThat(tables.spawnPoint(24)).isEqualTo(new Vec3(86.25, 108.25, 0));
        assertThat(tables.spawnPoint(25)).isEqualTo(new Vec3(57.875, 67.5, 0));
        assertThat(tables.spawnPoint(26)).isEqualTo(new Vec3(191.0, 137.5, 0));
        assertThat(tables.spawnPoint(27)).isEqualTo(new Vec3(76.25, 82.5, 0));
        assertThat(tables.spawnPoint(28)).isEqualTo(new Vec3(56.0, 78.0, 0));
        assertThat(tables.spawnPoint(29)).isEqualTo(new Vec3(88.0, 120.0, 0));
        assertThat(tables.spawnPoint(30)).isEqualTo(new Vec3(52.0, 116.0, 0));
        assertThat(tables.spawnPoint(31).horizontalDistance(new Vec3(13.578734, 65.489711, 0))).isLessThan(1e-6);
        assertThat(tables.spawnPoint(32)).isEqualTo(new Vec3(16.5625, 7.875, 0));
        assertThat(tables.spawnPoint(33)).isEqualTo(new Vec3(27.421875, 16.25, 0));
        assertThat(tables.spawnPoint(34)).isEqualTo(new Vec3(111.0, 167.5, 0));
        assertThat(tables.spawnPoint(35)).isEqualTo(new Vec3(101.75, 130.25, 0));
        assertThat(tables.spawnPoint(1000).horizontalDistance(new Vec3(13.000001953125008, -10.00000976562498, 0))).isLessThan(1e-9);
        assertThat(tables.spawnPoint(1007)).isEqualTo(new Vec3(64.0, 112.1875, 0));
        assertThat(tables.spawnPoint(2000)).isEqualTo(new Vec3(240.0, 248.0, 0));
        assertThat(tables.spawnPoint(3000)).isEqualTo(new Vec3(134.0, 74.0, 0));
        assertThat(tables.spawnPoint(4000)).isEqualTo(new Vec3(160.0, 112.0, 0));
        assertThat(tables.spawnPoint(6000)).isEqualTo(new Vec3(56.0, 60.0, 0));
        assertThat(tables.spawnPoint(7000)).isEqualTo(new Vec3(123.75, 110.25, 0));
        assertThat(tables.spawnPoint(7001)).isEqualTo(new Vec3(100.0, 72.0, 0));
        assertThat(tables.spawnPoint(8000)).isEqualTo(new Vec3(82.75, 134.25, 0));
        assertThat(tables.spawnPoint(8001)).isEqualTo(new Vec3(50.0, 134.0, 0));
        assertThat(tables.spawnPoint(8100)).isEqualTo(new Vec3(47.5, 102.5, 0));
        assertThat(tables.spawnPoint(8200)).isEqualTo(new Vec3(62.25, 56.25, 0));
        assertThat(tables.spawnPoint(9000).horizontalDistance(new Vec3(85.0, 172.0, 0))).isLessThan(1e-9);
        assertThat(tables.spawnPoint(10100)).isEqualTo(new Vec3(83.75, 113.75, 0));
        assertThat(tables.spawnPoint(11000)).isEqualTo(new Vec3(76.0, 78.0, 0));
        assertThat(tables.spawnPoint(11005)).isEqualTo(new Vec3(80.0, 23.5, 0));
        assertThat(tables.spawnPoint(15000)).isEqualTo(new Vec3(42.5, 32.0, 0));
        assertThat(tables.spawnPoint(18000)).isEqualTo(new Vec3(249.84375, 148.4375, 0));
        assertThat(tables.spawnPoint(19000)).isEqualTo(new Vec3(87.75, 75.25, 0));
        assertThat(tables.spawnPoint(19002)).isEqualTo(new Vec3(117.5, 177.5, 0));
        assertThat(tables.spawnPoint(20000)).isEqualTo(new Vec3(140.0, 160.0, 0));
        assertThat(tables.spawnPoint(23000)).isEqualTo(new Vec3(66.0, 106.0, 0));
        assertThat(tables.spawnPoint(23007)).isEqualTo(new Vec3(75.625, 108.75, 0));
        assertThat(tables.spawnPoint(24000)).isEqualTo(new Vec3(-16.5, 5.5, 0));
        assertThat(tables.spawnPoint(33009)).isEqualTo(new Vec3(81.0, 78.0, 0));
        assertThat(tables.spawnPoint(40140)).isEqualTo(new Vec3(48.0, 64.0, 0));
        assertThat(tables.spawnPoint(41081)).isEqualTo(new Vec3(52.0, 66.0, 0));
        assertThat(tables.spawnPoint(50001)).isEqualTo(new Vec3(44.0, 68.0, 0));
        assertThat(tables.spawnPoint(60000)).isEqualTo(new Vec3(40.0, 70.0, 0));
        for (int id = 1; id <= 16; id++) {
            assertThat(tables.navigation(id).isWalkable(tables.spawnPoint(id))).isTrue();
            assertThat(tables.navigation(id)).isInstanceOf(CurrentMapNavigation.class);
        }
        assertThat(tables.worldSceneConfigIds()).doesNotContain(19003);
        assertThat(tables.worldSceneConfigIds()).contains(22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 1000, 1007, 2000, 3000, 4000, 6000, 7000, 7001, 8000, 8001, 8100, 8200, 9000, 10100, 11000, 11005, 15000, 18000, 19000, 19002, 20000, 23000, 23007, 24000, 33009, 40140, 41081, 50001, 60000);
        for (int id : new int[] {22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 1000, 1007, 2000, 3000, 4000, 6000, 7000, 7001, 8000, 8001, 8100, 8200, 9000, 10100, 11000, 11005, 15000, 18000, 19000, 19002, 20000, 23000, 23007, 24000, 33009, 40140, 41081, 50001, 60000}) {
            assertThat(tables.navigation(id)).isInstanceOf(CurrentMapNavigation.class);
            assertThat(tables.navigation(id).isWalkable(tables.spawnPoint(id))).isTrue();
            assertThat(tables.navigation(id)).isNotSameAs(tables.navigation(5));
        }
        assertThat(tables.navigation(1)).isNotSameAs(tables.navigation(5));
        for (int id : new int[] {4, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16}) {
            assertThat(tables.navigation(id)).isNotSameAs(tables.navigation(5));
        }
        assertThat(tables.navigation(17)).isSameAs(SceneNavigation.NONE);
    }

    @Test
    @EnabledIf("com.game.scene.world.CurrentMapNavigationTest#yuexiDataPresent")
    void 月汐湾与八景岛均加载新版严格导航并阻挡旧坐标与外海() {
        assertThat(tables.worldSceneConfigIds()).contains(2, 3, 5);
        CurrentMapNavigation yuexi = (CurrentMapNavigation) tables.navigation(3);
        assertThat(yuexi.spawn()).isEqualTo(tables.spawnPoint(3));
        Vec3 legacyVillageSpawn = new Vec3(147, 201, 0);
        assertThat(yuexi.isWalkable(legacyVillageSpawn)).isFalse();
        assertThat(yuexi.trace(legacyVillageSpawn, yuexi.spawn())).isEqualTo(new SceneNavigation.Move(yuexi.spawn(), true));

        CurrentMapNavigation bajing = (CurrentMapNavigation) tables.navigation(2);
        assertThat(bajing.spawn().horizontalDistance(tables.spawnPoint(2))).isLessThan(1e-9);
        assertThat(bajing.isWalkable(new Vec3(200.41666666666666, 166.66666666666669, 0))).isTrue();
        assertThat(bajing.isWalkable(new Vec3(198.33333333333334, -12.5, 0))).isFalse();

        CurrentMapNavigation qinglan = (CurrentMapNavigation) tables.navigation(4);
        assertThat(qinglan.spawn()).isEqualTo(tables.spawnPoint(4));
        Vec3 legacyLanxianSpawn = new Vec3(180, 200, 0);
        assertThat(qinglan.isWalkable(legacyLanxianSpawn)).isFalse();
        assertThat(qinglan.trace(legacyLanxianSpawn, qinglan.spawn())).isEqualTo(new SceneNavigation.Move(qinglan.spawn(), true));
        assertThat(qinglan.isWalkable(new Vec3(-14.0615234375, -22.7841796875, 0))).isTrue();
        assertThat(qinglan.isWalkable(new Vec3(-27.97265625, -17.14453125, 0))).isFalse();
        assertThat(qinglan.isWalkable(new Vec3(123.921875, 0.0, 0))).isFalse();

        CurrentMapNavigation waterwheel = (CurrentMapNavigation) tables.navigation(20000);
        assertThat(waterwheel.spawn()).isEqualTo(tables.spawnPoint(20000));
        assertThat(waterwheel.isWalkable(new Vec3(87.1875, 148.4375, 0))).isTrue();   // 石拱桥桥顶
        assertThat(waterwheel.isWalkable(new Vec3(237.1875, 196.09375, 0))).isTrue(); // 主殿台阶顶
        assertThat(waterwheel.isWalkable(new Vec3(273.125, 22.65625, 0))).isFalse();  // 瀑布
        assertThat(waterwheel.isWalkable(new Vec3(94.21875, 148.4375, 0))).isFalse(); // 桥北护栏
        assertThat(waterwheel.isWalkable(new Vec3(16.0, 160.0, 0))).isFalse();        // 底部填充边
        assertThat(waterwheel.isWalkable(new Vec3(160.0, 308.0, 0))).isFalse();       // 右侧填充边

        CurrentMapNavigation canglan = (CurrentMapNavigation) tables.navigation(6);
        assertThat(canglan.spawn().horizontalDistance(tables.spawnPoint(6))).isLessThan(1e-9);
        assertThat(canglan.isWalkable(new Vec3(120.533616179, 148.266339535, 0))).isTrue();  // 中央码头
        assertThat(canglan.isWalkable(new Vec3(242.844505022, 239.644502001, 0))).isTrue();  // 北鱼市
        assertThat(canglan.isWalkable(new Vec3(44.4445403606, 196.266330985, 0))).isTrue();  // 船厂前场
        assertThat(canglan.isWalkable(new Vec3(159.99997509270906, 270.22177312672136, 0))).isFalse(); // 泻湖水域
        assertThat(canglan.isWalkable(new Vec3(256.84799844026566, 331.99881315231323, 0))).isFalse(); // 右侧填充边
        assertThat(canglan.isWalkable(new Vec3(-15.60754930973053, 72.17365503311157, 0))).isFalse();  // 底部填充边

        CurrentMapNavigation summit = (CurrentMapNavigation) tables.navigation(18000);
        assertThat(summit.spawn()).isEqualTo(tables.spawnPoint(18000));
        assertThat(summit.isWalkable(new Vec3(352.96875, 9.375, 0))).isTrue();      // 西北浮空石阶顶
        assertThat(summit.isWalkable(new Vec3(335.0, 153.125, 0))).isTrue();        // 山顶道祠前院东侧
        assertThat(summit.isWalkable(new Vec3(35.78125, 197.65625, 0))).isTrue();   // 双石像雪池南侧雪台
        assertThat(summit.isWalkable(new Vec3(268.59375, 182.8125, 0))).isFalse();  // 中秋圆台玉兔月饼案台
        assertThat(summit.isWalkable(new Vec3(58.4375, 203.125, 0))).isFalse();     // 双石像雪池水面
        assertThat(summit.isWalkable(new Vec3(184.21875, 300.78125, 0))).isFalse(); // 右侧填充边
        assertThat(summit.isWalkable(new Vec3(3.359375, 140.625, 0))).isFalse();    // 底部填充边

        CurrentMapNavigation linghe = (CurrentMapNavigation) tables.navigation(7);
        assertThat(linghe.spawn().horizontalDistance(tables.spawnPoint(7))).isLessThan(1e-9);
        Vec3 legacyPlaceholderSpawn = new Vec3(58.5, 222.5, 0);
        assertThat(linghe.isWalkable(legacyPlaceholderSpawn)).isFalse();
        assertThat(linghe.trace(legacyPlaceholderSpawn, linghe.spawn())).isEqualTo(new SceneNavigation.Move(linghe.spawn(), true));
        assertThat(linghe.isWalkable(new Vec3(240.26947021484375, 170.00198364257812, 0))).isTrue();  // 主木桥桥面
        assertThat(linghe.isWalkable(new Vec3(270.8698272705078, 279.9365997314453, 0))).isTrue();    // 东主屋月台
        assertThat(linghe.isWalkable(new Vec3(155.2684783935547, 129.20150756835938, 0))).isTrue();   // 西渡口栈桥
        assertThat(linghe.isWalkable(new Vec3(173.68535995483398, 248.20289611816406, 0))).isTrue();  // 东渡口栈桥
        assertThat(linghe.isWalkable(new Vec3(323.00376892089844, 164.3352508544922, 0))).isFalse();  // 河道水域
        assertThat(linghe.isWalkable(new Vec3(156.40182495117188, 173.4020233154297, 0))).isFalse();  // 系泊乌篷船
        assertThat(linghe.isWalkable(new Vec3(204.00238037109375, 344.0840148925781, 0))).isFalse();  // 右侧填充边
        assertThat(linghe.isWalkable(new Vec3(-28.333663940429688, 170.00198364257812, 0))).isFalse();// 底部填充边

        CurrentMapNavigation yunxiao = (CurrentMapNavigation) tables.navigation(8);
        assertThat(yunxiao.spawn()).isEqualTo(tables.spawnPoint(8));
        assertThat(yunxiao.isWalkable(legacyPlaceholderSpawn)).isFalse();
        assertThat(yunxiao.trace(legacyPlaceholderSpawn, yunxiao.spawn())).isEqualTo(new SceneNavigation.Move(yunxiao.spawn(), true));
        assertThat(yunxiao.isWalkable(new Vec3(24.0, 33.25, 0))).isTrue();     // 西南山门门洞
        assertThat(yunxiao.isWalkable(new Vec3(93.5, 57.5, 0))).isTrue();      // 演武堂院中
        assertThat(yunxiao.isWalkable(new Vec3(149.75, 51.0, 0))).isTrue();    // 莲花池石桥中段
        assertThat(yunxiao.isWalkable(new Vec3(152.25, 96.0, 0))).isTrue();    // 上层悬崖主桥中段
        assertThat(yunxiao.isWalkable(new Vec3(151.0, 159.0, 0))).isTrue();    // 凌霄主殿广场东侧
        assertThat(yunxiao.isWalkable(new Vec3(77.75, 108.0, 0))).isTrue();    // 下层悬崖石桥中段
        assertThat(yunxiao.isWalkable(new Vec3(54.0, 145.0, 0))).isTrue();     // 工坊庭院中央
        assertThat(yunxiao.isWalkable(new Vec3(94.5, 42.0, 0))).isFalse();     // 演武堂战鼓
        assertThat(yunxiao.isWalkable(new Vec3(150.0, 62.0, 0))).isFalse();    // 莲花池东侧水面
        assertThat(yunxiao.isWalkable(new Vec3(104.5, 100.0, 0))).isFalse();   // 中央悬崖沟壑
        assertThat(yunxiao.isWalkable(new Vec3(153.0, 147.5, 0))).isFalse();   // 主殿中轴香炉
        assertThat(yunxiao.isWalkable(new Vec3(113.0, 168.5, 0))).isFalse();   // 钟亭古钟

        CurrentMapNavigation guideng = (CurrentMapNavigation) tables.navigation(9);
        assertThat(guideng.spawn()).isEqualTo(tables.spawnPoint(9));
        assertThat(guideng.isWalkable(legacyPlaceholderSpawn)).isFalse();
        assertThat(guideng.trace(legacyPlaceholderSpawn, guideng.spawn())).isEqualTo(new SceneNavigation.Move(guideng.spawn(), true));
        assertThat(guideng.isWalkable(new Vec3(24.8828125, 10.3515625, 0))).isTrue();   // 西南石桥桥面
        assertThat(guideng.isWalkable(new Vec3(98.90625, 84.765625, 0))).isTrue();      // 北巷民居庭院
        assertThat(guideng.isWalkable(new Vec3(102.03125, 150.0, 0))).isTrue();         // 东北木牌坊入口
        assertThat(guideng.isWalkable(new Vec3(41.484375, 111.71875, 0))).isFalse();    // 糕点铺木推车
        assertThat(guideng.isWalkable(new Vec3(86.40625, 111.71875, 0))).isFalse();     // 茶楼双节编辑内部
        assertThat(guideng.isWalkable(new Vec3(6.71875, 80.0, 0))).isFalse();           // 底部填充边

        CurrentMapNavigation xuanyuan = (CurrentMapNavigation) tables.navigation(10);
        assertThat(xuanyuan.spawn()).isEqualTo(tables.spawnPoint(10));
        assertThat(xuanyuan.isWalkable(legacyPlaceholderSpawn)).isFalse();
        assertThat(xuanyuan.trace(legacyPlaceholderSpawn, xuanyuan.spawn())).isEqualTo(new SceneNavigation.Move(xuanyuan.spawn(), true));
        assertThat(xuanyuan.isWalkable(new Vec3(101.25, 71.6796875, 0))).isTrue();      // 北端神龛石门
        assertThat(xuanyuan.isWalkable(new Vec3(71.953125, 51.5625, 0))).isTrue();      // 左侧下行石阶
        assertThat(xuanyuan.isWalkable(new Vec3(76.0546875, 130.859375, 0))).isTrue();  // 右侧下行石阶
        assertThat(xuanyuan.isWalkable(new Vec3(32.890625, 143.75, 0))).isTrue();       // 东南入口石台
        assertThat(xuanyuan.isWalkable(new Vec3(91.484375, 51.5625, 0))).isFalse();     // 西北双节祭坛
        assertThat(xuanyuan.isWalkable(new Vec3(67.65625, 96.875, 0))).isFalse();       // 中央巨型化石
        assertThat(xuanyuan.isWalkable(new Vec3(50.078125, 54.6875, 0))).isFalse();     // 前侧断崖深沟
        assertThat(xuanyuan.isWalkable(new Vec3(45.78125, 150.0, 0))).isFalse();        // 东南春节鞭炮堆
        assertThat(xuanyuan.isWalkable(new Vec3(39.53125, 146.875, 0))).isFalse();      // 东南中秋蒲团
        assertThat(xuanyuan.isWalkable(new Vec3(61.40625, 183.59375, 0))).isFalse();    // 右侧填充边
        assertThat(xuanyuan.isWalkable(new Vec3(4.375, 78.125, 0))).isFalse();          // 底部填充边

        CurrentMapNavigation map19002 = (CurrentMapNavigation) tables.navigation(19002);
        assertThat(map19002.spawn()).isEqualTo(tables.spawnPoint(19002));
        assertThat(map19002.isWalkable(new Vec3(150.0, 175.78125, 0))).isTrue();        // 观星台前广场
        assertThat(map19002.isWalkable(new Vec3(123.4375, 259.375, 0))).isTrue();       // 东侧长廊
        assertThat(map19002.isWalkable(new Vec3(116.015625, 129.6875, 0))).isTrue();    // 中央石拱桥
        assertThat(map19002.isWalkable(new Vec3(176.171875, 75.78125, 0))).isTrue();    // 西北上院
        assertThat(map19002.isWalkable(new Vec3(61.71875, 60.15625, 0))).isTrue();      // 西南木桥
        assertThat(map19002.isWalkable(new Vec3(67.96875, 209.375, 0))).isTrue();       // 东南工坊前院
        assertThat(map19002.isWalkable(new Vec3(170.3125, 210.9375, 0))).isFalse();     // 观星台建筑
        assertThat(map19002.isWalkable(new Vec3(78.90625, 117.1875, 0))).isFalse();     // 荷花池水域
        assertThat(map19002.isWalkable(new Vec3(37.890625, 37.5, 0))).isFalse();        // 西南瀑布水潭
        assertThat(map19002.isWalkable(new Vec3(57.8125, 232.421875, 0))).isFalse();    // 东南古井
        assertThat(map19002.isWalkable(new Vec3(106.25, 273.4375, 0))).isFalse();       // 右侧填充边
        assertThat(map19002.isWalkable(new Vec3(5.46875, 132.8125, 0))).isFalse();      // 底部填充边

        CurrentMapNavigation map08100 = (CurrentMapNavigation) tables.navigation(8100);
        assertThat(map08100.spawn()).isEqualTo(tables.spawnPoint(8100));
        assertThat(map08100.isWalkable(new Vec3(98.125, 85.0, 0))).isTrue();            // 北洞口门廊
        assertThat(map08100.isWalkable(new Vec3(67.5, 65.0, 0))).isTrue();              // 左侧宽石阶中段
        assertThat(map08100.isWalkable(new Vec3(72.5, 145.0, 0))).isTrue();             // 右侧石阶中段
        assertThat(map08100.isWalkable(new Vec3(33.125, 72.5, 0))).isTrue();            // 西南外道中段
        assertThat(map08100.isWalkable(new Vec3(33.75, 170.0, 0))).isTrue();            // 东南洞口前
        assertThat(map08100.isWalkable(new Vec3(93.125, 78.75, 0))).isFalse();          // 左石台
        assertThat(map08100.isWalkable(new Vec3(95.0, 118.75, 0))).isFalse();           // 春节聚宝盆供台
        assertThat(map08100.isWalkable(new Vec3(96.25, 116.25, 0))).isFalse();          // 中秋大玉兔供台
        assertThat(map08100.isWalkable(new Vec3(63.125, 110.0, 0))).isFalse();          // 中央石雕碎石
        assertThat(map08100.isWalkable(new Vec3(42.5, 80.0, 0))).isFalse();             // 左下长沟
        assertThat(map08100.isWalkable(new Vec3(45.0, 135.0, 0))).isFalse();            // 右下长沟
        assertThat(map08100.isWalkable(new Vec3(60.0, 7.5, 0))).isFalse();              // 左侧留边
        assertThat(map08100.isWalkable(new Vec3(60.0, 192.5, 0))).isFalse();            // 右侧留边
        assertThat(map08100.isWalkable(new Vec3(118.125, 100.0, 0))).isFalse();         // 顶部留边
        assertThat(map08100.isWalkable(new Vec3(1.875, 100.0, 0))).isFalse();           // 底部留边

        CurrentMapNavigation map10100 = (CurrentMapNavigation) tables.navigation(10100);
        assertThat(map10100.spawn()).isEqualTo(tables.spawnPoint(10100));
        assertThat(map10100.isWalkable(new Vec3(36.25, 34.25, 0))).isTrue();            // 左下阶梯北侧平台
        assertThat(map10100.isWalkable(new Vec3(52.25, 7.25, 0))).isTrue();             // 西端外弯
        assertThat(map10100.isWalkable(new Vec3(45.25, 43.25, 0))).isTrue();            // 西南鞭炮下方通道
        assertThat(map10100.isWalkable(new Vec3(106.25, 97.75, 0))).isTrue();           // 北端山顶主弯
        assertThat(map10100.isWalkable(new Vec3(58.75, 148.75, 0))).isTrue();           // 东侧折返弯头
        assertThat(map10100.isWalkable(new Vec3(80.25, 175.25, 0))).isTrue();           // 东端石门洞口内廊
        assertThat(map10100.isWalkable(new Vec3(33.25, 34.25, 0))).isFalse();           // 左下下沉阶梯坑口
        assertThat(map10100.isWalkable(new Vec3(64.25, 44.25, 0))).isFalse();           // 西深谷尖峰顶
        assertThat(map10100.isWalkable(new Vec3(83.75, 80.25, 0))).isFalse();           // 中央大裂谷
        assertThat(map10100.isWalkable(new Vec3(32.75, 46.25, 0))).isFalse();           // 阶梯右春节鞭炮/福垫
        assertThat(map10100.isWalkable(new Vec3(47.25, 42.75, 0))).isFalse();           // 西南春节鞭炮/福垫
        assertThat(map10100.isWalkable(new Vec3(80.25, 96.25, 0))).isFalse();           // 太极台西南春节鞭炮/福垫
        assertThat(map10100.isWalkable(new Vec3(82.75, 171.25, 0))).isFalse();          // 东石门左柱灯笼
        assertThat(map10100.isWalkable(new Vec3(80.25, 179.75, 0))).isFalse();          // 东石门右柱灯笼
        assertThat(map10100.isWalkable(new Vec3(74.75, 191.25, 0))).isFalse();          // 右侧透明补边
        assertThat(map10100.isWalkable(new Vec3(7.75, 90.25, 0))).isFalse();            // 底部透明补边

        CurrentMapNavigation xuanyuanF2 = (CurrentMapNavigation) tables.navigation(11);
        assertThat(xuanyuanF2.spawn()).isEqualTo(tables.spawnPoint(11));
        assertThat(xuanyuanF2.isWalkable(new Vec3(54.25, 75.25, 0))).isTrue();          // 中央石阶
        assertThat(xuanyuanF2.isWalkable(new Vec3(23.75, 73.25, 0))).isTrue();          // 南侧圆台
        assertThat(xuanyuanF2.isWalkable(new Vec3(68.25, 96.25, 0))).isFalse();         // 中央岩岛
        assertThat(xuanyuanF2.isWalkable(new Vec3(61.25, 187.75, 0))).isFalse();        // 右侧暗灰补边

        CurrentMapNavigation hefeng = (CurrentMapNavigation) tables.navigation(12);
        assertThat(hefeng.spawn()).isEqualTo(tables.spawnPoint(12));
        assertThat(hefeng.isWalkable(new Vec3(157.75, 66.25, 0))).isTrue();             // 北木桥
        assertThat(hefeng.isWalkable(new Vec3(123.75, 74.25, 0))).isTrue();             // 中央石拱桥
        assertThat(hefeng.isWalkable(new Vec3(53.75, 133.75, 0))).isTrue();             // 临水书院木栈
        assertThat(hefeng.isWalkable(new Vec3(114.25, 179.75, 0))).isFalse();           // 东荷塘水面
        assertThat(hefeng.isWalkable(new Vec3(102.25, 237.75, 0))).isFalse();           // 东侧夹取补边

        CurrentMapNavigation xuanchao = (CurrentMapNavigation) tables.navigation(13);
        assertThat(xuanchao.spawn()).isEqualTo(tables.spawnPoint(13));
        assertThat(xuanchao.isWalkable(new Vec3(154.5, 172.5, 0))).isTrue();            // 中央木桥
        assertThat(xuanchao.isWalkable(new Vec3(261.5, 186.5, 0))).isTrue();            // 北院回路木桥
        assertThat(xuanchao.isWalkable(new Vec3(238.5, 162.5, 0))).isFalse();           // 北池水面
        assertThat(xuanchao.isWalkable(new Vec3(94.5, 227.5, 0))).isFalse();            // 东南湿地水面

        CurrentMapNavigation tingzhu = (CurrentMapNavigation) tables.navigation(14);
        assertThat(tingzhu.spawn().horizontalDistance(tables.spawnPoint(14))).isLessThan(1e-9);
        assertThat(tingzhu.isWalkable(new Vec3(5.147705078125, 77.25, 0))).isTrue();    // 南牌坊入口
        assertThat(tingzhu.isWalkable(new Vec3(114.647705078125, 127.75, 0))).isTrue(); // 上木桥
        assertThat(tingzhu.isWalkable(new Vec3(39.647705078125, 141.25, 0))).isTrue();  // 下桥东岸
        assertThat(tingzhu.isWalkable(new Vec3(100.647705078125, 132.25, 0))).isFalse();// 瀑布溪流
        assertThat(tingzhu.isWalkable(new Vec3(72.147705078125, 154.25, 0))).isFalse(); // 右侧透明补边

        CurrentMapNavigation map19000 = (CurrentMapNavigation) tables.navigation(19000);
        assertThat(map19000.spawn()).isEqualTo(tables.spawnPoint(19000));
        assertThat(map19000.isWalkable(new Vec3(117.75, 46.25, 0))).isTrue();           // 宫门石阶顶
        assertThat(map19000.isWalkable(new Vec3(45.25, 133.75, 0))).isTrue();           // 东南阶梯底
        assertThat(map19000.isWalkable(new Vec3(122.25, 76.75, 0))).isFalse();          // 春节元宝年桔堆
        assertThat(map19000.isWalkable(new Vec3(115.25, 124.25, 0))).isFalse();         // 中秋月饼茶桌
        assertThat(map19000.isWalkable(new Vec3(34.75, 78.25, 0))).isFalse();           // 南侧雪崖

        CurrentMapNavigation yunyin = (CurrentMapNavigation) tables.navigation(15);
        assertThat(yunyin.spawn()).isEqualTo(tables.spawnPoint(15));
        assertThat(yunyin.isWalkable(new Vec3(76.75, 53.25, 0))).isTrue();              // 西石拱桥桥面
        assertThat(yunyin.isWalkable(new Vec3(91.25, 156.25, 0))).isTrue();             // 正殿门台
        assertThat(yunyin.isWalkable(new Vec3(50.25, 180.25, 0))).isTrue();             // 东侧回环
        assertThat(yunyin.isWalkable(new Vec3(58.25, 54.25, 0))).isFalse();             // 溪潭水面
        assertThat(yunyin.isWalkable(new Vec3(92.25, 184.25, 0))).isFalse();            // 东厢中秋玉兔礼盒
        assertThat(yunyin.isWalkable(new Vec3(64.25, 232.25, 0))).isFalse();            // 右侧透明补边

        CurrentMapNavigation map08000 = (CurrentMapNavigation) tables.navigation(8000);
        assertThat(map08000.spawn()).isEqualTo(tables.spawnPoint(8000));
        assertThat(map08000.isWalkable(new Vec3(52.25, 52.25, 0))).isTrue();            // 西南云纹台
        assertThat(map08000.isWalkable(new Vec3(62.25, 166.25, 0))).isTrue();           // 东侧折梯平台
        assertThat(map08000.isWalkable(new Vec3(133.25, 70.75, 0))).isTrue();           // 上层山洞口
        assertThat(map08000.isWalkable(new Vec3(95.25, 132.25, 0))).isFalse();          // 太极台双节灯架
        assertThat(map08000.isWalkable(new Vec3(123.25, 167.25, 0))).isFalse();         // 东北双节挂幅/桂花
        assertThat(map08000.isWalkable(new Vec3(64.25, 112.25, 0))).isFalse();          // 中央崖壁

        CurrentMapNavigation palaceGallery = (CurrentMapNavigation) tables.navigation(16);
        assertThat(palaceGallery.spawn()).isEqualTo(tables.spawnPoint(16));
        assertThat(palaceGallery.isWalkable(new Vec3(31.25, 58.25, 0))).isTrue();       // 前景太极方台中心
        assertThat(palaceGallery.isWalkable(new Vec3(90.25, 37.25, 0))).isTrue();       // 左上主门太极高台
        assertThat(palaceGallery.isWalkable(new Vec3(102.25, 93.25, 0))).isTrue();      // 北亭露台前庭
        assertThat(palaceGallery.isWalkable(new Vec3(76.25, 138.25, 0))).isTrue();      // 东殿前阶露台
        assertThat(palaceGallery.isWalkable(new Vec3(16.25, 36.25, 0))).isFalse();      // 西南中秋月饼茶席
        assertThat(palaceGallery.isWalkable(new Vec3(19.25, 124.25, 0))).isFalse();     // 东南春节鞭炮礼盒
        assertThat(palaceGallery.isWalkable(new Vec3(60.25, 186.25, 0))).isFalse();     // 右侧延展补边

        CurrentMapNavigation xuanyuanF3 = (CurrentMapNavigation) tables.navigation(22);
        assertThat(xuanyuanF3.spawn()).isEqualTo(tables.spawnPoint(22));
        assertThat(xuanyuanF3.isWalkable(new Vec3(22.25, 88.25, 0))).isTrue();          // 南侧入口台
        assertThat(xuanyuanF3.isWalkable(new Vec3(102.25, 98.25, 0))).isTrue();         // 北侧大殿
        assertThat(xuanyuanF3.isWalkable(new Vec3(64.25, 160.25, 0))).isTrue();         // 东侧绕坑通道
        assertThat(xuanyuanF3.isWalkable(new Vec3(80.25, 44.25, 0))).isFalse();         // 西北双节供品台
        assertThat(xuanyuanF3.isWalkable(new Vec3(64.25, 136.25, 0))).isFalse();        // 东侧深坑
        assertThat(xuanyuanF3.isWalkable(new Vec3(60.25, 186.25, 0))).isFalse();        // 右侧透明补边

        CurrentMapNavigation beihai = (CurrentMapNavigation) tables.navigation(23);
        assertThat(beihai.spawn()).isEqualTo(tables.spawnPoint(23));
        assertThat(beihai.isWalkable(new Vec3(132.25, 108.25, 0))).isTrue();            // 北坡石阶
        assertThat(beihai.isWalkable(new Vec3(136.25, 144.25, 0))).isTrue();            // 东北山径
        assertThat(beihai.isWalkable(new Vec3(94.25, 148.25, 0))).isTrue();             // 东岭海景山道
        assertThat(beihai.isWalkable(new Vec3(124.25, 28.25, 0))).isFalse();            // 西北海域
        assertThat(beihai.isWalkable(new Vec3(54.25, 44.25, 0))).isFalse();             // 西南双节椰树供案
        assertThat(beihai.isWalkable(new Vec3(10.25, 80.25, 0))).isFalse();             // 底部延展补边

        CurrentMapNavigation wuming = (CurrentMapNavigation) tables.navigation(24);
        assertThat(wuming.spawn()).isEqualTo(tables.spawnPoint(24));
        assertThat(wuming.isWalkable(new Vec3(55.25, 55.25, 0))).isTrue();              // 木栈码头中央丁字口
        assertThat(wuming.isWalkable(new Vec3(198.25, 56.25, 0))).isTrue();             // 西北主宅前庭石台
        assertThat(wuming.isWalkable(new Vec3(232.25, 124.25, 0))).isTrue();            // 北侧上山土路
        assertThat(wuming.isWalkable(new Vec3(136.25, 34.25, 0))).isFalse();            // 临海悬崖凉亭（无直连）
        assertThat(wuming.isWalkable(new Vec3(90.25, 142.25, 0))).isFalse();            // 集市双节舞狮/玉兔月饼
        assertThat(wuming.isWalkable(new Vec3(120.25, 196.25, 0))).isFalse();           // 右侧延展补边

        CurrentMapNavigation map08200 = (CurrentMapNavigation) tables.navigation(8200);
        assertThat(map08200.spawn()).isEqualTo(tables.spawnPoint(8200));
        assertThat(map08200.isWalkable(new Vec3(98.25, 96.25, 0))).isTrue();            // 北层回环高台
        assertThat(map08200.isWalkable(new Vec3(22.25, 72.25, 0))).isTrue();            // 南侧底环道
        assertThat(map08200.isWalkable(new Vec3(55.25, 158.25, 0))).isTrue();           // 东口晶台前廊
        assertThat(map08200.isWalkable(new Vec3(66.25, 90.25, 0))).isFalse();           // 中央大裂谷
        assertThat(map08200.isWalkable(new Vec3(62.25, 156.25, 0))).isFalse();          // 东侧双节聚宝盆/玉兔茶案
        assertThat(map08200.isWalkable(new Vec3(60.25, 188.25, 0))).isFalse();          // 右侧延展补边
        assertThat(map08200.isWalkable(new Vec3(71.75, 65.25, 0))).isFalse();           // 西北暗渊裂口
        assertThat(map08200.isWalkable(new Vec3(32.75, 93.25, 0))).isFalse();           // 南环坑东南峭壁
        assertThat(map08200.isWalkable(new Vec3(69.25, 115.75, 0))).isFalse();          // 东阶左侧崖面
        assertThat(map08200.isWalkable(new Vec3(54.75, 156.25, 0))).isFalse();          // 东口凸出崖石

        CurrentMapNavigation taoliu = (CurrentMapNavigation) tables.navigation(25);
        assertThat(taoliu.spawn()).isEqualTo(tables.spawnPoint(25));
        assertThat(taoliu.isWalkable(new Vec3(92.875, 68.125, 0))).isTrue();
        assertThat(taoliu.isWalkable(new Vec3(70.375, 71.25, 0))).isFalse();

        CurrentMapNavigation map01007 = (CurrentMapNavigation) tables.navigation(1007);
        assertThat(map01007.spawn()).isEqualTo(tables.spawnPoint(1007));
        assertThat(map01007.isWalkable(new Vec3(79.625, 120.0, 0))).isTrue();
        assertThat(map01007.isWalkable(new Vec3(75.25, 92.1875, 0))).isFalse();

        CurrentMapNavigation map09000 = (CurrentMapNavigation) tables.navigation(9000);
        assertThat(map09000.spawn().horizontalDistance(tables.spawnPoint(9000))).isLessThan(1e-9);
        assertThat(map09000.isWalkable(new Vec3(288.0, 269.0, 0))).isTrue();
        assertThat(map09000.isWalkable(new Vec3(272.0, 83.00000000000001, 0))).isFalse();

        CurrentMapNavigation map15000 = (CurrentMapNavigation) tables.navigation(15000);
        assertThat(map15000.spawn()).isEqualTo(tables.spawnPoint(15000));
        assertThat(map15000.isWalkable(new Vec3(57.1875, 41.875, 0))).isTrue();
        assertThat(map15000.isWalkable(new Vec3(128.75, 75.0, 0))).isFalse();

        CurrentMapNavigation map23007 = (CurrentMapNavigation) tables.navigation(23007);
        assertThat(map23007.spawn()).isEqualTo(tables.spawnPoint(23007));
        assertThat(map23007.isWalkable(new Vec3(116.875, 72.5, 0))).isTrue();
        assertThat(map23007.isWalkable(new Vec3(44.375, 130.625, 0))).isFalse();

        CurrentMapNavigation yunqi = (CurrentMapNavigation) tables.navigation(26);
        assertThat(yunqi.spawn()).isEqualTo(tables.spawnPoint(26));
        assertThat(yunqi.isWalkable(new Vec3(177.25, 148.125, 0))).isTrue();       // 主殿前石阶
        assertThat(yunqi.isWalkable(new Vec3(246.0, 244.0625, 0))).isTrue();       // 东北沙滩
        assertThat(yunqi.isWalkable(new Vec3(70.6875, 241.875, 0))).isTrue();      // 东南木栈码头
        assertThat(yunqi.isWalkable(new Vec3(179.125, 127.5, 0))).isFalse();       // 主殿院外双节供品区
        assertThat(yunqi.isWalkable(new Vec3(193.65625, 253.4375, 0))).isFalse();  // 东岸荷塘水域
        assertThat(yunqi.isWalkable(new Vec3(143.5, 285.625, 0))).isFalse();       // 右侧延展填充边
        assertThat(yunqi.isWalkable(new Vec3(15.375, 140.625, 0))).isFalse();      // 底部延展填充边

        CurrentMapNavigation guiyuan = (CurrentMapNavigation) tables.navigation(1);
        assertThat(guiyuan.spawn()).isEqualTo(tables.spawnPoint(1));
        assertThat(guiyuan.isWalkable(new Vec3(132.5, 35.0, 0))).isTrue();
        assertThat(guiyuan.isWalkable(new Vec3(96.0, 208.0, 0))).isTrue();
        assertThat(guiyuan.isWalkable(new Vec3(140.625, 273.75, 0))).isTrue();
        assertThat(guiyuan.isWalkable(new Vec3(28.0, 240.0, 0))).isTrue();
        assertThat(guiyuan.isWalkable(new Vec3(122.5, 208.0, 0))).isFalse();
        assertThat(guiyuan.isWalkable(new Vec3(96.0, 56.0, 0))).isFalse();
        assertThat(guiyuan.isWalkable(new Vec3(72.0, 240.0, 0))).isFalse();

        CurrentMapNavigation taixuan = (CurrentMapNavigation) tables.navigation(27);
        assertThat(taixuan.spawn()).isEqualTo(tables.spawnPoint(27));
        assertThat(taixuan.isWalkable(new Vec3(15.0, 22.5, 0))).isTrue();
        assertThat(taixuan.isWalkable(new Vec3(116.25, 116.25, 0))).isTrue();
        assertThat(taixuan.isWalkable(new Vec3(100.0, 87.5, 0))).isFalse();
        assertThat(taixuan.isWalkable(new Vec3(80.0, 3.90625, 0))).isFalse();

        CurrentMapNavigation map02000 = (CurrentMapNavigation) tables.navigation(2000);
        assertThat(map02000.spawn()).isEqualTo(tables.spawnPoint(2000));
        assertThat(map02000.isWalkable(new Vec3(356.0, 225.0, 0))).isTrue();
        assertThat(map02000.isWalkable(new Vec3(56.0, 256.0, 0))).isTrue();
        assertThat(map02000.isWalkable(new Vec3(216.0, 168.0, 0))).isFalse();
        assertThat(map02000.isWalkable(new Vec3(16.0, 160.0, 0))).isFalse();

        CurrentMapNavigation map04000 = (CurrentMapNavigation) tables.navigation(4000);
        assertThat(map04000.spawn()).isEqualTo(tables.spawnPoint(4000));
        assertThat(map04000.isWalkable(new Vec3(246.0, 170.0, 0))).isTrue();
        assertThat(map04000.isWalkable(new Vec3(24.0, 168.0, 0))).isTrue();
        assertThat(map04000.isWalkable(new Vec3(124.0, 104.0, 0))).isFalse();
        assertThat(map04000.isWalkable(new Vec3(60.0, 208.0, 0))).isFalse();

        CurrentMapNavigation map06000 = (CurrentMapNavigation) tables.navigation(6000);
        assertThat(map06000.spawn()).isEqualTo(tables.spawnPoint(6000));
        assertThat(map06000.isWalkable(new Vec3(86.0, 80.0, 0))).isTrue();
        assertThat(map06000.isWalkable(new Vec3(8.0, 18.0, 0))).isTrue();
        assertThat(map06000.isWalkable(new Vec3(64.0, 80.0, 0))).isFalse();
        assertThat(map06000.isWalkable(new Vec3(48.0, 156.0, 0))).isFalse();

        CurrentMapNavigation map11005 = (CurrentMapNavigation) tables.navigation(11005);
        assertThat(map11005.spawn()).isEqualTo(tables.spawnPoint(11005));
        assertThat(map11005.isWalkable(new Vec3(151.9815, 271.9547, 0))).isTrue();
        assertThat(map11005.isWalkable(new Vec3(42.9815, 258.9547, 0))).isTrue();
        assertThat(map11005.isWalkable(new Vec3(119.9815, 166.4547, 0))).isFalse();
        assertThat(map11005.isWalkable(new Vec3(119.9815, 316.4547, 0))).isFalse();

        CurrentMapNavigation map24000 = (CurrentMapNavigation) tables.navigation(24000);
        assertThat(map24000.spawn()).isEqualTo(tables.spawnPoint(24000));
        assertThat(map24000.isWalkable(new Vec3(60.5, -63.25, 0))).isTrue();
        assertThat(map24000.isWalkable(new Vec3(-64.625, 0.0, 0))).isTrue();
        assertThat(map24000.isWalkable(new Vec3(11.0, 33.0, 0))).isFalse();
        assertThat(map24000.isWalkable(new Vec3(72.875, 0.0, 0))).isFalse();

        CurrentMapNavigation map60000 = (CurrentMapNavigation) tables.navigation(60000);
        assertThat(map60000.spawn()).isEqualTo(tables.spawnPoint(60000));
        assertThat(map60000.isWalkable(new Vec3(50.0, 130.0, 0))).isTrue();
        assertThat(map60000.isWalkable(new Vec3(97.5, 80.0, 0))).isTrue();
        assertThat(map60000.isWalkable(new Vec3(75.0, 90.0, 0))).isFalse();
        assertThat(map60000.isWalkable(new Vec3(25.0, 130.0, 0))).isFalse();

        CurrentMapNavigation map23000 = (CurrentMapNavigation) tables.navigation(23000);
        assertThat(map23000.spawn()).isEqualTo(tables.spawnPoint(23000));
        assertThat(map23000.isWalkable(new Vec3(30.5, 64.5, 0))).isTrue();
        assertThat(map23000.isWalkable(new Vec3(212.0, 18.5, 0))).isTrue();
        assertThat(map23000.isWalkable(new Vec3(184.0, 140.0, 0))).isTrue();
        assertThat(map23000.isWalkable(new Vec3(146.5, 62.0, 0))).isFalse();
        assertThat(map23000.isWalkable(new Vec3(112.0, 184.0, 0))).isFalse();
        assertThat(map23000.isWalkable(new Vec3(1.0, 96.0, 0))).isFalse();

        CurrentMapNavigation map14Courtyard = (CurrentMapNavigation) tables.navigation(30);
        assertThat(map14Courtyard.spawn()).isEqualTo(tables.spawnPoint(30));
        assertThat(map14Courtyard.isWalkable(new Vec3(136.75, 5.25, 0))).isTrue();
        assertThat(map14Courtyard.isWalkable(new Vec3(88.75, 73.25, 0))).isFalse();

        CurrentMapNavigation map03000 = (CurrentMapNavigation) tables.navigation(3000);
        assertThat(map03000.spawn()).isEqualTo(tables.spawnPoint(3000));
        assertThat(map03000.isWalkable(new Vec3(150.75, 89.25, 0))).isTrue();
        assertThat(map03000.isWalkable(new Vec3(80.75, 79.25, 0))).isFalse();

        CurrentMapNavigation map07001 = (CurrentMapNavigation) tables.navigation(7001);
        assertThat(map07001.spawn()).isEqualTo(tables.spawnPoint(7001));
        assertThat(map07001.isWalkable(new Vec3(148.75, 79.25, 0))).isTrue();
        assertThat(map07001.isWalkable(new Vec3(68.75, 109.25, 0))).isFalse();

        CurrentMapNavigation map08001 = (CurrentMapNavigation) tables.navigation(8001);
        assertThat(map08001.spawn()).isEqualTo(tables.spawnPoint(8001));
        assertThat(map08001.isWalkable(new Vec3(104.75, 105.25, 0))).isTrue();
        assertThat(map08001.isWalkable(new Vec3(98.75, 85.25, 0))).isFalse();

        CurrentMapNavigation map33009 = (CurrentMapNavigation) tables.navigation(33009);
        assertThat(map33009.spawn()).isEqualTo(tables.spawnPoint(33009));
        assertThat(map33009.isWalkable(new Vec3(120.75, 71.25, 0))).isTrue();
        assertThat(map33009.isWalkable(new Vec3(52.75, 93.25, 0))).isFalse();

        CurrentMapNavigation map41081 = (CurrentMapNavigation) tables.navigation(41081);
        assertThat(map41081.spawn()).isEqualTo(tables.spawnPoint(41081));
        assertThat(map41081.isWalkable(new Vec3(88.75, 81.25, 0))).isTrue();
        assertThat(map41081.isWalkable(new Vec3(38.75, 79.25, 0))).isFalse();

        CurrentMapNavigation dieyunPass = (CurrentMapNavigation) tables.navigation(31);
        assertThat(dieyunPass.spawn().horizontalDistance(tables.spawnPoint(31))).isLessThan(1e-6);
        assertThat(dieyunPass.isWalkable(new Vec3(94.228201, 74.022903, 0))).isTrue();
        assertThat(dieyunPass.isWalkable(new Vec3(106.0, 72.0, 0))).isFalse();

        CurrentMapNavigation map07000 = (CurrentMapNavigation) tables.navigation(7000);
        assertThat(map07000.spawn()).isEqualTo(tables.spawnPoint(7000));
        assertThat(map07000.isWalkable(new Vec3(85.75, 85.25, 0))).isTrue();
        assertThat(map07000.isWalkable(new Vec3(118.75, 145.25, 0))).isFalse();

        CurrentMapNavigation lutingFerry = (CurrentMapNavigation) tables.navigation(32);
        assertThat(lutingFerry.spawn()).isEqualTo(tables.spawnPoint(32));
        assertThat(lutingFerry.isWalkable(new Vec3(46.8125, 53.25, 0))).isTrue();
        assertThat(lutingFerry.isWalkable(new Vec3(37.9375, 59.9375, 0))).isFalse();

        CurrentMapNavigation waterfallTown = (CurrentMapNavigation) tables.navigation(34);
        assertThat(waterfallTown.spawn()).isEqualTo(tables.spawnPoint(34));
        assertThat(waterfallTown.isWalkable(new Vec3(134.0, 179.0, 0))).isTrue();
        assertThat(waterfallTown.isWalkable(new Vec3(168.0, 92.0, 0))).isTrue();
        assertThat(waterfallTown.isWalkable(new Vec3(127.125, 200.0, 0))).isFalse();
        assertThat(waterfallTown.isWalkable(new Vec3(130.0, 316.0, 0))).isFalse();
        assertThat(waterfallTown.isWalkable(new Vec3(16.0, 156.5, 0))).isFalse();

        CurrentMapNavigation windmoonGarden = (CurrentMapNavigation) tables.navigation(35);
        assertThat(windmoonGarden.spawn()).isEqualTo(tables.spawnPoint(35));
        assertThat(windmoonGarden.isWalkable(new Vec3(147.75, 130.25, 0))).isTrue();
        assertThat(windmoonGarden.isWalkable(new Vec3(85.75, 87.25, 0))).isTrue();
        assertThat(windmoonGarden.isWalkable(new Vec3(130.25, 129.25, 0))).isFalse();
        assertThat(windmoonGarden.isWalkable(new Vec3(123.75, 276.25, 0))).isFalse();
        assertThat(windmoonGarden.isWalkable(new Vec3(1.75, 130.25, 0))).isFalse();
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
