package com.game.api;

import java.util.concurrent.CompletableFuture;

/** 聚宝斋的服务间内部接口（Dubbo，game-trade 提供，group {@link DubboGroups#TRADE}）。不占消息号、不进客户端白名单。 */
public interface TradeInternalService {

    /**
     * 账号注销删角后的交易收尾清理（幂等），调用方 game-login 的注销执行器。一次调用清一批、一批一个事务：删他的收藏与卖家信用档案，
     * 把他作为买家写过的评价抹掉账号、IP、设备与评语（订单号与评分留着）；成交记录与违约凭证是和对手共有的，保留。
     *
     * @return {@code true} 已经没有剩；{@code false} 这一批提交了、还有剩，调用方接着调。清不下去（SQL 出错、超时）以异常完成，调用方下一轮再来
     */
    CompletableFuture<Boolean> purgeRemovedRole(long playerId);
}
