package com.game.gate.session;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.proto.ClientCall;
import com.game.api.proto.ClientReply;
import com.game.api.proto.EnterGameWaiting;
import com.game.api.proto.EnterScene;
import com.game.api.proto.SessionDirective;
import com.game.common.token.GateTokens;
import com.game.gate.metrics.GateMetrics;
import com.game.proto.ClientRequest;
import com.game.proto.MessageContent;
import com.game.proto.TipInfoMessage;
import com.google.protobuf.ByteString;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import java.time.Duration;
import java.time.InstantSource;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 进游戏已受理、角色归属还在上一个写者手里：gate 替客户端隔一会儿重发 EnterGame（login 的 EnterGameWaiting 指令）。 */
class EnterGameWaitTest {

    private static final int ENTER_GAME = 26;
    private static final int LEAVE_GAME = 17;
    private static final long HELD_EPOCH = 4;
    private static final ClientReply ENTERED = ClientReply.newBuilder().setBody(ByteString.copyFromUtf8("entered"))
            .addDirectives(SessionDirective.newBuilder().setEnterScene(EnterScene.newBuilder()
                    .setPlayerId(42).setSceneNodeId(7).setSceneId(900).setOwnerEpoch(5).setOwnerRevision(8)))
            .build();

    private final AtomicLong time = new AtomicLong();
    private final FakeLogin login = new FakeLogin();
    private final FakeLinks links = new FakeLinks();
    private final SessionRegistry registry = new SessionRegistry(new SessionIdAllocator(3));
    private final ClientDispatcher dispatcher = new ClientDispatcher(new GateIdentity(3, "gate", 1),
            GateTokens.ofUtf8("wait-test"), InstantSource.system(), id -> id == LEAVE_GAME
                    ? new MessageRoute(id, "login", false, "ClientPlayerLogin.LeaveGame") : new MessageRoute(id, "login"), 23,
            login, links, registry, new GateLimits(4, 10, Duration.ZERO), GateMetrics.noop(), PresenceRecorder.NONE, time::get);
    private ClientSession session;
    private final EmbeddedChannel client = new EmbeddedChannel(new ChannelInboundHandlerAdapter() {
        @Override public void channelInactive(ChannelHandlerContext ctx) {
            dispatcher.onDisconnected(session);
        }
    });

    EnterGameWaitTest() {
        client.freezeTime();
        session = registry.open(client, "127.0.0.1");
        session.verified = true;
        session.account = "robot_0001";
    }

    @AfterEach
    void close() {
        client.close();
    }

    @Test
    void 受理应答照常发_隔一会儿原样重发_夺到后进场_重发的应答体不发给客户端() {
        ClientRequest request = enterGame(9);
        reply(waiting(1_500));

        MessageContent accepted = client.readOutbound();
        assertThat(accepted.getMessageId()).isEqualTo(ENTER_GAME);
        assertThat(accepted.getId()).isEqualTo(9);
        assertThat(accepted.getSerializedMessage().toStringUtf8()).isEqualTo("accepted");
        assertThat(accepted.hasErrorMessage()).isFalse();
        assertThat(login.calls.get(0).getSession().getWaitedOwnerEpoch()).as("客户端自己发的").isZero();

        advance(1_499);
        assertThat(login.calls).hasSize(1);
        advance(1);
        assertThat(login.calls).hasSize(2);
        assertResent(login.calls.get(1), request);

        reply(waiting(1_000));
        advance(1_000);
        assertThat(login.calls).hasSize(3);
        assertResent(login.calls.get(2), request);

        reply(ENTERED);
        assertThat(links.sent).singleElement().satisfies(sent ->
                assertThat(sent.frame().getPlayerEnter().getOwnerEpoch()).isEqualTo(5));
        assertThat(session.playerId).isEqualTo(42);
        assertThat((Object) client.readOutbound()).as("客户端早已收到受理应答").isNull();
        advance(10_000);
        assertThat(login.calls).as("进去了就不再重发").hasSize(3);
    }

    @Test
    void 重发被拒或调用失败_推3023_不再等_可以再进() throws Exception {
        enterGame(1);
        reply(waiting(1_000));
        client.readOutbound();
        advance(1_000);
        reply(ClientReply.newBuilder().setBody(ByteString.copyFromUtf8("refused")).build());
        assertThat(tip()).isEqualTo(ClientDispatcher.TIP_ENTER_SCENE_FAILED);
        assertThat((Object) client.readOutbound()).isNull();
        advance(10_000);
        assertThat(login.calls).hasSize(2);

        enterGame(2);
        assertThat(login.calls.get(2).getSession().getWaitedOwnerEpoch()).as("重新开始，不是接着等").isZero();
        reply(waiting(1_000));
        client.readOutbound();
        advance(1_000);
        login.fail(new IllegalStateException("login down"));
        client.runPendingTasks();
        assertThat(tip()).isEqualTo(ClientDispatcher.TIP_ENTER_SCENE_FAILED);
        advance(10_000);
        assertThat(login.calls).hasSize(4);
        assertThat(client.isOpen()).isTrue();
    }

    @Test
    void 等到了头推3023_期限从第一次算起_重发又要求等也不往后推() throws Exception {
        enterGame(1);
        reply(waiting(2_000));
        client.readOutbound();
        for (int resent = 1; resent <= 17; resent++) {
            advance(2_000);
            assertThat(login.calls).hasSize(1 + resent);
            reply(waiting(2_000));
        }

        // 第 34 s：下一次重发要排到第 36 s，已过 35 s 的期限
        assertThat(tip()).isEqualTo(ClientDispatcher.TIP_ENTER_SCENE_FAILED);
        advance(10_000);
        assertThat(login.calls).hasSize(18);
        assertThat(session.playerId).isZero();
    }

    @Test
    void 客户端发LeaveGame_不再替它等() {
        enterGame(1);
        reply(waiting(1_000));
        client.readOutbound();

        dispatcher.onRequest(session, ClientRequest.newBuilder().setId(2).setMessageId(LEAVE_GAME).build());
        assertThat(login.calls).hasSize(2);
        assertThat(login.calls.get(1).getMessageId()).isEqualTo(LEAVE_GAME);
        assertThat(login.calls.get(1).getSession().getWaitedOwnerEpoch()).isZero();
        reply(ClientReply.getDefaultInstance());
        advance(10_000);
        assertThat(login.calls).hasSize(2);
    }

    @Test
    void 重发在途时客户端发来的请求排在后面_回来还要等也由它作废() {
        enterGame(1);
        reply(waiting(1_000));
        client.readOutbound();
        advance(1_000);
        dispatcher.onRequest(session, ClientRequest.newBuilder().setId(2).setMessageId(LEAVE_GAME).build());
        assertThat(login.calls).as("同一会话严格串行").hasSize(2);

        reply(waiting(1_000));
        assertThat(login.calls).hasSize(3);
        assertThat(login.calls.get(2).getMessageId()).isEqualTo(LEAVE_GAME);
        reply(ClientReply.getDefaultInstance());
        advance(10_000);
        assertThat(login.calls).hasSize(3);
    }

    @Test
    void 等的时候断线_不再重发() {
        enterGame(1);
        reply(waiting(1_000));
        client.close();
        advance(10_000);
        assertThat(login.calls).hasSize(1);
        assertThat(login.closed).hasSize(1);
        assertThat(login.abandoned).as("没夺到归属，没有要释放的").isEmpty();
    }

    @Test
    void 重发在途时断线_迟到的进场请login释放() {
        enterGame(1);
        reply(waiting(1_000));
        advance(1_000);
        client.close();
        login.complete(ENTERED);
        client.runPendingTasks();
        assertThat(links.sent).isEmpty();
        assertThat(login.abandoned).singleElement().satisfies(abandoned -> assertThat(abandoned.getOwnerEpoch()).isEqualTo(5));
        assertThat(login.closed).hasSize(1);
    }

    private ClientRequest enterGame(long id) {
        ClientRequest request = ClientRequest.newBuilder().setId(id).setMessageId(ENTER_GAME)
                .setBody(ByteString.copyFromUtf8("role-" + id)).build();
        dispatcher.onRequest(session, request);
        return request;
    }

    private static ClientReply waiting(int retryAfterMs) {
        return ClientReply.newBuilder().setBody(ByteString.copyFromUtf8("accepted"))
                .addDirectives(SessionDirective.newBuilder().setEnterGameWaiting(EnterGameWaiting.newBuilder()
                        .setHeldOwnerEpoch(HELD_EPOCH).setRetryAfterMs(retryAfterMs).setGiveUpAfterMs(35_000)))
                .build();
    }

    private void reply(ClientReply reply) {
        login.complete(reply);
        client.runPendingTasks();
    }

    private void advance(long millis) {
        time.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
        client.advanceTimeBy(millis, TimeUnit.MILLISECONDS);
        client.runScheduledPendingTasks();
        client.runPendingTasks();
    }

    private static void assertResent(ClientCall call, ClientRequest request) {
        assertThat(call.getMessageId()).isEqualTo(ENTER_GAME);
        assertThat(call.getRequestId()).isEqualTo(request.getId());
        assertThat(call.getBody()).isEqualTo(request.getBody());
        assertThat(call.getSession().getWaitedOwnerEpoch()).isEqualTo(HELD_EPOCH);
        assertThat(call.getSession().getPlayerId()).as("还没绑定玩家").isZero();
    }

    private int tip() throws Exception {
        MessageContent frame = client.readOutbound();
        assertThat(frame.getMessageId()).isEqualTo(23);
        return TipInfoMessage.parseFrom(frame.getSerializedMessage()).getId();
    }
}
