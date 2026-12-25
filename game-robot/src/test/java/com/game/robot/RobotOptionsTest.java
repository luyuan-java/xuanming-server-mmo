package com.game.robot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.robot.scenario.ExpectJump;
import com.game.robot.scenario.CrossZoneGate;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RobotOptionsTest {

    private static final Map<String, String> ENV = Map.of(RobotOptions.PASSWORD_ENV, "dev-secret");
    private static final long NOW = 1_760_000_000_000L;

    @Test
    void 人数档子命令使用完整全球匹配流程且无需开发管理口() throws Exception {
        RobotOptions options = RobotOptions.parse(List.of("pve-team-size", "--expect-dev", "deny"), ENV, NOW);
        assertThat(options.scenario()).isEqualTo(RobotOptions.Scenario.PVE_TEAM_SIZE);
        assertThat(options.expectDevAllowed()).isFalse();
        assertThat(RobotOptions.subcommand(options.scenario())).isEqualTo("pve-team-size");
    }

    @Test
    void movement管理端口与挂机开关缺省值_不解析实例专用选项() throws Exception {
        RobotOptions o = RobotOptions.parse(List.of("movement", "--mirror-config-id", "invalid"), ENV, NOW);
        assertThat(o.sceneAdminUrl()).isEqualTo("http://127.0.0.1:18104");
        assertThat(o.afkProbe()).isFalse();
        assertThat(o.expectDevAllowed()).isTrue();
    }

    @Test
    void movement管理端口和挂机开关的优先级与开关写法() throws Exception {
        Map<String, String> env = Map.of(RobotOptions.PASSWORD_ENV, "p", "GAME_ROBOT_SCENE_ADMIN_URL", "http://env:8/",
                "GAME_ROBOT_AFK_PROBE", "true");
        RobotOptions fromEnv = RobotOptions.parse(List.of("movement"), env, NOW);
        assertThat(fromEnv.sceneAdminUrl()).isEqualTo("http://env:8");
        assertThat(fromEnv.afkProbe()).isTrue();
        RobotOptions arg = RobotOptions.parse(List.of("--afk-probe", "movement", "--scene-admin-url=https://arg:9//",
                "--expect-dev", "deny"), env, NOW);
        assertThat(arg.sceneAdminUrl()).isEqualTo("https://arg:9");
        assertThat(arg.afkProbe()).isTrue();
        assertThat(arg.expectDevAllowed()).isFalse();
        assertThat(RobotOptions.parse(List.of("movement", "--afk-probe", "false"), env, NOW).afkProbe()).isFalse();
        assertThat(InstanceOptions.parse(List.of("dungeon", "--scene-admin-url=https://arg:9//"), env).sceneAdminUrl())
                .isEqualTo(arg.sceneAdminUrl());
    }

    @Test
    void movement管理端口和挂机非法参数明确拒绝() {
        assertThatThrownBy(() -> RobotOptions.parse(List.of("movement", "--scene-admin-url", "localhost:1"), ENV, NOW))
                .hasMessageContaining("--scene-admin-url");
        assertThatThrownBy(() -> RobotOptions.parse(List.of("movement", "--afk-probe=maybe"), ENV, NOW))
                .hasMessageContaining("--afk-probe");
        assertThat(RobotOptions.usage()).contains("单scene节点", "--afk-probe", "GAME_ADMIN_TOKEN");
    }

    @Test
    void 缺省值() throws Exception {
        RobotOptions o = RobotOptions.parse(List.of("smoke"), ENV, NOW);
        assertThat(o.scenario()).isEqualTo(RobotOptions.Scenario.SMOKE);
        assertThat(o.gatewayUrl()).isEqualTo("http://127.0.0.1:18081");
        assertThat(o.zoneId()).isEqualTo(1);
        assertThat(o.accountPrefix()).isEqualTo("robot_java_");
        assertThat(o.count()).isEqualTo(3);
        assertThat(o.runTag()).isEqualTo(Long.toString(NOW, 36));
        assertThat(o.connectTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(o.requestTimeout()).isEqualTo(Duration.ofSeconds(15));
        assertThat(o.enterSceneTimeout()).isEqualTo(Duration.ofSeconds(15));
        assertThat(o.observeTimeout()).isEqualTo(Duration.ofSeconds(2));
        assertThat(o.expectJump()).isEqualTo(ExpectJump.AUTO);
        assertThat(o.password()).isEqualTo("dev-secret");
    }

    @Test
    void 命令行优先于环境变量_两种写法都认() throws Exception {
        Map<String, String> env = Map.of(RobotOptions.PASSWORD_ENV, "p",
                "GAME_ROBOT_GATEWAY", "http://env:1/", "GAME_ROBOT_ZONE", "7", "GAME_ROBOT_OBSERVE_TIMEOUT_MS", "900");
        RobotOptions o = RobotOptions.parse(List.of("--zone=2", "movement", "--gateway", "http://arg:2//",
                "--expect-jump", "CORRECT", "--run-tag", "t1"), env, NOW);
        assertThat(o.scenario()).isEqualTo(RobotOptions.Scenario.MOVEMENT);
        assertThat(o.gatewayUrl()).isEqualTo("http://arg:2");
        assertThat(o.zoneId()).isEqualTo(2);
        assertThat(o.observeTimeout()).isEqualTo(Duration.ofMillis(900));
        assertThat(o.expectJump()).isEqualTo(ExpectJump.CORRECT);
        assertThat(o.runTag()).isEqualTo("t1");
    }

    @Test
    void 口令只从环境变量来_缺失即参数错误() {
        assertThatThrownBy(() -> RobotOptions.parse(List.of("smoke"), Map.of(), NOW))
                .isInstanceOf(UsageException.class)
                .hasMessageContaining(RobotOptions.PASSWORD_ENV);
        assertThatThrownBy(() -> RobotOptions.parse(List.of("smoke", "--password", "x"), ENV, NOW))
                .isInstanceOf(UsageException.class)
                .hasMessageContaining("未知选项");
    }

    @Test
    void currency_缺省期望放行_deny可选_其他取值报错() throws Exception {
        RobotOptions o = RobotOptions.parse(List.of("currency", "--run-tag", "x1"), ENV, NOW);
        assertThat(o.scenario()).isEqualTo(RobotOptions.Scenario.CURRENCY);
        assertThat(o.expectGmAllowed()).isTrue();
        assertThat(RobotOptions.parse(List.of("currency", "--expect-gm", "deny"), ENV, NOW).expectGmAllowed()).isFalse();
        assertThatThrownBy(() -> RobotOptions.parse(List.of("currency", "--expect-gm", "maybe"), ENV, NOW))
                .hasMessageContaining("--expect-gm");
    }

    @Test
    void attribute_账号带at标签_同样认expect_gm() throws Exception {
        RobotOptions o = RobotOptions.parse(List.of("attribute", "--run-tag", "x1", "--expect-gm", "deny"), ENV, NOW);
        assertThat(o.scenario()).isEqualTo(RobotOptions.Scenario.ATTRIBUTE);
        assertThat(o.expectGmAllowed()).isFalse();
        assertThat(com.game.robot.scenario.AttributeScenario.accountName(o.accountPrefix(), o.runTag()))
                .isEqualTo("robot_java_atx1");
    }

    @Test
    void features_账号带feat标签() throws Exception {
        RobotOptions o = RobotOptions.parse(List.of("features", "--run-tag", "x1"), ENV, NOW);
        assertThat(o.scenario()).isEqualTo(RobotOptions.Scenario.FEATURES);
        assertThat(com.game.robot.scenario.FeaturesScenario.accountName(o.accountPrefix(), o.runTag()))
                .isEqualTo("robot_java_featx1");
        assertThat(RobotOptions.usage()).contains("features");
    }

    @Test
    void skill_两个账号带sk标签() throws Exception {
        RobotOptions o = RobotOptions.parse(List.of("skill", "--run-tag", "x1"), ENV, NOW);
        assertThat(o.scenario()).isEqualTo(RobotOptions.Scenario.SKILL);
        assertThat(com.game.robot.scenario.SkillScenario.accountName(o.accountPrefix(), o.runTag(), "a"))
                .isEqualTo("robot_java_skx1a");
        assertThat(RobotOptions.usage()).contains("skill");
    }

    @Test
    void pet_账号带pet标签() throws Exception {
        RobotOptions o = RobotOptions.parse(List.of("pet", "--run-tag", "x1"), ENV, NOW);
        assertThat(o.scenario()).isEqualTo(RobotOptions.Scenario.PET);
        assertThat(com.game.robot.scenario.PetScenario.accountName(o.accountPrefix(), o.runTag()))
                .isEqualTo("robot_java_petx1");
        assertThat(RobotOptions.usage()).contains("pet ");
    }

    @Test
    void craft_proxy_smoke_两个账号带cp标签() throws Exception {
        RobotOptions o = RobotOptions.parse(List.of("craft-proxy-smoke", "--run-tag", "x1"), ENV, NOW);
        assertThat(o.scenario()).isEqualTo(RobotOptions.Scenario.CRAFT_PROXY_SMOKE);
        assertThat(com.game.robot.scenario.CraftProxyScenario.accountName(o.accountPrefix(), o.runTag(), "m"))
                .isEqualTo("robot_java_cpx1_m");
        assertThat(RobotOptions.usage()).contains("craft-proxy-smoke ", "CRAFT_PROXY_SMOKE_FAIL step=");
    }

    @Test
    void tournament_三个子命令_账号超长按人数最多的对阵树场景算() throws Exception {
        for (RobotOptions.Scenario scenario : List.of(RobotOptions.Scenario.TOURNAMENT_REGISTRATION_SMOKE,
                RobotOptions.Scenario.TOURNAMENT_SEASON_SMOKE, RobotOptions.Scenario.TOURNAMENT_BRACKET_SMOKE)) {
            String subcommand = RobotOptions.subcommand(scenario);
            RobotOptions o = RobotOptions.parse(List.of(subcommand, "--run-tag", "x1"), ENV, NOW);
            assertThat(o.scenario()).isEqualTo(scenario);
            assertThat(RobotOptions.isTournament(scenario)).isTrue();
            assertThat(RobotOptions.usage()).contains(subcommand + " ", scenario.name() + "_OK", scenario.name() + "_FAIL step=");
        }
        assertThat(RobotOptions.isTournament(RobotOptions.Scenario.MATCH_5V5)).isFalse();
        assertThat(com.game.robot.scenario.TournamentBracketScenario.longestAccount("robot_java_", "x1")).isEqualTo("robot_java_tbx1_25");
        // 前缀 57 + tb + 标签 2 + _25 = 64 正好放得下，再长一个字就拒绝
        RobotOptions.parse(List.of("tournament-season-smoke", "--run-tag", "x1", "--prefix", "p".repeat(57)), ENV, NOW);
        assertThatThrownBy(() -> RobotOptions.parse(List.of("tournament-season-smoke", "--run-tag", "x1", "--prefix", "p".repeat(58)), ENV, NOW))
                .hasMessageContaining("超过 64");
    }

    @Test
    void toString_不带口令() throws Exception {
        assertThat(RobotOptions.parse(List.of("smoke"), ENV, NOW).toString()).doesNotContain("dev-secret").contains("***");
    }

    @Test
    void 非法参数() {
        assertThatThrownBy(() -> RobotOptions.parse(List.of(), ENV, NOW)).hasMessageContaining("缺少子命令");
        assertThatThrownBy(() -> RobotOptions.parse(List.of("fly"), ENV, NOW)).hasMessageContaining("未知子命令");
        assertThatThrownBy(() -> RobotOptions.parse(List.of("smoke", "--zone", "0"), ENV, NOW)).hasMessageContaining("--zone");
        assertThatThrownBy(() -> RobotOptions.parse(List.of("smoke", "--count", "x"), ENV, NOW)).hasMessageContaining("不是整数");
        assertThatThrownBy(() -> RobotOptions.parse(List.of("smoke", "--gateway", "127.0.0.1:18081"), ENV, NOW))
                .hasMessageContaining("http://");
        assertThatThrownBy(() -> RobotOptions.parse(List.of("movement", "--run-tag", "Bad-Tag"), ENV, NOW))
                .hasMessageContaining("--run-tag");
        assertThatThrownBy(() -> RobotOptions.parse(List.of("movement", "--expect-jump", "maybe"), ENV, NOW))
                .hasMessageContaining("--expect-jump");
        assertThatThrownBy(() -> RobotOptions.parse(List.of("smoke", "--request-timeout-ms", "0"), ENV, NOW))
                .hasMessageContaining("--request-timeout-ms");
        assertThatThrownBy(() -> RobotOptions.parse(List.of("smoke", "--zone"), ENV, NOW)).hasMessageContaining("缺少取值");
    }

    @Test
    void 账号超长时拒绝() {
        String prefix = "robot_" + "x".repeat(60);
        assertThatThrownBy(() -> RobotOptions.parse(List.of("smoke", "--prefix", prefix), ENV, NOW))
                .hasMessageContaining("超过 64");
    }

    @Test
    void battle_缺省管理端口18112_期望dev接口开放_不跑慢用例_账号带bt标签() throws Exception {
        RobotOptions o = RobotOptions.parse(List.of("battle", "--run-tag", "t1"), ENV, NOW);
        assertThat(o.scenario()).isEqualTo(RobotOptions.Scenario.BATTLE);
        assertThat(o.battleAdminUrl()).isEqualTo("http://127.0.0.1:18112");
        assertThat(o.expectDevAllowed()).isTrue();
        assertThat(o.slow()).isFalse();
        assertThat(com.game.robot.scenario.BattleScenario.accountName(o.accountPrefix(), o.runTag(), "a")).isEqualTo("robot_java_btt1_a");
        assertThat(com.game.robot.scenario.BattleEdgeScenario.accountName(o.accountPrefix(), o.runTag(), "a")).isEqualTo("robot_java_bet1_a");
    }

    @Test
    void battle_edge_子命令带连字符_slow可以只写开关也可以带取值() throws Exception {
        RobotOptions bare = RobotOptions.parse(List.of("--slow", "battle-edge"), ENV, NOW);
        assertThat(bare.scenario()).as("开关后面的子命令不被吃掉").isEqualTo(RobotOptions.Scenario.BATTLE_EDGE);
        assertThat(bare.slow()).isTrue();
        assertThat(RobotOptions.parse(List.of("battle-edge", "--slow"), ENV, NOW).slow()).isTrue();
        assertThat(RobotOptions.parse(List.of("battle-edge", "--slow", "false"), ENV, NOW).slow()).isFalse();
        assertThat(RobotOptions.parse(List.of("battle-edge", "--slow=true"), ENV, NOW).slow()).isTrue();
        assertThat(RobotOptions.parse(List.of("battle-edge"), Map.of(RobotOptions.PASSWORD_ENV, "p", "GAME_ROBOT_SLOW", "true"), NOW).slow())
                .isTrue();
        assertThatThrownBy(() -> RobotOptions.parse(List.of("battle-edge", "--slow=yes"), ENV, NOW)).hasMessageContaining("--slow");
    }

    @Test
    void battle_expect_dev与管理端口地址() throws Exception {
        RobotOptions o = RobotOptions.parse(List.of("battle", "--expect-dev", "deny", "--battle-admin-url", "http://10.0.0.5:28112/"), ENV, NOW);
        assertThat(o.expectDevAllowed()).isFalse();
        assertThat(o.battleAdminUrl()).isEqualTo("http://10.0.0.5:28112");
        assertThatThrownBy(() -> RobotOptions.parse(List.of("battle", "--expect-dev", "maybe"), ENV, NOW)).hasMessageContaining("--expect-dev");
        assertThatThrownBy(() -> RobotOptions.parse(List.of("battle", "--battle-admin-url", "127.0.0.1:18112"), ENV, NOW))
                .hasMessageContaining("--battle-admin-url");
        assertThat(RobotOptions.usage()).contains("battle-edge", "GAME_ROBOT_BATTLE_ADMIN_URL", "--slow");
        assertThat(o.toString()).contains("battleAdminUrl=http://10.0.0.5:28112").doesNotContain("dev-secret");
    }

    @Test
    void battle_settle_scene指标地址可以是逗号分隔的两个节点_原样带给场景_帮助写明双scene切片的用法() throws Exception {
        RobotOptions single = RobotOptions.parse(List.of("battle-settle", "--run-tag", "t1"), ENV, NOW);
        assertThat(single.scenario()).isEqualTo(RobotOptions.Scenario.BATTLE_SETTLE);
        assertThat(single.sceneMetricsUrl()).isEqualTo("http://127.0.0.1:18104");

        RobotOptions two = RobotOptions.parse(List.of("battle-settle", "--scene-metrics-url", "http://127.0.0.1:18104,http://127.0.0.1:18114/"),
                ENV, NOW);
        assertThat(two.sceneMetricsUrl()).as("拆分在场景里做（BattleSettleChecks.metricsUrls），这里只去掉结尾斜杠")
                .isEqualTo("http://127.0.0.1:18104,http://127.0.0.1:18114");
        assertThat(RobotOptions.usage()).contains("GAME_SCENE_NODES=2", "逗号分隔", "in_battle", "3023");
    }

    @Test
    void 同一个选项给两次取最后一次_命令行盖过环境变量_编排脚本加的scene指标地址靠这两条让位给调用者() throws Exception {
        // tools/local/battle-crash-window.sh 在第二个 scene 节点活着时自己加一个 --scene-metrics-url，排在调用者（「--」之后）的参数之前
        RobotOptions twice = RobotOptions.parse(List.of("battle-settle", "--scene-metrics-url", "http://127.0.0.1:18104,http://127.0.0.1:18114",
                "--run-tag", "t1", "--scene-metrics-url=http://10.0.0.9:18104"), ENV, NOW);
        assertThat(twice.sceneMetricsUrl()).as("调用者后给的算数").isEqualTo("http://10.0.0.9:18104");

        // 调用者用环境变量指定时，命令行上再给就会盖掉它——所以脚本在 GAME_ROBOT_SCENE_METRICS_URL 已设时不加自己的
        Map<String, String> env = Map.of(RobotOptions.PASSWORD_ENV, "p", "GAME_ROBOT_SCENE_METRICS_URL", "http://env:2");
        assertThat(RobotOptions.parse(List.of("battle-settle"), env, NOW).sceneMetricsUrl()).isEqualTo("http://env:2");
        assertThat(RobotOptions.parse(List.of("battle-settle", "--scene-metrics-url", "http://arg:1"), env, NOW).sceneMetricsUrl())
                .isEqualTo("http://arg:1");
    }

    @Test
    void 不带子命令的help也打印故障变体的判定版本标记_纯ASCII_编排脚本按它拒绝旧包() {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        java.io.PrintStream sink = new java.io.PrintStream(out, true, java.nio.charset.StandardCharsets.UTF_8);

        // 脚本的前置检查就是这样调的：java -jar game-robot.jar --help（没有子命令、没有口令环境变量）
        assertThat(RobotMain.run(List.of("--help"), Map.of(), sink, sink)).isEqualTo(RobotMain.EXIT_PASS);

        String marker = com.game.robot.scenario.BattleCrashScenario.revisionMarker();
        assertThat(marker).matches("\\[crash-window-rev=[1-9][0-9]*]");
        assertThat(out.toString(java.nio.charset.StandardCharsets.UTF_8)).contains("--crash-window").containsOnlyOnce(marker);
        // 标准输出不是 UTF-8 时（Windows 上不加 -Dstdout.encoding）中文会变样；最坏情形按 US-ASCII 输出，中文全成了「?」，这两个标记原样还在
        java.io.ByteArrayOutputStream ascii = new java.io.ByteArrayOutputStream();
        java.io.PrintStream asciiSink = new java.io.PrintStream(ascii, true, java.nio.charset.StandardCharsets.US_ASCII);
        RobotMain.run(List.of("--help"), Map.of(), asciiSink, asciiSink);
        String garbled = ascii.toString(java.nio.charset.StandardCharsets.US_ASCII);
        assertThat(garbled).doesNotContain("故障变体").contains("--crash-window", marker);
    }

    @Test
    void 匹配类三个子命令_缺省的match管理端口18113_命令行盖过环境变量_地址要带协议() throws Exception {
        RobotOptions smoke = RobotOptions.parse(List.of("battle-smoke", "--run-tag", "t1"), ENV, NOW);
        assertThat(smoke.scenario()).isEqualTo(RobotOptions.Scenario.BATTLE_SMOKE);
        assertThat(smoke.matchAdminUrl()).isEqualTo("http://127.0.0.1:18113");
        assertThat(smoke.battleAdminUrl()).as("game-battle 的管理端口是另一个").isEqualTo("http://127.0.0.1:18112");
        assertThat(RobotOptions.parse(List.of("match-activity"), ENV, NOW).scenario()).isEqualTo(RobotOptions.Scenario.MATCH_ACTIVITY);
        assertThat(RobotOptions.parse(List.of("match-5v5"), ENV, NOW).scenario()).isEqualTo(RobotOptions.Scenario.MATCH_5V5);

        assertThat(RobotOptions.parse(List.of("match-activity", "--match-admin-url", "http://10.0.0.5:28113/"), ENV, NOW).matchAdminUrl())
                .as("去掉结尾斜杠").isEqualTo("http://10.0.0.5:28113");
        Map<String, String> env = Map.of(RobotOptions.PASSWORD_ENV, "p", "GAME_ROBOT_MATCH_ADMIN_URL", "http://env:1");
        assertThat(RobotOptions.parse(List.of("battle-smoke"), env, NOW).matchAdminUrl()).isEqualTo("http://env:1");
        assertThat(RobotOptions.parse(List.of("battle-smoke", "--match-admin-url=http://arg:2"), env, NOW).matchAdminUrl()).isEqualTo("http://arg:2");
        assertThatThrownBy(() -> RobotOptions.parse(List.of("match-5v5", "--match-admin-url", "127.0.0.1:18113"), ENV, NOW))
                .isInstanceOf(UsageException.class).hasMessageContaining("--match-admin-url");
        assertThat(smoke.toString()).contains("matchAdminUrl=http://127.0.0.1:18113").doesNotContain("dev-secret");

        assertThat(RobotOptions.usage()).contains("--match-admin-url <值>", "GAME_ROBOT_MATCH_ADMIN_URL", "http://127.0.0.1:18113",
                "  battle-smoke ", "  match-activity ", "  match-5v5 ", "BATTLE_SMOKE_OK", "BATTLE_SMOKE_FAIL step=", "MATCH_ACTIVITY_OK", "MATCH_5V5_OK");
    }

    @Test
    void battle_cross_zone_另一个区缺省2_命令行盖过环境变量_与zone相同是参数错误_别的子命令不受这条约束() throws Exception {
        RobotOptions o = RobotOptions.parse(List.of("battle-cross-zone", "--run-tag", "t1"), ENV, NOW);
        assertThat(o.scenario()).isEqualTo(RobotOptions.Scenario.BATTLE_CROSS_ZONE);
        assertThat(o.zoneId()).isEqualTo(1);
        assertThat(o.visitZoneId()).isEqualTo(2);
        assertThat(o.matchAdminUrl()).as("评分经 game-match 的管理端口查").isEqualTo("http://127.0.0.1:18113");
        assertThat(com.game.robot.scenario.BattleCrossZoneScenario.accountName(o.accountPrefix(), o.runTag(), "a")).isEqualTo("robot_java_xzt1_a");
        assertThat(o.toString()).contains("zone=1, visitZone=2,").doesNotContain("dev-secret");

        // 哪个区当 A 都行；两种写法都认
        RobotOptions swapped = RobotOptions.parse(List.of("battle-cross-zone", "--zone", "2", "--visit-zone=1"), ENV, NOW);
        assertThat(swapped.zoneId()).isEqualTo(2);
        assertThat(swapped.visitZoneId()).isEqualTo(1);
        Map<String, String> env = Map.of(RobotOptions.PASSWORD_ENV, "p", "GAME_ROBOT_VISIT_ZONE", "3");
        assertThat(RobotOptions.parse(List.of("battle-cross-zone"), env, NOW).visitZoneId()).isEqualTo(3);
        assertThat(RobotOptions.parse(List.of("battle-cross-zone", "--visit-zone", "4"), env, NOW).visitZoneId()).isEqualTo(4);

        // 两个区相同：不是跨区，参数错误（基线 robot 的配置校验同样拒绝 zone_a == zone_b）
        assertThatThrownBy(() -> RobotOptions.parse(List.of("battle-cross-zone", "--visit-zone", "1"), ENV, NOW))
                .isInstanceOf(UsageException.class).hasMessageContaining("--visit-zone 与 --zone 都是 1");
        assertThatThrownBy(() -> RobotOptions.parse(List.of("battle-cross-zone", "--zone", "2"), ENV, NOW))
                .as("--zone 2 配缺省的 --visit-zone 2").isInstanceOf(UsageException.class).hasMessageContaining("都是 2");
        assertThatThrownBy(() -> RobotOptions.parse(List.of("battle-cross-zone", "--visit-zone", "0"), ENV, NOW)).hasMessageContaining("--visit-zone");
        assertThatThrownBy(() -> RobotOptions.parse(List.of("battle-cross-zone", "--visit-zone", "two"), ENV, NOW)).hasMessageContaining("不是整数");

        // 别的子命令不看 --visit-zone：在二区上跑单区场景是正常用法
        assertThat(RobotOptions.parse(List.of("smoke", "--zone", "2"), ENV, NOW).zoneId()).isEqualTo(2);
        assertThat(RobotOptions.parse(List.of("battle-smoke", "--zone", "2"), ENV, NOW).visitZoneId()).isEqualTo(2);
        assertThat(RobotOptions.parse(List.of("smoke", "--zone", "3", "--visit-zone", "3"), ENV, NOW).zoneId()).isEqualTo(3);

        assertThat(RobotOptions.usage()).contains("--visit-zone <值>", "GAME_ROBOT_VISIT_ZONE", "  battle-cross-zone ", "GAME_ZONES=2", "CROSS_ZONE_MATCH_OK",
                "CROSS_ZONE_MATCH_FAIL step=", "step=preflight");
    }

    @Test
    void battle_smoke的帮助写明观战段_结果行的新字段_不再提6_4的临时应答() {
        String usage = RobotOptions.usage();
        String line = usage.lines().filter(l -> l.startsWith("  battle-smoke ")).findFirst().orElseThrow();
        assertThat(line).contains("观战段", "163(0)", "16014", "16015", "16018", "166 REMOVED", "165", "spectate_battle_id=", "b_spectate_turns=",
                "b_direct_spectate_turns=", "removed_ok=1", "s12_ready_residue=0|1", "step=s<n>-budget", "step=s<n>-x-ended-early");
        assertThat(line).doesNotContain("1006").doesNotContain("空列表");
    }

    @Test
    void 匹配类子命令的账号都放得进64个字符_十个5V5账号按最长的那个算() {
        // 前缀 + 标签（bm / xz / ma / m5）+ 16 位 run-tag + _ + 一位后缀
        String prefix = "p".repeat(64 - 2 - 16 - 2);
        String tag = "t".repeat(16);
        for (String sub : List.of("battle-smoke", "battle-cross-zone", "match-activity", "match-5v5")) {
            assertThat(catchUsage(List.of(sub, "--prefix", prefix, "--run-tag", tag))).as(sub + " 恰好 64 个字符").isNull();
            assertThat(catchUsage(List.of(sub, "--prefix", prefix + "p", "--run-tag", tag))).as(sub + " 65 个字符").contains("超过 64");
        }
    }

    private static String catchUsage(List<String> args) {
        try {
            RobotOptions.parse(args, ENV, NOW);
            return null;
        } catch (UsageException e) {
            return e.getMessage();
        }
    }

    @Test
    void 每个子命令都在帮助的用法行与说明行里_未知子命令的提示列全_缺少子命令的提示点到匹配类() {
        java.util.Set<String> all = new java.util.TreeSet<>();
        for (RobotOptions.Scenario scenario : RobotOptions.Scenario.values()) {
            all.add(scenario.name().toLowerCase(java.util.Locale.ROOT).replace('_', '-'));
        }
        String usage = RobotOptions.usage();

        // 用法行：<a|b|c>
        String first = usage.lines().findFirst().orElseThrow();
        assertThat(first).startsWith("用法：").contains("<").contains(">");
        List<String> inUsageLine = List.of(first.substring(first.indexOf('<') + 1, first.indexOf('>')).split("\\|"));
        assertThat(inUsageLine).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(all);

        // 说明行：「  名字 说明」，friend / chat 两个共用一行
        java.util.regex.Pattern head = java.util.regex.Pattern.compile("^  ([a-z][a-z0-9-]*(?: / [a-z][a-z0-9-]*)*)\\s");
        List<String> described = new java.util.ArrayList<>();
        usage.lines().forEach(line -> {
            java.util.regex.Matcher m = head.matcher(line);
            if (m.find()) {
                described.addAll(List.of(m.group(1).split(" / ")));
            }
        });
        assertThat(described).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(all);

        // 未知子命令的提示把全部子命令列出来
        String unknown = catchUsage(List.of("fly"));
        assertThat(unknown).startsWith("未知子命令：fly（只有 ").endsWith("）");
        List<String> listed = List.of(unknown.substring(unknown.indexOf("（只有 ") + 4, unknown.length() - 1).split(" / "));
        assertThat(listed).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(all);

        // 缺少子命令的提示只举几个例子（含批次 6.4 新加的），其余指向 --help
        String missing = catchUsage(List.of());
        assertThat(missing).startsWith("缺少子命令").contains("battle-smoke", "match-activity", "--help");
        for (String example : missing.substring(missing.indexOf('（') + 1, missing.indexOf(" / …")).split(" / ")) {
            assertThat(all).as("「缺少子命令」里举的例子 %s 是真有的子命令", example).contains(example);
        }
    }

    @Test
    void 帮助() {
        assertThatThrownBy(() -> RobotOptions.parse(List.of("--help"), Map.of(), NOW))
                .isInstanceOfSatisfying(UsageException.class, e -> assertThat(e.isHelp()).isTrue());
        assertThat(RobotOptions.usage()).contains("smoke", "movement", "GAME_ROBOT_GATEWAY", RobotOptions.PASSWORD_ENV);
    }

    @Test
    void 参数错误退出码为2_帮助为0() {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        java.io.PrintStream sink = new java.io.PrintStream(out, true, java.nio.charset.StandardCharsets.UTF_8);
        assertThat(RobotMain.run(List.of("smoke"), Map.of(), sink, sink)).isEqualTo(RobotMain.EXIT_USAGE);
        assertThat(RobotMain.run(List.of("--help"), Map.of(), sink, sink)).isEqualTo(RobotMain.EXIT_PASS);
    }

    // ---------------------------------------------------------------- 批次 5.4：travel 三个子命令与 --cross-zone

    @Test
    void travel三个子命令_连字符写法_访客区缺省2_账号带tv标签() throws Exception {
        RobotOptions travel = RobotOptions.parse(List.of("travel", "--run-tag", "t1"), ENV, NOW);
        assertThat(travel.scenario()).isEqualTo(RobotOptions.Scenario.TRAVEL);
        assertThat(travel.zoneId()).isEqualTo(1);
        assertThat(travel.visitZoneId()).isEqualTo(2);
        assertThat(RobotOptions.parse(List.of("travel-abandon"), ENV, NOW).scenario()).isEqualTo(RobotOptions.Scenario.TRAVEL_ABANDON);
        assertThat(RobotOptions.parse(List.of("travel-long"), ENV, NOW).scenario()).isEqualTo(RobotOptions.Scenario.TRAVEL_LONG);
        assertThat(com.game.robot.scenario.TravelScenario.accountName(travel.accountPrefix(), travel.runTag(), "a")).isEqualTo("robot_java_tvt1_a");

        // 反向：从区 2 出发去区 1
        RobotOptions reverse = RobotOptions.parse(List.of("travel", "--zone", "2", "--visit-zone=1"), ENV, NOW);
        assertThat(reverse.zoneId()).isEqualTo(2);
        assertThat(reverse.visitZoneId()).isEqualTo(1);

        assertThat(RobotOptions.subcommand(RobotOptions.Scenario.TRAVEL_ABANDON)).isEqualTo("travel-abandon");
        assertThat(RobotOptions.isTravel(RobotOptions.Scenario.TRAVEL_LONG)).isTrue();
        assertThat(RobotOptions.isTravel(RobotOptions.Scenario.BATTLE_CROSS_ZONE)).isFalse();
    }

    @Test
    void travel三个子命令_访客区与出发区相同是参数错误_文案点名子命令() {
        for (String sub : List.of("travel", "travel-abandon", "travel-long")) {
            assertThat(catchUsage(List.of(sub, "--visit-zone", "1"))).as(sub).isEqualTo(sub + " 要两个不同的区：--visit-zone 与 --zone 都是 1");
            assertThat(catchUsage(List.of(sub, "--zone", "2"))).as(sub + " --zone 2 配缺省的 --visit-zone 2").contains("都是 2");
            assertThat(catchUsage(List.of(sub, "--zone", "2", "--visit-zone", "1"))).as(sub + " 反向").isNull();
        }
    }

    @Test
    void travel的账号放得进64个字符_三个子命令按同一个长度算() {
        // 前缀 + tv + 16 位 run-tag + _ + 一位后缀
        String prefix = "p".repeat(64 - 2 - 16 - 2);
        String tag = "t".repeat(16);
        for (String sub : List.of("travel", "travel-abandon", "travel-long")) {
            assertThat(catchUsage(List.of(sub, "--prefix", prefix, "--run-tag", tag))).as(sub + " 恰好 64 个字符").isNull();
            assertThat(catchUsage(List.of(sub, "--prefix", prefix + "p", "--run-tag", tag))).as(sub + " 65 个字符").contains("超过 64");
        }
    }

    @Test
    void cross_zone_缺省auto_三个取值_命令行盖过环境变量_其他取值报错() throws Exception {
        assertThat(RobotOptions.parse(List.of("team"), ENV, NOW).crossZone()).isEqualTo(com.game.robot.scenario.CrossZoneGate.Mode.AUTO);
        assertThat(RobotOptions.parse(List.of("guild", "--cross-zone", "require"), ENV, NOW).crossZone())
                .isEqualTo(com.game.robot.scenario.CrossZoneGate.Mode.REQUIRE);
        assertThat(RobotOptions.parse(List.of("trade", "--cross-zone=skip"), ENV, NOW).crossZone())
                .isEqualTo(com.game.robot.scenario.CrossZoneGate.Mode.SKIP);
        Map<String, String> env = Map.of(RobotOptions.PASSWORD_ENV, "p", "GAME_ROBOT_CROSS_ZONE", "skip");
        assertThat(RobotOptions.parse(List.of("team"), env, NOW).crossZone()).isEqualTo(com.game.robot.scenario.CrossZoneGate.Mode.SKIP);
        assertThat(RobotOptions.parse(List.of("team", "--cross-zone", "require"), env, NOW).crossZone())
                .isEqualTo(com.game.robot.scenario.CrossZoneGate.Mode.REQUIRE);

        assertThat(catchUsage(List.of("team", "--cross-zone", "always"))).isEqualTo("--cross-zone 只能是 auto / require / skip：always");
        assertThat(catchUsage(List.of("team", "--cross-zone", "REQUIRE"))).as("只认小写").contains("--cross-zone 只能是");
        assertThat(RobotOptions.parse(List.of("team", "--cross-zone", "require"), ENV, NOW).toString())
                .contains("visitZone=2, crossZone=require, teamCrossZone=deny, prefix=").doesNotContain("dev-secret");
    }

    @Test
    void cross_zone_require而两个区相同_已接跨区场景都是参数错误_auto与skip照常() {
        for (String sub : List.of("team", "guild", "reconnect", "trade")) {
            assertThat(catchUsage(List.of(sub, "--cross-zone", "require", "--zone", "2"))).as(sub)
                    .isEqualTo(sub + " --cross-zone require 要两个不同的区：--visit-zone 与 --zone 都是 2");
            assertThat(catchUsage(List.of(sub, "--cross-zone", "require", "--zone", "2", "--visit-zone", "1"))).as(sub + " 两个区不同").isNull();
            // 在二区上跑单区场景是正常用法：auto 下跳过跨区步骤，不是参数错误
            assertThat(catchUsage(List.of(sub, "--zone", "2"))).as(sub + " auto").isNull();
            assertThat(catchUsage(List.of(sub, "--zone", "2", "--cross-zone", "skip"))).as(sub + " skip").isNull();
        }
        assertThat(catchUsage(List.of("smoke", "--zone", "2", "--cross-zone", "require"))).as("没有跨区步骤的子命令不看它").isNull();
        assertThat(catchUsage(List.of("guild-economy", "--zone", "2", "--cross-zone", "require"))).isNull();
    }

    @Test
    void trade跨区require接入真实流程_命令行和环境同一合同() throws Exception {
        assertThat(catchUsage(List.of("trade", "--cross-zone", "require"))).isNull();
        assertThat(catchUsage(List.of("trade", "--cross-zone", "require", "--zone", "2", "--visit-zone", "1"))).isNull();
        Map<String, String> env = Map.of(RobotOptions.PASSWORD_ENV, "p", "GAME_ROBOT_CROSS_ZONE", "require");
        RobotOptions options = RobotOptions.parse(List.of("trade"), env, NOW);
        assertThat(options.crossZone()).isEqualTo(CrossZoneGate.Mode.REQUIRE);
        assertThat(RobotOptions.hasCrossZoneSteps(RobotOptions.Scenario.TRADE)).isTrue();
        assertThat(RobotOptions.usage().lines().filter(l -> l.startsWith("  trade ")).findFirst().orElseThrow())
                .contains("D 经 --visit-zone", "require 跑不了即失败", "TRADE_SMOKE_OK", "cross_zone");
    }

    @Test
    void 帮助写明travel的前置与结果行_三态开关_访客区的用途() {
        String usage = RobotOptions.usage();

        String travel = usage.lines().filter(l -> l.startsWith("  travel ")).findFirst().orElseThrow();
        assertThat(travel).contains("GAME_ZONES=2", "step=preflight", "3024", "3007", "3026", "3027", "13000", "2011", "--dwell-ms", "--travel-scene-config",
                "严格重登", "绝不建角", "TRAVEL_SMOKE_OK", "TRAVEL_SMOKE_FAIL step=", "move_ack", "ticket_binding", "hops=", "reconnect_gate=", "GO-5",
                "token not for this zone");
        assertThat(usage.lines().filter(l -> l.startsWith("  travel-abandon ")).findFirst().orElseThrow())
                .contains("不跟随", "TRAVEL_ABANDON_OK", "TRAVEL_ABANDON_FAIL step=");
        assertThat(usage.lines().filter(l -> l.startsWith("  travel-long ")).findFirst().orElseThrow())
                .contains("31 s", "TRAVEL_LONG_OK", "TRAVEL_LONG_FAIL step=");

        assertThat(usage).contains("--cross-zone <值>", "GAME_ROBOT_CROSS_ZONE", "auto（", "require（", "skip（", "缺省 auto");
        String visit = usage.lines().filter(l -> l.startsWith("  --visit-zone ")).findFirst().orElseThrow();
        assertThat(visit).contains("battle-cross-zone", "travel / travel-abandon / travel-long", "--cross-zone");
        for (String sub : List.of("team", "guild", "trade", "reconnect")) {
            String line = usage.lines().filter(l -> l.startsWith("  " + sub + " ")).findFirst().orElseThrow();
            assertThat(line).as(sub + " 的说明不再说「单 zone 时跳过」").contains("--cross-zone", "--visit-zone").doesNotContain("单 zone 时跳过");
        }
    }

    @Test
    void team_cross_zone_缺省deny_allow走X2_命令行盖过环境变量_其他取值报错_帮助写明两支() throws Exception {
        assertThat(RobotOptions.parse(List.of("team"), ENV, NOW).teamCrossZoneAllowed()).isFalse();
        assertThat(RobotOptions.parse(List.of("team", "--team-cross-zone", "allow"), ENV, NOW).teamCrossZoneAllowed()).isTrue();
        Map<String, String> env = Map.of(RobotOptions.PASSWORD_ENV, "p", "GAME_ROBOT_TEAM_CROSS_ZONE", "allow");
        assertThat(RobotOptions.parse(List.of("team"), env, NOW).teamCrossZoneAllowed()).isTrue();
        assertThat(RobotOptions.parse(List.of("team", "--team-cross-zone=deny"), env, NOW).teamCrossZoneAllowed()).isFalse();
        assertThat(RobotOptions.parse(List.of("team", "--team-cross-zone", "allow"), ENV, NOW).toString()).contains("teamCrossZone=allow");

        assertThat(catchUsage(List.of("team", "--team-cross-zone", "yes"))).isEqualTo("--team-cross-zone 只能是 allow / deny：yes");

        String option = RobotOptions.usage().lines().filter(l -> l.startsWith("  --team-cross-zone ")).findFirst().orElseThrow();
        assertThat(option).contains("GAME_ROBOT_TEAM_CROSS_ZONE", "game.team.allow-cross-zone", "4020", "X1", "X2", "缺省 deny");
        String team = RobotOptions.usage().lines().filter(l -> l.startsWith("  team ")).findFirst().orElseThrow();
        assertThat(team).contains("--team-cross-zone", "X1", "X2", "cross_zone=");
    }
}
