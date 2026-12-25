package com.game.api.rpc;

import com.game.api.proto.AbandonedEnter;
import com.game.api.proto.ClientCall;
import com.game.api.proto.SessionClosed;
import com.game.api.proto.SessionContext;
import com.game.common.release.ReleaseTrack;
import com.game.common.routing.DeterministicApertureSubset;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.apache.dubbo.rpc.cluster.router.RouterSnapshotNode;
import org.apache.dubbo.rpc.cluster.router.state.AbstractStateRouter;
import org.apache.dubbo.rpc.cluster.router.state.BitList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 发布轨道 + 确定性 aperture 连接子集 Dubbo {@code StateRouter}（对齐主仓 {@code release-track-gray-canary.md} §2.4
 * 与 {@code connection-fanout-subsetting-20261106.md} §3.3、§8）：
 * <ol>
 *   <li>先按发布轨道过滤候选提供者：调用方是 {@code canary} 时优先选 {@code canary}、无可用退回 {@code stable}；
 *       {@code stable} 与内部服务间调用永不进 {@code canary}；轨道无法识别的提供者跳过并记 ERROR；</li>
 *   <li>再在选定轨道内按本消费端在同轨道消费端集合里的确定性 aperture 弧收窄提供者子集，保证每台提供者份额一致、绝不遗漏；
 *       当目标数多于 {@code 消费端数 × k} 时自动扩大子集。缺省关（{@code subset.size=0}），直连地址表不要开：表里按扩容上限列出全部
 *       副本，包括还没起来的，一个 gate 的子集可能整个落在没起来的副本上。</li>
 * </ol>
 *
 * <p>直连多个地址时由 {@link DirectAddressRoutingCluster} 把本类接上，注册中心来的地址表由 Dubbo 自己接。
 */
public final class ReleaseTrackAndSubsetRouter<T> extends AbstractStateRouter<T> {

    private static final Logger log = LoggerFactory.getLogger(ReleaseTrackAndSubsetRouter.class);

    private final Supplier<String> selfIdSupplier;
    private final Supplier<Collection<String>> sameTrackPeersSupplier;
    private final int subsetSize;

    public ReleaseTrackAndSubsetRouter(URL url) {
        this(url,
                () -> url.getParameter("subset.self", url.getAddress()),
                () -> List.of(url.getParameter("subset.self", url.getAddress())),
                DeterministicApertureSubset.validateSubsetSize(url.getParameter("subset.size", 0)));
    }

    public ReleaseTrackAndSubsetRouter(URL url,
                                       Supplier<String> selfIdSupplier,
                                       Supplier<Collection<String>> sameTrackPeersSupplier,
                                       int subsetSize) {
        super(url);
        this.selfIdSupplier = Objects.requireNonNull(selfIdSupplier, "selfIdSupplier");
        this.sameTrackPeersSupplier = Objects.requireNonNull(sameTrackPeersSupplier, "sameTrackPeersSupplier");
        this.subsetSize = DeterministicApertureSubset.validateSubsetSize(subsetSize);
    }

    @Override
    protected BitList<Invoker<T>> doRoute(BitList<Invoker<T>> invokers,
                                          URL url,
                                          Invocation invocation,
                                          boolean needToPrintMessage,
                                          org.apache.dubbo.common.utils.Holder<RouterSnapshotNode<T>> routerSnapshotNodeHolder,
                                          org.apache.dubbo.common.utils.Holder<String> messageHolder) throws RpcException {
        if (invokers == null || invokers.isEmpty()) {
            return invokers;
        }
        ReleaseTrack callerTrack = resolveCallerTrack(invocation);
        // 连不上的金丝雀副本（撤掉了、还没起来）当作不存在：会话直接退回稳定版，不必先失败一次
        List<Invoker<T>> present = invokers.stream().filter(i -> !isCanary(i) || i.isAvailable()).toList();
        List<Invoker<T>> trackFiltered = ReleaseTrack.filterCandidates(
                callerTrack,
                present,
                ReleaseTrackAndSubsetRouter::providerTrackOf,
                bad -> log.error("Provider with an unrecognised release track skipped address={} track={}",
                        bad.getUrl() == null ? "unknown" : bad.getUrl().getAddress(),
                        providerTrackOf(bad)));
        List<Invoker<T>> finalTargets = subsetSize <= 0
                ? trackFiltered
                : DeterministicApertureSubset.selectSubset(
                        selfIdSupplier.get(),
                        sameTrackPeersSupplier.get(),
                        trackFiltered,
                        ReleaseTrackAndSubsetRouter::providerIdentityOf,
                        subsetSize);
        if (finalTargets.size() == invokers.size()) {
            return invokers;
        }
        // 只能从原列表里删：Dubbo 把返回值与原列表按下标求交，另建一个列表返回会选到别的副本上
        Set<Invoker<T>> allowed = new HashSet<>(finalTargets);
        BitList<Invoker<T>> routed = invokers.clone();
        routed.removeIf(invoker -> !allowed.contains(invoker));
        return routed;
    }

    /** 解析本次调用所属发布轨道：优先取请求里会话的 release_track，次取调用附件；缺省为 STABLE（内部调用绝不进 canary）。 */
    static ReleaseTrack resolveCallerTrack(Invocation invocation) {
        if (invocation != null) {
            Object[] args = invocation.getArguments();
            SessionContext session = args == null || args.length == 0 ? null : sessionOf(args[0]);
            if (session != null) {
                return ReleaseTrack.parseDiscoveryTag(session.getReleaseTrack()).orElse(ReleaseTrack.STABLE);
            }
            String attached = invocation.getAttachment(ReleaseTrack.ATTACHMENT_KEY);
            if (attached != null && !attached.isBlank()) {
                return ReleaseTrack.parseDiscoveryTag(attached).orElse(ReleaseTrack.STABLE);
            }
        }
        String ctx = RpcContext.getClientAttachment().getAttachment(ReleaseTrack.ATTACHMENT_KEY);
        return ReleaseTrack.parseDiscoveryTag(ctx).orElse(ReleaseTrack.STABLE);
    }

    /** gate 替一条会话发出的三种调用：客户端消息、会话结束、没送达的进场。同一条会话的都要落在同一条轨道上。 */
    private static SessionContext sessionOf(Object request) {
        return switch (request) {
            case ClientCall call when call.hasSession() -> call.getSession();
            case SessionClosed closed when closed.hasSession() -> closed.getSession();
            case AbandonedEnter abandoned when abandoned.hasSession() -> abandoned.getSession();
            case null, default -> null;
        };
    }

    private static boolean isCanary(Invoker<?> invoker) {
        return ReleaseTrack.parseDiscoveryTag(providerTrackOf(invoker)).filter(ReleaseTrack::isCanary).isPresent();
    }

    private static String providerTrackOf(Invoker<?> invoker) {
        URL u = invoker.getUrl();
        return u == null ? "" : u.getParameter(ReleaseTrack.URL_PARAM_KEY, "");
    }

    private static String providerIdentityOf(Invoker<?> invoker) {
        URL u = invoker.getUrl();
        if (u == null) {
            return "";
        }
        String id = u.getParameter("instance.id", "");
        return id.isBlank() ? u.getAddress() : id;
    }

    @Override
    public boolean isForce() {
        return true;
    }
}
