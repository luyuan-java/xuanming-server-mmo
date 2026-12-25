package com.game.friend.dispatch;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.proto.ClientCall;
import com.game.api.proto.ClientReply;
import com.game.api.proto.SessionContext;
import com.game.common.GameNamespace;
import com.game.contract.MessageIdRegistry;
import com.game.discovery.RedisKeys;
import com.game.discovery.presence.PlayerPresenceDirectory.StrictLookup;
import com.game.discovery.presence.PlayerPushes;
import com.game.friend.directory.OnlineDirectory;
import com.game.friend.metrics.FriendMetrics;
import com.game.friend.quota.DirectoryQuota;
import com.game.friend.quota.FriendRequestQuota;
import com.game.friend.service.FriendService;
import com.game.friend.service.RecommendService;
import com.game.friend.store.FriendStore;
import com.game.friend.store.RecommendStore;
import com.game.common.deadline.Deadline;
import com.game.proto.friend.AddFriendRequest;
import com.game.proto.friend.AddFriendResponse;
import com.game.proto.friend.GetFriendListResponse;
import com.google.protobuf.ByteString;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.Test;

class FriendDispatcherTest {

    private static final RedisKeys REDIS_KEYS = new RedisKeys(GameNamespace.of("game"));

    private static final MessageIdRegistry REGISTRY = MessageIdRegistry.loadFromClasspath();
    private static final int ADD = REGISTRY.requireId(FriendDispatcher.SERVICE, "AddFriend");
    private static final int LIST = REGISTRY.requireId(FriendDispatcher.SERVICE, "GetFriendList");
    private static final int NOTIFY = REGISTRY.requireId(FriendDispatcher.SERVICE, "NotifyFriendEvent");

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final FriendMetrics metrics = new FriendMetrics(registry);
    /** 替身存储收到的发申请写入次数。 */
    private final java.util.concurrent.atomic.AtomicInteger addWrites = new java.util.concurrent.atomic.AtomicInteger();

    private FriendDispatcher dispatcher(Executor executor, FriendStore.AddResult addResult) {
        FriendStore store = new FriendStore() {
            @Override
            public FriendStore forActor(long playerId, String originalAccount, long originalRevision) {
                assertThat(playerId).isNotZero();
                assertThat(originalAccount).isEqualTo("original");
                assertThat(originalRevision).isEqualTo(7);
                return this; // 只隔离派发测试的 IO；真库身份断言由 JdbcFriendStoreMysqlTest 覆盖。
            }

            @Override
            public AddOutcome addRequest(long from, long to, Deadline deadline) {
                addWrites.incrementAndGet();
                return new AddOutcome(addResult, addResult == AddResult.OK ? 123 : 0, true);
            }

            @Override
            public AcceptOutcome accept(long requestId, long me, long from, Deadline deadline) {
                return new AcceptOutcome(AcceptResult.OK, from, true);
            }

            @Override
            public RejectOutcome reject(long requestId, long me, long from, Deadline deadline) {
                return new RejectOutcome(RejectResult.OK, from, true);
            }

            @Override
            public RemoveResult remove(long me, long target, Deadline deadline) {
                return RemoveResult.REMOVED;
            }

            @Override
            public BlockOutcome block(long me, long target, Deadline deadline) {
                return new BlockOutcome(BlockResult.OK, false, false);
            }

            @Override
            public void unblock(long me, long target, Deadline deadline) {
            }

            @Override
            public List<FriendEdge> friends(long me, int limit, Deadline deadline) {
                throw new IllegalStateException("boom");
            }

            @Override
            public List<PendingRequest> pendingRequests(long me, int limit, Deadline deadline) {
                return List.of();
            }

            @Override
            public List<BlockEdge> blocks(long me, int limit, Deadline deadline) {
                return List.of();
            }

            @Override
            public SocialRelationSummary batchCheckSocialRelations(List<Long> sideA, List<Long> sideB, long minFriendDurationMs,
                                                                   Deadline deadline) {
                return new SocialRelationSummary(false, false);
            }

            @Override
            public boolean purgeRemovedRole(long playerId, Deadline deadline) {
                return true;
            }
        };
        FriendService service = new FriendService(store,
                new FriendRequestQuota((k, timeout) -> CompletableFuture.completedFuture(1L), REDIS_KEYS, 10, metrics), (ids, d) -> Map.of(),
                ids -> CompletableFuture.completedFuture(new StrictLookup(Map.of(), 0, 0)), (ids, domains) -> { },
                (to, content) -> CompletableFuture.completedFuture(PlayerPushes.Outcome.OFFLINE),
                metrics, 1000, Duration.ofMillis(100), System::currentTimeMillis, NOTIFY);
        RecommendService recommend = new RecommendService(new RecommendStore(null, 1, (lo, span) -> 0),
                new OnlineDirectory(null, "game:presence:", (ids, d) -> Map.of()),
                new DirectoryQuota((k, timeout) -> CompletableFuture.completedFuture(1L), REDIS_KEYS, metrics), (ids, d) -> Map.of(),
                ids -> CompletableFuture.completedFuture(new StrictLookup(Map.of(), 0, 0)), metrics, 10, 20, 64);
        return new FriendDispatcher(REGISTRY, service, recommend, executor, metrics, 3500);
    }

    private static ClientCall call(int messageId, long playerId, ByteString body) {
        return ClientCall.newBuilder().setMessageId(messageId).setBody(body)
                .setSession(SessionContext.newBuilder().setGateNodeId(1).setSessionId(9).setPlayerId(playerId)
                        .setAccount("original").setOwnerRevision(7)).build();
    }

    private double requests(String method, String result) {
        return registry.get("game.friend.requests").tag("method", method).tag("result", result).timer().count();
    }

    @Test
    void 接管10个C2S消息号_不含推送的235() {
        FriendDispatcher d = dispatcher(Runnable::run, FriendStore.AddResult.OK);
        assertThat(d.routedMessageIds()).hasSize(10).doesNotContain(NOTIFY);
        assertThat(d.notifyMessageId()).isEqualTo(NOTIFY);
    }

    @Test
    void 上行235与未进游戏的会话回信封1003() {
        FriendDispatcher d = dispatcher(Runnable::run, FriendStore.AddResult.OK);
        assertThat(d.dispatch(call(NOTIFY, 5, ByteString.EMPTY)).join()).isEqualTo(ClientReply.newBuilder().setTipId(1003).build());
        assertThat(d.dispatch(call(ADD, 0, ByteString.EMPTY)).join()).isEqualTo(ClientReply.newBuilder().setTipId(1003).build());
        assertThat(d.dispatch(ClientCall.newBuilder().setMessageId(ADD).build()).join().getTipId()).isEqualTo(1003);
        assertThat(requests("NotifyFriendEvent", "forbidden")).isEqualTo(1);
        assertThat(requests("AddFriend", "unauthenticated")).isEqualTo(2);
    }

    @Test
    void 缺原账号或原修订_含uint64高半区_在入队前拒绝() {
        java.util.concurrent.atomic.AtomicInteger submitted = new java.util.concurrent.atomic.AtomicInteger();
        FriendDispatcher d = dispatcher(task -> { submitted.incrementAndGet(); task.run(); }, FriendStore.AddResult.OK);
        ClientCall valid = call(ADD, 5, AddFriendRequest.newBuilder().setTargetPlayerId(7).build().toByteString());
        for (SessionContext session : List.of(valid.getSession().toBuilder().clearAccount().build(),
                valid.getSession().toBuilder().clearOwnerRevision().build(),
                valid.getSession().toBuilder().setOwnerRevision(Long.MIN_VALUE).build(),
                valid.getSession().toBuilder().setOwnerRevision(-1).build())) {
            ClientReply reply = d.dispatch(valid.toBuilder().setSession(session).build()).join();
            assertThat(reply.getTipId()).isEqualTo(1003);
            assertThat(reply.getBody()).isEmpty();
        }
        assertThat(submitted).hasValue(0);
        assertThat(requests("AddFriend", "unauthenticated")).isEqualTo(4);
    }

    @Test
    void 不认识的消息号_契约里没有回1013_有但不归friend回1006() {
        FriendDispatcher d = dispatcher(Runnable::run, FriendStore.AddResult.OK);
        assertThat(d.dispatch(call(65_000, 5, ByteString.EMPTY)).join().getTipId()).isEqualTo(1013);
        int login = REGISTRY.requireId("ClientPlayerLogin", "Login");
        assertThat(d.dispatch(call(login, 5, ByteString.EMPTY)).join().getTipId()).isEqualTo(1006);
    }

    @Test
    void 请求体解析失败回信封1003() {
        FriendDispatcher d = dispatcher(Runnable::run, FriendStore.AddResult.OK);
        ClientReply reply = d.dispatch(call(ADD, 5, ByteString.copyFrom(new byte[] {(byte) 0xFF, 0x01}))).join();
        assertThat(reply.getTipId()).isEqualTo(1003);
        assertThat(reply.getBody()).isEmpty();
        assertThat(requests("AddFriend", "bad_request")).isEqualTo(1);
    }

    @Test
    void 正常应答与业务拒绝_结果分类() throws Exception {
        FriendDispatcher ok = dispatcher(Runnable::run, FriendStore.AddResult.OK);
        ByteString body = AddFriendRequest.newBuilder().setTargetPlayerId(7).build().toByteString();
        ClientReply reply = ok.dispatch(call(ADD, 5, body)).join();
        assertThat(reply.getTipId()).isZero();
        assertThat(AddFriendResponse.parseFrom(reply.getBody()).hasErrorMessage()).isFalse();
        assertThat(requests("AddFriend", "ok")).isEqualTo(1);

        FriendDispatcher rejected = dispatcher(Runnable::run, FriendStore.AddResult.BLOCKED);
        reply = rejected.dispatch(call(ADD, 5, body)).join();
        assertThat(AddFriendResponse.parseFrom(reply.getBody()).getErrorMessage().getId()).isEqualTo(15007);
        assertThat(requests("AddFriend", "business_error")).isEqualTo(1);

        // 依赖故障：应答体里的 1003 计 internal_error
        reply = ok.dispatch(call(LIST, 5, ByteString.EMPTY)).join();
        assertThat(GetFriendListResponse.parseFrom(reply.getBody()).getErrorMessage().getId()).isEqualTo(1003);
        assertThat(requests("GetFriendList", "internal_error")).isEqualTo(1);
    }

    @Test
    void 调用方截止已尽_本地预算还很充足_不调处理不写库_回应答体1003() throws Exception {
        // gate 传来的剩余已经用完（CallerDeadline，已扣传播余量）：gate 随时放行同一会话的下一条，这时发申请会与下一条交错
        FriendDispatcher d = dispatcher(Runnable::run, FriendStore.AddResult.OK);
        ByteString body = AddFriendRequest.newBuilder().setTargetPlayerId(7).build().toByteString();

        ClientReply reply = d.dispatch(call(ADD, 5, body), Optional.of(Deadline.fromCallerRemaining(0))).join();

        assertThat(reply.getTipId()).isZero();
        assertThat(AddFriendResponse.parseFrom(reply.getBody()).getErrorMessage().getId()).isEqualTo(1003);
        assertThat(addWrites).as("不写库").hasValue(0);
        assertThat(requests("AddFriend", "overloaded")).isEqualTo(1);

        // 对照：没有调用方截止（旧 gate）照常受理
        assertThat(AddFriendResponse.parseFrom(d.dispatch(call(ADD, 5, body), Optional.empty()).join().getBody()).hasErrorMessage()).isFalse();
        assertThat(addWrites).hasValue(1);
    }

    @Test
    void 工作队列满回应答体1003() throws Exception {
        FriendDispatcher d = dispatcher(task -> {
            throw new RejectedExecutionException("full");
        }, FriendStore.AddResult.OK);
        ClientReply reply = d.dispatch(call(ADD, 5, ByteString.EMPTY)).join();
        assertThat(reply.getTipId()).isZero();
        assertThat(AddFriendResponse.parseFrom(reply.getBody()).getErrorMessage().getId()).isEqualTo(1003);
        assertThat(requests("AddFriend", "overloaded")).isEqualTo(1);
    }
}
