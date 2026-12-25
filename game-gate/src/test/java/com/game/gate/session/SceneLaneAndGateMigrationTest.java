package com.game.gate.session;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.contract.MessageIdRegistry;
import com.game.gate.metrics.GateMetrics.RequestResult;
import com.game.gate.metrics.GateMetrics.SceneLaneEvent;
import com.game.proto.ClientRequest;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 覆盖 Batch 4T-1 门面状态机：
 * <ul>
 *   <li>场景 lane 暂存、重投保序、超 2s 回 1003、在途超时不重投、单向冲刷、推 124 清队与旧场景消息闸标记（S13）；
 *       经会话层走一遍的用例在 {@link SceneRequestLaneDispatchTest}；</li>
 *   <li>客户端自发 RequestGateMigration 被服务端路由表按 SERVER_ONLY 拦截（排空迁移本身见 {@link GateDrainMigratorTest}）。</li>
 * </ul>
 */
class SceneLaneAndGateMigrationTest {

    private record Sent(long id, int msgId, boolean staleRoute) {}
    private record Failed(long id, int tip) {}

    private static final MessageRoute REQUEST = new MessageRoute(54, "scene");
    private static final MessageRoute MOVE = new MessageRoute(132, "scene", false);

    private static ClientRequest req(long id, int msgId) {
        return ClientRequest.newBuilder().setId(id).setMessageId(msgId).build();
    }

    /** 会话层替身：记下发出、回执与计数，路由由用例改。 */
    private static final class Recorder implements SceneRequestLane.Sender {
        final List<Sent> sent = new ArrayList<>();
        final List<Failed> failed = new ArrayList<>();
        final List<RequestResult> counted = new ArrayList<>();
        final List<SceneLaneEvent> events = new ArrayList<>();
        SceneRequestLane.RouteKey route = new SceneRequestLane.RouteKey(1, 10L, 100L);

        @Override public SceneRequestLane.RouteKey currentRoute() {
            return route;
        }
        @Override public RequestResult sendToScene(ClientRequest r, boolean previousRoute) {
            sent.add(new Sent(r.getId(), r.getMessageId(), previousRoute));
            return RequestResult.FORWARDED;
        }
        @Override public void failRequest(ClientRequest r, int tipId) {
            failed.add(new Failed(r.getId(), tipId));
        }
        @Override public void count(MessageRoute r, RequestResult result) {
            counted.add(result);
        }
        @Override public void event(SceneLaneEvent event) {
            events.add(event);
        }
    }

    @Test
    void 场景lane_同路由不标旧_换节点请求与单向标旧_队头重投冲刷单向按各自收包路由标记() {
        SceneRequestLane lane = new SceneRequestLane();
        Recorder sender = new Recorder();
        List<Sent> sent = sender.sent;

        // MessagesSentOnTheSameRouteAreNotMarked
        lane.submit(REQUEST, req(1, 54), 1_000L, sender);
        assertThat(sent).containsExactly(new Sent(1, 54, false));

        // 排队第 2 条请求和 1 条单向（收包路由为节点 1）
        lane.submit(REQUEST, req(2, 54), 1_010L, sender);
        lane.submit(MOVE, req(0, 132), 1_020L, sender);
        assertThat(sent).hasSize(1);

        // 节点切换至节点 2；第 1 条收 retry_later -> 放回队头等待 200ms，并立即冲刷排在其后的单向（带旧路由标记）
        sender.route = new SceneRequestLane.RouteKey(2, 20L, 200L);
        assertThat(lane.onRetryLater(2, 20L, 1, 1_050L, sender)).as("按发出时的链路认领：新节点说的不算").isFalse();
        assertThat(lane.onRetryLater(1, 10L, 1, 1_050L, sender)).isTrue();
        assertThat(lane.nextDueMs()).isEqualTo(1_250L);
        // OneWayFlushedAtHoldIsMarkedByItsOwnReceiptRoute + QueuedOneWayCrossingANodeChangeIsMarked
        assertThat(sent).containsExactly(new Sent(1, 54, false), new Sent(0, 132, true));

        // 未满 200ms 不重投，也不会被第 2 条越过
        lane.tick(1_200L, sender);
        assertThat(sent).hasSize(2);

        // 满 200ms 重投第 1 条（RequestsSentAfterASceneChangeAreMarked）
        lane.tick(1_250L, sender);
        assertThat(sent).containsExactly(new Sent(1, 54, false), new Sent(0, 132, true), new Sent(1, 54, true));

        // 第 1 条成功回包 -> 发出第 2 条（同样标旧路由）
        assertThat(lane.takeAnswered(2, 20L, 1)).isSameAs(REQUEST);
        lane.tick(1_260L, sender);
        assertThat(sent).hasSize(4);
        assertThat(sent.get(3)).isEqualTo(new Sent(2, 54, true));
        assertThat(lane.takeAnswered(2, 20L, 2)).isSameAs(REQUEST);
        assertThat(lane.hasPendingWork()).isFalse();
        assertThat(lane.nextDueMs()).isEqualTo(SceneRequestLane.NOTHING_DUE);
        assertThat(sender.failed).isEmpty();
        assertThat(sender.counted).as("三条消息各计一次去向，重投不重复计")
                .containsExactly(RequestResult.FORWARDED, RequestResult.FORWARDED, RequestResult.FORWARDED);
    }

    @Test
    void 场景lane_超2秒回1003_在途12秒不重投_推124清排队保留在途() {
        SceneRequestLane lane = new SceneRequestLane();
        Recorder sender = new Recorder();
        List<Failed> failed = sender.failed;

        // 等满 2s 还能再等一次，超过才回 1003（与 C++ 同为严格大于）
        lane.submit(REQUEST, req(9, 54), 1_000L, sender);
        lane.onRetryLater(1, 10L, 9, 3_000L, sender);
        assertThat(failed).isEmpty();
        lane.tick(3_200L, sender);
        assertThat(failed).containsExactly(new Failed(9, ClientDispatcher.TIP_SERVICE_UNAVAILABLE));
        failed.clear();
        lane.submit(REQUEST, req(10, 54), 1_000L, sender);
        lane.onRetryLater(1, 10L, 10, 3_050L, sender);
        assertThat(failed).containsExactly(new Failed(10, ClientDispatcher.TIP_SERVICE_UNAVAILABLE));

        // 在途等满 12s 判丢回 1003，绝不重投
        sender.sent.clear();
        failed.clear();
        lane.submit(REQUEST, req(11, 54), 5_000L, sender);
        lane.tick(16_999L, sender);
        assertThat(failed).isEmpty();
        lane.tick(17_000L, sender);
        assertThat(sender.sent).hasSize(1);
        assertThat(failed).containsExactly(new Failed(11, ClientDispatcher.TIP_SERVICE_UNAVAILABLE));
        assertThat(lane.takeAnswered(1, 10L, 11)).as("之后才到的应答认不出，由会话层丢弃").isNull();

        // 推 124：排队中的 13 立刻回 1003，在途的 12 保留；若 12 回 retry_later 当场回 1003
        sender.counted.clear();
        sender.events.clear();
        failed.clear();
        lane.submit(REQUEST, req(12, 54), 20_000L, sender);
        lane.submit(REQUEST, req(13, 54), 20_010L, sender);
        lane.onRedirect(sender);
        assertThat(failed).containsExactly(new Failed(13, ClientDispatcher.TIP_SERVICE_UNAVAILABLE));
        lane.onRetryLater(1, 10L, 12, 20_050L, sender);
        assertThat(failed).containsExactly(
                new Failed(13, ClientDispatcher.TIP_SERVICE_UNAVAILABLE),
                new Failed(12, ClientDispatcher.TIP_SERVICE_UNAVAILABLE));
        assertThat(sender.counted).containsExactly(RequestResult.FORWARDED, RequestResult.REDIRECTED);
        assertThat(sender.events).as("12 已经计过转发，不再计去向").containsExactly(SceneLaneEvent.HOLD_FAILED);
    }

    @Test
    void 客户端自发RequestGateMigration标为serverOnly由网关按非法包拒绝() {
        MessageIdRegistry registry = MessageIdRegistry.loadFromClasspath();
        int msgId = registry.requireId("ClientPlayerLogin", "RequestGateMigration");
        MessageRoutes routes = MessageRoutes.of(registry);
        MessageRoute route = routes.clientRoute(msgId);
        assertThat(route).isNotNull();
        assertThat(route.serverOnly()).as("SERVER_ONLY 方法不得开放给客户端直接调用").isTrue();
    }
}
