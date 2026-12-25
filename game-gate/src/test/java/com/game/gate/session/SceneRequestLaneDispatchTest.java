package com.game.gate.session;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.proto.BindAccount;
import com.game.api.proto.ClientForward;
import com.game.api.proto.ClientForwardRetryLater;
import com.game.api.proto.ClientReply;
import com.game.api.proto.EnterScene;
import com.game.api.proto.PlayerTransfer;
import com.game.api.proto.SessionDirective;
import com.game.api.proto.ToClient;
import com.game.api.proto.UnbindPlayer;
import com.game.common.token.GateTokens;
import com.game.contract.MessageIdRegistry;
import com.game.gate.link.EnterFailure;
import com.game.gate.metrics.GateMetrics;
import com.game.proto.ClientRequest;
import com.game.proto.EnterSceneC2SResponse;
import com.game.proto.EnterSceneS2C;
import com.game.proto.MessageContent;
import com.game.proto.SceneInfoComp;
import com.game.proto.TipInfoMessage;
import com.google.protobuf.ByteString;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import java.time.Duration;
import java.time.InstantSource;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 场景请求车道接进会话层之后的行为：一律走 {@link ClientDispatcher} 的入口，路由取真契约，时钟与 Netty 定时器一起推进。
 * 车道自己的状态机在 {@link SceneLaneAndGateMigrationTest}。
 */
class SceneRequestLaneDispatchTest {

    private static final MessageIdRegistry IDS = MessageIdRegistry.loadFromClasspath();
    private static final int ENTER_GAME = IDS.requireId("ClientPlayerLogin", "EnterGame");
    private static final int LEAVE_GAME = IDS.requireId("ClientPlayerLogin", "LeaveGame");
    private static final int LIST_SKILLS = IDS.requireId("SceneSkillClientPlayer", "ListSkills");
    private static final int ENTER_SCENE = IDS.requireId("SceneSceneClientPlayer", "EnterScene");
    private static final int NOTIFY_ENTER_SCENE = IDS.requireId("SceneSceneClientPlayer", "NotifyEnterScene");
    /** 单向消息（应答类型 Empty）。 */
    private static final int MOVE_SYNC = IDS.requireId("SceneMovementClientPlayer", "MoveSync");

    private static final int NODE = 7;
    private static final long GEN = 11;
    private static final long SCENE = 900;
    private static final int TARGET_NODE = 8;
    private static final long TARGET_GEN = 21;
    private static final long PLAYER = 42;

    private final AtomicLong nanos = new AtomicLong();
    private final FakeLogin login = new FakeLogin();
    private final FakeLinks links = new FakeLinks();
    private final SessionRegistry registry = new SessionRegistry(new SessionIdAllocator(3));
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final ClientDispatcher dispatcher = new ClientDispatcher(new GateIdentity(3, "gate", 1),
            GateTokens.ofUtf8("lane-test"), InstantSource.system(), MessageRoutes.of(IDS), 23, login, links, registry,
            new GateLimits(16, 10, Duration.ZERO), new GateMetrics(meters), PresenceRecorder.NONE, nanos::get);
    private final SceneEventRouter scene = new SceneEventRouter(registry, dispatcher);
    private ClientSession session;
    private final EmbeddedChannel client = new EmbeddedChannel(new ChannelInboundHandlerAdapter() {
        @Override public void channelInactive(ChannelHandlerContext ctx) {
            dispatcher.onDisconnected(session);
        }
    });

    @BeforeEach
    void enterGame() {
        client.freezeTime();
        session = registry.open(client, "127.0.0.1");
        session.verified = true;
        ask(1000, ENTER_GAME);
        login.complete(enterGameReply());
        client.runPendingTasks();
        assertThat(read().getMessageId()).isEqualTo(ENTER_GAME);
        links.sent.clear();
    }

    @AfterEach
    void close() {
        client.close();
        client.finishAndReleaseAll();
    }

    @Test
    void 请求一条回来了才发下一条_应答先于下一条的转发() {
        ask(1, LIST_SKILLS);
        ask(2, LIST_SKILLS);
        assertThat(forwarded()).extracting(ClientForward::getRequestId).containsExactly(1L);

        reply(NODE, GEN, 1);

        assertThat(read().getId()).isEqualTo(1);
        assertThat(forwarded()).extracting(ClientForward::getRequestId).containsExactly(1L, 2L);
        assertThat(requests(LIST_SKILLS, "forwarded")).isEqualTo(2);
        assertThat(nothingToRead()).isTrue();
    }

    @Test
    void scene说稍后再投_200毫秒后重投_最终回包_客户端看不到中间过程() {
        ask(1, LIST_SKILLS);
        ask(2, LIST_SKILLS);

        retryLater(NODE, GEN, 1);
        advance(199);
        assertThat(forwarded()).as("没到 200 毫秒").hasSize(1);
        advance(1);
        assertThat(forwarded()).extracting(ClientForward::getRequestId).as("重投的仍排在第 2 条前面").containsExactly(1L, 1L);
        reply(NODE, GEN, 1);

        assertThat(read().getId()).isEqualTo(1);
        assertThat(forwarded()).extracting(ClientForward::getRequestId).containsExactly(1L, 1L, 2L);
        assertThat(forwarded()).noneMatch(ClientForward::getReceivedOnPreviousRoute);
        assertThat(requests(LIST_SKILLS, "forwarded")).as("重投不重复计去向").isEqualTo(2);
        assertThat(events("held")).isEqualTo(1);
        assertThat(nothingToRead()).isTrue();
    }

    @Test
    void 一直说稍后再投_等满2秒回1003_后面的请求接着发() {
        ask(1, LIST_SKILLS);
        for (int i = 0; i < 10; i++) {
            retryLater(NODE, GEN, 1);
            advance(200);
        }
        assertThat(nothingToRead()).as("正好 2 秒还不算超").isTrue();
        ask(2, LIST_SKILLS);
        retryLater(NODE, GEN, 1);
        advance(200);

        assertUnavailable(1);
        assertThat(forwarded().getLast().getRequestId()).isEqualTo(2);
        assertThat(events("hold_failed")).isEqualTo(1);
    }

    @Test
    void scene不回包_12秒回1003不重投_之后才到的应答丢弃() {
        ask(1, LIST_SKILLS);
        advance(11_999);
        assertThat(nothingToRead()).isTrue();
        advance(1);
        assertUnavailable(1);
        assertThat(forwarded()).as("可能已经执行，不重投").hasSize(1);
        assertThat(events("in_flight_lost")).isEqualTo(1);

        reply(NODE, GEN, 1);
        retryLater(NODE, GEN, 1);
        assertThat(nothingToRead()).as("每个请求恰好一个结果").isTrue();
        assertThat(forwarded()).hasSize(1);
        assertThat(events("late_dropped")).isEqualTo(2);

        ask(2, LIST_SKILLS);
        assertThat(forwarded()).hasSize(2);
    }

    @Test
    void 在途期间排队超过2秒的请求回1003_不再发出() {
        ask(1, LIST_SKILLS);
        ask(2, LIST_SKILLS);
        advance(2_001);
        reply(NODE, GEN, 1);

        assertThat(read().getId()).isEqualTo(1);
        assertUnavailable(2);
        assertThat(forwarded()).hasSize(1);
        assertThat(requests(LIST_SKILLS, "queue_expired")).isEqualTo(1);
    }

    @Test
    void 改绑到别的节点后_重投发给新节点并带旧路由标记_新收的请求不带() {
        ask(1, LIST_SKILLS);
        ask(2, MOVE_SYNC);
        transferToTarget();

        retryLater(NODE, GEN, 1); // 源节点的「稍后再投」在改绑之后才到，照样认领
        advance(200);
        ask(3, LIST_SKILLS);
        reply(TARGET_NODE, TARGET_GEN, 1);

        assertThat(read().getId()).isEqualTo(1);
        List<ClientForward> all = forwarded();
        assertThat(all).extracting(ClientForward::getRequestId).containsExactly(1L, 2L, 1L, 3L);
        assertThat(all).extracting(ClientForward::getReceivedOnPreviousRoute)
                .as("移动发出时还在原场景；重投的在新场景；新收的就是新场景的").containsExactly(false, false, true, false);
        assertThat(links.sent.getLast().sceneNodeId()).isEqualTo(TARGET_NODE);
        assertThat(events("sent_on_previous_route")).isEqualTo(1);
    }

    @Test
    void 改绑之后源节点的应答照样送达客户端_并放行下一条() {
        ask(1, LIST_SKILLS);
        ask(2, LIST_SKILLS);
        transferToTarget();

        reply(NODE, GEN, 1);

        assertThat(read().getId()).isEqualTo(1);
        ClientForward next = forwarded().getLast();
        assertThat(next.getRequestId()).isEqualTo(2);
        assertThat(next.getReceivedOnPreviousRoute()).as("在原场景收的").isTrue();
        assertThat(links.sent.getLast().sceneNodeId()).isEqualTo(TARGET_NODE);
    }

    @Test
    void 改绑之后源节点的链路断开_在途请求当场回1003_连接不断() {
        ask(1, LIST_SKILLS);
        ask(2, LIST_SKILLS);
        transferToTarget();

        scene.onLinkDown(NODE, GEN);
        client.runPendingTasks();

        assertUnavailable(1);
        assertThat(forwarded().getLast().getRequestId()).isEqualTo(2);
        assertThat(client.isOpen()).isTrue();
    }

    @Test
    void 进场帧没送到_跟在它后面的请求当场回1003() {
        ask(1, LIST_SKILLS);
        links.generation = 0; // 这条链路没了
        dispatcher.onEnterUndeliverable(session, NODE, GEN, session.pendingSceneEntry.enter, EnterFailure.NODE_MISSING);
        client.runPendingTasks();

        assertUnavailable(1);
        assertThat(session.sceneLane.hasPendingWork()).isFalse();
        assertThat(client.isOpen()).isTrue();
    }

    @Test
    void 离开游戏时在途的请求当场了结_不堵住下一次进游戏() {
        ask(1, LIST_SKILLS);
        ask(2, LEAVE_GAME);
        login.complete(ClientReply.newBuilder()
                .addDirectives(SessionDirective.newBuilder().setUnbindPlayer(UnbindPlayer.getDefaultInstance())).build());
        client.runPendingTasks();
        assertThat(read().getMessageId()).isEqualTo(LEAVE_GAME);
        assertUnavailable(1);

        ask(3, ENTER_GAME);
        login.complete(enterGameReply());
        client.runPendingTasks();
        assertThat(read().getMessageId()).isEqualTo(ENTER_GAME);
        ask(4, LIST_SKILLS);
        assertThat(forwarded().getLast().getRequestId()).isEqualTo(4);
    }

    @Test
    void 移动不等在途的请求_也不等队头重投() {
        ask(1, LIST_SKILLS);
        ask(2, MOVE_SYNC);
        assertThat(forwarded()).extracting(ClientForward::getMessageId).containsExactly(LIST_SKILLS, MOVE_SYNC);

        ask(3, LIST_SKILLS);
        ask(4, MOVE_SYNC);
        assertThat(forwarded()).as("前面还有一条没发出的请求：移动跟在它后面，不越过").hasSize(2);

        retryLater(NODE, GEN, 1);
        assertThat(forwarded()).as("队头要等 200 毫秒，移动不陪它等").hasSize(3);
        ask(5, MOVE_SYNC);
        assertThat(forwarded()).extracting(ClientForward::getRequestId).containsExactly(1L, 2L, 4L, 5L);
    }

    @Test
    void 排满64条之后请求回1008_单向消息丢弃() {
        for (int i = 1; i <= SceneRequestLane.MAX_DEPTH; i++) {
            ask(i, LIST_SKILLS);
        }
        assertThat(nothingToRead()).isTrue();

        ask(65, LIST_SKILLS);
        ask(66, MOVE_SYNC);

        MessageContent full = read();
        assertThat(full.getId()).isEqualTo(65);
        assertThat(full.getErrorMessage().getId()).isEqualTo(ClientDispatcher.TIP_RATE_LIMIT_EXCEEDED);
        assertThat(nothingToRead()).isTrue();
        assertThat(requests(LIST_SKILLS, "lane_full")).isEqualTo(1);
        assertThat(requests(MOVE_SYNC, "lane_full")).isEqualTo(1);
        assertThat(client.isOpen()).isTrue();
    }

    @Test
    void 请求号为0的请求发出就算完_不占在途() {
        ask(0, LIST_SKILLS);
        ask(1, LIST_SKILLS);
        assertThat(forwarded()).hasSize(2);
        advance(12_000);
        assertUnavailable(1);
        assertThat(nothingToRead()).as("0 号没有在途，也就没有超时回执").isTrue();
    }

    @Test
    void 同节点换图成功后_排在换图请求后面的旧消息带标记_收到79之后新收的不带() {
        ask(1, ENTER_SCENE);
        ask(2, LIST_SKILLS);
        ask(3, LIST_SKILLS);

        toClient(NODE, GEN, MessageContent.newBuilder().setMessageId(ENTER_SCENE).setId(1)
                .setSerializedMessage(EnterSceneC2SResponse.newBuilder()
                        .setErrorMessage(TipInfoMessage.getDefaultInstance()).build().toByteString()).build());
        toClient(NODE, GEN, MessageContent.newBuilder().setMessageId(NOTIFY_ENTER_SCENE)
                .setSerializedMessage(EnterSceneS2C.newBuilder()
                        .setSceneInfo(SceneInfoComp.newBuilder().setSceneId(901)).build().toByteString()).build());
        assertThat(session.sceneId).isEqualTo(901);
        ask(4, LIST_SKILLS);
        reply(NODE, GEN, 2);
        reply(NODE, GEN, 3);

        assertThat(forwarded()).extracting(ClientForward::getRequestId).containsExactly(1L, 2L, 3L, 4L);
        assertThat(forwarded()).extracting(ClientForward::getReceivedOnPreviousRoute)
                .containsExactly(false, true, true, false);
    }

    @Test
    void 换图被拒绝_仍在原场景_后面的请求不带标记() {
        ask(1, ENTER_SCENE);
        ask(2, LIST_SKILLS);
        toClient(NODE, GEN, MessageContent.newBuilder().setMessageId(ENTER_SCENE).setId(1)
                .setSerializedMessage(EnterSceneC2SResponse.newBuilder()
                        .setErrorMessage(TipInfoMessage.newBuilder().setId(3014)).build().toByteString()).build());

        assertThat(session.sceneId).isEqualTo(SCENE);
        assertThat(forwarded().getLast().getRequestId()).isEqualTo(2);
        assertThat(forwarded()).noneMatch(ClientForward::getReceivedOnPreviousRoute);
    }

    @Test
    void 断线时还排着的请求各计一次dropped_在途与重投的不重复计() {
        ask(1, LIST_SKILLS);
        ask(2, LIST_SKILLS);
        retryLater(NODE, GEN, 1);

        client.close();
        client.runPendingTasks();
        advance(60_000);

        assertThat(requests(LIST_SKILLS, "forwarded")).isEqualTo(1);
        assertThat(requests(LIST_SKILLS, "dropped")).isEqualTo(1);
        assertThat(forwarded()).as("断线之后定时器不再重投").hasSize(1);
    }

    // ================================================================ 工具

    private void ask(long id, int messageId) {
        dispatcher.onRequest(session, ClientRequest.newBuilder().setId(id).setMessageId(messageId).build());
    }

    private void reply(int node, long gen, long id) {
        toClient(node, gen, MessageContent.newBuilder().setMessageId(LIST_SKILLS).setId(id)
                .setSerializedMessage(ByteString.copyFromUtf8("ok")).build());
    }

    private void toClient(int node, long gen, MessageContent content) {
        scene.onToClient(node, gen, ToClient.newBuilder().addSessionIds(session.sessionId())
                .setMessageContent(content.toByteString()).build());
        client.runPendingTasks();
    }

    private void retryLater(int node, long gen, long id) {
        scene.onClientForwardRetryLater(node, gen, ClientForwardRetryLater.newBuilder().setSessionId(session.sessionId())
                .setPlayerId(PLAYER).setRequestId(id).setMessageId(LIST_SKILLS).build());
        client.runPendingTasks();
    }

    /** 源节点交出玩家：会话改绑到目标节点的新链路。 */
    private void transferToTarget() {
        links.generation = TARGET_GEN;
        scene.onPlayerTransfer(NODE, GEN, PlayerTransfer.newBuilder().setSessionId(session.sessionId()).setPlayerId(PLAYER)
                .setFromEpoch(5).setToEpoch(6).setTargetSceneNodeId(TARGET_NODE).setTargetSceneId(902).build());
        client.runPendingTasks();
        assertThat(session.sceneNodeId).isEqualTo(TARGET_NODE);
    }

    private void advance(long millis) {
        nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
        client.advanceTimeBy(millis, TimeUnit.MILLISECONDS);
        client.runScheduledPendingTasks();
        client.runPendingTasks();
    }

    private List<ClientForward> forwarded() {
        return links.sent.stream().filter(sent -> sent.frame().hasClientForward())
                .map(sent -> sent.frame().getClientForward()).toList();
    }

    private MessageContent read() {
        return client.readOutbound();
    }

    private boolean nothingToRead() {
        return client.outboundMessages().isEmpty();
    }

    private void assertUnavailable(long id) {
        MessageContent failed = read();
        assertThat(failed.getId()).isEqualTo(id);
        assertThat(failed.getErrorMessage().getId()).isEqualTo(ClientDispatcher.TIP_SERVICE_UNAVAILABLE);
    }

    private double requests(int messageId, String result) {
        Counter counter = meters.find("game.gate.client.requests").tag("route", "scene")
                .tag("method", MessageRoutes.of(IDS).clientRoute(messageId).method()).tag("result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    private double events(String event) {
        return meters.get("game.gate.scene.lane.events").tag("event", event).counter().count();
    }

    private static ClientReply enterGameReply() {
        return ClientReply.newBuilder()
                .addDirectives(SessionDirective.newBuilder().setBindAccount(BindAccount.newBuilder().setAccount("robot_0001")))
                .addDirectives(SessionDirective.newBuilder().setEnterScene(EnterScene.newBuilder().setPlayerId(PLAYER)
                        .setSceneNodeId(NODE).setSceneId(SCENE).setOwnerEpoch(5).setOwnerRevision(1)))
                .build();
    }
}
