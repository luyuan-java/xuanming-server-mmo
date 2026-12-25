package com.game.match.gather;

import com.game.common.deadline.Deadline;

/**
 * battle 节点目录里查一个节点号（Redis {@code game:nodes:battle:0}，由各 battle 节点每 5 s 写一次、TTL 15 s；match-spec §4.3）。
 * battle 是全服一个池、不分 zone。观众 RPC 的直拨判死与原实例存活核对用它；挑建房节点走 {@code global.GlobalRegionPolicy}，不经这里。
 *
 * <p><b>契约</b>：阻塞（一次 Redis 读），<b>永不抛异常</b>；在工作线程与虚拟线程上调；线程安全。目录最多滞后 5 s。
 */
public interface BattleNodes {

    /** 目录里某个节点号此刻的情况（相对于调用方记下的实例）。 */
    enum Lookup {
        /** 目录里有这个节点号，实例就是调用方给的那个：原进程还在册。 */
        SAME_INSTANCE,
        /** 目录里有这个节点号，但实例不同：<b>号已被别的进程接手</b>（判死需要的正面证据）。 */
        OTHER_INSTANCE,
        /** 目录里没有这个节点号（进程退出、丢了租约但还活着、或条目刚过期）：不能证明房间没了。 */
        ABSENT,
        /** 目录读失败或条目损坏：不能证明任何事。 */
        ERROR
    }

    /**
     * 按节点号查一条目录条目并与 {@code instanceId} 比对。直拨只在<b>建连失败</b>之后才调它：
     * 只有 {@link Lookup#OTHER_INSTANCE} 才能据以判「这局确实没了」，其余三种一律按「暂不可用」。
     *
     * @param d 这次读的截止（非 null）；另有实现自己的固定上限（生产 1 s）。已过时不读目录，直接 {@link Lookup#ERROR}；
     *          到点还没读出来同样是 {@link Lookup#ERROR}——「不能证明任何事」，调用方据此不判死
     */
    Lookup lookup(int nodeId, String instanceId, Deadline d);
}
