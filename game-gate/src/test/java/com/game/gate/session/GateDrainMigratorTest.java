package com.game.gate.session;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.proto.BindAccount;
import com.game.api.proto.ClientCall;
import com.game.api.proto.ClientReply;
import com.game.api.proto.EnterScene;
import com.game.api.proto.ExitGameReason;
import com.game.api.proto.PlayerEnterResult;
import com.game.api.proto.PlayerKicked;
import com.game.api.proto.PlayerTransfer;
import com.game.api.proto.SessionDirective;
import com.game.api.proto.ToClient;
import com.game.common.token.GateTokens;
import com.game.contract.MessageIdRegistry;
import com.game.gate.metrics.GateMetrics;
import com.game.net.limit.MessageLimits;
import com.game.proto.ClientRequest;
import com.game.proto.ClientTokenVerifyRequest;
import com.game.proto.ClientTokenVerifyResponse;
import com.game.proto.GateTokenPayload;
import com.game.proto.MessageContent;
import com.game.proto.RedirectToGateNotify;
import com.game.proto.login.GateMigrationResponse;
import com.game.proto.login.GateMigrationResult;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.channel.embedded.EmbeddedChannel;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * 排空迁移（{@link GateDrainMigrator}）走生产入口：真实路由表、真实会话层、假 login / 假链路。钉住三件事——
 * 迁走的会话不解绑场景（断开时照普通断线进断线保留），忙着的会话不碰，节奏受名额、在途上限与许可约束。
 */
class GateDrainMigratorTest {

    private static final long NOW = 1_800_000_000L;
    private static final int GATE_NODE = 3;
    private static final int ZONE = 1;
    private static final int SCENE_NODE = 7;
    /** 链路代次（{@link FakeLinks} 的缺省值）。 */
    private static final long GEN = 11;
    private static final long PLAYER = 42L;

    private static final MessageIdRegistry IDS = MessageIdRegistry.loadFromClasspath();
    private static final MessageRoutes ROUTES = MessageRoutes.of(IDS);
    private static final int LOGIN_MSG = IDS.requireId("ClientPlayerLogin", "Login");
    private static final int ENTER_GAME_MSG = IDS.requireId("ClientPlayerLogin", "EnterGame");
    private static final int MIGRATE_MSG = IDS.requireId("ClientPlayerLogin", "RequestGateMigration");
    private static final int SCENE_MSG = IDS.requireId("SceneSkillClientPlayer", "ListSkills");
    private static final int FRIEND_MSG = IDS.requireId("ClientPlayerFriend", "GetFriendList");
    private static final PushMessageIds PUSH_IDS = PushMessageIds.resolve(IDS);

    private final GateTokens tokens = GateTokens.ofUtf8("test-secret");
    private final FakeLogin login = new FakeLogin();
    private final FakeLogin friend = new FakeLogin();
    private final FakeLinks links = new FakeLinks();
    private final SessionRegistry registry = new SessionRegistry(new SessionIdAllocator(GATE_NODE));
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    /** 会话层与迁移共用的单调时钟，由用例推进。 */
    private long nanos = 1;
    private long tickets;
    private final ClientDispatcher dispatcher = new ClientDispatcher(new GateIdentity(GATE_NODE, "gate-uuid", ZONE), tokens,
            InstantSource.fixed(Instant.ofEpochSecond(NOW)), ROUTES, PUSH_IDS, login, Map.of("friend", friend), links, registry,
            new GateLimits(4, 3, Duration.ZERO, MessageLimits.UNLIMITED, false, Duration.ofSeconds(60)), new GateMetrics(meters),
            new RecordingPresence(), () -> nanos);
    private final SceneEventRouter router = new SceneEventRouter(registry, dispatcher);
    private final GateDrainMigrator migrator = new GateDrainMigrator(registry, dispatcher, MIGRATE_MSG);

    private record Client(EmbeddedChannel ch, ClientSession session) {

        /** 跑掉投递到这条连接线程上的任务。 */
        void run() {
            ch.runPendingTasks();
        }
    }

    // ================================================================ 迁走一个在场景里的会话

    @Test
    void 在场景里的会话_推124后仍绑着场景并照收下行_断开时照普通断线发PlayerLeave() throws Exception {
        Client c = inScene();
        assertThat(meters.get("game.gate.drain.migration.active").gauge().value()).isZero();
        migrator.onDrainMark(true);
        tick(c);

        ClientCall asked = login.calls.getLast();
        assertThat(asked.getMessageId()).isEqualTo(MIGRATE_MSG);
        assertThat(asked.getRequestId()).as("gate 自己发的，没有客户端请求").isZero();
        assertThat(asked.getSession().getPlayerId()).isEqualTo(PLAYER);
        assertThat(asked.getSession().getGateNodeId()).isEqualTo(GATE_NODE);
        assertThat(asked.getSession().getGateInstanceId()).isEqualTo("gate-uuid");
        assertThat(meters.get("game.gate.drain.migration.active").gauge().value()).isEqualTo(1);
        assertThat(meters.get("game.gate.drain.migration.in.flight").gauge().value()).isEqualTo(1);

        answer(c, ticket());

        assertRedirected(c);
        assertThat(meters.get("game.gate.drain.migration.in.flight").gauge().value()).isZero();
        assertThat(migrations("requested")).isEqualTo(1);
        assertThat(migrations("offered")).isEqualTo(1);
        assertThat(meters.get("game.gate.redirects").tag("source", "drain").tag("result", "sent").counter().count()).isEqualTo(1);
        assertThat(c.session().sceneNodeId).as("不解绑场景").isEqualTo(SCENE_NODE);
        assertThat(c.session().presenceOnline).as("在线登记留着，推送照常送达").isTrue();
        MessageContent downlink = MessageContent.newBuilder().setMessageId(66).build();
        router.onToClient(SCENE_NODE, GEN, ToClient.newBuilder().addSessionIds(c.session().sessionId())
                .setMessageContent(downlink.toByteString()).build());
        c.run();
        assertThat((Object) c.ch().readOutbound()).isEqualTo(downlink);

        tick(c);
        assertThat(login.calls).as("推过 124 的不再要票").hasSize(2);

        c.ch().close();
        c.run();
        assertThat(links.last().sceneNodeId()).isEqualTo(SCENE_NODE);
        var leave = links.last().frame().getPlayerLeave();
        assertThat(leave.getPlayerId()).isEqualTo(PLAYER);
        assertThat(leave.getVoluntary()).as("不是主动离开：玩家进断线保留").isFalse();
        assertThat(leave.getImmediateExit()).isFalse();
        assertThat(leave.getReason()).isEqualTo(ExitGameReason.EXIT_GAME_REASON_DISCONNECTED);
        assertThat(login.closed).hasSize(1);
    }

    @Test
    void 推过124之后被踢或链路断开_直接关_不弹提示() {
        Client taken = migrated(inScene());
        router.onPlayerKicked(SCENE_NODE, GEN, PlayerKicked.newBuilder().setSessionId(taken.session().sessionId())
                .setPlayerId(PLAYER).setOwnerEpoch(5).setTipId(2017).build());
        taken.run();
        assertThat(taken.ch().isOpen()).isFalse();
        assertThat((Object) taken.ch().readOutbound()).as("新连接顶掉旧连接，不是别人在别处登录").isNull();

        Client kicked = migrated(inScene());
        assertThat(dispatcher.kickByServer(kicked.session(), PLAYER, 2038)).isEqualTo(GateMetrics.PushResult.DELIVERED);
        assertThat(kicked.ch().isOpen()).isFalse();
        assertThat((Object) kicked.ch().readOutbound()).isNull();
        kicked.run();

        Client linkLost = migrated(inScene());
        router.onLinkDown(SCENE_NODE, GEN);
        linkLost.run();
        assertThat(linkLost.ch().isOpen()).isFalse();
        assertThat((Object) linkLost.ch().readOutbound()).isNull();
    }

    // ================================================================ 只碰闲着的会话

    @Test
    void 没登录_有请求在跑_在进场或换节点的会话都不碰_闲下来才要票() {
        Client c = verified();
        migrator.onDrainMark(true);
        assertSkipped(c, "验过票但没登录");

        c.ch().writeInbound(request(1, ENTER_GAME_MSG));
        assertSkipped(c, "进游戏的调用在途");
        login.complete(enterGameReply());
        c.run();
        assertSkipped(c, "已绑定玩家，scene 还没确认进场");
        confirmEntered(c, SCENE_NODE, 5);

        c.ch().writeInbound(request(2, SCENE_MSG));
        assertSkipped(c, "发给 scene 的请求在途");
        router.onToClient(SCENE_NODE, GEN, ToClient.newBuilder().addSessionIds(c.session().sessionId())
                .setMessageContent(MessageContent.newBuilder().setMessageId(SCENE_MSG).setId(2).build().toByteString()).build());
        c.run();

        c.ch().writeInbound(request(3, FRIEND_MSG));
        assertSkipped(c, "发给好友服的请求在途");
        friend.complete(ClientReply.getDefaultInstance());
        c.run();

        router.onPlayerTransfer(SCENE_NODE, GEN, PlayerTransfer.newBuilder().setSessionId(c.session().sessionId())
                .setPlayerId(PLAYER).setFromEpoch(5).setToEpoch(6).setTargetSceneNodeId(8).setTargetSceneId(901).build());
        c.run();
        assertSkipped(c, "换节点途中，目标节点还没确认");
        confirmEntered(c, 8, 6);

        c.ch().releaseOutbound();
        assertThat(migrations("requested")).isZero();
        tick(c);
        assertThat(migrations("requested")).isEqualTo(1);
    }

    @Test
    void 要票期间又发了请求或换了角色_票作废_十秒后再试() {
        Client busy = inLobby();
        migrator.onDrainMark(true);
        tick(busy);
        busy.ch().writeInbound(request(2, FRIEND_MSG));
        answer(busy, ticket());
        assertThat(busy.session().redirected).isFalse();
        assertThat(migrations("stale_reply")).isEqualTo(1);
        friend.complete(ClientReply.getDefaultInstance());
        busy.run();
        MessageContent friendReply = busy.ch().readOutbound();
        assertThat(friendReply.getMessageId()).as("好友请求照常处理").isEqualTo(FRIEND_MSG);
        assertThat((Object) busy.ch().readOutbound()).as("没有 124").isNull();

        advance(9_999);
        migrator.onDrainMark(true);
        tick(busy);
        assertThat(migrations("requested")).isEqualTo(1);
        advance(1);
        tick(busy);
        assertThat(migrations("requested")).isEqualTo(2);

        // 票是按要票时的角色签的：在途期间进了游戏，就算票回来时又闲着也不能用
        busy.ch().writeInbound(request(3, ENTER_GAME_MSG));
        login.completeNewest(enterGameReply());
        busy.run();
        confirmEntered(busy, SCENE_NODE, 5);
        busy.ch().releaseOutbound();
        answer(busy, ticket());
        assertThat(busy.session().redirected).isFalse();
        assertThat((Object) busy.ch().readOutbound()).isNull();
        assertThat(migrations("stale_reply")).isEqualTo(2);
    }

    // ================================================================ 节奏

    @Test
    void 每秒至多20个_在途至多40个() {
        List<Client> clients = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            clients.add(inLobby());
        }
        migrator.onDrainMark(true);

        tick(clients.toArray(Client[]::new));
        assertThat(migrations("requested")).isEqualTo(20);
        tick(clients.toArray(Client[]::new));
        assertThat(migrations("requested")).isEqualTo(40);
        tick(clients.toArray(Client[]::new));
        assertThat(migrations("requested")).as("一个都没回来，不再发").isEqualTo(40);

        login.complete(reply(ticket()));
        login.fail(new IllegalStateException("login is restarting"));
        clients.forEach(Client::run);
        assertThat(migrations("offered")).isEqualTo(1);
        assertThat(migrations("failed")).isEqualTo(1);
        tick(clients.toArray(Client[]::new));
        assertThat(migrations("requested")).as("空出两个名额").isEqualTo(42);
    }

    @Test
    void 没有目标只退避这个会话_login说没在排空或开关关着_本轮停到下一次读到标记() {
        Client c = inLobby();
        migrator.onDrainMark(true);
        tick(c);
        answer(c, refused(GateMigrationResult.GATE_MIGRATION_RESULT_NO_TARGET));
        assertThat(migrations("no_target")).isEqualTo(1);
        Client other = inLobby();
        tick(c, other);
        assertThat(migrations("requested")).as("别的会话照常要票").isEqualTo(2);

        for (var stopping : List.of(GateMigrationResult.GATE_MIGRATION_RESULT_NOT_DRAINING,
                GateMigrationResult.GATE_MIGRATION_RESULT_DISABLED)) {
            double before = migrations("requested");
            answer(other, refused(stopping));
            tick(c, other);
            assertThat(migrations("requested")).as("停了").isEqualTo(before);
            migrator.onDrainMark(true);
            tick(c, other);
            assertThat(migrations("requested")).as("又读到标记，再问一次").isEqualTo(before + 1);
        }
        assertThat(migrations("not_draining")).isEqualTo(1);
        assertThat(migrations("disabled")).isEqualTo(1);
    }

    @Test
    void 标记没了立刻停_读不到标记时撑15秒() {
        Client c = inLobby();
        tick(c);
        assertThat(migrations("requested")).as("没被打标记，什么也不做").isZero();

        migrator.onDrainMark(true);
        migrator.onDrainMark(false);
        tick(c);
        assertThat(migrations("requested")).isZero();

        migrator.onDrainMark(true);
        advance(15_000);
        tick(c);
        assertThat(migrations("requested")).as("许可到期").isZero();
        migrator.onDrainMark(true);
        advance(14_999);
        tick(c);
        assertThat(migrations("requested")).isEqualTo(1);
    }

    @Test
    void 票据内容不完整_不推124_会话照常留着() {
        Client c = inScene();
        migrator.onDrainMark(true);
        tick(c);
        answer(c, ticket().toBuilder().clearTargetGateIp().build());

        assertThat((Object) c.ch().readOutbound()).isNull();
        assertThat(c.session().redirected).isFalse();
        assertThat(c.ch().isOpen()).isTrue();
        assertThat(migrations("failed")).isEqualTo(1);
    }

    // ================================================================ 工具

    private Client verified() {
        EmbeddedChannel ch = new EmbeddedChannel(new ClientChannelHandler(registry, dispatcher));
        ch.freezeTime();
        ByteString payload = GateTokenPayload.newBuilder().setGateNodeId(GATE_NODE).setZoneId(ZONE).setExpireTimestamp(NOW + 600)
                .setHmacSessionKey(ByteString.copyFromUtf8("ticket-" + ++tickets)).setTargetZoneId(ZONE).build().toByteString();
        ch.writeInbound(ClientTokenVerifyRequest.newBuilder().setPayload(payload).setSignature(tokens.sign(payload)).build());
        ClientTokenVerifyResponse ok = ch.readOutbound();
        assertThat(ok.getSuccess()).isTrue();
        return new Client(ch, registry.all().stream().filter(s -> s.channel() == ch).findFirst().orElseThrow());
    }

    /** 已登录、停在选角界面。 */
    private Client inLobby() {
        Client c = verified();
        c.ch().writeInbound(request(1, LOGIN_MSG));
        login.complete(ClientReply.newBuilder().addDirectives(SessionDirective.newBuilder()
                .setBindAccount(BindAccount.newBuilder().setAccount("account"))).build());
        c.run();
        c.ch().releaseOutbound();
        return c;
    }

    /** 已进游戏、scene 已确认。 */
    private Client inScene() {
        Client c = verified();
        c.ch().writeInbound(request(1, ENTER_GAME_MSG));
        login.complete(enterGameReply());
        c.run();
        confirmEntered(c, SCENE_NODE, 5);
        c.ch().releaseOutbound();
        return c;
    }

    /** 要到票、推过 124 的会话。 */
    private Client migrated(Client c) {
        migrator.onDrainMark(true);
        tick(c);
        answer(c, ticket());
        assertThat(c.session().redirected).isTrue();
        c.ch().releaseOutbound();
        return c;
    }

    private void confirmEntered(Client c, int node, long epoch) {
        router.onPlayerEnterResult(node, GEN, PlayerEnterResult.newBuilder().setSessionId(c.session().sessionId())
                .setPlayerId(PLAYER).setOwnerEpoch(epoch).build());
        c.run();
    }

    private void tick(Client... clients) {
        migrator.tick();
        for (Client c : clients) {
            c.run();
        }
    }

    /** login 应答最早一次没回的调用。 */
    private void answer(Client c, GateMigrationResponse response) {
        login.complete(reply(response));
        c.run();
    }

    private void assertSkipped(Client c, String why) {
        double before = migrations("requested");
        tick(c);
        assertThat(migrations("requested")).as(why).isEqualTo(before);
    }

    private void advance(long millis) {
        nanos += TimeUnit.MILLISECONDS.toNanos(millis);
    }

    private double migrations(String result) {
        return meters.get("game.gate.drain.migrations").tag("result", result).counter().count();
    }

    private static ClientReply reply(GateMigrationResponse response) {
        return ClientReply.newBuilder().setBody(response.toByteString()).build();
    }

    private static GateMigrationResponse ticket() {
        return GateMigrationResponse.newBuilder().setResult(GateMigrationResult.GATE_MIGRATION_RESULT_OK)
                .setTargetGateIp("10.0.2.15").setTargetGatePort(11010).setTargetGateWsUrl("wss://gate-2.example/ws")
                .setTokenPayload(ByteString.copyFromUtf8("payload")).setTokenSignature(ByteString.copyFromUtf8("signature"))
                .setTokenDeadline(NOW + 300).build();
    }

    private static GateMigrationResponse refused(GateMigrationResult result) {
        return GateMigrationResponse.newBuilder().setResult(result).build();
    }

    private static void assertRedirected(Client c) throws InvalidProtocolBufferException {
        MessageContent pushed = c.ch().readOutbound();
        assertThat(pushed.getMessageId()).isEqualTo(PUSH_IDS.redirectToGate());
        assertThat(pushed.getId()).as("推送不设 id").isZero();
        RedirectToGateNotify notify = RedirectToGateNotify.parseFrom(pushed.getSerializedMessage());
        assertThat(notify.getTargetIp()).isEqualTo("10.0.2.15");
        assertThat(notify.getTargetPort()).isEqualTo(11010);
        assertThat(notify.getTargetWsUrl()).isEqualTo("wss://gate-2.example/ws");
        assertThat(notify.getTokenPayload()).isEqualTo(ByteString.copyFromUtf8("payload"));
        assertThat(notify.getTokenSignature()).isEqualTo(ByteString.copyFromUtf8("signature"));
        assertThat(notify.getTokenDeadline()).isEqualTo(NOW + 300);
        assertThat(c.session().redirected).isTrue();
    }

    private static ClientReply enterGameReply() {
        return ClientReply.newBuilder()
                .addDirectives(SessionDirective.newBuilder().setBindAccount(BindAccount.newBuilder().setAccount("account")))
                .addDirectives(SessionDirective.newBuilder().setEnterScene(EnterScene.newBuilder().setPlayerId(PLAYER)
                        .setSceneNodeId(SCENE_NODE).setSceneId(900).setOwnerEpoch(5).setOwnerRevision(1)))
                .build();
    }

    private static ClientRequest request(long id, int messageId) {
        return ClientRequest.newBuilder().setId(id).setMessageId(messageId).build();
    }
}
