package com.game.inbox.rpc;

import com.game.api.DubboGroups;
import com.game.api.PlayerInboxService;
import com.game.api.inbox.InboxCallContract;
import com.game.common.deadline.Deadline;
import com.game.discovery.serviceauth.ServiceCallSignatures;
import com.game.inbox.InboxProperties;
import com.game.inbox.rules.InboxTips;
import com.game.inbox.store.InboxRolePurge;
import com.game.inbox.store.InboxStore;
import com.game.proto.TipInfoMessage;
import com.game.proto.player_inbox.AckPlayerInboxRequest;
import com.game.proto.player_inbox.AckPlayerInboxResponse;
import com.game.proto.player_inbox.BattleSettlementInboxRequest;
import com.game.proto.player_inbox.BattleSettlementInboxResponse;
import com.game.proto.player_inbox.CosmeticGiftCreditInboxRequest;
import com.game.proto.player_inbox.CosmeticGiftCreditInboxResponse;
import com.game.proto.player_inbox.FetchPlayerInboxRequest;
import com.game.proto.player_inbox.FetchPlayerInboxResponse;
import com.game.proto.rolefence.PurgeRemovedRoleRequest;
import com.game.proto.rolefence.PurgeRemovedRoleResponse;
import com.google.protobuf.Message;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.apache.dubbo.config.annotation.DubboService;
import org.apache.dubbo.rpc.RpcContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * {@link PlayerInboxService} 的提供方（group {@link DubboGroups#INBOX}；调用方是 scene）。阻塞 JDBC 只在本类自己的有界工作池上执行，
 * 不占 Dubbo 线程；池满直接回 kPlayerInboxStoreUnavailable（scene 按服务端故障退避，不计协议异常）。库 / 玩家表故障同样回它（只用 tip，设计 §1.4），
 * 回包照样回显 player_id / domain / correlation_id，scene 据此关联。调用方鉴权（{@code GAME_DUBBO_SECRET}）由 game-api 的 SPI 过滤器完成。
 */
@DubboService(group = DubboGroups.INBOX, interfaceClass = PlayerInboxService.class)
public final class PlayerInboxProvider implements PlayerInboxService, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(PlayerInboxProvider.class);

    /** 删角清理一批的预算：调用方（login）3 秒超时，要在它之前答复。 */
    private static final long PURGE_BUDGET_MS = 2_500;

    private final InboxStore store;
    private final InboxRolePurge rolePurge;
    private final long budgetMs;
    private final ThreadPoolExecutor workers;
    /** Match 与 scene 的来源密钥；没配置的一项为 null，对应的入箱一律拒绝。 */
    private final Source match;
    private final Source scene;

    @Autowired
    public PlayerInboxProvider(InboxStore store, InboxRolePurge rolePurge, InboxProperties properties) {
        this(store, rolePurge, properties, System.getenv(PlayerInboxService.BATTLE_SECRET_ENV), System.getenv(InboxCallContract.SECRET_ENV));
    }

    PlayerInboxProvider(InboxStore store, InboxRolePurge rolePurge, InboxProperties properties, String matchSecret, String sceneSecret) {
        this.store = store;
        this.rolePurge = rolePurge;
        this.match = Source.of("match", matchSecret);
        this.scene = Source.of(InboxCallContract.CALLER, sceneSecret);
        if (match == null) {
            // D-5：缺战斗签名密钥时启动打 ERROR 但不阻断启动（普通 GM 收件箱照常提供服务）
            log.error("[PlayerInbox] environment variable {} is missing: battle settlement enqueue and lookup will be refused (startup goes on)", PlayerInboxService.BATTLE_SECRET_ENV);
        }
        this.budgetMs = properties.requestBudget().toMillis();
        this.workers = new ThreadPoolExecutor(properties.workerThreads(), properties.workerThreads(), 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(properties.workerQueueCapacity()), Thread.ofPlatform().name("inbox-rpc-", 0).daemon(true).factory(),
                new ThreadPoolExecutor.AbortPolicy());
    }

    private record Source(String caller, String secret, ServiceCallSignatures signatures) {

        static Source of(String caller, String secret) {
            return secret == null || secret.isBlank() ? null
                    : new Source(caller, secret, new ServiceCallSignatures(Map.of(caller, secret), System::currentTimeMillis));
        }
    }

    @Override
    public CompletableFuture<BattleSettlementInboxResponse> enqueueBattleSettlement(BattleSettlementInboxRequest request) {
        return battleCall(PlayerInboxService.BATTLE_ENQUEUE_METHOD, request, true);
    }

    @Override
    public CompletableFuture<BattleSettlementInboxResponse> lookupBattleSettlement(BattleSettlementInboxRequest request) {
        return battleCall(PlayerInboxService.BATTLE_LOOKUP_METHOD, request, false);
    }

    private CompletableFuture<BattleSettlementInboxResponse> battleCall(String method, BattleSettlementInboxRequest request, boolean enqueue) {
        return signedCall(match, method, request, () -> store.battleSettlement(Deadline.after(budgetMs), request, enqueue),
                "player=" + Long.toUnsignedString(request.getPlayerId()) + " battle=" + Long.toUnsignedString(request.getBattleId()));
    }

    @Override
    public CompletableFuture<CosmeticGiftCreditInboxResponse> enqueueCosmeticGiftCredit(CosmeticGiftCreditInboxRequest request) {
        return signedCall(scene, InboxCallContract.ENQUEUE_COSMETIC_GIFT_CREDIT, request,
                () -> store.enqueueCosmeticGiftCredit(Deadline.after(budgetMs), request).toBuilder()
                        .setRequestDigest(ServiceCallSignatures.digest(request)).build(),
                "recipient=" + Long.toUnsignedString(request.getRecipientPlayerId()));
    }

    /**
     * 按来源签名准入的入箱调用：入队前与出队后各核一次签名（排队期间可能过期），回执用同一把密钥按「方法名 + /reply」签名。
     * future 异常完成 = 没有回执，调用方按结局未知重投。
     */
    private <T extends Message> CompletableFuture<T> signedCall(Source source, String method, Message request, Callable<T> work, String who) {
        CompletableFuture<T> result = new CompletableFuture<>();
        try {
            if (source == null) {
                throw new SecurityException("source secret is not configured");
            }
            source.signatures().verify(method, request);
            workers.execute(() -> {
                try {
                    source.signatures().verify(method, request);
                    result.complete(ServiceCallSignatures.sign(method + "/reply", work.call(), InboxCallContract.REPLIER, source.secret(),
                            System.currentTimeMillis()));
                } catch (SecurityException | IllegalArgumentException permanent) {
                    // D-4：永久冲突/参数非法与暂时故障区分记录，便于调用方与告警识别
                    log.error("[PlayerInbox] signed enqueue rejected method={} {} reason={}", method, who, permanent.getMessage());
                    result.completeExceptionally(permanent);
                } catch (Exception transientFailure) {
                    log.warn("[PlayerInbox] signed enqueue has no outcome method={} {} reason={}", method, who, transientFailure.toString());
                    result.completeExceptionally(transientFailure);
                } catch (Error failure) {
                    result.completeExceptionally(failure);
                    throw failure;
                }
            });
        } catch (RuntimeException failure) {
            result.completeExceptionally(failure);
        }
        return result;
    }

    /** retry = true 只表示「这一批提交了、还有剩」；清不下去（池满、超时、库错、玩家行还在）一律异常完成，否则调用方会当成有进展一直重调。 */
    @Override
    public CompletableFuture<PurgeRemovedRoleResponse> purgeRemovedRole(PurgeRemovedRoleRequest request) {
        long player = request.getState().getPlayerId();
        if (player == 0) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("player id is missing"));
        }
        CompletableFuture<PurgeRemovedRoleResponse> response = new CompletableFuture<>();
        try {
            workers.execute(() -> {
                try {
                    boolean more = rolePurge.purge(Deadline.after(Math.min(budgetMs, PURGE_BUDGET_MS)), player);
                    response.complete(PurgeRemovedRoleResponse.newBuilder().setRetry(more).build());
                } catch (Exception e) {
                    log.error("[PlayerInbox] role purge batch failed player={}", Long.toUnsignedString(player), e);
                    response.completeExceptionally(e);
                }
            });
        } catch (RejectedExecutionException full) {
            log.warn("[PlayerInbox] role purge refused, worker queue is full player={}", Long.toUnsignedString(player));
            response.completeExceptionally(full);
        }
        return response;
    }

    @Override
    public CompletableFuture<FetchPlayerInboxResponse> fetchItems(FetchPlayerInboxRequest request) {
        String peer = peer();
        CompletableFuture<FetchPlayerInboxResponse> response = new CompletableFuture<>();
        submit(response, () -> {
            try {
                response.complete(store.fetch(Deadline.after(budgetMs), request, peer));
            } catch (SecurityException denied) {
                log.warn("[PlayerInbox] Fetch refused, scene admission does not match domain={} scene_node_id={}", request.getDomainValue(), Integer.toUnsignedString(request.getSceneNodeId()));
                response.complete(FetchPlayerInboxResponse.newBuilder().setPlayerId(request.getPlayerId()).setDomainValue(request.getDomainValue())
                        .setCorrelationId(request.getCorrelationId()).setFence(com.game.proto.player_inbox.PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_STALE)
                        .setErrorMessage(TipInfoMessage.newBuilder().setId(InboxTips.STALE_OWNER)).build());
            } catch (Exception e) {
                log.error("[PlayerInbox] Fetch failed player={} domain={} scene_node_id={} peer={}", Long.toUnsignedString(request.getPlayerId()),
                        request.getDomainValue(), Integer.toUnsignedString(request.getSceneNodeId()), peer, e);
                response.complete(fetchFault(request));
            }
        }, () -> fetchFault(request));
        return response;
    }

    @Override
    public CompletableFuture<AckPlayerInboxResponse> ackItems(AckPlayerInboxRequest request) {
        String peer = peer();
        CompletableFuture<AckPlayerInboxResponse> response = new CompletableFuture<>();
        submit(response, () -> {
            try {
                response.complete(store.ack(Deadline.after(budgetMs), request, peer));
            } catch (SecurityException denied) {
                log.warn("[PlayerInbox] Ack refused, scene admission does not match domain={} scene_node_id={}", request.getDomainValue(), Integer.toUnsignedString(request.getSceneNodeId()));
                response.complete(AckPlayerInboxResponse.newBuilder().setPlayerId(request.getPlayerId()).setDomainValue(request.getDomainValue())
                        .setCorrelationId(request.getCorrelationId()).setFence(com.game.proto.player_inbox.PlayerInboxFenceVerdict.PLAYER_INBOX_FENCE_STALE)
                        .setErrorMessage(TipInfoMessage.newBuilder().setId(InboxTips.STALE_OWNER)).build());
            } catch (Exception e) {
                log.error("[PlayerInbox] Ack failed player={} domain={} scene_node_id={} peer={}", Long.toUnsignedString(request.getPlayerId()),
                        request.getDomainValue(), Integer.toUnsignedString(request.getSceneNodeId()), peer, e);
                response.complete(ackFault(request));
            }
        }, () -> ackFault(request));
        return response;
    }

    private <T> void submit(CompletableFuture<T> response, Runnable work, java.util.function.Supplier<T> overloaded) {
        try {
            workers.execute(work);
        } catch (RejectedExecutionException e) {
            log.warn("[PlayerInbox] worker queue is full, answered StoreUnavailable");
            response.complete(overloaded.get());
        }
    }

    private static FetchPlayerInboxResponse fetchFault(FetchPlayerInboxRequest request) {
        return FetchPlayerInboxResponse.newBuilder().setPlayerId(request.getPlayerId()).setDomainValue(request.getDomainValue())
                .setCorrelationId(request.getCorrelationId()).setErrorMessage(TipInfoMessage.newBuilder().setId(InboxTips.STORE_UNAVAILABLE))
                .build();
    }

    private static AckPlayerInboxResponse ackFault(AckPlayerInboxRequest request) {
        return AckPlayerInboxResponse.newBuilder().setPlayerId(request.getPlayerId()).setDomainValue(request.getDomainValue())
                .setCorrelationId(request.getCorrelationId()).setErrorMessage(TipInfoMessage.newBuilder().setId(InboxTips.STORE_UNAVAILABLE))
                .build();
    }

    /** 调用方地址（只进日志；内网可信模型下唯一不可伪造的部分）。 */
    private static String peer() {
        try {
            String remote = RpcContext.getServiceContext().getRemoteAddressString();
            return remote == null || remote.isBlank() ? "unknown" : remote;
        } catch (RuntimeException e) {
            return "unknown";
        }
    }

    @Override
    public void close() {
        workers.shutdown();
        try {
            if (!workers.awaitTermination(10, TimeUnit.SECONDS)) {
                workers.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            workers.shutdownNow();
        }
    }
}
