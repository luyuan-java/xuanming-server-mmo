package com.game.match.global;

import com.game.api.proto.BattleNodeInfo;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * 本副本对战斗节点（按实例号）的选点熔断，规则同 C++ 仓 {@code go/match/internal/battleplace}：
 * <ul>
 *   <li>连不上、建房前探测不过、拒绝分配 → 熔断一段时间，第 n 次连续熔断 = min(30 秒 × n, 300 秒)；建房成功即清零；</li>
 *   <li>登记的地址上应答的已是另一个实例 → 永不再选（实例号每个进程生成一次、不复用，它不会再回来）。</li>
 * </ul>
 * 只影响选点：选中的节点在提交点固化进成局行，能不能建房仍由战斗服自己的准入闸判定，认错的代价只是本副本少一台可选节点。
 * 条目不主动清理：每个实例至多各一条，只在出过事时才有。线程安全。
 */
final class BattleNodeFuse {
    static final long COOLDOWN_MS = 30_000L;
    static final long MAX_COOLDOWN_MS = 300_000L;

    private record Broken(long untilMs, int failures) { }

    /** 目录里此刻各状态的节点数（低基数指标 {@code game_match_battle_nodes{state}}）。每台只归一种，判定次序：gone、关闸、熔断。 */
    record Census(int accepting, int notAccepting, int cooldown, int gone) { }

    private final LongSupplier clockMs;
    private final Map<String, Broken> broken = new ConcurrentHashMap<>();
    private final Set<String> gone = ConcurrentHashMap.newKeySet();

    /** @param clockMs 单调毫秒钟（只比较差值） */
    BattleNodeFuse(LongSupplier clockMs) {
        this.clockMs = clockMs;
    }

    void unavailable(String instance) {
        if (instance.isEmpty()) {
            return;
        }
        long now = clockMs.getAsLong();
        broken.compute(instance, (id, old) -> {
            if (old != null && now < old.untilMs()) {
                return old; // 熔断之前就已选中它的并发备战，算同一次
            }
            int failures = old == null || now - old.untilMs() >= MAX_COOLDOWN_MS ? 1 : old.failures() + 1;
            return new Broken(now + Math.min(COOLDOWN_MS * failures, MAX_COOLDOWN_MS), failures);
        });
    }

    void gone(String instance) {
        if (!instance.isEmpty()) {
            gone.add(instance);
        }
    }

    /** 建房成功：连续次数清零（正在走的那一段熔断不提前结束）。 */
    void recovered(String instance) {
        broken.computeIfPresent(instance, (id, old) -> new Broken(old.untilMs(), 0));
    }

    List<BattleNodeInfo> selectable(List<BattleNodeInfo> nodes) {
        long now = clockMs.getAsLong();
        return nodes.stream().filter(n -> !gone.contains(n.getInstanceId()) && !cooling(n.getInstanceId(), now)).toList();
    }

    Census census(List<BattleNodeInfo> nodes) {
        long now = clockMs.getAsLong();
        int accepting = 0;
        int notAccepting = 0;
        int cooldown = 0;
        int lost = 0;
        for (var node : nodes) {
            if (gone.contains(node.getInstanceId())) {
                lost++;
            } else if (!node.getAccepting()) {
                notAccepting++;
            } else if (cooling(node.getInstanceId(), now)) {
                cooldown++;
            } else {
                accepting++;
            }
        }
        return new Census(accepting, notAccepting, cooldown, lost);
    }

    private boolean cooling(String instance, long now) {
        var state = broken.get(instance);
        return state != null && now < state.untilMs();
    }
}
