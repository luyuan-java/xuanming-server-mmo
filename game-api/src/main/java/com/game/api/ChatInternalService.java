package com.game.api;

import com.game.proto.chat.PublishSystemWorldNoticeRequest;
import com.game.proto.chat.PublishSystemWorldNoticeResponse;
import java.util.concurrent.CompletableFuture;

/**
 * 聊天服务的服务间内部系统播报接口（Dubbo，game-chat 提供，group {@link DubboGroups#CHAT}）。
 *
 * <p>不占客户端消息号、不进客户端会话白名单（契约标记 {@code CLIENT_RPC_SERVER_ONLY}），供 {@code game-match}
 * 等服务投递白名单模板全服系统公告（如天墉生死状战况、宿敌 ≥3 连胜与终结连胜高光）。
 */
public interface ChatInternalService {

    /** 按严格白名单模板与幂等 {@code notice_id} 发布一条世界频道系统公告（严禁接受自由文本）。 */
    CompletableFuture<PublishSystemWorldNoticeResponse> publishSystemWorldNotice(
            PublishSystemWorldNoticeRequest request);
}
