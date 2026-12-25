package com.game.inbox.maintenance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.game.common.inbox.InboxShards;
import com.game.common.workshard.WorkShard;
import com.game.inbox.metrics.InboxMetrics;
import com.game.inbox.store.InboxGiftStore;
import com.game.inbox.store.InboxMaintenanceStore;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntSupplier;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 终态载荷置空的一轮：从最早的终态行起一天一窗清到截止点（取值与 mmorpg loops_test.go 相同）；64 片由各 stable 副本分着清。 */
class InboxPayloadClearTest {

    private static final long DAY = Duration.ofDays(1).toMillis();
    private static final long NOW = 1_800_000_000_000L;
    private static final long CUTOFF = NOW - 14 * DAY;

    private record Clear(int shard, long fromMs, long toMs) {
    }

    private final AtomicLong clock = new AtomicLong(NOW);
    private final Map<Integer, Long> oldest = new HashMap<>();
    private final List<Clear> clears = new ArrayList<>();
    private final InboxMaintenanceStore store = mock(InboxMaintenanceStore.class);

    /** 每条置空语句报的改动行数。 */
    private IntSupplier cleared = () -> 0;

    @BeforeEach
    void stubStore() throws SQLException {
        when(store.oldestTerminalMs(anyInt())).thenAnswer(call -> oldest.getOrDefault(call.getArgument(0, Integer.class), 0L));
        when(store.clearTerminalPayloads(anyInt(), anyLong(), anyLong(), anyInt())).thenAnswer(call -> {
            clears.add(new Clear(call.getArgument(0, Integer.class), call.getArgument(1, Long.class), call.getArgument(2, Long.class)));
            return cleared.getAsInt();
        });
    }

    private InboxMaintenance started(WorkShard.Membership membership) {
        LeaderLease lease = mock(LeaderLease.class);
        when(lease.ttl()).thenReturn(Duration.ofSeconds(15));
        var settings = new InboxMaintenance.Settings(Duration.ofSeconds(30), Duration.ofSeconds(30), Duration.ofDays(14));
        var maintenance = new InboxMaintenance(lease, store, mock(InboxGiftStore.class), InboxMetrics.noop(), settings, clock::get, System::nanoTime)
                .withWorkShard(membership);
        maintenance.start();
        return maintenance;
    }

    private static void round(InboxMaintenance maintenance) {
        maintenance.payloadClearRound(maintenance.new Round(InboxMaintenance.PAYLOAD_CLEAR_INTERVAL, false));
    }

    @Test
    void 一天一窗清到截止点_追上之后时间走多少清多少() throws Exception {
        long first = CUTOFF - 2 * DAY - DAY / 2;
        oldest.put(7, first);
        var maintenance = started(null);
        try {
            round(maintenance);
            assertThat(clears).containsExactly(new Clear(7, first, first + DAY), new Clear(7, first + DAY, first + 2 * DAY),
                    new Clear(7, first + 2 * DAY, CUTOFF));
            round(maintenance);
            assertThat(clears).hasSize(3);
            clock.addAndGet(600_000);
            round(maintenance);
            assertThat(clears).hasSize(4).endsWith(new Clear(7, CUTOFF, CUTOFF + 600_000));
        } finally {
            maintenance.stop();
        }
    }

    @Test
    void 改满一批说明窗里可能还有_原窗再来() throws Exception {
        oldest.put(3, CUTOFF - DAY / 2);
        var full = new AtomicInteger(2);
        cleared = () -> full.getAndDecrement() > 0 ? InboxMaintenance.PAYLOAD_CLEAR_BATCH : 1;
        var maintenance = started(null);
        try {
            round(maintenance);
            assertThat(clears).hasSize(3).containsOnly(new Clear(3, CUTOFF - DAY / 2, CUTOFF));
        } finally {
            maintenance.stop();
        }
    }

    @Test
    void 出错停在原处_本轮不再清后面的片() throws Exception {
        oldest.put(4, CUTOFF - 2 * DAY);
        oldest.put(5, CUTOFF - 2 * DAY);
        var maintenance = started(null);
        try {
            doThrow(new SQLException("down")).when(store).clearTerminalPayloads(eq(4), eq(CUTOFF - DAY), anyLong(), anyInt());
            round(maintenance);
            assertThat(clears).containsExactly(new Clear(4, CUTOFF - 2 * DAY, CUTOFF - DAY));
        } finally {
            maintenance.stop();
        }
    }

    @Test
    void 各副本分着清不重不漏_灰度副本与成员表没就绪时都不清_负责片数的读数与实际清的一致() {
        IntStream.range(0, InboxShards.SHARD_COUNT).forEach(shard -> oldest.put(shard, CUTOFF - DAY / 2));
        List<Integer> clearedByAll = new ArrayList<>();
        for (String self : List.of("replica-a", "replica-b", "canary")) {
            var membership = new WorkShard.Membership(30_000L, clock::get);
            membership.setSelf(self);
            var maintenance = started(membership);
            try {
                round(maintenance);
                assertThat(clears).as("成员表没就绪").isEmpty();
                assertThat(maintenance.payloadClearShards()).isEmpty();

                membership.updateMembers(List.of("replica-a", "replica-b"));
                round(maintenance);
                assertThat(clears.stream().mapToInt(Clear::shard).toArray()).as(self).containsExactlyInAnyOrder(maintenance.payloadClearShards());
                assertThat(clears.isEmpty()).as(self).isEqualTo(self.equals("canary"));
                clears.forEach(clear -> clearedByAll.add(clear.shard()));
                clears.clear();
            } finally {
                maintenance.stop();
            }
            assertThat(maintenance.payloadClearShards()).as("停了就不再算有人负责").isEmpty();
        }
        assertThat(clearedByAll).containsExactlyInAnyOrderElementsOf(IntStream.range(0, InboxShards.SHARD_COUNT).boxed().toList());
    }
}
