package com.game.api.rpc;

import org.apache.dubbo.common.utils.UrlUtils;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.cluster.Cluster;
import org.apache.dubbo.rpc.cluster.Constants;
import org.apache.dubbo.rpc.cluster.Directory;
import org.apache.dubbo.rpc.cluster.RouterChain;
import org.apache.dubbo.rpc.cluster.directory.StaticDirectory;

/**
 * 直连多个地址（{@code url="tri://a;tri://b"}，K8s 与本机都是这样）时让 {@link ReleaseTrackAndSubsetRouter} 生效。
 *
 * <p>Dubbo 只给注册中心来的地址表建选路链，直连的地址表不建，选路器不会被调到：表里既有稳定版又有金丝雀副本时，请求会在两者之间
 * 随机分。这里在地址表交给集群之前补上一条链，链上只有我们自己的选路器（Dubbo 自带的那些要靠配置中心下发规则，直连时用不上）。
 */
public final class DirectAddressRoutingCluster implements Cluster {

    /** Dubbo 的扩展名写法：去掉缺省激活的，只留 {@code META-INF/dubbo} 里登记的这一个。 */
    private static final String ONLY_OUR_ROUTER = "-default,releaseTrackAndSubset";

    private final Cluster cluster;

    /** 唯一的构造函数只收一个 {@link Cluster}：Dubbo 据此把本类当包装，自动套在每个引用外面。 */
    public DirectAddressRoutingCluster(Cluster cluster) {
        this.cluster = cluster;
    }

    @Override
    public <T> Invoker<T> join(Directory<T> directory, boolean buildFilterChain) throws RpcException {
        if (directory instanceof StaticDirectory<T> addresses && addresses.getRouterChain() == null
                && addresses.getAllInvokers().size() > 1 // 只有一个地址，没有可选的
                && !UrlUtils.isRegistry(addresses.getUrl())) { // 多个注册中心时，表里是注册中心，不是副本
            RouterChain<T> chain = RouterChain.buildChain(addresses.getInterface(),
                    addresses.getUrl().addParameter(Constants.ROUTER_KEY, ONLY_OUR_ROUTER));
            chain.setInvokers(addresses.getInvokers(), () -> { });
            addresses.setRouterChain(chain);
        }
        return cluster.join(directory, buildFilterChain);
    }
}
