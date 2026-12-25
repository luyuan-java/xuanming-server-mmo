package com.game.data.consume;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.data.metrics.DataMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.consumer.OffsetResetStrategy;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;

/** 审计消费组的死信 fail-closed 与提交失败的指数退避。 */
class ConsumerLoopDlqTest {

    @Test
    void 提交失败指数退避_首错0ms_随后1s翻倍30s封顶() {
        assertThat(ConsumerLoop.commitFailureBackoffMs(0)).isZero();
        assertThat(ConsumerLoop.commitFailureBackoffMs(1)).isZero();
        assertThat(ConsumerLoop.commitFailureBackoffMs(2)).isEqualTo(1_000L);
        assertThat(ConsumerLoop.commitFailureBackoffMs(3)).isEqualTo(2_000L);
        assertThat(ConsumerLoop.commitFailureBackoffMs(4)).isEqualTo(4_000L);
        assertThat(ConsumerLoop.commitFailureBackoffMs(6)).isEqualTo(16_000L);
        assertThat(ConsumerLoop.commitFailureBackoffMs(7)).isEqualTo(30_000L);
        assertThat(ConsumerLoop.commitFailureBackoffMs(20)).isEqualTo(30_000L);
    }

    @Test
    void 坏消息先写死信再提交_死信写入失败时不提交位点() {
        TopicPartition tp = new TopicPartition("game.audit.txlog", 0);
        java.util.concurrent.atomic.AtomicLong committedOffset = new java.util.concurrent.atomic.AtomicLong(-1L);
        MockConsumer<String, byte[]> consumer = new MockConsumer<>(OffsetResetStrategy.NONE) {
            @Override
            public void commitSync(Map<TopicPartition, OffsetAndMetadata> offsets) {
                super.commitSync(offsets);
                if (offsets.containsKey(tp)) {
                    committedOffset.set(offsets.get(tp).offset());
                }
            }
        };
        consumer.schedulePollTask(() -> {
            consumer.updateBeginningOffsets(Map.of(tp, 0L));
            consumer.rebalance(List.of(tp));
            consumer.addRecord(new ConsumerRecord<>("game.audit.txlog", 0, 0L, "k", new byte[] {1, 2}));
        });
        List<String> deadLetters = new ArrayList<>();
        List<Long> committedWhenWritten = new ArrayList<>();
        AtomicInteger dlqAttempts = new AtomicInteger();
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        DataMetrics metrics = new DataMetrics(meters);
        metrics.registerConsumer("txlog");
        ConsumerLoop<String> loop = new ConsumerLoop<>(
                "txlog", consumer, "game.audit.txlog",
                rec -> ConsumerLoop.Decoded.skip(DataMetrics.Outcome.DECODE_ERROR),
                rows -> 0, metrics, Duration.ofMillis(10), Duration.ofMillis(1), Duration.ofMillis(5),
                1, (d, poll) -> poll.run());
        loop.withDlqSink((rec, reason) -> {
            committedWhenWritten.add(committedOffset.get());
            if (dlqAttempts.incrementAndGet() == 1) {
                throw new RuntimeException("dlq broker down");
            }
            deadLetters.add(rec.offset() + ":" + reason);
            loop.stop();
        });
        loop.run();

        assertThat(dlqAttempts.get()).isEqualTo(2);
        assertThat(meters.get("game.data.kafka.dead.letter.errors").tag("consumer", "txlog").counter().count()).isEqualTo(1);
        assertThat(deadLetters).containsExactly("0:DECODE_ERROR");
        assertThat(committedWhenWritten).as("死信写成之前只提交过日志起点").containsExactly(0L, 0L);
        assertThat(committedOffset.get()).isEqualTo(1L);
    }

    @Test
    void 分区并行落库时坏消息同样先写死信再提交() {
        TopicPartition p0 = new TopicPartition("game.audit.txlog", 0);
        TopicPartition p1 = new TopicPartition("game.audit.txlog", 1);
        List<String> events = new ArrayList<>();
        MockConsumer<String, byte[]> consumer = new MockConsumer<>(OffsetResetStrategy.NONE) {
            @Override
            public void commitSync(Map<TopicPartition, OffsetAndMetadata> offsets) {
                super.commitSync(offsets);
                events.add("commit " + offsets.get(p0).offset() + "," + offsets.get(p1).offset());
            }
        };
        consumer.schedulePollTask(() -> {
            consumer.commitAsync(Map.of(p0, new OffsetAndMetadata(0), p1, new OffsetAndMetadata(0)), null);
            consumer.updateBeginningOffsets(Map.of(p0, 0L, p1, 0L));
            consumer.rebalance(List.of(p0, p1));
            consumer.addRecord(new ConsumerRecord<>("game.audit.txlog", 0, 0L, "k", new byte[] {0}));
            consumer.addRecord(new ConsumerRecord<>("game.audit.txlog", 0, 1L, "k", new byte[] {7}));
            consumer.addRecord(new ConsumerRecord<>("game.audit.txlog", 1, 0L, "k", new byte[] {8}));
        });
        DataMetrics metrics = new DataMetrics(new SimpleMeterRegistry());
        metrics.registerConsumer("txlog");
        ConsumerLoop<Integer> loop = new ConsumerLoop<>(
                "txlog", consumer, "game.audit.txlog",
                rec -> rec.value()[0] == 0 ? ConsumerLoop.Decoded.skip(DataMetrics.Outcome.INVALID) : ConsumerLoop.Decoded.ok((int) rec.value()[0]),
                List::size, metrics, Duration.ZERO, Duration.ofMillis(1), Duration.ofMillis(5),
                2, (d, poll) -> poll.run());
        loop.withDlqSink((rec, reason) -> events.add("dlq " + rec.partition() + ":" + rec.offset() + ":" + reason));
        consumer.schedulePollTask(loop::stop);

        loop.run();

        assertThat(events).containsExactly("dlq 0:0:INVALID", "commit 2,1");
    }
}
