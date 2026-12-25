package com.game.api;

import com.game.proto.friend.BatchCheckSocialRelationsRequest;
import com.game.proto.friend.BatchCheckSocialRelationsResponse;
import java.util.concurrent.CompletableFuture;

/**
 * 好友服务的服务间内部接口（Dubbo，game-friend 提供，group {@link DubboGroups#FRIEND}）。
 *
 * <p>不占客户端消息号、不进客户端会话白名单（契约标记 {@code CLIENT_RPC_SERVER_ONLY}）。关系查询有三个调用方：{@code game-match}
 * 天墉生死状发战书前校验两队间的拉黑与好友关系；{@code game-scene} 赠礼扣款前校验收礼人是满 7 天的好友；{@code game-guild}
 * 挂追杀令前核好友，好友之间不能互挂刷赏金。
 */
public interface FriendInternalService {

    /** 两组角色（每组 1–5 人）之间有没有任一方向的拉黑、是不是全员互为双向好友；给了最短时长时，两个方向都要满。 */
    CompletableFuture<BatchCheckSocialRelationsResponse> batchCheckSocialRelations(
            BatchCheckSocialRelationsRequest request);

    /**
     * 账号注销删角后的好友收尾清理（幂等），调用方 game-login 的注销执行器。一次调用清一批、一批一个事务：两个方向的好友边（同一事务给对方的好友数减一）、
     * 好友申请、拉黑，好友数行最后删。
     *
     * @return {@code true} 已经没有剩；{@code false} 这一批提交了、还有剩，调用方接着调。清不下去以异常完成，调用方下一轮再来
     */
    default CompletableFuture<Boolean> purgeRemovedRole(long playerId) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("friend role purge is not implemented by this provider"));
    }
}
