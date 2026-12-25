package com.game.payment.core;

import com.game.common.workshard.LoopLiveness;
import com.game.discovery.workshard.LoopLivenessMeters;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * 支付服务的后台循环：5 个租约推进（查单关单、推进商城、执行退款、Google consume 收尾、历史游标补漏）与 1 个只读的积压指标。
 * 所有推进幂等且带租约 CAS，多副本同时运行安全；收到回调或记账后经 {@link #kick()} 立即异步触发一轮商城推进。
 * 推进循环各登记停摆告警；积压指标那条由 {@code GaugeFreshness} 看着。
 */
public final class PaymentWorkers implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(PaymentWorkers.class);

    /** 积压指标的刷新间隔；告警看的是分钟级的积压。 */
    private static final long OLDEST_PENDING_INTERVAL_MS = 30_000L;

    private final PaymentService service;
    private final Duration interval;
    private final Duration refundPollInterval;
    private final Duration historyInterval;
    private final boolean enabled;
    private final MeterRegistry meters;
    private final List<LoopLiveness> liveness = new ArrayList<>();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean kickQueued = new AtomicBoolean(false);
    private volatile ScheduledExecutorService scheduler;

    public PaymentWorkers(PaymentService service, Duration interval, Duration refundPollInterval,
                          Duration historyInterval, boolean enabled, MeterRegistry meters) {
        this.service = Objects.requireNonNull(service, "service");
        this.interval = interval == null ? Duration.ofSeconds(2) : interval;
        this.refundPollInterval = refundPollInterval == null ? Duration.ofSeconds(10) : refundPollInterval;
        this.historyInterval = historyInterval == null ? Duration.ofMinutes(10) : historyInterval;
        this.enabled = enabled;
        this.meters = Objects.requireNonNull(meters, "meters");
        this.service.setKickCallback(this::kick);
    }

    /** 非阻塞叫醒商城推进器：合并并发信号，避免每次回调堆积多余任务。 */
    public void kick() {
        ScheduledExecutorService exec = this.scheduler;
        if (!running.get() || exec == null) {
            return;
        }
        if (kickQueued.compareAndSet(false, true)) {
            try {
                exec.execute(() -> {
                    kickQueued.set(false);
                    runSafely("pushMall(kick)", service::pushMall);
                });
            } catch (RejectedExecutionException stopping) {
                kickQueued.set(false);
                log.debug("[payment] ignore pushMall kick during worker shutdown");
            }
        }
    }

    @Override
    public synchronized void start() {
        if (!enabled || running.get()) {
            return;
        }
        // 每个循环一条线程：谁被下游拖住都不挡别人
        ScheduledExecutorService exec = Executors.newScheduledThreadPool(6,
                Thread.ofPlatform().name("payment-worker-", 0).daemon(true).factory());
        this.scheduler = exec;
        running.set(true);
        long baseMs = Math.max(200L, interval.toMillis());
        long refundMs = Math.max(500L, refundPollInterval.toMillis());
        long histMs = Math.max(1000L, historyInterval.toMillis());
        repeat(exec, "sweep_intents", service::sweepIntents, baseMs);
        repeat(exec, "push_mall", service::pushMall, baseMs);
        repeat(exec, "refund", service::processRefunds, refundMs);
        repeat(exec, "finalize", service::finalizePending, baseMs);
        repeat(exec, "history", service::pollHistory, histMs);
        exec.scheduleWithFixedDelay(() -> runSafely("observeOldestPending", service::observeOldestPending),
                0L, OLDEST_PENDING_INTERVAL_MS, TimeUnit.MILLISECONDS);
        log.info("[payment] background workers started interval={}ms refund={}ms history={}ms", baseMs, refundMs, histMs);
    }

    private void repeat(ScheduledExecutorService exec, String loop, Runnable round, long everyMs) {
        LoopLiveness live = LoopLivenessMeters.bind(meters, new LoopLiveness("payment", loop, Duration.ofMillis(everyMs)));
        liveness.add(live);
        exec.scheduleWithFixedDelay(() -> live.runGuarded(round), everyMs, everyMs, TimeUnit.MILLISECONDS);
    }

    @Override
    public synchronized void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        liveness.forEach(LoopLiveness::close);
        liveness.clear();
        ScheduledExecutorService exec = this.scheduler;
        this.scheduler = null;
        if (exec != null) {
            exec.shutdown();
            try {
                if (!exec.awaitTermination(15, TimeUnit.SECONDS)) {
                    exec.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                exec.shutdownNow();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    private static void runSafely(String name, Runnable task) {
        try {
            task.run();
        } catch (Throwable t) {
            log.error("[payment] background task {} failed: {}", name, t.getMessage(), t);
        }
    }
}
