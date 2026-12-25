package com.game.data.consume;

import com.game.data.metrics.DataMetrics;
import com.game.data.metrics.DataMetrics.Outcome;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import org.apache.kafka.clients.consumer.Consumer;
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
 * 一个审计 topic 的消费循环（一条专用线程、一个 KafkaConsumer）：
 * <ol>
 *   <li>一次拉取的记录逐条解码；解不出 / 字段非法的先把原件写进死信（{@link #withDlqSink}），写不进就不提交、退避重写；</li>
 *   <li>剩下的行在<b>一个</b>库事务里按位点顺序落库（主键幂等，重放无害）；</li>
 *   <li>落库成功才 {@code commitSync} 位点——崩在两者之间只会重放；</li>
 *   <li>可恢复的库故障：暂停全部分区（继续 poll 保住组成员身份）、退避后原批次重试，不提交、不跳过——宁可积压不丢；</li>
 *   <li>数据错误：逐行重试，仍失败的行写进死信与毒丸日志 {@value #POISON_LOGGER}（行按其 toString；大字段只给字节数）后跳过，其余照常落库；</li>
 *   <li>消费组从没提交过的分区从日志起点读；提交过、但位点已不在日志里的分区停拉并报出来，不跳过、不重启，别的分区照常；</li>
 *   <li>重平衡收走了待落库批次里的分区：整批作废（位点没提交，新主人会重新拿到）。</li>
 * </ol>
 * 停止：{@link #stop()} 唤醒轮询，未提交的批次留给下次启动重放。
 *
 * @param <R> 落库的行类型
 */
public final class ConsumerLoop<R> implements Runnable {

    static final String POISON_LOGGER = "game.audit.poison";
    static final long COMMIT_BACKOFF_INITIAL_MS = 1_000L;
    static final long COMMIT_BACKOFF_MAX_MS = 30_000L;

    private static final Logger log = LoggerFactory.getLogger(ConsumerLoop.class);
    private static final Logger poison = LoggerFactory.getLogger(POISON_LOGGER);

    /** 死信写出端：返回 = broker 已确认；写不进抛异常，本循环据此整批不提交、退避重试。分区并行落库时会被多条线程调用。 */
    @FunctionalInterface
    public interface DlqSink {
        void publish(ConsumerRecord<String, byte[]> record, String reason);
    }

    /** 一条记录的解码结果：成功给出行，否则给出跳过的结局。 */
    public record Decoded<R>(R row, Outcome skipped) {

        public static <R> Decoded<R> ok(R row) {
            return new Decoded<>(row, null);
        }

        public static <R> Decoded<R> skip(Outcome outcome) {
            return new Decoded<>(null, outcome);
        }
    }

    /** 记录解码（必须无副作用、不抛异常）。 */
    @FunctionalInterface
    public interface Decoder<R> {
        Decoded<R> decode(ConsumerRecord<String, byte[]> record);
    }

    /** 落库：在一个事务里插入全部行，返回新插入的行数（其余是已存在的重复行）。失败抛异常（事务已回滚）。 */
    @FunctionalInterface
    public interface Sink<R> {
        int insert(List<R> rows);
    }

    /** 一次拉取里一个分区的部分。 */
    private record Slice<R>(TopicPartition tp, List<R> rows, List<ConsumerRecord<String, byte[]>> sources,
                            long startOffset, OffsetAndMetadata nextOffset, Map<Outcome, Long> skipped) {
    }

    private record BadRecord(ConsumerRecord<String, byte[]> record, String reason) {
    }

    /** 退避等待（测试可替换）。等待期间要继续 poll，所以由循环传入 poll 动作。 */
    @FunctionalInterface
    interface Backoff {
        void await(Duration delay, Runnable pollWhilePaused);
    }

    private final String name;
    private final Consumer<String, byte[]> consumer;
    private final String topic;
    private final Decoder<R> decoder;
    private final Sink<R> sink;
    private final DataMetrics metrics;
    private final Duration pollTimeout;
    private final Duration retryInitial;
    private final Duration retryMax;
    private final Backoff backoff;
    private volatile DlqSink dlqSink;
    /** 连续位点提交失败计数（只在本线程读写）：第 1 次 0ms 立即重投，之后 1s 翻倍、30s 封顶，成功清零。 */
    private int consecutiveCommitFailures;
    /** 按分区并行落库并发上限（见 {@link AuditTopicScalingPolicy#maxDbConcurrency}；1 时退化为单线程整批串行落库）。 */
    private final int dbConcurrency;
    private final java.util.concurrent.Semaphore dbPermits;
    private final java.util.concurrent.ExecutorService partitionPool;
    /** 待落库批次里的分区被收走（重平衡回调里置位，只在本线程读写）。 */
    private final Set<TopicPartition> revokedDuringBatch = new HashSet<>();
    /** 提交过的位点已不在日志里、停拉等人工处理的分区。只在本线程读写。 */
    private final Set<TopicPartition> held = new HashSet<>();
    /** 正在为落库重试而暂停消费（重平衡新分到的分区也要跟着暂停）。只在本线程读写。 */
    private boolean pausedForRetry;
    private volatile boolean running = true;

    public ConsumerLoop(String name, Consumer<String, byte[]> consumer, String topic, Decoder<R> decoder, Sink<R> sink,
                        DataMetrics metrics, Duration pollTimeout, Duration retryInitial, Duration retryMax) {
        this(name, consumer, topic, decoder, sink, metrics, pollTimeout, retryInitial, retryMax, 1);
    }

    public ConsumerLoop(String name, Consumer<String, byte[]> consumer, String topic, Decoder<R> decoder, Sink<R> sink,
                        DataMetrics metrics, Duration pollTimeout, Duration retryInitial, Duration retryMax,
                        int dbConcurrency) {
        this(name, consumer, topic, decoder, sink, metrics, pollTimeout, retryInitial, retryMax, dbConcurrency,
                (delay, pollWhilePaused) -> {
                    long until = System.nanoTime() + delay.toNanos();
                    do {
                        pollWhilePaused.run();
                    } while (System.nanoTime() < until);
                });
    }

    ConsumerLoop(String name, Consumer<String, byte[]> consumer, String topic, Decoder<R> decoder, Sink<R> sink,
                 DataMetrics metrics, Duration pollTimeout, Duration retryInitial, Duration retryMax, Backoff backoff) {
        this(name, consumer, topic, decoder, sink, metrics, pollTimeout, retryInitial, retryMax, 1, backoff);
    }

    ConsumerLoop(String name, Consumer<String, byte[]> consumer, String topic, Decoder<R> decoder, Sink<R> sink,
                 DataMetrics metrics, Duration pollTimeout, Duration retryInitial, Duration retryMax,
                 int dbConcurrency, Backoff backoff) {
        this.name = name;
        this.consumer = consumer;
        this.topic = topic;
        this.decoder = decoder;
        this.sink = sink;
        this.metrics = metrics;
        this.pollTimeout = pollTimeout;
        this.retryInitial = retryInitial;
        this.retryMax = retryMax;
        this.dbConcurrency = Math.max(1, dbConcurrency);
        this.dbPermits = new java.util.concurrent.Semaphore(this.dbConcurrency);
        this.partitionPool = this.dbConcurrency > 1
                ? java.util.concurrent.Executors.newFixedThreadPool(this.dbConcurrency, r -> {
                    Thread t = new Thread(r, "audit-flush-" + name);
                    t.setDaemon(true);
                    return t;
                })
                : null;
        this.backoff = backoff;
    }

    /** 装配死信写出端；没装配时坏消息只计数、写日志后跳过（只有测试这样用）。 */
    public ConsumerLoop<R> withDlqSink(DlqSink dlqSink) {
        this.dlqSink = dlqSink;
        return this;
    }

    /** 连续提交失败退避计算：第 1 次失败 0ms 立即重投，之后 1s 起翻倍、30s 封顶。 */
    public static long commitFailureBackoffMs(int consecutiveFailures) {
        if (consecutiveFailures <= 1) {
            return 0L;
        }
        int shift = Math.min(consecutiveFailures - 2, 10);
        return Math.min(COMMIT_BACKOFF_INITIAL_MS << shift, COMMIT_BACKOFF_MAX_MS);
    }

    private void commitWithBackoff(Map<TopicPartition, OffsetAndMetadata> offsets, String context) {
        try {
            consumer.commitSync(offsets);
            consecutiveCommitFailures = 0;
        } catch (WakeupException e) {
            // 停止时若仅差提交位点，做一次短重试提交，尽量不把已落库批次交还重放
            if (!running) {
                try {
                    consumer.commitSync(offsets, Duration.ofMillis(500));
                    consecutiveCommitFailures = 0;
                } catch (RuntimeException ignored) {
                    log.warn("{} 停止前短重试提交{}失败（已落库，重放无害）", name, context);
                }
            }
            throw e;
        } catch (RuntimeException e) {
            consecutiveCommitFailures++;
            long delayMs = commitFailureBackoffMs(consecutiveCommitFailures);
            log.warn("{} 提交{}失败（连续第 {} 次，退避 {}ms，已落库重放无害）：{}",
                    name, context, consecutiveCommitFailures, delayMs, e.toString());
            if (delayMs > 0L && running) {
                backoff.await(Duration.ofMillis(delayMs), this::pollWhilePaused);
            }
        }
    }

    @Override
    public void run() {
        consumer.subscribe(List.of(topic), new ConsumerRebalanceListener() {
            @Override
            public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
                revokedDuringBatch.addAll(partitions);
                partitions.forEach(held::remove);
                metrics.heldPartitions(name, held.size());
            }

            @Override
            public void onPartitionsAssigned(Collection<TopicPartition> partitions) {
                log.info("{} 分到分区 {}", name, partitions);
                startNeverCommitted(partitions);
                if (pausedForRetry) {
                    consumer.pause(partitions);
                }
            }
        });
        metrics.up(name, true);
        try {
            while (running) {
                ConsumerRecords<String, byte[]> records = poll();
                updateLag();
                if (!records.isEmpty()) {
                    revokedDuringBatch.clear();
                    process(records);
                }
            }
        } catch (WakeupException e) {
            if (running) {
                throw e;
            }
        } catch (RuntimeException e) {
            log.error("{} 消费循环异常退出", name, e);
            throw e;
        } finally {
            metrics.up(name, false);
            metrics.heldPartitions(name, 0);
            if (partitionPool != null) {
                partitionPool.shutdownNow();
            }
            consumer.close(Duration.ofSeconds(5));
        }
    }

    /**
     * 消费组从没提交过的分区从日志起点读，并先把起点提交下去（同 Go {@code group_lag.go} 的 commitStartOffset）。
     * {@code auto.offset.reset=none} 只为「提交过、又越界」停下来等人，全新部署不该停在那里。
     */
    private void startNeverCommitted(Collection<TopicPartition> partitions) {
        Map<TopicPartition, OffsetAndMetadata> committed = consumer.committed(Set.copyOf(partitions));
        List<TopicPartition> fresh = partitions.stream().filter(tp -> committed.get(tp) == null).toList();
        if (fresh.isEmpty()) {
            return; // seekToBeginning 收到空集合会重置全部分区
        }
        consumer.seekToBeginning(fresh);
        Map<TopicPartition, OffsetAndMetadata> start = new HashMap<>();
        for (TopicPartition tp : fresh) {
            start.put(tp, new OffsetAndMetadata(consumer.position(tp)));
        }
        consumer.commitSync(start);
        log.info("{} group never committed these partitions, starting at the beginning of the log: {}", name, start);
    }

    /** 拉一批。已提交的位点不在日志里（保留期删掉了还没消费的记录，或 topic 被重建）的分区停拉，等人工重置位点后重启本服务。 */
    private ConsumerRecords<String, byte[]> poll() {
        try {
            return consumer.poll(pollTimeout);
        } catch (OffsetOutOfRangeException e) {
            consumer.pause(e.partitions());
            if (held.addAll(e.partitions())) {
                metrics.heldPartitions(name, held.size());
                log.error("{} committed offsets are outside the log, these partitions stay stopped until an operator resets the group: {}",
                        name, e.offsetOutOfRangePartitions());
            }
            return ConsumerRecords.empty();
        }
    }

    /** 任意线程：请求停止（唤醒阻塞中的 poll）。 */
    public void stop() {
        running = false;
        consumer.wakeup();
    }

    private void process(ConsumerRecords<String, byte[]> records) {
        List<Slice<R>> slices = new ArrayList<>(records.partitions().size());
        List<BadRecord> bad = new ArrayList<>();
        Map<TopicPartition, Long> batchStart = new HashMap<>();
        for (TopicPartition tp : records.partitions()) {
            Slice<R> slice = decode(tp, records.records(tp), bad);
            slices.add(slice);
            batchStart.put(tp, slice.startOffset());
        }
        // 先写死信、再落库、再提交：位点越过一条坏消息时，它的原件一定已经在死信里
        if (!deadLetter(bad, batchStart)) {
            return;
        }
        if (partitionPool != null && slices.size() > 1) {
            persistInParallel(slices);
            return;
        }
        List<R> rows = new ArrayList<>(records.count());
        List<ConsumerRecord<String, byte[]>> sources = new ArrayList<>(records.count());
        Map<TopicPartition, OffsetAndMetadata> next = new HashMap<>();
        for (Slice<R> slice : slices) {
            rows.addAll(slice.rows());
            sources.addAll(slice.sources());
            next.put(slice.tp(), slice.nextOffset());
        }
        if (!rows.isEmpty() && !persist(rows, sources, batchStart)) {
            return;
        }
        for (Slice<R> slice : slices) {
            slice.skipped().forEach((outcome, count) -> metrics.record(name, outcome, count));
        }
        commitWithBackoff(next, "位点");
    }

    private Slice<R> decode(TopicPartition tp, List<ConsumerRecord<String, byte[]>> records, List<BadRecord> bad) {
        List<R> rows = new ArrayList<>(records.size());
        List<ConsumerRecord<String, byte[]>> sources = new ArrayList<>(records.size());
        Map<Outcome, Long> skipped = new EnumMap<>(Outcome.class);
        for (ConsumerRecord<String, byte[]> record : records) {
            Decoded<R> decoded = decoder.decode(record);
            if (decoded.row() != null) {
                rows.add(decoded.row());
                sources.add(record);
            } else {
                skipped.merge(decoded.skipped(), 1L, Long::sum);
                bad.add(new BadRecord(record, decoded.skipped().name()));
                log.warn("{} 跳过记录 topic={} partition={} offset={} 原因={}", name, record.topic(), record.partition(),
                        record.offset(), decoded.skipped());
            }
        }
        return new Slice<>(tp, rows, sources, records.getFirst().offset(),
                new OffsetAndMetadata(records.getLast().offset() + 1), skipped);
    }

    /** @return true = 坏消息都已写进死信（或没有）；false = 批次作废（停止或分区被收走），不提交 */
    private boolean deadLetter(List<BadRecord> bad, Map<TopicPartition, Long> batchStart) {
        DlqSink dlq = dlqSink;
        if (dlq == null || bad.isEmpty()) {
            return true;
        }
        Duration delay = retryInitial;
        boolean paused = false;
        try {
            while (true) {
                try {
                    for (BadRecord b : bad) {
                        publishDeadLetter(dlq, b.record(), b.reason());
                    }
                    return true;
                } catch (RuntimeException e) {
                    log.error("{} dead letter write failed, offsets stay uncommitted, retry in {}", name, delay, e);
                }
                if (!running) {
                    return false;
                }
                if (!paused) {
                    pauseForRetry();
                    paused = true;
                }
                if (!awaitRetry(delay, batchStart)) {
                    return false;
                }
                delay = nextDelay(delay);
            }
        } finally {
            if (paused) {
                resumeAfterRetry();
            }
        }
    }

    /** 写不进就计一次失败再抛出：两处调用方都不提交位点、退避重来。 */
    private void publishDeadLetter(DlqSink dlq, ConsumerRecord<String, byte[]> record, String reason) {
        try {
            dlq.publish(record, reason);
        } catch (RuntimeException e) {
            metrics.deadLetterError(name);
            throw e;
        }
    }

    private void pauseForRetry() {
        consumer.pause(consumer.assignment());
        pausedForRetry = true;
    }

    /** 恢复仍分给自己的分区（收走的再 resume 会抛 IllegalStateException）；停拉等人工的不恢复。 */
    private void resumeAfterRetry() {
        pausedForRetry = false;
        Set<TopicPartition> resume = new HashSet<>(consumer.paused());
        resume.retainAll(consumer.assignment());
        resume.removeAll(held);
        consumer.resume(resume);
    }

    /** 暂停着退避一次；返回 false = 正在停止或这一批的分区被收走，整批作废（位点没提交，会被重新消费）。 */
    private boolean awaitRetry(Duration delay, Map<TopicPartition, Long> batchStart) {
        backoff.await(delay, this::pollWhilePaused);
        updateLagWhilePaused(batchStart);
        if (!running || revokedDuringBatch.stream().anyMatch(batchStart::containsKey)) {
            log.warn("{} 待处理批次的分区被收走或正在停止，整批作废（位点未提交，会被重新消费）", name);
            return false;
        }
        return true;
    }

    private Duration nextDelay(Duration delay) {
        Duration doubled = delay.multipliedBy(2);
        return doubled.compareTo(retryMax) > 0 ? retryMax : doubled;
    }

    /**
     * 每分区独立攒批并行落库（本循环的并发受 {@code dbPermits} 约束）：
     * 落库成功的分区各自提交位点；失败或重平衡收走的分区按旧重试/重放语义回退，绝不丢数据、绝不跨分区相互阻塞。
     */
    private void persistInParallel(List<Slice<R>> slices) {
        Map<TopicPartition, java.util.concurrent.Future<Boolean>> futures = new HashMap<>(slices.size());
        for (var slice : slices) {
            if (slice.rows().isEmpty()) {
                futures.put(slice.tp(), java.util.concurrent.CompletableFuture.completedFuture(Boolean.TRUE));
                continue;
            }
            futures.put(slice.tp(), partitionPool.submit(() -> {
                dbPermits.acquire();
                try {
                    long started = System.nanoTime();
                    try {
                        int inserted = sink.insert(slice.rows());
                        metrics.insertTime(name, System.nanoTime() - started);
                        metrics.record(name, Outcome.INSERTED, inserted);
                        metrics.record(name, Outcome.DUPLICATE, slice.rows().size() - inserted);
                        return Boolean.TRUE;
                    } catch (RuntimeException e) {
                        metrics.dbError(name);
                        if (DbErrors.isDataError(e)) {
                            insertOneByOne(slice.rows(), slice.sources());
                            return Boolean.TRUE;
                        }
                        log.warn("{} 分区 {} 并行落库遇到可恢复故障，转交顺序重试: {}", name, slice.tp(), e.toString());
                        return Boolean.FALSE;
                    }
                } finally {
                    dbPermits.release();
                }
            }));
        }

        Map<TopicPartition, OffsetAndMetadata> committed = new HashMap<>();
        List<Slice<R>> failedSlices = new ArrayList<>();
        for (var slice : slices) {
            boolean ok = false;
            try {
                ok = Boolean.TRUE.equals(futures.get(slice.tp()).get());
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (java.util.concurrent.ExecutionException ee) {
                log.warn("{} 分区 {} 并行落库异常: {}", name, slice.tp(), ee.getCause().toString());
            }
            if (ok && !revokedDuringBatch.contains(slice.tp())) {
                slice.skipped().forEach((outcome, count) -> metrics.record(name, outcome, count));
                committed.put(slice.tp(), slice.nextOffset());
            } else if (!revokedDuringBatch.contains(slice.tp())) {
                failedSlices.add(slice);
            }
        }
        if (!committed.isEmpty()) {
            commitWithBackoff(committed, "并行成功分区位点");
        }
        // 遇到可恢复故障的分区回落原单分区暂停退避重试，保住组成员身份与不丢语义
        for (var slice : failedSlices) {
            if (!running || revokedDuringBatch.contains(slice.tp())) continue;
            if (persist(slice.rows(), slice.sources(), Map.of(slice.tp(), slice.startOffset()))) {
                slice.skipped().forEach((outcome, count) -> metrics.record(name, outcome, count));
                commitWithBackoff(Map.of(slice.tp(), slice.nextOffset()), "分区 " + slice.tp() + " 重试位点");
            }
        }
    }

    /** @return true = 已落库（可以提交）；false = 批次作废（停止或分区被收走），不提交 */
    private boolean persist(List<R> rows, List<ConsumerRecord<String, byte[]>> sources, Map<TopicPartition, Long> batchStart) {
        Duration delay = retryInitial;
        boolean paused = false;
        try {
            while (true) {
                long started = System.nanoTime();
                try {
                    int inserted = sink.insert(rows);
                    metrics.insertTime(name, System.nanoTime() - started);
                    metrics.record(name, Outcome.INSERTED, inserted);
                    metrics.record(name, Outcome.DUPLICATE, rows.size() - inserted);
                    return true;
                } catch (RuntimeException e) {
                    metrics.dbError(name);
                    if (DbErrors.isDataError(e)) {
                        try {
                            insertOneByOne(rows, sources);
                            return true;
                        } catch (RuntimeException transientError) {
                            // 逐行阶段遇到可恢复故障：已逐行插入的行重放时按主键去重，整批退避重来
                            log.warn("{} 逐行落库时遇到可恢复故障，{} 后整批重试：{}", name, delay, transientError.toString());
                        }
                    } else {
                        log.warn("{} 落库失败，{} 后重试（不提交位点）：{}", name, delay, e.toString());
                    }
                }
                if (!running) {
                    return false;
                }
                if (!paused) {
                    pauseForRetry();
                    paused = true;
                }
                if (!awaitRetry(delay, batchStart)) {
                    return false;
                }
                delay = nextDelay(delay);
            }
        } finally {
            if (paused) {
                resumeAfterRetry();
            }
        }
    }

    /** 暂停期间 poll（保住组成员身份、触发重平衡回调）；万一拉到记录（不该发生）就退回去，留待恢复后重新消费。 */
    private void pollWhilePaused() {
        ConsumerRecords<String, byte[]> unexpected = poll();
        for (TopicPartition tp : unexpected.partitions()) {
            consumer.seek(tp, unexpected.records(tp).get(0).offset());
        }
    }

    /** 数据错误：逐行落库，失败的行写毒丸日志后跳过。可恢复故障在逐行阶段出现时整批按失败重来（抛给上层退避）。 */
    private void insertOneByOne(List<R> rows, List<ConsumerRecord<String, byte[]>> sources) {
        int inserted = 0;
        int duplicates = 0;
        int rejected = 0;
        for (int i = 0; i < rows.size(); i++) {
            try {
                int n = sink.insert(List.of(rows.get(i)));
                inserted += n;
                duplicates += 1 - n;
            } catch (RuntimeException e) {
                if (!DbErrors.isDataError(e)) {
                    throw e;
                }
                rejected++;
                ConsumerRecord<String, byte[]> source = sources.get(i);
                DlqSink dlq = dlqSink;
                if (dlq != null) {
                    publishDeadLetter(dlq, source, e.getClass().getSimpleName());
                }
                poison.error("{} 数据库拒绝的行 topic={} partition={} offset={} row={} 错误={}", name, source.topic(),
                        source.partition(), source.offset(), rows.get(i), e.toString());
            }
        }
        metrics.record(name, Outcome.INSERTED, inserted);
        metrics.record(name, Outcome.DUPLICATE, duplicates);
        metrics.record(name, Outcome.REJECTED, rejected);
    }

    /**
     * 暂停重试期间刷新积压：poll 不拉数据时 currentLag 不更新，而这正是积压在涨的时候。在途未落库的批次也算积压
     * （从批次起点算，其余分区从已提交位点算）。Kafka 也不通时保留旧值。
     */
    private void updateLagWhilePaused(Map<TopicPartition, Long> batchStart) {
        try {
            Set<TopicPartition> assigned = consumer.assignment();
            Duration timeout = pollTimeout.isZero() ? Duration.ofSeconds(1) : pollTimeout;
            Map<TopicPartition, Long> end = consumer.endOffsets(assigned, timeout);
            Map<TopicPartition, OffsetAndMetadata> committed = consumer.committed(assigned, timeout);
            long total = 0;
            for (Map.Entry<TopicPartition, Long> e : end.entrySet()) {
                Long from = batchStart.get(e.getKey());
                if (from == null) {
                    OffsetAndMetadata c = committed.get(e.getKey());
                    from = c != null ? c.offset() : 0L;
                }
                total += Math.max(0, e.getValue() - from);
            }
            metrics.lag(name, total);
        } catch (WakeupException e) {
            throw e;
        } catch (RuntimeException e) {
            log.debug("{} 暂停期间刷新积压失败（保留旧值）：{}", name, e.toString());
        }
    }

    private void updateLag() {
        long total = 0;
        for (TopicPartition tp : consumer.assignment()) {
            OptionalLong lag = consumer.currentLag(tp);
            if (lag.isPresent()) {
                total += lag.getAsLong();
            }
        }
        metrics.lag(name, total);
    }
}
