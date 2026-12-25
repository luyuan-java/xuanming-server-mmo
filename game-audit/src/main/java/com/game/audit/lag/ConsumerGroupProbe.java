package com.game.audit.lag;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * 从 broker 读消费组的积压、停滞与保留缺口（同 Go {@code kafkautil.RunGroupLagProbe}）。与消费本身无关：消费者停了、卡在一条消息上，它照样报。
 * 专用后台线程，不与 KafkaConsumer、SQL 落库或 HTTP 请求共用线程。
 * 每个目标全程一个预算；停止打断 Future 等待并立即关闭本探针的 Admin，不动消费者与其他进程。
 */
public final class ConsumerGroupProbe implements SmartLifecycle {
    private static final Logger log = LoggerFactory.getLogger(ConsumerGroupProbe.class);

    /** 多久读一轮；一个目标一轮最多用多久；最近一次成功观测多久之后不再可信（指标变 NaN）。 */
    public record Timing(Duration interval, Duration timeout, Duration staleAfter) {
        public static final Timing DEFAULT = new Timing(Duration.ofSeconds(30), Duration.ofSeconds(10), Duration.ofSeconds(90));
    }

    private final String threadName;
    private final List<GroupOffsetSnapshot.Target> targets;
    private final Map<String, GroupProbeState> states;
    private final Timing timing;
    private final Supplier<GroupOffsetReader> readers;
    private final Clock clock;
    private final LongSupplier nanos;
    private final GroupProbeMetrics metrics;
    private volatile boolean running;
    private Thread worker;
    private GroupOffsetReader active;

    /** @param threadName 探针线程名 */
    public ConsumerGroupProbe(String threadName, List<GroupOffsetSnapshot.Target> targets, Timing timing,
                              Supplier<GroupOffsetReader> readers, Clock clock, MeterRegistry registry) {
        this(threadName, targets, timing, readers, clock, registry, System::nanoTime);
    }

    ConsumerGroupProbe(String threadName, List<GroupOffsetSnapshot.Target> targets, Timing timing,
                       Supplier<GroupOffsetReader> readers, Clock clock, MeterRegistry registry, LongSupplier nanos) {
        this.threadName = Objects.requireNonNull(threadName, "threadName");
        this.targets = List.copyOf(targets);
        this.timing = Objects.requireNonNull(timing, "timing");
        this.readers = Objects.requireNonNull(readers, "readers");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.nanos = Objects.requireNonNull(nanos, "nanos");
        Map<String, GroupProbeState> entries = new HashMap<>();
        for (var target : targets) {
            if (entries.put(target.consumer(), new GroupProbeState(target, timing.staleAfter(), nanos)) != null) {
                throw new IllegalArgumentException("duplicate consumer group probe target: " + target.consumer());
            }
        }
        states = Map.copyOf(entries);
        metrics = new GroupProbeMetrics(registry, states);
    }

    @Override public synchronized void start() {
        if (running) return;
        if (worker != null && worker.isAlive()) throw new IllegalStateException("the previous probe thread has not exited yet");
        states.values().forEach(GroupProbeState::started);
        running = true;
        worker = new Thread(this::run, threadName);
        worker.setDaemon(true);
        worker.start();
    }

    private void run() {
        try {
            while (running) {
                for (var target : targets) {
                    if (!running) return;
                    probe(target);
                }
                Thread.sleep(timing.interval().toMillis());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            synchronized (this) {
                running = false;
                states.values().forEach(GroupProbeState::stopped);
            }
        }
    }

    private void probe(GroupOffsetSnapshot.Target target) {
        ProbeBudget budget = new ProbeBudget(timing.timeout(), nanos);
        // 创建客户端也计入预算。DNS 若阻塞在驱动构造里，停止不无限等待；旧观测仍会由单调时钟转 STALE。
        GroupOffsetReader reader = null;
        try {
            reader = readers.get();
            synchronized (this) {
                if (!running) return;
                active = reader;
            }
            budget.remainingNanos();
            GroupOffsetSnapshot sample = reader.read(target, budget);
            budget.remainingNanos();
            synchronized (this) {
                if (!running) return;
                boolean accepted = states.get(target.consumer()).succeeded(sample, budget.startedNanos(), clock.millis());
                metrics.attempted(target.consumer(), accepted);
                if (!accepted) {
                    log.warn("Consumer group probe failed: consumer={} reason=TOPIC_CHANGED", target.consumer());
                } else if (sample.retentionGap() > 0) {
                    // 原件只含 broker offset；没有玩家、载荷和秘密。每次采样可能重复，不累计为丢失条数。
                    log.error("Retention deleted records the consumer group has not committed yet: consumer={} generation={} topicId={} offsets={}. "
                                    + "The gap closing later does not mean they were processed", target.consumer(), target.generation(),
                            sample.topicId(), sample.partitions());
                }
            }
        } catch (RuntimeException failure) {
            ProbeFailure.Reason reason = failure instanceof ProbeFailure known
                    ? known.reason() : ProbeFailure.Reason.BROKER;
            synchronized (this) {
                if (running) {
                    states.get(target.consumer()).failed(reason, clock.millis());
                    metrics.attempted(target.consumer(), false);
                    log.warn("Consumer group probe failed: consumer={} reason={}", target.consumer(), reason);
                }
            }
        } finally {
            synchronized (this) { if (active == reader) active = null; }
            closeQuietly(reader);
        }
    }

    /** 只返回内存中的原件，不向 broker 发请求；HTTP 线程不会等待外部服务。 */
    public List<GroupProbeState.View> views() {
        return targets.stream().map(target -> states.get(target.consumer()).view()).toList();
    }

    @Override public void stop() {
        GroupOffsetReader closing;
        Thread joining;
        synchronized (this) {
            running = false;
            states.values().forEach(GroupProbeState::stopped);
            closing = active;
            active = null;
            joining = worker;
        }
        if (joining != null) joining.interrupt();
        closeQuietly(closing);
        if (joining != null && joining != Thread.currentThread()) {
            try { joining.join(2_000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            if (joining.isAlive()) log.warn("Consumer group probe thread {} is still exiting", threadName);
        }
    }

    private static void closeQuietly(GroupOffsetReader reader) {
        if (reader == null) return;
        try { reader.close(); } catch (RuntimeException e) { log.warn("Consumer group probe failed to close its admin client: {}", e.toString()); }
    }

    @Override public boolean isRunning() { return running; }
}
