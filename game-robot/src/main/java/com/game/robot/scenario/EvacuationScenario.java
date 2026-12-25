package com.game.robot.scenario;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.game.contract.MessageIdRegistry;
import com.game.proto.ActorCreateS2C;
import com.game.proto.EnterSceneS2C;
import com.game.proto.GetCurrencyListRequest;
import com.game.proto.GetCurrencyListResponse;
import com.game.proto.SceneInfoComp;
import com.game.robot.RobotOptions;
import com.game.robot.client.AdminClient;
import com.game.robot.client.GameConnection;
import com.game.robot.client.MessageIds;
import com.game.robot.client.Received;
import com.game.robot.client.RobotException;
import com.game.robot.flow.PlayerFlow;
import com.game.table.SceneErrorTip;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * 场景节点疏散与节点丢失（scene-drain-spec §11.6）。A、B 放到要出事的节点上，C 在同一张图的另一个节点上看着：
 * <ul>
 *   <li>{@code evacuate}：运维疏散那个节点——A、B 不断线、没有 23，各收到一条不是自己发起的 79 换到别的节点，接着玩；
 *       疏散期间的新号不落上去；撤销之后它重新接人；</li>
 *   <li>{@code evacuate-nowhere}：全区的节点都疏散（最后一台要带 force）——没有去处的人留在原地，撤销之后恢复；</li>
 *   <li>{@code evacuate-shutdown}：那个节点由外部正常停机——停之前先把 A、B 送走，客户端看到的同 {@code evacuate}；</li>
 *   <li>{@code node-loss}：那个节点由外部强杀——A、B 收到 23 {1003} 后被断开，重登落到幸存节点的同一张图。</li>
 * </ul>
 * 后两个由 {@code tools/local/fault-drill.sh} 编排：人落好位就把节点号写进状态文件，然后等外部动手；本类不停也不杀任何进程。
 *
 * <p>谁在哪个节点上按运维接口给的频道表认（scene_id → 节点），不靠「同图不同 scene_id」推断。区里已经有节点在疏散时整个不跑、
 * 一个字都不写；自己打的标记在结束时（含中途失败、Ctrl-C）撤掉。
 */
public final class EvacuationScenario {

    private static final String REF = "scene-drain-spec §11.6";
    private static final int ALREADY_HERE = SceneErrorTip.scene_error.kEnterSceneYouInCurrentScene_VALUE;

    /** 疏散开始到人换好节点的上限（§11.6）：节点每秒读一次标记，之后就是一次跨节点换场景。 */
    private static final Duration RELOCATE_TIMEOUT = Duration.ofSeconds(10);
    /** 状态文件写出之后等外部停掉 / 杀掉节点的上限。 */
    private static final Duration EXTERNAL_TIMEOUT = Duration.ofMinutes(3);
    /** 被强杀的节点上的人重登进场的上限（§11.6）：归属租约 30 秒，另留排队与进场。登录流程等 79 至少要给这么久。 */
    public static final Duration REENTER_TIMEOUT = Duration.ofSeconds(40);
    /** 没有去处时看这么久：节点每秒读一次标记、迁移失败 1 秒后起重试，够它试好几轮。 */
    private static final Duration STAY_WINDOW = Duration.ofSeconds(8);
    /** 等节点目录（5 秒发布一次）与频道规划（5 秒一拍）跟上。 */
    private static final Duration DIRECTORY_TIMEOUT = Duration.ofSeconds(60);

    private final SceneMoves moves;
    private final AdminClient admin;
    private final RobotOptions options;
    private final Path stateFile;
    private final int getCurrencyList;
    private final CheckReport report = new CheckReport();
    /** 本次打过标记、还没撤掉的节点。 */
    private final Set<Integer> marked = ConcurrentHashMap.newKeySet();

    /**
     * @param flow      等 79 的上限不小于 {@link #REENTER_TIMEOUT}
     * @param stateFile 只有 {@code evacuate-shutdown} 与 {@code node-loss} 用：一行 JSON，{@code node_id} = 该停 / 该杀的节点
     */
    public EvacuationScenario(PlayerFlow flow, MessageIds ids, MessageIdRegistry registry, AdminClient admin, RobotOptions options,
                              Path stateFile) {
        this.moves = new SceneMoves(flow, ids, registry, options.requestTimeout(), options.observeTimeout());
        this.admin = admin;
        this.options = options;
        this.stateFile = stateFile;
        this.getCurrencyList = registry.requireId("SceneCurrencyClientPlayer", "GetCurrencyList");
    }

    public static String accountName(String prefix, String runTag, int index) {
        return prefix + "ev" + runTag + "_" + index;
    }

    public String firstAccount() {
        return account(1);
    }

    public CheckReport run() {
        if (!admin.hasToken()) {
            report.fail("缺运维令牌", "设 GAME_ADMIN_TOKEN 或在仓库根目录放 run/game-admin-token（start-slice.sh 会生成）", REF);
            return report;
        }
        Thread hook = new Thread(this::clearMarks, "evacuation-scenario-clear");
        Runtime.getRuntime().addShutdownHook(hook);
        try {
            switch (options.scenario()) {
                case EVACUATE -> evacuate();
                case EVACUATE_NOWHERE -> nowhere();
                case EVACUATE_SHUTDOWN -> shutdown();
                case NODE_LOSS -> nodeLoss();
                default -> throw new IllegalArgumentException("不是疏散类子命令：" + options.scenario());
            }
        } catch (RobotException | RuntimeException e) {
            report.fail("流程中断", e.toString(), REF);
        } finally {
            clearMarks();
            moves.closeAll();
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException e) {
                // 已经在关闭中：钩子会跑
            }
        }
        return report;
    }

    // ------------------------------------------------------------------ 四个子命令

    private void evacuate() throws RobotException {
        Cast cast = place();
        int target = cast.target();
        int markA = cast.a().connection().inbox().size();
        int markB = cast.b().connection().inbox().size();
        int markC = cast.c().connection().inbox().size();

        JsonNode result = mark(target, false);
        report.check(result.path("marked").asBoolean() && result.path("evacuating_since").asLong() > 0,
                "给节点 " + target + " 打上疏散标记", result.toString(), REF);
        ProbeBot a = relocated(cast.a(), markA, target, RELOCATE_TIMEOUT);
        ProbeBot b = relocated(cast.b(), markB, target, RELOCATE_TIMEOUT);
        seenBy(cast.c(), markC, a);
        seenBy(cast.c(), markC, b);
        playOn(a, cast.c());

        ProbeBot d = moves.login(account(4), "D");
        int landed = awaitNodeOf(d.scene().getSceneId());
        report.check(landed != 0 && landed != target, "疏散期间新登录的 D 不落节点 " + target, "D 在节点 " + landed, REF);
        JsonNode emptied = awaitNodes(nodes -> node(nodes, target).path("evacuated").asBoolean(), DIRECTORY_TIMEOUT);
        report.check(emptied != null, "运维接口显示节点 " + target + " 已疏散完（evacuated=true）",
                String.valueOf(node(nodes(), target)), REF);

        clear(target);
        JsonNode back = awaitNodes(nodes -> hosts(nodes, cast.map()).contains(target), DIRECTORY_TIMEOUT);
        report.check(back != null, "撤销之后节点 " + target + " 拿回这张图的频道", String.valueOf(node(nodes(), target)), REF);
        if (back != null) {
            // D 没主动切过线，不受切线冷却影响
            moveTo(d, target, cast.map());
            report.pass("撤销之后节点 " + target + " 重新接人", "D 从节点 " + landed + " 换了过去", REF);
        }
    }

    private void nowhere() throws RobotException {
        JsonNode nodes = idleNodes();
        ProbeBot a = moves.login(account(1), "A");
        int map = a.scene().getSceneConfigId();
        int last = awaitNodeOf(a.scene().getSceneId());
        for (JsonNode node : nodes) {
            if (node.path("node_id").asInt() != last) {
                mark(node.path("node_id").asInt(), false);
            }
        }
        try {
            report.fail("最后一台不带 force 打标记被拒（409）", "竟然打上了：" + mark(last, false), REF);
        } catch (RobotException e) {
            report.check(e.getMessage().contains("返回 409"), "最后一台不带 force 打标记被拒（409）", e.getMessage(), REF);
        }
        GameConnection connection = a.connection();
        int mark = connection.inbox().size();
        JsonNode forced = mark(last, true);
        report.check(forced.path("marked").asBoolean(), "带 force 给最后一台打上标记", forced.toString(), REF);
        connection.await(mark, r -> r.messageId() == moves.ids().notifyEnterScene() || r.messageId() == moves.ids().sendTip(), STAY_WINDOW);
        moves.flow().listSkills(a.player());
        long enters = CrossNodeScenario.countOf(connection.inbox().snapshot(mark), moves.ids().notifyEnterScene());
        List<Integer> tips = moves.tipsSince(connection, mark);
        report.check(enters == 0 && tips.isEmpty() && connection.isOpen(), "没有去处：A 留在原地、没有 23、没有断线，77 照常应答",
                STAY_WINDOW.toSeconds() + " 秒内 79 " + enters + " 条，23 " + tips, REF);

        for (JsonNode node : nodes) {
            clear(node.path("node_id").asInt());
        }
        JsonNode back = awaitNodes(now -> evacuating(now).isEmpty() && !hosts(now, map).isEmpty(), DIRECTORY_TIMEOUT);
        report.check(back != null, "撤销之后没有节点还在疏散，这张图有频道接客", nodes().toString(), REF);
        ProbeBot fresh = moves.login(account(2), "B");
        report.pass("撤销之后新号照常进场", CrossNodeScenario.describe(fresh.scene()), REF);
    }

    private void shutdown() throws RobotException {
        BattleCrashChecks.delete(stateFile);
        Cast cast = place();
        int markA = cast.a().connection().inbox().size();
        int markB = cast.b().connection().inbox().size();
        int markC = cast.c().connection().inbox().size();
        announce(cast.target());
        ProbeBot a = relocated(cast.a(), markA, cast.target(), EXTERNAL_TIMEOUT);
        ProbeBot b = relocated(cast.b(), markB, cast.target(), RELOCATE_TIMEOUT);
        seenBy(cast.c(), markC, a);
        seenBy(cast.c(), markC, b);
        playOn(a, cast.c());
    }

    private void nodeLoss() throws RobotException {
        BattleCrashChecks.delete(stateFile);
        Cast cast = place();
        int markA = cast.a().connection().inbox().size();
        int markB = cast.b().connection().inbox().size();
        int markC = cast.c().connection().inbox().size();
        announce(cast.target());
        dropped(cast.a(), markA, EXTERNAL_TIMEOUT);
        dropped(cast.b(), markB, RELOCATE_TIMEOUT);
        moves.flow().listSkills(cast.c().player());
        report.check(cast.c().connection().isOpen() && moves.tipsSince(cast.c().connection(), markC).isEmpty(),
                "别的节点上的 C 不受影响，77 照常应答", cast.c().connection().describeSince(markC), REF);
        reenter(cast.a(), cast.target());
        reenter(cast.b(), cast.target());
    }

    // ------------------------------------------------------------------ 落位

    /** 一场的分工。{@code target} = 要出事的节点。 */
    private record Cast(ProbeBot a, ProbeBot b, ProbeBot c, int map, int target) {
    }

    /** A、B 换到节点号最大的那个节点，C 换到第二大的，三人在同一张图上。 */
    private Cast place() throws RobotException {
        JsonNode nodes = idleNodes();
        ProbeBot a = moves.login(account(1), "A");
        int map = a.scene().getSceneConfigId();
        List<Integer> hosts = hosts(nodes, map);
        if (hosts.size() < 2) {
            throw new RobotException("地图 " + Integer.toUnsignedString(map) + " 只有节点 " + hosts + " 在接客。本场景需要至少两个 scene 节点"
                    + "（GAME_SCENE_NODES=2 tools/local/start-slice.sh）、per-node 覆盖");
        }
        int target = hosts.get(0);
        int keep = hosts.get(1);
        a = moveTo(a, target, map);
        ProbeBot b = moveTo(moves.login(account(2), "B"), target, map);
        ProbeBot c = moveTo(moves.login(account(3), "C"), keep, map);
        report.pass("落位：A、B 在节点 " + target + "，C 在节点 " + keep + "，同一张图",
                "A、B " + CrossNodeScenario.describe(a.scene()) + "；C " + CrossNodeScenario.describe(c.scene()), REF);
        return new Cast(a, b, c, map, target);
    }

    /** 已经在那个节点上就不动，否则发 63 换到它在这张图上的频道。 */
    private ProbeBot moveTo(ProbeBot bot, int node, int map) throws RobotException {
        String label = bot.role() + " 换到节点 " + node;
        JsonNode nodes = nodes();
        if (nodeOf(nodes, bot.scene().getSceneId()) == node) {
            return bot;
        }
        long scene = worldChannel(node(nodes, node), map);
        if (scene == 0) {
            throw new RobotException(label + "：它在地图 " + Integer.toUnsignedString(map) + " 上没有接客的频道 " + node(nodes, node));
        }
        SceneMoves.Sent sent = moves.send(bot, CrossNodeScenario.switchRequest(map, scene), label);
        if (sent.tip() != 0) {
            throw new RobotException(label + "：63 被拒 " + sent.tip());
        }
        SceneMoves.Arrival arrival = moves.arrive(bot, sent.mark(), label);
        if (arrival.info().getSceneId() != scene) {
            throw new RobotException(label + "：落到了 " + CrossNodeScenario.describe(arrival.info()));
        }
        return bot.movedTo(arrival.info(), arrival.entity(), arrival.at(), sent.mark());
    }

    // ------------------------------------------------------------------ 观察

    /** {@code bot} 没发过 63 就收到 79：换到别的节点上的同一张图，新实体号、坐标保留，没有 23、没有断线。 */
    private ProbeBot relocated(ProbeBot bot, int mark, int from, Duration timeout) throws RobotException {
        GameConnection connection = bot.connection();
        Received entered = connection.await(mark, r -> r.messageId() == moves.ids().notifyEnterScene(), timeout)
                .orElseThrow(() -> new RobotException(bot.role() + " 在 " + timeout.toSeconds() + " 秒内没有被迁走（没收到 79）"
                        + connection.describeSince(mark)));
        SceneInfoComp info = entered.parse(EnterSceneS2C.parser()).getSceneInfo();
        ActorCreateS2C self = moves.awaitActor(connection, mark, bot.playerId(), moves.observeTimeout())
                .orElseThrow(() -> new RobotException(bot.role() + " 收到 79 之后 " + moves.observeTimeout().toMillis()
                        + " ms 内没收到自己的 21" + connection.describeSince(mark)));
        int node = awaitNodeOf(info.getSceneId());
        report.check(info.getSceneConfigId() == bot.scene().getSceneConfigId() && node != 0 && node != from,
                bot.role() + " 没发 63 就收到 79，换到了别的节点上的同一张图",
                "节点 " + from + " → " + node + "，" + CrossNodeScenario.describe(info), REF);
        Vec3 at = Vec3.of(self.getTransform().getLocation());
        report.check(self.getEntity() != 0 && self.getEntity() != bot.entity()
                        && at.horizontalDistance(bot.at()) <= SceneMoves.POSITION_TOLERANCE,
                bot.role() + " 拿到新实体号，坐标不变",
                "entity " + bot.entity() + " → " + self.getEntity() + "，位置 " + bot.at() + " → " + at, REF);
        List<Integer> tips = moves.tipsSince(connection, mark);
        report.check(tips.isEmpty() && connection.isOpen(), bot.role() + " 全程没有 23、没有断线",
                "23 " + tips + connection.describeSince(mark), REF);
        return bot.movedTo(info, self.getEntity(), at, mark);
    }

    /** 迁过来的人和 C 同场景时 C 该看见他；三个节点时可能去了第三个，那就只记一笔。 */
    private void seenBy(ProbeBot c, int mark, ProbeBot arrived) throws RobotException {
        if (!CrossNodeScenario.sameScene(arrived.scene(), c.scene())) {
            report.note(arrived.role() + " 迁去的场景里没有 C，没核对旁人看见他过来");
            return;
        }
        Optional<ActorCreateS2C> seen = moves.awaitActor(c.connection(), mark, arrived.playerId(), moves.observeTimeout());
        report.check(seen.isPresent() && seen.get().getEntity() == arrived.entity(), "C 收到 " + arrived.role() + " 过来的 21",
                seen.map(actor -> "entity=" + actor.getEntity()).orElse("没收到") + "，本人的是 " + arrived.entity(), REF);
    }

    /** A 在新节点上接着玩：走两步（里面的 77 只有新节点能答）C 看得见，63 / 43 / 54 照常应答。 */
    private void playOn(ProbeBot a, ProbeBot c) throws RobotException {
        int markC = c.connection().inbox().size();
        moves.walk(a);
        if (CrossNodeScenario.sameScene(a.scene(), c.scene())) {
            report.check(moves.awaitSync(c.connection(), markC, a.playerId(), moves.observeTimeout()).isPresent(),
                    "A 在新节点上走动，C 收到他的 66", c.connection().describeSince(markC), REF);
        }
        moves.querySceneInfo(a, "迁走之后");
        GetCurrencyListResponse currency = a.connection().call(getCurrencyList, GetCurrencyListRequest.getDefaultInstance(),
                GetCurrencyListResponse.parser(), moves.requestTimeout());
        SceneMoves.Sent here = moves.send(a, CrossNodeScenario.switchRequest(a.scene().getSceneConfigId(), a.scene().getSceneId()),
                "迁走之后");
        report.check(currency.getErrorMessage().getId() == 0 && here.tip() == ALREADY_HERE,
                "A 在新节点上 43 / 54 正常应答，63 指向当前场景回 " + ALREADY_HERE,
                "54 tip=" + currency.getErrorMessage().getId() + "，63 tip=" + here.tip(), REF);
    }

    /** 所在节点被强杀：gate 先推 23 {1003} 再断开，不让客户端停在冻住的画面上。 */
    private void dropped(ProbeBot bot, int mark, Duration timeout) throws RobotException {
        GameConnection connection = bot.connection();
        if (!connection.awaitClosed(timeout)) {
            throw new RobotException(bot.role() + " 的连接 " + timeout.toSeconds() + " 秒内没有被断开" + connection.describeSince(mark));
        }
        List<Integer> tips = moves.tipsSince(connection, mark);
        report.check(tips.equals(List.of(SceneMoves.SERVICE_UNAVAILABLE)),
                bot.role() + " 被断开之前收到 23 {" + SceneMoves.SERVICE_UNAVAILABLE + "}", "23 " + tips, REF);
    }

    /** 重登只点一次：等归属租约到期后进场，落到幸存节点的同一张图、原来的位置（之前站着没动，落过库的就是它）。 */
    private void reenter(ProbeBot bot, int dead) throws RobotException {
        long start = System.nanoTime();
        ProbeBot back = moves.login(bot.account(), bot.role());
        long seconds = Duration.ofNanos(System.nanoTime() - start).toSeconds();
        int node = awaitNodeOf(back.scene().getSceneId());
        report.check(back.playerId() == bot.playerId() && back.scene().getSceneConfigId() == bot.scene().getSceneConfigId()
                        && node != 0 && node != dead && back.at().horizontalDistance(bot.at()) <= SceneMoves.POSITION_TOLERANCE,
                bot.role() + " 重登落到幸存节点的同一张图、原来的位置",
                seconds + " 秒，节点 " + dead + " → " + node + "，" + CrossNodeScenario.describe(back.scene()) + "，位置 " + bot.at() + " → "
                        + back.at(), REF);
    }

    // ------------------------------------------------------------------ 运维接口与状态文件

    private JsonNode nodes() throws RobotException {
        return admin.get("/admin/scenes/" + Integer.toUnsignedString(options.zoneId()));
    }

    /** 区里的节点；有人正在疏散（或留着旧标记）就不演练，免得撤掉别人的标记。 */
    private JsonNode idleNodes() throws RobotException {
        JsonNode nodes = nodes();
        List<Integer> busy = evacuating(nodes);
        if (!busy.isEmpty()) {
            throw new RobotException("节点 " + busy + " 正在疏散或带着旧标记，本场景不跑、什么都没写");
        }
        return nodes;
    }

    /** 每半秒读一次，到条件满足为止；超时返回 null。 */
    private JsonNode awaitNodes(Predicate<JsonNode> until, Duration timeout) throws RobotException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            JsonNode nodes = nodes();
            if (until.test(nodes)) {
                return nodes;
            }
            if (System.nanoTime() - deadline >= 0) {
                return null;
            }
            SceneMoves.sleep(Duration.ofMillis(500));
        }
    }

    /** 场景在哪个节点上；目录一直没有它时为 0。 */
    private int awaitNodeOf(long sceneId) throws RobotException {
        JsonNode nodes = awaitNodes(now -> nodeOf(now, sceneId) != 0, RELOCATE_TIMEOUT);
        return nodes == null ? 0 : nodeOf(nodes, sceneId);
    }

    private JsonNode mark(int node, boolean force) throws RobotException {
        marked.add(node); // 先记再打：应答丢了时标记可能已经写上
        return admin.post("/admin/scenes/evacuate", "{\"zone_id\":" + Integer.toUnsignedString(options.zoneId()) + ",\"node_id\":" + node
                + ",\"ttl_sec\":1800,\"force\":" + force + "}");
    }

    private void clear(int node) throws RobotException {
        admin.delete("/admin/scenes/evacuate/" + Integer.toUnsignedString(options.zoneId()) + "/" + node);
        marked.remove(node);
    }

    private void clearMarks() {
        for (int node : marked) {
            try {
                clear(node);
            } catch (RobotException | RuntimeException e) {
                System.err.println("疏散场景：撤销节点 " + node + " 的标记失败，请手动 DELETE /admin/scenes/evacuate/"
                        + Integer.toUnsignedString(options.zoneId()) + "/" + node + "：" + e);
            }
        }
    }

    private void announce(int node) throws RobotException {
        BattleCrashChecks.writeText(stateFile, "{\"node_id\":" + node + "}\n");
        report.note("人已落位，状态文件 " + stateFile + " 写了节点 " + node + "，等外部动手");
    }

    private String account(int index) {
        return accountName(options.accountPrefix(), options.runTag(), index);
    }

    // ------------------------------------------------------------------ 频道表的读法（GET /admin/scenes/{zone}）

    /** 带疏散标记（含上一个实例留下的）或自报在疏散的节点。 */
    static List<Integer> evacuating(JsonNode nodes) {
        List<Integer> out = new ArrayList<>();
        for (JsonNode node : nodes) {
            if (node.path("evacuating").asBoolean() || node.hasNonNull("evacuating_since") || node.path("stale_mark").asBoolean()) {
                out.add(node.path("node_id").asInt());
            }
        }
        return out;
    }

    /** 在这张图上有频道接客的节点，节点号从大到小。 */
    static List<Integer> hosts(JsonNode nodes, int map) {
        List<Integer> out = new ArrayList<>();
        for (JsonNode node : nodes) {
            if (worldChannel(node, map) != 0) {
                out.add(node.path("node_id").asInt());
            }
        }
        out.sort(Comparator.reverseOrder());
        return out;
    }

    /** 节点在这张图上接客的主世界频道号；没有为 0。 */
    static long worldChannel(JsonNode node, int map) {
        for (JsonNode channel : node.path("channels")) {
            if (channel.path("scene_config_id").asLong() == Integer.toUnsignedLong(map) && "ACTIVE".equals(channel.path("state").asText())
                    && List.of("CHANNEL_KIND_WORLD", "CHANNEL_KIND_UNSPECIFIED").contains(channel.path("kind").asText())) {
                return Long.parseUnsignedLong(channel.path("scene_id").asText());
            }
        }
        return 0;
    }

    /** 场景在哪个节点上；都没有为 0。 */
    static int nodeOf(JsonNode nodes, long sceneId) {
        for (JsonNode node : nodes) {
            for (JsonNode channel : node.path("channels")) {
                if (Long.toUnsignedString(sceneId).equals(channel.path("scene_id").asText())) {
                    return node.path("node_id").asInt();
                }
            }
        }
        return 0;
    }

    /** 列表里的这个节点；没有它时是一个读什么都为空的节点。 */
    static JsonNode node(JsonNode nodes, int nodeId) {
        for (JsonNode node : nodes) {
            if (node.path("node_id").asInt() == nodeId) {
                return node;
            }
        }
        return MissingNode.getInstance();
    }
}
