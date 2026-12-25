package com.game.api;

import com.game.api.proto.ReadPlayerTeamsRequest;
import com.game.api.proto.ReadPlayerTeamsResponse;
import java.util.concurrent.CompletableFuture;

/** 组队的服务间内部接口（Dubbo，game-team 提供，group {@link DubboGroups#TEAM}）。不占消息号、不进客户端白名单。 */
public interface TeamInternalService {

    /**
     * 账号注销删角后的组队收尾清理（幂等），调用方 game-login 的注销执行器。一次调用清一批、一批一个事务：删他的请求回执与已过期的邀请、申请；
     * 成员行要留着保住 epoch，只清掉账号串。整队开战原件是全队共有的，保留。
     *
     * @return {@code true} 已经没有剩；{@code false} 这一批提交了、还有剩，调用方接着调。清不下去以异常完成，调用方下一轮再来
     */
    CompletableFuture<Boolean> purgeRemovedRole(long playerId);

    /**
     * 一次读一批玩家此刻各自的队伍，只读；调用方 game-guild 用它定帮战的参战名单。没有队伍的人不在结果里。
     * 名单不合规、读不出来都以异常完成，不回空结果：空结果的意思是「这些人都没组队」。
     */
    CompletableFuture<ReadPlayerTeamsResponse> readPlayerTeams(ReadPlayerTeamsRequest request);
}
