package com.game.common.combatai;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 事件驱动有限状态机：一张 {@code (源状态, 事件) → 目标状态} 的转移表，与 C++ {@code combat_ai::Fsm} 的转移语义一致。
 *
 * <p>只有实时施法的相位迁移在用，所以只有转移表；C++ 那边的五阶段钩子、守卫、异步提交与 Mermaid 导出没有生产调用方，不移植。
 */
public final class Fsm<S, E> {

    private record TransitionKey<S, E>(S from, E event) {
    }

    private final Map<TransitionKey<S, E>, S> transitions = new HashMap<>();
    private S current;

    public Fsm(S initialState) {
        this.current = Objects.requireNonNull(initialState, "initialState");
    }

    /** 登记一个事件：可以从 {@code srcs} 里的任一状态迁到 {@code dst}；同一 (源状态, 事件) 以先登记的为准。 */
    public void addEvent(E event, List<S> srcs, S dst) {
        Objects.requireNonNull(dst, "dst");
        for (S src : srcs) {
            transitions.putIfAbsent(new TransitionKey<>(src, event), dst);
        }
    }

    /** 触发事件；当前状态没有登记这个事件时返回 false、状态不变。 */
    public boolean trigger(E event) {
        S next = transitions.get(new TransitionKey<>(current, event));
        if (next == null) {
            return false;
        }
        current = next;
        return true;
    }

    public S current() {
        return current;
    }
}
