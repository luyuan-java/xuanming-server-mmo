package com.game.inbox.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.game.common.inbox.InboxShards;
import com.game.inbox.metrics.InboxMetrics.ScanGauges;
import com.game.inbox.metrics.InboxMetrics.TableUsage;
import com.game.inbox.notify.Notifier;
import com.game.proto.player_inbox.PlayerInboxOutcome;
import com.game.proto.player_inbox.PlayerInboxProducerKind;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** 后台维护的 SQL（H2，真实语句）：终态载荷置空只动该动的行；扫描型 gauge 每片有上限，陈年积压挤不掉告警读数。 */
final class InboxMaintenanceStoreTest {

    private static final long PLAYER = 1;
    private static final int SHARD = InboxShards.rowShard(PLAYER);
    private static final PlayerInboxProducerKind SCENE = PlayerInboxProducerKind.PLAYER_INBOX_PRODUCER_SCENE;

    @Test
    void 只清窗口内的终态载荷_收据摘要与时刻不变_重投仍按摘要判重() throws Exception {
        try (var f = new InboxGiftStoreTest.Fixture()) {
            var maintenance = new InboxMaintenanceStore(f.base.jdbc, Notifier.NONE, f.metrics, f.clock::get);
            for (long gift : new long[] {701, 702, 703}) {
                f.credit(gift);
            }
            f.finish(PLAYER, SCENE, 701, PlayerInboxOutcome.PLAYER_INBOX_OUTCOME_APPLIED, 0);
            f.finish(PLAYER, SCENE, 702, PlayerInboxOutcome.PLAYER_INBOX_OUTCOME_APPLIED, 0);
            f.base.sql("UPDATE player_inbox_item SET updated_ms=1500 WHERE request_id=701");
            f.base.sql("UPDATE player_inbox_item SET updated_ms=2500 WHERE request_id=702");
            f.base.sql("UPDATE player_inbox_item SET updated_ms=1400 WHERE request_id=703");
            var inWindow = f.item(PLAYER, SCENE, 701);
            var outside = f.item(PLAYER, SCENE, 702);
            var pending = f.item(PLAYER, SCENE, 703);

            assertThat(maintenance.oldestTerminalMs(SHARD)).as("没终结的 1400 不算").isEqualTo(1500);
            assertThat(maintenance.clearTerminalPayloads(SHARD, 1000, 2000, 500)).isEqualTo(1);
            assertThat(f.item(PLAYER, SCENE, 701)).isEqualTo(inWindow.toBuilder().clearPayload().build());
            assertThat(f.item(PLAYER, SCENE, 702)).isEqualTo(outside);
            assertThat(f.item(PLAYER, SCENE, 703)).isEqualTo(pending);
            assertThat(maintenance.clearTerminalPayloads(SHARD, 1000, 2000, 500)).as("幂等").isZero();

            var again = f.credit(701);
            assertThat(again.getCreated()).isFalse();
            assertThat(again.getSeq()).isEqualTo(inWindow.getSeq());
            assertThat(again.getErrorMessage().getId()).isZero();
        }
    }

    @Test
    void 每片只数到上限_近期投递另读一条() throws Exception {
        try (var f = new InboxGiftStoreTest.Fixture()) {
            long now = f.clock.get();
            long old = now - TimeUnit.DAYS.toMillis(10);
            int cap = InboxMaintenanceStore.GAUGE_ROWS_PER_SHARD;
            try (var connection = f.base.schemaConnection(); var insert = connection.prepareStatement("INSERT INTO player_inbox_item(shard,player_id,"
                    + "domain,seq,msg_type,producer_kind,request_id,content_sha256,payload,state,directive,void_reason,delivery_count,last_delivered_epoch,"
                    + "last_delivered_ms,outcome_reason,finalized_by,decided_epoch,issued_at_ms,created_ms,updated_ms,operator_name,note,owner_account,"
                    + "owner_revision) VALUES(?,?,3,?,8,5,?,?,?,?,0,0,?,0,?,0,0,0,?,?,?,'','','fixture-owner',1)")) {
                for (int seq = 1; seq <= cap + 1; seq++) {
                    pending(insert, seq, 0, 0, old);
                }
                pending(insert, cap + 2, 2, now - 5_000, now - 5_000);
                insert.executeBatch();
            }
            var maintenance = new InboxMaintenanceStore(f.base.jdbc, Notifier.NONE, f.metrics, f.clock::get);
            var gauges = maintenance.scanGauges(now, now - 300_000, now - TimeUnit.DAYS.toMillis(1), () -> false);
            // 夹具自带 1 号玩家的一条到期提醒流（updated_ms = 0），所以积压是 1
            assertThat(gauges).isEqualTo(new ScanGauges(cap, TimeUnit.DAYS.toSeconds(10), 1, 5, 0, 2, 1));
        }
    }

    /** H2 的 information_schema 没有行数与数据量两列，只能在真库上跑（{@code -Dinbox.it.tidb}）。 */
    @Test
    void 容量读数取自真库的统计信息_有预算的五张表都读得到() throws Exception {
        try (var f = new InboxGiftStoreTest.Fixture()) {
            assumeTrue(f.base.fixture != null, "needs a real TiDB");
            var maintenance = new InboxMaintenanceStore(f.base.jdbc, Notifier.NONE, f.metrics, f.clock::get);
            assertThat(maintenance.tableUsage()).extracting(TableUsage::table).containsExactlyInAnyOrderElementsOf(CapacityBudget.TABLES.keySet());
        }
    }

    private static void pending(PreparedStatement insert, long seq, int delivered, long lastDeliveredMs, long updatedMs) throws SQLException {
        Object[] row = {SHARD, PLAYER, seq, seq, new byte[32], new byte[] {1}, InboxSql.PENDING, delivered, lastDeliveredMs, updatedMs, updatedMs, updatedMs};
        for (int i = 0; i < row.length; i++) {
            insert.setObject(i + 1, row[i]);
        }
        insert.addBatch();
    }
}
