package com.game.match.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.game.api.proto.AbandonedEnter;
import com.game.api.proto.Ack;
import com.game.api.proto.ClientCall;
import com.game.api.proto.ClientReply;
import com.game.api.proto.SessionClosed;
import com.game.api.proto.SessionContext;
import com.game.common.GameNamespace;
import com.game.common.deadline.Deadline;
import com.game.common.id.Snowflake;
import com.game.contract.MessageIdRegistry;
import com.game.discovery.RedisKeys;
import com.game.match.MatchProperties;
import com.game.match.challenge.ChallengeHandlers;
import com.game.match.challenge.ChallengeService;
import com.game.match.challenge.ChallengeStore;
import com.game.match.dispatch.MatchMethodHandler.Reply;
import com.game.match.id.MatchIds;
import com.game.match.jianghu.JianghuDuelService;
import com.game.match.metrics.MatchMetrics;
import com.game.match.metrics.MetricLabels;
import com.game.match.queue.QueueHandlers;
import com.game.match.queue.QueueService;
import com.game.match.ranked.RankedService;
import com.game.match.ranked.RankedStore;
import com.game.match.ranked.RankedTables;
import com.game.match.reissue.BattleTicketReissue;
import com.game.match.reissue.ReissueHandler;
import com.game.match.report.BattleReportHandlers;
import com.game.match.report.BattleReportStore;
import com.game.match.report.TrialChallengeCardHandlers;
import com.game.match.report.TrialChallengeCardStore;
import com.game.match.script.BattleScriptCatalog;
import com.game.match.script.BattleScriptService;
import com.game.match.script.BattleScriptStore;
import com.game.match.script.BattleScriptValidator;
import com.game.match.support.MatchTip;
import com.game.match.support.MatchTips;
import com.game.match.testing.FakeBattleNode;
import com.game.match.testing.FakeGatherLauncher;
import com.game.match.testing.FakePlacementDialer;
import com.game.match.testing.FakePlayerStatus;
import com.game.match.testing.FixedRatingReader;
import com.game.match.testing.InMemoryPlacementStore;
import com.game.match.testing.InMemoryTicketStore;
import com.game.match.testing.RecordingPushes;
import com.game.match.ticket.DefaultTicketHealing;
import com.game.match.ticket.TicketState;
import com.game.match.tournament.TournamentService;
import com.game.match.tournament.TournamentStore;
import com.game.proto.RequestBattleTicketRequest;
import com.game.proto.RequestBattleTicketResponse;
import com.game.proto.TipInfoMessage;
import com.game.proto.match.BattleWatchSummary;
import com.game.proto.match.ChallengePlayerRequest;
import com.game.proto.match.ChallengePlayerResponse;
import com.game.proto.match.GetQueueStatusResponse;
import com.game.proto.match.JoinQueueRequest;
import com.game.proto.match.JoinQueueResponse;
import com.game.proto.match.ListWatchableBattlesRequest;
import com.game.proto.match.ListWatchableBattlesResponse;
import com.game.proto.match.QueueState;
import com.game.proto.match.RespondChallengeRequest;
import com.game.proto.match.RespondChallengeResponse;
import com.game.proto.match.WatchBattleRequest;
import com.game.proto.match.WatchBattleResponse;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Parser;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * 客户端入口（match-spec §9.9、§8.1）：从 Dubbo 提供方 {@link MatchClientMessageService} 进，经真的派发器与真的 {@code match-worker} 工作池，
 * 到 10 个号各自的处理器。
 *
 * <p>分两层：
 * <ul>
 *   <li><b>派发层的机制</b>用带探针的替身处理器钉（{@link #businessHandlers()}，按 §8.1 写）：按号选处理器、投到工作池、截止与会话原样交到、
 *       应答体 / 信封的翻译、未知号与解析失败回信封 1003、过载时不调 {@code handle} 而按该方法的过载应答回（M29）。当场回的两个号
 *       （156 / 154）用的是真处理器（{@link InlineHandlers}），§8.1 的那两行逐格钉住。163 / 164 在这一层同样是替身：
 *       它们的过载口径（163 in-band 16004、164 信封 1003，spectate-spec §4.11）在这里钉，真语义由观战包自己的测试钉。</li>
 *   <li><b>§8.1 整张表对着真处理器再钉一遍</b>（最后一节「真处理器」）：进程里实际登记的处理器里不属于观战包的八个——排队三个、补签一个、切磋两个、
 *       当场回的两个，依赖用 {@code testing} 包的替身——经同一个派发器与工作池：过载时 157 / 152 / 151 / 179 回 in-band 16004、
 *       148 / 153 回信封 1003 且一条依赖都没碰；依赖故障时 148 / 153 回信封 1003、157 / 179 回 in-band 16004；正常路径走得通。
 *       163 / 164 的真处理器在观战包（批次 6.5）；「十个号都有处理器」由 {@code MatchApplicationContextTest} 对着真实装配钉。</li>
 * </ul>
 */
class MatchClientMessageServiceTest {

    private static final RedisKeys REDIS_KEYS = new RedisKeys(GameNamespace.of("game"));

    private static final MessageIdRegistry REGISTRY = MessageIdRegistry.loadFromClasspath();
    /** 字段 1 声明成长度前缀、长度却超出剩余字节：任何消息类型都解析不了。 */
    private static final ByteString TRUNCATED = ByteString.copyFrom(new byte[] {0x0A, 0x7F, 0x01});

    private static final List<String> FEATURE_METHODS = List.of(
            MatchMethods.LIST_BATTLE_REPORTS, MatchMethods.GET_BATTLE_REPORT,
            MatchMethods.LIST_BATTLE_SCRIPTS, MatchMethods.SUBMIT_BATTLE_SCRIPT,
            MatchMethods.DELETE_BATTLE_SCRIPT, MatchMethods.SET_BATTLE_SCRIPT_LOADOUT,
            MatchMethods.GET_RANKED_PROFILE, MatchMethods.SAVE_RANKED_PRESET,
            MatchMethods.UPDATE_RANKED_COSMETIC, MatchMethods.GET_RANKED_BATTLE_RESULT,
            MatchMethods.GET_TOURNAMENT_OVERVIEW, MatchMethods.CREATE_TOURNAMENT_SQUAD,
            MatchMethods.INVITE_TOURNAMENT_MEMBER, MatchMethods.RESPOND_TOURNAMENT_INVITE,
            MatchMethods.LEAVE_TOURNAMENT_SQUAD, MatchMethods.UPDATE_TOURNAMENT_LINEUP,
            MatchMethods.REGISTER_TOURNAMENT_SQUAD, MatchMethods.LIST_TOURNAMENT_STANDINGS,
            MatchMethods.START_TOURNAMENT_MATCH, MatchMethods.CHEER_TOURNAMENT_SQUAD,
            MatchMethods.CLAIM_TOURNAMENT_REWARD,
            MatchMethods.SEND_TOURNAMENT_SPECTATE_CHEER,
            MatchMethods.GET_TOURNAMENT_SPECTATE_CHEER,
            MatchMethods.UPDATE_TOURNAMENT_SQUAD_EMBLEM, MatchMethods.START_TOURNAMENT_WARMUP,
            MatchMethods.PREDICT_TOURNAMENT_MATCH, MatchMethods.GET_TOURNAMENT_PREDICTION_BOARD,
            MatchMethods.BAN_TOURNAMENT_LEYLINE, MatchMethods.GET_TOURNAMENT_HIGHLIGHTS,
            MatchMethods.GM_ADVANCE_TOURNAMENT_STAGE,
            MatchMethods.CREATE_JIANGHU_DUEL_INVITE, MatchMethods.CONFIRM_JIANGHU_DUEL_MEMBER,
            MatchMethods.RESPOND_JIANGHU_DUEL_INVITE, MatchMethods.LIST_JIANGHU_GRUDGES,
            MatchMethods.DISMISS_JIANGHU_GRUDGE,
            MatchMethods.CREATE_TRIAL_CHALLENGE_CARD, MatchMethods.GET_TRIAL_CHALLENGE_CARD,
            MatchMethods.GET_SHARED_TRIAL_REPLAY,
            MatchMethods.LIST_TACTICAL_PUZZLES, MatchMethods.GET_TACTICAL_PUZZLE,
            MatchMethods.SAVE_TACTICAL_PUZZLE_DRAFT, MatchMethods.DELETE_TACTICAL_PUZZLE,
            MatchMethods.START_TACTICAL_PUZZLE_BATTLE, MatchMethods.LIKE_TACTICAL_PUZZLE,
            MatchMethods.GET_TACTICAL_PUZZLE_SOLUTION_REPLAY,
            MatchMethods.SEND_BATTLE_SPECTATE_CHAT, MatchMethods.PULL_BATTLE_SPECTATE_CHAT);

    private static final List<String> INLINE = List.of(
            MatchMethods.NOTIFY_CHALLENGE_INVITE, MatchMethods.NOTIFY_CHALLENGE_RESULT,
            MatchMethods.NOTIFY_JIANGHU_DUEL_INVITE, MatchMethods.NOTIFY_JIANGHU_DUEL_STATUS);

    private static final Map<String, Integer> IDS = new java.util.HashMap<>(Map.of(
            MatchMethods.JOIN_QUEUE, 157, MatchMethods.CANCEL_QUEUE, 148, MatchMethods.GET_QUEUE_STATUS, 153,
            MatchMethods.CHALLENGE_PLAYER, 152, MatchMethods.RESPOND_CHALLENGE, 151, MatchMethods.REQUEST_BATTLE_TICKET, 179,
            MatchMethods.NOTIFY_CHALLENGE_INVITE, 156, MatchMethods.NOTIFY_CHALLENGE_RESULT, 154,
            MatchMethods.WATCH_BATTLE, 163, MatchMethods.LIST_WATCHABLE_BATTLES, 164));
    static {
        IDS.put(MatchMethods.GET_NETWORK_PROBE_PLAN, REGISTRY.requireId(MatchMethods.SERVICE, MatchMethods.GET_NETWORK_PROBE_PLAN));
        IDS.put(MatchMethods.COMMIT_NETWORK_PROBE, REGISTRY.requireId(MatchMethods.SERVICE, MatchMethods.COMMIT_NETWORK_PROBE));
        for (String method : FEATURE_METHODS) {
            IDS.put(method, REGISTRY.requireId(MatchMethods.SERVICE, method));
        }
        for (String method : INLINE) {
            IDS.putIfAbsent(method, REGISTRY.requireId(MatchMethods.SERVICE, method));
        }
    }

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final MatchMetrics metrics = new MatchMetrics(meters, new MetricLabels(id -> false));
    private final Map<String, Business> business = businessHandlers();
    private MatchWorkerPool pool;

    @AfterEach
    void closePool() {
        business.values().forEach(Business::unblock);
        if (pool != null) {
            pool.close();
        }
    }

    // ================================================================ 八个业务号的替身（真处理器在各自的包里测）

    /**
     * 一个业务号的替身：按契约的请求类型解析请求体；正常应答与过载应答各一份；记下被调的次数、线程、会话、请求体与截止；可以卡住（占住工作线程）。
     */
    private static final class Business implements MatchMethodHandler {
        final String method;
        final Parser<?> requestParser;
        final Reply overloadReply;
        final AtomicInteger handled = new AtomicInteger();
        final AtomicInteger overloads = new AtomicInteger();
        final AtomicReference<String> thread = new AtomicReference<>();
        final AtomicReference<SessionContext> session = new AtomicReference<>();
        final AtomicReference<ByteString> body = new AtomicReference<>();
        final AtomicReference<Deadline> deadline = new AtomicReference<>();
        volatile Reply reply;
        volatile RuntimeException error;
        volatile CountDownLatch block;
        final CountDownLatch entered = new CountDownLatch(1);

        Business(String method, Reply reply, Reply overloadReply) {
            this.method = method;
            this.requestParser = REGISTRY.byId(IDS.get(method)).orElseThrow().requestPrototype().getParserForType();
            this.reply = reply;
            this.overloadReply = overloadReply;
        }

        void unblock() {
            CountDownLatch latch = block;
            if (latch != null) {
                latch.countDown();
            }
        }

        @Override
        public String method() {
            return method;
        }

        @Override
        public Reply handle(SessionContext session, ByteString body, Deadline deadline) throws InvalidProtocolBufferException {
            requestParser.parseFrom(body);
            handled.incrementAndGet();
            this.thread.set(Thread.currentThread().getName());
            this.session.set(session);
            this.body.set(body);
            this.deadline.set(deadline);
            entered.countDown();
            CountDownLatch latch = block;
            if (latch != null) {
                try {
                    latch.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (error != null) {
                throw error;
            }
            return reply;
        }

        @Override
        public Reply onOverload() {
            overloads.incrementAndGet();
            return overloadReply;
        }
    }

    /**
     * 八个业务号：正常应答各不相同（好认出是谁回的）；过载应答按 §8.1「工作池满 / 排队超预算」一列——有 in-band 错误字段的 157 / 152 / 151 / 179 / 163
     * 回 in-band 16004，只能用信封的 148 / 153 / 164 回信封 1003。
     */
    private static Map<String, Business> businessHandlers() {
        Map<String, Business> handlers = new LinkedHashMap<>();
        add(handlers, new Business(MatchMethods.JOIN_QUEUE, Reply.body(MatchTips.joinAccepted("ticket-157")),
                Reply.body(MatchTips.joinRejected(MatchTip.BUSY))));
        add(handlers, new Business(MatchMethods.CANCEL_QUEUE, Reply.empty(), Reply.envelope(MatchTips.SERVICE_UNAVAILABLE)));
        add(handlers, new Business(MatchMethods.GET_QUEUE_STATUS,
                Reply.body(GetQueueStatusResponse.newBuilder().setState(QueueState.QUEUE_STATE_QUEUED).setQueuedSeconds(3).build()),
                Reply.envelope(MatchTips.SERVICE_UNAVAILABLE)));
        add(handlers, new Business(MatchMethods.CHALLENGE_PLAYER, Reply.body(MatchTips.challengeSent(152_000)),
                Reply.body(MatchTips.challengeRejected(MatchTip.BUSY))));
        add(handlers, new Business(MatchMethods.RESPOND_CHALLENGE, Reply.body(MatchTips.respondRejected(MatchTip.CHALLENGE_EXPIRED)),
                Reply.body(MatchTips.respondRejected(MatchTip.BUSY))));
        add(handlers, new Business(MatchMethods.REQUEST_BATTLE_TICKET, Reply.body(MatchTips.reissueRejected(MatchTip.REISSUE_BATTLE_GONE)),
                Reply.body(MatchTips.reissueRejected(MatchTip.BUSY))));
        add(handlers, new Business(MatchMethods.WATCH_BATTLE, Reply.body(MatchTips.watchAccepted(163_000)),
                Reply.body(MatchTips.watchRejected(MatchTip.BUSY))));
        add(handlers, new Business(MatchMethods.LIST_WATCHABLE_BATTLES,
                Reply.body(ListWatchableBattlesResponse.newBuilder().addBattles(BattleWatchSummary.newBuilder().setBattleId(164_000)).build()),
                Reply.envelope(MatchTips.SERVICE_UNAVAILABLE)));
        add(handlers,new Business(MatchMethods.GET_NETWORK_PROBE_PLAN,Reply.body(com.game.proto.match.GetNetworkProbePlanResponse.getDefaultInstance()),Reply.envelope(MatchTips.SERVICE_UNAVAILABLE)));
        add(handlers,new Business(MatchMethods.COMMIT_NETWORK_PROBE,Reply.body(com.game.proto.match.CommitNetworkProbeResponse.getDefaultInstance()),Reply.envelope(MatchTips.SERVICE_UNAVAILABLE)));
        for (String method : FEATURE_METHODS) {
            add(handlers, new Business(method, Reply.empty(), Reply.envelope(MatchTips.SERVICE_UNAVAILABLE)));
        }
        return handlers;
    }

    private static void add(Map<String, Business> handlers, Business handler) {
        handlers.put(handler.method, handler);
    }

    // ================================================================ 装配

    private MatchClientMessageService service(int threads, int queue, long budgetMillis) {
        pool = new MatchWorkerPool(threads, queue, Duration.ofSeconds(2));
        pool.bindTo(meters);
        InlineHandlers inline = new InlineHandlers();
        List<MatchMethodHandler> all = new ArrayList<>(business.values());
        all.add(inline.notifyChallengeInviteUplinkHandler());
        all.add(inline.notifyChallengeResultUplinkHandler());
        all.add(new InlineHandlers.Inline(
                MatchMethods.NOTIFY_JIANGHU_DUEL_INVITE,
                REGISTRY.byId(IDS.get(MatchMethods.NOTIFY_JIANGHU_DUEL_INVITE)).orElseThrow().requestPrototype().getParserForType(),
                Reply.empty()));
        all.add(new InlineHandlers.Inline(
                MatchMethods.NOTIFY_JIANGHU_DUEL_STATUS,
                REGISTRY.byId(IDS.get(MatchMethods.NOTIFY_JIANGHU_DUEL_STATUS)).orElseThrow().requestPrototype().getParserForType(),
                Reply.empty()));
        return new MatchClientMessageService(new MatchDispatcher(REGISTRY, all, pool, metrics, budgetMillis));
    }

    private MatchClientMessageService service() {
        return service(4, 64, 4500);
    }

    private static SessionContext session(long playerId) {
        return SessionContext.newBuilder().setGateNodeId(3).setGateInstanceId(FakePlayerStatus.GATE_INSTANCE).setSessionId(FakePlayerStatus.sessionIdOf(playerId)).setZoneId(1).setAccount("acc-21")
                .setPlayerId(playerId).build();
    }

    private static ClientCall call(int messageId, ByteString body, long playerId) {
        return ClientCall.newBuilder().setMessageId(messageId).setRequestId(77).setBody(body).setSession(session(playerId)).build();
    }

    private static ClientCall call(String method) {
        return call(IDS.get(method), ByteString.EMPTY, 1001);
    }

    private static ClientReply await(CompletableFuture<ClientReply> future) throws Exception {
        return future.get(10, TimeUnit.SECONDS);
    }

    private double requests(String method, String result) {
        return meters.get("game.match.requests").tag("method", method).tag("result", result).timer().count();
    }

    private static void assertInBandBusy(TipInfoMessage tip) {
        assertThat(tip.getId()).isEqualTo(16004);
        assertThat(tip.getParametersList()).isEmpty();
    }

    // ================================================================ 10 个号的派发

    @Test
    void 契约的十个号都有处理器_号与方法一一对应() {
        service();
        for (String method : MatchMethods.ALL) {
            assertThat(REGISTRY.requireId(MatchMethods.SERVICE, method)).as(method).isEqualTo(IDS.get(method));
        }
        assertThat(IDS.keySet()).containsExactlyInAnyOrderElementsOf(MatchMethods.ALL);
    }

    @Test
    void 八个业务号各自派到自己的处理器_在match_worker线程上_会话请求体截止原样交到() throws Exception {
        MatchClientMessageService service = service();
        ByteString body = JoinQueueRequest.newBuilder().setModeValue(3).setBattleConfigId(7).build().toByteString();

        for (Business target : business.values()) {
            // 同一份字节对八个请求类型都是合法消息：字段号对不上或线型不符的字段按未知字段处理，不报错
            ClientReply reply = await(service.handle(call(IDS.get(target.method), body, 1001)));

            assertThat(target.handled).as(target.method).hasValue(1);
            assertThat(target.thread.get()).as(target.method).startsWith("match-worker-");
            assertThat(target.session.get()).as("会话上下文原样交到").isEqualTo(session(1001));
            assertThat(target.body.get()).isEqualTo(body);
            assertThat(target.deadline.get().remainingMillis()).as("截止 = 受理时刻 + 4500 ms").isBetween(1L, 4500L);
            assertThat(reply.getTipId()).as(target.method).isZero();
            assertThat(reply.getBody()).as(target.method).isEqualTo(((Reply.Body) target.reply).bytes());
            assertThat(reply.getDirectivesList()).as("match 不产生会话指令").isEmpty();
            assertThat(reply.getTipParametersList()).isEmpty();
        }
        assertThat(business.values()).as("每个处理器恰好被自己的号调到一次").allSatisfy(h -> assertThat(h.handled).hasValue(1));
        assertThat(JoinQueueResponse.parseFrom(await(service.handle(call(MatchMethods.JOIN_QUEUE))).getBody()).getQueueTicket()).isEqualTo("ticket-157");
        assertThat(ChallengePlayerResponse.parseFrom(await(service.handle(call(MatchMethods.CHALLENGE_PLAYER))).getBody()).getChallengeId())
                .isEqualTo(152_000);
    }

    @Test
    void 取消排队148成功_应答Empty_tip为0_gate据此不回包() throws Exception {
        ClientReply reply = await(service().handle(call(MatchMethods.CANCEL_QUEUE)));

        assertThat(reply.getTipId()).isZero();
        assertThat(reply.getBody().isEmpty()).isTrue();
        assertThat(REGISTRY.byId(148).orElseThrow().responsePrototype()).as("应答类型是 Empty：gate 的规则是 Empty 且 tip 0 不回包")
                .isInstanceOf(com.game.proto.Empty.class);
    }

    @Test
    void 当场回的两个号_在调用线程上完成_不进工作池_不看会话有没有玩家() throws Exception {
        MatchClientMessageService service = service();

        for (long playerId : new long[] {1001, 0}) {
            for (String method : INLINE) {
                CompletableFuture<ClientReply> future = service.handle(call(IDS.get(method), ByteString.EMPTY, playerId));
                assertThat(future).as("%s player=%d 当场完成", method, playerId).isDone();
                assertThat(future.get().getTipId()).as(method).isZero();
                assertThat(future.get().getDirectivesList()).isEmpty();
            }
            ClientReply invite = await(service.handle(call(156, ByteString.EMPTY, playerId)));
            ClientReply result = await(service.handle(call(154, ByteString.EMPTY, playerId)));

            assertThat(invite.getBody().isEmpty()).as("156 上行：Empty").isTrue();
            assertThat(result.getBody().isEmpty()).as("154 上行：Empty").isTrue();
        }
        assertThat(business.values()).allSatisfy(h -> assertThat(h.handled).hasValue(0));
        assertThat(meters.get("executor.completed").tag("name", "match-worker").functionCounter().count()).as("工作池一个任务都没跑过").isZero();
        assertThat(meters.get("executor.queued").tag("name", "match-worker").gauge().value()).isZero();
        assertThat(requests("NotifyChallengeInvite", "ok")).isEqualTo(4);
        assertThat(requests("NotifyChallengeResult", "ok")).isEqualTo(4);
    }

    @Test
    void 观战163与可观战列表164不再当场回_与别的业务号一样交给处理器_应答原样带回() throws Exception {
        MatchClientMessageService service = service();

        ClientReply watch = await(service.handle(call(163, WatchBattleRequest.newBuilder().setBattleId(77).build().toByteString(), 1001)));
        ClientReply list = await(service.handle(call(164, ListWatchableBattlesRequest.newBuilder().setLimit(6).build().toByteString(), 0)));

        assertThat(watch.getTipId()).isZero();
        assertThat(WatchBattleResponse.parseFrom(watch.getBody()).getBattleId()).isEqualTo(163_000);
        assertThat(WatchBattleResponse.parseFrom(watch.getBody()).hasErrorMessage()).as("成功应答不带 error_message").isFalse();
        assertThat(list.getTipId()).isZero();
        assertThat(ListWatchableBattlesResponse.parseFrom(list.getBody()).getBattlesList()).extracting(BattleWatchSummary::getBattleId)
                .containsExactly(164_000L);
        assertThat(business.get(MatchMethods.WATCH_BATTLE).handled).hasValue(1);
        assertThat(business.get(MatchMethods.WATCH_BATTLE).thread.get()).as("没有自带执行器的处理器跑在 match-worker 上").startsWith("match-worker-");
        assertThat(business.get(MatchMethods.LIST_WATCHABLE_BATTLES).handled).hasValue(1);
        assertThat(business.get(MatchMethods.LIST_WATCHABLE_BATTLES).session.get().getPlayerId()).as("164 不看身份：会话原样交到").isZero();
    }

    // ================================================================ 信封 1003：未知号、解析失败、处理器回信封、处理器异常

    @Test
    void 未知号_契约外的号与别的服务的号_都回信封1003() throws Exception {
        MatchClientMessageService service = service();

        for (int messageId : new int[] {0, 1, 150, 155, 211, 99_999, -5}) {
            ClientReply reply = await(service.handle(call(messageId, ByteString.EMPTY, 1001)));
            assertThat(reply.getTipId()).as("message_id=%d", messageId).isEqualTo(1003);
            assertThat(reply.getBody().isEmpty()).isTrue();
            assertThat(reply.getTipParametersList()).isEmpty();
        }
        assertThat(requests("unknown", "unsupported")).isEqualTo(7);
        assertThat(business.values()).allSatisfy(h -> assertThat(h.handled).hasValue(0));
    }

    @Test
    void 请求体解析失败_十个号都回信封1003() throws Exception {
        MatchClientMessageService service = service();

        for (String method : MatchMethods.ALL) {
            ClientReply reply = await(service.handle(call(IDS.get(method), TRUNCATED, 1001)));
            assertThat(reply.getTipId()).as(method).isEqualTo(1003);
            assertThat(reply.getBody().isEmpty()).as(method).isTrue();
            assertThat(requests(method, "bad_request")).as(method).isEqualTo(1);
        }
        assertThat(business.values()).as("解析失败的请求没有进入业务").allSatisfy(h -> assertThat(h.handled).hasValue(0));
    }

    @Test
    void 处理器回信封_取消与查状态的依赖故障_原样成tip_id_不带应答体() throws Exception {
        business.get(MatchMethods.CANCEL_QUEUE).reply = Reply.envelope(1003);
        business.get(MatchMethods.GET_QUEUE_STATUS).reply = Reply.envelope(1003);
        MatchClientMessageService service = service();

        for (String method : List.of(MatchMethods.CANCEL_QUEUE, MatchMethods.GET_QUEUE_STATUS)) {
            ClientReply reply = await(service.handle(call(method)));
            assertThat(reply.getTipId()).as(method).isEqualTo(1003);
            assertThat(reply.getBody().isEmpty()).isTrue();
            assertThat(reply.getTipParametersList()).as("信封不带 parameters").isEmpty();
            assertThat(requests(method, "failed")).isEqualTo(1);
        }
    }

    @Test
    void 处理器抛未分类的异常_信封1003_future正常完成() throws Exception {
        business.get(MatchMethods.REQUEST_BATTLE_TICKET).error = new IllegalStateException("实现 bug");

        CompletableFuture<ClientReply> future = service().handle(call(MatchMethods.REQUEST_BATTLE_TICKET));

        assertThat(await(future).getTipId()).isEqualTo(1003);
        assertThat(future).isCompleted();
        assertThat(requests("RequestBattleTicket", "error")).isEqualTo(1);
    }

    // ================================================================ 过载（M29）

    /** 把唯一的工作线程卡在一条 153 上，再塞一条占满队列；返回这两条的 future。 */
    private List<CompletableFuture<ClientReply>> saturate(MatchClientMessageService service) throws Exception {
        Business status = business.get(MatchMethods.GET_QUEUE_STATUS);
        status.block = new CountDownLatch(1);
        CompletableFuture<ClientReply> running = service.handle(call(MatchMethods.GET_QUEUE_STATUS));
        assertThat(status.entered.await(5, TimeUnit.SECONDS)).as("第一条已经占住工作线程").isTrue();
        CompletableFuture<ClientReply> queued = service.handle(call(MatchMethods.GET_QUEUE_STATUS));
        return List.of(running, queued);
    }

    @Test
    void 工作池满_不调处理_有in_band错误字段的五个号回in_band的16004_只能用信封的三个号回信封1003() throws Exception {
        MatchClientMessageService service = service(1, 1, 4500);
        List<CompletableFuture<ClientReply>> occupying = saturate(service);
        Map<String, Integer> handledBefore = new LinkedHashMap<>();
        business.values().forEach(h -> handledBefore.put(h.method, h.handled.get()));

        CompletableFuture<ClientReply> join = service.handle(call(MatchMethods.JOIN_QUEUE));
        CompletableFuture<ClientReply> challenge = service.handle(call(MatchMethods.CHALLENGE_PLAYER));
        CompletableFuture<ClientReply> respond = service.handle(call(MatchMethods.RESPOND_CHALLENGE));
        CompletableFuture<ClientReply> reissue = service.handle(call(MatchMethods.REQUEST_BATTLE_TICKET));
        CompletableFuture<ClientReply> cancel = service.handle(call(MatchMethods.CANCEL_QUEUE));
        CompletableFuture<ClientReply> status = service.handle(call(MatchMethods.GET_QUEUE_STATUS));
        CompletableFuture<ClientReply> watch = service.handle(call(MatchMethods.WATCH_BATTLE));
        CompletableFuture<ClientReply> list = service.handle(call(MatchMethods.LIST_WATCHABLE_BATTLES));

        CompletableFuture<ClientReply> plan = service.handle(call(MatchMethods.GET_NETWORK_PROBE_PLAN));
        CompletableFuture<ClientReply> commit = service.handle(call(MatchMethods.COMMIT_NETWORK_PROBE));
        List<CompletableFuture<ClientReply>> featureCalls = new ArrayList<>();
        for (String method : FEATURE_METHODS) {
            featureCalls.add(service.handle(call(method)));
        }

        List<CompletableFuture<ClientReply>> allCalls = new ArrayList<>(
                List.of(join, challenge, respond, reissue, cancel, status, watch, list, plan, commit));
        allCalls.addAll(featureCalls);
        assertThat(allCalls).as("拒收当场应答，不等工作线程")
                .allSatisfy(f -> assertThat(f).isDone());
        assertThat(watch.get().getTipId()).as("163 有 in-band 错误字段").isZero();
        WatchBattleResponse watched = WatchBattleResponse.parseFrom(watch.get().getBody());
        assertInBandBusy(watched.getErrorMessage());
        assertThat(watched.getBattleId()).isZero();
        JoinQueueResponse joined = JoinQueueResponse.parseFrom(join.get().getBody());
        assertThat(join.get().getTipId()).as("in-band：信封不带 tip").isZero();
        assertThat(joined.getErrorCode()).isEqualTo(16004);
        assertInBandBusy(joined.getErrorMessage());
        assertThat(joined.getQueueTicket()).isEmpty();
        assertThat(challenge.get().getTipId()).isZero();
        assertInBandBusy(ChallengePlayerResponse.parseFrom(challenge.get().getBody()).getErrorMessage());
        assertThat(respond.get().getTipId()).isZero();
        assertInBandBusy(RespondChallengeResponse.parseFrom(respond.get().getBody()).getErrorMessage());
        assertThat(reissue.get().getTipId()).isZero();
        RequestBattleTicketResponse reissued = RequestBattleTicketResponse.parseFrom(reissue.get().getBody());
        assertInBandBusy(reissued.getErrorMessage());
        assertThat(reissued.hasAssignment()).isFalse();
        List<CompletableFuture<ClientReply>> envelopes = new ArrayList<>(List.of(cancel, status, list, plan, commit));
        envelopes.addAll(featureCalls);
        for (CompletableFuture<ClientReply> envelope : envelopes) {
            assertThat(envelope.get().getTipId()).as("无 in-band 错误字段的号：信封 1003").isEqualTo(1003);
            assertThat(envelope.get().getBody().isEmpty()).isTrue();
            assertThat(envelope.get().getTipParametersList()).isEmpty();
        }
        business.values().forEach(h -> {
            assertThat(h.handled).as("%s 过载时不调 handle", h.method).hasValue(handledBefore.get(h.method));
            assertThat(h.overloads).as(h.method).hasValue(1);
        });
        for (String method : business.keySet()) {
            assertThat(requests(method, "overloaded")).as(method).isEqualTo(1);
        }

        business.get(MatchMethods.GET_QUEUE_STATUS).unblock();
        assertThat(await(occupying.get(0)).getTipId()).as("占着线程的那条照常做完").isZero();
        assertThat(await(occupying.get(1)).getTipId()).as("排着队的那条在预算内轮到，照常做完").isZero();
    }

    @Test
    void 工作池满时_当场回的两个号不受影响() throws Exception {
        MatchClientMessageService service = service(1, 1, 4500);
        saturate(service);

        for (String method : INLINE) {
            CompletableFuture<ClientReply> future = service.handle(call(method));
            assertThat(future).as(method).isDone();
            assertThat(future.get().getTipId()).as(method).isZero();
            assertThat(future.get().getBody().isEmpty()).as(method).isTrue();
        }
    }

    @Test
    void 排队超预算_轮到执行时不再调处理_按过载应答回() throws Exception {
        MatchClientMessageService service = service(1, 8, 150);
        // 占住唯一的工作线程用的是不带预算的裸任务：用一条带 150 ms 预算的请求去占的话，工作线程是用到才建的，
        // 它得在 150 ms 之内被接手，慢机器上会先被判成排队超预算（本用例只留「至少等够」这一个方向的时间依赖）
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch occupied = new CountDownLatch(1);
        pool.execute(() -> {
            occupied.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertThat(occupied.await(5, TimeUnit.SECONDS)).as("唯一的工作线程已被占住").isTrue();

        CompletableFuture<ClientReply> join = service.handle(call(MatchMethods.JOIN_QUEUE));
        CompletableFuture<ClientReply> cancel = service.handle(call(MatchMethods.CANCEL_QUEUE));
        assertThat(join).as("进了队列，还没轮到").isNotDone();
        TimeUnit.MILLISECONDS.sleep(300); // 两条都在队列里等过了 150 ms 的预算
        release.countDown();

        JoinQueueResponse joined = JoinQueueResponse.parseFrom(await(join).getBody());
        assertThat(joined.getErrorCode()).isEqualTo(16004);
        assertInBandBusy(joined.getErrorMessage());
        assertThat(await(cancel).getTipId()).isEqualTo(1003);
        assertThat(business.get(MatchMethods.JOIN_QUEUE).handled).as("预算已用完：不再做事").hasValue(0);
        assertThat(business.get(MatchMethods.CANCEL_QUEUE).handled).hasValue(0);
        assertThat(requests("JoinQueue", "overloaded")).isEqualTo(1);
        assertThat(requests("CancelQueue", "overloaded")).isEqualTo(1);
    }

    // ================================================================ 真处理器（进程里实际登记的、不属于观战包的八个；依赖用 testing 包的替身）

    private final InMemoryTicketStore realTickets = new InMemoryTicketStore();
    private final FakePlayerStatus realPlayers = new FakePlayerStatus();
    private final FakeGatherLauncher realGather = new FakeGatherLauncher();
    private final InMemoryPlacementStore realPlacements = new InMemoryPlacementStore();
    private final ChallengeStore realChallenges = mock(ChallengeStore.class);

    /** 与各包的装配类（QueueConfiguration / ReissueConfiguration / ChallengeConfiguration / InlineHandlers）登记的是同一批处理器类。 */
    private List<MatchMethodHandler> realHandlers() {
        MatchProperties props = new MatchProperties(null, null, null, null, null, null, null, null, null, null, null, null);
        MatchIds ids = new MatchIds(new Snowflake(3), () -> true, () -> false);
        QueueService queue = new QueueService(props, com.game.match.testing.PlayModes.defaults(), realPlayers, realTickets, new DefaultTicketHealing(realTickets), new FixedRatingReader(),
                realGather, ids, metrics, REDIS_KEYS);
        ChallengeService challenge = new ChallengeService(new com.game.match.testing.PlayModes().open(com.game.match.support.MatchModes.PVP_CHALLENGE, 0).catalog(),
                realPlayers, realChallenges, ids, new RecordingPushes(), realGather, metrics,
                Runnable::run, 60_000, IDS.get(MatchMethods.NOTIFY_CHALLENGE_INVITE), IDS.get(MatchMethods.NOTIFY_CHALLENGE_RESULT));
        BattleTicketReissue reissue = new BattleTicketReissue(realPlacements, new FakePlacementDialer(new FakeBattleNode()), metrics);
        InlineHandlers inline = new InlineHandlers();
        BattleReportStore reports = mock(BattleReportStore.class);
        BattleScriptService scripts = new BattleScriptService(
                mock(BattleScriptStore.class), mock(BattleScriptCatalog.class), mock(BattleScriptValidator.Tables.class), () -> 1L);
        RankedService ranked = new RankedService(mock(RankedStore.class), mock(RankedTables.class), System::currentTimeMillis);
        TournamentService tournament = new TournamentService(mock(TournamentStore.class), () -> 1L, null, null, null, null, null, null, false);
        List<MatchMethodHandler> handlers = new ArrayList<>(List.of(
                new com.game.match.global.ProbeHandlers.Plan(() -> null),
                new com.game.match.global.ProbeHandlers.Commit(() -> null),
                new QueueHandlers.Join(queue, metrics), new QueueHandlers.Cancel(queue), new QueueHandlers.Status(queue),
                new ReissueHandler(reissue), ChallengeHandlers.challengePlayer(challenge, metrics),
                ChallengeHandlers.respondChallenge(challenge, metrics), inline.notifyChallengeInviteUplinkHandler(),
                inline.notifyChallengeResultUplinkHandler(),
                BattleReportHandlers.listHandler(reports), BattleReportHandlers.getHandler(reports)));
        handlers.addAll(scripts.clientHandlers());
        handlers.addAll(ranked.clientHandlers());
        handlers.addAll(tournament.clientHandlers());
        JianghuDuelService jianghu = new JianghuDuelService(() -> null, new JianghuDuelService.Ports() { }, System::currentTimeMillis, () -> 1L);
        handlers.addAll(jianghu.clientHandlers());
        TrialChallengeCardStore trialCards = mock(TrialChallengeCardStore.class);
        handlers.add(TrialChallengeCardHandlers.createHandler(trialCards, () -> 1L));
        handlers.add(TrialChallengeCardHandlers.getHandler(trialCards));
        handlers.add(TrialChallengeCardHandlers.sharedReplayHandler(trialCards));
        var puzzles = new com.game.match.puzzle.TacticalPuzzleService(
                mock(com.game.match.puzzle.TacticalPuzzleStore.class), () -> 1L, null, null, mock(com.game.match.ranked.RankedTables.class));
        handlers.addAll(puzzles.clientHandlers());
        var spectateChat = new com.game.match.spectate.SpectateChatService(
                new com.game.match.spectate.SpectateRooms(com.game.match.spectate.SpectateRooms.local(realPlacements), System::currentTimeMillis),
                new com.game.match.spectate.SpectateChatHub(com.game.match.spectate.SpectateChatHub.Config.DEFAULT),
                null, (id, d) -> "", System::currentTimeMillis);
        handlers.addAll(spectateChat.clientHandlers());
        return handlers;
    }

    private MatchDispatcher realDispatcher(int threads, int queue, long budgetMillis) {
        pool = new MatchWorkerPool(threads, queue, Duration.ofSeconds(2));
        return new MatchDispatcher(REGISTRY, realHandlers(), pool, metrics, budgetMillis);
    }

    private static ClientCall joinCall(int mode, int configId) {
        return call(157, JoinQueueRequest.newBuilder().setModeValue(mode).setBattleConfigId(configId).build().toByteString(), 1001);
    }

    /** 走公用工作池的五个业务号各发一条（请求体对各自的请求类型都合法）。 */
    private static Map<String, ClientCall> businessCalls() {
        Map<String, ClientCall> calls = new LinkedHashMap<>();
        calls.put(MatchMethods.JOIN_QUEUE, joinCall(3, 0));
        calls.put(MatchMethods.CHALLENGE_PLAYER, call(152, ChallengePlayerRequest.newBuilder().setTargetPlayerId(1002).build().toByteString(), 1001));
        calls.put(MatchMethods.RESPOND_CHALLENGE,
                call(151, RespondChallengeRequest.newBuilder().setChallengeId(7001).setAccept(true).build().toByteString(), 1001));
        calls.put(MatchMethods.CANCEL_QUEUE, call(148, ByteString.EMPTY, 1001));
        calls.put(MatchMethods.GET_QUEUE_STATUS, call(153, ByteString.EMPTY, 1001));
        return calls;
    }

    private void assertNoDependencyTouched() {
        assertThat(realTickets.calls).as("票据存储").isEmpty();
        assertThat(realPlayers.reads).as("玩家状态读口").isEmpty();
        assertThat(realGather.plans).as("开局管线").isEmpty();
        verifyNoInteractions(realChallenges);
    }

    /** §8.1「过载」一列逐格：有 in-band 错误字段的三个号回 in-band 16004，只能用信封的两个号回信封 1003。 */
    private static void assertOverloadReplies(Map<String, ClientReply> replies) throws Exception {
        JoinQueueResponse joined = JoinQueueResponse.parseFrom(replies.get(MatchMethods.JOIN_QUEUE).getBody());
        assertThat(replies.get(MatchMethods.JOIN_QUEUE).getTipId()).as("in-band：信封不带 tip").isZero();
        assertThat(joined.getErrorCode()).isEqualTo(16004);
        assertInBandBusy(joined.getErrorMessage());
        assertThat(joined.getQueueTicket()).isEmpty();
        ClientReply challenge = replies.get(MatchMethods.CHALLENGE_PLAYER);
        assertThat(challenge.getTipId()).isZero();
        assertInBandBusy(ChallengePlayerResponse.parseFrom(challenge.getBody()).getErrorMessage());
        assertThat(ChallengePlayerResponse.parseFrom(challenge.getBody()).getChallengeId()).isZero();
        ClientReply respond = replies.get(MatchMethods.RESPOND_CHALLENGE);
        assertThat(respond.getTipId()).isZero();
        assertInBandBusy(RespondChallengeResponse.parseFrom(respond.getBody()).getErrorMessage());
        for (String method : List.of(MatchMethods.CANCEL_QUEUE, MatchMethods.GET_QUEUE_STATUS)) {
            assertThat(replies.get(method).getTipId()).as(method).isEqualTo(1003);
            assertThat(replies.get(method).getBody().isEmpty()).as(method).isTrue();
            assertThat(replies.get(method).getTipParametersList()).as("信封不带 parameters").isEmpty();
        }
    }

    @Test
    void 真处理器_观战之外的处理器恰好覆盖契约里观战之外的方法_两个当场回_补签自带执行器_其余进工作池() {
        List<MatchMethodHandler> handlers = realHandlers();
        MatchDispatcher dispatcher = realDispatcher(2, 8, 4500);

        List<String> spectate = List.of(MatchMethods.WATCH_BATTLE, MatchMethods.LIST_WATCHABLE_BATTLES);
        assertThat(handlers.stream().map(MatchMethodHandler::method))
                .containsExactlyInAnyOrderElementsOf(MatchMethods.ALL.stream().filter(method -> !spectate.contains(method)).toList());
        assertThat(dispatcher.handledMessageIds()).containsExactlyElementsOf(MatchMethods.ALL.stream().filter(m->!spectate.contains(m))
                .map(m->REGISTRY.requireId(MatchMethods.SERVICE,m)).sorted().toList());
        assertThat(dispatcher.unhandledMethods()).as("163 / 164 的处理器由观战包提供（这里没装）").containsExactly("ListWatchableBattles", "WatchBattle");
        assertThat(handlers.stream().filter(MatchMethodHandler::inline).map(MatchMethodHandler::method))
                .as("不涉及 I/O、当场回的只有这两个").containsExactlyInAnyOrderElementsOf(INLINE);
        assertThat(handlers.stream().filter(handler -> handler.executor() != null).map(MatchMethodHandler::method))
                .as("要等 battle 应答的不占共用的 match-worker").containsExactly(MatchMethods.REQUEST_BATTLE_TICKET);
    }

    @Test
    void 真处理器_工作池满_三个有in_band字段的号回in_band的16004_取消与查状态回信封1003_一条依赖都没碰() throws Exception {
        MatchClientMessageService service = new MatchClientMessageService(realDispatcher(1, 1, 4500));
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch occupied = new CountDownLatch(1);
        pool.execute(() -> {
            occupied.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertThat(occupied.await(5, TimeUnit.SECONDS)).as("唯一的工作线程已被占住").isTrue();
        pool.execute(() -> { }); // 再占满容量为 1 的队列

        Map<String, ClientReply> replies = new LinkedHashMap<>();
        for (Map.Entry<String, ClientCall> call : businessCalls().entrySet()) {
            CompletableFuture<ClientReply> future = service.handle(call.getValue());
            assertThat(future).as("%s：拒收当场应答，不等工作线程", call.getKey()).isDone();
            replies.put(call.getKey(), future.get());
        }
        release.countDown();

        assertOverloadReplies(replies);
        assertNoDependencyTouched();
        for (String method : replies.keySet()) {
            assertThat(requests(method, "overloaded")).as(method).isEqualTo(1);
        }
        assertThat(meters.get("game.match.join.queue").tag("mode", "unknown").tag("outcome", "overloaded").counter().count())
                .as("过载时请求体没解析过：模式记 unknown").isEqualTo(1);
    }

    @Test
    void 真处理器_排队超预算_轮到执行时不再做事_按各自的过载应答回() throws Exception {
        MatchClientMessageService service = new MatchClientMessageService(realDispatcher(1, 16, 150));
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch occupied = new CountDownLatch(1);
        pool.execute(() -> {
            occupied.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertThat(occupied.await(5, TimeUnit.SECONDS)).isTrue();

        Map<String, CompletableFuture<ClientReply>> futures = new LinkedHashMap<>();
        businessCalls().forEach((method, call) -> futures.put(method, service.handle(call)));
        assertThat(futures.values()).as("都进了队列，还没轮到").allSatisfy(future -> assertThat(future).isNotDone());
        TimeUnit.MILLISECONDS.sleep(300); // 在队列里等过了 150 ms 的预算
        release.countDown();

        Map<String, ClientReply> replies = new LinkedHashMap<>();
        for (Map.Entry<String, CompletableFuture<ClientReply>> future : futures.entrySet()) {
            replies.put(future.getKey(), await(future.getValue()));
        }
        assertOverloadReplies(replies);
        assertNoDependencyTouched();
    }

    @Test
    void 真处理器_二十个补签卡在不应答的战斗节点上_取消与查状态照常应答() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        BattleTicketReissue stuck = mock(BattleTicketReissue.class);
        org.mockito.Mockito.when(stuck.reissue(org.mockito.ArgumentMatchers.any(com.game.api.proto.SessionContext.class),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any())).thenAnswer(call -> {
                    release.await(10, TimeUnit.SECONDS);
                    return RequestBattleTicketResponse.getDefaultInstance();
                });
        List<MatchMethodHandler> handlers = realHandlers();
        handlers.replaceAll(handler -> handler instanceof ReissueHandler ? new ReissueHandler(stuck) : handler);
        pool = new MatchWorkerPool(1, 4, Duration.ofSeconds(2));
        MatchClientMessageService service = new MatchClientMessageService(new MatchDispatcher(REGISTRY, handlers, pool, metrics, 4500));
        ByteString body = RequestBattleTicketRequest.newBuilder().setBattleId(42).build().toByteString();
        List<CompletableFuture<ClientReply>> reissues = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            reissues.add(service.handle(call(179, body, 1001 + i)));
        }

        assertThat(await(service.handle(call(148, ByteString.EMPTY, 1001))).getTipId()).as("取消排队").isZero();
        assertThat(await(service.handle(call(153, ByteString.EMPTY, 1001))).getTipId()).as("查状态").isZero();
        assertThat(reissues).as("补签还都挂着").noneMatch(CompletableFuture::isDone);

        release.countDown();
        for (CompletableFuture<ClientReply> reissue : reissues) {
            assertThat(await(reissue).getTipId()).isZero();
        }
    }

    @Test
    void 真处理器_依赖故障_取消与查状态回信封1003_排队与补签回in_band的16004() throws Exception {
        MatchClientMessageService service = new MatchClientMessageService(realDispatcher(2, 8, 4500));
        realTickets.faults.failAlways("read").failAlways("status");
        realPlayers.failLock(1001);
        realPlacements.readFailed = true;

        ClientReply cancel = await(service.handle(call(148, ByteString.EMPTY, 1001)));
        ClientReply status = await(service.handle(call(153, ByteString.EMPTY, 1001)));
        ClientReply join = await(service.handle(joinCall(3, 0)));
        ClientReply reissue = await(service.handle(call(179, RequestBattleTicketRequest.newBuilder().setBattleId(42).build().toByteString(), 1001)));

        for (ClientReply envelope : List.of(cancel, status)) {
            assertThat(envelope.getTipId()).isEqualTo(1003);
            assertThat(envelope.getBody().isEmpty()).isTrue();
            assertThat(envelope.getTipParametersList()).isEmpty();
        }
        assertThat(requests("CancelQueue", "failed")).isEqualTo(1);
        assertThat(requests("GetQueueStatus", "failed")).isEqualTo(1);
        assertThat(join.getTipId()).as("157 的失败在应答体里").isZero();
        JoinQueueResponse joined = JoinQueueResponse.parseFrom(join.getBody());
        assertThat(joined.getErrorCode()).isEqualTo(16004);
        assertInBandBusy(joined.getErrorMessage());
        assertThat(reissue.getTipId()).isZero();
        assertInBandBusy(RequestBattleTicketResponse.parseFrom(reissue.getBody()).getErrorMessage());
        assertThat(realTickets.ticketCount()).as("什么票都没建").isZero();
    }

    @Test
    void 真处理器_正常路径_排队受理_查到QUEUED_取消成功不带应答体_补签不存在的战斗回1005() throws Exception {
        MatchClientMessageService service = new MatchClientMessageService(realDispatcher(2, 8, 4500));
        realPlayers.online(1001, 1, 7);

        ClientReply join = await(service.handle(joinCall(3, 0)));
        JoinQueueResponse joined = JoinQueueResponse.parseFrom(join.getBody());
        assertThat(join.getTipId()).isZero();
        assertThat(joined.getErrorCode()).isZero();
        assertThat(joined.hasErrorMessage()).isFalse();
        assertThat(joined.getQueueTicket()).as("受理：回票号").isNotEmpty();
        assertThat(realTickets.ticketOf(1001).orElseThrow().ticketId()).isEqualTo(joined.getQueueTicket());
        assertThat(realTickets.ticketOf(1001).orElseThrow().state()).isEqualTo(TicketState.QUEUED);

        GetQueueStatusResponse queued = GetQueueStatusResponse.parseFrom(await(service.handle(call(153, ByteString.EMPTY, 1001))).getBody());
        assertThat(queued.getState()).isEqualTo(QueueState.QUEUE_STATE_QUEUED);
        assertThat(queued.getEstimatedWaitSeconds()).as("恒为 0").isZero();

        ClientReply cancel = await(service.handle(call(148, ByteString.EMPTY, 1001)));
        assertThat(cancel.getTipId()).as("148 成功：tip 0 + 空应答体，gate 据此不回包").isZero();
        assertThat(cancel.getBody().isEmpty()).isTrue();
        assertThat(realTickets.ticketOf(1001)).isEmpty();
        GetQueueStatusResponse gone = GetQueueStatusResponse.parseFrom(await(service.handle(call(153, ByteString.EMPTY, 1001))).getBody());
        assertThat(gone.getState()).isEqualTo(QueueState.QUEUE_STATE_NOT_QUEUED);

        ClientReply reissue = await(service.handle(call(179, RequestBattleTicketRequest.newBuilder().setBattleId(42).build().toByteString(), 1001)));
        RequestBattleTicketResponse reissued = RequestBattleTicketResponse.parseFrom(reissue.getBody());
        assertThat(reissue.getTipId()).isZero();
        assertThat(reissued.getErrorMessage().getId()).as("没有落点记录：这局不存在").isEqualTo(1005);
        assertThat(reissued.getErrorMessage().getParametersList()).isEmpty();
        assertThat(requests("JoinQueue", "ok")).isEqualTo(1);
    }

    // ================================================================ 会话事件

    @Test
    void 会话结束与进场未送达_直接确认_不碰任何处理器() throws Exception {
        MatchClientMessageService service = service();

        Ack closed = service.sessionClosed(SessionClosed.newBuilder().setSession(session(1001)).build()).get(5, TimeUnit.SECONDS);
        Ack abandoned = service.abandonEnter(AbandonedEnter.newBuilder().setSession(session(1001)).build()).get(5, TimeUnit.SECONDS);

        assertThat(closed).isEqualTo(Ack.getDefaultInstance());
        assertThat(abandoned).isEqualTo(Ack.getDefaultInstance());
        assertThat(business.values()).allSatisfy(h -> assertThat(h.handled).hasValue(0));
    }
}
