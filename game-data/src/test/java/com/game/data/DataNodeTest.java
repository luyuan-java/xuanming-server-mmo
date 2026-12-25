package com.game.data;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.game.audit.AuditProperties;
import com.game.common.GameNamespace;
import com.game.common.KafkaNames;
import com.game.data.metrics.DataMetrics;
import com.game.data.snapshot.SnapshotCauses;
import com.game.data.store.BucketedRetentionPurger;
import com.game.data.store.PlayerSnapshotMapper;
import com.game.data.store.TransactionLogMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/**
 * 保留期清理按表 / 按快照原因类各自生效、表与 Mapper 不串、一张表失败不影响另一张（T-P3：GM / 安全快照不随上下线快照的保留期删）；
 * 停止干净（Kafka 不可达时不需要 broker）。
 */
class DataNodeTest {

    private static final long NOW = 1_800_000_000_000L;
    private static final KafkaNames KAFKA_NAMES = new KafkaNames(GameNamespace.of("game"));

    private final TransactionLogMapper transactionLog = mock(TransactionLogMapper.class);
    private final PlayerSnapshotMapper playerSnapshot = mock(PlayerSnapshotMapper.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private DataNode node;

    private DataNode node(String txlogRetention, String snapshotRetention, String gmRetention) {
        DataProperties props = new Binder(new MapConfigurationPropertySource(Map.of(
                "game.data.retention.transaction-log", txlogRetention,
                "game.data.retention.player-snapshot", snapshotRetention,
                "game.data.retention.gm-snapshot", gmRetention,
                "game.data.retention.batch", "2"))).bindOrCreate("game.data", DataProperties.class);
        AuditProperties audit = new AuditProperties(true, "127.0.0.1:1", 1, (short) 1, Duration.ofMillis(10));
        // 只有 3 号桶拿得到锁，其余当作被别的副本占着
        BucketedRetentionPurger purger = new BucketedRetentionPurger((lockName, body) -> {
            if (!lockName.endsWith(":3")) {
                return false;
            }
            body.run();
            return true;
        }, 0);
        node = new DataNode(audit, props, KAFKA_NAMES, transactionLog, playerSnapshot, null, new DataMetrics(meters), () -> {
            throw new IllegalStateException("Kafka 不可达");
        }, null, purger, 1, Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));
        node.start();
        return node;
    }

    @AfterEach
    void stop() {
        if (node != null) {
            node.stop();
        }
    }

    @Test
    void 保留期为0的不清理_快照按原因分两类各按自己的保留期() {
        node("0s", "30d", "0s").purgeExpired();

        verifyNoInteractions(transactionLog);
        verify(playerSnapshot).deleteOlderThanInShard(3, NOW - Duration.ofDays(30).toMillis(), SnapshotCauses.ROUTINE_RETENTION, 2);
        verify(playerSnapshot, times(16)).oldestExpiredInShard(anyInt(), eq(NOW - Duration.ofDays(30).toMillis()),
                eq(SnapshotCauses.ROUTINE_RETENTION));
        verifyNoMoreInteractions(playerSnapshot);
        node.stop();

        node("90d", "60d", "400d").purgeExpired();

        verify(transactionLog).deleteOlderThanInShard(3, NOW - Duration.ofDays(90).toMillis(), 2);
        verify(playerSnapshot).deleteOlderThanInShard(3, NOW - Duration.ofDays(60).toMillis(), SnapshotCauses.ROUTINE_RETENTION, 2);
        verify(playerSnapshot).deleteOlderThanInShard(3, NOW - Duration.ofDays(400).toMillis(), SnapshotCauses.GM_RETENTION, 2);
    }

    @Test
    void 两类原因名单不重叠_不认识的与PRE_TRADE都不在名单里() {
        assertThat(SnapshotCauses.ROUTINE_RETENTION).doesNotContainAnyElementsOf(SnapshotCauses.GM_RETENTION)
                .containsExactlyInAnyOrder(SnapshotCauses.LOGIN, SnapshotCauses.LOGOUT, SnapshotCauses.PERIODIC);
        assertThat(SnapshotCauses.GM_RETENTION).contains(SnapshotCauses.PRE_ROLLBACK, SnapshotCauses.PRE_GM_EDIT,
                SnapshotCauses.GM_MANUAL, SnapshotCauses.PRE_MAINTENANCE);
        assertThat(SnapshotCauses.ROUTINE_RETENTION).doesNotContain(SnapshotCauses.PRE_TRADE);
        assertThat(SnapshotCauses.GM_RETENTION).doesNotContain(SnapshotCauses.PRE_TRADE);
    }

    @Test
    void 运行中删满一批就继续删_一张表失败不影响另一张_计数按表() {
        when(transactionLog.deleteOlderThanInShard(anyInt(), anyLong(), anyInt())).thenThrow(new IllegalStateException("库不可达"));
        when(playerSnapshot.deleteOlderThanInShard(anyInt(), anyLong(), eq(SnapshotCauses.ROUTINE_RETENTION), anyInt()))
                .thenReturn(2, 2, 1);
        when(playerSnapshot.deleteOlderThanInShard(anyInt(), anyLong(), eq(SnapshotCauses.GM_RETENTION), anyInt())).thenReturn(1);
        when(transactionLog.oldestExpiredInShard(anyInt(), anyLong()))
                .thenAnswer(call -> call.getArgument(0, Integer.class) == 5 ? NOW - Duration.ofDays(100).toMillis() : null);
        when(playerSnapshot.oldestExpiredInShard(anyInt(), anyLong(), any())).thenReturn(null);

        node("90d", "30d", "400d").purgeExpired();

        verify(playerSnapshot, times(4)).deleteOlderThanInShard(anyInt(), anyLong(), any(), anyInt());
        assertThat(meters.get("game.data.retention.deleted").tag("table", "player_snapshot").counter().count())
                .isEqualTo(5);
        assertThat(meters.get("game.data.retention.deleted").tag("table", "player_snapshot_gm").counter().count())
                .isEqualTo(1);
        assertThat(meters.get("game.data.retention.failures").tag("table", "transaction_log").counter().count()).isEqualTo(1);
        assertThat(meters.get("game.data.retention.failures").tag("table", "player_snapshot").counter().count()).isZero();
        assertThat(meters.get("game.data.retention.purged.until.unixtime").tag("table", "transaction_log").gauge().value())
                .as("没删掉的最老一行").isEqualTo((NOW - Duration.ofDays(100).toMillis()) / 1000.0);
        assertThat(meters.get("game.data.retention.purged.until.unixtime").tag("table", "player_snapshot").gauge().value())
                .as("过期的都清完了，停在保留期边界").isEqualTo((NOW - Duration.ofDays(30).toMillis()) / 1000.0);
    }

    @Test
    void Kafka不可达也能启动_停止及时返回() {
        DataNode n = node("0s", "0s", "0s");
        assertThat(n.isRunning()).isTrue();
        assertThat(n.topicsVerified()).as("没核对过，发件箱转发器不许发").isFalse();

        long started = System.nanoTime();
        n.stop();

        assertThat(n.isRunning()).isFalse();
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
    }
}
