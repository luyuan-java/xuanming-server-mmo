package com.game.robot;

import com.game.proto.trade.MarketScope;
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
import com.game.robot.scenario.CraftProxyScenario;
import com.game.robot.scenario.CrossNodeScenario;
import com.game.robot.scenario.CrossZoneGate;
import com.game.robot.scenario.CurrencyScenario;
import com.game.robot.scenario.DungeonScenario;
import com.game.robot.scenario.EvacuationScenario;
import com.game.robot.scenario.ExpectJump;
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
import com.game.robot.scenario.RateLimitScenario;
import com.game.robot.scenario.ReconnectScenario;
import com.game.robot.scenario.RollbackScenario;
import com.game.robot.scenario.SkillScenario;
import com.game.robot.scenario.SmokeScenario;
import com.game.robot.scenario.TeamScenario;
import com.game.robot.scenario.TokenScenario;
import com.game.robot.scenario.TournamentBracketScenario;
import com.game.robot.scenario.TournamentRegistrationScenario;
import com.game.robot.scenario.TournamentSeasonScenario;
import com.game.robot.scenario.TradeScenario;
import com.game.robot.scenario.TravelScenario;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 探针的运行参数。取值优先级：命令行 {@code --名字 值}（或 {@code --名字=值}）&gt; 环境变量 &gt; 缺省值。
 * 开发口令只从环境变量 {@value #PASSWORD_ENV} 读（不进命令行、不进 shell 历史、不打印）。
 *
 * @param visitZoneId     另一个区。battle-cross-zone：B、C 登录的区（A 登录 {@code zoneId}）；travel 三个子命令：要去的访客区（从 {@code zoneId} 出发）——
 *                        这四个子命令要求它与 {@code zoneId} 不同。team / guild / trade 的跨区步骤里另一个号从它登录、reconnect 的跨区重连经它的入口
 *                        （见 {@code crossZone}）
 * @param crossZone       team / guild / reconnect / trade：跨区步骤跑不跑（{@code --cross-zone auto|require|skip}）；
 *                        {@code require} 时要求 {@code visitZoneId} 与 {@code zoneId} 不同，且访客区实际开放；
 *                        trade 在保留三个同区账号基线后，另用 D 验证跨区市场、详情与收藏
 * @param teamCrossZoneAllowed team 的跨区步骤按哪一支跑（{@code --team-cross-zone allow|deny}，须与 game-team 的
 *                        {@code game.team.allow-cross-zone} 一致）：false = X1（4020），true = X2（跨区同队、别区成员不跟随换图）
 * @param runTag          移动 / 货币 / 属性场景的账号标签：账号为 {@code 前缀 + mv + 标签 + _a / _b}、{@code 前缀 + cur / at + 标签}；
 *                        缺省按当前时间生成，每次都是新号
 * @param expectGmAllowed 货币场景：服务端运行模式放行 GM 指令（allow）还是拒绝（deny）
 * @param tradeAdminUrl   trade 场景：game-trade 管理端口（播种接口 {@code POST /admin/trade/seed-listing}）
 * @param tradeScope      trade 场景：期望的市场范围（须与 game-trade 的 {@code game.trade.market.scope} 一致；缺省同它的 application.yaml：global）
 * @param battleAdminUrl  battle / battle-edge 场景：game-battle 管理端口（dev 接口 {@code POST /admin/battle/dev/*} 与指标）
 * @param matchAdminUrl   battle-smoke / battle-cross-zone / match-activity / match-5v5 场景：game-match 管理端口（dev 接口
 *                        {@code /admin/match/dev/*} 与指标）
 * @param sceneAdminUrl   movement / dungeon的game-scene管理端口；movement须指向A所在单节点
 * @param afkProbe        movement另跑30秒挂机探针
 * @param expectDevAllowed movement / dungeon / battle等场景的dev接口开放（allow）还是回403（deny）
 * @param slow            battle-edge 场景：也跑慢用例（连上不握手、等 10 s 握手期限）
 */
public record RobotOptions(
        Scenario scenario,
        String gatewayUrl,
        int zoneId,
        int visitZoneId,
        CrossZoneGate.Mode crossZone,
        boolean teamCrossZoneAllowed,
        String accountPrefix,
        int count,
        String runTag,
        Duration connectTimeout,
        Duration requestTimeout,
        Duration enterSceneTimeout,
        Duration observeTimeout,
        ExpectJump expectJump,
        boolean expectGmAllowed,
        String dataUrl,
        String sceneMetricsUrl,
        String sceneAdminUrl,
        boolean afkProbe,
        boolean teamRegroupProbe,
        String tableDir,
        String tradeAdminUrl,
        MarketScope tradeScope,
        String battleAdminUrl,
        String matchAdminUrl,
        boolean expectDevAllowed,
        boolean slow,
        String password) {

    public static final String PASSWORD_ENV = "GAME_LOGIN_DEV_PASSWORD";
    /** game-login 账号列 VARCHAR(64)，超长账号按认证失败拒绝。 */
    static final int MAX_ACCOUNT_CHARS = 64;
    static final int MAX_COUNT = 200;
    private static final long MAX_TIMEOUT_MS = 10 * 60 * 1000L;
    private static final Pattern RUN_TAG = Pattern.compile("[a-z0-9]{1,16}");

    public enum Scenario {
        SMOKE, MOVEMENT, CURRENCY, ATTRIBUTE, AUDIT, GUARD, BAG, FEATURES, SKILL, PET, TOKEN, RECONNECT, ZONES, QUEUE, RATELIMIT, DRAIN, FRIEND, CHAT, KILLSWITCH, TEAM, GUILD,
        /** 子命令写作 {@code guild-economy}（连字符按下划线认）。 */
        GUILD_ECONOMY,
        /** 聚宝斋只读面（196 / 197 / 198 / 200 + 播种）。 */
        TRADE,
        /**
         * GM 回档（批次 7.2b，data-ops-spec §12.6）：经 game-data 运维接口（{@code --data-url}，运维令牌同 audit）离线回档到手工快照、
         * 同幂等键重提、在线 reject 被拒、在线 kick 收到 23 {2017} 后回档成功、安全快照与回档流水。需要 game-data 打开写开关（本机切片缺省打开）。
         */
        ROLLBACK,
        /** 跨节点换场景与归属交接（批次 5.2）；子命令写作 {@code cross-node}，需要两个 scene 节点。 */
        CROSS_NODE,
        /**
         * 场景节点疏散（{@link EvacuationScenario}，scene-drain-spec §11.6）：运维打标记后 A、B 不断线地换到别的节点；需要两个 scene 节点与运维令牌。
         */
        EVACUATE,
        /** 全区疏散、没有去处的人留在原地；子命令写作 {@code evacuate-nowhere}。 */
        EVACUATE_NOWHERE,
        /** 节点正常停机前先把人送走；停节点由 {@code tools/local/fault-drill.sh} 做。 */
        EVACUATE_SHUTDOWN,
        /** 强杀场景节点后重登落到幸存节点；强杀由 {@code tools/local/fault-drill.sh} 做。 */
        NODE_LOSS,
        /**
         * 镜像场景（批次 5.3，dungeon-mirror-spec §12.6）：A、B、C 三个新号；A 在默认主世界发 63 镜像 → 79 / 43 逐字段、隔离、镜像里再建 3005、
         * B 按号加入、A 断线重连回镜像、只带地图离开回频道、连发 3014、等空置回收后按号进入被拒、表外 M 3005、指标增长。
         * 附加选项 {@code --mirror-config-id / --instance-wait-ms / --expect-mirror-validation / --scene-manager-metrics-url}，
         * scene 指标取 {@code --scene-metrics-url}。
         */
        MIRROR,
        /**
         * 副本（批次 5.3，dungeon-mirror-spec §12.6）：经 game-scene dev 实例管理口（{@code --scene-admin-url}，运维令牌同 audit）建副本 →
         * A、B 按号进入（79 逐字段、出生点）→ 3008 / 只带副本地图被拒 → 管理口销毁后两人落默认主世界出生点 → 按号再进被拒 → 管理口拒绝码 → 指标；
         * {@code --expect-dev deny} 只核对管理口 403（prod）。
         */
        DUNGEON,
        /** battle 节点（批次 6.2）：经 game-battle dev 接口建房 → 大厅 177 / 143 → 直连握手 → 提交 / 拉状态 / 挂机 / 收尾 / 观战。 */
        BATTLE,
        /** battle 直连面的负面用例（批次 6.2）；子命令写作 {@code battle-edge}。 */
        BATTLE_EDGE,
        /**
         * scene 侧战斗冻结与结算应用（批次 6.3，scene-battle-spec §13.8）；子命令写作 {@code battle-settle}。经 game-battle 的 dev gather 真实备战 / 建房，
         * 核对在途闸、重连 144、结算落地（金币 / 背包 / 气血 / 宝宝 / 任务击杀）恰好一次、离线结算、确认后销毁的判废、队伍视图的 in_battle、
         * 双 scene 切片上与跨节点换图的互斥；{@code --slow} 另跑备战到期与越过重投窗口的离线结算。
         * 附加选项 {@code --crash-window / --crash-phase / --crash-state}（{@link CrashWindowOptions}）跑故障变体：kill -9 的两个崩溃窗口，
         * 杀进程与重启由 {@code tools/local/battle-crash-window.sh} 编排。
         */
        BATTLE_SETTLE,
        /**
         * 匹配与观战端到端（批次 6.4 match-spec §15.5「battle-smoke」+ 批次 6.5 spectate-spec §10.7 的观战段）；子命令写作 {@code battle-smoke}。
         * 观战段四个新号（163 / 164、观众直连 161 / 158 / 166、165、换场与重看、开局清退），随后 A / B / C 三个新号经 gate → game-match：
         * 排队语义与拒绝码、PVE_SOLO 开战、179 补签、直连挂机打完、再排、1V1 与评分（经 {@code --match-admin-url} 的 dev 评分接口核对）、
         * 切磋全套、game-match 指标。
         */
        BATTLE_SMOKE,
        /**
         * 跨区 1V1（批次 6.5，spectate-spec §10.8）；子命令写作 {@code battle-cross-zone}，需要 {@code GAME_ZONES=2} 的切片。A 经 {@code --zone}、
         * B 与观众 C 经 {@code --visit-zone} 登录：同一局、同一个 battle 节点、两侧同一个终局、各自的大厅 150、评分、跨区观众、连打第二局。
         */
        BATTLE_CROSS_ZONE,
        /** 帮会活动开战的 dev 入口（批次 6.4，match-spec §15.5「match-activity」）；子命令写作 {@code match-activity}，只在 dev / test 运行模式下跑。 */
        MATCH_ACTIVITY,
        /** 5V5 排队成局与蛇形分队（批次 6.4，match-spec §15.5「match-5v5」，可选，10 个新号）；子命令写作 {@code match-5v5}。 */
        MATCH_5V5,
        /** PVE 人数档、全球网络探测与按人数缩放的客户端验收。 */
        PVE_TEAM_SIZE,
        /** 主动切线目录、稳定线号与成功后冷却。 */
        CHANNEL_SMOKE,
        /**
         * 宗师开摊、别人找他代制技能书（对应 mmorpg robot 的 {@code mode: craft-proxy-smoke}）；子命令写作 {@code craft-proxy-smoke}，
         * 需要 dev 运行模式。结果行 {@code CRAFT_PROXY_SMOKE_OK …} / {@code CRAFT_PROXY_SMOKE_FAIL step=… reason=…}（{@link CraftProxyScenario}）。
         */
        CRAFT_PROXY_SMOKE,
        /** 群仙问道赛报名与参赛等级（{@link TournamentRegistrationScenario}）；三个赛事子命令都写作 {@code tournament-…-smoke}，需要 dev 运行模式。 */
        TOURNAMENT_REGISTRATION_SMOKE,
        /** 群仙问道赛两支队打完一整季（{@link TournamentSeasonScenario}），6–12 分钟。 */
        TOURNAMENT_SEASON_SMOKE,
        /** 群仙问道赛五支队的 8 强对阵树与到期裁决（{@link TournamentBracketScenario}），6–12 分钟。 */
        TOURNAMENT_BRACKET_SMOKE,
        /**
         * 跨 zone 传送往返（批次 5.4，zone-travel-spec §11.11）；需要 {@code GAME_ZONES=2} 的切片。从 {@code --zone} 发 226 传送到
         * {@code --visit-zone}、跟随 124、严格重登，停留后再传送回来；附加选项 {@code --dwell-ms / --travel-scene-config}
         * （{@link TravelOptions}）。结果行 {@code TRAVEL_SMOKE_OK …} / {@code TRAVEL_SMOKE_FAIL step=… reason=…}。
         */
        TRAVEL,
        /** travel 的子模式：拿到 124 不跟随，分别经两个区的入口重登；子命令写作 {@code travel-abandon}。 */
        TRAVEL_ABANDON,
        /** travel 的子模式：在访客区断线、等过 30 s 重连租约，再经出发区的入口重登；子命令写作 {@code travel-long}。 */
        TRAVEL_LONG,
        /**
         * 客户端请求按会话保序（mmorpg client-request-ordering.md §12 批次 R，对应 mmorpg robot 的 {@code mode: ordering-smoke}）；
         * 子命令写作 {@code ordering-smoke}。帮会 / 好友 / 登录三组与 1V1 排队各自不等回包连发两条有依赖的请求，再查权威状态判断执行顺序。
         * 结果行 {@code ORDERING_SMOKE_OK …} / {@code ORDERING_SMOKE_FAIL step=… reason=…}（{@link OrderingScenario}）。
         */
        ORDERING_SMOKE
    }

    /** 可配置项：命令行名、环境变量名、缺省值、说明。 */
    enum Opt {
        GATEWAY("gateway", "GAME_ROBOT_GATEWAY", "http://127.0.0.1:18081", "game-gateway 地址（assign-gate 入口）"),
        ZONE("zone", "GAME_ROBOT_ZONE", "1", "区号（assign-gate 的 zone_id，≥ 1）"),
        VISIT_ZONE("visit-zone", "GAME_ROBOT_VISIT_ZONE", "2",
                "另一个区（≥ 1）：battle-cross-zone 里 B 与观众 C 登录的区（A 登录 --zone）；travel / travel-abandon / travel-long 里要去的访客区"
                        + "（从 --zone 出发）——这四个子命令要求它与 --zone 不同。team / guild / trade 的跨区步骤里另一个号从它登录、reconnect 的跨区重连经它的入口"
                        + "（见 --cross-zone）；别的子命令不看它"),
        CROSS_ZONE("cross-zone", "GAME_ROBOT_CROSS_ZONE", "auto",
                "team / guild / reconnect / trade：跨区步骤（另一个号经 --visit-zone 登录，reconnect 是经 --visit-zone 的入口重连）跑不跑："
                        + "auto（--visit-zone 与 --zone 不同、且在区服列表里是 OPEN 才跑，"
                        + "否则跳过并写明原因）/ require（跑不了即失败，验收用；两个区相同是参数错误）/ skip（不跑）；跑没跑写进报告与结果行。"
                        + "trade 保留 A/B/C 同区基线，再用 D 验证跨区市场、详情和收藏"),
        TEAM_CROSS_ZONE("team-cross-zone", "GAME_ROBOT_TEAM_CROSS_ZONE", "deny",
                "team 的跨区步骤按哪一支跑，须与 game-team 的 game.team.allow-cross-zone 一致：deny（game-team 缺省：X1 别区的 C 申请 A 的队、"
                        + "A 邀请 C 都回 4020）/ allow（X2：C 跨区入队，A 换图时同区的 B 跟进、别区的 C 不跟随）"),
        PREFIX("prefix", "GAME_ROBOT_ACCOUNT_PREFIX", "robot_java_", "账号前缀（须在 game-login 的开发账号前缀白名单里）"),
        COUNT("count", "GAME_ROBOT_COUNT", "3", "smoke 的账号数（1–" + MAX_COUNT + "）"),
        RUN_TAG("run-tag", "GAME_ROBOT_RUN_TAG", null, "smoke 以外各子命令的账号标签 [a-z0-9]{1,16}；缺省按当前时间生成（每次新号）"),
        CONNECT_TIMEOUT("connect-timeout-ms", "GAME_ROBOT_CONNECT_TIMEOUT_MS", "5000", "HTTP 与 TCP 建连超时"),
        REQUEST_TIMEOUT("request-timeout-ms", "GAME_ROBOT_REQUEST_TIMEOUT_MS", "15000",
                "握手、登录、建角、进游戏、ListSkills 各自等应答的上限；movement 里也是 A 断开后等 51 的上限；"
                        + "cross-node 里也是 63 受理后等 79 / 23 {3023} 的上限"),
        ENTER_SCENE_TIMEOUT("enter-scene-timeout-ms", "GAME_ROBOT_ENTER_SCENE_TIMEOUT_MS", "15000", "发出进游戏后等 79 的上限"),
        OBSERVE_TIMEOUT("observe-timeout-ms", "GAME_ROBOT_OBSERVE_TIMEOUT_MS", "2000",
                "movement：每条移动输入后 B 收到133/66、瞬移130、跳跃137与21/47的观察上限；cross-node：等21/47/51/66的上限"),
        AFK_PROBE("afk-probe", "GAME_ROBOT_AFK_PROBE", "false",
                "movement：另跑0.3m/s静默30秒的挂机停推探针（缺省关；可只写 --afk-probe）"),
        EXPECT_JUMP("expect-jump", "GAME_ROBOT_EXPECT_JUMP", "auto",
                "movement 跳跃检查的期望：auto（纠偏或 fail-open 都接受）/ correct（必须回 137）/ accept（必须原样接受）"),
        EXPECT_GM("expect-gm", "GAME_ROBOT_EXPECT_GM", "allow",
                "currency / attribute：服务端运行模式的期望：allow（dev / test，GM 指令生效）/ deny（prod，gate 回带请求 id 的信封 1006 且不转发）"),
        DATA_URL("data-url", "GAME_ROBOT_DATA_URL", "http://127.0.0.1:18106", "audit / guard / zones / queue / drain / killswitch：game-data 管理端口（运维接口）"),
        SCENE_METRICS_URL("scene-metrics-url", "GAME_ROBOT_SCENE_METRICS_URL", "http://127.0.0.1:18104",
                "audit / guard：game-scene 管理端口（抓指标）；battle-settle 可给逗号分隔的多个地址（双 scene 切片的两个节点，按节点之和判定）"),
        TABLE_DIR("table-dir", "GAME_ROBOT_TABLE_DIR", "config-data/tables",
                "reconnect / team / travel-abandon：配置表目录（读 World / BaseScene：选第二张世界地图、核对出生点；team 选换图目标；"
                        + "travel-abandon 没给 --travel-scene-config 时取第二张世界地图当目标图）"),
        TRADE_ADMIN_URL("trade-admin-url", "GAME_ROBOT_TRADE_ADMIN_URL", "http://127.0.0.1:18111",
                "trade：game-trade 管理端口（播种接口 POST /admin/trade/seed-listing，运维令牌同 audit）"),
        TRADE_SCOPE("trade-scope", "GAME_ROBOT_TRADE_SCOPE", "global",
                "trade：期望的市场范围 zone / global（须与 game-trade 的 game.trade.market.scope 一致，换范围要重启 game-trade）"),
        MIRROR_CONFIG_ID("mirror-config-id", "GAME_ROBOT_MIRROR_CONFIG_ID", "1",
                "mirror / dungeon 子命令（批次 5.3）。mirror：建镜像用的 Mirror 表 id（缺省 Mirror 第一行，main_scene_id = 默认主世界）"),
        INSTANCE_WAIT("instance-wait-ms", "GAME_ROBOT_INSTANCE_WAIT_MS", "90000",
                "mirror：等空置镜像被回收（game.scene.instance.mirror-idle-timeout + reclaim-grace，缺省 30 + 30 s）的上限；切片调短超时后可调小"),
        EXPECT_MIRROR_VALIDATION("expect-mirror-validation", "GAME_ROBOT_EXPECT_MIRROR_VALIDATION", "strict",
                "mirror：表外 mirror_config_id 的期望：strict（同步 3005，Java 先查 Mirror 表）/ lenient（{0} + 79，不查表的实现）"),
        SCENE_ADMIN_URL("scene-admin-url", "GAME_ROBOT_SCENE_ADMIN_URL", "http://127.0.0.1:18104",
                "movement / dungeon：game-scene管理端口（瞬移 / 实例dev接口，运维令牌同audit）；movement只在单scene节点切片跑，必须指向A所在节点"),
        SCENE_MANAGER_METRICS_URL("scene-manager-metrics-url", "GAME_ROBOT_SCENE_MANAGER_METRICS_URL", "http://127.0.0.1:18102",
                "mirror / dungeon：game-scene-manager 管理端口（抓 game_scene_manager_instance_seconds）"),
        BATTLE_ADMIN_URL("battle-admin-url", "GAME_ROBOT_BATTLE_ADMIN_URL", "http://127.0.0.1:18112",
                "battle / battle-edge：game-battle 管理端口（dev 接口 POST /admin/battle/dev/*、指标；运维令牌同 audit）"),
        MATCH_ADMIN_URL("match-admin-url", "GAME_ROBOT_MATCH_ADMIN_URL", "http://127.0.0.1:18113",
                "battle-smoke / battle-cross-zone / match-activity / match-5v5：game-match 管理端口（dev 接口 GET /admin/match/dev/rating/{pid}、"
                        + "POST /admin/match/dev/activity-battle 与指标；运维令牌同 audit）"),
        EXPECT_DEV("expect-dev", "GAME_ROBOT_EXPECT_DEV", "allow",
                "movement / dungeon / battle / battle-edge：dev接口期望allow（dev/test）或deny（prod回403）；movement两种模式均需运维令牌"),
        SLOW("slow", "GAME_ROBOT_SLOW", "false",
                "也跑慢用例——battle-edge：连上不握手 10 ± 1 s 被关；battle-settle：备战到期、离线结算等满 130 s 重投窗口；"
                        + "rollback：真跑整区回档（把本区置维护、踢下全部在线玩家，别和别的场景同时跑）；"
                        + "写 --slow 即 true，也接受 --slow true / false"),
        TEAM_REGROUP_PROBE("team-regroup-probe", "GAME_ROBOT_TEAM_REGROUP_PROBE", "false",
                "team：在单scene节点用dev瞬移布置位置，验证入队跟随和显式归队；须运维令牌和 --expect-dev allow"),
        CRASH_WINDOW("crash-window", "GAME_ROBOT_CRASH_WINDOW", "none",
                "battle-settle 的故障变体（scene-battle-spec §13.8，由 tools/local/battle-crash-window.sh 编排 kill -9 与重启）：none（跑完整场景）/ "
                        + "scene-after-150（大厅收到 150 后 kill scene）/ battle-after-store（结算落库后、大厅 150 之前 kill battle）"),
        CRASH_PHASE("crash-phase", "GAME_ROBOT_CRASH_PHASE", "arm",
                "battle-settle 故障变体的阶段：arm（打到断点、写状态文件；battle-after-store 还要留在线上看 rescue 到账）/ verify（进程重启之后重登核对）"),
        CRASH_STATE("crash-state", "GAME_ROBOT_CRASH_STATE", "run/battle-crash-window.state",
                "battle-settle 故障变体的状态文件：arm 在断点处原子地写出（脚本等它出现就 kill -9），verify 读它；"
                        + "evacuate-shutdown / node-loss 落好位时往它写该停 / 该杀的节点号"),
        DWELL("dwell-ms", "GAME_ROBOT_TRAVEL_DWELL_MS", "35000",
                "travel：到访客区之后的停留毫秒数（0–600000，可以是 0）；停留期间不该被踢、不该再收到 124（缺省 35 s 是为了越过 30 s 的重连租约）"),
        TRAVEL_SCENE_CONFIG("travel-scene-config", "GAME_ROBOT_TRAVEL_SCENE_CONFIG", "0",
                "travel：去程 226 指定的地图（World 表的 scene_config_id，≥ 0）；0 = 由目标区挑默认主世界。非 0 时才分得清"
                        + "「落在请求的地图」与「回落默认主世界」");

        /** 布尔开关：命令行可以只写 {@code --名字}（下一个参数不是 true / false 时不吃掉它）。 */
        boolean isFlag() {
            return this == SLOW || this == AFK_PROBE || this == TEAM_REGROUP_PROBE;
        }

        final String arg;
        final String env;
        final String defaultValue;
        final String help;

        Opt(String arg, String env, String defaultValue, String help) {
            this.arg = arg;
            this.env = env;
            this.defaultValue = defaultValue;
            this.help = help;
        }
    }

    /**
     * @param args      命令行（第一个非选项参数是子命令 smoke / movement）
     * @param env       环境变量
     * @param nowMillis 当前毫秒，用来生成缺省运行标签
     */
    public static RobotOptions parse(List<String> args, Map<String, String> env, long nowMillis) throws UsageException {
        Map<Opt, String> given = new EnumMap<>(Opt.class);
        Scenario scenario = null;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (arg.equals("-h") || arg.equals("--help") || arg.equals("help")) {
                throw UsageException.help();
            }
            if (arg.startsWith("--")) {
                String name = arg.substring(2);
                String value = null;
                int eq = name.indexOf('=');
                if (eq >= 0) {
                    value = name.substring(eq + 1);
                    name = name.substring(0, eq);
                }
                Opt opt = byArg(name);
                if (value == null && opt.isFlag()) {
                    boolean explicit = i + 1 < args.size() && (args.get(i + 1).equals("true") || args.get(i + 1).equals("false"));
                    value = explicit ? args.get(++i) : "true";
                }
                if (value == null) {
                    if (i + 1 >= args.size()) {
                        throw new UsageException("选项 --" + name + " 缺少取值");
                    }
                    value = args.get(++i);
                }
                given.put(opt, value);
            } else if (scenario == null) {
                scenario = parseScenario(arg);
            } else {
                throw new UsageException("多余的参数：" + arg);
            }
        }
        if (scenario == null) {
            throw new UsageException("缺少子命令（smoke / movement / battle-settle / battle-smoke / match-activity / …，完整清单见 --help）");
        }

        String gateway = value(Opt.GATEWAY, given, env);
        if (!gateway.startsWith("http://") && !gateway.startsWith("https://")) {
            throw new UsageException("--gateway 必须以 http:// 或 https:// 开头：" + gateway);
        }
        while (gateway.endsWith("/")) {
            gateway = gateway.substring(0, gateway.length() - 1);
        }
        int zone = intValue(Opt.ZONE, given, env, 1, Integer.MAX_VALUE);
        int visitZone = intValue(Opt.VISIT_ZONE, given, env, 1, Integer.MAX_VALUE);
        // 只有跨区场景要求两个区不同：别的子命令不看 --visit-zone（smoke --zone 2 配缺省的 2 是正常用法）
        if (needsTwoZones(scenario) && visitZone == zone) {
            throw new UsageException(subcommand(scenario) + " 要两个不同的区：--visit-zone 与 --zone 都是 " + zone);
        }
        String crossZoneText = value(Opt.CROSS_ZONE, given, env);
        CrossZoneGate.Mode crossZone = CrossZoneGate.Mode.ofWire(crossZoneText);
        if (crossZone == null) {
            throw new UsageException("--cross-zone 只能是 auto / require / skip：" + crossZoneText);
        }
        // require 必须真正执行跨区步骤；相同区号在建任何连接之前就拒绝。
        if (crossZone == CrossZoneGate.Mode.REQUIRE && hasCrossZoneSteps(scenario) && visitZone == zone) {
            throw new UsageException(subcommand(scenario) + " --cross-zone require 要两个不同的区：--visit-zone 与 --zone 都是 " + zone);
        }
        String teamCrossZone = value(Opt.TEAM_CROSS_ZONE, given, env);
        if (!teamCrossZone.equals("allow") && !teamCrossZone.equals("deny")) {
            throw new UsageException("--team-cross-zone 只能是 allow / deny：" + teamCrossZone);
        }
        String prefix = value(Opt.PREFIX, given, env);
        if (prefix.isEmpty() || !prefix.equals(prefix.strip()) || prefix.chars().anyMatch(Character::isWhitespace)) {
            throw new UsageException("--prefix 不能为空、不能含空白：\"" + prefix + "\"");
        }
        int count = intValue(Opt.COUNT, given, env, 1, MAX_COUNT);
        String runTag = value(Opt.RUN_TAG, given, env);
        if (runTag == null) {
            runTag = Long.toString(nowMillis, 36);
        }
        if (!RUN_TAG.matcher(runTag).matches()) {
            throw new UsageException("--run-tag 只能是 1–16 个小写字母或数字：" + runTag);
        }
        ExpectJump expectJump;
        try {
            expectJump = ExpectJump.parse(value(Opt.EXPECT_JUMP, given, env));
        } catch (IllegalArgumentException e) {
            throw new UsageException("--expect-jump 只能是 auto / correct / accept：" + value(Opt.EXPECT_JUMP, given, env));
        }
        String expectGm = value(Opt.EXPECT_GM, given, env);
        if (!expectGm.equals("allow") && !expectGm.equals("deny")) {
            throw new UsageException("--expect-gm 只能是 allow / deny：" + expectGm);
        }
        String tradeAdminUrl = stripSlash(value(Opt.TRADE_ADMIN_URL, given, env));
        if (!tradeAdminUrl.startsWith("http://") && !tradeAdminUrl.startsWith("https://")) {
            throw new UsageException("--trade-admin-url 必须以 http:// 或 https:// 开头：" + tradeAdminUrl);
        }
        MarketScope tradeScope = switch (value(Opt.TRADE_SCOPE, given, env)) {
            case "zone" -> MarketScope.MARKET_SCOPE_ZONE;
            case "global" -> MarketScope.MARKET_SCOPE_GLOBAL;
            default -> throw new UsageException("--trade-scope 只能是 zone / global：" + value(Opt.TRADE_SCOPE, given, env));
        };
        String battleAdminUrl = stripSlash(value(Opt.BATTLE_ADMIN_URL, given, env));
        if (!battleAdminUrl.startsWith("http://") && !battleAdminUrl.startsWith("https://")) {
            throw new UsageException("--battle-admin-url 必须以 http:// 或 https:// 开头：" + battleAdminUrl);
        }
        String matchAdminUrl = stripSlash(value(Opt.MATCH_ADMIN_URL, given, env));
        if (!matchAdminUrl.startsWith("http://") && !matchAdminUrl.startsWith("https://")) {
            throw new UsageException("--match-admin-url 必须以 http:// 或 https:// 开头：" + matchAdminUrl);
        }
        String expectDev = value(Opt.EXPECT_DEV, given, env);
        if (!expectDev.equals("allow") && !expectDev.equals("deny")) {
            throw new UsageException("--expect-dev 只能是 allow / deny：" + expectDev);
        }
        String slow = value(Opt.SLOW, given, env);
        if (!slow.equals("true") && !slow.equals("false")) {
            throw new UsageException("--slow 只能是 true / false：" + slow);
        }
        String sceneAdminUrl = sceneAdminUrl(given, env);
        String afkProbe = value(Opt.AFK_PROBE, given, env);
        String teamRegroupProbe = value(Opt.TEAM_REGROUP_PROBE, given, env);
        if (!teamRegroupProbe.equals("true") && !teamRegroupProbe.equals("false")) {
            throw new UsageException("--team-regroup-probe 只能是 true / false：" + teamRegroupProbe);
        }
        if (scenario == Scenario.TEAM && teamRegroupProbe.equals("true") && !expectDev.equals("allow")) {
            throw new UsageException("--team-regroup-probe 必须使用 --expect-dev allow");
        }
        if (!afkProbe.equals("true") && !afkProbe.equals("false")) {
            throw new UsageException("--afk-probe 只能是 true / false：" + afkProbe);
        }
        String password = env.get(PASSWORD_ENV);
        if (password == null || password.isEmpty()) {
            throw new UsageException("需要环境变量 " + PASSWORD_ENV + "（与 game-login 相同的开发口令）");
        }

        String longest = switch (scenario) {
            case SMOKE -> SmokeScenario.accountName(prefix, count);
            case MOVEMENT -> MovementScenario.accountName(prefix, runTag, "a");
            case CURRENCY -> CurrencyScenario.accountName(prefix, runTag);
            case ATTRIBUTE -> AttributeScenario.accountName(prefix, runTag);
            case AUDIT -> AuditScenario.accountName(prefix, runTag);
            case GUARD -> GuardScenario.accountName(prefix, runTag);
            case BAG -> BagScenario.accountName(prefix, runTag);
            case FEATURES -> FeaturesScenario.accountName(prefix, runTag);
            case SKILL -> SkillScenario.accountName(prefix, runTag, "a");
            case PET -> PetScenario.accountName(prefix, runTag);
            case TOKEN -> TokenScenario.accountName(prefix, runTag);
            case RECONNECT -> ReconnectScenario.accountName(prefix, runTag);
            case ZONES -> prefix + runTag;
            case QUEUE -> prefix + runTag;
            case RATELIMIT -> RateLimitScenario.accountName(prefix, runTag);
            case DRAIN -> prefix + runTag;
            case FRIEND -> FriendScenario.accountName(prefix, runTag, "a");
            case CHAT -> ChatScenario.accountName(prefix, runTag, "a");
            case KILLSWITCH -> KillSwitchScenario.accountName(prefix, runTag);
            case TEAM -> TeamScenario.accountName(prefix, runTag, "a");
            case GUILD -> GuildScenario.accountName(prefix, runTag, "a");
            case GUILD_ECONOMY -> GuildEconomyScenario.accountName(prefix, runTag, "a");
            case TRADE -> TradeScenario.accountName(prefix, runTag, "a");
            case ROLLBACK -> RollbackScenario.accountName(prefix, runTag);
            case CROSS_NODE -> CrossNodeScenario.accountName(prefix, runTag, "3");
            case EVACUATE, EVACUATE_NOWHERE, EVACUATE_SHUTDOWN, NODE_LOSS -> EvacuationScenario.accountName(prefix, runTag, 4);
            case MIRROR -> MirrorScenario.accountName(prefix, runTag, "c");
            case DUNGEON -> DungeonScenario.accountName(prefix, runTag, "b");
            case BATTLE -> BattleScenario.accountName(prefix, runTag, "a");
            case BATTLE_EDGE -> BattleEdgeScenario.accountName(prefix, runTag, "a");
            case BATTLE_SETTLE -> BattleSettleScenario.accountName(prefix, runTag, "a");
            case BATTLE_SMOKE -> BattleSmokeScenario.accountName(prefix, runTag, "a");
            case BATTLE_CROSS_ZONE -> BattleCrossZoneScenario.accountName(prefix, runTag, "a");
            case MATCH_ACTIVITY -> MatchActivityScenario.accountName(prefix, runTag, "a");
            case MATCH_5V5 -> Match5v5Scenario.accountName(prefix, runTag, Match5v5Scenario.PLAYERS - 1);
            case PVE_TEAM_SIZE -> PveTeamSizeScenario.accountName(prefix, runTag, 4);
            case CHANNEL_SMOKE -> ChannelScenario.accountName(prefix, runTag);
            case CRAFT_PROXY_SMOKE -> CraftProxyScenario.accountName(prefix, runTag, "m");
            case TOURNAMENT_REGISTRATION_SMOKE, TOURNAMENT_SEASON_SMOKE, TOURNAMENT_BRACKET_SMOKE -> TournamentBracketScenario.longestAccount(prefix, runTag);
            case TRAVEL, TRAVEL_ABANDON, TRAVEL_LONG -> TravelScenario.accountName(prefix, runTag, "a");
            case ORDERING_SMOKE -> OrderingScenario.accountName(prefix, runTag, "gl");
        };
        if (longest.codePointCount(0, longest.length()) > MAX_ACCOUNT_CHARS) {
            throw new UsageException("账号 " + longest + " 超过 " + MAX_ACCOUNT_CHARS + " 个字符，缩短 --prefix / --run-tag");
        }

        return new RobotOptions(scenario, gateway, zone, visitZone, crossZone, teamCrossZone.equals("allow"), prefix, count, runTag,
                millis(Opt.CONNECT_TIMEOUT, given, env), millis(Opt.REQUEST_TIMEOUT, given, env),
                millis(Opt.ENTER_SCENE_TIMEOUT, given, env), millis(Opt.OBSERVE_TIMEOUT, given, env),
                expectJump, expectGm.equals("allow"), stripSlash(value(Opt.DATA_URL, given, env)),
                stripSlash(value(Opt.SCENE_METRICS_URL, given, env)), sceneAdminUrl, afkProbe.equals("true"), teamRegroupProbe.equals("true"),
                value(Opt.TABLE_DIR, given, env), tradeAdminUrl,
                tradeScope, battleAdminUrl, matchAdminUrl, expectDev.equals("allow"), slow.equals("true"), password);
    }

    /** 帮助文本。 */
    public static String usage() {
        StringBuilder out = new StringBuilder();
        out.append("用法：java -jar game-robot.jar <smoke|movement|currency|attribute|audit|guard|bag|features|skill|pet|token|reconnect|zones|queue|ratelimit|drain|friend|chat|killswitch|guild|guild-economy|trade|rollback|cross-node|evacuate|evacuate-nowhere|evacuate-shutdown|node-loss|mirror|dungeon|battle|battle-edge|battle-settle|battle-smoke|battle-cross-zone|match-activity|match-5v5|pve-team-size|channel-smoke|craft-proxy-smoke|tournament-registration-smoke|tournament-season-smoke|tournament-bracket-smoke|travel|travel-abandon|travel-long|ordering-smoke|team> [选项]\n");
        out.append("  smoke     N 个账号：登录 → 没角色就建角 → 进游戏 → 79 → ListSkills 非空 → 断开\n");
        out.append("  movement  单scene节点：行走133（66旁证）→重登朝向→管理口瞬移130→超速跳跃；需GAME_ADMIN_TOKEN或run/game-admin-token，--afk-probe可选\n");
        out.append("  currency  新号查余额（54）；GM 加 / 扣 / 封禁 / 解封（37/49/94/95）后重登核对余额，"
                + "或按 --expect-gm deny 核对生产模式的拒绝\n");
        out.append("  attribute 属性加点：面板 → GM 设 30 级（先推 170）→ 自动加点 → 确认 → 幂等 / 只增不减 → 开方案扣金币 → "
                + "跨 60 秒冷却切方案 → 重登原样 → 洗点扣金币（约 70 秒）；--expect-gm deny 只核对 GM 设等级被拒\n");
        out.append("  audit     资产流水：GM 加 / 扣（含被拒的）→ 经 game-data 运维查询核对恰好成功的几笔落库、顺序与字段；"
                + "需要 Kafka、game-data 与运维令牌（GAME_ADMIN_TOKEN 或 run/game-admin-token）\n");
        out.append("  rollback  GM 回档（7.2b）：加钻 → 下线拍手工快照 → 再加 → 离线回档到快照、同幂等键重提 → 在线 reject 被拒 / kick 收 23 {2017} 后回档 → "
                + "重登核对余额、安全快照与回档流水 → 捐献后回档被拒 / 带原因放行 → 整区维护前快照与预演（--slow 真跑整区回档）；"
                + "需要 game-data 写开关（本机切片缺省打开）、game-guild 与运维令牌\n");
        out.append("  guard     资产防护：经 game-data 运维接口全服封禁绑钻 → GM 加绑钻被拒 27005 → 解封恢复；"
                + "一次加钻石 100001 → scene 获取异常告警恰好 +1；直接发退役的 GM 回档号 112 / 115 / 117 → 没有应答、不断线；"
                + "需要 Redis、game-data 与运维令牌\n");
        out.append("  bag       背包（191/192）：四个包的空包布局、非法 bag_type 回 1005、不可整理的包回 1005、整理幂等、"
                + "背包里的货币同 54、重登原样\n");
        out.append("  features  任务 / 活动（193/194/195/190）：新号列表与不可接原因、三个未排期活动、接取拒绝码、接 12 进行中、"
                + "同类型 5000、未完成领奖 5002、重登列表原样\n");
        out.append("  skill     放技能（84/70/33）：A、B 两个新号同场景，拒绝码 1001 / 7001、70 广播、前摇 7000、打断推 33、"
                + "后摇 7000、冷却 7003（约 8 秒）\n");
        out.append("  pet       宝宝（181–189、184）：GM 发放、池隔离、主人升级带动与推送、自动加点 / 加点 / 拒绝码、出战、"
                + "洗点扣 300 / 改名扣 200（按 54 余额核对）、重登原样、收回；需要 dev 运行模式\n");
        out.append("  token     令牌与 HTTP 登录：/api/login 口令登录拿令牌（错口令 401、未知区 500）→ TCP access token 登录不签新令牌 → "
                + "127 / HTTP 刷新轮换、用过的作废 → 旧 access 仍可用 → 同账号第 4 个未进游戏的连接 2024、断开一个后放行\n");
        out.append("  reconnect 落点：首登落默认主世界 → 63 换图 → 断开立即重连回原实例原位置 → 顶号时旧连接收 23 {2017}、"
                + "新连接回原实例 → 跨区重连（--cross-zone 决定跑不跑；批次 5.4）：断开后经 --visit-zone 的入口严格重登，26 无错后恰好一条 124（GO-5），"
                + "跟随回到原实例原位置 → LeaveGame 后再进按首登落默认主世界出生点；读 --table-dir 的 World / BaseScene 表\n");
        out.append("  zones     区服目录 / 健康探测 / 公告：经 game-data 运维接口建临时区（预告 → 维护 → 开放 → 删），核对区服列表与"
                + " assign-gate 跟着变、本区显示负载档；白名单增删；公告只下发生效中的；需要 game-data 与运维令牌\n");
        out.append("  queue     登录排队：经 game-data 把本区容量压到 1 → assign-gate 回 100 + 排队令牌 → 轮询仍排 → 放开容量后轮询拿到"
                + " gate 令牌并连 gate → 令牌只取一次（410）；需要排队已打开（GAME_GATEWAY_QUEUE_ENABLED）与运维令牌\n");
        out.append("  ratelimit 开服限流：同账号连登第二次 429 ACCOUNT_COOLDOWN、assign-gate 不撞 login 的冷却 → 连发 assign-gate 到 429"
                + " IP_RATE_LIMIT → 等桶补满后照常；需要限流已打开（GAME_GATEWAY_RATE_LIMIT_ENABLED，缺省阈值）\n");
        out.append("  drain     gate 排空：经 game-data 给本区 gate 打排空标记（最后一台不带 force 409）→ 全部排空时 assign-gate 照常 →"
                + " 没人在线时判定为 drained → 撤销；需要运维令牌\n");
        out.append("  friend / chat  好友 / 聊天端到端（两三个机器人互相申请、私聊、拉历史）\n");
        out.append("  killswitch 按方法热关停：经 game-data 写规则 → 信封 1003、精确豁免、全局 * 豁免、Dubbo 层关停场景分配 → 删规则恢复；"
                + "需要运维令牌。<只在隔离的本机切片上跑>：规则全服共享，演练期间几秒内会关掉整个区的客户端请求与进游戏\n");
        out.append("  team      组队（A / B / D 三个新号 + 一个已登出的 E）：建队 / 申请 / 同意 / 重放 / 邀请 / 拒绝 / 接受 / 踢人 / 转让 / "
                + "拒绝申请与各推送 → A 换图 B 跟随（读 --table-dir 的 World 表）→ 开战拒绝码（非队长 4018、未配置的副本 4027 且视图 IDLE、"
                + "B 持 1V1 排队票 4026[B] 后取消）→ S7 整队开战（211 回 STARTING、B 收 MATCH_STARTED、两人同一 battle_id 的 177 / 143、"
                + "直连挂机打到 150、两人收 MATCH_ENDED）→ S8 B 单人 PVE 战斗中 A 开战 4025[B] → 解散；"
                + "另钉 4003 / 4005 / 4006 / 4007 / 4013 / 4017、MEMBER_ONLINE、上行 213 不回包、队员在队里点跨区传送 3026；跨区步骤（另一个新号 C 经 --visit-zone 登录、"
                + "归属区是 --visit-zone）按 --cross-zone 决定跑不跑，按 --team-cross-zone 走一支：deny 是 X1（C 申请 A 的队、A 邀请 C 都回 4020），"
                + "allow 是 X2（C 跨区入队，A 换图时同区的 B 跟进、别区的 C 不跟随）；跑没跑写进报告与结果行（cross_zone=run / skip / fail）。"
                + "整队开战（批次 6.4）需要切片带 game-match、game-battle 与 scene 的 SceneBattleService；结尾写 TEAM_SMOKE_OK … 或 TEAM_SMOKE_FAIL step=…\n");
        out.append("  guild     帮会核心（A / B / D / E / F 五个新号）：建帮落归属区 / 重复建帮 14000 / 本区榜 / 改公告 / 申请 → 审批 → "
                + "各推送 / 伪造 player_id 退帮按会话受理 / 上行 8 与 220 信封 1003 / 任命长老 / 长老踢人边界 / 两次转让 / 退帮 / 解散后 "
                + "14002 / 14007 且删申请 / 第 11 步 B 进了 A 新建的临时帮 H 后带过期的 expected_guild_id（第 1 步那个已解散的帮）退帮 → 14002、"
                + "B 仍是 H 的成员，对照：带 H 的 id 退帮受理；另钉 14009 / 14010 / 14006 / 14001 / 14018 / 14015 / 14014 / 14016 / 14004 / 14005、"
                + "待审数只对管理者可见、榜单页长回显、DonateToGuild(0) 14027；跨区步骤（另一个新号 C 经 --visit-zone 登录、归属区是 --visit-zone："
                + "查帮会 14001、查名次 14007、本区榜里没有、申请 14001、同名建帮 14010）按 --cross-zone 决定跑不跑，跑没跑写进报告\n");
        out.append("  guild-economy 帮会经济（A / B 两个新号）：建帮 → GM 给 A 发银两 / 灵石 → 大捐两次（资金 / 帮贡）、第三次 14024 → 灵石捐 → "
                + "B 余额不足 14025 + REJECTED → 升级（B 14016、A 升 Lv.2、B 收 LEVEL_UP、旧等级重升不扣钱）→ 商店解锁 → 兑换入包 → "
                + "14029 / 14031 / 14030 → 限购 → 解散；结算中的单轮询到落定，后台终结的推 FUNDS_CHANGED / DELIVERY_DONE；"
                + "需要 game-guild 资产通道已开、两侧同一个 GAME_ASSET_OP_SECRET_GUILD、dev 运行模式\n");
        out.append("  trade     聚宝斋只读面（A / B / C 三个新号）：经 game-trade 播种接口造种子（market_zone = 卖家归属区）→ 经 gate 发 199 无回包 → "
                + "寄售 / 公示页签与本轮种子逐字段一致 → 单区范围断言（zone_filter 在 zone 下被忽略、global 下生效）→ 页长 50 回显 20、"
                + "超末页钳到末页 → 拍卖 20003 → 详情（不存在 20000、卖家看已结束的、买家 20000）→ 收藏 / 只看收藏 / 取消 → 货架；"
                + "另钉参数非法 1005、LIKE 通配按字面量、按编号搜索。需要 dev 运行模式与运维令牌；--trade-scope 须与 game-trade 一致；"
                + "跨区步骤另建 D 经 --visit-zone 登录并核归属：zone 范围互不可见且 zone_filter 不能扩大范围；global 范围两区互见、"
                + "zone_filter 精确过滤，跨区详情与收藏一致；--cross-zone require 跑不了即失败，结果 TRADE_SMOKE_OK / TRADE_SMOKE_FAIL 带 cross_zone 字段\n");
        out.append("  cross-node 跨节点换图（三个新号；需要 GAME_SCENE_NODES=2 起两个 scene 节点、per-node 覆盖、每图每节点一个频道）：落位到同图"
                + "两个频道（同场景就登出等 6 s 重登，有上限）→ A 63 {scene_id = B 的场景} 应答 {0}、79 / 新实体号的 21 / 含 B 的 47、"
                + "B 收 A 的 21、留在原场景的 C 收 A 旧实体的 51 → 目标节点上移动（B 收 66）与 77 → 断开重连回原实例原位 → 63 换回 → "
                + "63 不存在的 scene_id 应答 {0} 后 23 {3023} → 连发 63 第二条 3014 → 顶号旧连接 23 {2017} → "
                + "跨节点按号加入镜像（批次 5.3）\n");
        out.append("  evacuate  场景节点疏散（A–D 四个新号；需要 GAME_SCENE_NODES=2 起两个 scene 节点、per-node 覆盖、运维令牌）：A、B 放到要疏散的节点、"
                + "C 在另一个节点的同一张图 → 经 game-data 打疏散标记 → A、B 不断线、没有 23，各收到一条不是自己发起的 79 换到别的节点"
                + "（同图、新实体号、坐标不变），C 收到他们的 21 与走动的 66 → 新号 D 不落那个节点、运维接口显示 evacuated → "
                + "撤销后它拿回频道、D 换得过去；区里已有节点在疏散就不跑、什么都不写\n");
        out.append("  evacuate-nowhere 全区疏散（A、B 两个新号；前置同 evacuate）：最后一台不带 force 409、带 force 打上 → A 留在原地、"
                + "没有 23、不断线、77 照常应答 → 撤销后恢复接客。期间全区没有接客的节点，不要与别的场景同时跑\n");
        out.append("  evacuate-shutdown 节点正常停机前先送人（A–C 三个新号；前置同 evacuate）：落好位往 --crash-state 写节点号，等外部停掉那个节点，"
                + "核对同 evacuate；由 tools/local/fault-drill.sh evacuate-shutdown 编排\n");
        out.append("  node-loss 强杀场景节点（A–C 三个新号；前置同 evacuate）：落好位往 --crash-state 写节点号，等外部 kill -9 → A、B 收到 23 {1003} "
                + "后被断开、C 不受影响 → 重登只点一次，40 s 内落到幸存节点的同一张图、原来的位置；由 tools/local/fault-drill.sh node-loss 编排\n");
        out.append("  mirror    镜像场景（A / B / C 三个新号，批次 5.3）：A 发 63 {mirror_config_id} 应答 {0} 先于 79、79 逐字段、坐标保留、"
                + "源频道的 B 收 51 → 43 / 31 → 镜像存在时新登录不落进镜像 → 镜像里再建 3005 → B 按号加入（creators 仍只有 A）→ "
                + "A 断线重连回镜像 → 只带地图离开回频道 → 连发第二条 3014 → 等空置回收（--instance-wait-ms）后按号进入被拒 → 指标 → "
                + "表外号按 --expect-mirror-validation 核对；scene 指标取 --scene-metrics-url\n");
        out.append("  dungeon   副本（A / B 两个新号，批次 5.3；需要 dev 运行模式与运维令牌）：经 game-scene dev 实例管理口"
                + "（--scene-admin-url）的拒绝码 → 建副本 → A、B 按号进入（79 带 dungeon_config_id、落副本出生点）→ 3008 / 只带副本地图被拒 → "
                + "管理口销毁后两人落默认主世界出生点、无 23 → 再进被拒 → 指标；--expect-dev deny 只核对管理口 403\n");
        out.append("  battle    battle 节点（A / B / C 三个新号；需要切片带 game-battle、dev 运行模式与运维令牌）：大厅发 149 回带请求 id 的信封 1003 不断连 → "
                + "dev 建 PVE 房 → 大厅先 177 后 143 → 凭票直连、握手应答是首帧、补拉 140 → 非法行动 1005 → 合法行动先应答、随后 139 → "
                + "同票重连顶替旧连接 → 挂机打到 150 后 FIN、大厅没有 150 → 终局后旧票被拒 → PVP 两人都交才结算、收集阶段超时结算、视角裁剪 → "
                + "补签与开局票逐字节相同、非成员 1005 → 幂等建房不重推 → 销毁只见 FIN → 强制平局 150 DRAW → 观战 161 / 158 / 166、"
                + "165 应答后 FIN 无 166、清退 166 REMOVED → 指标增长；--expect-dev deny 只核对 dev 接口 403 与大厅拒绝\n");
        out.append("  battle-edge battle 直连面负面用例（A / B 两个新号，每条新建连接）：握手前发请求 / 发大厅握手类型 / 坏校验和 → 无回包被关；"
                + "签名翻转 / 大写 / payload 被改 → invalid ticket signature；过期票 → ticket rejected: expired；已验证后 157 → 信封 1005、"
                + "1025 B → 1010、1 秒 4 条 140 → 1008、50 个非法包断开、再握手回原 battle_id、合法请求后跟坏帧先应答再断开；"
                + "--slow 另跑「连上不握手 10 s 被关」\n");
        out.append("  battle-settle scene 侧战斗冻结与结算（A / B 两个新号；需要切片带 game-battle 与 scene 的 SceneBattleService、dev 运行模式与运维令牌）："
                + "大厅发战斗上行回带请求 id 的信封 1003 → dev gather 只备战核对快照、B 收 A 速度 0 的 66 → 在途闸 3023 / 25011 / 26008 / 1005 / 7004 / 7002、"
                + "134 静默丢、再备战 1006 → 取消解闸 → dev gather 建房、重登收 144、补签直连挂机打完 → 大厅 184 先于 150 且与直连逐字段相同 → "
                + "金币 / 背包 / 气血 / 宝宝 / 任务 12 恰好落地一次、锁已放 → 重登不重发 → 离线结算登录后到账一次 → 确认后销毁按期限 + 10 s 判废 → 指标；"
                + "--slow 另跑备战到期（约 70 s）、离线结算越过重投窗口（130 s）；--expect-dev deny 只核对 gather 403；"
                + "读 --table-dir 的 World / Skill / Item 表，scene 指标取 --scene-metrics-url。"
                + "另有队伍视图（A 建单人队：备战后 in_battle = true，取消 / 结算销账后变回 false，需要 game-team）；"
                + "双 scene 切片（GAME_SCENE_NODES=2）把两个节点的管理端口都传给 --scene-metrics-url（逗号分隔）：指标按节点之和判定，"
                + "并跑「PREPARING 时 63 指向另一节点 → 3023，取消后跨节点成功」，单 scene 切片跳过这一步。"
                + "故障变体 --crash-window scene-after-150 / battle-after-store 配 --crash-phase arm / verify、--crash-state，"
                + "由 tools/local/battle-crash-window.sh 编排 kill -9 与重启（robot 自己不杀进程）\n");
        out.append("  battle-smoke 匹配与观战端到端（批次 6.4 + 6.5；需要切片带 game-match、game-battle 与 scene 的 SceneBattleService、Kafka、"
                + "dev 运行模式与运维令牌）。先跑观战段（四个新号 SA / SB / SC / SD）：164 的形状 → 预清理残留场次（列表非空就发 163(0)，至多 30 轮）→ "
                + "SA 开 PVE 战斗 X、直连不开自动，自己发 163(X) 回 16014 → X 进了 164 的列表（mode / config / 角色名 / created_at_ms）→ "
                + "SB 发 163(X)：大厅 177 role = 2、直连握手应答紧跟 161 → 重看同一场：177 经直连重推且逐字节相同、再一条 161、不清退 → "
                + "观众 179 补签 → 观战中排一条凑不成局的 1V1 不被清退、163(0) 回 16014 → 163(不存在的 id) 回 16018 → "
                + "SC 随机观战后 165 退出（应答 → FIN、没有 166）→ SA 开自动：SB 收 158、166 FINISHED 后 FIN，大厅上没有战斗帧 → "
                + "再发 163(X) 回 16018、列表里没有 X → 开局清退（SB 观战 SD 的局时去排 PVE_SOLO：166 REMOVED 后 FIN）；"
                + "S1 收到 177 到 S8 结束合计预算 30 s（超出 step=s<n>-budget，X 提前结束 step=s<n>-x-ended-early）；"
                + "四个号下线之前等 S11 两局的结算落到 scene（大厅 150，等不到只记观察）。"
                + "然后是匹配段（A / B / C 三个新号）：153 NOT_QUEUED → 157 拒绝码 16002 / 16003（parameters 逐字节）→ 1V1 排队、再排 16001 带原票、"
                + "148 不回包（错票不动、原票取消）→ PVE_SOLO 受理后大厅先 177 后 143、expire_at_ms ≈ 发起时刻 + 300 s → 179 补签与 177 逐字节相同、"
                + "非成员与不存在的局 1005 → 凭补签的票直连、战斗中再排 16000、挂机打到 150 后 FIN → 立即再排（16000 按过渡态重试、不得 16001）"
                + "打第二局、旧局补签 1005 → 1V1（A 先受理是锚点：A 在 0 队、B 在 1 队）打完后经 --match-admin-url 查评分（games 各 + 1；"
                + "胜负且不满 300 回合 |Δ| = 16，平局或打满 Δ = 0）→ 切磋 16007 / 156 / 16011 / 16013 / 拒绝只推发起者 / 16012 / "
                + "再发起之前先用 153 等 A 上一局 1V1 的 ready 票据过期（它在时 163 回 16014；至多等到收到 177 后 62 s）/ 接受后 154 与"
                + "同一局的 177、143 / 16009 / 切磋局里发一次 163(0) 回 16015 / 16008 → "
                + "game-match 的匹配与观战指标；结尾写 BATTLE_SMOKE_OK battle_id=… a_turns=… a_direct_turns=… pvp_battle_id=… "
                + "challenge_battle_id=… spectate_battle_id=… b_spectate_turns=… b_direct_spectate_turns=… removed_ok=1 s12_ready_residue=0|1 "
                + "或 BATTLE_SMOKE_FAIL step=… reason=…\n");
        out.append("  battle-cross-zone 跨区 1V1（A / B / C 三个新号，批次 6.5；需要 GAME_ZONES=2 的切片——两个区各有 gate 与 scene 且都在区服列表里，"
                + "另需 game-match、game-battle、Kafka、dev 运行模式与运维令牌）：区服列表里 --zone 与 --visit-zone 都是 OPEN（否则失败 step=preflight）→ "
                + "A 经 --zone、B 与 C 经 --visit-zone 登录，两个区的 gate 端点不同 → A 发 157 {1V1, config = 1} 受理之后 B 再发（A 是锚点）→ "
                + "两侧先 177 后 143、同一个 battle_id、两张票的地址与签发节点实例相同、A 在 0 队 B 在 1 队 → 各自直连，--visit-zone 的 C 发 163 "
                + "观战（177 role = 2 → 161）→ 都开自动打到 150：两侧同一个终局、直连回合数 ≥ 1、大厅上没有 139，C 收 158 与 166 FINISHED → "
                + "两侧各等大厅 150（结算回到了各自区的 scene）→ 经 --match-admin-url 查评分（games 各 + 1；胜负且不满 300 回合 |Δ| = 16）→ "
                + "立即再排打第二局（16000 重试、不得 16001）→ 指标 gather_zone_mix{mix=\"cross\"} 至少 + 2；1 号配置的 1V1 队列全服共享，"
                + "收尾给 A、B 各发一条 148；结尾写 CROSS_ZONE_MATCH_OK battle_id=… zone_a=… zone_b=… a_turns=… b_turns=… a_direct_turns=… "
                + "b_direct_turns=… observer_zone=… c_spectate_turns=… second_battle_id=… 或 CROSS_ZONE_MATCH_FAIL step=… reason=…\n");
        out.append("  match-activity 帮会活动开战的 dev 入口（A / B 两个新号 + 已登出的 C；需要切片带 game-match、game-battle、dev 运行模式与运维令牌）："
                + "经 --match-admin-url 的 POST /admin/match/dev/activity-battle → 发起人不在首位 INVALID_ARGUMENT → 名单里有已登出的账号 "
                + "MEMBER_OFFLINE（offender = 该账号）→ 名单 [A, B] 受理、battle_id ≠ 0、两人收到同一局的 177 / 143 → 战斗中再发 "
                + "MEMBER_IN_BATTLE → 两人直连挂机打完；guild_id / activity_id 用不存在的值；"
                + "结尾写 MATCH_ACTIVITY_OK … 或 MATCH_ACTIVITY_FAIL step=… reason=…\n");
        out.append("  channel-smoke 一个新号，经43/31查目录，63/79切线，核对稳定线号、当前线3008与冷却3023/过期恢复及拒绝不续期；单线明确SKIP。完整冷却验收需两条可选世界线和10–60秒冷却（默认10）；短冷却或慢链路窗口不足为cooldown=skipped，0秒为disabled，不用dev管理口。\n");
        out.append("  pve-team-size 五个新号，经全球 SQL 匹配与真实网络探测校验人数档：0 默认 5、超限拒绝、不同档隔离、取消重排、两人四怪、单人两怪；需要 PVE 配置 1 每人两只怪，不用 dev 开战。\n");
        out.append("  match-5v5 5V5 排队（10 个新号，可选；前置同 battle-smoke）：按次序逐个 157 {mode = 1} 受理 → 十人收到同一个 battle_id 的 "
                + "177 / 143 → 评分相同按入队次序蛇形分队 0,1,1,0,0,1,1,0,0,1 → 全员直连挂机打到 150 → 评分查询每人 games + 1；"
                + "结尾写 MATCH_5V5_OK … 或 MATCH_5V5_FAIL step=… reason=…\n");
        out.append("  craft-proxy-smoke 宗师开摊、别人找他代制技能书（宗师 M、买家 B 两个新号；需要 dev 运行模式）：找没开摊的 M、找不存在的玩家号都回 28030 → "
                + "M 用 GM 发的料制书到宗师档（每本熟练度 +1，约 20 秒）→ 开摊、B 的摊位列表里有他 → 肯付的上限低于报价 28039 → "
                + "M 发 LeaveGame 下线后同一笔单仍回 28039（条款出自现读的 Redis 目录条目）→ 备料成交：署名是 M、银两正好少「制书价 + 代工费」→ "
                + "原样重发按重放作答、不再扣钱 → M 重登收摊后再下单 28030；"
                + "结尾写 CRAFT_PROXY_SMOKE_OK master=… buyer=… master_self_crafts=… fee=… craft_cost=… book=… buyer_gold=… 或 CRAFT_PROXY_SMOKE_FAIL step=… reason=…\n");
        out.append("  tournament-registration-smoke 群仙问道赛报名（队长、队员与一个 1 级号，单场 3 人时 4 个新号；需要切片带 game-match 与 dev 运行模式）："
                + "不在报名期先用 GM 推到报名期 → 1 级号建队、接受邀请都回 16079 → GM 升到参赛等级后建队、入队、排首发、锁定报名 → 总览读回；"
                + "结尾写 TOURNAMENT_REGISTRATION_SMOKE_OK squad_id=… season=… members=… elapsed=…s 或 TOURNAMENT_REGISTRATION_SMOKE_FAIL step=… reason=…\n");
        out.append("  tournament-season-smoke 群仙问道赛一整季，6–12 分钟（观众加两支队，单场 3 人时 7 个新号；另需 game-battle、Kafka 与奖励邮件）："
                + "GM 推到全新赛季 → 报名、助威 → 海选打满保底场次 → 两强决赛逐局开打（队长就绪、局间到点自动开、局间提前就绪各一次；观众喝彩与说话）→ "
                + "match 自己结算 → 领冠军 / 亚军 / 助威档、预测按冠军结算 → 下一季；"
                + "结尾写 TOURNAMENT_SEASON_SMOKE_OK season=… champion_squad=… final_games=… auto_launched_games=… 或 TOURNAMENT_SEASON_SMOKE_FAIL step=… reason=…\n");
        out.append("  tournament-bracket-smoke 群仙问道赛 8 强对阵树，6–12 分钟（观众加五支队，单场 3 人时 16 个新号；前提同上）："
                + "海选打一个环、每队两场 → 核对种子、轮空与季军战 → 观众助威 1 号、预测两场 → 只有 5 号种子就绪时 GM 推进到结算 → "
                + "名次按种子号是 1、2、3、5、4，各档奖励与两条预测都对得上 → 下一季；"
                + "结尾写 TOURNAMENT_BRACKET_SMOKE_OK season=… champion_squad=… bracket=8 … 或 TOURNAMENT_BRACKET_SMOKE_FAIL step=… reason=…\n");
        out.append("  travel    跨 zone 传送往返（A、B 两个新号，批次 5.4；需要 GAME_ZONES=2 的切片——两个区各有 gate 与 scene 且都在区服列表里，"
                + "另需 dev 运行模式）：区服列表里 --zone 与 --visit-zone 都是 OPEN（否则失败 step=preflight）→ A、B 经 --zone 登录，"
                + "A 的归属区是 --zone、登录期间没有 124、GM 加金币得出发值 → 226 的同步拒绝（目标为 0 或本区 3024、表外地图 3007、在队 3026）→ "
                + "去没有部署的区：应答 {0} 后 23 {3027}，留在原地照常可玩 → 226 {--visit-zone, --travel-scene-config}：应答 {0}（0a 00）先于 124、"
                + "B 收到 A 的 51、票据的 zone_id / player_id / target_zone_id 与到期时刻 → 跟随 124（握手成功后晚 3 s 关旧连接，那一会儿旧连接上的请求只回带请求 id 的 1003、不执行）→ "
                + "严格重登（角色列表必须有原角色、绝不建角、归属区不变）、79 在 124 之后、金币不变、GM +7 → 停留 --dwell-ms 后"
                + "没有 23 / 34 / 124 → 直接关 TCP、经 --zone 的入口重连：26 无错后恰好一条 124（GO-5）→ 跟随回到原实例原坐标 → "
                + "再关 TCP、经 --visit-zone 的入口直连：没有 124、原实例 → B 拿 A 的票据握手后进自己的角色 2011（持票者不符）、"
                + "同一张票据交给出发区的 gate 握手被拒（token not for this zone）→ 连发两条 226 回程（按信封 id 配对：一条 {0}、一条 13000；"
                + "先关旧连接再握手）、金币不回档 → 登出、等 3 s 离场落定后经 --visit-zone 的入口登录没有 124 → 留底：124 共 3 条、每个窗口恰好一条、"
                + "79 都在 124 之后；"
                + "结尾写 TRAVEL_SMOKE_OK …（字段名与次序同基线 robot：player_id home_zone visit_zone home_gate visit_gate back_gate gold_home "
                + "gold_back move_ack ticket_binding reject_tip reject_map_tip，后接 hops=… reconnect_gate=…）或 TRAVEL_SMOKE_FAIL step=… reason=…。"
                + "同一批账号换区重跑要隔 30 s（重连租约）或换 --run-tag\n");
        out.append("  travel-abandon 拿到 124 不跟随（两个新号；前置同 travel）：发 226 拿到 124 后直接关旧连接、不去目标 gate → 一个号经 --zone 的"
                + "入口严格重登：落在 --zone、没有 124、金币等于出发值；另一个号经 --visit-zone 的入口严格重登：落在 226 请求的那张"
                + "（非默认的）地图（--travel-scene-config 为 0 时取 --table-dir 里 World 表的第二张世界地图）；"
                + "结尾写 TRAVEL_ABANDON_OK … 或 TRAVEL_ABANDON_FAIL step=… reason=…\n");
        out.append("  travel-long 访客区断线久等（一个新号；前置同 travel）：传送到 --visit-zone 后直接关 TCP，等 31 s（越过 30 s 的重连租约）→ "
                + "经 --zone 的入口严格重登：落在 --zone、没有 124；结尾写 TRAVEL_LONG_OK … 或 TRAVEL_LONG_FAIL step=… reason=…\n");
        out.append("  ordering-smoke 客户端请求按会话保序（六个新号，同 mmorpg 的 O1–O7；需要切片带 game-guild、game-friend、game-match）："
                + "每组不等回包连发两条有依赖的请求、等回包后查权威状态 → O5 帮会 218 → 219 后帮主侧 221 里没有申请人（撤回 14018 且仍在名单、"
                + "或任一条回 14xxx 忙 = 乱序）、5 轮 → O6 好友 238 → 11 后双方 12 互相看不到（互为好友 = 乱序，单边残留即失败）、5 轮 → "
                + "O7 登录：每轮新连接连发 48 → 26（26 回 2007 = 乱序，2005 隔 1 s 重发，受理后等 79）、3 轮 → O1 主机器人进场、O2 153 必须 NOT_QUEUED → "
                + "O3 157 {1V1} → 148（不带票号；148 受理不回包）后 153 仍 QUEUED = 乱序（带票号收尾）、20 轮；乱序全部跑完后汇总成一行"
                + " ORDERING_SMOKE_FAIL step=O5-order,…，其余失败立即 ORDERING_SMOKE_FAIL step=<那一步>，全过 ORDERING_SMOKE_OK player_id=… rounds=…。"
                + "不要与 battle-smoke 同时跑（共用 1V1 队列）；帮会 / 好友申请每人每分钟 10 次，同一 --run-tag 一分钟内最多连跑两次\n");
        out.append("必需环境变量：").append(PASSWORD_ENV).append("（开发口令，不接受命令行传入）\n");
        out.append("选项（命令行优先于环境变量）：\n");
        for (Opt opt : Opt.values()) {
            out.append(String.format(Locale.ROOT, "  --%-24s %-36s %s%s%n", opt.arg + " <值>", opt.env, opt.help,
                    opt.defaultValue == null ? "" : "，缺省 " + opt.defaultValue));
        }
        // 标记本身是纯 ASCII（编排脚本按子串匹配，不受标准输出编码影响）；改了故障变体的判定就递增，见 BattleCrashChecks.STATE_VERSION
        out.append("battle-settle 故障变体的判定版本 ").append(BattleCrashScenario.revisionMarker())
                .append("：tools/local/battle-crash-window.sh 按它拒绝判定过期的旧包\n");
        out.append("退出码：0 = 全部检查通过；1 = 有检查失败或流程中断；2 = 参数错误\n");
        return out.toString();
    }

    /** 口令不进日志。 */
    @Override
    public String toString() {
        return "RobotOptions[scenario=" + scenario + ", gateway=" + gatewayUrl + ", zone=" + zoneId + ", visitZone=" + visitZoneId
                + ", crossZone=" + crossZone.wire() + ", teamCrossZone=" + (teamCrossZoneAllowed ? "allow" : "deny") + ", prefix="
                + accountPrefix + ", count=" + count + ", runTag=" + runTag + ", connectTimeout=" + connectTimeout
                + ", requestTimeout=" + requestTimeout + ", enterSceneTimeout=" + enterSceneTimeout
                + ", observeTimeout=" + observeTimeout + ", expectJump=" + expectJump + ", expectGmAllowed=" + expectGmAllowed
                + ", dataUrl=" + dataUrl + ", sceneMetricsUrl=" + sceneMetricsUrl + ", tableDir=" + tableDir
                + ", tradeAdminUrl=" + tradeAdminUrl + ", tradeScope=" + tradeScope + ", battleAdminUrl=" + battleAdminUrl
                + ", matchAdminUrl=" + matchAdminUrl + ", expectDevAllowed=" + expectDevAllowed + ", slow=" + slow + ", password=***]";
    }

    private static Scenario parseScenario(String arg) throws UsageException {
        try {
            return Scenario.valueOf(arg.toUpperCase(Locale.ROOT).replace('-', '_'));
        } catch (IllegalArgumentException e) {
            throw new UsageException("未知子命令：" + arg + "（只有 smoke / movement / currency / attribute / audit / guard / bag / features / skill / pet / token / reconnect / zones / queue / ratelimit / drain / friend / chat / killswitch / team / guild / guild-economy / trade / rollback / cross-node / evacuate / evacuate-nowhere / evacuate-shutdown / node-loss / mirror / dungeon / battle / battle-edge / battle-settle / battle-smoke / battle-cross-zone / match-activity / match-5v5 / pve-team-size / channel-smoke / craft-proxy-smoke / tournament-registration-smoke / tournament-season-smoke / tournament-bracket-smoke / travel / travel-abandon / travel-long / ordering-smoke）");
        }
    }

    /** 子命令的命令行写法（小写，下划线写成连字符）。 */
    static String subcommand(Scenario scenario) {
        return scenario.name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    /** 本身就是跨区的子命令：{@code --visit-zone} 必须与 {@code --zone} 不同。 */
    private static boolean needsTwoZones(Scenario scenario) {
        return scenario == Scenario.BATTLE_CROSS_ZONE || isTravel(scenario);
    }

    /** travel 的三个子命令（共用 {@link TravelScenario} 与 {@link TravelOptions}）。 */
    static boolean isTravel(Scenario scenario) {
        return scenario == Scenario.TRAVEL || scenario == Scenario.TRAVEL_ABANDON || scenario == Scenario.TRAVEL_LONG;
    }

    /** 场景节点疏散与丢失的四个子命令（共用 {@link EvacuationScenario}）。 */
    static boolean isEvacuation(Scenario scenario) {
        return scenario == Scenario.EVACUATE || scenario == Scenario.EVACUATE_NOWHERE || scenario == Scenario.EVACUATE_SHUTDOWN
                || scenario == Scenario.NODE_LOSS;
    }

    /** 群仙问道赛的三个子命令。 */
    static boolean isTournament(Scenario scenario) {
        return scenario == Scenario.TOURNAMENT_REGISTRATION_SMOKE || scenario == Scenario.TOURNAMENT_SEASON_SMOKE
                || scenario == Scenario.TOURNAMENT_BRACKET_SMOKE;
    }

    /** 带可选跨区步骤的子命令；require 不能退化为单区通过。 */
    static boolean hasCrossZoneSteps(Scenario scenario) {
        return scenario == Scenario.TEAM || scenario == Scenario.GUILD || scenario == Scenario.RECONNECT || scenario == Scenario.TRADE;
    }

    private static Opt byArg(String name) throws UsageException {
        for (Opt opt : Opt.values()) {
            if (opt.arg.equals(name)) {
                return opt;
            }
        }
        throw new UsageException("未知选项：--" + name);
    }

    /** scene管理端口的唯一校验入口，实例附加选项也复用，movement不解析实例专用选项。 */
    static String sceneAdminUrl(Map<Opt, String> given, Map<String, String> env) throws UsageException {
        String url = stripSlash(value(Opt.SCENE_ADMIN_URL, given, env));
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw new UsageException("--scene-admin-url 必须以 http:// 或 https:// 开头：" + url);
        }
        return url;
    }

    private static String stripSlash(String url) {
        String out = url;
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }

    private static String value(Opt opt, Map<Opt, String> given, Map<String, String> env) {
        String value = given.get(opt);
        if (value == null) {
            value = env.get(opt.env);
        }
        if (value == null || value.isBlank()) {
            value = opt.defaultValue;
        }
        return value == null ? null : value.strip();
    }

    private static int intValue(Opt opt, Map<Opt, String> given, Map<String, String> env, int min, int max)
            throws UsageException {
        String text = value(opt, given, env);
        try {
            int v = Integer.parseInt(text);
            if (v < min || v > max) {
                throw new UsageException("--" + opt.arg + " 应在 " + min + "–" + max + " 之间：" + text);
            }
            return v;
        } catch (NumberFormatException e) {
            throw new UsageException("--" + opt.arg + " 不是整数：" + text);
        }
    }

    private static Duration millis(Opt opt, Map<Opt, String> given, Map<String, String> env) throws UsageException {
        String text = value(opt, given, env);
        try {
            long v = Long.parseLong(text);
            if (v <= 0 || v > MAX_TIMEOUT_MS) {
                throw new UsageException("--" + opt.arg + " 应在 1–" + MAX_TIMEOUT_MS + " 毫秒之间：" + text);
            }
            return Duration.ofMillis(v);
        } catch (NumberFormatException e) {
            throw new UsageException("--" + opt.arg + " 不是整数毫秒：" + text);
        }
    }
}
