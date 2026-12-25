package com.game.audit.lag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(5)
class ConsumerGroupProbeTest {
    private final List<GroupOffsetSnapshot.Target> targets = List.of(
            new GroupOffsetSnapshot.Target("transaction_log", "test-log-g1", 1, "test-log", 1),
            new GroupOffsetSnapshot.Target("player_snapshot", "test-snapshot-g1", 1, "test-snapshot", 1));
    private final ConsumerGroupProbe.Timing timing = new ConsumerGroupProbe.Timing(Duration.ofSeconds(5), Duration.ofSeconds(1), Duration.ofSeconds(10));

    private GroupOffsetSnapshot sample(GroupOffsetSnapshot.Target target) {
        return new GroupOffsetSnapshot(target, "id-" + target.consumer(),
                List.of(new GroupOffsetSnapshot.Partition(0, 0, 10L, 30, 20, 0L)), 20, 20, 0, 0);
    }

    @Test void 装配只登记UNKNOWN_启动后独立两目标_停止关闭自己的reader() {
        AtomicInteger created = new AtomicInteger();
        AtomicInteger closed = new AtomicInteger();
        var meters = new SimpleMeterRegistry();
        try {
            var probe = new ConsumerGroupProbe("probe-test", targets, timing, () -> {
                created.incrementAndGet();
                return new GroupOffsetReader() {
                    final AtomicBoolean once = new AtomicBoolean();
                    @Override public GroupOffsetSnapshot read(GroupOffsetSnapshot.Target target, ProbeBudget budget) {
                        return sample(target);
                    }
                    @Override public void close() { if (once.compareAndSet(false, true)) closed.incrementAndGet(); }
                };
            }, Clock.systemUTC(), meters);
            assertThat(created).hasValue(0);
            assertThat(probe.views()).allSatisfy(view -> assertThat(view.status()).isEqualTo(GroupProbeState.Status.UNKNOWN));
            try {
                probe.start();
                probe.start();
                await().atMost(Duration.ofSeconds(2)).untilAsserted(() ->
                        assertThat(probe.views()).allSatisfy(view -> assertThat(view.status()).isEqualTo(GroupProbeState.Status.OK)));
            } finally { probe.stop(); }
            assertThat(created).hasValue(2);
            assertThat(closed).hasValue(2);
            assertThat(probe.isRunning()).isFalse();
            assertThat(probe.views()).allSatisfy(view -> assertThat(view.status()).isEqualTo(GroupProbeState.Status.STOPPED));
        } finally {
            meters.close();
        }
    }

    @Test void 停止时取消在途请求_迟到成功不能覆盖STOPPED() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger closes = new AtomicInteger();
        var meters = new SimpleMeterRegistry();
        try {
            var probe = new ConsumerGroupProbe("probe-test", targets, timing, () -> new GroupOffsetReader() {
                final AtomicBoolean once = new AtomicBoolean();
                @Override public GroupOffsetSnapshot read(GroupOffsetSnapshot.Target target, ProbeBudget budget) {
                    entered.countDown();
                    try { release.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) {
                        // 模拟底层收到取消后仍返成功；上层必须再复核生命周期。
                    }
                    return sample(target);
                }
                @Override public void close() {
                    if (once.compareAndSet(false, true)) closes.incrementAndGet();
                    release.countDown();
                }
            }, Clock.systemUTC(), meters);
            try {
                probe.start();
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            } finally { probe.stop(); release.countDown(); }
            assertThat(closes).hasValue(1);
            assertThat(probe.views()).allSatisfy(view -> {
                assertThat(view.status()).isEqualTo(GroupProbeState.Status.STOPPED);
                assertThat(view.lastSample()).isNull();
            });
        } finally {
            meters.close();
        }
    }

    @Test void 一个目标失败不把另一个目标置零或阻止观测() {
        var meters = new SimpleMeterRegistry();
        try {
            var probe = new ConsumerGroupProbe("probe-test", targets, timing, () -> new GroupOffsetReader() {
                @Override public GroupOffsetSnapshot read(GroupOffsetSnapshot.Target target, ProbeBudget budget) {
                    if (target.consumer().equals("transaction_log")) {
                        throw new ProbeFailure(ProbeFailure.Reason.BROKER);
                    }
                    return sample(target);
                }
                @Override public void close() {}
            }, Clock.systemUTC(), meters);
            try {
                probe.start();
                await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
                    assertThat(probe.views().get(0).reason()).isEqualTo("BROKER");
                    assertThat(probe.views().get(0).lag()).isNaN();
                    assertThat(probe.views().get(1).status()).isEqualTo(GroupProbeState.Status.OK);
                    assertThat(probe.views().get(1).lag()).isEqualTo(20);
                });
            } finally { probe.stop(); }
        } finally {
            meters.close();
        }
    }
}
