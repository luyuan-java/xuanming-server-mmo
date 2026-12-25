package com.game.match.placement;

import com.game.api.BattleNodeService;
import com.game.api.DubboGroups;
import com.game.api.match.MatchBudgets;
import com.game.api.rpc.NodeRpcClients;
import com.game.match.port.IdleSweep;
import com.game.match.port.NodeCalls;
import com.game.match.port.NodeClientCache;
import java.time.Duration;
import java.util.Objects;

/**
 * 观众 RPC 按落点直拨 battle 专用的直连客户端缓存——<b>与建房 / 销毁 / 补签用的那一份分开</b>。
 *
 * <p>为什么分开：底层缓存的键只有地址，同一地址上实例号不同就销毁旧引用再建。battle 在原地址重启之后（固定端口的部署与本机切片都是原地址），
 * 建房用的是新实例，正在看旧局的观众指的还是旧实例，共用一份缓存就会互相销毁重建：被销毁的引用上在途的建房变成「结局不明」，
 * 而 battle 重启恢复后的头几秒正是撮合把积压的组发给新实例的时候。分成两份之后两边互不相干；这一份还把目标的实例段固定成空串
 * （{@link DirectPlacementDialer}），永不因实例号重建。
 *
 * <p>单独成一个类型（而不是再登记一个同类型的缓存 bean）只为按类型注入时不与建房的那一份混淆；它不以 {@code NodeCalls<BattleNodeService>}
 * 的身份出现在容器里。空闲的引用由 {@code NodeClientSweeper} 定时清（{@link IdleSweep}）。线程安全。
 */
public final class PlacementClients implements IdleSweep, AutoCloseable {

    /** 空闲多久清掉。长局里还有直拨的话重建一次引用即可。 */
    static final Duration IDLE_TIMEOUT = Duration.ofMinutes(6);

    private final NodeClientCache<BattleNodeService> cache;

    /** 生产装配：自己的 Dubbo 模型与建连线程（{@code match-placement-connect}）；引用上的缺省超时 3 s，每次调用再按次给。 */
    public PlacementClients() {
        this(new NodeClientCache<>("battle-placement", new NodeRpcClients<>("game-match-battle-placement", BattleNodeService.class,
                DubboGroups.BATTLE_NODE, Duration.ofMillis(MatchBudgets.ISSUE_TICKET_TIMEOUT_MS), "match-placement-connect"), IDLE_TIMEOUT));
    }

    PlacementClients(NodeClientCache<BattleNodeService> cache) {
        this.cache = Objects.requireNonNull(cache, "cache");
    }

    /** 直拨用的出站口。 */
    public NodeCalls<BattleNodeService> calls() {
        return cache.calls();
    }

    @Override
    public String name() {
        return cache.name();
    }

    @Override
    public int sweepIdle() {
        return cache.sweepIdle();
    }

    /** 当前缓存着的地址数（测试用）。 */
    int size() {
        return cache.size();
    }

    @Override
    public void close() {
        cache.close();
    }
}
