package com.game.match.rating;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.match.metrics.MatchMetrics;
import com.game.match.metrics.MetricLabels;
import com.game.match.support.MatchModes;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.game.proto.contracts.kafka.BattleResultTeam;
import com.game.proto.eBattleOutcome;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.consumer.OffsetResetStrategy;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * 对局结果消费循环（{@code MockConsumer}；match-spec §5.3、§15.2）：全球默认只在SQL确认后提交，损坏消息及数据错误不跳过；
 * 显式旧兼容模式保留原毒丸策略。重平衡收走分区时丢弃没提交的记录；key 不一致只打日志。
 *
 * <p>用例都在测试线程上直接调 {@code loop.run()}，能否返回全靠循环自己走到脚本里排的 {@code loop::stop}。循环的重试 / 暂停逻辑一旦回归
 * （例如暂停期间不再 poll，排好的 stop 永远轮不到），就不是失败而是空转到整个 fork 超时（30 分钟），CI 上看不出是哪一条。所以类上加<b>抢占式</b>超时：
 * 缺省的同线程模式只是到点中断测试线程，而空转的循环（{@code MockConsumer.poll(Duration.ZERO)}、处理器抛异常、记日志）不响应中断，照样挂着；
 * {@code SEPARATE_THREAD} 把用例体放到另一条线程上跑，到点直接判这条用例失败。
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BattleResultConsumerTest {

    private static final String TOPIC = "game-battle-result-g1";
    private static final TopicPartition TP0 = new TopicPartition(TOPIC, 0);
    private static final TopicPartition TP1 = new TopicPartition(TOPIC, 1);
    private static final TopicPartition TP2 = new TopicPartition(TOPIC, 2);

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final MatchMetrics metrics = new MatchMetrics(meters, new MetricLabels(id -> false));
    private final RecordingConsumer consumer = new RecordingConsumer();
    /** 每次退避的时长，按发生顺序。 */
    private final List<Duration> delays = new ArrayList<>();

    /** 记下每次提交的位点；关闭后仍可查询。可以让下一次提交失败。 */
    private static final class RecordingConsumer extends MockConsumer<String, byte[]> {
        final List<Map<TopicPartition, OffsetAndMetadata>> commits = new ArrayList<>();
        KafkaException failNextCommit;
        volatile org.apache.kafka.clients.consumer.ConsumerGroupMetadata metadata=new org.apache.kafka.clients.consumer.ConsumerGroupMetadata("it-group",7,"member-a",java.util.Optional.empty());
        final AtomicInteger metadataReads=new AtomicInteger();
        @Override public org.apache.kafka.clients.consumer.ConsumerGroupMetadata groupMetadata(){metadataReads.incrementAndGet();return metadata;}

        RecordingConsumer() {
            super(OffsetResetStrategy.NONE); // 同生产的 auto.offset.reset=none
        }

        @Override
        public synchronized void commitSync(Map<TopicPartition, OffsetAndMetadata> offsets) {
            if (failNextCommit != null) {
                KafkaException e = failNextCommit;
                failNextCommit = null;
                throw e;
            }
            commits.add(Map.copyOf(offsets));
            super.commitSync(offsets);
        }
    }

    private BattleResultConsumer loop(BattleResultConsumer.Handler handler) {return loop(handler,BattleResultConsumer.FailurePolicy.LEGACY_REJECT_POISON);}
    private BattleResultConsumer loop(BattleResultConsumer.Handler handler,BattleResultConsumer.FailurePolicy policy) {
        // 退避：记下时长，不真的等——下一次 poll（推进脚本）之后就到点
        return new BattleResultConsumer(consumer, TOPIC, handler, metrics, Duration.ZERO, Duration.ofMillis(1), Duration.ofMillis(4),
                delay -> {
                    delays.add(delay);
                    return () -> true;
                },policy);
    }

    private static byte[] result(long battleId) {
        return BattleResultEvent.newBuilder().setBattleId(battleId).setMatchMode(MatchModes.ONE_V_ONE)
                .setOutcome(eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN)
                .addTeams(BattleResultTeam.newBuilder().setTeamIndex(0).addPlayerIds(battleId * 10 + 1))
                .addTeams(BattleResultTeam.newBuilder().setTeamIndex(1).addPlayerIds(battleId * 10 + 2))
                .setTotalRounds(5).build().toByteArray();
    }

    private static ConsumerRecord<String, byte[]> record(int partition, long offset, String key, byte[] value) {
        return new ConsumerRecord<>(TOPIC, partition, offset, key, value);
    }

    private static ConsumerRecord<String, byte[]> record(long offset, long battleId) {
        return record(0, offset, Long.toUnsignedString(battleId), result(battleId));
    }

    /** 分到的分区都已提交过位点 0（这一次不记进 {@link RecordingConsumer#commits}）。 */
    @SafeVarargs
    private void assign(List<TopicPartition> partitions, ConsumerRecord<String, byte[]>... records) {
        consumer.schedulePollTask(() -> {
            for (TopicPartition tp : partitions) {
                consumer.commitAsync(Map.of(tp, new OffsetAndMetadata(0)), null);
                consumer.updateBeginningOffsets(Map.of(tp, 0L));
            }
            consumer.rebalance(partitions);
            for (ConsumerRecord<String, byte[]> r : records) {
                consumer.addRecord(r);
            }
        });
    }

    /** 排 n 次什么都不做的 poll（每次重试之前循环会 poll 一次，脚本要给它留出位置）。 */
    private void idlePolls(int n) {
        for (int i = 0; i < n; i++) {
            consumer.schedulePollTask(() -> { });
        }
    }

    private static Map<TopicPartition, OffsetAndMetadata> committed(TopicPartition tp, long offset) {
        return Map.of(tp, new OffsetAndMetadata(offset));
    }

    private double decodeErrors() {
        return meters.get("game.match.rating.updates").tag("mode", "unknown").tag("outcome", "decode_error").counter().count();
    }

    /** {@code outcome="rejected"}：被数据库判为数据错误而永久跳过的局数。 */
    private double rejected(String mode) {
        return meters.get("game.match.rating.updates").tag("mode", mode).tag("outcome", "rejected").counter().count();
    }

    private double pausedGauge() {
        return meters.get("game.match.rating.consumer.paused").gauge().value();
    }

    private static RuntimeException unreachable() {
        return new RatingStore.StoreException("对局结果入账失败", new SQLException("Communications link failure", "08S01"));
    }

    // ================================================================ 正常路径

    @Test void 来源处理保留收到字节位点且归档失败不推进消费位点() {
        byte[] original=result(9001);List<BattleResultConsumer.Received> received=new ArrayList<>();
        BattleResultConsumer.SourceHandler handler=source->{received.add(source);throw new IllegalStateException("来源 SQL 未提交");};
        BattleResultConsumer loop=loop(handler,BattleResultConsumer.FailurePolicy.SQL_CONFIRMED);
        assign(List.of(TP0),record(0,18,"9001",original));
        consumer.schedulePollTask(()->{
            original[0]=(byte)0xFF; // Kafka 缓冲被复用，已固定的 ByteString 不能跟着改变。
            assertThat(consumer.commits).isEmpty();
        });
        consumer.schedulePollTask(loop::stop);
        loop.run();
        assertThat(received).hasSize(2);
        assertThat(received.get(0)).isSameAs(received.get(1));
        assertThat(received.get(0).original().toByteArray()).isEqualTo(result(9001));
        assertThat(received.get(0).topic()).isEqualTo(TOPIC);assertThat(received.get(0).partition()).isZero();
        assertThat(received.get(0).offset()).isEqualTo(18);assertThat(consumer.commits).isEmpty();
    }

    @Test
    void 逐条入账_每条成功后立即提交它的下一个位点() {
        List<Long> handled = new ArrayList<>();
        List<Integer> commitsSeenByHandler = new ArrayList<>();
        BattleResultConsumer loop = loop(event -> {
            commitsSeenByHandler.add(consumer.commits.size());
            handled.add(event.getBattleId());
        });
        assign(List.of(TP0), record(0, 9001), record(1, 9002), record(2, 9003));
        consumer.schedulePollTask(loop::stop);

        loop.run();

        assertThat(handled).containsExactly(9001L, 9002L, 9003L);
        assertThat(commitsSeenByHandler).as("处理第 n 条时，前 n−1 条已各自提交").containsExactly(0, 1, 2);
        assertThat(consumer.commits).containsExactly(committed(TP0, 1), committed(TP0, 2), committed(TP0, 3));
        assertThat(delays).isEmpty();
        assertThat(pausedGauge()).isZero();
        assertThat(consumer.closed()).isTrue();
    }

    @Test
    void 事件原样交给入账_字段不丢() {
        List<BattleResultEvent> handled = new ArrayList<>();
        BattleResultConsumer loop = loop(handled::add);
        long battleId = Long.MIN_VALUE + 77;
        assign(List.of(TP0), record(0, 0, Long.toUnsignedString(battleId), result(battleId)));
        consumer.schedulePollTask(loop::stop);

        loop.run();

        assertThat(handled).hasSize(1);
        assertThat(handled.get(0).getBattleId()).isEqualTo(battleId);
        assertThat(handled.get(0).getMatchMode()).isEqualTo(MatchModes.ONE_V_ONE);
        assertThat(handled.get(0).getOutcome()).isEqualTo(eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN);
        assertThat(handled.get(0).getTotalRounds()).isEqualTo(5);
        assertThat(handled.get(0).getTeamsCount()).isEqualTo(2);
    }

    // ================================================================ 坏消息与 key

    @Test
    void 解不出的消息与空消息体_跳过并提交_不交给入账_其余照常() {
        List<Long> handled = new ArrayList<>();
        BattleResultConsumer loop = loop(event -> handled.add(event.getBattleId()));
        assign(List.of(TP0), record(0, 9001), record(0, 1, "9002", new byte[] {(byte) 0xFF, (byte) 0xFF, 0x01}),
                record(0, 2, "9003", null), record(3, 9004));
        consumer.schedulePollTask(loop::stop);

        loop.run();

        assertThat(handled).containsExactly(9001L, 9004L);
        assertThat(consumer.commits).as("坏消息的位点照常推进").containsExactly(committed(TP0, 1), committed(TP0, 2), committed(TP0, 3), committed(TP0, 4));
        assertThat(decodeErrors()).isEqualTo(2);
        assertThat(delays).as("坏消息不触发重试").isEmpty();
    }

    @Test
    void 长度为零的消息体是合法的空事件_照常交给入账去判不计分() {
        List<BattleResultEvent> handled = new ArrayList<>();
        BattleResultConsumer loop = loop(handled::add);
        assign(List.of(TP0), record(0, 0, "", new byte[0]));
        consumer.schedulePollTask(loop::stop);

        loop.run();

        assertThat(handled).containsExactly(BattleResultEvent.getDefaultInstance());
        assertThat(decodeErrors()).isZero();
        assertThat(consumer.commits).containsExactly(committed(TP0, 1));
    }

    @Test
    void key与battle_id不一致_只打日志_以消息体为准照常入账并提交() {
        List<Long> handled = new ArrayList<>();
        BattleResultConsumer loop = loop(event -> handled.add(event.getBattleId()));
        assign(List.of(TP0), record(0, 0, "12345", result(9001)), record(0, 1, null, result(9002)), record(0, 2, "", result(9003)));
        consumer.schedulePollTask(loop::stop);

        loop.run();

        assertThat(handled).containsExactly(9001L, 9002L, 9003L);
        assertThat(consumer.commits).hasSize(3);
        assertThat(decodeErrors()).isZero();
    }

    // ================================================================ 可恢复故障

    @Test
    void 可恢复的库故障_暂停不提交_退避重试原记录_成功后才提交并恢复_后面的记录不越过它() {
        AtomicInteger attempts = new AtomicInteger();
        List<Long> handled = new ArrayList<>();
        List<Boolean> pausedDuringRetry = new ArrayList<>();
        List<Double> gaugeDuringRetry = new ArrayList<>();
        List<Integer> commitsDuringRetry = new ArrayList<>();
        BattleResultConsumer loop = loop(event -> {
            handled.add(event.getBattleId());
            if (event.getBattleId() == 9001 && attempts.incrementAndGet() < 3) {
                throw unreachable();
            }
        });
        assign(List.of(TP0), record(0, 9001), record(1, 9002));
        for (int i = 0; i < 2; i++) {
            consumer.schedulePollTask(() -> {
                pausedDuringRetry.add(consumer.paused().contains(TP0));
                gaugeDuringRetry.add(pausedGauge());
                commitsDuringRetry.add(consumer.commits.size());
            });
        }
        consumer.schedulePollTask(loop::stop);

        loop.run();

        assertThat(handled).as("重试的是原记录；9002 排在它后面").containsExactly(9001L, 9001L, 9001L, 9002L);
        assertThat(pausedDuringRetry).containsExactly(true, true);
        assertThat(gaugeDuringRetry).containsExactly(1.0, 1.0);
        assertThat(commitsDuringRetry).as("重试期间不提交").containsExactly(0, 0);
        assertThat(delays).as("退避 1 ms 起、每次翻倍").containsExactly(Duration.ofMillis(1), Duration.ofMillis(2));
        assertThat(consumer.commits).containsExactly(committed(TP0, 1), committed(TP0, 2));
        assertThat(consumer.paused()).isEmpty();
        assertThat(pausedGauge()).isZero();
    }

    @Test
    void 退避翻倍到上限为止() {
        AtomicInteger attempts = new AtomicInteger();
        BattleResultConsumer loop = loop(event -> {
            if (attempts.incrementAndGet() <= 5) {
                throw new IllegalStateException("不是 SQL 错误的故障也按可恢复处理");
            }
        });
        assign(List.of(TP0), record(0, 9001));
        idlePolls(5);
        consumer.schedulePollTask(loop::stop);

        loop.run();

        assertThat(attempts.get()).isEqualTo(6);
        assertThat(delays).containsExactly(Duration.ofMillis(1), Duration.ofMillis(2), Duration.ofMillis(4), Duration.ofMillis(4), Duration.ofMillis(4));
        assertThat(consumer.commits).containsExactly(committed(TP0, 1));
    }

    @Test
    void 每条记录的退避从头算起() {
        AtomicInteger first = new AtomicInteger();
        AtomicInteger second = new AtomicInteger();
        BattleResultConsumer loop = loop(event -> {
            AtomicInteger attempts = event.getBattleId() == 9001 ? first : second;
            if (attempts.incrementAndGet() <= 2) {
                throw unreachable();
            }
        });
        assign(List.of(TP0), record(0, 9001), record(1, 9002));
        idlePolls(4);
        consumer.schedulePollTask(loop::stop);

        loop.run();

        assertThat(delays).containsExactly(Duration.ofMillis(1), Duration.ofMillis(2), Duration.ofMillis(1), Duration.ofMillis(2));
        assertThat(consumer.commits).containsExactly(committed(TP0, 1), committed(TP0, 2));
    }

    @Test
    void 全球SQL数据错误也保留原消息_确认入账前不推进位点(){
        AtomicInteger attempts=new AtomicInteger();List<Long> handled=new ArrayList<>();
        BattleResultConsumer loop=loop(event->{handled.add(event.getBattleId());if(event.getBattleId()==9001&&attempts.incrementAndGet()<3)
            throw new RatingStore.StoreException("SQL未确认",new SQLException("schema/outbox拒绝","22003",1264));},BattleResultConsumer.FailurePolicy.SQL_CONFIRMED);
        assign(List.of(TP0),record(0,9001),record(1,9002));
        for(int i=0;i<2;i++)consumer.schedulePollTask(()->assertThat(consumer.commits).isEmpty());
        consumer.schedulePollTask(loop::stop);loop.run();
        assertThat(handled).containsExactly(9001L,9001L,9001L,9002L);assertThat(consumer.commits).containsExactly(committed(TP0,1),committed(TP0,2));
        assertThat(rejected("MATCH_MODE_1V1")).isZero();
    }
    @Test
    void 一个分区的坏消息只停它自己_别的分区照常入账提交_处置之后从原位点继续() {
        AtomicInteger conflicts = new AtomicInteger();
        List<Long> handled = new ArrayList<>();
        List<Set<TopicPartition>> paused = new ArrayList<>();
        BattleResultConsumer loop = loop(event -> {
            if (event.getBattleId() == 9101 && conflicts.incrementAndGet() < 3) {
                throw new BattleCompletionStore.OriginalConflictException("同局原字节不同");
            }
            handled.add(event.getBattleId());
        }, BattleResultConsumer.FailurePolicy.SQL_CONFIRMED);
        assign(List.of(TP0, TP1, TP2), record(0, 0, "9001", new byte[] {(byte) 0xFF}), record(1, 9002),
                record(1, 0, "9101", result(9101)), record(1, 1, "9102", result(9102)), record(2, 0, "9201", result(9201)));
        // 0 区一直解不出、1 区还在冲突：2 区后来的记录照常消费
        consumer.schedulePollTask(() -> {
            paused.add(Set.copyOf(consumer.paused()));
            assertThat(pausedGauge()).isEqualTo(1);
            consumer.addRecord(record(2, 1, "9202", result(9202)));
        });
        idlePolls(1);
        consumer.schedulePollTask(() -> paused.add(Set.copyOf(consumer.paused())));
        consumer.schedulePollTask(loop::stop);

        loop.run();

        assertThat(paused).containsExactly(Set.of(TP0, TP1), Set.of(TP0));
        assertThat(handled).as("9002 排在坏消息后面，不越过它").containsExactly(9201L, 9202L, 9101L, 9102L);
        assertThat(consumer.commits).as("0 区的位点一步都没动").containsExactly(committed(TP2, 1), committed(TP2, 2), committed(TP1, 1), committed(TP1, 2));
        assertThat(decodeErrors()).as("每次重试都计，告警不会自己消失").isEqualTo(4);
        assertThat(meters.get("game.match.rating.updates").tag("mode", "MATCH_MODE_1V1").tag("outcome", "original_conflict").counter().count()).isEqualTo(2);
    }

    @Test
    void 没到点不重试_期间照常poll() {
        AtomicInteger attempts = new AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean due = new java.util.concurrent.atomic.AtomicBoolean();
        BattleResultConsumer loop = new BattleResultConsumer(consumer, TOPIC, event -> {
            if (attempts.incrementAndGet() == 1) {
                throw unreachable();
            }
        }, metrics, Duration.ZERO, Duration.ofMillis(1), Duration.ofMillis(4), delay -> due::get, BattleResultConsumer.FailurePolicy.SQL_CONFIRMED);
        assign(List.of(TP0), record(0, 9001));
        idlePolls(3);
        consumer.schedulePollTask(() -> {
            assertThat(attempts.get()).isEqualTo(1);
            due.set(true);
        });
        consumer.schedulePollTask(loop::stop);

        loop.run();

        assertThat(attempts.get()).isEqualTo(2);
        assertThat(consumer.commits).containsExactly(committed(TP0, 1));
    }

    @Test
    void 数据错误_写毒丸后跳过并提交_不重试_其余照常() {
        List<Long> handled = new ArrayList<>();
        BattleResultConsumer loop = loop(event -> {
            handled.add(event.getBattleId());
            if (event.getBattleId() == 9002) {
                throw new RatingStore.StoreException("对局结果入账失败", new SQLException("Out of range value for column 'games'", "22003", 1264));
            }
        });
        assign(List.of(TP0), record(0, 9001), record(1, 9002), record(2, 9003));
        consumer.schedulePollTask(loop::stop);

        loop.run();

        assertThat(handled).as("9002 只试一次").containsExactly(9001L, 9002L, 9003L);
        assertThat(delays).isEmpty();
        assertThat(consumer.commits).containsExactly(committed(TP0, 1), committed(TP0, 2), committed(TP0, 3));
        assertThat(pausedGauge()).isZero();
        assertThat(rejected("MATCH_MODE_1V1")).as("被永久丢弃的这一局有自己的计数（告警用），模式取事件里的").isEqualTo(1);
        assertThat(rejected("MATCH_MODE_5V5")).isZero();
        assertThat(decodeErrors()).isZero();
    }

    @Test
    void 可恢复故障重试多少次都不计rejected_解不出的消息也不计() {
        AtomicInteger attempts = new AtomicInteger();
        BattleResultConsumer loop = loop(event -> {
            if (attempts.incrementAndGet() <= 3) {
                throw unreachable();
            }
        });
        assign(List.of(TP0), record(0, 9001), record(0, 1, "bad", new byte[] {(byte) 0xFF}));
        idlePolls(3);
        consumer.schedulePollTask(loop::stop);

        loop.run();

        assertThat(attempts.get()).as("9001 失败三次后入账").isEqualTo(4);
        assertThat(consumer.commits).containsExactly(committed(TP0, 1), committed(TP0, 2));
        assertThat(decodeErrors()).isEqualTo(1);
        assertThat(rejected("MATCH_MODE_1V1")).as("库抖动不是丢数据；解不出的另有 decode_error").isZero();
    }

    // ================================================================ 重平衡与停止

    @Test
    void 重试期间分区被收走_放弃这条与同分区的后续记录_都不提交() {
        // 只有第一次失败：若分区被收走后还继续重试，第二次就会成功并提交，测试会失败
        AtomicInteger attempts = new AtomicInteger();
        List<Long> handled = new ArrayList<>();
        BattleResultConsumer loop = loop(event -> {
            handled.add(event.getBattleId());
            if (attempts.incrementAndGet() == 1) {
                throw unreachable();
            }
        });
        assign(List.of(TP0), record(0, 9001), record(1, 9002));
        consumer.schedulePollTask(() -> consumer.rebalance(List.of()));
        consumer.schedulePollTask(loop::stop);

        loop.run();

        assertThat(handled).as("分区被收走后不再重试，也不处理本批里它剩下的记录").containsExactly(9001L);
        assertThat(consumer.commits).isEmpty();
        assertThat(pausedGauge()).isZero();
    }

    @Test
    void 重试期间别的分区被收走_自己这条继续重试直到成功() {
        AtomicInteger attempts = new AtomicInteger();
        List<Long> handled = new ArrayList<>();
        BattleResultConsumer loop = loop(event -> {
            handled.add(event.getBattleId());
            if (attempts.incrementAndGet() == 1) {
                throw unreachable();
            }
        });
        assign(List.of(TP0, TP1), record(0, 9001));
        // 第一次暂停中的 poll：TP1 被收走，TP0 还在
        consumer.schedulePollTask(() -> consumer.rebalance(List.of(TP0)));
        consumer.schedulePollTask(loop::stop);

        loop.run();

        assertThat(handled).containsExactly(9001L, 9001L);
        assertThat(consumer.commits).containsExactly(committed(TP0, 1));
        // 只恢复仍归自己的分区；被收走的 TP1 不去碰它（真的 KafkaConsumer 对未分配的分区 resume 会抛异常）
        assertThat(consumer.paused()).doesNotContain(TP0);
        assertThat(consumer.assignment()).containsExactly(TP0);
    }

    @Test
    void 重试期间分区被收走又分回来_放弃手上这条_从已提交位点重新拿到() {
        AtomicInteger attempts = new AtomicInteger();
        List<Long> handled = new ArrayList<>();
        List<Boolean> reassignedPaused = new ArrayList<>();
        BattleResultConsumer loop = loop(event -> {
            handled.add(event.getBattleId());
            if (attempts.incrementAndGet() == 1) {
                throw unreachable();
            }
        });
        assign(List.of(TP0), record(0, 9001));
        // 暂停中的 poll：先收走再分回来（整组重平衡）；位点没提交，broker 会从 0 重新投递这条
        consumer.schedulePollTask(() -> {
            consumer.rebalance(List.of());
            consumer.rebalance(List.of(TP0));
            reassignedPaused.add(consumer.paused().contains(TP0));
            consumer.updateBeginningOffsets(Map.of(TP0, 0L));
            consumer.addRecord(record(0, 9001));
        });
        consumer.schedulePollTask(loop::stop);

        loop.run();

        assertThat(reassignedPaused).as("手上没有它的记录了，分回来就能消费").containsExactly(false);
        assertThat(handled).as("手上那条被放弃（没有在旧的归属下重试），重新投递后入账").containsExactly(9001L, 9001L);
        assertThat(delays).hasSize(1);
        assertThat(consumer.commits).containsExactly(committed(TP0, 1));
        assertThat(consumer.paused()).isEmpty();
    }

    @Test
    void 停止时还在重试_不提交_留给下次重放() {
        BattleResultConsumer loop = loop(event -> {
            throw unreachable();
        });
        assign(List.of(TP0), record(0, 9001), record(1, 9002));
        consumer.schedulePollTask(loop::stop);

        loop.run();

        assertThat(consumer.commits).isEmpty();
        assertThat(delays).hasSize(1);
        assertThat(pausedGauge()).as("退出时暂停标志归零").isZero();
        assertThat(consumer.closed()).isTrue();
    }

    @Test
    void 两个分区的记录各自按位点提交() {
        List<Long> handled = new ArrayList<>();
        BattleResultConsumer loop = loop(event -> handled.add(event.getBattleId()));
        assign(List.of(TP0, TP1), record(0, 9001), record(1, 9002), record(1, 0, "9101", result(9101)));
        consumer.schedulePollTask(loop::stop);

        loop.run();

        assertThat(handled).containsExactlyInAnyOrder(9001L, 9002L, 9101L);
        assertThat(handled.indexOf(9001L)).as("同一分区内保序").isLessThan(handled.indexOf(9002L));
        assertThat(consumer.commits).containsExactlyInAnyOrder(committed(TP0, 1), committed(TP0, 2), committed(TP1, 1));
    }

    @Test
    void 提交位点失败_只记日志_后面的记录照常处理与提交() {
        List<Long> handled = new ArrayList<>();
        BattleResultConsumer loop = loop(event -> handled.add(event.getBattleId()));
        consumer.failNextCommit = new KafkaException("协调者暂时不可用");
        assign(List.of(TP0), record(0, 9001), record(1, 9002));
        consumer.schedulePollTask(loop::stop);

        loop.run();

        assertThat(handled).containsExactly(9001L, 9002L);
        assertThat(consumer.commits).as("第一条的提交失败了；第二条的提交覆盖它").containsExactly(committed(TP0, 2));
    }

    @Test
    void 从没提交过的分区从日志起点读_先把起点提交下去() {
        List<Long> handled = new ArrayList<>();
        BattleResultConsumer loop = loop(event -> handled.add(event.getBattleId()));
        consumer.schedulePollTask(() -> {
            consumer.updateBeginningOffsets(Map.of(TP0, 40L));
            consumer.rebalance(List.of(TP0));
            consumer.addRecord(record(40, 9001));
        });
        consumer.schedulePollTask(loop::stop);

        loop.run();

        assertThat(handled).containsExactly(9001L);
        assertThat(consumer.commits).containsExactly(committed(TP0, 40), committed(TP0, 41));
    }

    @Test
    void 提交过的位点已不在日志里_只停那个分区等人_不自己跳过_别的分区照常() {
        List<Long> handled = new ArrayList<>();
        List<Double> paused = new ArrayList<>();
        BattleResultConsumer loop = loop(event -> handled.add(event.getBattleId()));
        consumer.schedulePollTask(() -> {
            consumer.commitAsync(Map.of(TP0, new OffsetAndMetadata(5), TP1, new OffsetAndMetadata(0)), null);
            consumer.updateBeginningOffsets(Map.of(TP0, 8L, TP1, 0L));
            consumer.rebalance(List.of(TP0, TP1));
            consumer.addRecord(record(8, 9001));
        });
        consumer.schedulePollTask(() -> {
            paused.add(pausedGauge());
            consumer.addRecord(record(1, 0, "9101", result(9101)));
        });
        consumer.schedulePollTask(loop::stop);

        loop.run();

        assertThat(paused).as("停着的分区要看得见").containsExactly(1.0);
        assertThat(handled).containsExactly(9101L);
        assertThat(consumer.commits).as("停着的分区一个位点都不提交").containsExactly(committed(TP1, 1));
        assertThat(consumer.paused()).containsExactly(TP0);
    }

    @Test
    void 没有记录时空转_停止后关闭消费者() {
        AtomicInteger calls = new AtomicInteger();
        BattleResultConsumer loop = loop(event -> calls.incrementAndGet());
        assign(List.of(TP0));
        consumer.schedulePollTask(() -> { });
        consumer.schedulePollTask(loop::stop);

        loop.run();

        assertThat(calls.get()).isZero();
        assertThat(consumer.commits).isEmpty();
        assertThat(consumer.closed()).isTrue();
    }
    private static com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerGroupReadiness readinessSeed(){
        var seed=com.game.player.store.state.SqlWriterMaintenanceReceipt.ConsumerGroupReadiness.newBuilder();
        for(int partition=0;partition<2;partition++)seed.addExpectedPartitions(com.game.player.store.state.SqlWriterMaintenanceReceipt.KafkaPartitionClosure.newBuilder().setGroup("it-group").setTopicName(TOPIC).setPartition(partition).setProtectedCommittedFloor(0).setInitialEarliest(0));
        return seed.build();
    }
    @Test void maintenanceFrontierRequiresActualAssignmentAndPollAndClearsOnStop()throws Exception{
        var loop=loop(event->{});assertThat(loop.maintenanceFrontier()).isEmpty();consumer.schedulePollTask(()->consumer.commitSync(Map.of(TP0,new OffsetAndMetadata(0))));assign(List.of(TP0));consumer.updateEndOffsets(Map.of(TP0,0L));
        var executor=java.util.concurrent.Executors.newSingleThreadExecutor();var task=executor.submit(loop);
        try{
            var ready=loop.maintenanceReadiness(readinessSeed());assertThat(ready.getGroupsCount()).isEqualTo(1);assertThat(ready.getGroups(0).getGenerationId()).isEqualTo(7);assertThat(ready.getGroups(0).getMemberId()).isEqualTo("member-a");
            assertThat(ready.getGroups(0).getExpectedPartitionsCount()).isEqualTo(2);assertThat(ready.getGroups(0).getAssignedPartitionsCount()).isEqualTo(1);assertThat(consumer.metadataReads.get()).isGreaterThanOrEqualTo(2);
            assertThat(loop.maintenanceFrontier()).hasSize(32);var opened=new AtomicInteger();var ownerThread=new java.util.concurrent.atomic.AtomicReference<Thread>();loop.withMaintenanceReady(readinessSeed(),ready,()->{ownerThread.set(Thread.currentThread());opened.incrementAndGet();});assertThat(opened.get()).isEqualTo(1);assertThat(ownerThread.get()).isNotEqualTo(Thread.currentThread());loop.stop();assertThat(loop.maintenanceFrontier()).isEmpty();task.get(3,TimeUnit.SECONDS);
        }finally{loop.stop();executor.shutdownNow();assertThat(executor.awaitTermination(3,TimeUnit.SECONDS)).isTrue();}
        assertThat(loop.maintenanceFrontier()).isEmpty();
    }
    @Test void maintenanceReadinessRejectsUncommittedTailWithoutFakingCatchup()throws Exception{
        var loop=loop(event->{});consumer.schedulePollTask(()->consumer.commitSync(Map.of(TP0,new OffsetAndMetadata(0))));assign(List.of(TP0));consumer.updateEndOffsets(Map.of(TP0,1L));
        var executor=java.util.concurrent.Executors.newSingleThreadExecutor();var task=executor.submit(loop);
        try{org.assertj.core.api.Assertions.assertThatThrownBy(()->loop.maintenanceReadiness(readinessSeed())).isInstanceOf(IllegalStateException.class);assertThat(loop.maintenanceFrontier()).isEmpty();}
        finally{loop.stop();task.get(3,TimeUnit.SECONDS);executor.shutdownNow();assertThat(executor.awaitTermination(3,TimeUnit.SECONDS)).isTrue();}
    }
    @Test void maintenanceReadinessChangesAfterActualGenerationAndMemberChange()throws Exception{
        var loop=loop(event->{});consumer.schedulePollTask(()->consumer.commitSync(Map.of(TP0,new OffsetAndMetadata(0))));assign(List.of(TP0));consumer.updateEndOffsets(Map.of(TP0,0L));
        var executor=java.util.concurrent.Executors.newSingleThreadExecutor();var task=executor.submit(loop);
        try{var first=loop.maintenanceReadiness(readinessSeed());consumer.metadata=new org.apache.kafka.clients.consumer.ConsumerGroupMetadata("it-group",8,"member-b",java.util.Optional.empty());var opened=new AtomicInteger();org.assertj.core.api.Assertions.assertThatThrownBy(()->loop.withMaintenanceReady(readinessSeed(),first,opened::incrementAndGet)).isInstanceOf(IllegalStateException.class);assertThat(opened.get()).isZero();var changed=loop.maintenanceReadiness(readinessSeed());assertThat(changed).isNotEqualTo(first);assertThat(changed.getGroups(0).getGenerationId()).isEqualTo(8);assertThat(changed.getGroups(0).getMemberId()).isEqualTo("member-b");}
        finally{loop.stop();task.get(3,TimeUnit.SECONDS);executor.shutdownNow();assertThat(executor.awaitTermination(3,TimeUnit.SECONDS)).isTrue();}
    }
    @Test void maintenanceFrontierIsAbsentUntilGroupAssignment(){
        var loop=loop(event->{});consumer.schedulePollTask(()->{assertThat(loop.maintenanceFrontier()).isEmpty();loop.stop();});loop.run();assertThat(loop.maintenanceFrontier()).isEmpty();
    }

    @Test
    void 人工恢复后按原位点重放_同一局只入账一次() {
        RecordingConsumer c3 = new RecordingConsumer();
        java.util.Set<Long> applied = new java.util.HashSet<>();
        AtomicInteger creditCount = new AtomicInteger();
        BattleResultConsumer replayLoop = new BattleResultConsumer(
                c3, TOPIC,
                (BattleResultConsumer.SourceHandler) received -> {
                    if (applied.add(received.event().getBattleId())) {
                        creditCount.incrementAndGet();
                    }
                },
                metrics, Duration.ZERO, Duration.ofMillis(1), Duration.ofMillis(4),
                delay -> () -> true,
                BattleResultConsumer.FailurePolicy.SQL_CONFIRMED);
        c3.schedulePollTask(() -> {
            c3.commitAsync(Map.of(TP0, new OffsetAndMetadata(0)), null);
            c3.updateBeginningOffsets(Map.of(TP0, 0L));
            c3.rebalance(List.of(TP0));
            c3.addRecord(record(0L, 9001L));
            c3.addRecord(record(1L, 9001L));
        });
        c3.schedulePollTask(replayLoop::stop);
        replayLoop.run();
        assertThat(creditCount.get()).isEqualTo(1);
        assertThat(c3.commits).containsExactly(committed(TP0, 1L), committed(TP0, 2L));
    }
}
