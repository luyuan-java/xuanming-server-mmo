package com.game.chat;

import com.game.api.ChatInternalService;
import com.game.api.DubboGroups;
import com.game.chat.service.ChatService;
import com.game.proto.chat.PublishSystemWorldNoticeRequest;
import com.game.proto.chat.PublishSystemWorldNoticeResponse;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import org.apache.dubbo.config.annotation.DubboService;

/**
 * {@link ChatInternalService} 的 Dubbo 提供方（group {@link DubboGroups#CHAT}，Triple，默认端口 20884）。
 *
 * <p>仅接受服务间白名单模板播报请求，不开放客户端入口；{@link ChatService#publishSystemWorldNotice} 内部使用
 * 异步 Redis pub/sub 发布，不阻塞 Dubbo 线程。
 */
@DubboService(group = DubboGroups.CHAT)
public class ChatInternalServiceProvider implements ChatInternalService {

    private final ChatService service;

    public ChatInternalServiceProvider(ChatService service) {
        this.service = Objects.requireNonNull(service, "service");
    }

    @Override
    public CompletableFuture<PublishSystemWorldNoticeResponse> publishSystemWorldNotice(
            PublishSystemWorldNoticeRequest request) {
        return CompletableFuture.completedFuture(service.publishSystemWorldNotice(request));
    }
}
