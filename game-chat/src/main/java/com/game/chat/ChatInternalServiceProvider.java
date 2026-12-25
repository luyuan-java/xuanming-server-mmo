package com.game.chat;

import com.game.api.ChatInternalService;
import com.game.api.DubboGroups;
import com.game.chat.service.ChatService;
import com.game.proto.chat.PublishSystemWorldNoticeRequest;
import com.game.proto.chat.PublishSystemWorldNoticeResponse;
import com.game.proto.chat.RetractWorldChatRequest;
import com.game.proto.chat.RetractWorldChatResponse;
import java.util.concurrent.CompletableFuture;
import org.apache.dubbo.config.annotation.DubboService;

/**
 * {@link ChatInternalService} 的 Dubbo 提供方（group {@link DubboGroups#CHAT}，Triple，默认端口 20884）。
 *
 * <p>只收服务间调用，客户端上行的同名消息号由 {@link ChatDispatcher} 拒绝；落库在聊天自己的线程池里跑，不占 Dubbo 线程。
 */
@DubboService(group = DubboGroups.CHAT)
public class ChatInternalServiceProvider implements ChatInternalService {

    private static final long BUDGET_MS = 3_000;

    private final ChatService service;

    public ChatInternalServiceProvider(ChatService service) {
        this.service = service;
    }

    @Override
    public CompletableFuture<PublishSystemWorldNoticeResponse> publishSystemWorldNotice(
            PublishSystemWorldNoticeRequest request) {
        return service.publishSystemWorldNotice(request, BUDGET_MS).toCompletableFuture();
    }

    @Override
    public CompletableFuture<RetractWorldChatResponse> retractWorldChat(RetractWorldChatRequest request) {
        return service.retractWorld(request, BUDGET_MS).toCompletableFuture();
    }
}
