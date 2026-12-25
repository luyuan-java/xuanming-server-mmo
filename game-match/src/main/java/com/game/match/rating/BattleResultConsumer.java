package com.game.match.rating;

import com.game.match.metrics.MatchMetrics;
import com.game.match.metrics.MatchMetrics.RatingOutcome;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.google.protobuf.InvalidProtocolBufferException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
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
 * 对局结果 topic 的消费循环（match-spec §5.3；基线 {@code consumer.go:102-152}）：一条专用线程、一个 KafkaConsumer，
 * 把 {@code contracts.kafka.BattleResultEvent} 逐条交给评分入账。模式同 game-data 的 {@code ConsumerLoop}（不能直接依赖那个模块），
 * 区别是这里<b>逐条</b>处理、逐条提交（同基线）：
 * <ol>
 *   <li>key 与 payload 里的 battle_id 不一致只打日志，以 payload 为准；</li>
 *   <li>入账<b>成功才</b> {@code commitSync}（已入账、重复、不计分都算成功）——崩在两者之间只会重放，入账按 battle_id 幂等；</li>
 *   <li><b>失败的那条留在原位，只暂停它所在的分区</b>，别的分区照常消费（同 Go {@code kafkautil.BoundConsumerGroup}：每个分区各自取数、各自退避）。
 *       退避 1 s → 30 s 后重试<b>原记录</b>，不提交位点、不跳过、没有死信；期间 {@code game_match_rating_consumer_paused = 1}。
 *       库故障会自己恢复；解不出的消息与同局原字节冲突等人工处置，毒丸日志 {@value #POISON_LOGGER} 与对应计数每次重试都记；</li>
 *   <li>显式旧兼容模式（{@link FailurePolicy#LEGACY_REJECT_POISON}）把解不出的消息与数据错误（SQLState 22 / 23）写毒丸日志后跳过并提交；</li>
 *   <li>等重试的分区被重平衡收走：放弃它没处理完的记录（位点没提交，新主人会重新拿到）；</li>
 *   <li>已提交的位点不在日志里（停得比保留期还久，没消费的结果被删了）：只停那个分区、打 ERROR，等人重置位点，不自己跳过。
 *       从没提交过的分区从日志起点读，先把起点提交下去，此后起点越过它就看得出丢了结果。</li>
 * </ol>
 * 停止：{@link #stop()} 唤醒轮询；没提交的记录留给下次启动重放。活动局的结果会被 battle 原字节重发几十次，每条都在入账那一步判成不计分。
 *
 * <p>线程：{@link #run()} 独占传入的消费者（KafkaConsumer 不是线程安全的）；只有 {@link #stop()} 可以从别的线程调。
 */
public final class BattleResultConsumer implements Runnable {
    public enum FailurePolicy { SQL_CONFIRMED, LEGACY_REJECT_POISON }
    private final FailurePolicy failurePolicy;

    /** 毒丸日志：需要人工排查的消息（附受限长度的 Base64）。 */
    static final String POISON_LOGGER = "game.match.rating.poison";
    /** 毒丸日志里消息体最多带多少字节（一条 5V5 结果不到 300 字节）。 */
    static final int POISON_MAX_BYTES = 4096;

    private static final Logger log = LoggerFactory.getLogger(BattleResultConsumer.class);
    private static final Logger poison = LoggerFactory.getLogger(POISON_LOGGER);

    /**
     * 入账一条结果（生产为 {@code ratingStore::apply}）：正常返回 = 终态（已入账 / 重复 / 不计分，各自的指标由实现记）；
     * 抛异常 = 没入账；全球模式保留原记录，只有显式旧兼容模式才按数据错误分类跳过。
     */
    @FunctionalInterface
    public interface Handler {
        void handle(BattleResultEvent event);

        /** 旧评分实现只关心事件；来源归档实现覆盖此入口，不能重序列化代替收到的原件。 */
        default void handle(Received received) { handle(received.event()); }
    }

    /** 消费线程固定的来源证据；ByteString 隔离 Kafka 可变缓冲。 */
    public record Received(BattleResultEvent event, com.google.protobuf.ByteString original,
                           String topic, int partition, long offset) {
        public Received {
            Objects.requireNonNull(event, "event");Objects.requireNonNull(original, "original");
            if(topic==null||topic.isBlank()||partition<0||offset<0)throw new IllegalArgumentException("结果来源位点无效");
        }
    }

    @FunctionalInterface
    public interface SourceHandler extends Handler {
        @Override void handle(Received received);
        @Override default void handle(BattleResultEvent event) {
            throw new IllegalArgumentException("结果来源处理必须携带收到的原始字节与位点");
        }
    }

    /** 退避计时（测试可替换）：从现在起算 {@code delay}，返回「到点了没有」。 */
    @FunctionalInterface
    interface Backoff {
        BooleanSupplier start(Duration delay);
    }

    /** 一个分区里还没处理完的记录（按位点顺序）。只在本线程读写。 */
    private static final class Backlog {
        final ArrayDeque<ConsumerRecord<String, byte[]>> records;
        /** 队首那条第一次解出来的原件：重试用的是同一份，不受 Kafka 缓冲复用影响。 */
        Received head;
        Duration delay;
        BooleanSupplier due = () -> true;

        Backlog(List<ConsumerRecord<String, byte[]>> records, Duration delay) {
            this.records = new ArrayDeque<>(records);
            this.delay = delay;
        }
    }

    private final Consumer<String, byte[]> consumer;
    private final String topic;
    private final Handler handler;
    private final MatchMetrics metrics;
    private final Duration pollTimeout;
    private final Duration retryInitial;
    private final Duration retryMax;
    private final Backoff backoff;
    /** 每个分区手上没处理完的记录；一轮处理之后还留在这里的，都是暂停着等重试的分区。只在本线程读写。 */
    private final Map<TopicPartition, Backlog> backlogs = new HashMap<>();
    /** 已提交的位点不在日志里、停着等人的分区。只在本线程读写。 */
    private final Set<TopicPartition> held = new HashSet<>();
    private volatile boolean running = true;
    private volatile byte[] maintenanceFrontier=new byte[0];
    private boolean groupAssigned;
    private final java.util.concurrent.atomic.AtomicReference<ReadinessRequest> readinessRequest=new java.util.concurrent.atomic.AtomicReference<>();
    public interface ReadinessControl {
        com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerReadiness read(com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerGroupReadiness seed);
        void withReady(com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerGroupReadiness seed,com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerReadiness expected,Runnable open);
    }
    private static final class ReadinessRequest {
        final com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerGroupReadiness seed;
        final java.util.concurrent.CompletableFuture<com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerReadiness> result=new java.util.concurrent.CompletableFuture<>();
        volatile com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerGroupReadiness first;
        com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerReadiness expected;Runnable open;final long deadline=System.nanoTime()+10_000_000_000L;boolean cancelled,started;
        ReadinessRequest(com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerGroupReadiness seed){this.seed=seed;}
    }
    public byte[] maintenanceFrontier(){return running?maintenanceFrontier.clone():new byte[0];}
    /** HTTP维护线程提交只读请求；所有KafkaConsumer操作仍由消费线程独占。连续两轮稳定代次才交付。 */
    public com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerReadiness maintenanceReadiness(com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerGroupReadiness seed){return requestReadiness(new ReadinessRequest(seed));}
    public void withMaintenanceReady(com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerGroupReadiness seed,com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerReadiness expected,Runnable open){
        var request=new ReadinessRequest(seed);request.expected=Objects.requireNonNull(expected);request.open=Objects.requireNonNull(open);requestReadiness(request);
    }
    private com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerReadiness requestReadiness(ReadinessRequest request){
        if(!running)throw new IllegalStateException("消费者已停止");
        if(!readinessRequest.compareAndSet(null,request))throw new IllegalStateException("已有消费者资格请求未结束");
        try{return request.result.get(10,java.util.concurrent.TimeUnit.SECONDS);}
        catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("消费者资格等待被取消");}
        catch(java.util.concurrent.ExecutionException|java.util.concurrent.TimeoutException failure){throw new IllegalStateException("消费者资格未知或超时");}
        finally{synchronized(request){if(!request.started)request.cancelled=true;}readinessRequest.compareAndSet(request,null);}
    }
    private void clearReadiness(){maintenanceFrontier=new byte[0];var pending=readinessRequest.get();if(pending!=null)pending.first=null;}
    private void recordReadyPoll(){
        var request=readinessRequest.get();if(request==null||request.result.isDone())return;
        try{
            if(!groupAssigned||!running||!backlogs.isEmpty()){clearReadiness();return;}
            var metadata=consumer.groupMetadata();if(metadata.generationId()<0||metadata.memberId().isBlank()||metadata.groupId().isBlank()){clearReadiness();return;}
            var seed=request.seed;var expected=new java.util.LinkedHashMap<TopicPartition,com.game.player.store.state.SqlWriterMaintenanceReceipt.KafkaPartitionClosure>();
            for(var original:seed.getExpectedPartitionsList())if(original.getGroup().equals(metadata.groupId())&&original.getTopicName().equals(topic)){
                if(expected.put(new TopicPartition(topic,original.getPartition()),original)!=null)throw new IllegalStateException("消费者P0目录重复");
            }
            if(expected.isEmpty())throw new IllegalStateException("实际consumer group/topic不在固定P0目录");
            var assignment=new java.util.HashSet<>(consumer.assignment());if(!expected.keySet().containsAll(assignment))throw new IllegalStateException("实际assignment超出固定P0目录");
            var bounds=Duration.ofSeconds(2);var earliest=consumer.beginningOffsets(assignment,bounds);var ends=consumer.endOffsets(assignment,bounds);var committed=consumer.committed(assignment,bounds);
            var group=seed.toBuilder().setGroup(metadata.groupId()).setGenerationId(metadata.generationId()).setMemberId(metadata.memberId()).clearExpectedPartitions().addAllExpectedPartitions(expected.values()).clearAssignedPartitions();
            for(var partition:assignment.stream().sorted(java.util.Comparator.comparing(TopicPartition::topic).thenComparingInt(TopicPartition::partition)).toList()){
                var original=expected.get(partition);var begin=earliest.get(partition);var finish=ends.get(partition);var next=committed.get(partition);
                if(begin==null||finish==null||next==null||begin<0||begin>original.getProtectedCommittedFloor()||finish<original.getProtectedCommittedFloor()||next.offset()!=finish)throw new IllegalStateException("消费者历史边界、提交位点或末端未知/未排空");
                group.addAssignedPartitions(original.toBuilder().setFinalEarliest(begin).setFinalExclusiveEnd(finish).setFinalCommitted(next.offset()));
            }
            var current=group.build();if(!current.equals(request.first)){request.first=current;maintenanceFrontier=new byte[0];return;}
            var result=com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerReadiness.newBuilder().addGroups(current).build();
            byte[] raw=new byte[result.getSerializedSize()];var out=com.google.protobuf.CodedOutputStream.newInstance(raw);out.useDeterministicSerialization();result.writeTo(out);out.checkNoSpaceLeft();
            maintenanceFrontier=java.security.MessageDigest.getInstance("SHA-256").digest(raw);
            synchronized(request){if(request.cancelled||System.nanoTime()>=request.deadline||readinessRequest.get()!=request)throw new IllegalStateException("消费者资格请求已过期");if(request.expected!=null&&!request.expected.equals(result))throw new IllegalStateException("开放前consumer代次或位点改变");request.started=true;}
            if(request.open!=null)request.open.run();request.result.complete(result);
        }catch(Exception failure){clearReadiness();request.result.completeExceptionally(new IllegalStateException("实际consumer资格核验失败"));}
    }

    public BattleResultConsumer(Consumer<String, byte[]> consumer, String topic, Handler handler, MatchMetrics metrics,
                                Duration pollTimeout, Duration retryInitial, Duration retryMax) {
        this(consumer, topic, handler, metrics, pollTimeout, retryInitial, retryMax, FailurePolicy.SQL_CONFIRMED);
    }

    /** 仅装配层显式选择旧兼容策略；公开入口仍默认等 SQL 确认后才推进位点。 */
    BattleResultConsumer(Consumer<String, byte[]> consumer, String topic, Handler handler, MatchMetrics metrics,
                         Duration pollTimeout, Duration retryInitial, Duration retryMax, FailurePolicy policy) {
        this(consumer, topic, handler, metrics, pollTimeout, retryInitial, retryMax, delay -> {
            long until = System.nanoTime() + delay.toNanos();
            return () -> System.nanoTime() - until >= 0;
        },policy);
    }

    BattleResultConsumer(Consumer<String, byte[]> consumer,String topic,Handler handler,MatchMetrics metrics,
                         Duration pollTimeout,Duration retryInitial,Duration retryMax,Backoff backoff,FailurePolicy policy) {
        this.failurePolicy=Objects.requireNonNull(policy);
        this.consumer = Objects.requireNonNull(consumer, "consumer");
        this.topic = Objects.requireNonNull(topic, "topic");
        this.handler = Objects.requireNonNull(handler, "handler");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.pollTimeout = pollTimeout;
        this.retryInitial = retryInitial;
        this.retryMax = retryMax;
        this.backoff = backoff;
    }

    @Override
    public void run() {
        consumer.subscribe(List.of(topic), new ConsumerRebalanceListener() {
            @Override
            public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
                groupAssigned=false;clearReadiness();held.removeAll(partitions);
                // 没处理完的记录交给新主人（位点没提交）；再分回来的也从已提交位点重新拿
                for (TopicPartition partition : partitions) {
                    if (backlogs.remove(partition) != null) {
                        log.warn("[rating] partition {} revoked while waiting to retry, its uncommitted battle results will be redelivered", partition);
                    }
                }
            }

            @Override
            public void onPartitionsAssigned(Collection<TopicPartition> partitions) {
                groupAssigned=true;clearReadiness();log.info("[rating] 对局结果消费者分到分区 {}", partitions);
                startNeverCommitted(partitions);
            }
        });
        try {
            while (running) {
                // 等重试的分区是暂停着的，这次 poll 只替它们保住组成员身份
                ConsumerRecords<String, byte[]> records = poll();
                for (TopicPartition partition : records.partitions()) {
                    backlogs.put(partition, new Backlog(records.records(partition), retryInitial));
                }
                for (TopicPartition partition : List.copyOf(backlogs.keySet())) {
                    drain(partition, backlogs.get(partition));
                }
                metrics.ratingConsumerPaused(!backlogs.isEmpty() || !held.isEmpty());
                recordReadyPoll();
            }
        } catch (WakeupException e) {
            if (running) {
                throw e;
            }
        } catch (RuntimeException e) {
            log.error("[rating] 对局结果消费循环异常退出", e);
            throw e;
        } finally {
            clearReadiness();var pending=readinessRequest.get();if(pending!=null)pending.result.completeExceptionally(new IllegalStateException("消费者循环已结束"));metrics.ratingConsumerPaused(false);
            consumer.close(Duration.ofSeconds(5));
        }
    }

    private void startNeverCommitted(Collection<TopicPartition> partitions) {
        Map<TopicPartition, OffsetAndMetadata> committed = consumer.committed(Set.copyOf(partitions));
        List<TopicPartition> fresh = partitions.stream().filter(partition -> committed.get(partition) == null).toList();
        if (fresh.isEmpty()) {
            return; // seekToBeginning 收到空集合会重置全部分区
        }
        consumer.seekToBeginning(fresh);
        Map<TopicPartition, OffsetAndMetadata> start = new HashMap<>();
        for (TopicPartition partition : fresh) {
            start.put(partition, new OffsetAndMetadata(consumer.position(partition)));
        }
        consumer.commitSync(start);
        log.info("[rating] group never committed these partitions, starting at the beginning of the log: {}", start);
    }

    private ConsumerRecords<String, byte[]> poll() {
        try {
            return consumer.poll(pollTimeout);
        } catch (OffsetOutOfRangeException lost) {
            consumer.pause(lost.partitions());
            held.addAll(lost.partitions());
            log.error("[rating] committed offsets are outside the log, battle results in between were never applied;"
                    + " these partitions stay stopped until an operator resets the group topic={} offsets={}", topic, lost.offsetOutOfRangePartitions());
            return ConsumerRecords.empty();
        }
    }

    /** 任意线程：请求停止（唤醒阻塞中的 poll）。 */
    public void stop() {
        if(!running)return;
        running = false;clearReadiness();var pending=readinessRequest.get();if(pending!=null)pending.result.completeExceptionally(new IllegalStateException("消费者已停止"));
        consumer.wakeup();
    }

    /** 按位点顺序逐条处理一个分区，每条成功后立即提交它的下一个位点；失败就只暂停这个分区，到点再从失败的那条继续。 */
    private void drain(TopicPartition partition, Backlog backlog) {
        if (!backlog.due.getAsBoolean()) {
            return;
        }
        while (running && !backlog.records.isEmpty()) {
            long offset = backlog.records.peekFirst().offset();
            if (!handle(backlog)) {
                consumer.pause(Set.of(partition));
                backlog.due = backoff.start(backlog.delay);
                log.warn("[rating] battle result kept in place partition={} offset={}, retrying in {}, other partitions keep going",
                        partition.partition(), offset, backlog.delay);
                Duration doubled = backlog.delay.multipliedBy(2);
                backlog.delay = doubled.compareTo(retryMax) > 0 ? retryMax : doubled;
                return;
            }
            commit(partition, offset + 1);
            backlog.records.removeFirst();
            backlog.head = null;
            backlog.delay = retryInitial;
        }
        if (backlog.records.isEmpty()) {
            backlogs.remove(partition);
            consumer.resume(Set.of(partition));
        }
    }

    /** @return true = 队首这条已有终态（入账 / 重复 / 不计分 / 旧兼容模式跳过），可以提交；false = 没入账，留在原位 */
    private boolean handle(Backlog backlog) {
        ConsumerRecord<String, byte[]> record = backlog.records.peekFirst();
        com.game.common.trace.TraceContext consumerSpan =
                com.game.common.trace.TraceContext.continueOrRoot(lastTraceparentHeader(record), 0L);
        long startNano = System.currentTimeMillis() * 1_000_000L;
        String failure = "";
        try (com.game.common.trace.TraceContext.Scope ignored = consumerSpan.attach()) {
            failure = attempt(backlog, record);
            return failure.isEmpty();
        } catch (RuntimeException | Error thrown) {
            failure = thrown.getClass().getSimpleName();
            throw thrown;
        } finally {
            com.game.common.trace.OtlpHttpSpanExporter.recordGlobal(new com.game.common.trace.OtlpHttpSpanExporter.SpanRecord(
                    consumerSpan.traceId(), consumerSpan.spanId(), consumerSpan.parentSpanId(),
                    record.topic(), com.game.common.trace.OtlpHttpSpanExporter.SpanKind.CONSUMER,
                    startNano, System.currentTimeMillis() * 1_000_000L,
                    !failure.isEmpty(), failure, java.util.Map.of("messaging.system", "kafka")));
        }
    }

    /** 同名 traceparent 取最后一个（对齐主仓 distributed-tracing.md Kafka 传播口径）。 */
    static String lastTraceparentHeader(ConsumerRecord<String, byte[]> record) {
        if (record == null || record.headers() == null) {
            return null;
        }
        String last = null;
        for (var header : record.headers().headers(com.game.common.trace.TraceContext.TRACEPARENT_HEADER)) {
            if (header != null && header.value() != null && header.value().length > 0) {
                last = new String(header.value(), java.nio.charset.StandardCharsets.UTF_8);
            }
        }
        return last;
    }

    /** 试一次入账。@return 空串 = 已有终态；否则是失败的类名 */
    private String attempt(Backlog backlog, ConsumerRecord<String, byte[]> record) {
        if (backlog.head == null) {
            BattleResultEvent event;
            try {
                if (record.value() == null) {
                    throw new InvalidProtocolBufferException("empty record value (tombstone)");
                }
                event = BattleResultEvent.parseFrom(record.value());
            } catch (InvalidProtocolBufferException e) {
                poison.error("undecodable battle result topic={} partition={} offset={} key={} bytes={} error={}", record.topic(), record.partition(),
                        record.offset(), record.key(), encoded(record.value()), e.getMessage());
                metrics.ratingUpdate(-1, RatingOutcome.DECODE_ERROR);
                return failurePolicy == FailurePolicy.LEGACY_REJECT_POISON ? "" : e.getClass().getSimpleName();
            }
            String key = record.key();
            if (key != null && !key.isEmpty() && !key.equals(Long.toUnsignedString(event.getBattleId()))) {
                // key 的契约是 battle_id；不一致只记日志，以 payload 为准
                log.error("[rating] battle result key={} does not match battle_id={} partition={} offset={}", key,
                        Long.toUnsignedString(event.getBattleId()), record.partition(), record.offset());
            }
            backlog.head = new Received(event, com.google.protobuf.ByteString.copyFrom(record.value()),
                    record.topic(), record.partition(), record.offset());
        }
        BattleResultEvent event = backlog.head.event();
        String battle = Long.toUnsignedString(event.getBattleId());
        try {
            handler.handle(backlog.head);
            return "";
        } catch (BattleCompletionStore.OriginalConflictException conflict) {
            poison.error("battle result differs from the stored original of the same battle, manual action needed topic={} partition={} offset={} battle={} bytes={} error={}",
                    record.topic(), record.partition(), record.offset(), battle, encoded(record.value()), conflict.getMessage());
            metrics.ratingUpdate(event.getMatchMode(), RatingOutcome.ORIGINAL_CONFLICT);
            return conflict.getClass().getSimpleName();
        } catch (RuntimeException e) {
            if (failurePolicy == FailurePolicy.LEGACY_REJECT_POISON && RatingSqlErrors.isDataError(e)) {
                poison.error("battle result rejected by the database, skipped topic={} partition={} offset={} battle={} bytes={} error={}", record.topic(),
                        record.partition(), record.offset(), battle, encoded(record.value()), rootMessage(e));
                // 永久丢弃要有自己的计数：入账那一步记的 error 与可恢复故障每次重试记的是同一个标签，库抖动时分不出来
                metrics.ratingUpdate(event.getMatchMode(), RatingOutcome.REJECTED);
                return "";
            }
            log.warn("[rating] failed to apply battle result battle={} partition={} offset={}: {}", battle,
                    record.partition(), record.offset(), e.toString());
            return e.getClass().getSimpleName();
        }
    }

    private void commit(TopicPartition partition, long nextOffset) {
        try {
            consumer.commitSync(Map.of(partition, new OffsetAndMetadata(nextOffset)));
        } catch (WakeupException e) {
            throw e;
        } catch (RuntimeException e) {
            // 这条已有终态；提交失败只影响重放的起点，重放按 battle_id 去重
            log.warn("[rating] 提交对局结果位点失败（重放无害） partition={} offset={}: {}", partition.partition(), nextOffset, e.toString());
        }
    }

    private static String encoded(byte[] value) {
        if (value == null) {
            return "<null>";
        }
        if (value.length > POISON_MAX_BYTES) {
            return "<" + value.length + " 字节，超过上限不记录；按位点从 Kafka 重读>";
        }
        return Base64.getEncoder().encodeToString(value);
    }

    private static String rootMessage(Throwable error) {
        Throwable sql = RatingSqlErrors.sqlCause(error);
        return sql == null ? error.toString() : sql.toString();
    }
}
