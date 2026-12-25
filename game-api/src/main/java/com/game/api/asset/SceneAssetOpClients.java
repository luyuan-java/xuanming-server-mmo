package com.game.api.asset;

import com.game.api.DubboGroups;
import com.game.api.SceneAssetOpService;
import com.game.api.proto.AssetOpRequest;
import com.game.api.proto.AssetOpResponse;
import com.game.api.rpc.NodeRpcClients;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * 资产通道调用方的 Dubbo 客户端缓存（基线 {@code scenenode/conn.go} 的 {@code ConnCache}；guild-economy-spec §4.7「客户端缓存」）：
 * {@link NodeRpcClients} 上的一层薄包装，只管把四种资产操作对到方法上。按 (host, port) 缓存、<b>{@code retries = 0}</b>（重投由调用方的循环负责）、
 * 换实例重建、1 秒级重连、久不用的自己回收，全部见 {@link NodeRpcClients}；节点从目录消失时想立刻清掉的用 {@link #evict}。
 *
 * <p>线程安全；{@link #call} 可在任意线程上调（含 Netty I/O / 逻辑线程：不阻塞）。
 */
public final class SceneAssetOpClients implements AutoCloseable {

    /** 单次调用的缺省上限（同基线 CallTimeout 800 ms，{@code caller.go:23-32}）；调用方可按剩余预算传更小的值。 */
    public static final Duration DEFAULT_CALL_TIMEOUT = Duration.ofMillis(800);

    private final NodeRpcClients<SceneAssetOpService> clients;

    /** @param applicationName 调用方的 Dubbo 应用名（如 {@code game-guild-asset}） */
    public SceneAssetOpClients(String applicationName) {
        this.clients = new NodeRpcClients<>(applicationName, SceneAssetOpService.class, DubboGroups.SCENE_ASSET,
                DEFAULT_CALL_TIMEOUT, "scene-asset-connect");
    }

    /**
     * 发一次资产调用。future 异常完成 = 传输失败（连不上、超时、对端过载 / 未就绪 / 鉴权失败、本缓存已关闭），结局未知，调用方按 Retry 处理。
     * 不重试；不阻塞调用线程。
     *
     * @param timeout 这一次的上限（调用方按 {@code min(800 ms, 剩余预算)} 传）；≤ 0 直接异常完成（不发包）
     */
    public CompletableFuture<AssetOpResponse> call(SceneAssetEndpoint endpoint, AssetRpc rpc, AssetOpRequest request,
                                                   Duration timeout) {
        Objects.requireNonNull(rpc, "rpc");
        Objects.requireNonNull(request, "request");
        return clients.call(target(endpoint), timeout, service -> switch (rpc) {
            case DEBIT -> service.debit(request);
            case ABORT_DEBIT -> service.abortDebit(request);
            case CREDIT -> service.credit(request);
            case ACK_RECEIPT -> service.ackReceipt(request);
        });
    }

    /** 取（或开始建）这个地址的客户端（包内可见供测试核对换实例重建）。 */
    CompletableFuture<SceneAssetOpService> clientAsync(SceneAssetEndpoint endpoint) {
        return clients.clientAsync(target(endpoint));
    }

    private static NodeRpcClients.Target target(SceneAssetEndpoint endpoint) {
        Objects.requireNonNull(endpoint, "endpoint");
        return new NodeRpcClients.Target(endpoint.host(), endpoint.port(), endpoint.instanceId());
    }

    /** 这个地址的客户端（若实例相同）不再需要：销毁。 */
    public void evict(SceneAssetEndpoint endpoint) {
        clients.evict(target(endpoint));
    }

    /** 当前缓存的客户端数（含正在建的；指标 / 测试用）。 */
    public int size() {
        return clients.size();
    }

    /** 销毁全部客户端与 Dubbo 模型（等在建的引用至多 5 s）。幂等；之后的 {@link #call} 一律异常完成。 */
    @Override
    public void close() {
        clients.close();
    }
}
