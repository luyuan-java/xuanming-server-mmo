package com.game.guild.activity;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;

class GuildActivityResultsTest {
    private static final GuildActivityResults.Handler NO_QUARANTINE = record -> fail("这一条还不该隔离");

    /** 同生产的 {@code auto.offset.reset=none}：没有起点就报错，不由客户端自己挑。 */
    private static MockConsumer<String, byte[]> newConsumer() {
        return new MockConsumer<>(OffsetResetStrategy.NONE);
    }

    private static long committed(MockConsumer<String, byte[]> consumer, TopicPartition partition) {
        var offset = consumer.committed(Set.of(partition)).get(partition);
        return offset == null ? -1 : offset.offset();
    }

    @Test
    void 新组从日志起点读并先提交起点_SQL未知不确认位点_恢复后重试原记录才确认() throws Exception {
        var consumer = newConsumer();
        var partition = new TopicPartition("fixture", 0);
        var attempts = new AtomicInteger();
        var committed = new CountDownLatch(1);
        var failed = new CountDownLatch(1);
        consumer.schedulePollTask(() -> {
            consumer.updateBeginningOffsets(Map.of(partition, 40L));
            consumer.rebalance(List.of(partition));
            consumer.addRecord(new ConsumerRecord<>("fixture", 0, 40, "7", new byte[] {1}));
        });
        var loop = new GuildActivityResults(consumer, "fixture", record -> {
            assertEquals(40, record.offset());
            if (attempts.incrementAndGet() == 1)
                throw new java.sql.SQLException("未知提交");
            committed.countDown();
        }, NO_QUARANTINE, failure -> failed.countDown());
        var executor = Executors.newSingleThreadExecutor();
        Future<?> task = executor.submit(loop);
        try {
            assertTrue(failed.await(2, TimeUnit.SECONDS));
            assertEquals(40, committed(consumer, partition), "只提交过起点");
            assertTrue(committed.await(3, TimeUnit.SECONDS));
            long until = System.nanoTime() + Duration.ofSeconds(2).toNanos();
            while (committed(consumer, partition) == 40 && System.nanoTime() < until) Thread.onSpinWait();
            assertEquals(41, committed(consumer, partition));
            assertEquals(2, attempts.get());
        } finally {
            loop.stop();
            task.get(3, TimeUnit.SECONDS);
            executor.shutdownNow();
            consumer.close();
        }
    }
    @Test
    void 暂停重试时撤走分区不再处理旧记录且停止可唤醒() throws Exception {
        var consumer = newConsumer();
        var partition = new TopicPartition("fixture", 0);
        var attempts = new AtomicInteger();
        var failed = new CountDownLatch(1);
        var revoked = new CountDownLatch(1);
        consumer.schedulePollTask(() -> {
            consumer.updateBeginningOffsets(Map.of(partition, 0L));
            consumer.rebalance(List.of(partition));
            consumer.addRecord(new ConsumerRecord<>("fixture", 0, 0, "7", new byte[] {1}));
        });
        var loop = new GuildActivityResults(consumer, "fixture", record -> {
            attempts.incrementAndGet();
            consumer.schedulePollTask(() -> {
                consumer.rebalance(List.of());
                revoked.countDown();
            });
            throw new java.sql.SQLException("依赖断开");
        }, NO_QUARANTINE, failure -> failed.countDown());
        var executor = Executors.newSingleThreadExecutor();
        Future<?> task = executor.submit(loop);
        try {
            assertTrue(failed.await(2, TimeUnit.SECONDS));
            assertTrue(revoked.await(2, TimeUnit.SECONDS));
            assertEquals(1, attempts.get());
            assertEquals(0, committed(consumer, partition));
        } finally {
            loop.stop();
            task.get(3, TimeUnit.SECONDS);
            executor.shutdownNow();
            consumer.close();
        }
    }

    private static final TopicPartition BROKEN = new TopicPartition("fixture", 0);
    private static final TopicPartition HEALTHY = new TopicPartition("fixture", 1);

    /** 坏分区两条、好分区两条；坏分区第 0 条的处理永远失败。 */
    private static Map<TopicPartition, Long> runTwoPartitions(GuildActivityResults.Handler quarantine, List<String> settled,
            java.util.function.Predicate<Map<TopicPartition, Long>> until) throws Exception {
        var consumer = newConsumer();
        consumer.schedulePollTask(() -> {
            consumer.updateBeginningOffsets(Map.of(BROKEN, 0L, HEALTHY, 0L));
            consumer.rebalance(List.of(BROKEN, HEALTHY));
            for (var partition : List.of(BROKEN, HEALTHY))
                for (long offset = 0; offset < 2; offset++)
                    consumer.addRecord(new ConsumerRecord<>(partition.topic(), partition.partition(), offset, "7", new byte[] {1}));
        });
        return run(consumer, record -> {
            if (record.partition() == 0 && record.offset() == 0)
                throw new java.sql.SQLException("这一条永远结不了");
            settled.add(record.partition() + "@" + record.offset());
        }, quarantine, until);
    }

    /** 跑到 until 成立为止，返回两个分区各自确认到的位点（没确认过 = -1）。 */
    private static Map<TopicPartition, Long> run(MockConsumer<String, byte[]> consumer, GuildActivityResults.Handler handler,
            GuildActivityResults.Handler quarantine, java.util.function.Predicate<Map<TopicPartition, Long>> until) throws Exception {
        var loop = new GuildActivityResults(consumer, "fixture", handler, quarantine, failure -> {}, failures -> 0);
        var executor = Executors.newSingleThreadExecutor();
        Future<?> task = executor.submit(loop);
        try {
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (true) {
                var offsets = new HashMap<TopicPartition, Long>();
                for (var partition : List.of(BROKEN, HEALTHY))
                    offsets.put(partition, committed(consumer, partition));
                if (until.test(offsets))
                    return offsets;
                assertTrue(System.nanoTime() < deadline, "没等到预期的位点 " + offsets);
                Thread.sleep(5);
            }
        } finally {
            loop.stop();
            task.get(3, TimeUnit.SECONDS);
            executor.shutdownNow();
            consumer.close();
        }
    }

    @Test
    void 一条结不了只停它的分区_满次数隔离后越过() throws Exception {
        var settled = Collections.synchronizedList(new ArrayList<String>());
        var quarantined = Collections.synchronizedList(new ArrayList<String>());
        runTwoPartitions(record -> quarantined.add(record.partition() + "@" + record.offset()), settled,
                offsets -> offsets.get(BROKEN) == 2 && offsets.get(HEALTHY) == 2);
        assertEquals(List.of("0@0"), quarantined);
        assertEquals(Set.of("1@0", "1@1", "0@1"), Set.copyOf(settled));
        assertTrue(settled.indexOf("1@1") < settled.indexOf("0@1"), "好分区不等坏分区那 20 次重试");
    }

    @Test
    void 隔离写不进去就不确认位点_别的分区照常() throws Exception {
        var settled = Collections.synchronizedList(new ArrayList<String>());
        var quarantineAttempts = new AtomicInteger();
        var offsets = runTwoPartitions(record -> {
            quarantineAttempts.incrementAndGet();
            throw new java.sql.SQLException("隔离表写不进");
        }, settled, reached -> reached.get(HEALTHY) == 2 && quarantineAttempts.get() >= 3);
        assertEquals(0, offsets.get(BROKEN), "停在起点");
        assertEquals(List.of("1@0", "1@1"), settled);
    }

    @Test
    void 提交过的位点已不在日志里_只停这个分区_不从日志起点接着读() throws Exception {
        var consumer = newConsumer();
        var settled = Collections.synchronizedList(new ArrayList<String>());
        consumer.schedulePollTask(() -> {
            consumer.commitSync(Map.of(BROKEN, new OffsetAndMetadata(5), HEALTHY, new OffsetAndMetadata(0)));
            consumer.updateBeginningOffsets(Map.of(BROKEN, 8L, HEALTHY, 0L));
            consumer.rebalance(List.of(BROKEN, HEALTHY));
            consumer.addRecord(new ConsumerRecord<>("fixture", 0, 8, "7", new byte[] {1}));
        });
        // 停下来之后再到的一条：别的分区照常
        consumer.schedulePollTask(() -> consumer.addRecord(new ConsumerRecord<>("fixture", 1, 0, "7", new byte[] {1})));
        var offsets = run(consumer, record -> settled.add(record.partition() + "@" + record.offset()), NO_QUARANTINE,
                reached -> reached.get(HEALTHY) == 1);
        assertEquals(5, offsets.get(BROKEN), "位点留给人工重置，缺口告警靠它一直看得见");
        assertEquals(List.of("1@0"), settled);
    }
}
