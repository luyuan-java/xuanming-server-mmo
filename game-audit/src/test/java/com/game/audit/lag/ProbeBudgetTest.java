package com.game.audit.lag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class ProbeBudgetTest {
    @Test void 共用剩余预算_最后不足一毫秒也不重获完整超时() {
        AtomicLong clock = new AtomicLong();
        var budget = new ProbeBudget(Duration.ofSeconds(1), clock::get);
        assertThat(budget.timeoutMillis()).isEqualTo(1000);
        clock.set(999_999_999);
        assertThat(budget.timeoutMillis()).isEqualTo(1);
        assertThat(budget.remainingNanos()).isEqualTo(1);
        clock.incrementAndGet();
        assertThatThrownBy(budget::remainingNanos).hasMessage("BUDGET");
    }

    @Test void nanoTime符号绕回按差值计算() {
        AtomicLong clock = new AtomicLong(Long.MAX_VALUE - 5);
        var budget = new ProbeBudget(Duration.ofSeconds(1), clock::get);
        clock.set(Long.MIN_VALUE + 4);
        assertThat(budget.remainingNanos()).isEqualTo(1_000_000_000L - 10);
    }

    @Test void 已中断线程不得再发新请求_中断标志不清掉() {
        var budget = new ProbeBudget(Duration.ofSeconds(1), () -> 0L);
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(budget::remainingNanos).hasMessage("INTERRUPTED");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally { Thread.interrupted(); }
    }
}
