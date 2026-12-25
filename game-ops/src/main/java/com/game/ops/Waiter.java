package com.game.ops;

import java.time.Duration;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** 有上限的轮询；单测换成不真睡的时钟。 */
record Waiter(LongSupplier nowMs, Consumer<Duration> sleep) {

    static final Waiter REAL = new Waiter(() -> System.nanoTime() / 1_000_000, duration -> {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw OpsFailure.failed("interrupted while waiting");
        }
    });

    /**
     * 隔 interval 探一次，直到 probe 给出结果。
     *
     * @param probe 返回 null = 还没好；抛 {@link OpsFailure} = 不用再等了
     * @return 结果；超过 budget 返回 null，由调用方说明停在哪一步、下一步怎么办
     */
    <T> T until(Duration budget, Duration interval, Supplier<T> probe) {
        long deadline = nowMs.getAsLong() + budget.toMillis();
        while (true) {
            T result = probe.get();
            if (result != null || nowMs.getAsLong() >= deadline) {
                return result;
            }
            sleep.accept(interval);
        }
    }
}
