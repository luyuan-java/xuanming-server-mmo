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
        assertThat(tables.spawnPoint(1)).isEqualTo(new Vec3(58.5, 222.5, 0));
        assertThat(tables.spawnPoint(2).horizontalDistance(new Vec3(70.0, 205.0, 0))).isLessThan(1e-9);
        assertThat(tables.spawnPoint(3)).isEqualTo(new Vec3(163.25, 89.75, 0));
        assertThat(tables.spawnPoint(4)).isEqualTo(new Vec3(-65.1943359375, -83.6923828125, 0));
        assertThat(tables.spawnPoint(5)).isEqualTo(new Vec3(58.5, 222.5, 0));
        assertThat(tables.spawnPoint(6).horizontalDistance(new Vec3(129.4218017965555, 23.110906512290242, 0))).isLessThan(1e-9);
        assertThat(tables.spawnPoint(7).horizontalDistance(new Vec3(134.8682403564453, 56.667327880859375, 0))).isLessThan(1e-9);
        assertThat(tables.spawnPoint(8)).isEqualTo(new Vec3(73.0, 80.0, 0));
        assertThat(tables.spawnPoint(9)).isEqualTo(new Vec3(62.96875, 85.15625, 0));
        assertThat(tables.spawnPoint(10)).isEqualTo(new Vec3(55.0, 90.0, 0));
        assertThat(tables.spawnPoint(8100)).isEqualTo(new Vec3(47.5, 102.5, 0));
        assertThat(tables.spawnPoint(10100)).isEqualTo(new Vec3(83.75, 113.75, 0));
        assertThat(tables.spawnPoint(18000)).isEqualTo(new Vec3(249.84375, 148.4375, 0));
        assertThat(tables.spawnPoint(19002)).isEqualTo(new Vec3(117.5, 177.5, 0));
        assertThat(tables.spawnPoint(19003)).isEqualTo(new Vec3(51.25, 125.0, 0));
        assertThat(tables.spawnPoint(20000)).isEqualTo(new Vec3(140.0, 160.0, 0));
        for (int id = 1; id <= 16; id++) {
            assertThat(tables.navigation(id).isWalkable(tables.spawnPoint(id))).isTrue();
            assertThat(tables.navigation(id)).isInstanceOf(CurrentMapNavigation.class);
        }
        assertThat(tables.worldSceneConfigIds()).contains(8100, 10100, 18000, 19002, 19003, 20000);
        assertThat(tables.navigation(8100)).isInstanceOf(CurrentMapNavigation.class);
        assertThat(tables.navigation(8100).isWalkable(tables.spawnPoint(8100))).isTrue();
        assertThat(tables.navigation(10100)).isInstanceOf(CurrentMapNavigation.class);
        assertThat(tables.navigation(10100).isWalkable(tables.spawnPoint(10100))).isTrue();
        assertThat(tables.navigation(18000)).isInstanceOf(CurrentMapNavigation.class);
        assertThat(tables.navigation(18000).isWalkable(tables.spawnPoint(18000))).isTrue();
        assertThat(tables.navigation(19002)).isInstanceOf(CurrentMapNavigation.class);
        assertThat(tables.navigation(19002).isWalkable(tables.spawnPoint(19002))).isTrue();
        assertThat(tables.navigation(19003)).isInstanceOf(CurrentMapNavigation.class);
        assertThat(tables.navigation(19003).isWalkable(tables.spawnPoint(19003))).isTrue();
        assertThat(tables.navigation(20000)).isInstanceOf(CurrentMapNavigation.class);
        assertThat(tables.navigation(20000).isWalkable(tables.spawnPoint(20000))).isTrue();
        assertThat(tables.navigation(1)).isSameAs(tables.navigation(5));
        assertThat(tables.navigation(4)).isNotSameAs(tables.navigation(5));
        assertThat(tables.navigation(6)).isNotSameAs(tables.navigation(5));
        assertThat(tables.navigation(7)).isNotSameAs(tables.navigation(5));
        assertThat(tables.navigation(8)).isNotSameAs(tables.navigation(5));
        assertThat(tables.navigation(9)).isNotSameAs(tables.navigation(5));
        assertThat(tables.navigation(10)).isNotSameAs(tables.navigation(5));
        assertThat(tables.navigation(8100)).isNotSameAs(tables.navigation(5));
        assertThat(tables.navigation(10100)).isNotSameAs(tables.navigation(5));
        assertThat(tables.navigation(18000)).isNotSameAs(tables.navigation(5));
        assertThat(tables.navigation(19002)).isNotSameAs(tables.navigation(5));
        assertThat(tables.navigation(19003)).isNotSameAs(tables.navigation(5));
        assertThat(tables.navigation(20000)).isNotSameAs(tables.navigation(5));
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

        CurrentMapNavigation map19003 = (CurrentMapNavigation) tables.navigation(19003);
        assertThat(map19003.spawn()).isEqualTo(tables.spawnPoint(19003));
        assertThat(map19003.isWalkable(new Vec3(71.7578125, 125.0, 0))).isTrue();       // 亭台前阶
        assertThat(map19003.isWalkable(new Vec3(98.125, 154.296875, 0))).isTrue();      // 东北宽石桥中段
        assertThat(map19003.isWalkable(new Vec3(82.890625, 57.03125, 0))).isTrue();     // 西侧短木桥中段
        assertThat(map19003.isWalkable(new Vec3(91.09375, 100.0, 0))).isFalse();        // 中央弯渠水面
        assertThat(map19003.isWalkable(new Vec3(65.3125, 157.03125, 0))).isFalse();     // 主院双节桌案并集
        assertThat(map19003.isWalkable(new Vec3(61.40625, 226.5625, 0))).isFalse();     // 右侧填充边
        assertThat(map19003.isWalkable(new Vec3(0.234375, 105.46875, 0))).isFalse();    // 下侧填充边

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
