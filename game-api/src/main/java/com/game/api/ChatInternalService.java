package com.game.api;

import com.game.proto.chat.PublishSystemWorldNoticeRequest;
import com.game.proto.chat.PublishSystemWorldNoticeResponse;
import com.game.proto.chat.RetractWorldChatRequest;
import com.game.proto.chat.RetractWorldChatResponse;
import java.util.concurrent.CompletableFuture;

/**
 * 聊天服务的服务间内部接口（Dubbo，game-chat 提供，group {@link DubboGroups#CHAT}）。
 *
 * <p>两个方法在契约里都标着 {@code CLIENT_RPC_SERVER_ONLY}，客户端直接发一律被拒：系统公告供 {@code game-match} 等服务投递白名单模板的
 * 全服公告（如天墉生死状战况、宿敌 ≥3 连胜与终结连胜高光），撤回供运营后台处理违规消息。
 */
public interface ChatInternalService {

    /** 按严格白名单模板与幂等 {@code notice_id} 发布一条世界频道系统公告（严禁接受自由文本）。 */
    CompletableFuture<PublishSystemWorldNoticeResponse> publishSystemWorldNotice(
            PublishSystemWorldNoticeRequest request);

    /** 撤回一条世界频道消息：拉历史不再返回，在线玩家收到撤回通知。重复撤回照样成功，{@code retracted} 为 false。 */
    CompletableFuture<RetractWorldChatResponse> retractWorldChat(RetractWorldChatRequest request);
}
