package com.game.rank;

import com.game.api.*;
import com.game.common.RunMode;
import com.game.common.admin.DualControlValidator;
import com.game.common.deadline.Deadline;
import com.game.discovery.serviceauth.AdminApprovals;
import com.game.discovery.serviceauth.ServiceCallSignatures;
import com.game.proto.TipInfoMessage;
import com.game.proto.rank.*;
import com.game.table.CommonErrorTip;
import com.google.protobuf.Message;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.*;
import java.util.function.Predicate;
import org.apache.dubbo.config.annotation.DubboService;
import org.apache.dubbo.rpc.RpcException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;

/** 内部写接口：先验调用方签名，后台的摘榜再核双人复核记录，写库只在有界工作池执行。 */
@DubboService(group = DubboGroups.RANK, interfaceClass = RankAdminService.class)
public final class RankProvider implements RankAdminService, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(RankProvider.class);
    private enum Operation { OPEN, SUBMIT, FREEZE, REMOVE, DELETE }
    /** 写接口的最终结局：ok 是提交已确认，replay 是同一请求回了原结果，提交结果未知只算 error。 */
    private enum Outcome { OK, REPLAY, REJECTED, ERROR }
    private final RankStore store;
    private final ServiceCallSignatures signatures;
    private final ThreadPoolExecutor admin;
    private final boolean allowUnapproved;
    private final Counter unapprovedRemovals;
    private final Counter unapprovedDeletions;
    private final Map<Operation, Map<Outcome, Counter>> writes = new EnumMap<>(Operation.class);

    /** @param allowUnapproved 应急开关：后台摘榜可以不带双人复核记录，每次计数告警；生产开着就拒启 */
    public RankProvider(RankStore store, ServiceCallSignatures signatures, MeterRegistry meters,
            @Value("${game.rank.admin-allow-unapproved:false}") boolean allowUnapproved,
            @Value("${game.run-mode:prod}") String runMode) {
        DualControlValidator.assertProductionPolicy(RunMode.parse(runMode), allowUnapproved);
        this.store = store;
        this.signatures = signatures;
        this.allowUnapproved = allowUnapproved;
        unapprovedRemovals = AdminApprovals.unapprovedCounter(meters, "rank", "remove_entry");
        unapprovedDeletions = AdminApprovals.unapprovedCounter(meters, "rank", "delete_generation");
        // 启动即建出全部序列（值 0）：第一次出现就是 1 的计数，告警的 increase 看不到
        for (Operation operation : Operation.values()) {
            var counters = new EnumMap<Outcome, Counter>(Outcome.class);
            for (Outcome outcome : Outcome.values()) {
                counters.put(outcome, Counter.builder("game.rank.write").description("Final outcomes of the internal rank write calls")
                        .tag("operation", operation.name().toLowerCase(Locale.ROOT)).tag("outcome", outcome.name().toLowerCase(Locale.ROOT))
                        .register(meters));
            }
            writes.put(operation, counters);
        }
        admin = new ThreadPoolExecutor(4, 4, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(256),
                Thread.ofPlatform().name("rank-admin-", 0).daemon(true).factory(), new ThreadPoolExecutor.AbortPolicy());
    }

    static int error(Throwable failure) {
        if (failure instanceof RankStore.Reject reject)
            return reject.tip;
        if (failure instanceof IllegalArgumentException || failure instanceof SecurityException)
            return CommonErrorTip.common_error.kInvalidParameter_VALUE;
        return CommonErrorTip.common_error.kServiceUnavailable_VALUE;
    }
    @FunctionalInterface
    private interface Work<T> {
        T run(String caller, Deadline deadline) throws Exception;
    }
    @SuppressWarnings("unchecked")
    private <T extends Message> CompletableFuture<T> invoke(String method, Message request, T prototype, Work<T> work) {
        var result = new CompletableFuture<T>();
        Deadline budget = Deadline.after(3500);
        try {
            String caller = signatures.verify(method, request);
            admin.execute(() -> {
                try {
                    result.complete(work.run(caller, budget));
                } catch (Throwable failure) {
                    var b = prototype.toBuilder();
                    b.setField(b.getDescriptorForType().findFieldByName("error_message"),
                            TipInfoMessage.newBuilder().setId(error(failure)).build());
                    result.complete((T) b.build());
                    if (failure instanceof Error err) throw err;
                }
            });
        } catch (SecurityException refused) {
            // 按鉴权错误码结束，调用方才分得清「密钥或时钟不对」与「排行服务故障」（NodeRpcClients.isUnauthenticated）
            result.completeExceptionally(new RpcException(RpcException.AUTHORIZATION_EXCEPTION, method + " caller is not authorized"));
        } catch (Exception failure) {
            result.completeExceptionally(failure);
        }
        return result;
    }
    /** 执行一次写并按最终结局计数。 */
    private <T> T counted(Operation operation, Callable<T> write, Predicate<T> replayed) throws Exception {
        Outcome outcome = Outcome.ERROR;
        try {
            T result = write.call();
            outcome = replayed.test(result) ? Outcome.REPLAY : Outcome.OK;
            return result;
        } catch (Exception failure) {
            if (error(failure) != CommonErrorTip.common_error.kServiceUnavailable_VALUE)
                outcome = Outcome.REJECTED;
            throw failure;
        } finally {
            writes.get(operation).get(outcome).increment();
        }
    }
    public CompletableFuture<OpenRankGenerationResponse> openRankGeneration(OpenRankGenerationRequest r) {
        return invoke(OPEN_METHOD, r, OpenRankGenerationResponse.getDefaultInstance(),
                (c, d) -> counted(Operation.OPEN, () -> store.open(c, r, d), OpenRankGenerationResponse::getDuplicated));
    }
    public CompletableFuture<SubmitRankScoresResponse> submitRankScores(SubmitRankScoresRequest r) {
        return invoke(SUBMIT_METHOD, r, SubmitRankScoresResponse.getDefaultInstance(),
                (c, d) -> counted(Operation.SUBMIT, () -> store.submit(c, r, d), SubmitRankScoresResponse::getDuplicated));
    }
    public CompletableFuture<FreezeRankGenerationResponse> freezeRankGeneration(FreezeRankGenerationRequest r) {
        return invoke(FREEZE_METHOD, r, FreezeRankGenerationResponse.getDefaultInstance(),
                (c, d) -> counted(Operation.FREEZE, () -> store.freeze(c, r, d), FreezeRankGenerationResponse::getDuplicated));
    }
    public CompletableFuture<RankAdminResponse> removeRankEntry(RemoveRankEntryRequest r) {
        return remove(REMOVE_METHOD, Operation.REMOVE, "remove_entry", unapprovedRemovals, r);
    }
    public CompletableFuture<RankAdminResponse> deleteRankGeneration(RemoveRankEntryRequest r) {
        return remove(DELETE_METHOD, Operation.DELETE, "delete_generation", unapprovedDeletions, r);
    }
    /** 摘掉单个实体与隐藏整代共用：核批准记录 → 写库 → 一行审计日志。不合格的请求不碰库，也就占不了请求号这个判重键。 */
    private CompletableFuture<RankAdminResponse> remove(
            String method, Operation operation, String action, Counter unapproved, RemoveRankEntryRequest r) {
        return invoke(method, r, RankAdminResponse.getDefaultInstance(), (caller, d) -> {
            // 后台必须带双人复核记录（approval_id == request_id）；match 摘已删角色是自动路径，不用带，带了就得合格
            if (RankStore.ADMIN_CALLER.equals(caller) || r.hasApproval())
                AdminApprovals.requireForRequestId(r.getApproval(), Long.toUnsignedString(r.getRequestId()),
                        !allowUnapproved || r.hasApproval(), unapproved, "rank", action);
            int tip = 0;
            try {
                counted(operation, () -> store.remove(caller, r, operation == Operation.DELETE, d), replayed -> replayed);
                return RankAdminResponse.getDefaultInstance();
            } catch (Exception failure) {
                tip = error(failure);
                throw failure;
            } finally {
                LOG.info("[RankAdmin] {} caller={} board_id={} generation={} entity_id={} request_id={} approval_id={} proposer={} approver={} tip={}",
                        action, caller, Long.toUnsignedString(r.getBoardId()), Long.toUnsignedString(r.getGeneration()),
                        Long.toUnsignedString(r.getEntityId()), Long.toUnsignedString(r.getRequestId()), r.getApproval().getApprovalId(),
                        r.getApproval().getProposer(), r.getApproval().getApprover(), tip);
            }
        });
    }
    @Override
    public void close() {
        admin.shutdown();
        try {
            if (!admin.awaitTermination(10, TimeUnit.SECONDS))
                admin.shutdownNow();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            admin.shutdownNow();
        }
    }
}
