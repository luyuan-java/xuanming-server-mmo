package com.game.guild.activity;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.IntToLongFunction;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.consumer.OffsetOutOfRangeException;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 战报消费循环：处理提交成功才确认位点；一条失败只停它所在的分区，其余分区照常结算。提交过的位点已不在日志里的分区停拉等人工，
 * 不跳到日志起点（消费者要配 {@code auto.offset.reset=none}）。
 *
 * <p>同一条失败满 {@value #MAX_ATTEMPTS} 次（退避 1 秒翻倍、30 秒封顶、带抖动，合计约 4 到 8 分钟）就把原件交给隔离处理，
 * 隔离写成功才越过；写不进去就留在原处继续退避。次数只在内存里：重启或换副本后从头数，最多多等一轮。
 * 对齐权威仓 {@code go/guild/internal/kafka/trial_result_consumer.go} 与 {@code docs/design/kafka-bound-consumer-group.md} §3.1、§7。
 */
public final class GuildActivityResults implements Runnable {

    private static final Logger LOG = LoggerFactory.getLogger(GuildActivityResults.class);

    static final int MAX_ATTEMPTS = 20;
    private static final long IDLE_POLL_MS = 500;
    private static final long MAX_BACKOFF_MS = 30_000;
    private static final Duration COMMIT_TIMEOUT = Duration.ofSeconds(3);

    @FunctionalInterface
    public interface Handler {
        void accept(ConsumerRecord<String, byte[]> record) throws Exception;
    }

    /** 一个分区上拉到了还没确认的记录，队首就是正在处理的那一条。 */
    private static final class Lane {
        private final ArrayDeque<ConsumerRecord<String, byte[]>> records = new ArrayDeque<>();
        private int failures;
        private long retryAtNanos = System.nanoTime();
        /** 队首已处理完、只差确认位点：确认失败只重新确认，不再处理一遍。 */
        private boolean handled;

        private boolean due(long nowNanos) {
            return nowNanos - retryAtNanos >= 0;
        }
    }

    private final org.apache.kafka.clients.consumer.Consumer<String, byte[]> consumer;
    private final String topic;
    private final Handler handler;
    private final Handler quarantine;
    private final Consumer<Exception> failed;
    private final IntToLongFunction backoffMs;
    /** 只在消费线程上读写（再均衡回调也在 poll 里触发）。 */
    private final Map<TopicPartition, Lane> lanes = new HashMap<>();
    /** 提交过的位点已不在日志里、停拉等人工重置的分区。只在消费线程上读写。 */
    private final Set<TopicPartition> held = new HashSet<>();
    private volatile boolean running = true;

    /**
     * @param quarantine 反复失败的那一条的去处；返回即表示原件已持久留存
     * @param failed     每失败一次调一次（计数用）
     */
    public GuildActivityResults(org.apache.kafka.clients.consumer.Consumer<String, byte[]> consumer, String topic, Handler handler,
            Handler quarantine, Consumer<Exception> failed) {
        this(consumer, topic, handler, quarantine, failed, GuildActivityResults::backoff);
    }

    /** @param backoffMs 第几次失败（从 1 起）→ 等多久再试；用例拿它去掉等待 */
    GuildActivityResults(org.apache.kafka.clients.consumer.Consumer<String, byte[]> consumer, String topic, Handler handler,
            Handler quarantine, Consumer<Exception> failed, IntToLongFunction backoffMs) {
        this.consumer = consumer;
        this.topic = topic;
        this.handler = handler;
        this.quarantine = quarantine;
        this.failed = failed;
        this.backoffMs = backoffMs;
    }

    private static long backoff(int failures) {
        long cap = Math.min(MAX_BACKOFF_MS, 1_000L << Math.min(failures - 1, 5));
        return ThreadLocalRandom.current().nextLong(cap / 2, cap + 1);
    }

    public void stop() {
        running = false;
        consumer.wakeup();
    }

    @Override
    public void run() {
        consumer.subscribe(List.of(topic), new ConsumerRebalanceListener() {
            @Override
            public void onPartitionsRevoked(Collection<TopicPartition> revoked) {
                // 没确认的由新的持有者从已确认位点重拉
                lanes.keySet().removeAll(revoked);
                held.removeAll(revoked);
            }

            @Override
            public void onPartitionsAssigned(Collection<TopicPartition> assigned) {
                startNeverCommitted(assigned); // 哪些分区暂停由每轮拉取前统一重算
            }
        });
        try {
            while (running) {
                poll();
                // 每个分区一轮只处理一条：处理再慢也能及时回来拉取，不会超过两次拉取的间隔上限而被踢出消费组
                for (TopicPartition partition : List.copyOf(lanes.keySet())) {
                    Lane lane = lanes.get(partition);
                    if (running && lane != null && lane.due(System.nanoTime())) {
                        handleHead(partition, lane);
                    }
                }
            }
        } catch (WakeupException stop) {
            if (running)
                throw stop;
        }
    }

    /** 消费组从没提交过的分区从日志起点读，先把起点提交下去：此后起点越过它就看得出丢了战报，不会再当成新组悄悄从头开始。 */
    private void startNeverCommitted(Collection<TopicPartition> assigned) {
        Map<TopicPartition, OffsetAndMetadata> committed = consumer.committed(Set.copyOf(assigned), COMMIT_TIMEOUT);
        List<TopicPartition> fresh = assigned.stream().filter(partition -> committed.get(partition) == null).toList();
        if (fresh.isEmpty()) {
            return; // seekToBeginning 收到空集合会重置全部分区
        }
        consumer.seekToBeginning(fresh);
        Map<TopicPartition, OffsetAndMetadata> start = new HashMap<>();
        for (TopicPartition partition : fresh) {
            start.put(partition, new OffsetAndMetadata(consumer.position(partition, COMMIT_TIMEOUT)));
        }
        consumer.commitSync(start, COMMIT_TIMEOUT);
        LOG.info("[guild-activity] group never committed these partitions, starting at the beginning of the log: {}", start);
    }

    /** 手上还有没确认的记录的分区先不拉新的；没有事可做时才等。 */
    private void poll() {
        consumer.pause(lanes.keySet());
        Set<TopicPartition> idle = new HashSet<>(consumer.assignment());
        idle.removeAll(lanes.keySet());
        idle.removeAll(held);
        consumer.resume(idle);
        long now = System.nanoTime();
        long waitNanos = TimeUnit.MILLISECONDS.toNanos(IDLE_POLL_MS);
        for (Lane lane : lanes.values()) {
            waitNanos = Math.min(waitNanos, Math.max(0, lane.retryAtNanos - now));
        }
        ConsumerRecords<String, byte[]> polled;
        try {
            polled = consumer.poll(Duration.ofNanos(waitNanos));
        } catch (OffsetOutOfRangeException lost) {
            consumer.pause(lost.partitions());
            held.addAll(lost.partitions());
            LOG.error("[guild-activity] committed offsets are outside the log, battle results in between were never settled;"
                    + " these partitions stay stopped until an operator resets the group topic={} offsets={}",
                    topic, lost.offsetOutOfRangePartitions());
            return;
        }
        lanes.keySet().retainAll(consumer.assignment());
        for (ConsumerRecord<String, byte[]> record : polled) {
            lanes.computeIfAbsent(new TopicPartition(record.topic(), record.partition()), partition -> new Lane()).records.add(record);
        }
    }

    private void handleHead(TopicPartition partition, Lane lane) {
        ConsumerRecord<String, byte[]> record = lane.records.getFirst();
        try {
            if (!lane.handled) {
                (lane.failures >= MAX_ATTEMPTS ? quarantine : handler).accept(record);
                lane.handled = true;
            }
            consumer.commitSync(Map.of(partition, new OffsetAndMetadata(record.offset() + 1)), COMMIT_TIMEOUT);
        } catch (WakeupException stop) {
            throw stop;
        } catch (Exception failure) {
            lane.failures++;
            lane.retryAtNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(backoffMs.applyAsLong(lane.failures));
            LOG.warn("[guild-activity] battle result not finished, partition held topic={} partition={} offset={} attempt={}",
                    record.topic(), record.partition(), record.offset(), lane.failures, failure);
            failed.accept(failure);
            return;
        }
        lane.records.removeFirst();
        lane.failures = 0;
        lane.handled = false;
        if (lane.records.isEmpty()) {
            lanes.remove(partition);
        }
    }
}
