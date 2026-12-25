package com.game.chat;

import com.game.api.proto.ClientCall;
import com.game.api.proto.ClientReply;
import com.game.chat.metrics.ChatMetrics;
import com.game.chat.metrics.ChatMetrics.RequestResult;
import com.game.chat.service.ChatService;
import com.game.common.deadline.Deadline;
import com.game.contract.MessageIdRegistry;
import com.game.contract.MessageMethod;
import com.game.proto.TipInfoMessage;
import com.game.proto.chat.PublishSystemWorldNoticeRequest;
import com.game.proto.chat.PullChatHistoryRequest;
import com.game.proto.chat.ReportChatRequest;
import com.game.proto.chat.RetractWorldChatRequest;
import com.game.proto.chat.SendChatRequest;
import com.game.table.ChatErrorTip;
import com.game.table.CommonErrorTip;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import io.micrometer.core.instrument.Timer;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 按消息号把 {@link ClientCall} 派发给 {@link ChatService}（{@code ClientPlayerChat}：61 SendChat、28 PullChatHistory）。
 *
 * <p>与好友的准入不同（同基线）：chat 的会话拦截器对坏头 / player_id = 0 放行到逻辑层，由逻辑层回 in-band 1005，所以这里不拦会话。
 * 请求体解析失败回信封 1003（基线 gRPC 反序列化错误经路由服翻成 1003）；不认识的号 → 1013（契约里没有）/ 1006（有、不归 chat）。
 * 完整原Session传入SQL权威；阻塞工作由聊天有界池承载，不占Dubbo线程。
 */
public final class ChatDispatcher {

    private static final Logger log = LoggerFactory.getLogger(ChatDispatcher.class);

    public static final String SERVICE = "ClientPlayerChat";
    static final String SEND = "SendChat";
    static final String PULL = "PullChatHistory";
    static final String REPORT = "ReportChat";
    static final String RETRACT_WORLD = "RetractWorldChat";
    static final String PUBLISH_SYSTEM_NOTICE = "PublishSystemWorldNotice";

    private final MessageIdRegistry registry;
    private final ChatService service;
    private final ChatMetrics metrics;
    private final long budgetMillis;
    private final int sendId;
    private final int pullId;
    private final int reportId;
    private final int retractWorldId;
    private final int publishSystemNoticeId;

    public ChatDispatcher(MessageIdRegistry registry, ChatService service, ChatMetrics metrics, long budgetMillis) {
        this.registry = registry;
        this.service = service;
        this.metrics = metrics;
        this.budgetMillis = budgetMillis;
        this.sendId = requireMethod(registry, SEND, SendChatRequest.class);
        this.pullId = requireMethod(registry, PULL, PullChatHistoryRequest.class);
        this.reportId = requireMethod(registry, REPORT, ReportChatRequest.class);
        this.retractWorldId = requireMethod(registry, RETRACT_WORLD, RetractWorldChatRequest.class);
        this.publishSystemNoticeId = requireMethod(registry, PUBLISH_SYSTEM_NOTICE, PublishSystemWorldNoticeRequest.class);
    }

    private static int requireMethod(MessageIdRegistry registry, String method, Class<?> requestType) {
        int id = registry.requireId(SERVICE, method);
        MessageMethod contract = registry.byId(id).orElseThrow();
        if (contract.requestPrototype().getClass() != requestType) {
            throw new IllegalStateException("handler type does not match the contract: " + contract.key());
        }
        return id;
    }

    public Set<Integer> routedMessageIds() {
        return Set.of(sendId, pullId, reportId);
    }

    /** 没有调用方截止的派发（单测、进程内直调）：截止只看本地预算。 */
    public CompletableFuture<ClientReply> dispatch(ClientCall call) {
        return dispatch(call, Optional.empty());
    }

    /**
     * @param caller 调用方（gate）的截止：{@code ClientMessageService#handle} 入口在 Dubbo 线程上用 {@code CallerDeadline.fromRpcContext()} 读出，
     *               gate 过了它就放行同一会话的下一条请求（mmorpg client-request-ordering.md §6.1）；为空时只看本地预算。
     *               交给 {@link ChatService} 的预算 = min(本地预算, 它的剩余)，向下取整到毫秒；服务层在同一线程上做完纯校验就据此建截止，
     *               两步之间的偏差在微秒级，远小于调用方截止里已扣的传播余量
     */
    public CompletableFuture<ClientReply> dispatch(ClientCall call, Optional<Deadline> caller) {
        Timer.Sample sample = metrics.startTimer();
        int messageId = call.getMessageId();
        long budget = Deadline.within(budgetMillis, caller).remainingMillis();
        try {
            if (messageId == sendId) {
                SendChatRequest request = SendChatRequest.parseFrom(call.getBody());
                return service.send(call.getSession(), request, budget).toCompletableFuture()
                        .handle((response, error) -> finish(sample, SEND, response, error));
            }
            if (messageId == pullId) {
                PullChatHistoryRequest request = PullChatHistoryRequest.parseFrom(call.getBody());
                return service.pull(call.getSession(), request, budget).toCompletableFuture()
                        .handle((response, error) -> finish(sample, PULL, response, error));
            }
            if (messageId == reportId) {
                ReportChatRequest request = ReportChatRequest.parseFrom(call.getBody());
                return service.report(call.getSession(), request, budget).toCompletableFuture()
                        .handle((response, error) -> finish(sample, REPORT, response, error));
            }
            if (messageId == retractWorldId || messageId == publishSystemNoticeId) {
                String method = messageId == retractWorldId ? RETRACT_WORLD : PUBLISH_SYSTEM_NOTICE;
                // SERVER_ONLY 方法：纵深防御，客户端入口一律回信封 1003
                log.warn("[chat] Client call to server-only method {} rejected, gate={} session={} player={}",
                        method, call.getSession().getGateNodeId(), call.getSession().getSessionId(), call.getSession().getPlayerId());
                metrics.requestCompleted(sample, method, RequestResult.UNSUPPORTED);
                return CompletableFuture.completedFuture(envelope(CommonErrorTip.common_error.kServiceUnavailable_VALUE));
            }
        } catch (InvalidProtocolBufferException e) {
            log.warn("[chat] Request body cannot be parsed, message_id={} gate={} session={}: {}", messageId, call.getSession().getGateNodeId(),
                    call.getSession().getSessionId(), e.getMessage());
            metrics.requestCompleted(sample, methodName(messageId), RequestResult.BAD_REQUEST);
            return CompletableFuture.completedFuture(envelope(CommonErrorTip.common_error.kServiceUnavailable_VALUE));
        }
        Optional<MessageMethod> known = registry.byId(messageId);
        log.warn("[chat] Message not handled here, message_id={} method={}", messageId, known.map(MessageMethod::key).orElse("<unknown>"));
        metrics.requestCompleted(sample, ChatMetrics.UNROUTED, RequestResult.UNSUPPORTED);
        return CompletableFuture.completedFuture(envelope(known.isPresent()
                ? CommonErrorTip.common_error.kFeatureUnavailable_VALUE
                : CommonErrorTip.common_error.kMessageIdNotFound_VALUE));
    }

    private String methodName(int messageId) {
        if (messageId == sendId) return SEND;
        if (messageId == pullId) return PULL;
        if (messageId == reportId) return REPORT;
        if (messageId == retractWorldId) return RETRACT_WORLD;
        if (messageId == publishSystemNoticeId) return PUBLISH_SYSTEM_NOTICE;
        return ChatMetrics.UNROUTED;
    }

    private ClientReply finish(Timer.Sample sample, String method, Message response, Throwable error) {
        if (error != null) {
            // 服务层把每个依赖故障都定性成 in-band 1003；走到这里是程序错误
            log.error("[chat] {} failed", method, error);
            metrics.requestCompleted(sample, method, RequestResult.INTERNAL_ERROR);
            return envelope(CommonErrorTip.common_error.kServiceUnavailable_VALUE);
        }
        metrics.requestCompleted(sample, method, resultOf(response));
        return ClientReply.newBuilder().setBody(response.toByteString()).build();
    }

    static RequestResult resultOf(Message response) {
        FieldDescriptor field = response.getDescriptorForType().findFieldByName("error_message");
        if (field == null || !response.hasField(field)) {
            return RequestResult.OK;
        }
        TipInfoMessage tip = (TipInfoMessage) response.getField(field);
        int id = tip.getId();
        return (id == CommonErrorTip.common_error.kServiceUnavailable_VALUE
                || id == ChatErrorTip.chat_error.kChatContentCheckUnavailable_VALUE)
                ? RequestResult.INTERNAL_ERROR : RequestResult.BUSINESS_ERROR;
    }

    private static ClientReply envelope(int tipId) {
        return ClientReply.newBuilder().setTipId(tipId).build();
    }
}
