package com.game.scene.craft;

import com.game.proto.CraftProxyStallInfo;
import java.util.List;

/**
 * 为「正在派发的这一条代工请求」现读到的队伍名单与摊位（C++ {@code TeamRosterForRequest} + {@code ProxyStallForRequest}）：同队免费和按条款收钱
 * 是同一个定价决定，两样都只认派发前刚读到的，不回退到任何缓存。请求级数据，不落在玩家或服务上，过时的那份就不会被后来的代码拿去用。
 *
 * @param team        买家所在队伍全部成员的玩家号，含本人；不在队伍里为空表；没读到组队权威为 null
 * @param stallAnswer 目录对点名那位宗师的回答；没读、没读到为 null
 */
public record ProxyOrderReads(List<Long> team, StallAnswer stallAnswer) {

    /** 什么都没读到：不免费；不在本节点的宗师不可用。 */
    public static final ProxyOrderReads NONE = new ProxyOrderReads(null, null);

    /** @param stall 他此刻挂着的摊位；null = 目录说他没有摊位 */
    public record StallAnswer(long masterId, CraftProxyStallInfo stall) {
    }

    /** 是不是买家此刻的队友；只看买家这一侧的名单，对方不必在本节点、也不必在线。没读到权威时答 false。 */
    public boolean isTeammate(long playerId) {
        return team != null && team.contains(playerId);
    }
}
