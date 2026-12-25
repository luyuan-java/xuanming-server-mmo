package com.game.discovery.workshard;

import com.game.common.workshard.LoopLiveness;
import com.game.common.workshard.WorkShard;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;

/**
 * 后台循环活性与 64 片分工覆盖率的 Micrometer 指标绑定：
 * <ul>
 *   <li>{@value #METRIC_LAST_COMPLETED}（tags: {@code service}, {@code loop}）：每轮正常完成后更新，有意关闭时摘除；</li>
 *   <li>{@value #METRIC_STALL_THRESHOLD}（同上）：这条循环多久没跑完算停摆，停摆告警拿它当阈值——各循环的间隔从零点几秒到几十分钟，没有通用的数；</li>
 *   <li>{@value #METRIC_LOOP_PANIC}（tags: {@code service}, {@code loop}）：每轮兜住未捕获异常时递增，供通用告警触发；</li>
 *   <li>{@value #METRIC_OWNED_SHARDS}（tags: {@code service}, {@code kind}）：本副本当前负责片数（0..64），各副本求和低于 64 即缺片告警。</li>
 * </ul>
 */
public final class LoopLivenessMeters {

    public static final String METRIC_LAST_COMPLETED = "game.loop.last_completed.epoch_seconds";
    public static final String METRIC_STALL_THRESHOLD = "game.loop.stall.threshold.seconds";
    public static final String METRIC_LOOP_PANIC = "game.loop.panic.total";
    public static final String METRIC_OWNED_SHARDS = "game.workshard.owned_shards";

    private LoopLivenessMeters() {
    }

    /** 绑定一个后台循环的活性 Gauge 与 panic Counter，有意退出时自动摘除 Gauge。 */
    public static LoopLiveness bind(MeterRegistry registry, LoopLiveness liveness) {
        Objects.requireNonNull(registry, "registry");
        Objects.requireNonNull(liveness, "liveness");
        Counter panicCounter = Counter.builder(METRIC_LOOP_PANIC)
                .description("后台循环单轮兜住未捕获异常次数")
                .tag("service", liveness.service())
                .tag("loop", liveness.loop())
                .register(registry);
        Gauge gauge = Gauge.builder(METRIC_LAST_COMPLETED, liveness, LoopLiveness::lastCompletedEpochSeconds)
                .description("后台循环最近一次完整跑完一轮的 Unix 秒")
                .tag("service", liveness.service())
                .tag("loop", liveness.loop())
                .register(registry);
        Gauge threshold = Gauge.builder(METRIC_STALL_THRESHOLD, liveness, LoopLiveness::stallThresholdSeconds)
                .description("How long this loop may go without completing a round before it counts as stalled")
                .tag("service", liveness.service())
                .tag("loop", liveness.loop())
                .register(registry);
        liveness.bindCallbacks(panicCounter::increment, () -> {
            registry.remove(gauge);
            registry.remove(threshold);
        });
        return liveness;
    }

    /**
     * 给节点的逻辑线程挂心跳：每秒在它上面跑一拍，30 秒没跑到就算卡死。scene、battle 的存活探针看 {@link LoopLiveness#stalled()}，
     * 停摆告警与别的循环共用。停逻辑线程之前先 {@code close()}。
     */
    public static LoopLiveness watchLogicLoop(MeterRegistry registry, String service, ScheduledExecutorService logic) {
        LoopLiveness liveness = bind(registry, new LoopLiveness(service, "logic", 30L, System::currentTimeMillis));
        logic.scheduleAtFixedRate(liveness::markCompleted, 1, 1, TimeUnit.SECONDS);
        return liveness;
    }

    /** 绑定一类 64 片分工工作当前本副本承担的片数（供 sum < 64 缺片告警使用）。 */
    public static Gauge bindOwnedShards(MeterRegistry registry, String service, String kind, WorkShard.Membership membership) {
        Objects.requireNonNull(membership, "membership");
        return bindOwnedShards(registry, service, kind, () -> membership.ownedCount(kind));
    }

    /** 同上，读数由循环自己给：成员表未就绪时有的循环会空转，照成员表报就把没人做的片说成有人做。 */
    public static Gauge bindOwnedShards(MeterRegistry registry, String service, String kind, IntSupplier ownedShards) {
        Objects.requireNonNull(registry, "registry");
        Objects.requireNonNull(service, "service");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(ownedShards, "ownedShards");
        return Gauge.builder(METRIC_OWNED_SHARDS, ownedShards::getAsInt)
                .description("本副本在 64 片 HRW 分工中当前负责的片数（全集群求和应等于 64）")
                .tag("service", service)
                .tag("kind", kind)
                .register(registry);
    }
}
