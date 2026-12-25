package com.game.robot.scenario;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.game.contract.MessageIdRegistry;
import com.game.proto.GetCurrencyListRequest;
import com.game.proto.GetCurrencyListResponse;
import com.game.proto.GmAddCurrencyRequest;
import com.game.proto.GmAddCurrencyResponse;
import com.game.proto.TipInfoMessage;
import com.game.proto.guild.CreateGuildRequest;
import com.game.proto.guild.CreateGuildResponse;
import com.game.proto.guild.DisbandGuildRequest;
import com.game.proto.guild.DisbandGuildResponse;
import com.game.proto.guild.DonateToGuildRequest;
import com.game.proto.guild.DonateToGuildResponse;
import com.game.proto.guild.GetGuildDonateOptionsRequest;
import com.game.proto.guild.GetGuildDonateOptionsResponse;
import com.game.proto.guild.GetPlayerGuildRequest;
import com.game.proto.guild.GetPlayerGuildResponse;
import com.game.proto.guild.GuildAssetOrderStatus;
import com.game.proto.guild.GuildDonationView;
import com.game.proto.login.EnterGameResponse;
import com.game.proto.login.LeaveGameRequest;
import com.game.robot.client.GameConnection;
import com.game.robot.client.GatewayHttp;
import com.game.robot.client.Received;
import com.game.robot.client.RobotException;
import com.game.robot.flow.EnteredPlayer;
import com.game.robot.flow.PlayerFlow;
import com.game.robot.flow.Timings;
import com.game.table.LoginErrorTip;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * GM 回档端到端（批次 7.2b，data-ops-spec §12.6 的 rollback 场景）：一个新号，经 game-data 的运维接口（令牌 + 操作人 + 幂等键）回档。
 * <ol>
 *   <li>进场 GM 加钻石 1000 → LeaveGame；等 scene 写回释放后拍一份手工快照 S（GM_MANUAL，内容 = 已落盘状态）。</li>
 *   <li>再进场加 500 → LeaveGame；离线回档到 S（{@code ifOnline=reject}）→ 作业 SUCCEEDED、明细 RESTORED；同幂等键重提回同一个作业。</li>
 *   <li>重登：钻石 = 1000。在线再加 300 → 1300：{@code reject} 回档 → REJECTED {@code player_online}、余额不变、连接仍在；
 *       {@code kick} 回档 → 旧连接收到 23 {2017} 并断开、作业 SUCCEEDED。</li>
 *   <li>重登：钻石 = 1000；PRE_ROLLBACK 安全快照里是 1300；流水有 TX_ROLLBACK_RESTORE（before 1300、after 1000、关联号 = 作业号）。</li>
 *   <li>撤销（§4.11）：下线后以 kick 回档的 {@code preSnapshotId} 再回档一次 → 差异接口无资产差异、重登钻石回到 1300。</li>
 *   <li>按时刻选源：LeaveGame → 轮询到 scene 发的 LOGOUT 快照经 Kafka 落库（内容 1300）→ 再进场加 250、下线 → 以那份快照的内容时刻作
 *       {@code targetTimeMs} 预演并回档 → 选中的就是它、差异接口无资产差异、钻石 = 1300。</li>
 *   <li>运维持有期间进游戏：上一步的作业夺到归属（CLAIMED 事件）之后立刻进游戏 → 先回受理，作业收尾释放之后才收到 79
 *       （login 夺不到归属就先受理、由 gate 隔至少 1 s 再试；翻这条连接的收包记录，看受理应答到 79 隔了多久）。</li>
 *   <li>帮会联动（§4.6.1）：建帮、加银两、下线拍快照 → 再进场捐献 → 回档被拒 {@code rollback_guild_divergence}、一笔没写；
 *       只回位置不涉及钱物，不用放行就写成；{@code acceptDivergence=true} 放行 → 银两回到捐献之前，帮会资金不退。</li>
 *   <li>批量回收（§5）：下线后收回刚发的 400 钻石 → 重登少了 400；同一笔流水再收一次回 422 {@code empty_recall_plan}；回档到收之前的
 *       安全快照被拒 {@code recall_reversal}（东西会还回去，而源流水已经用掉）。</li>
 *   <li>整区维护前快照（§3.4）：作业成功，本人那份 PRE_MAINTENANCE 与已落盘状态没有资产差异、备注带作业号；整区回档的预演可用，
 *       区服没进维护时真跑回 409 {@code zone_open}。</li>
 *   <li>整区回档（§4.9，<b>只在 {@code --slow} 时跑</b>：会把本区置维护、踢下全部在线玩家、逐个重写存档）：加 200 → 下线 → 置维护 → 回到
 *       第 10 步那批快照 → 开服重登，钻石不含那 200。结束（含失败、Ctrl-C）时把区服重新开放。</li>
 * </ol>
 * 步骤 2 另核对「回档后差异接口无资产差异」。步骤 5–7 与步骤 2 的差异核对是 2026-10-06 追加的，当天在本机单 scene 与双 scene 切片上
 * 各跑过一遍（19 项全部通过，记录在 data-ops-spec §13.4 的「最终验证」）；步骤 8–11 是 2026-12-25 追加的，还没跑过。纯函数与请求编码另有单测。
 *
 * <p>需要 dev / test（GM 加币）、game-data 的 {@code GAME_DATA_OPS_ENABLED=true}（本机切片脚本缺省打开，沉降 3 s、min-target-age 5 s）、
 * game-guild 在跑（帮会检查）、Kafka 审计链路在跑（步骤 6 的 LOGOUT 快照）。步骤 7 要求作业持有归属的时间长于 login 等让出的 3 s
 * （沉降 + 复查等待；本机切片是 3 s + 2 s）。运维令牌取环境变量 {@code GAME_ADMIN_TOKEN}，没有就读本机切片脚本生成的 {@code run/game-admin-token}。
 */
public final class RollbackScenario {

    private static final String SERVICE = "SceneCurrencyClientPlayer";
    private static final String GUILD_SERVICE = "GuildService";
    private static final int SILVER = GuildEconomyScenario.CURRENCY_SILVER;
    private static final int DIAMOND = 1;
    private static final int REASON_GM_GRANT = 9;
    private static final int REASON_ROLLBACK_RESTORE = 16;
    private static final int KICKED_BY_ANOTHER = LoginErrorTip.login_error.kLoginBeKickByAnOtherAccount_VALUE;
    /** 受理了、归属还在别人手里时，至少隔这么久才会再试（login {@code EnterGameHandler} 的最短重发间隔）：79 比受理应答晚这么多 = 等过。 */
    private static final long MIN_OWNERSHIP_WAIT_MS = 1000;
    /** 判「这份快照是这次离场拍的」时给两边墙钟留的余量（robot 与 scene 不一定在同一台机器上）。 */
    private static final long CLOCK_SLACK_MS = 2000;
    /** 按时刻回档要等目标时刻早于现在 min-target-age（本机切片 5 s）：最多等这么久。 */
    private static final Duration TARGET_AGE_TIMEOUT = Duration.ofSeconds(40);
    /** 作业要经过沉降（本机 3 s）+ 帮会检查 + 复查等待（本机 2 s）；kick 时还要等 scene 写回。 */
    private static final Duration JOB_TIMEOUT = Duration.ofSeconds(90);
    /** 整区作业逐人写，人数多时远不止一个单人作业的时间。 */
    private static final Duration ZONE_JOB_TIMEOUT = Duration.ofMinutes(10);
    /** 开服之后网关的区服目录与健康探测要一会儿才跟上。 */
    private static final Duration ZONE_OPEN_TIMEOUT = Duration.ofSeconds(20);
    private static final Duration LANDING_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration CALL_SPACING = Duration.ofMillis(400);
    private static final String OPERATOR = "game-robot";
    private static final String REF = "PARITY「GM 回档」行；data-ops-spec §4、§12.6";

    /** 在线期间做的事。 */
    @FunctionalInterface
    private interface OnlineStep<T> {
        T run(EnteredPlayer player) throws RobotException;
    }

    private final PlayerFlow flow;
    private final String account;
    private final String runTag;
    private final Duration requestTimeout;
    private final String dataUrl;
    private final String adminToken;
    private final int zoneId;
    private final GatewayHttp gateway;
    private final boolean wholeZone;
    private final int sendTip;
    private final int gmAdd;
    private final int getCurrencyList;
    private final int leaveGame;
    private final int enterGame;
    private final int enterScene;
    private final int createGuild;
    private final int getPlayerGuild;
    private final int donateOptions;
    private final int donate;
    private final int disbandGuild;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper json = new ObjectMapper();
    private long lastApprovalId = System.currentTimeMillis() * 100;

    /**
     * @param gateway   查区服列表（开服之后等它显示开放）
     * @param wholeZone 真跑整区回档（{@code --slow}）
     */
    public RollbackScenario(PlayerFlow flow, MessageIdRegistry registry, int sendTip, String accountPrefix, String runTag,
                            Duration requestTimeout, String dataUrl, String adminToken, int zoneId, GatewayHttp gateway,
                            boolean wholeZone) {
        this.flow = flow;
        this.account = accountName(accountPrefix, runTag);
        this.runTag = runTag;
        this.requestTimeout = requestTimeout;
        this.dataUrl = dataUrl;
        this.adminToken = adminToken;
        this.zoneId = zoneId;
        this.gateway = gateway;
        this.wholeZone = wholeZone;
        this.sendTip = sendTip;
        this.gmAdd = registry.requireId(SERVICE, "GmAddCurrency");
        this.getCurrencyList = registry.requireId(SERVICE, "GetCurrencyList");
        this.leaveGame = registry.requireId("ClientPlayerLogin", "LeaveGame");
        this.enterGame = registry.requireId("ClientPlayerLogin", "EnterGame");
        this.enterScene = registry.requireId("SceneSceneClientPlayer", "NotifyEnterScene");
        this.createGuild = registry.requireId(GUILD_SERVICE, "CreateGuild");
        this.getPlayerGuild = registry.requireId(GUILD_SERVICE, "GetPlayerGuild");
        this.donateOptions = registry.requireId(GUILD_SERVICE, "GetGuildDonateOptions");
        this.donate = registry.requireId(GUILD_SERVICE, "DonateToGuild");
        this.disbandGuild = registry.requireId(GUILD_SERVICE, "DisbandGuild");
    }

    public static String accountName(String prefix, String runTag) {
        return prefix + "rb" + runTag;
    }

    public String account() {
        return account;
    }

    public CheckReport run() {
        CheckReport report = new CheckReport();
        if (adminToken == null || adminToken.isEmpty()) {
            report.fail("运维令牌", "没有 GAME_ADMIN_TOKEN，也没有 run/game-admin-token（先用 tools/local/start-slice.sh 起切片）", REF);
            return report;
        }
        EnteredPlayer player = null;
        try {
            // ---------------------------------------------------------------- 1 加钻 1000 → 下线 → 手工快照 S
            player = flow.enter(account, new Timings());
            long pid = player.playerId();
            requireBalance("GM 加钻石 1000", add(player.connection(), 1000), 1000);
            leave(player);
            player = null;
            JsonNode manual = manualSnapshotWhenReleased(pid, "snap");
            String snapshotId = manual.get("snapshotId").asText();
            report.check(!manual.get("online").asBoolean() && manual.get("ownerReleased").asBoolean(),
                    "下线后手工快照（GM_MANUAL）：归属已释放、内容 = 已落盘状态", "snapshot=" + snapshotId + " timeMs="
                            + manual.get("timeMs").asLong() + " savedEpoch=" + manual.get("savedEpoch").asText(), REF);

            // ---------------------------------------------------------------- 2 再加 500 → 下线 → 离线回档到 S
            player = flow.enter(account, new Timings());
            requireBalance("再加钻石 500", add(player.connection(), 500), 1500);
            leave(player);
            player = null;
            awaitPersisted(pid, snapshotId, DIAMOND, 1500);
            String offlineApproval = nextApprovalId();
            JsonNode accepted = rollback(pid, snapshotId, "reject", offlineApproval);
            String offlineJob = accepted.get("jobId").asText();
            JsonNode offline = awaitJob(offlineJob);
            JsonNode offlineDetail = get("/admin/ops-jobs/" + offlineJob + "/players").get(0);
            report.check("succeeded".equals(offline.get("status").asText())
                            && "RESTORED".equals(offlineDetail.get("outcome").asText())
                            && !"0".equals(offlineDetail.get("preSnapshotId").asText()),
                    "离线回档到 S：作业 SUCCEEDED、明细 RESTORED 带安全快照号", "status=" + offline.get("status").asText()
                            + " code=" + offline.get("resultCode").asText() + " outcome=" + offlineDetail.get("outcome").asText()
                            + " events=" + eventTypes(offline), REF);
            JsonNode replay = rollback(pid, snapshotId, "reject", offlineApproval);
            report.check(offlineJob.equals(replay.get("jobId").asText()) && replay.get("replayed").asBoolean(),
                    "同一个 Idempotency-Key 重提回同一个作业", "jobId=" + replay.get("jobId").asText() + " replayed="
                            + replay.get("replayed").asBoolean(), REF);
            List<String> offlineDifferences = assetDifferences(diff(pid, snapshotId));
            report.check(offlineDifferences.isEmpty(), "离线回档后差异接口：已落盘状态与快照 S 没有资产差异",
                    offlineDifferences.isEmpty() ? "无差异" : String.join("；", offlineDifferences), REF);

            // ---------------------------------------------------------------- 3 重登核对 → 在线加 300 → reject / kick
            player = flow.enter(account, new Timings());
            long afterOffline = diamond(player.connection());
            report.check(afterOffline == 1000, "离线回档后重登：钻石 = 快照里的 1000", "钻石=" + afterOffline, REF);
            requireBalance("在线再加 300", add(player.connection(), 300), 1300);

            JsonNode rejected = awaitJob(rollback(pid, snapshotId, "reject", nextApprovalId()).get("jobId").asText());
            long stillOnline = diamond(player.connection());
            report.check("rejected".equals(rejected.get("status").asText())
                            && "player_online".equals(rejected.get("resultCode").asText()) && stillOnline == 1300
                            && player.connection().isOpen(),
                    "在线 + ifOnline=reject：作业 REJECTED player_online、余额不变、连接仍在",
                    "status=" + rejected.get("status").asText() + " code=" + rejected.get("resultCode").asText()
                            + " 钻石=" + stillOnline + " open=" + player.connection().isOpen(), REF);

            GameConnection old = player.connection();
            int mark = old.inbox().size();
            String kickJob = rollback(pid, snapshotId, "kick", nextApprovalId()).get("jobId").asText();
            Optional<Received> kicked = old.await(mark, r -> r.messageId() == sendTip && tipId(r) == KICKED_BY_ANOTHER,
                    Duration.ofSeconds(40));
            report.check(kicked.isPresent(), "在线 + ifOnline=kick：旧连接收到 23 {" + KICKED_BY_ANOTHER + "}",
                    kicked.isPresent() ? "收到" : "40 s 内没收到" + old.describeSince(mark), REF);
            old.close();
            player = null;
            JsonNode kick = awaitJob(kickJob);
            report.check("succeeded".equals(kick.get("status").asText()), "kick 回档作业 SUCCEEDED",
                    "status=" + kick.get("status").asText() + " code=" + kick.get("resultCode").asText()
                            + " events=" + eventTypes(kick), REF);

            // ---------------------------------------------------------------- 4 重登核对；安全快照与回档流水
            player = flow.enter(account, new Timings());
            long afterKick = diamond(player.connection());
            report.check(afterKick == 1000, "kick 回档后重登：钻石 = 1000", "钻石=" + afterKick, REF);
            JsonNode kickDetail = get("/admin/ops-jobs/" + kickJob + "/players").get(0);
            String pre = kickDetail.get("preSnapshotId").asText();
            JsonNode preSnapshot = get("/admin/player-snapshots/" + pre + "?includeState=true");
            // 快照详情的玩法数据：{playerState: {state: <JsonFormat，uint64 是十进制字符串>, unknownFields: [...]}}
            long preDiamond = preSnapshot.at("/playerState/state/currency/balances/" + DIAMOND).asLong(-1);
            report.check("PRE_ROLLBACK".equals(preSnapshot.get("causeName").asText()) && preDiamond == 1300,
                    "安全快照 PRE_ROLLBACK 里是被覆盖之前的 1300", "cause=" + preSnapshot.get("causeName").asText()
                            + " 钻石=" + preDiamond + " operator=" + preSnapshot.get("operator").asText(), REF);
            JsonNode rows = get("/admin/transaction-log?player=" + pid + "&reasons=" + REASON_ROLLBACK_RESTORE);
            boolean restoreRow = false;
            for (JsonNode r : rows) {
                if (r.get("currencyType").asInt() == DIAMOND && "1300".equals(r.get("balanceBefore").asText())
                        && "1000".equals(r.get("balanceAfter").asText()) && kickJob.equals(r.get("correlationId").asText())
                        && Long.toUnsignedString(pid).equals(r.get("fromPlayer").asText())) {
                    restoreRow = true;
                }
            }
            report.check(restoreRow, "回档流水 TX_ROLLBACK_RESTORE：钻石 1300 → 1000、扣减方是玩家、关联号 = 作业号",
                    rows.size() + " 行：" + rows, REF);

            // ---------------------------------------------------------------- 5 按 preSnapshotId 撤销 kick 回档（§4.11）
            leave(player);
            player = null;
            awaitPersisted(pid, snapshotId, DIAMOND, 1000);
            JsonNode undo = awaitJob(rollback(pid, pre, "reject", nextApprovalId()).get("jobId").asText());
            List<String> undoDifferences = assetDifferences(diff(pid, pre));
            report.check("succeeded".equals(undo.get("status").asText()) && undoDifferences.isEmpty(),
                    "按 preSnapshotId 撤销 kick 回档：作业 SUCCEEDED，已落盘状态与安全快照没有资产差异",
                    "status=" + undo.get("status").asText() + " code=" + undo.get("resultCode").asText() + " 差异="
                            + undoDifferences, REF);
            player = flow.enter(account, new Timings());
            long afterUndo = diamond(player.connection());
            report.check(afterUndo == 1300, "撤销后重登：钻石回到被覆盖之前的 1300", "钻石=" + afterUndo, REF);

            // ---------------------------------------------------------------- 6 登出快照经 Kafka 落库 → 按 targetTimeMs 选中
            long beforeLeave = System.currentTimeMillis();
            leave(player);
            player = null;
            JsonNode logout = awaitLogoutSnapshot(pid, beforeLeave - CLOCK_SLACK_MS);
            String logoutId = logout.get("snapshotId").asText();
            long logoutTime = logout.get("timeMs").asLong();
            long logoutDiamond = get("/admin/player-snapshots/" + logoutId + "?includeState=true")
                    .at("/playerState/state/currency/balances/" + DIAMOND).asLong(-1);
            report.check(logoutDiamond == 1300, "scene 发的 LOGOUT 快照经 Kafka 落库：内容是离场时的 1300",
                    "snapshot=" + logoutId + " timeMs=" + logoutTime + " 钻石=" + logoutDiamond, REF);
            player = flow.enter(account, new Timings());
            requireBalance("再加钻石 250", add(player.connection(), 250), 1550);
            leave(player);
            player = null;
            awaitPersisted(pid, logoutId, DIAMOND, 1550);
            // 目标时刻取那份 LOGOUT 快照的内容时刻（选源含等号）：这之后的 LOGIN / LOGOUT 快照都更晚，选中的只能是它
            JsonNode plan = dryRunWhenOldEnough(rollbackBody(json, pid, null, logoutTime, "reject", true));
            String plannedByDryRun = plan.at("/players/0/snapshot/snapshotId").asText();
            report.check(logoutId.equals(plannedByDryRun), "按 targetTimeMs 预演：选中的是那份经 Kafka 落库的 LOGOUT 快照",
                    "选中=" + plannedByDryRun + " 期望=" + logoutId + " cause="
                            + plan.at("/players/0/snapshot/causeName").asText(), REF);
            String timeJob = submitRollback(rollbackBody(json, pid, null, logoutTime, "reject", false), nextApprovalId())
                    .get("jobId").asText();

            // ---------------------------------------------------------------- 7 运维持有归属期间进游戏 → 先受理，收尾释放之后才进场
            boolean claimed = awaitEvent(timeJob, "CLAIMED");
            player = flow.enter(account, new Timings());
            long waited = millisFromAcceptedToScene(player.connection().inbox().snapshot(0), enterGame, enterScene);
            report.check(claimed && waited >= MIN_OWNERSHIP_WAIT_MS, "运维持有归属期间进游戏：先回受理，收尾释放之后才收到 79",
                    "CLAIMED=" + claimed + " 受理应答到 79 隔了 " + waited + " ms（不足 " + MIN_OWNERSHIP_WAIT_MS + " ms = 没有等过）", REF);
            JsonNode byTime = awaitJob(timeJob);
            JsonNode byTimeDetail = get("/admin/ops-jobs/" + timeJob + "/players").get(0);
            report.check("succeeded".equals(byTime.get("status").asText())
                            && logoutId.equals(byTimeDetail.get("plannedSnapshotId").asText())
                            && "RESTORED".equals(byTimeDetail.get("outcome").asText()),
                    "按 targetTimeMs 回档：作业 SUCCEEDED，写回的就是那份 LOGOUT 快照",
                    "status=" + byTime.get("status").asText() + " code=" + byTime.get("resultCode").asText() + " planned="
                            + byTimeDetail.get("plannedSnapshotId").asText() + " outcome="
                            + byTimeDetail.get("outcome").asText(), REF);
            List<String> byTimeDifferences = assetDifferences(diff(pid, logoutId));
            report.check(byTimeDifferences.isEmpty(), "按时刻回档后差异接口：已落盘状态与选中的快照没有资产差异",
                    byTimeDifferences.isEmpty() ? "无差异" : String.join("；", byTimeDifferences), REF);
            long afterByTime = diamond(player.connection());
            report.check(afterByTime == 1300, "按时刻回档后：钻石 = 那份 LOGOUT 快照里的 1300", "钻石=" + afterByTime, REF);
            leave(player);
            player = null;

            guildDivergence(report, pid);
            batchRecall(report, pid);
            zoneSnapshotAndRollback(report, pid);
        } catch (RobotException e) {
            report.fail("流程", e.getMessage(), REF);
        } finally {
            if (player != null) {
                player.connection().close();
            }
        }
        return report;
    }

    // ------------------------------------------------------------------ 8 帮会联动

    /** 快照之后捐过款：回档把扣掉的银两还给玩家，帮会却不退资金，等于凭空多出一份——缺省拒绝，带原因放行才写。 */
    private void guildDivergence(CheckReport report, long pid) throws RobotException {
        long cost = GuildEconomyScenario.DONATE_SILVER.cost();
        long silver = online(player -> {
            CreateGuildResponse created = bot(player).call(createGuild, CreateGuildRequest.newBuilder()
                    .setName("回档测" + GuildScenario.nonce()).build(), CreateGuildResponse.parser());
            if (GuildScenario.tipOf(created) != 0) {
                throw new RobotException("建帮失败：" + GuildScenario.describeTip(created));
            }
            return add(player.connection(), SILVER, cost);
        });
        String snapshotId = manualSnapshotWhenReleased(pid, "guild").get("snapshotId").asText();
        online(player -> {
            donateSilver(bot(player));
            return null;
        });
        awaitPersisted(pid, snapshotId, SILVER, silver - cost);

        JsonNode refused = awaitJob(rollback(pid, snapshotId, "reject", nextApprovalId()).get("jobId").asText());
        awaitPersisted(pid, snapshotId, SILVER, silver - cost);
        report.check("rejected".equals(refused.get("status").asText())
                        && "rollback_guild_divergence".equals(refused.get("resultCode").asText())
                        && refused.get("divergenceRows").asLong() >= 1 && refused.get("unprovablePlayers").asLong() == 0,
                "快照之后捐献过：回档 REJECTED rollback_guild_divergence，银两没动", "status=" + refused.get("status").asText()
                        + " code=" + refused.get("resultCode").asText() + " divergenceRows=" + refused.get("divergenceRows")
                        + " unprovablePlayers=" + refused.get("unprovablePlayers"), REF);

        ObjectNode position = rollbackBody(json, pid, snapshotId, null, "reject", false);
        position.putArray("sections").add("position");
        JsonNode moved = awaitJob(submitRollback(position, nextApprovalId()).get("jobId").asText());
        awaitPersisted(pid, snapshotId, SILVER, silver - cost);
        report.check("succeeded".equals(moved.get("status").asText()) && moved.get("divergenceRows").asLong() == 0
                        && !eventTypes(moved).contains("ACCEPTED"), "同一份快照只回位置：钱物不动，不用放行就写成，银两没动",
                "status=" + moved.get("status").asText() + " code=" + moved.get("resultCode").asText() + " events="
                        + eventTypes(moved), REF);

        ObjectNode accept = rollbackBody(json, pid, snapshotId, null, "reject", false).put("acceptDivergence", true);
        JsonNode forced = awaitJob(submitRollback(accept, nextApprovalId()).get("jobId").asText());
        report.check("succeeded".equals(forced.get("status").asText()) && forced.get("acceptedDivergence").asBoolean()
                        && eventTypes(forced).contains("ACCEPTED"), "带原因放行（acceptDivergence）：作业 SUCCEEDED，留有 ACCEPTED 事件",
                "status=" + forced.get("status").asText() + " code=" + forced.get("resultCode").asText() + " events="
                        + eventTypes(forced), REF);
        long[] after = online(player -> {
            GuildScenario.Bot bot = bot(player);
            long funds = bot.call(getPlayerGuild, GetPlayerGuildRequest.getDefaultInstance(), GetPlayerGuildResponse.parser())
                    .getGuild().getFunds();
            long balance = balance(player.connection(), SILVER);
            bot.call(disbandGuild, DisbandGuildRequest.getDefaultInstance(), DisbandGuildResponse.parser());
            return new long[] {balance, funds};
        });
        report.check(after[0] == silver && after[1] == GuildEconomyScenario.DONATE_SILVER.fundsGain(),
                "放行后重登：银两回到捐献之前，帮会资金不退", "银两=" + after[0] + "（期望 " + silver + "）帮会资金=" + after[1], REF);
        awaitPersisted(pid, snapshotId, SILVER, silver);
    }

    /** 捐一笔银两并等它入账：没有当场终结就轮询捐献页，等 game-guild 的重投循环落定。 */
    private void donateSilver(GuildScenario.Bot bot) throws RobotException {
        DonateToGuildResponse response = bot.call(donate, DonateToGuildRequest.newBuilder()
                .setDonateId(GuildEconomyScenario.DONATE_SILVER.id()).build(), DonateToGuildResponse.parser());
        if (GuildScenario.tipOf(response) != 0) {
            throw new RobotException("捐献银两失败：" + GuildScenario.describeTip(response));
        }
        GuildDonationView donation = response.getDonation();
        long opId = donation.getOpId();
        long deadline = System.nanoTime() + GuildEconomyScenario.SETTLE_TIMEOUT.toNanos();
        while (donation.getStatus() != GuildAssetOrderStatus.GUILD_ASSET_ORDER_STATUS_APPLIED) {
            if (System.nanoTime() > deadline) {
                throw new RobotException("捐献 op " + Long.toUnsignedString(opId) + " 没有入账，停在 " + donation.getStatus()
                        + " reason=" + donation.getReasonTipId());
            }
            sleep(GuildEconomyScenario.SETTLE_POLL);
            GetGuildDonateOptionsResponse page = bot.call(donateOptions, GetGuildDonateOptionsRequest.getDefaultInstance(),
                    GetGuildDonateOptionsResponse.parser());
            donation = page.getRecentResultsList().stream().filter(v -> v.getOpId() == opId).findFirst().orElse(donation);
        }
    }

    private GuildScenario.Bot bot(EnteredPlayer player) {
        return new GuildScenario.Bot("A", player, requestTimeout);
    }

    // ------------------------------------------------------------------ 9 批量回收

    /** 发一笔再收回来：流水随存档落库 → 试跑选中它 → 执行扣掉；同一笔只收一次，收完再回档要被拦下。 */
    private void batchRecall(CheckReport report, long pid) throws RobotException {
        long since = System.currentTimeMillis() - CLOCK_SLACK_MS;
        long before = online(player -> add(player.connection(), DIAMOND, 400)) - 400;
        ObjectNode request = recallBody(json, pid, since, System.currentTimeMillis() + CLOCK_SLACK_MS);
        JsonNode plan = recallPreviewWhenIngested(request);
        report.check(plan.at("/totals/rows").asInt() == 1 && "400".equals(plan.at("/totals/owed").asText())
                        && "0".equals(plan.at("/totals/estimatedShortfall").asText()),
                "批量回收试跑：流水已落齐，选中的只有刚发的那 400", "totals=" + plan.path("totals"), REF);

        String approvalId = nextApprovalId();
        JsonNode job = awaitJob(send("POST", "/admin/recalls", approved(recallExecution(request, plan), approvalId).toString(),
                approvalId, 202).get("jobId").asText());
        JsonNode detail = get("/admin/ops-jobs/" + job.get("jobId").asText() + "/players").get(0);
        long after = online(player -> diamond(player.connection()));
        report.check("succeeded".equals(job.get("status").asText()) && "RECALLED".equals(detail.get("outcome").asText())
                        && after == before, "批量回收：作业 SUCCEEDED、明细 RECALLED，重登钻石少了那 400", "status=" + job.get("status").asText()
                        + " code=" + job.get("resultCode").asText() + " outcome=" + detail.get("outcome").asText() + " 钻石=" + after
                        + "（期望 " + before + "）", REF);

        String repeatApproval = nextApprovalId();
        HttpResponse<String> repeat = exchange("POST", "/admin/recalls",
                approved(recallExecution(request, recallPreviewWhenIngested(request)), repeatApproval).toString(), repeatApproval);
        report.check(repeat.statusCode() == 422 && "empty_recall_plan".equals(parse(repeat.body()).path("code").asText()),
                "同一笔流水再收一次：422 empty_recall_plan", repeat.statusCode() + " " + repeat.body(), REF);

        // 上一步刚捐过款，不放行分歧的话先被帮会检查拦下，看不到回收逆转
        ObjectNode restore = rollbackBody(json, pid, detail.get("preSnapshotId").asText(), null, "reject", false)
                .put("acceptDivergence", true);
        JsonNode refused = awaitJob(submitRollback(restore, nextApprovalId()).get("jobId").asText());
        report.check("rejected".equals(refused.get("status").asText()) && "recall_reversal".equals(refused.get("resultCode").asText()),
                "回档到回收之前：REJECTED recall_reversal", "status=" + refused.get("status").asText() + " code="
                        + refused.get("resultCode").asText(), REF);
    }

    /** 试跑（同步、只读），直到窗口里的流水都落了库。窗口结束后要等满 game-data 的 {@code ingest-slack}：缺省 6 分钟，本机切片 5 s。 */
    private JsonNode recallPreviewWhenIngested(ObjectNode request) throws RobotException {
        long deadline = System.nanoTime() + LANDING_TIMEOUT.toNanos();
        while (true) {
            JsonNode plan = send("POST", "/admin/recalls", request.toString(), null, 200);
            if (plan.path("ingestComplete").asBoolean()) {
                return plan;
            }
            if (System.nanoTime() > deadline) {
                throw new RobotException("回收窗口的流水 " + LANDING_TIMEOUT.toSeconds() + " s 内没有落齐（本机要设 GAME_DATA_RECALL_INGEST_SLACK=5s）："
                        + plan.path("ingestReason").asText() + " " + plan.path("ingestDetail"));
            }
            sleep(Duration.ofSeconds(1));
        }
    }

    /** 收回一名玩家在 {@code [sinceMs, untilMs)} 里由 GM 发的钻石；缺省就是试跑。 */
    static ObjectNode recallBody(ObjectMapper json, long pid, long sinceMs, long untilMs) {
        ObjectNode body = json.createObjectNode();
        body.putArray("players").add(Long.toUnsignedString(pid));
        body.put("kind", "currency");
        body.put("currencyType", DIAMOND);
        body.put("sinceMs", sinceMs);
        body.put("untilMs", untilMs);
        body.putArray("reasons").add(REASON_GM_GRANT);
        body.put("reason", "robot 回收演练");
        return body;
    }

    /** 照试跑看过的那份计划执行。 */
    static ObjectNode recallExecution(ObjectNode request, JsonNode plan) {
        return request.deepCopy().put("dryRun", false).put("planDigest", plan.path("planDigest").asText());
    }

    // ------------------------------------------------------------------ 10、11 整区

    private void zoneSnapshotAndRollback(CheckReport report, long pid) throws RobotException {
        String zone = "/admin/zones/" + Integer.toUnsignedString(zoneId);
        JsonNode config = get(zone);
        if (config.path("manual_status").asInt(-1) != 0) {
            report.fail("整区快照与回档", "本区不是开放态，有人在维护，没有动它：" + config, REF);
            return;
        }
        // ---------------------------------------------------------------- 10 维护前快照；没进维护不许整区回档
        ObjectNode body = json.createObjectNode();
        body.putArray("zones").add(Integer.toUnsignedLong(zoneId));
        body.put("reason", "robot 维护前快照演练");
        JsonNode shot = awaitJob(send("POST", "/admin/zone-snapshots", body.toString(), "robot-rb-" + runTag + "-zone-snapshot",
                202).get("jobId").asText(), ZONE_JOB_TIMEOUT);
        JsonNode mine = get("/admin/player-snapshots?player=" + Long.toUnsignedString(pid)
                + "&cause=PRE_MAINTENANCE&order=desc&limit=1").path(0);
        String snapshotId = mine.path("snapshotId").asText("0");
        List<String> differences = assetDifferences(diff(pid, snapshotId));
        report.check("succeeded".equals(shot.get("status").asText()) && differences.isEmpty()
                        && mine.path("note").asText().endsWith("job:" + shot.get("jobId").asText()),
                "整区维护前快照：作业 SUCCEEDED，本人那份与已落盘状态没有资产差异、备注带作业号", "status="
                        + shot.get("status").asText() + " summary=" + shot.get("summary") + " note=" + mine.path("note").asText()
                        + " 差异=" + differences, REF);
        // 目标时刻取作业收尾的时刻：全区每个人都有一份内容不晚于它的快照，此后没动过的人写回的就是原样
        long target = shot.get("finishedMs").asLong();
        JsonNode plan = dryRunWhenOldEnough(zoneRollbackBody(json, zoneId, target, true));
        report.check(plan.at("/plan/planned").asInt() >= 1 && "OPEN".equals(plan.at("/zones/0/status").asText()),
                "整区回档预演：不要求维护态，列出计划人数与区服状态", "plan=" + plan.path("plan") + " zones=" + plan.path("zones"), REF);
        ObjectNode execute = zoneRollbackBody(json, zoneId, target, false);
        String openApproval = nextApprovalId();
        HttpResponse<String> open = exchange("POST", "/admin/rollbacks", approved(execute, openApproval).toString(), openApproval);
        report.check(open.statusCode() == 409 && "zone_open".equals(parse(open.body()).path("code").asText()),
                "区服没进维护：整区回档 409 zone_open", open.statusCode() + " " + open.body(), REF);
        if (!wholeZone) {
            report.note("整区回档没有真跑（会把本区置维护并踢下全部在线玩家），加 --slow 才跑");
            return;
        }

        // ---------------------------------------------------------------- 11 真跑
        long before = online(player -> add(player.connection(), DIAMOND, 200)) - 200;
        awaitPersisted(pid, snapshotId, DIAMOND, before + 200);
        // Ctrl-C / kill 不走 finally，只走关闭钩子：区服留在维护态，之后每个场景都进不去
        Thread reopen = new Thread(() -> {
            try {
                send("POST", zone + "/open", "{}", null, 200);
            } catch (RobotException e) {
                System.err.println("rollback 场景：重新开放区服失败，请手动 POST " + zone + "/open: " + e);
            }
        }, "rollback-scenario-reopen");
        Runtime.getRuntime().addShutdownHook(reopen);
        JsonNode job;
        try {
            send("POST", zone + "/maintenance", "{\"maintenance_msg\":\"robot 整区回档演练\"}", null, 200);
            job = awaitJob(submitRollback(execute, nextApprovalId()).get("jobId").asText(), ZONE_JOB_TIMEOUT);
        } finally {
            reopen.run();
            Runtime.getRuntime().removeShutdownHook(reopen);
        }
        List<String> left = assetDifferences(diff(pid, snapshotId));
        report.check("succeeded".equals(job.get("status").asText()) && left.isEmpty(),
                "整区回档：作业 SUCCEEDED，本人回到维护前快照", "status=" + job.get("status").asText() + " code="
                        + job.get("resultCode").asText() + " players=" + job.get("playersAffected") + " 差异=" + left, REF);
        awaitZoneOpen();
        long after = online(player -> balance(player.connection(), DIAMOND));
        report.check(after == before, "开服后重登：钻石不含快照之后加的 200", "钻石=" + after + "（期望 " + before + "）", REF);
    }

    /**
     * 整区回档的请求体：只能按时刻，在线的一律踢。区里的账号近期可能动过帮会资产、被回收过，演练一律放行——目标时刻就在刚才，写回的是原样。
     */
    static ObjectNode zoneRollbackBody(ObjectMapper json, int zoneId, long targetTimeMs, boolean dryRun) {
        ObjectNode body = json.createObjectNode();
        body.put("scope", "zones");
        body.putArray("zones").add(Integer.toUnsignedLong(zoneId));
        body.put("targetTimeMs", targetTimeMs);
        body.put("acceptDivergence", true);
        body.put("acceptRecallReversal", true);
        body.put("reason", "robot 整区回档演练");
        if (dryRun) {
            body.put("dryRun", true);
        }
        return body;
    }

    private void awaitZoneOpen() throws RobotException {
        long deadline = System.nanoTime() + ZONE_OPEN_TIMEOUT.toNanos();
        JsonNode list = null;
        while (System.nanoTime() < deadline) {
            list = gateway.get("/api/server-list");
            for (JsonNode zone : list.path("zones")) {
                if (zone.path("zone_id").asLong() == Integer.toUnsignedLong(zoneId) && "OPEN".equals(zone.path("status").asText())) {
                    return;
                }
            }
            sleep(Duration.ofMillis(300));
        }
        throw new RobotException("重新开放之后 " + ZONE_OPEN_TIMEOUT.toSeconds() + " s 内区服列表没有显示 OPEN：" + list);
    }

    // ------------------------------------------------------------------ 游戏内

    /** 进游戏做一件事再正常下线；中途失败也关掉连接。 */
    private <T> T online(OnlineStep<T> step) throws RobotException {
        EnteredPlayer player = flow.enter(account, new Timings());
        try {
            T result = step.run(player);
            leave(player);
            return result;
        } finally {
            player.connection().close();
        }
    }

    private void leave(EnteredPlayer player) throws RobotException {
        player.connection().send(leaveGame, LeaveGameRequest.getDefaultInstance());
        sleep(Duration.ofMillis(200));
        player.connection().close();
    }

    private long add(GameConnection c, long amount) throws RobotException {
        return add(c, DIAMOND, amount);
    }

    private long add(GameConnection c, int currencyType, long amount) throws RobotException {
        sleep(CALL_SPACING);
        GmAddCurrencyResponse r = c.call(gmAdd, GmAddCurrencyRequest.newBuilder().setCurrencyType(currencyType)
                .setAmount(amount).build(), GmAddCurrencyResponse.parser(), requestTimeout);
        if (r.getErrorMessage().getId() != 0) {
            throw new RobotException("GM 加货币 " + currencyType + " × " + amount + " 失败：tip=" + r.getErrorMessage().getId());
        }
        return r.getBalanceAfter();
    }

    private long diamond(GameConnection c) throws RobotException {
        return balance(c, DIAMOND);
    }

    private long balance(GameConnection c, int currencyType) throws RobotException {
        sleep(CALL_SPACING);
        GetCurrencyListResponse r = c.call(getCurrencyList, GetCurrencyListRequest.getDefaultInstance(),
                GetCurrencyListResponse.parser(), requestTimeout);
        List<Long> values = r.getCurrency().getValuesList();
        return values.size() > currencyType ? values.get(currencyType) : 0;
    }

    private static void requireBalance(String step, long actual, long expected) throws RobotException {
        if (actual != expected) {
            throw new RobotException(step + "：期望余额 " + expected + "，实际 " + actual);
        }
    }

    private static int tipId(Received r) {
        TipInfoMessage tip = r.parseOrNull(TipInfoMessage.parser());
        return tip == null ? -1 : tip.getId();
    }

    // ------------------------------------------------------------------ 运维接口

    /** 拍手工快照，直到快照里归属已释放（scene 的离场写回已提交）；每次新幂等键（{@code label} 区分同一轮里的几份）。 */
    private JsonNode manualSnapshotWhenReleased(long pid, String label) throws RobotException {
        long deadline = System.nanoTime() + LANDING_TIMEOUT.toNanos();
        for (int attempt = 1; ; attempt++) {
            ObjectNode body = json.createObjectNode();
            body.put("player", Long.toUnsignedString(pid));
            body.put("cause", "GM_MANUAL");
            body.put("note", "robot rollback 场景的回档点");
            body.put("reason", "robot 回档演练");
            JsonNode r = send("POST", "/admin/player-snapshots", body.toString(),
                    "robot-rb-" + runTag + "-" + label + "-" + attempt, 200);
            if (r.get("ownerReleased").asBoolean() || System.nanoTime() > deadline) {
                return r;
            }
            sleep(Duration.ofMillis(500));
        }
    }

    /** 等已落盘的这种货币到 {@code expected} 且归属已释放（差异接口的「当前」= 已落盘状态）。 */
    private void awaitPersisted(long pid, String snapshotId, int currencyType, long expected) throws RobotException {
        long deadline = System.nanoTime() + LANDING_TIMEOUT.toNanos();
        JsonNode diff = null;
        while (System.nanoTime() < deadline) {
            diff = get("/admin/players/" + Long.toUnsignedString(pid) + "/snapshot-diff?snapshot=" + snapshotId);
            JsonNode row = diff.at("/currency/balances/" + currencyType);
            if (diff.at("/current/ownerReleased").asBoolean() && Long.toString(expected).equals(row.path("current").asText())) {
                return;
            }
            sleep(Duration.ofMillis(500));
        }
        throw new RobotException("下线后 " + LANDING_TIMEOUT.toSeconds() + " s 内已落盘的货币 " + currencyType + " 没到 " + expected
                + "：" + diff);
    }

    private JsonNode rollback(long pid, String snapshotId, String ifOnline, String approvalId) throws RobotException {
        return submitRollback(rollbackBody(json, pid, snapshotId, null, ifOnline, false), approvalId);
    }

    private JsonNode submitRollback(ObjectNode request, String approvalId) throws RobotException {
        return send("POST", "/admin/rollbacks", approved(request, approvalId).toString(), approvalId, 202);
    }

    private String nextApprovalId() {
        return Long.toString(++lastApprovalId);
    }

    /** 带上双人复核的批准记录。真跑回档要第二个人批准，而且批准单号就是幂等键（一张单只执行一次），所以这里的幂等键都是十进制数。 */
    static ObjectNode approved(ObjectNode request, String approvalId) {
        ObjectNode out = request.deepCopy();
        out.putObject("approval").put("approvalId", approvalId).put("proposer", OPERATOR).put("approver", "game-robot-lead")
                .put("approvedAtMs", System.currentTimeMillis());
        return out;
    }

    /**
     * 单人回档的请求体（{@code POST /admin/rollbacks}；字段名同 game-data 的 {@code RollbackRequest.Body}）：{@code snapshotId}（按号）与
     * {@code targetTimeMs}（按时刻，该时刻之前最近的一份）二选一；玩家号、快照号是十进制字符串（uint64）。
     */
    static ObjectNode rollbackBody(ObjectMapper json, long pid, String snapshotId, Long targetTimeMs, String ifOnline,
                                   boolean dryRun) {
        if ((snapshotId == null) == (targetTimeMs == null)) {
            throw new IllegalArgumentException("snapshotId 与 targetTimeMs 二选一");
        }
        ObjectNode body = json.createObjectNode();
        body.put("scope", "players");
        body.putArray("players").add(Long.toUnsignedString(pid));
        if (snapshotId != null) {
            body.put("snapshotId", snapshotId);
        } else {
            body.put("targetTimeMs", targetTimeMs.longValue());
        }
        body.put("ifOnline", ifOnline);
        body.put("reason", "robot 回档演练（" + ifOnline + (dryRun ? "，预演" : "") + "）");
        if (dryRun) {
            body.put("dryRun", true);
        }
        return body;
    }

    private JsonNode diff(long pid, String snapshotId) throws RobotException {
        return get("/admin/players/" + Long.toUnsignedString(pid) + "/snapshot-diff?snapshot=" + snapshotId);
    }

    /** 轮询快照列表，直到出现内容时刻不早于 {@code sinceMs} 的 LOGOUT 快照（scene 在离场时拍、经 Kafka 落库）。 */
    private JsonNode awaitLogoutSnapshot(long pid, long sinceMs) throws RobotException {
        long deadline = System.nanoTime() + LANDING_TIMEOUT.toNanos();
        JsonNode list = null;
        while (System.nanoTime() < deadline) {
            list = get("/admin/player-snapshots?player=" + Long.toUnsignedString(pid) + "&cause=LOGOUT&order=desc&limit=5");
            Optional<JsonNode> found = newestAtOrAfter(list, sinceMs);
            if (found.isPresent()) {
                return found.get();
            }
            sleep(Duration.ofMillis(500));
        }
        throw new RobotException("离场后 " + LANDING_TIMEOUT.toSeconds() + " s 内没有等到 LOGOUT 快照落库（Kafka 审计链路在跑吗？）"
                + "：最近的 LOGOUT 快照 " + list);
    }

    /**
     * 按时刻回档的预演（同步、只读、不要幂等键）。目标时刻必须早于现在 game-data 的 {@code min-target-age}（robot 不知道它配了多少，
     * 本机切片是 5 s）：回 400 就隔 1 s 再试，直到通过或超时。
     */
    private JsonNode dryRunWhenOldEnough(ObjectNode request) throws RobotException {
        String body = request.toString();
        long deadline = System.nanoTime() + TARGET_AGE_TIMEOUT.toNanos();
        HttpResponse<String> last;
        while (true) {
            last = exchange("POST", "/admin/rollbacks", body, null);
            if (last.statusCode() == 200) {
                return parse(last.body());
            }
            if (last.statusCode() != 400 || System.nanoTime() > deadline) {
                throw new RobotException("按 targetTimeMs=" + request.path("targetTimeMs").asLong() + " 预演回档返回 " + last.statusCode()
                        + "（400 一般是目标时刻距现在不足 game-data 的 min-target-age，已等 " + TARGET_AGE_TIMEOUT.toSeconds()
                        + " s 内重试）：" + last.body());
            }
            sleep(Duration.ofSeconds(1));
        }
    }

    /** 轮询作业直到出现某类事件；作业已终结仍没有、或超时，返回 false。 */
    private boolean awaitEvent(String jobId, String type) throws RobotException {
        long deadline = System.nanoTime() + LANDING_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            JsonNode job = get("/admin/ops-jobs/" + jobId);
            for (JsonNode e : job.path("events")) {
                if (type.equals(e.path("type").asText())) {
                    return true;
                }
            }
            String status = job.get("status").asText();
            if (!"queued".equals(status) && !"running".equals(status)) {
                return false;
            }
            sleep(Duration.ofMillis(200));
        }
        return false;
    }

    // ------------------------------------------------------------------ 纯函数（有单测）

    /** 一条连接上第一条受理的 EnterGame 应答到它之后第一条 79 隔了多少毫秒；没有受理过，或之后没有 79，为 -1。 */
    static long millisFromAcceptedToScene(List<Received> log, int enterGameMessageId, int enterSceneMessageId) {
        Received accepted = null;
        for (Received r : log) {
            if (accepted == null) {
                if (r.messageId() == enterGameMessageId && r.requestId() != 0 && r.envelopeTipId() == 0) {
                    EnterGameResponse response = r.parseOrNull(EnterGameResponse.parser());
                    accepted = response == null || response.hasErrorMessage() ? null : r;
                }
            } else if (r.messageId() == enterSceneMessageId) {
                return (r.receivedNanos() - accepted.receivedNanos()) / 1_000_000;
            }
        }
        return -1;
    }

    /**
     * 差异接口（{@code GET /admin/players/{id}/snapshot-diff}）应答里的<b>资产</b>差异：余额有变的币种、物品（按配置聚合 / 只在一边 /
     * 堆叠变化）、宝宝。没有差异返回空；应答缺这几段也算差异（形状变了不能悄悄当成「无差异」）。
     */
    static List<String> assetDifferences(JsonNode diff) {
        List<String> out = new ArrayList<>();
        JsonNode balances = diff.path("currency").path("balances");
        JsonNode items = diff.path("items");
        JsonNode pets = diff.path("pets");
        if (!balances.isArray() || !items.isObject() || !pets.isObject()) {
            out.add("差异应答缺 currency.balances / items / pets：" + diff);
            return out;
        }
        for (JsonNode row : balances) {
            if (!"0".equals(row.path("delta").asText())) {
                out.add("货币 " + row.path("currencyType").asText() + "：快照 " + row.path("snapshot").asText() + " → 现在 "
                        + row.path("current").asText());
            }
        }
        for (String list : List.of("byConfig", "onlyInSnapshot", "onlyInCurrent", "stackChanged")) {
            if (!items.path(list).isArray()) {
                out.add("差异应答缺 items." + list);
            } else if (!items.path(list).isEmpty()) {
                out.add("物品 " + list + "：" + items.path(list));
            }
        }
        for (String list : List.of("onlyInSnapshot", "onlyInCurrent", "changed")) {
            if (!pets.path(list).isArray()) {
                out.add("差异应答缺 pets." + list);
            } else if (!pets.path(list).isEmpty()) {
                out.add("宝宝 " + list + "：" + pets.path(list));
            }
        }
        return out;
    }

    /** 快照元数据列表里内容时刻（{@code timeMs}）不早于 {@code sinceMs} 的最新一份（同毫秒取号大的）；没有为空。 */
    static Optional<JsonNode> newestAtOrAfter(JsonNode snapshots, long sinceMs) {
        JsonNode best = null;
        for (JsonNode s : snapshots) {
            long t = s.path("timeMs").asLong(Long.MIN_VALUE);
            if (t < sinceMs) {
                continue;
            }
            if (best == null || t > best.path("timeMs").asLong() || (t == best.path("timeMs").asLong()
                    && Long.compareUnsigned(Long.parseUnsignedLong(s.path("snapshotId").asText("0")),
                    Long.parseUnsignedLong(best.path("snapshotId").asText("0"))) > 0)) {
                best = s;
            }
        }
        return Optional.ofNullable(best);
    }

    private JsonNode awaitJob(String jobId) throws RobotException {
        return awaitJob(jobId, JOB_TIMEOUT);
    }

    /** 轮询作业直到终态。 */
    private JsonNode awaitJob(String jobId, Duration timeout) throws RobotException {
        long deadline = System.nanoTime() + timeout.toNanos();
        JsonNode job = null;
        while (System.nanoTime() < deadline) {
            job = get("/admin/ops-jobs/" + jobId);
            String status = job.get("status").asText();
            if (!"queued".equals(status) && !"running".equals(status)) {
                return job;
            }
            sleep(Duration.ofMillis(500));
        }
        throw new RobotException("作业 " + jobId + " 在 " + timeout.toSeconds() + " s 内没有终结：" + job);
    }

    private static String eventTypes(JsonNode job) {
        StringBuilder out = new StringBuilder();
        for (JsonNode e : job.path("events")) {
            if (!out.isEmpty()) {
                out.append(',');
            }
            out.append(e.get("type").asText());
        }
        return out.toString();
    }

    private JsonNode get(String pathAndQuery) throws RobotException {
        return send("GET", pathAndQuery, null, null, 200);
    }

    private JsonNode send(String method, String pathAndQuery, String body, String idempotencyKey, int expected)
            throws RobotException {
        HttpResponse<String> response = exchange(method, pathAndQuery, body, idempotencyKey);
        if (response.statusCode() != expected) {
            throw new RobotException("game-data " + method + " " + pathAndQuery + " 返回 " + response.statusCode()
                    + "（期望 " + expected + "）：" + response.body());
        }
        return parse(response.body());
    }

    private JsonNode parse(String body) throws RobotException {
        try {
            return json.readTree(body);
        } catch (IOException e) {
            throw new RobotException("game-data 的应答不是 JSON：" + body, e);
        }
    }

    /** 发一次请求，原样返回状态码与应答体（调用方自己判状态码）。 */
    private HttpResponse<String> exchange(String method, String pathAndQuery, String body, String idempotencyKey)
            throws RobotException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(dataUrl + pathAndQuery)).timeout(requestTimeout)
                .header("X-Game-Admin-Token", adminToken).header("X-Game-Operator", OPERATOR);
        if (idempotencyKey != null) {
            b.header("Idempotency-Key", idempotencyKey);
        }
        if (body != null) {
            b.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        try {
            return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new RobotException("调用 game-data 运维接口失败：" + e, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RobotException("等待 game-data 被中断", e);
        }
    }

    private static void sleep(Duration duration) throws RobotException {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RobotException("等待被中断", e);
        }
    }
}
