package com.game.inbox.maintenance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.game.inbox.metrics.InboxMetrics;
import com.game.inbox.metrics.InboxMetrics.ScanGauges;
import com.game.inbox.metrics.InboxMetrics.TableUsage;
import com.game.inbox.store.CapacityBudget;
import com.game.inbox.store.InboxGiftStore;
import com.game.inbox.store.InboxMaintenanceStore;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 领导者独占的循环：容量巡检超预算的判定取值与 mmorpg {@code TableBudgets} 相同，只报告、不删数据；循环停住、读数停更都有人知道。 */
class InboxCapacityTest {

    private static final long REFUND_ROWS = 1_000_000;
    private static final long REFUND_BYTES = 1L << 30;

    @Test
    void 行数_数据量_平均行长分别判_行数太少不判行长_没有预算的表不判() {
        assertThat(kinds("player_inbox_gift_refund", REFUND_ROWS, REFUND_BYTES, 1024)).as("刚好在预算上").isEmpty();
        assertThat(kinds("player_inbox_gift_refund", REFUND_ROWS + 1, 1, 1)).containsExactly("rows");
        assertThat(kinds("player_inbox_gift_refund", 1, REFUND_BYTES + 1, 1)).containsExactly("bytes");
        assertThat(kinds("player_inbox_gift_refund", 100, 1, 1025)).containsExactly("avg_row_bytes");
        assertThat(kinds("player_inbox_gift_refund", 99, 16_384, 16_384)).as("一页 16 KB 除以几行，不是行宽").isEmpty();
        assertThat(kinds("player", Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE)).isEmpty();
    }

    private static List<String> kinds(String table, long rows, long dataBytes, long avgRowBytes) {
        return CapacityBudget.overruns(new TableUsage(table, rows, dataBytes, avgRowBytes)).stream().map(CapacityBudget.Overrun::kind).toList();
    }

    @Test
    void 只由领导者上报_超了计数_卸任后读数摘掉() throws Exception {
        var registry = new SimpleMeterRegistry();
        var store = mock(InboxMaintenanceStore.class);
        when(store.tableUsage()).thenReturn(List.of(new TableUsage("player_inbox_gift_refund", REFUND_ROWS + 1, 10, 10),
                new TableUsage("player_inbox_item", 5, 16_384, 3_276)));
        var lease = mock(LeaderLease.class);
        when(lease.ttl()).thenReturn(Duration.ofSeconds(15));
        when(lease.acquireOrRenew()).thenReturn(true, false);
        var maintenance = new InboxMaintenance(lease, store, mock(InboxGiftStore.class), new InboxMetrics(registry),
                new InboxMaintenance.Settings(Duration.ofSeconds(30), Duration.ofSeconds(30), Duration.ZERO), System::currentTimeMillis, System::nanoTime);

        maintenance.capacityRound();
        assertThat(registry.find("game.inbox.table.rows").gauges()).as("还没当选").isEmpty();

        maintenance.leaseTick();
        maintenance.capacityRound();
        assertThat(registry.get("game.inbox.table.rows").tag("table", "player_inbox_gift_refund").gauge().value()).isEqualTo(REFUND_ROWS + 1);
        assertThat(registry.get("game.inbox.table.bytes").tag("table", "player_inbox_item").gauge().value()).isEqualTo(16_384);
        assertThat(registry.get("game.inbox.table.over.budget").counters()).singleElement().satisfies(counter -> {
            assertThat(counter.getId().getTag("table")).isEqualTo("player_inbox_gift_refund");
            assertThat(counter.getId().getTag("kind")).isEqualTo("rows");
            assertThat(counter.count()).isEqualTo(1);
        });

        maintenance.leaseTick();
        assertThat(registry.find("game.inbox.table.rows").gauges()).as("卸任").isEmpty();
        assertThat(registry.find("game.inbox.table.bytes").gauges()).isEmpty();
    }

    @Test
    void 当选后每条循环都登记活性_停下就摘掉_扫成一次读数才算新鲜() throws Exception {
        var registry = new SimpleMeterRegistry();
        var store = mock(InboxMaintenanceStore.class);
        when(store.scanGauges(anyLong(), anyLong(), anyLong(), any())).thenReturn(new ScanGauges(3, 0, 0, 0, 0, 0, 0));
        var lease = mock(LeaderLease.class);
        when(lease.ttl()).thenReturn(Duration.ofMinutes(1));
        when(lease.acquireOrRenew()).thenReturn(true);
        var maintenance = new InboxMaintenance(lease, store, mock(InboxGiftStore.class), new InboxMetrics(registry),
                new InboxMaintenance.Settings(Duration.ofSeconds(30), Duration.ofSeconds(60), Duration.ZERO), System::currentTimeMillis, System::nanoTime);
        maintenance.start();
        try {
            assertThat(registry.get("game.gauge.refresh.max.age.seconds").tag("reading", "inbox.scan_gauges").gauge().value()).isEqualTo(600);
            Gauge scanned = registry.get("game.gauge.refresh.last.success.epoch_seconds").tag("reading", "inbox.scan_gauges").gauge();
            assertThat(scanned.value()).isZero();

            long giveUpAt = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (loops(registry).size() < 5 && System.nanoTime() < giveUpAt) {
                Thread.sleep(10); // 竞选在它自己的线程上
            }
            assertThat(loops(registry)).containsExactlyInAnyOrder("notify_resend", "gift_refund_relay", "gift_revoke_relay", "gauges", "table_capacity");

            maintenance.gaugeRound(maintenance.new Round(Duration.ofSeconds(60)));
            assertThat(registry.get("game.inbox.open.items").gauge().value()).isEqualTo(3);
            assertThat(scanned.value()).isPositive();
        } finally {
            maintenance.stop();
        }
        assertThat(loops(registry)).isEmpty();
        assertThat(registry.get("game.inbox.open.items").gauge().value()).as("卸任归零").isZero();
    }

    private static List<String> loops(SimpleMeterRegistry registry) {
        return registry.find("game.loop.last_completed.epoch_seconds").gauges().stream().map(gauge -> gauge.getId().getTag("loop")).toList();
    }
}
