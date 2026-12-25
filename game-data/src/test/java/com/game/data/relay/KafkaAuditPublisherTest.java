package com.game.data.relay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.player.store.audit.AuditOutboxEntry;
import com.game.player.store.audit.AuditOutboxRow;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.Callback;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.record.TimestampType;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;

class KafkaAuditPublisherTest {

    private static final long NOW = 1_800_000_000_000L;

    /** 按记录决定结局的生产者；函数返回 null = 正常确认。 */
    private static final class ScriptedProducer extends MockProducer<String, byte[]> {
        private final Function<ProducerRecord<String, byte[]>, Future<RecordMetadata>> outcome;

        ScriptedProducer(Function<ProducerRecord<String, byte[]>, Future<RecordMetadata>> outcome) {
            super(true, new StringSerializer(), new ByteArraySerializer());
            this.outcome = outcome;
        }

        @Override
        public synchronized Future<RecordMetadata> send(ProducerRecord<String, byte[]> record, Callback callback) {
            Future<RecordMetadata> scripted = outcome.apply(record);
            return scripted != null ? scripted : super.send(record, callback);
        }
    }

    private final List<ScriptedProducer> created = new ArrayList<>();

    private KafkaAuditPublisher publisher(Function<ProducerRecord<String, byte[]>, Future<RecordMetadata>> outcome) {
        return new KafkaAuditPublisher(() -> {
            ScriptedProducer producer = new ScriptedProducer(outcome);
            created.add(producer);
            return producer;
        }, "game-transaction-log-g1", "game-player-snapshot-g1", () -> NOW);
    }

    private static AuditOutboxRow row(long playerId, int size) {
        return new AuditOutboxRow(1, playerId, 100 + playerId, new byte[size]);
    }

    /** 过一会儿才失败（所在分区没有主副本，等满投递时限）。 */
    private static Future<RecordMetadata> failsLater() {
        CompletableFuture<RecordMetadata> future = new CompletableFuture<>();
        CompletableFuture.delayedExecutor(50, TimeUnit.MILLISECONDS)
                .execute(() -> future.completeExceptionally(new TimeoutException("expired")));
        return future;
    }

    @Test
    void 按种类选topic_键是无符号玩家号() throws Exception {
        KafkaAuditPublisher publisher = publisher(record -> null);

        assertThat(publisher.publish(AuditOutboxEntry.KIND_TRANSACTION, List.of(row(-1, 2)))).containsExactly(true);
        assertThat(publisher.publish(AuditOutboxEntry.KIND_SNAPSHOT, List.of(row(7, 3)))).containsExactly(true);

        assertThat(created).as("生产者只建一次").hasSize(1);
        assertThat(created.getFirst().history()).extracting(ProducerRecord::topic)
                .containsExactly("game-transaction-log-g1", "game-player-snapshot-g1");
        assertThat(created.getFirst().history()).extracting(ProducerRecord::key).containsExactly("18446744073709551615", "7");
    }

    @Test
    void 单行太大或所在分区不行_只算这一行没送出去() throws Exception {
        KafkaAuditPublisher publisher = publisher(record -> switch (record.value().length) {
            case 9 -> CompletableFuture.failedFuture(new RecordTooLargeException("too large"));
            case 8 -> failsLater();
            default -> null;
        });

        assertThat(publisher.publish(AuditOutboxEntry.KIND_TRANSACTION, List.of(row(1, 9), row(2, 1), row(3, 8), row(4, 1))))
                .containsExactly(false, true, false, true);
        assertThat(created.getFirst().closed()).isFalse();
        assertThat(publisher.publish(AuditOutboxEntry.KIND_SNAPSHOT, List.of(row(1, 9)))).as("只有它自己太大：不算 Kafka 故障")
                .containsExactly(false);
    }

    @Test
    void 生产者当场不收就停在第一条_一行都没确认也算整批失败_生产者换新的() {
        List<Integer> asked = new ArrayList<>();
        KafkaAuditPublisher refusing = publisher(record -> {
            asked.add(record.value().length);
            return CompletableFuture.failedFuture(new TimeoutException("no metadata"));
        });

        assertThatThrownBy(() -> refusing.publish(AuditOutboxEntry.KIND_TRANSACTION, List.of(row(1, 1), row(2, 2))))
                .hasRootCauseInstanceOf(TimeoutException.class);
        assertThat(asked).as("每条都要等满 max.block.ms，不能逐条试").containsExactly(1);
        assertThat(created.getFirst().closed()).isTrue();

        created.clear();
        KafkaAuditPublisher silent = publisher(record -> failsLater());
        assertThatThrownBy(() -> silent.publish(AuditOutboxEntry.KIND_TRANSACTION, List.of(row(1, 1), row(2, 2))))
                .hasRootCauseInstanceOf(TimeoutException.class);
        assertThatThrownBy(() -> silent.publish(AuditOutboxEntry.KIND_TRANSACTION, List.of(row(1, 1))))
                .hasRootCauseInstanceOf(TimeoutException.class);
        assertThat(created).as("失败后下一次用新的生产者").hasSize(2).allMatch(ScriptedProducer::closed);
    }

    @Test
    void 死信原样保留键值与原消息头_附加头与Go重放工具一致() {
        KafkaAuditPublisher publisher = publisher(record -> null);
        RecordHeaders headers = new RecordHeaders();
        headers.add("trace", new byte[] {1});
        headers.add("dlq.group", "旧的".getBytes(StandardCharsets.UTF_8));
        byte[] value = {5, 6};

        publisher.deadLetter("game-data-transaction-log-dlq", "game-data-transaction-log", new ConsumerRecord<>("game-transaction-log-g1", 3, 42L,
                1_700_000_000_000L, TimestampType.CREATE_TIME, 4, 2, "1001", value, headers, Optional.empty()), "INVALID");
        publisher.deadLetter("game-data-transaction-log-dlq", "game-data-transaction-log",
                new ConsumerRecord<>("game-transaction-log-g1", 0, 0L, "1001", value), "INVALID");

        ProducerRecord<String, byte[]> letter = created.getFirst().history().getFirst();
        assertThat(letter.topic()).isEqualTo("game-data-transaction-log-dlq");
        assertThat(letter.key()).isEqualTo("1001");
        assertThat(letter.value()).isEqualTo(value);
        assertThat(letter.timestamp()).as("死信的保留期从写入时刻算").isEqualTo(NOW);
        assertThat(letter.headers().toArray()).extracting(Header::key).containsExactly("trace", "dlq.original.topic",
                "dlq.original.partition", "dlq.original.offset", "dlq.original.timestamp.ms", "dlq.group", "dlq.cause", "dlq.attempts",
                "dlq.reason", "dlq.dead.lettered.at.ms");
        assertThat(letter.headers().toArray()).extracting(h -> new String(h.value(), StandardCharsets.UTF_8)).endsWith(
                "game-transaction-log-g1", "3", "42", "1700000000000", "game-data-transaction-log", "unprocessable", "1", "INVALID",
                Long.toString(NOW));
        assertThat(created.getFirst().history().get(1).headers().lastHeader("dlq.original.timestamp.ms")).as("原件没有时间戳").isNull();
    }

    @Test
    void 死信写不进就抛异常() {
        KafkaAuditPublisher publisher = publisher(record -> CompletableFuture.failedFuture(new TimeoutException("down")));

        assertThatThrownBy(() -> publisher.deadLetter("x-dlq", "x", new ConsumerRecord<>("t", 0, 0L, "k", new byte[1]), "INVALID"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("x-dlq");
    }

    @Test
    void 生产配置能构造出真的生产者() {
        // 构造时不连 broker；校验 delivery.timeout.ms ≥ linger.ms + request.timeout.ms 与幂等的前提
        new KafkaProducer<>(KafkaAuditPublisher.producerConfig("127.0.0.1:1", "game-data-audit-relay"),
                new StringSerializer(), new ByteArraySerializer()).close(java.time.Duration.ZERO);
    }
}
