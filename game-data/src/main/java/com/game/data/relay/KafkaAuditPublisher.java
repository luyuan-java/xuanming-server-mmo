package com.game.data.relay;

import com.game.audit.AuditKeys;
import com.game.audit.AuditTopics;
import com.game.player.store.audit.AuditOutboxEntry;
import com.game.player.store.audit.AuditOutboxForwarder;
import com.game.player.store.audit.AuditOutboxRow;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.header.Header;

/**
 * game-data 的审计生产者，两处共用：把审计发件箱的行发到审计 topic；把审计消费者处理不了的记录写进死信 topic。
 * 两处都等到 broker 确认（acks=all、幂等）才算送出，没确认就报失败，由调用方留着重试；重复送达由消费端按记录号去重。
 *
 * <p>整批送不出去时关掉生产者、下次用新的：幂等生产者可能已经停在不可恢复的错误上，没发完的记录也不该占着缓冲与下一轮争。
 * 各方法互斥，免得一处关掉另一处正在用的生产者；死信极少，排队无妨。
 */
public final class KafkaAuditPublisher implements AuditOutboxForwarder.Publisher, AutoCloseable {

    /** 单条上限：快照死信 = 原件上限 + 死信头，再留出记录格式的开销。 */
    private static final int MAX_REQUEST_BYTES = AuditTopics.PLAYER_SNAPSHOT_MAX_MESSAGE_BYTES + (128 << 10);
    private static final String HEADER_PREFIX = "dlq.";

    private final Supplier<Producer<String, byte[]>> producers;
    private final String transactionLogTopic;
    private final String playerSnapshotTopic;
    private final LongSupplier clockMs;
    /** 懒建：broker 地址解析不了时构造生产者就会抛异常，不能挡住进程启动。 */
    private Producer<String, byte[]> producer;

    public KafkaAuditPublisher(Supplier<Producer<String, byte[]>> producers, String transactionLogTopic,
                               String playerSnapshotTopic, LongSupplier clockMs) {
        this.producers = Objects.requireNonNull(producers, "producers");
        this.transactionLogTopic = Objects.requireNonNull(transactionLogTopic, "transactionLogTopic");
        this.playerSnapshotTopic = Objects.requireNonNull(playerSnapshotTopic, "playerSnapshotTopic");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
    }

    /** 生产用 {@code KafkaProducer} 的配置。broker 不可达时一次发送至多等 10 秒：等着的是转发线程和消费线程，退避由它们做。 */
    public static Properties producerConfig(String bootstrapServers, String clientId) {
        Properties p = new Properties();
        p.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        p.put(ProducerConfig.CLIENT_ID_CONFIG, clientId);
        p.put(ProducerConfig.ACKS_CONFIG, "all");
        p.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true");
        p.put(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION, "5");
        p.put(ProducerConfig.LINGER_MS_CONFIG, "5");
        p.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, "5000");
        p.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, "5000");
        p.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, "10000");
        p.put(ProducerConfig.MAX_REQUEST_SIZE_CONFIG, Integer.toString(MAX_REQUEST_BYTES));
        p.put(ProducerConfig.BUFFER_MEMORY_CONFIG, Integer.toString(4 * MAX_REQUEST_BYTES));
        return p;
    }

    @Override
    public synchronized boolean[] publish(int kind, List<AuditOutboxRow> rows) throws Exception {
        String topic = switch (kind) {
            case AuditOutboxEntry.KIND_TRANSACTION -> transactionLogTopic;
            case AuditOutboxEntry.KIND_SNAPSHOT -> playerSnapshotTopic;
            default -> throw new IllegalArgumentException("unknown audit outbox kind " + kind);
        };
        try {
            List<Future<RecordMetadata>> sends = new ArrayList<>(rows.size());
            for (AuditOutboxRow row : rows) {
                Future<RecordMetadata> send = producer().send(
                        new ProducerRecord<>(topic, AuditKeys.playerKey(row.playerId()), row.payload()));
                // 拿不到元数据、缓冲占满时每条都要等满 max.block.ms 才失败，第一条就停；这一行自己太大不影响别的行
                if (send.state() == Future.State.FAILED && !(send.exceptionNow() instanceof RecordTooLargeException)) {
                    throw new IllegalStateException("audit records not accepted by the Kafka producer", send.exceptionNow());
                }
                sends.add(send);
            }
            boolean[] acked = new boolean[sends.size()];
            int count = 0;
            Throwable failure = null;
            for (int i = 0; i < acked.length; i++) {
                try {
                    sends.get(i).get();
                    acked[i] = true;
                    count++;
                } catch (ExecutionException e) {
                    if (!(e.getCause() instanceof RecordTooLargeException)) {
                        failure = e.getCause();
                    }
                }
            }
            // 有行确认了：没确认的只是它们所在的分区不行。一行都没确认：整批算没送出去
            if (count == 0 && failure != null) {
                throw new IllegalStateException("no audit record of the batch was acknowledged", failure);
            }
            return acked;
        } catch (Exception e) {
            discardProducer();
            throw e;
        }
    }

    /**
     * 把一条处理不了的记录原样写进死信 topic；消息头同 Go {@code kafkautil.DeadLetterMessage}，两版的重放工具通用。返回 = broker 已确认。
     *
     * @throws IllegalStateException 没写进去（调用方不得提交越过这一条）
     */
    public synchronized void deadLetter(String topic, String group, ConsumerRecord<String, byte[]> original, String reason) {
        long now = clockMs.getAsLong();
        ProducerRecord<String, byte[]> letter = new ProducerRecord<>(topic, null, now, original.key(), original.value());
        for (Header header : original.headers()) {
            if (!header.key().startsWith(HEADER_PREFIX)) {
                letter.headers().add(header);
            }
        }
        header(letter, "dlq.original.topic", original.topic());
        header(letter, "dlq.original.partition", Integer.toString(original.partition()));
        header(letter, "dlq.original.offset", Long.toString(original.offset()));
        if (original.timestamp() != ConsumerRecord.NO_TIMESTAMP) {
            header(letter, "dlq.original.timestamp.ms", Long.toString(original.timestamp()));
        }
        header(letter, "dlq.group", group);
        header(letter, "dlq.cause", "unprocessable");
        header(letter, "dlq.attempts", "1");
        header(letter, "dlq.reason", reason);
        header(letter, "dlq.dead.lettered.at.ms", Long.toString(now));
        try {
            producer().send(letter).get();
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            discardProducer();
            throw new IllegalStateException("record not written to dead letter topic " + topic, e);
        }
    }

    private static void header(ProducerRecord<String, byte[]> letter, String key, String value) {
        letter.headers().add(key, value.getBytes(StandardCharsets.UTF_8));
    }

    private Producer<String, byte[]> producer() {
        if (producer == null) {
            producer = producers.get();
        }
        return producer;
    }

    private void discardProducer() {
        Producer<String, byte[]> stale = producer;
        producer = null;
        if (stale != null) {
            stale.close(Duration.ZERO);
        }
    }

    @Override
    public synchronized void close() {
        discardProducer();
    }
}
