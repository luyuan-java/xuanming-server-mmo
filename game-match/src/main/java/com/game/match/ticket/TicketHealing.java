package com.game.match.ticket;

import com.game.common.deadline.Deadline;

/**
 * 「这名玩家手里有没有挡路的票」——带自愈的判定（match-spec §2.2「自愈」），成员预检（整队开战、活动开战的第 4 项）用它：
 * <ol>
 *   <li>没有票 → {@link Free}；</li>
 *   <li>已建房的票，那一局已经打完并入账 → 当场放掉 → {@link Free}；</li>
 *   <li>其余（在排、已成局、还没打完或没入账）→ {@link InFlight}，带此刻那张票的票号。</li>
 * </ol>
 *
 * <p>自愈是有副作用的读：即使调用方随后因为别的原因拒绝，残留票也已经被清掉。
 *
 * <p><b>契约</b>：阻塞；在工作线程上调。读票出错或预算用完抛 {@link Deadline.DependencyException}（预检回 {@code TICKET_READ_FAILED}）。
 * 幂等：同一名玩家重复调用结果收敛。线程安全。
 */
public interface TicketHealing {

    /** 判定结果（二选一，调用方穷举）。 */
    sealed interface Verdict {
    }

    /** 没有票，或残留票已被清掉：可以继续。 */
    record Free() implements Verdict {
    }

    /** 有一张在途的票（{@code ticketId} 是玩家此刻那张票的票号）：预检回 {@code TICKET_IN_FLIGHT}。 */
    record InFlight(String ticketId) implements Verdict {
    }

    /** 按上面的规则判定（必要时自愈）。 */
    Verdict healOrBlock(long playerId, Deadline d);
}
