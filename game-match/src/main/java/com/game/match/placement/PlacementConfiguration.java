package com.game.match.placement;

import com.game.match.gather.BattleNodes;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 按成局记录的地址直拨 battle 的装配，供观众 RPC 用。
 *
 * <p>直拨有<b>自己的</b>直连客户端缓存（{@link PlacementClients}），不与建房 / 查询共用（原因见那个类的注释）；
 * 它的空闲条目由基础设施装配里的 {@code NodeClientSweeper} 定时清（按 {@code IdleSweep} 类型收集）。
 */
@Configuration(proxyBeanMethods = false)
public class PlacementConfiguration {

    /** 直拨专用的直连客户端缓存。销毁时关闭（Spring 按依赖逆序：先停用到它的入口）。 */
    @Bean(destroyMethod = "close")
    public PlacementClients placementClients() {
        return new PlacementClients();
    }

    @Bean
    public PlacementDialer placementDialer(PlacementClients placementClients, BattleNodes battleNodes) {
        return new DirectPlacementDialer(placementClients.calls(), battleNodes, new TcpConnectProbe());
    }
}
