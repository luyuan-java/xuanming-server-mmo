package com.game.data.recall;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.game.audit.lag.GroupOffsetReader;
import com.game.audit.lag.GroupOffsetSnapshot;
import com.game.audit.lag.GroupOffsetSnapshot.Partition;
import com.game.audit.lag.GroupOffsetSnapshot.Target;
import com.game.audit.lag.ProbeBudget;
import com.game.audit.lag.ProbeFailure;
import com.game.data.recall.IngestCompleteness.Verdict;
import com.game.player.store.PlayerMapper;
import com.game.player.store.audit.AuditOutboxEntry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

/** 落库完整性闸：窗口没沉降、发件箱还有旧行、消费组没追上、读不到，都不算完整。 */
class IngestCompletenessTest {

    private static final long NOW = 1_800_000_000_000L;
    private static final Duration SLACK = Duration.ofMinutes(6);
    private static final long UNTIL = NOW - Duration.ofHours(1).toMillis();
    private static final Target TARGET = new Target("transaction_log", "transaction-log", 1, "group", 2);

    private final PlayerMapper outbox = mock(PlayerMapper.class);
    private final Queue<GroupOffsetSnapshot> samples = new ArrayDeque<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    IngestCompletenessTest() {
        when(outbox.selectOldestAuditOutboxMs(anyInt(), anyInt())).thenReturn(null);
    }

    private Verdict check(long untilMs, Duration timeout) {
        return gate(timeout).check(untilMs);
    }

    private IngestCompleteness gate(Duration timeout) {
        GroupOffsetReader reader = new GroupOffsetReader() {
            @Override
            public GroupOffsetSnapshot read(Target target, ProbeBudget budget) {
                GroupOffsetSnapshot next = samples.poll();
                if (next == null) {
                    throw new ProbeFailure(ProbeFailure.Reason.BROKER);
                }
                return next;
            }

            @Override
            public void close() {
                closed.set(true);
            }
        };
        return new IngestCompleteness(outbox, () -> reader, TARGET, timeout, SLACK,
                Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));
    }

    private static GroupOffsetSnapshot sample(Long committed0, long end0, Long committed1, long end1) {
        return new GroupOffsetSnapshot(TARGET, "topic-id", List.of(new Partition(0, 0, committed0, end0, 0, 0L),
                new Partition(1, 10, committed1, end1, 0, 0L)), 0, 0, 0, 0);
    }

    @Test
    void 窗口结束还没沉降够久_不去读别的() {
        assertThat(check(NOW - SLACK.toMillis() + 1, Duration.ofSeconds(5)).reason()).isEqualTo(IngestCompleteness.WINDOW_OPEN);
        assertThat(check(Long.MAX_VALUE, Duration.ofSeconds(5)).reason()).as("不溢出").isEqualTo(IngestCompleteness.WINDOW_OPEN);
        assertThat(closed).isFalse();
    }

    @Test
    void 发件箱还有沉降时刻之前的流水_更晚的不碍事() {
        when(outbox.selectOldestAuditOutboxMs(eq(63), eq(AuditOutboxEntry.KIND_TRANSACTION)))
                .thenReturn(UNTIL + SLACK.toMillis());
        assertThat(check(UNTIL, Duration.ofSeconds(5)).reason()).isEqualTo(IngestCompleteness.OUTBOX_PENDING);

        when(outbox.selectOldestAuditOutboxMs(eq(63), eq(AuditOutboxEntry.KIND_TRANSACTION)))
                .thenReturn(UNTIL + SLACK.toMillis() + 1);
        samples.add(sample(5L, 5, 20L, 20));
        assertThat(check(UNTIL, Duration.ofSeconds(5)).complete()).isTrue();
    }

    @Test
    void 等消费组追到第一次看到的末端_之后新来的不等_没提交过的从起点算() {
        samples.add(sample(3L, 5, 20L, 20));
        samples.add(sample(5L, 9, 20L, 30));
        assertThat(check(UNTIL, Duration.ofSeconds(5)).complete()).isTrue();
        assertThat(closed).isTrue();

        samples.add(sample(5L, 5, null, 10));
        assertThat(check(UNTIL, Duration.ofSeconds(5)).complete()).as("空分区没有位点").isTrue();
    }

    @Test
    void 到点没追上_报各分区还差多少_读不到也算不完整() {
        samples.add(sample(3L, 5, null, 12));
        samples.add(sample(3L, 5, null, 12));
        Verdict lagging = check(UNTIL, Duration.ofMillis(1));
        assertThat(lagging.reason()).isEqualTo(IngestCompleteness.CONSUMER_LAGGING);
        assertThat(lagging.detail()).isEqualTo(Map.of("behindByPartition", Map.of("0", 2L, "1", 2L)));

        Verdict unreadable = check(UNTIL, Duration.ofSeconds(5));
        assertThat(unreadable.reason()).isEqualTo(IngestCompleteness.CONSUMER_UNREADABLE);
        assertThat(unreadable.detail()).containsEntry("cause", "BROKER");
    }

    @Test
    void 按玩家问_发件箱里还有流水的说不准_只看他们所在的片_别人的积压不碍事() {
        long player = 1001;
        long neighbour = LongStream.rangeClosed(1002, 9999)
                .filter(p -> AuditOutboxEntry.shardOf(p) == AuditOutboxEntry.shardOf(player)).findFirst().orElseThrow();
        when(outbox.selectAuditOutboxPlayers(AuditOutboxEntry.shardOf(player), AuditOutboxEntry.KIND_TRANSACTION,
                IngestCompleteness.OUTBOX_LOOK)).thenReturn(List.of(neighbour, neighbour, 77L));
        samples.add(sample(5L, 5, 20L, 20));
        assertThat(gate(Duration.ofSeconds(5)).notIngested(Set.of(player))).isEmpty();

        samples.add(sample(5L, 5, 20L, 20));
        assertThat(gate(Duration.ofSeconds(5)).notIngested(Set.of(player, neighbour)))
                .isEqualTo(Map.of(neighbour, IngestCompleteness.OUTBOX_PENDING));
        verify(outbox, times(2)).selectAuditOutboxPlayers(anyInt(), anyInt(), anyInt());
    }

    @Test
    void 按玩家问_一片积压多到没看全_这一片的人都算没转发完_别的片不受影响() {
        long player = 1001;
        long elsewhere = LongStream.rangeClosed(1002, 9999)
                .filter(p -> AuditOutboxEntry.shardOf(p) != AuditOutboxEntry.shardOf(player)).findFirst().orElseThrow();
        when(outbox.selectAuditOutboxPlayers(eq(AuditOutboxEntry.shardOf(player)), anyInt(), anyInt()))
                .thenReturn(Collections.nCopies(IngestCompleteness.OUTBOX_LOOK, 77L));
        samples.add(sample(5L, 5, 20L, 20));

        assertThat(gate(Duration.ofSeconds(5)).notIngested(Set.of(player, elsewhere)))
                .isEqualTo(Map.of(player, IngestCompleteness.OUTBOX_PENDING));
    }

    @Test
    void 按玩家问_消费组没追上或读不到_所有人都说不准() {
        samples.add(sample(3L, 5, 20L, 20));
        samples.add(sample(3L, 5, 20L, 20));
        assertThat(gate(Duration.ofMillis(1)).notIngested(Set.of(1L, 2L)))
                .isEqualTo(Map.of(1L, IngestCompleteness.CONSUMER_LAGGING, 2L, IngestCompleteness.CONSUMER_LAGGING));
        samples.clear();
        assertThat(gate(Duration.ofSeconds(5)).notIngested(Set.of(1L)))
                .isEqualTo(Map.of(1L, IngestCompleteness.CONSUMER_UNREADABLE));
    }
}
