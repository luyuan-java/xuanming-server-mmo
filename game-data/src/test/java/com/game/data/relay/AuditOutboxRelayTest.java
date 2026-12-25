package com.game.data.relay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.game.common.GameNamespace;
import com.game.discovery.RedisKeys;
import com.game.discovery.workshard.RedisWorkShardMembership;
import com.game.player.store.PlayerMapper;
import com.game.player.store.audit.AuditOutboxEntry;
import com.game.player.store.audit.AuditOutboxRow;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;

class AuditOutboxRelayTest {

    private final PlayerMapper mapper = mock(PlayerMapper.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final AtomicBoolean publishable = new AtomicBoolean();

    private double gauge(String name) {
        return meters.get(name).gauge().value();
    }

    @Test
    void topic核对过之前只量积压_核对过才转发并删行_停止后不再报活性() {
        AuditOutboxRow row = new AuditOutboxRow(System.currentTimeMillis() - 90_000, 1001, 7, new byte[] {1});
        when(mapper.selectOldestAuditOutboxMs(5, AuditOutboxEntry.KIND_TRANSACTION)).thenReturn(row.createdMs());
        when(mapper.selectAuditOutboxAfter(eq(5), eq(AuditOutboxEntry.KIND_TRANSACTION), anyLong(), anyLong(), anyLong(), anyInt()))
                .thenReturn(List.of(row), List.of());
        // 成员表读不到（替身什么都不返回）= 一个副本负责全部 64 片
        AuditOutboxRelay relay = new AuditOutboxRelay(mapper, (kind, rows) -> new boolean[] {true},
                () -> new RedisWorkShardMembership(mock(RedissonClient.class), new RedisKeys(GameNamespace.of("game")), "data", 0, "t"),
                publishable::get, meters);
        relay.start();
        try {
            verify(mapper, timeout(5_000).atLeast(2)).selectOldestAuditOutboxMs(5, AuditOutboxEntry.KIND_TRANSACTION);
            verify(mapper, never()).selectAuditOutboxAfter(anyInt(), anyInt(), anyLong(), anyLong(), anyLong(), anyInt());
            assertThat(gauge("game.player.store.audit.outbox.paused")).isEqualTo(1);
            assertThat(gauge("game.player.store.audit.outbox.oldest.age.seconds")).isBetween(90.0, 120.0);
            assertThat(gauge("game.gauge.refresh.last.success.epoch_seconds")).isPositive();
            assertThat(meters.get("game.workshard.owned_shards").tag("service", "player-store").tag("kind", "audit_outbox").gauge().value())
                    .isEqualTo(64);

            publishable.set(true);

            verify(mapper, timeout(10_000)).deleteAuditOutbox(5, AuditOutboxEntry.KIND_TRANSACTION, List.of(row));
        } finally {
            relay.stop();
        }
        assertThat(relay.isRunning()).isFalse();
        assertThat(meters.find("game.loop.last_completed.epoch_seconds").gauge()).as("有意停止不能报循环停摆").isNull();
        verify(mapper, never()).insertAuditOutbox(any(), anyLong());
    }
}
