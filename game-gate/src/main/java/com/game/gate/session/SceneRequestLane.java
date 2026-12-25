package com.game.gate.session;

import com.game.gate.metrics.GateMetrics.RequestResult;
import com.game.gate.metrics.GateMetrics.SceneLaneEvent;
import com.game.proto.ClientRequest;
import java.util.ArrayDeque;
import java.util.List;

/**
 * 一个会话发往 scene 的队列：请求一条回来了才发下一条；scene 说「这条没执行，稍后再投」的放回队头重投。
 * 玩家在两个 scene 节点之间搬家的那一小段时间里，点背包、点任务这类请求靠它撑过去，不用玩家自己重试。
 * 设计与取舍见 {@code docs/design/gate-scene-request-lane.md}；C++ 版是 {@code scene_lane.h} / {@code client_scene_lane.cpp}。
 *
 * <ul>
 *   <li><b>每个请求恰好一个结果</b>：scene 的应答，或 gate 回的信封 1003 / 1008。等不到应答的（{@value #IN_FLIGHT_TIMEOUT_MS} ms 没回、
 *       那条链路没了）回 1003，<b>不重投</b>——它可能已经执行；之后才到的应答由调用方丢弃（{@link #takeAnswered} 认不出）。</li>
 *   <li><b>按发出时的链路认领应答</b>，与会话现在绑在哪个场景无关：换节点时，源节点对在途请求的应答会在会话改绑之后才到。</li>
 *   <li><b>单向消息</b>（移动等，没有应答）不占在途：前面没有排着的就直接发，有就跟在后面；队头在等重投时不陪它等。</li>
 *   <li><b>旧路由标记</b>：发出时会话已不在收包时的那个场景，就在帧里带上，由 scene 决定这条在新场景里还能不能执行。</li>
 * </ul>
 * 只在会话所属的 EventLoop 上用，不加锁；本类不挂定时器，到点由调用方按 {@link #nextDueMs} 来 {@link #tick}。
 */
final class SceneRequestLane {

    /** 排队 + 在途的上限（C++ {@code kMaxSceneLaneDepth}）。 */
    static final int MAX_DEPTH = 64;
    /** 重投间隔。 */
    static final long RETRY_INTERVAL_MS = 200L;
    /** 从收包算起，最多等这么久还没（重新）发出就回 1003。 */
    static final long MAX_WAIT_MS = 2_000L;
    /** 一条请求发出后最多等这么久。不变式：本值 + {@link #MAX_WAIT_MS} + 1 s ≤ 客户端请求超时 15 s。 */
    static final long IN_FLIGHT_TIMEOUT_MS = 12_000L;
    /** {@link #nextDueMs}：现在没有要等的事。 */
    static final long NOTHING_DUE = Long.MAX_VALUE;

    /** 会话此刻在哪个场景：节点、链路代次、场景实例（0 = 不在场景里，或正在换图、还不知道新的）。 */
    record RouteKey(int sceneNodeId, long linkGen, long sceneId) {
    }

    /** 车道要会话层做的事（{@link ClientDispatcher} 实现）。 */
    interface Sender {
        RouteKey currentRoute();

        /** 按会话当前的场景绑定发出。返回 {@code FORWARDED}，或确定没有发出的原因（{@code NOT_IN_SCENE} / {@code LINK_UNAVAILABLE}）。 */
        RequestResult sendToScene(ClientRequest request, boolean receivedOnPreviousRoute);

        /** 回带请求 id 的信封错误。 */
        void failRequest(ClientRequest request, int tipId);

        /** 一条消息在 gate 的去向定了；每条恰好一次。 */
        void count(MessageRoute route, RequestResult result);

        void event(SceneLaneEvent event);
    }

    private static final class Entry {
        final MessageRoute route;
        final ClientRequest request;
        final boolean oneWay;
        final RouteKey receivedOn;
        final long receivedAtMs;
        /** 最近一次发出走的路由；null = 从没发出过（去向还没计）。 */
        RouteKey sentOn;
        long sentAtMs;

        Entry(MessageRoute route, ClientRequest request, RouteKey receivedOn, long receivedAtMs) {
            this.route = route;
            this.request = request;
            // shortcut: 请求号为 0 的请求没法跟应答对上，按单向消息发（保序、不等它回来）；客户端从 1 起编号，要支持 0 得给链路帧加发送序号
            this.oneWay = !route.hasResponse() || request.getId() == 0L;
            this.receivedOn = receivedOn;
            this.receivedAtMs = receivedAtMs;
        }
    }

    private final ArrayDeque<Entry> queue = new ArrayDeque<>();
    private Entry inFlight;
    /** 队头是一条等重投的请求，到 {@link #retryAtMs} 才能再发。这期间没有在途。 */
    private boolean holding;
    private long retryAtMs;
    private boolean redirected;

    /** 还有在途或排着的（排空迁移遇到就跳过这个会话）。 */
    boolean hasPendingWork() {
        return inFlight != null || !queue.isEmpty();
    }

    int depth() {
        return queue.size() + (inFlight == null ? 0 : 1);
    }

    /** 下一次必须 {@link #tick} 的时刻。 */
    long nextDueMs() {
        if (inFlight != null) {
            return inFlight.sentAtMs + IN_FLIGHT_TIMEOUT_MS;
        }
        return holding ? retryAtMs : NOTHING_DUE;
    }

    /** 收到一条发往 scene 的消息：能发就发，不能就排着；排满时请求回 1008、单向消息丢弃。 */
    void submit(MessageRoute route, ClientRequest request, long nowMs, Sender sender) {
        Entry entry = new Entry(route, request, sender.currentRoute(), nowMs);
        if (entry.oneWay && (queue.isEmpty() || holding)) {
            deliver(entry, nowMs, sender);
            return;
        }
        if (depth() >= MAX_DEPTH) {
            sender.count(route, RequestResult.LANE_FULL);
            if (!entry.oneWay) {
                sender.failRequest(request, ClientDispatcher.TIP_RATE_LIMIT_EXCEEDED);
            }
            return;
        }
        queue.addLast(entry);
        pump(nowMs, sender);
    }

    /**
     * 认领一条应答：确实是在途那条就结束它、返回它的路由；否则返回 null（迟到的应答，已回过 1003，丢弃）。
     * 调用方把应答发给客户端之后再 {@link #tick}，下一条请求才不会抢在应答前面。
     */
    MessageRoute takeAnswered(int sceneNodeId, long linkGen, long requestId) {
        if (!inFlightOn(sceneNodeId, linkGen) || inFlight.request.getId() != requestId) {
            return null;
        }
        MessageRoute route = inFlight.route;
        inFlight = null;
        return route;
    }

    /**
     * scene 说这条确定没执行、稍后再投：放回队头等 {@value #RETRY_INTERVAL_MS} ms；已等满或会话已重定向的回 1003。
     *
     * @return false = 不是在途那条（迟到）
     */
    boolean onRetryLater(int sceneNodeId, long linkGen, long requestId, long nowMs, Sender sender) {
        if (!inFlightOn(sceneNodeId, linkGen) || inFlight.request.getId() != requestId) {
            return false;
        }
        Entry entry = inFlight;
        inFlight = null;
        if (redirected || waitedTooLong(entry, nowMs)) {
            abandon(entry, RequestResult.QUEUE_EXPIRED, sender);
            pump(nowMs, sender);
            return true;
        }
        sender.event(SceneLaneEvent.HELD);
        queue.addFirst(entry);
        holding = true;
        retryAtMs = nowMs + RETRY_INTERVAL_MS;
        List<Entry> oneWays = queue.stream().filter(e -> e.oneWay).toList();
        queue.removeIf(e -> e.oneWay);
        oneWays.forEach(e -> deliver(e, nowMs, sender));
        return true;
    }

    /** 这条链路上的在途请求再也等不到应答：回 1003，接着发下一条。 */
    void onLinkLost(int sceneNodeId, long linkGen, long nowMs, Sender sender) {
        if (inFlightOn(sceneNodeId, linkGen)) {
            loseInFlight(sender);
            pump(nowMs, sender);
        }
    }

    /** 看在途等满没有、重投到点没有，能发的往下发。 */
    void tick(long nowMs, Sender sender) {
        if (inFlight != null && nowMs - inFlight.sentAtMs >= IN_FLIGHT_TIMEOUT_MS) {
            loseInFlight(sender);
        }
        pump(nowMs, sender);
    }

    /** 会话要推 124 了：排着的请求逐条回 1003、单向消息丢弃；在途那条照常等它的应答。 */
    void onRedirect(Sender sender) {
        redirected = true;
        holding = false;
        for (Entry entry; (entry = queue.pollFirst()) != null; ) {
            abandon(entry, RequestResult.REDIRECTED, sender);
        }
    }

    /** 会话要关了：不再回执，只把从没发出过的计上去向。 */
    void discard(RequestResult result, Sender sender) {
        inFlight = null;
        holding = false;
        for (Entry entry; (entry = queue.pollFirst()) != null; ) {
            if (entry.sentOn == null) {
                sender.count(entry.route, result);
            }
        }
    }

    private void pump(long nowMs, Sender sender) {
        for (Entry head; (head = queue.peekFirst()) != null; ) {
            if (!head.oneWay && (inFlight != null || holding && nowMs < retryAtMs)) {
                return;
            }
            queue.pollFirst();
            holding = false;
            deliver(head, nowMs, sender);
        }
    }

    private void deliver(Entry entry, long nowMs, Sender sender) {
        if (waitedTooLong(entry, nowMs)) {
            abandon(entry, RequestResult.QUEUE_EXPIRED, sender);
            return;
        }
        RouteKey route = sender.currentRoute();
        boolean previousRoute = !route.equals(entry.receivedOn);
        RequestResult result = sender.sendToScene(entry.request, previousRoute);
        if (result != RequestResult.FORWARDED) {
            // 没有发出：当场告诉客户端，不留着等场景回来（与 C++ 同；单向消息也回）
            settle(entry, result, sender);
            sender.failRequest(entry.request, ClientDispatcher.TIP_SERVICE_UNAVAILABLE);
            return;
        }
        if (entry.sentOn == null) {
            sender.count(entry.route, RequestResult.FORWARDED);
        }
        if (previousRoute) {
            sender.event(SceneLaneEvent.SENT_ON_PREVIOUS_ROUTE);
        }
        entry.sentOn = route;
        entry.sentAtMs = nowMs;
        if (!entry.oneWay) {
            inFlight = entry;
        }
    }

    /** 不再发这条：请求回 1003，单向消息丢弃。 */
    private static void abandon(Entry entry, RequestResult result, Sender sender) {
        settle(entry, result, sender);
        if (!entry.oneWay) {
            sender.failRequest(entry.request, ClientDispatcher.TIP_SERVICE_UNAVAILABLE);
        }
    }

    /** 记下没有发出去的结局。发出过又等重投的已经计过 {@code FORWARDED}，这里另记事件，去向不重复计。 */
    private static void settle(Entry entry, RequestResult result, Sender sender) {
        if (entry.sentOn == null) {
            sender.count(entry.route, result);
        } else {
            sender.event(SceneLaneEvent.HOLD_FAILED);
        }
    }

    private void loseInFlight(Sender sender) {
        ClientRequest request = inFlight.request;
        inFlight = null;
        sender.event(SceneLaneEvent.IN_FLIGHT_LOST);
        sender.failRequest(request, ClientDispatcher.TIP_SERVICE_UNAVAILABLE);
    }

    private boolean inFlightOn(int sceneNodeId, long linkGen) {
        return inFlight != null && inFlight.sentOn.sceneNodeId() == sceneNodeId && inFlight.sentOn.linkGen() == linkGen;
    }

    private static boolean waitedTooLong(Entry entry, long nowMs) {
        return nowMs - entry.receivedAtMs > MAX_WAIT_MS;
    }
}
