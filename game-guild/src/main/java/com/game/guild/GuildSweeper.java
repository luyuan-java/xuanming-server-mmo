package com.game.guild;

import com.game.common.workshard.LoopLiveness;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 帮会的周期收尾：每轮按登记顺序逐步跑（到期退款、待入账补发、过期大厅关闭、保留期清理……），每步各自兜底，一步失败不挡后面的，
 * 下一轮再来。每个副本都跑、不选主：各步自己按行抢占或幂等删除。
 *
 * <p>步骤要读写 MySQL，在工作线程上跑；调度线程还管着缓存失效重试与排行锁续期，只负责投递。上一轮没跑完、工作池满了都跳过这一轮。
 */
final class GuildSweeper implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(GuildSweeper.class);

    @FunctionalInterface
    interface Step {
        void run() throws Exception;
    }

    private final Map<String, Step> steps;
    private final Executor worker;
    private final LoopLiveness liveness;
    private final AtomicBoolean running = new AtomicBoolean();
    private final Future<?> schedule;

    /** @param steps 步骤名（只进日志）→ 做什么；按迭代顺序跑 */
    GuildSweeper(Map<String, Step> steps, Executor worker, LoopLiveness liveness, ScheduledExecutorService timer, Duration interval) {
        this.steps = Objects.requireNonNull(steps, "steps");
        this.worker = Objects.requireNonNull(worker, "worker");
        this.liveness = Objects.requireNonNull(liveness, "liveness");
        this.schedule = timer.scheduleWithFixedDelay(this::submit, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    void submit() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            worker.execute(() -> {
                try {
                    liveness.runGuarded(this::round);
                } finally {
                    running.set(false);
                }
            });
        } catch (RejectedExecutionException e) {
            running.set(false);
        }
    }

    private void round() {
        steps.forEach((name, step) -> {
            try {
                step.run();
            } catch (Exception e) {
                log.error("[guild-sweep] step {} failed, retried next round", name, e);
            }
        });
    }

    @Override
    public void close() {
        schedule.cancel(false);
        liveness.close();
    }
}
