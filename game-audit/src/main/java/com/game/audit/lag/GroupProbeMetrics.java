package com.game.audit.lag;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 全部消费组共用一套指标名，只用 consumer 标签区分，告警规则写一遍就管到每个组。topic、组名、代次、分区与 offset 原件不进标签。
 * 各副本读同一个组、报同一个数，聚合一律取 max。
 */
public final class GroupProbeMetrics {
    private final Map<String, Counter[]> attempts = new HashMap<>();

    public GroupProbeMetrics(MeterRegistry registry, Map<String, GroupProbeState> states) {
        states.forEach((consumer, state) -> {
            Gauge.builder("game.kafka.group.lag", state, s -> s.view().lag())
                    .description("Offsets between the committed position and the log end, summed over all partitions; NaN when the probe is blind")
                    .tag("consumer", consumer).register(registry);
            Gauge.builder("game.kafka.group.max.partition.lag", state, s -> s.view().maxPartitionLag())
                    .description("Largest backlog of a single partition; NaN when the probe is blind")
                    .tag("consumer", consumer).register(registry);
            Gauge.builder("game.kafka.group.commit.stall.seconds", state, GroupProbeState::commitStallSeconds)
                    .description("Longest time a partition with backlog has kept the same committed offset; NaN when the probe is blind")
                    .tag("consumer", consumer).register(registry);
            Gauge.builder("game.kafka.group.retention.gap", state, s -> s.view().retentionGap())
                    .description("Offsets already deleted by retention before the group committed them; NaN when a partition has no commit history or the probe is blind")
                    .tag("consumer", consumer).register(registry);
            Gauge.builder("game.kafka.group.retention.gap.lowerbound", state, s -> s.view().confirmedGapLowerBound())
                    .description("Same as the retention gap, counting only partitions with commit history; NaN when the probe is blind")
                    .tag("consumer", consumer).register(registry);
            Gauge.builder("game.kafka.group.uncommitted.partitions", state, s -> s.view().uncommittedPartitions())
                    .description("Partitions the group never committed on; NaN when the probe is blind")
                    .tag("consumer", consumer).register(registry);
            Gauge.builder("game.kafka.group.probe.age.seconds", state, s -> s.view().ageSeconds())
                    .description("Seconds since the last successful observation started; NaN before the first one")
                    .tag("consumer", consumer).register(registry);
            Gauge.builder("game.kafka.group.retention.gap.observed", state, s -> s.view().lastGapEvidence() == null ? 0 : 1)
                    .description("1 once this process has seen a retention gap; stays 1 after the gap is gone")
                    .tag("consumer", consumer).register(registry);
            Gauge.builder("game.kafka.group.retention.gap.highwater", state, s -> s.view().gapHighWater())
                    .description("Largest retention gap this process has seen")
                    .tag("consumer", consumer).register(registry);
            for (GroupProbeState.Status status : GroupProbeState.Status.values()) {
                Gauge.builder("game.kafka.group.probe.status", state, s -> s.view().status() == status ? 1 : 0)
                        .description("1 for the current probe status, 0 for the others")
                        .tag("consumer", consumer).tag("status", status.name().toLowerCase(Locale.ROOT)).register(registry);
            }
            attempts.put(consumer, new Counter[] {
                    Counter.builder("game.kafka.group.probe.attempts").tag("consumer", consumer).tag("outcome", "ok").register(registry),
                    Counter.builder("game.kafka.group.probe.attempts").tag("consumer", consumer).tag("outcome", "error").register(registry)});
        });
    }

    public void attempted(String consumer, boolean successful) {
        attempts.get(consumer)[successful ? 0 : 1].increment();
    }
}
