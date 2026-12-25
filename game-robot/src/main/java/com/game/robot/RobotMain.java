package com.game.robot;

import com.game.contract.MessageIdRegistry;
import com.game.robot.client.AdminClient;
import com.game.robot.client.BattleAdminClient;
import com.game.robot.client.GatewayHttp;
import com.game.robot.client.LoginHttpClient;
import com.game.robot.client.MatchAdminClient;
import com.game.robot.client.MessageIds;
import com.game.robot.client.RedirectTarget;
import com.game.robot.client.RobotClient;
import com.game.robot.client.SceneAdminClient;
import com.game.robot.client.TradeAdminClient;
import com.game.robot.flow.PlayerFlow;
import com.game.robot.scenario.AttributeScenario;
import com.game.robot.scenario.AuditScenario;
import com.game.robot.scenario.BagScenario;
import com.game.robot.scenario.BattleCrashScenario;
import com.game.robot.scenario.BattleCrossZoneScenario;
import com.game.robot.scenario.BattleEdgeScenario;
import com.game.robot.scenario.BattleScenario;
import com.game.robot.scenario.BattleSettleScenario;
import com.game.robot.scenario.BattleSmokeScenario;
import com.game.robot.scenario.ChatScenario;
import com.game.robot.scenario.ChannelScenario;
import com.game.robot.scenario.CheckReport;
import com.game.robot.scenario.CraftProxyScenario;
import com.game.robot.scenario.CrossNodeScenario;
import com.game.robot.scenario.CrossZoneGate;
import com.game.robot.scenario.CurrencyScenario;
import com.game.robot.scenario.DrainScenario;
import com.game.robot.scenario.DungeonScenario;
import com.game.robot.scenario.EvacuationScenario;
import com.game.robot.scenario.FeaturesScenario;
import com.game.robot.scenario.FriendScenario;
import com.game.robot.scenario.GuardScenario;
import com.game.robot.scenario.GuildEconomyScenario;
import com.game.robot.scenario.GuildScenario;
import com.game.robot.scenario.KillSwitchScenario;
import com.game.robot.scenario.Match5v5Scenario;
import com.game.robot.scenario.MatchActivityScenario;
import com.game.robot.scenario.MirrorScenario;
import com.game.robot.scenario.MovementScenario;
import com.game.robot.scenario.OrderingScenario;
import com.game.robot.scenario.PetScenario;
import com.game.robot.scenario.PveTeamSizeScenario;
import com.game.robot.scenario.QueueScenario;
import com.game.robot.scenario.RateLimitScenario;
import com.game.robot.scenario.ReconnectScenario;
import com.game.robot.scenario.RollbackScenario;
import com.game.robot.scenario.SkillScenario;
import com.game.robot.scenario.SmokeScenario;
import com.game.robot.scenario.TeamScenario;
import com.game.robot.scenario.TokenScenario;
import com.game.robot.scenario.TournamentBracketScenario;
import com.game.robot.scenario.TournamentRegistrationScenario;
import com.game.robot.scenario.TournamentScenario;
import com.game.robot.scenario.TournamentSeasonScenario;
import com.game.robot.scenario.TradeScenario;
import com.game.robot.scenario.TravelScenario;
import com.game.robot.scenario.ZonesScenario;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * 端到端探针入口：{@code java -jar game-robot.jar <smoke|movement|currency|attribute|audit> [选项]}。
 * 打印中文汇总；退出码 0 = 全部检查通过，1 = 有检查失败或流程中断，2 = 参数错误。
 * 探针只是客户端：不启动、不停止任何服务端进程。
 */
public final class RobotMain {

    static final int EXIT_PASS = 0;
    static final int EXIT_FAIL = 1;
    static final int EXIT_USAGE = 2;

    private RobotMain() {
    }

    public static void main(String[] args) {
        System.exit(run(List.of(args), System.getenv(), System.out, System.err));
    }

    static int run(List<String> args, Map<String, String> env, PrintStream out, PrintStream err) {
        RobotOptions options;
        // battle-settle 的故障变体选项（疏散类子命令只用其中的状态文件）：与主选项一起先解析，写错了在建任何连接之前就按参数错误退出
        CrashWindowOptions crash;
        // travel 三个子命令的附加选项（停留、去程地图）：同样先解析，写错了按参数错误退出
        TravelOptions travel;
        try {
            options = RobotOptions.parse(args, env, System.currentTimeMillis());
            crash = options.scenario() == RobotOptions.Scenario.BATTLE_SETTLE || RobotOptions.isEvacuation(options.scenario())
                    ? CrashWindowOptions.parse(args, env) : null;
            travel = RobotOptions.isTravel(options.scenario()) ? TravelOptions.parse(args, env) : null;
        } catch (UsageException e) {
            if (e.isHelp()) {
                out.print(RobotOptions.usage());
                return EXIT_PASS;
            }
            err.println("参数错误：" + e.getMessage());
            err.print(RobotOptions.usage());
            return EXIT_USAGE;
        }

        try {
            MessageIdRegistry registry = MessageIdRegistry.loadFromClasspath();
            MessageIds ids = MessageIds.resolve(registry);
            // 124 RedirectToGate 不在 MessageIds 里（批次 5.4）：登录流程靠它认出「进游戏之后来的是 124 不是 79」
            int redirectToGateId = RedirectTarget.messageId(registry);
            try (RobotClient client = clientFor(options, options.zoneId(), ids, redirectToGateId)) {
                PlayerFlow flow = flowFor(client, options);
                String target = "gateway=" + options.gatewayUrl() + " zone=" + options.zoneId();
                CheckReport report;
                String title;
                // 给外层脚本按子串消费的一行结论（XXX_OK … / XXX_FAIL step=… reason=…）：只有匹配类场景（批次 6.4、6.5）、team、travel（批次 5.4）
                // 与 ordering-smoke、craft-proxy-smoke、三个 tournament-*-smoke 有
                String resultLine = null;
                if (options.scenario() == RobotOptions.Scenario.SMOKE) {
                    title = "game-robot smoke：" + options.count() + " 个账号（前缀 " + options.accountPrefix() + "），" + target;
                    out.println("== " + title + " 开始 ==");
                    report = new SmokeScenario(flow, options.accountPrefix(), options.count()).run(out);
                } else if (options.scenario() == RobotOptions.Scenario.AUDIT) {
                    AuditScenario scenario = new AuditScenario(flow, registry, options.accountPrefix(), options.runTag(),
                            options.requestTimeout(), options.dataUrl(), options.sceneMetricsUrl(),
                            AuditScenario.resolveAdminToken(env.get("GAME_ADMIN_TOKEN")));
                    title = "game-robot audit：" + scenario.account() + "，" + target + " data=" + options.dataUrl();
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                } else if (options.scenario() == RobotOptions.Scenario.ROLLBACK) {
                    RollbackScenario scenario = new RollbackScenario(flow, registry, ids.sendTip(), options.accountPrefix(),
                            options.runTag(), options.requestTimeout(), options.dataUrl(),
                            AdminClient.resolveToken(env.get("GAME_ADMIN_TOKEN")), options.zoneId(),
                            new GatewayHttp(options.gatewayUrl(), options.requestTimeout()), options.slow());
                    title = "game-robot rollback：" + scenario.account() + "，" + target + " data=" + options.dataUrl();
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                } else if (options.scenario() == RobotOptions.Scenario.GUARD) {
                    GuardScenario scenario = new GuardScenario(flow, registry, options.accountPrefix(), options.runTag(),
                            options.requestTimeout(), new AdminClient(options.dataUrl(),
                            AdminClient.resolveToken(env.get("GAME_ADMIN_TOKEN")), options.requestTimeout()),
                            options.sceneMetricsUrl());
                    title = "game-robot guard：" + scenario.account() + "，" + target + " data=" + options.dataUrl();
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                } else if (options.scenario() == RobotOptions.Scenario.TOKEN) {
                    TokenScenario scenario = new TokenScenario(client,
                            new LoginHttpClient(options.gatewayUrl(), options.connectTimeout()), registry,
                            options.zoneId(), options.password(), options.accountPrefix(), options.runTag(),
                            options.requestTimeout());
                    title = "game-robot token：" + scenario.account() + "，" + target;
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                } else if (options.scenario() == RobotOptions.Scenario.QUEUE) {
                    QueueScenario scenario = new QueueScenario(client, new AdminClient(options.dataUrl(),
                            AdminClient.resolveToken(env.get("GAME_ADMIN_TOKEN")), options.requestTimeout()),
                            new GatewayHttp(options.gatewayUrl(), options.requestTimeout()), options.zoneId());
                    title = "game-robot queue：区 " + options.zoneId() + "，" + target + " data=" + options.dataUrl();
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                } else if (options.scenario() == RobotOptions.Scenario.KILLSWITCH) {
                    KillSwitchScenario scenario = new KillSwitchScenario(flow, new AdminClient(options.dataUrl(),
                            AdminClient.resolveToken(env.get("GAME_ADMIN_TOKEN")), options.requestTimeout()), registry,
                            options.accountPrefix(), options.runTag());
                    title = "game-robot killswitch：" + scenario.account() + "，" + target + " data=" + options.dataUrl();
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                } else if (options.scenario() == RobotOptions.Scenario.CHAT) {
                    ChatScenario scenario = new ChatScenario(flow, registry, options.accountPrefix(), options.runTag(),
                            options.requestTimeout());
                    title = "game-robot chat：" + scenario.accountA() + " 等，" + target;
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                } else if (options.scenario() == RobotOptions.Scenario.TEAM) {
                    // 跨区步骤（X1 / X2）的 C 经 --visit-zone 登录：另起一个那个区的客户端（不跑跨区步骤时它不建任何连接）
                    try (RobotClient visitClient = clientFor(options, options.visitZoneId(), ids, redirectToGateId)) {
                        TeamScenario scenario = new TeamScenario(client, flow, visitFor(options, visitClient), options.teamCrossZoneAllowed(),
                                registry, Path.of(options.tableDir()), options.accountPrefix(), options.runTag(), options.zoneId(),
                                options.requestTimeout());
                        title = "game-robot team：" + scenario.accountA() + " 等，" + target + " cross-zone=" + options.crossZone().wire()
                                + " visit-zone=" + options.visitZoneId() + " team-cross-zone=" + (options.teamCrossZoneAllowed() ? "allow" : "deny");
                        if (options.teamRegroupProbe()) scenario.withRegroupProbe(new SceneAdminClient(options.sceneAdminUrl(),
                                AdminClient.resolveToken(env.get("GAME_ADMIN_TOKEN")), options.requestTimeout()));
                        out.println("== " + title + " 开始 ==");
                        report = scenario.run();
                        resultLine = scenario.resultLine();
                    }
                } else if (options.scenario() == RobotOptions.Scenario.BATTLE_SMOKE) {
                    BattleSmokeScenario scenario = new BattleSmokeScenario(client, flow, registry, matchAdmin(options, env),
                            options.accountPrefix(), options.runTag(), options.requestTimeout());
                    title = "game-robot battle-smoke：" + scenario.accountA() + " 等，" + target + " match-admin=" + options.matchAdminUrl();
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                    resultLine = scenario.resultLine();
                } else if (options.scenario() == RobotOptions.Scenario.BATTLE_CROSS_ZONE) {
                    // A 用上面那个 --zone 的客户端；B、C 另起一个 --visit-zone 的（assign-gate 按区给 gate）
                    try (RobotClient visitClient = clientFor(options, options.visitZoneId(), ids, redirectToGateId)) {
                        PlayerFlow visitFlow = flowFor(visitClient, options);
                        BattleCrossZoneScenario scenario = new BattleCrossZoneScenario(client, flow, visitClient, visitFlow,
                                new GatewayHttp(options.gatewayUrl(), options.requestTimeout()), registry, matchAdmin(options, env),
                                options.accountPrefix(), options.runTag(), options.zoneId(), options.visitZoneId(), options.requestTimeout());
                        title = "game-robot battle-cross-zone：" + scenario.accountA() + " 等，" + target + " visit-zone=" + options.visitZoneId()
                                + " match-admin=" + options.matchAdminUrl();
                        out.println("== " + title + " 开始 ==");
                        report = scenario.run();
                        resultLine = scenario.resultLine();
                    }
                } else if (RobotOptions.isTravel(options.scenario())) {
                    // 出发区（也是新号的归属区）用上面那个 --zone 的客户端；访客区另起一个 --visit-zone 的。两个区各一套登录流程：
                    // 经哪个区的入口登录，就用哪个区的 flow
                    try (RobotClient visitClient = clientFor(options, options.visitZoneId(), ids, redirectToGateId)) {
                        // 跟随 124 之后等 79 按「一跳 60 s」算（zone-travel-spec §11.11；第二条腿服务端约 26 s），不用通用的 15 s
                        PlayerFlow homeFlow = travelFlowFor(client, options);
                        PlayerFlow visitFlow = travelFlowFor(visitClient, options);
                        TravelScenario scenario = new TravelScenario(client, homeFlow, visitClient, visitFlow,
                                new GatewayHttp(options.gatewayUrl(), options.requestTimeout()), registry, options, travel);
                        title = "game-robot " + RobotOptions.subcommand(options.scenario()) + "：" + scenario.accountA() + " 等，" + target
                                + " visit-zone=" + options.visitZoneId() + " dwell-ms=" + travel.dwell().toMillis()
                                + " travel-scene-config=" + travel.sceneConfigId();
                        out.println("== " + title + " 开始 ==");
                        report = scenario.run();
                        resultLine = scenario.resultLine();
                    }
                } else if (options.scenario() == RobotOptions.Scenario.MATCH_ACTIVITY) {
                    MatchActivityScenario scenario = new MatchActivityScenario(client, flow, registry, matchAdmin(options, env),
                            options.accountPrefix(), options.runTag(), options.requestTimeout());
                    title = "game-robot match-activity：" + scenario.accountA() + " 等，" + target + " match-admin=" + options.matchAdminUrl();
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                    resultLine = scenario.resultLine();
                } else if (options.scenario() == RobotOptions.Scenario.MATCH_5V5) {
                    Match5v5Scenario scenario = new Match5v5Scenario(client, flow, registry, matchAdmin(options, env),
                            options.accountPrefix(), options.runTag(), options.requestTimeout());
                    title = "game-robot match-5v5：" + scenario.firstAccount() + " 等 " + Match5v5Scenario.PLAYERS + " 个账号，" + target
                            + " match-admin=" + options.matchAdminUrl();
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                    resultLine = scenario.resultLine();
                } else if (options.scenario() == RobotOptions.Scenario.CHANNEL_SMOKE) {
                    ChannelScenario scenario = new ChannelScenario(flow, registry, options.accountPrefix(), options.runTag(),
                            options.zoneId(), options.requestTimeout(), options.observeTimeout());
                    title = "game-robot channel-smoke：" + scenario.account() + "，" + target;
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                    resultLine = scenario.resultLine();
                } else if (options.scenario() == RobotOptions.Scenario.PVE_TEAM_SIZE) {
                    PveTeamSizeScenario scenario = new PveTeamSizeScenario(client, flow, registry,
                            options.accountPrefix(), options.runTag(), options.requestTimeout());
                    title = "game-robot pve-team-size：" + scenario.firstAccount() + " 等，" + target;
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                    resultLine = scenario.resultLine();
                } else if (options.scenario() == RobotOptions.Scenario.ORDERING_SMOKE) {
                    OrderingScenario scenario = new OrderingScenario(client, flow, registry, options.password(), options.accountPrefix(),
                            options.runTag(), options.requestTimeout(), options.enterSceneTimeout());
                    title = "game-robot ordering-smoke：" + scenario.accountQueue() + " 等 6 个账号，" + target;
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                    resultLine = scenario.resultLine();
                } else if (options.scenario() == RobotOptions.Scenario.GUILD) {
                    // 跨区第 4 步的 C 经 --visit-zone 登录
                    try (RobotClient visitClient = clientFor(options, options.visitZoneId(), ids, redirectToGateId)) {
                        GuildScenario scenario = new GuildScenario(client, flow, visitFor(options, visitClient), registry, options.accountPrefix(),
                                options.runTag(), options.zoneId(), options.requestTimeout());
                        title = "game-robot guild：" + scenario.accountA() + " 等，" + target + " cross-zone=" + options.crossZone().wire()
                                + " visit-zone=" + options.visitZoneId();
                        out.println("== " + title + " 开始 ==");
                        report = scenario.run();
                    }
                } else if (options.scenario() == RobotOptions.Scenario.GUILD_ECONOMY) {
                    GuildEconomyScenario scenario = new GuildEconomyScenario(flow, registry, options.accountPrefix(),
                            options.runTag(), options.requestTimeout());
                    title = "game-robot guild-economy：" + scenario.accountA() + " 等，" + target;
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                } else if (options.scenario() == RobotOptions.Scenario.TRADE) {
                    try (RobotClient visitClient = clientFor(options, options.visitZoneId(), ids, redirectToGateId)) {
                        TradeScenario scenario = new TradeScenario(flow, visitFor(options, visitClient), registry,
                                new TradeAdminClient(options.tradeAdminUrl(), AdminClient.resolveToken(env.get("GAME_ADMIN_TOKEN")),
                                        options.requestTimeout()), options.accountPrefix(), options.runTag(), options.zoneId(),
                                options.tradeScope(), options.requestTimeout());
                        title = "game-robot trade：" + scenario.accountA() + " 等（期望范围 "
                                + TradeScenario.scopeName(options.tradeScope().getNumber()) + "），" + target
                                + " trade-admin=" + options.tradeAdminUrl() + " cross-zone=" + options.crossZone().wire()
                                + " visit-zone=" + options.visitZoneId();
                        out.println("== " + title + " 开始 ==");
                        report = scenario.run();
                        resultLine = scenario.resultLine();
                    }
                } else if (options.scenario() == RobotOptions.Scenario.FRIEND) {
                    FriendScenario scenario = new FriendScenario(flow, registry, options.accountPrefix(), options.runTag(),
                            options.requestTimeout());
                    title = "game-robot friend：" + scenario.accountA() + " 等，" + target;
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                } else if (options.scenario() == RobotOptions.Scenario.DRAIN) {
                    DrainScenario scenario = new DrainScenario(new AdminClient(options.dataUrl(),
                            AdminClient.resolveToken(env.get("GAME_ADMIN_TOKEN")), options.requestTimeout()),
                            new GatewayHttp(options.gatewayUrl(), options.requestTimeout()), options.zoneId());
                    title = "game-robot drain：区 " + options.zoneId() + "，" + target + " data=" + options.dataUrl();
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                } else if (options.scenario() == RobotOptions.Scenario.RATELIMIT) {
                    RateLimitScenario scenario = new RateLimitScenario(new GatewayHttp(options.gatewayUrl(),
                            options.requestTimeout()), options.zoneId(), options.accountPrefix(), options.runTag());
                    title = "game-robot ratelimit：" + scenario.account() + "，" + target;
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                } else if (options.scenario() == RobotOptions.Scenario.ZONES) {
                    ZonesScenario scenario = new ZonesScenario(new AdminClient(options.dataUrl(),
                            AdminClient.resolveToken(env.get("GAME_ADMIN_TOKEN")), options.requestTimeout()),
                            options.gatewayUrl(), options.zoneId(), options.runTag(), options.requestTimeout());
                    title = "game-robot zones：临时区 " + scenario.tempZone() + "，" + target + " data=" + options.dataUrl();
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                } else if (options.scenario() == RobotOptions.Scenario.CROSS_NODE) {
                    CrossNodeScenario scenario = new CrossNodeScenario(flow, ids, registry, options.accountPrefix(),
                            options.runTag(), options.requestTimeout(), options.observeTimeout());
                    title = "game-robot cross-node：" + scenario.firstAccount() + " 等（需要两个 scene 节点），" + target;
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                } else if (RobotOptions.isEvacuation(options.scenario())) {
                    EvacuationScenario scenario = new EvacuationScenario(
                            flowWaitingAtLeast(client, options, EvacuationScenario.REENTER_TIMEOUT), ids, registry,
                            new AdminClient(options.dataUrl(), AdminClient.resolveToken(env.get("GAME_ADMIN_TOKEN")), options.requestTimeout()),
                            options, crash.stateFile());
                    title = "game-robot " + RobotOptions.subcommand(options.scenario()) + "：" + scenario.firstAccount()
                            + " 等（需要两个 scene 节点），" + target + " data=" + options.dataUrl();
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                } else if (options.scenario() == RobotOptions.Scenario.MIRROR || options.scenario() == RobotOptions.Scenario.DUNGEON) {
                    InstanceOptions instance;
                    try {
                        instance = InstanceOptions.parse(args, env);
                    } catch (UsageException e) {
                        err.println("参数错误：" + e.getMessage());
                        err.print(RobotOptions.usage());
                        return EXIT_USAGE;
                    }
                    if (options.scenario() == RobotOptions.Scenario.MIRROR) {
                        MirrorScenario scenario = new MirrorScenario(flow, ids, registry, Path.of(options.tableDir()),
                                options.accountPrefix(), options.runTag(), instance.mirrorConfigId(), instance.strictMirrorValidation(),
                                instance.instanceWait(), options.sceneMetricsUrl(), instance.sceneManagerMetricsUrl(),
                                options.requestTimeout(), options.observeTimeout());
                        title = "game-robot mirror：" + scenario.accountA() + " 等（mirror_config_id=" + instance.mirrorConfigId()
                                + "，表外号期望 " + (instance.strictMirrorValidation() ? "3005" : "受理") + "），" + target
                                + " scene-metrics=" + options.sceneMetricsUrl();
                        out.println("== " + title + " 开始 ==");
                        report = scenario.run();
                    } else {
                        DungeonScenario scenario = new DungeonScenario(flow, ids, registry, Path.of(options.tableDir()),
                                new SceneAdminClient(instance.sceneAdminUrl(), AdminClient.resolveToken(env.get("GAME_ADMIN_TOKEN")),
                                        options.requestTimeout()), instance.sceneManagerMetricsUrl(), options.accountPrefix(),
                                options.runTag(), options.expectDevAllowed(), options.requestTimeout(), options.observeTimeout());
                        title = "game-robot dungeon：" + scenario.accountA() + " 等（期望管理口 " + (options.expectDevAllowed() ? "开放" : "403")
                                + "），" + target + " scene-admin=" + instance.sceneAdminUrl();
                        out.println("== " + title + " 开始 ==");
                        report = scenario.run();
                    }
                } else if (options.scenario() == RobotOptions.Scenario.BATTLE) {
                    BattleScenario scenario = new BattleScenario(client, flow, registry, battleAdmin(options, env), options.accountPrefix(),
                            options.runTag(), options.expectDevAllowed(), options.requestTimeout());
                    title = "game-robot battle：" + scenario.accountA() + " 等（期望 dev 接口 " + (options.expectDevAllowed() ? "开放" : "403")
                            + "），" + target + " battle-admin=" + options.battleAdminUrl();
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                } else if (options.scenario() == RobotOptions.Scenario.BATTLE_EDGE) {
                    BattleEdgeScenario scenario = new BattleEdgeScenario(client, flow, registry, battleAdmin(options, env),
                            options.accountPrefix(), options.runTag(), options.expectDevAllowed(), options.slow(), options.requestTimeout());
                    title = "game-robot battle-edge：" + scenario.accountA() + " 等（期望 dev 接口 " + (options.expectDevAllowed() ? "开放" : "403")
                            + (options.slow() ? "，含慢用例" : "") + "），" + target + " battle-admin=" + options.battleAdminUrl();
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                } else if (options.scenario() == RobotOptions.Scenario.BATTLE_SETTLE) {
                    if (crash != null && crash.enabled()) {
                        // 故障变体（kill -9 的崩溃窗口）：robot 只做客户端的两段，杀进程与重启由 tools/local/battle-crash-window.sh 编排
                        BattleCrashScenario scenario = new BattleCrashScenario(client, flow, registry, battleAdmin(options, env),
                                options.sceneMetricsUrl(), options.accountPrefix(), options.runTag(), crash, options.requestTimeout());
                        title = "game-robot battle-settle 故障变体 " + crash.variant().wire() + "（" + crash.phase().wire() + "）："
                                + (crash.phase() == CrashWindowOptions.Phase.ARM ? scenario.armAccount() : "账号取自状态文件") + "，" + target
                                + " battle-admin=" + options.battleAdminUrl() + " state=" + crash.stateFile();
                        out.println("== " + title + " 开始 ==");
                        report = scenario.run();
                    } else {
                        BattleSettleScenario scenario = new BattleSettleScenario(client, flow, ids, registry, battleAdmin(options, env),
                                Path.of(options.tableDir()), options.sceneMetricsUrl(), options.accountPrefix(), options.runTag(),
                                options.expectDevAllowed(), options.slow(), options.requestTimeout(), options.observeTimeout());
                        title = "game-robot battle-settle：" + scenario.accountA() + " 等（期望 dev 接口 " + (options.expectDevAllowed() ? "开放" : "403")
                                + (options.slow() ? "，含慢用例" : "") + "），" + target + " battle-admin=" + options.battleAdminUrl()
                                + " scene-metrics=" + options.sceneMetricsUrl();
                        out.println("== " + title + " 开始 ==");
                        report = scenario.run();
                    }
                } else if (options.scenario() == RobotOptions.Scenario.RECONNECT) {
                    // 跨区一步（批次 5.4）：经 --visit-zone 的入口重连，走 GO-5 回原处
                    try (RobotClient visitClient = clientFor(options, options.visitZoneId(), ids, redirectToGateId)) {
                        ReconnectScenario scenario = new ReconnectScenario(flow, visitFor(options, visitClient), ids, registry,
                                Path.of(options.tableDir()), options.accountPrefix(), options.runTag(), options.requestTimeout(),
                                options.observeTimeout());
                        title = "game-robot reconnect：" + scenario.account() + "，" + target + " cross-zone=" + options.crossZone().wire()
                                + " visit-zone=" + options.visitZoneId();
                        out.println("== " + title + " 开始 ==");
                        report = scenario.run();
                    }
                } else if (options.scenario() == RobotOptions.Scenario.PET) {
                    PetScenario scenario = new PetScenario(flow, registry, options.accountPrefix(), options.runTag(),
                            options.requestTimeout(), options.observeTimeout());
                    title = "game-robot pet：" + scenario.account() + "，" + target;
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                } else if (options.scenario() == RobotOptions.Scenario.CRAFT_PROXY_SMOKE) {
                    CraftProxyScenario scenario = new CraftProxyScenario(flow, registry, options.accountPrefix(), options.runTag(),
                            options.requestTimeout());
                    title = "game-robot craft-proxy-smoke：" + scenario.masterAccount() + " 等，" + target;
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                    resultLine = scenario.resultLine();
                } else if (RobotOptions.isTournament(options.scenario())) {
                    String prefix = options.accountPrefix();
                    TournamentScenario scenario = switch (options.scenario()) {
                        case TOURNAMENT_REGISTRATION_SMOKE ->
                                new TournamentRegistrationScenario(client, flow, registry, prefix, options.runTag(), options.requestTimeout());
                        case TOURNAMENT_SEASON_SMOKE ->
                                new TournamentSeasonScenario(client, flow, registry, prefix, options.runTag(), options.requestTimeout());
                        default -> new TournamentBracketScenario(client, flow, registry, prefix, options.runTag(), options.requestTimeout());
                    };
                    title = "game-robot " + RobotOptions.subcommand(options.scenario()) + "：" + scenario.firstAccount() + " 等，" + target;
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                    resultLine = scenario.resultLine();
                } else if (options.scenario() == RobotOptions.Scenario.SKILL) {
                    SkillScenario scenario = new SkillScenario(flow, registry, options.accountPrefix(), options.runTag(),
                            options.requestTimeout(), options.observeTimeout());
                    title = "game-robot skill：" + scenario.accountA() + " 等，" + target;
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                } else if (options.scenario() == RobotOptions.Scenario.FEATURES) {
                    FeaturesScenario scenario = new FeaturesScenario(flow, registry, options.accountPrefix(),
                            options.runTag(), options.requestTimeout());
                    title = "game-robot features：" + scenario.account() + "，" + target;
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                } else if (options.scenario() == RobotOptions.Scenario.BAG) {
                    BagScenario scenario = new BagScenario(flow, registry, options.accountPrefix(), options.runTag(),
                            options.requestTimeout());
                    title = "game-robot bag：" + scenario.account() + "，" + target;
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                } else if (options.scenario() == RobotOptions.Scenario.ATTRIBUTE) {
                    AttributeScenario scenario = new AttributeScenario(flow, registry, ids.sendTip(),
                            options.accountPrefix(), options.runTag(), options.expectGmAllowed(),
                            options.requestTimeout(), options.observeTimeout());
                    title = "game-robot attribute：" + scenario.account() + "（期望 GM "
                            + (options.expectGmAllowed() ? "放行" : "拒绝") + "），" + target;
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                } else if (options.scenario() == RobotOptions.Scenario.CURRENCY) {
                    CurrencyScenario scenario = new CurrencyScenario(flow, registry, ids.sendTip(),
                            options.accountPrefix(), options.runTag(), options.expectGmAllowed(),
                            options.requestTimeout(), options.observeTimeout());
                    title = "game-robot currency：" + scenario.account() + "（期望 GM "
                            + (options.expectGmAllowed() ? "放行" : "拒绝") + "），" + target;
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                } else {
                    MovementScenario scenario = new MovementScenario(flow, ids, options.accountPrefix(),
                            options.runTag(), options.observeTimeout(), options.requestTimeout(), options.expectJump(),
                            new SceneAdminClient(options.sceneAdminUrl(), AdminClient.resolveToken(env.get("GAME_ADMIN_TOKEN")),
                                    options.requestTimeout()), options.expectDevAllowed(), options.afkProbe());
                    title = "game-robot movement：A=" + scenario.accountA() + " B=" + scenario.accountB() + "，" + target;
                    out.println("== " + title + " 开始 ==");
                    report = scenario.run();
                }
                out.print(report.render(title));
                if (resultLine != null) {
                    out.println(resultLine);
                }
                out.flush();
                return report.passed() ? EXIT_PASS : EXIT_FAIL;
            }
        } catch (RuntimeException e) {
            err.println("探针内部异常：" + e);
            e.printStackTrace(err);
            return EXIT_FAIL;
        }
    }

    /**
     * 某个区的探针客户端（assign-gate 按区给 gate）。跨区的子命令要两个：{@code --zone} 的与 {@code --visit-zone} 的，各自 try-with-resources 关闭。
     *
     * @param redirectToGateId 124 的消息号（{@link RedirectTarget#messageId}）
     */
    private static RobotClient clientFor(RobotOptions options, int zoneId, MessageIds ids, int redirectToGateId) {
        return new RobotClient(options.gatewayUrl(), zoneId, ids, redirectToGateId, options.connectTimeout(), options.requestTimeout());
    }

    /** 某个区的登录流程（经哪个区的入口登录，就用哪个区的）。 */
    private static PlayerFlow flowFor(RobotClient client, RobotOptions options) {
        return new PlayerFlow(client, options.password(), options.requestTimeout(), options.enterSceneTimeout());
    }

    /**
     * team / guild / reconnect / trade 的跨区步骤用的另一个区：开关、区服列表、{@code --visit-zone} 的客户端与登录流程。
     * 等 79 的上限同 travel（跨区重连要跟随 124）。
     */
    private static CrossZoneGate.Visit visitFor(RobotOptions options, RobotClient visitClient) {
        return new CrossZoneGate.Visit(options.crossZone(), new GatewayHttp(options.gatewayUrl(), options.requestTimeout()), visitClient,
                travelFlowFor(visitClient, options), options.zoneId(), options.visitZoneId());
    }

    /** travel 三个子命令的登录流程：等 79 按一跳的上限（60 s）算。 */
    private static PlayerFlow travelFlowFor(RobotClient client, RobotOptions options) {
        return flowWaitingAtLeast(client, options, TravelScenario.HOP_TIMEOUT);
    }

    /** 等 79 的上限取 {@code --enter-scene-timeout-ms} 与 {@code atLeast} 中较大的那个。 */
    private static PlayerFlow flowWaitingAtLeast(RobotClient client, RobotOptions options, Duration atLeast) {
        return new PlayerFlow(client, options.password(), options.requestTimeout(),
                options.enterSceneTimeout().compareTo(atLeast) > 0 ? options.enterSceneTimeout() : atLeast);
    }

    /** game-battle dev 接口客户端（运维令牌同 audit：GAME_ADMIN_TOKEN 或 run/game-admin-token）。 */
    private static BattleAdminClient battleAdmin(RobotOptions options, Map<String, String> env) {
        return new BattleAdminClient(options.battleAdminUrl(), AdminClient.resolveToken(env.get("GAME_ADMIN_TOKEN")), options.requestTimeout());
    }

    /** game-match dev 管理口客户端（读评分、活动开战、指标；运维令牌同上）。 */
    private static MatchAdminClient matchAdmin(RobotOptions options, Map<String, String> env) {
        return new MatchAdminClient(options.matchAdminUrl(), AdminClient.resolveToken(env.get("GAME_ADMIN_TOKEN")), options.requestTimeout());
    }
}
