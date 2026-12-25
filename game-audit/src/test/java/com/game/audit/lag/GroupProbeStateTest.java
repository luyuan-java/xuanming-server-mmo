package com.game.audit.lag;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class GroupProbeStateTest {
    private final AtomicLong nanos = new AtomicLong();
    private final GroupOffsetSnapshot.Target target = new GroupOffsetSnapshot.Target(
            "transaction_log", "audit-test-g7", 7, "audit-test-group", 1);
    private final GroupProbeState state = new GroupProbeState(target, Duration.ofSeconds(90), nanos::get);

    private GroupOffsetSnapshot sample(String id, long gap, boolean uncommitted) {
        return new GroupOffsetSnapshot(target, id,
                List.of(new GroupOffsetSnapshot.Partition(0, 10, uncommitted ? null : 10 - gap, 30, 20 + gap,
                        uncommitted ? null : gap)), 20 + gap, 20 + gap, gap, uncommitted ? 1 : 0);
    }

    @Test void 未观测UNKNOWN且积压NaN() {
        assertThat(state.view().status()).isEqualTo(GroupProbeState.Status.UNKNOWN);
        assertThat(state.view().lag()).isNaN();
        assertThat(state.view().ageSeconds()).isNaN();
    }

    @Test void 失败保留原件但不再暴露健康数值() {
        var original = sample("topic-a", 0, false);
        state.succeeded(original, 0, 1000);
        state.failed(ProbeFailure.Reason.BROKER, 2000);
        assertThat(state.view().status()).isEqualTo(GroupProbeState.Status.UNKNOWN);
        assertThat(state.view().lastSample()).isSameAs(original);
        assertThat(state.view().lag()).isNaN();
        assertThat(state.view().lastSuccessMillis()).isEqualTo(1000);
    }

    @Test void 到达过期边界即STALE_从读取开始算() {
        nanos.set(Duration.ofSeconds(10).toNanos());
        state.succeeded(sample("topic-a", 0, false), 0, 1000);
        nanos.set(Duration.ofSeconds(90).toNanos());
        assertThat(state.view().status()).isEqualTo(GroupProbeState.Status.STALE);
        assertThat(state.view().ageSeconds()).isEqualTo(90);
        assertThat(state.view().lag()).isNaN();
    }

    @Test void 无提交历史与正常组区分_缺口不能报零() {
        state.succeeded(sample("topic-a", 0, true), 0, 1000);
        assertThat(state.view().status()).isEqualTo(GroupProbeState.Status.NO_COMMIT_HISTORY);
        assertThat(state.view().lag()).isEqualTo(20);
        assertThat(state.view().retentionGap()).isNaN();
        assertThat(state.view().uncommittedPartitions()).isEqualTo(1);
    }

    @Test void 恢复不抹掉曾见缺口_重复采样不累计丢失数() {
        var evidence = sample("topic-a", 7, false);
        state.succeeded(evidence, 0, 1000);
        assertThat(state.view().status()).isEqualTo(GroupProbeState.Status.RETENTION_GAP);
        state.succeeded(evidence, 0, 1500);
        state.succeeded(sample("topic-a", 0, false), 0, 2000);
        assertThat(state.view().status()).isEqualTo(GroupProbeState.Status.OK);
        assertThat(state.view().retentionGap()).isZero();
        assertThat(state.view().lastGapEvidence()).isSameAs(evidence);
        assertThat(state.view().gapHighWater()).isEqualTo(7);
    }

    @Test void 部分分区无历史不隐藏其他分区的确认缺口下界() {
        var mixedTarget = new GroupOffsetSnapshot.Target(target.consumer(), target.topic(), 7, target.group(), 2);
        var mixed = new GroupProbeState(mixedTarget, Duration.ofSeconds(90), nanos::get);
        var sample = new GroupOffsetSnapshot(mixedTarget, "topic-a", List.of(
                new GroupOffsetSnapshot.Partition(0, 10, 3L, 30, 27, 7L),
                new GroupOffsetSnapshot.Partition(1, 20, null, 30, 10, null)), 37, 27, 7, 1);
        mixed.succeeded(sample, 0, 1000);
        assertThat(mixed.view().status()).isEqualTo(GroupProbeState.Status.RETENTION_GAP);
        assertThat(mixed.view().retentionGap()).isNaN();
        assertThat(mixed.view().confirmedGapLowerBound()).isEqualTo(7);
        var registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        try {
            new GroupProbeMetrics(registry, Map.of(target.consumer(), mixed));
            assertThat(registry.scrape())
                    .contains("game_kafka_group_retention_gap{consumer=\"transaction_log\"} NaN")
                    .contains("game_kafka_group_retention_gap_lowerbound{consumer=\"transaction_log\"} 7.0");
        } finally {
            registry.close();
        }
    }

    @Test void 同代topic重建不会被后续采样自动接受() {
        var original = sample("topic-a", 0, false);
        assertThat(state.succeeded(original, 0, 1000)).isTrue();
        assertThat(state.succeeded(sample("topic-b", 0, false), 0, 2000)).isFalse();
        assertThat(state.succeeded(sample("topic-b", 0, false), 0, 3000)).isFalse();
        assertThat(state.view().status()).isEqualTo(GroupProbeState.Status.UNKNOWN);
        assertThat(state.view().reason()).isEqualTo("TOPIC_CHANGED");
        assertThat(state.view().lastSample()).isSameAs(original);
    }

    @Test void nanoTime绕回不误判长时间_时钟倒退则失效() {
        long start = Long.MAX_VALUE - 5;
        nanos.set(Long.MIN_VALUE + 4);
        state.succeeded(sample("topic-a", 0, false), start, 1000);
        assertThat(state.view().status()).isEqualTo(GroupProbeState.Status.OK);
        nanos.set(start - 1);
        assertThat(state.view().status()).isEqualTo(GroupProbeState.Status.STALE);
    }

    @Test void 有积压而位点不动才计停滞_位点前进或积压清零即重来_失明为NaN() {
        observeCommitted(10, 30, 0);
        assertThat(state.commitStallSeconds()).isZero();
        observeCommitted(10, 35, 60);
        assertThat(state.commitStallSeconds()).as("新消息到达不影响计时").isEqualTo(60);
        observeCommitted(12, 35, 120);
        assertThat(state.commitStallSeconds()).as("位点前进").isZero();
        observeCommitted(35, 35, 180);
        observeCommitted(35, 36, 240);
        assertThat(state.commitStallSeconds()).as("积压清零过，从这段积压重新计").isZero();
        observeCommitted(35, 36, 300);
        assertThat(state.commitStallSeconds()).isEqualTo(60);
        state.failed(ProbeFailure.Reason.BROKER, 9000);
        assertThat(state.commitStallSeconds()).isNaN();
    }

    private void observeCommitted(long committed, long end, int atSeconds) {
        long now = Duration.ofSeconds(atSeconds).toNanos();
        nanos.set(now);
        long lag = end - committed;
        state.succeeded(new GroupOffsetSnapshot(target, "topic-a",
                List.of(new GroupOffsetSnapshot.Partition(0, 10, committed, end, lag, 0L)), lag, lag, 0, 0), now, 1000);
    }

    @Test void 停止后原件保留_指标无效() {
        state.succeeded(sample("topic-a", 3, false), 0, 1000);
        state.stopped();
        assertThat(state.view().status()).isEqualTo(GroupProbeState.Status.STOPPED);
        assertThat(state.view().lag()).isNaN();
        assertThat(state.view().lastGapEvidence()).isNotNull();
    }

    @Test void Prometheus名称与未知过期缺口指标闭环_无高基数label() {
        var registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        try {
            var metrics = new GroupProbeMetrics(registry, Map.of(target.consumer(), state));
            assertThat(registry.scrape())
                    .contains("game_kafka_group_lag{consumer=\"transaction_log\"} NaN")
                    .contains("game_kafka_group_probe_status{consumer=\"transaction_log\",status=\"unknown\"} 1.0");
            state.succeeded(sample("topic-a", 7, false), 0, 1000);
            metrics.attempted(target.consumer(), true);
            assertThat(registry.scrape())
                    .contains("game_kafka_group_max_partition_lag{consumer=\"transaction_log\"} 27.0")
                    .contains("game_kafka_group_retention_gap{consumer=\"transaction_log\"} 7.0")
                    .contains("game_kafka_group_retention_gap_observed{consumer=\"transaction_log\"} 1.0")
                    .contains("game_kafka_group_probe_attempts_total{consumer=\"transaction_log\",outcome=\"ok\"} 1.0");
            nanos.set(Duration.ofSeconds(91).toNanos());
            assertThat(registry.scrape()).contains("game_kafka_group_probe_status{consumer=\"transaction_log\",status=\"stale\"} 1.0");
            assertThat(registry.getMeters()).allSatisfy(meter ->
                    assertThat(meter.getId().getTags()).allSatisfy(tag ->
                            assertThat(tag.getKey()).isIn("consumer", "status", "outcome")));
        } finally {
            registry.close();
        }
    }
}
