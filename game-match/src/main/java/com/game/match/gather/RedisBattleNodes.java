package com.game.match.gather;

import com.game.api.proto.BattleNodeInfo;
import com.game.common.deadline.Deadline;
import com.game.discovery.NodeDirectory;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.IntFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link BattleNodes} 的生产实现：每次调用现读 Redis 的 battle 节点目录，不在本进程缓存。
 * 只在 future 上等（不持锁），可以在虚拟线程上调。线程安全。
 */
public final class RedisBattleNodes implements BattleNodes {

    private static final Logger log = LoggerFactory.getLogger(RedisBattleNodes.class);

    /** battle 池的目录作用域：全服一个池，不分 zone。 */
    static final int BATTLE_SCOPE = 0;
    /** 读单条目录条目的等待上限：读不出来就按「不能证明任何事」。再按调用方截止的剩余收短。 */
    static final long LOOKUP_WAIT_MS = 1_000;

    /** 按节点号读一条；没有为空；读失败或条目损坏时 future 异常完成（或直接抛 RuntimeException）。 */
    private final IntFunction<CompletableFuture<Optional<BattleNodeInfo>>> find;

    /** 生产装配。 */
    public RedisBattleNodes(NodeDirectory<BattleNodeInfo> directory) {
        this(nodeId -> directory.findAsync(BATTLE_SCOPE, nodeId));
    }

    RedisBattleNodes(IntFunction<CompletableFuture<Optional<BattleNodeInfo>>> find) {
        this.find = Objects.requireNonNull(find, "find");
    }

    @Override
    public Lookup lookup(int nodeId, String instanceId, Deadline d) {
        Objects.requireNonNull(d, "d");
        long remainingNanos = d.remainingNanos();
        if (remainingNanos <= 0) {
            return Lookup.ERROR;
        }
        Optional<BattleNodeInfo> found;
        try {
            CompletableFuture<Optional<BattleNodeInfo>> read = find.apply(nodeId);
            if (read == null) {
                return Lookup.ERROR;
            }
            found = read.get(Math.min(TimeUnit.MILLISECONDS.toNanos(LOOKUP_WAIT_MS), remainingNanos), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Lookup.ERROR;
        } catch (TimeoutException | ExecutionException | RuntimeException e) {
            log.warn("[match] reading the battle directory entry failed node={}: {}", Integer.toUnsignedString(nodeId),
                    String.valueOf(e.getCause() == null ? e : e.getCause()));
            return Lookup.ERROR;
        }
        if (found == null) {
            return Lookup.ERROR;
        }
        if (found.isEmpty()) {
            return Lookup.ABSENT;
        }
        BattleNodeInfo entry = found.get();
        if (entry.getNodeId() != nodeId || entry.getInstanceId().isEmpty()) {
            // 条目与键不符、或没有实例号：正常写者不会产生，不能据以证明任何事
            log.warn("[match] corrupt battle directory entry key_node={} entry_node={} entry_instance='{}'", Integer.toUnsignedString(nodeId),
                    Integer.toUnsignedString(entry.getNodeId()), entry.getInstanceId());
            return Lookup.ERROR;
        }
        return entry.getInstanceId().equals(instanceId == null ? "" : instanceId) ? Lookup.SAME_INSTANCE : Lookup.OTHER_INSTANCE;
    }
}
