package com.game.data.rollback;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.game.data.query.TransactionLogQueryService;
import com.game.data.recall.IngestCompleteness;
import com.game.data.rollback.PaymentDivergenceGate.Result;
import com.game.data.store.TransactionLogEntry;
import com.game.data.store.TransactionLogMapper;
import com.game.data.store.TransactionLogQuery;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;

/** 付款闸：什么时候「查不到」等于「没付过」，什么时候只能算说不准。查询条件与真库见 {@code AuditStoreSqlTest} 与 {@code RollbackJobBranchesSqlTest}。 */
class PaymentDivergenceGateTest {

    private static final long NOW = 1_800_000_000_000L;
    private static final long RETENTION_FLOOR = NOW - Duration.ofDays(180).toMillis();

    private final TransactionLogMapper mapper = mock(TransactionLogMapper.class);
    private final IngestCompleteness ingest = mock(IngestCompleteness.class);

    private PaymentDivergenceGate gate(Duration retention) {
        return new PaymentDivergenceGate(new TransactionLogQueryService(mapper, Duration.ofDays(7)), ingest, retention,
                Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));
    }

    private static TransactionLogEntry row(long txId, long player) {
        TransactionLogEntry e = new TransactionLogEntry();
        e.setTxId(txId);
        e.setFromPlayer(player);
        return e;
    }

    private static TransactionLogQuery from(long player) {
        return argThat(q -> q != null && q.getFromPlayer() == player && q.isPaidToOthers());
    }

    @Test
    void 没有要问的人_不读库也不等消费组() {
        Result r = gate(Duration.ofDays(180)).check(Map.of(), () -> { });
        assertThat(r.rows()).isEmpty();
        assertThat(r.unprovable()).isEmpty();
        verifyNoInteractions(mapper, ingest);
    }

    @Test
    void 没入库的_起点早于保留期下界的都说不准_已经看到的付款照列_永久保留就没有下界() {
        Map<Long, Long> since = new LinkedHashMap<>();
        since.put(1L, NOW - 1000);
        since.put(2L, RETENTION_FLOOR);
        since.put(3L, RETENTION_FLOOR - 1);
        when(ingest.notIngested(Set.of(1L, 2L, 3L))).thenReturn(Map.of(1L, "outbox_pending"));
        when(mapper.query(from(3))).thenReturn(List.of(row(9, 3)));

        Result r = gate(Duration.ofDays(180)).check(since, () -> { });

        assertThat(r.unprovable()).isEqualTo(Map.of(1L, "outbox_pending", 3L, PaymentDivergenceGate.LOG_PURGED));
        assertThat(r.rows()).extracting(TransactionLogEntry::getTxId).containsExactly(9L);
        assertThat(r.view()).containsEntry("rows", 1).containsEntry("unprovableCount", 2).containsEntry("unprovablePlayers",
                List.of(Map.of("playerId", "1", "reason", "outbox_pending"), Map.of("playerId", "3", "reason", "log_purged")));

        assertThat(gate(Duration.ZERO).check(since, () -> { }).unprovable()).containsOnlyKeys(1L);
    }

    @Test
    void 列出的行有上限_没列全的玩家说不准_之后的人只要还有付款也算() {
        when(mapper.query(from(1))).thenAnswer(inv -> Collections.nCopies(
                inv.getArgument(0, TransactionLogQuery.class).getFetch(), row(1, 1)));
        when(mapper.query(from(2))).thenReturn(List.of(row(2, 2)));
        Map<Long, Long> since = new LinkedHashMap<>();
        since.put(1L, NOW);
        since.put(2L, NOW);
        since.put(3L, NOW);

        Result r = gate(Duration.ofDays(180)).check(since, () -> { });

        assertThat(r.rows()).hasSize(GuildDivergenceGate.MAX_ROWS);
        assertThat(r.unprovable()).isEqualTo(Map.of(1L, PaymentDivergenceGate.TOO_MANY_ROWS, 2L,
                PaymentDivergenceGate.TOO_MANY_ROWS));
        assertThat(r.view().get("sample")).asInstanceOf(InstanceOfAssertFactories.LIST).hasSize(100);
    }

    @Test
    void 逐人之前先看作业还要不要继续_查库失败照常抛出() {
        assertThatThrownBy(() -> gate(Duration.ofDays(180)).check(Map.of(1L, NOW), () -> {
            throw new IllegalStateException("aborted");
        })).hasMessage("aborted");
        verifyNoInteractions(mapper);

        when(mapper.query(any())).thenThrow(new IllegalStateException("database down"));
        assertThatThrownBy(() -> gate(Duration.ofDays(180)).check(Map.of(1L, NOW), () -> { })).hasMessage("database down");
    }

    @Test
    void 预览只列已经入库的_不等消费组() {
        when(mapper.query(from(1))).thenReturn(List.of(row(9, 1)));
        assertThat(gate(Duration.ofDays(180)).preview(1, NOW).rows()).hasSize(1);
        verifyNoInteractions(ingest);
    }
}
