package com.game.mail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.game.common.workshard.LoopLiveness;
import com.game.common.workshard.WorkShard;
import com.game.discovery.asset.ReliableAssetDelivery;
import com.game.discovery.sql.AuthorityIds;
import com.game.discovery.sql.AuthorityJdbc;
import com.game.player.store.asset.PersistedAssetLedgerReader;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** 附件投递与两步清理（过期邮件按片号列、终态指令按玩家号）的 64 片分工、批满接着清、一步失败不耽误另一步，以及循环活性。 */
class MailShardingAndLivenessTest {

    private final ReliableAssetDelivery delivery = mock(ReliableAssetDelivery.class);
    private final PersistedAssetLedgerReader ledger = mock(PersistedAssetLedgerReader.class);
    private final AtomicLong clock = new AtomicLong(1_700_000_000_000L);

    @Test
    void 投递与两步清理各按自己的列分片_批满接着清_关闭时摘掉活性序列() throws Exception {
        MailStore store = mock(MailStore.class);
        WorkShard.Membership stable = new WorkShard.Membership(30_000L, clock::get);
        stable.setSelf("mail-1");
        stable.updateMembers(List.of("mail-1", "mail-2"));
        when(store.due(any(), anyLong(), any())).thenReturn(List.of());
        when(store.cleanupExpired(any(), anyLong(), eq(1000), any()))
                .thenReturn(new MailStore.Swept(400, 600, 2), new MailStore.Swept(1, 0, 0));
        when(store.cleanupTerminalOps(any(), anyLong(), eq(1000), any())).thenReturn(5);

        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        LoopLiveness deliveryLive = new LoopLiveness("mail", "asset_delivery", 300L, clock::get);
        LoopLiveness cleanupLive = new LoopLiveness("mail", "expiry_cleanup", 300L, clock::get);
        MailDeliveryWorker worker = new MailDeliveryWorker(store, delivery, ledger)
                .withWorkShard(stable).withMetrics(meters).withLiveness(deliveryLive, cleanupLive);
        worker.start(); // 批满接着清只在运行中；清理的定时首轮在 30 秒后，不参与本用例
        worker.pollDue();
        worker.cleanupOnce();
        worker.close();

        verify(store, atLeastOnce()).due(any(), anyLong(), argThat(f -> f.sql().startsWith("MOD(player_id,64) IN(")));
        verify(store, times(2)).cleanupExpired(any(), anyLong(), eq(1000), argThat(f -> f.sql().startsWith("m.work_shard IN(")));
        verify(store).cleanupTerminalOps(any(), anyLong(), eq(1000), argThat(f -> f.sql().startsWith("MOD(player_id,64) IN(")));
        assertThat(deleted(meters, "mail_message")).isEqualTo(401);
        assertThat(deleted(meters, "mail_state")).isEqualTo(600);
        assertThat(deleted(meters, "mail_asset_op")).isEqualTo(5);
        assertThat(meters.get("game.mail.cleanup.invalid.rows").counter().count()).isEqualTo(2);
        assertThat(deliveryLive.isClosed()).isTrue();
        assertThat(cleanupLive.isClosed()).isTrue();
    }

    @Test
    void 过期邮件那一步失败_终态指令照样清() throws Exception {
        MailStore store = mock(MailStore.class);
        when(store.cleanupExpired(any(), anyLong(), eq(1000), any())).thenThrow(new SQLException("lock timeout"));
        new MailDeliveryWorker(store, delivery, ledger).cleanupOnce();
        verify(store).cleanupTerminalOps(any(), anyLong(), eq(1000), eq(WorkShard.SqlFilter.ALL));
    }

    @Test
    void 不在成员表里的canary一片都不领_不碰库() {
        WorkShard.Membership canary = new WorkShard.Membership(30_000L, clock::get);
        canary.setSelf("mail-canary");
        canary.updateMembers(List.of("mail-1", "mail-2"));
        AuthorityJdbc sql = mock(AuthorityJdbc.class);
        MailStore store = new MailStore(sql, mock(AuthorityIds.class), item -> true, clock::get);
        MailDeliveryWorker worker = new MailDeliveryWorker(store, delivery, ledger).withWorkShard(canary);
        worker.pollDue();
        worker.cleanupOnce();
        verifyNoInteractions(sql);
    }

    private static double deleted(SimpleMeterRegistry meters, String table) {
        return meters.get("game.mail.cleanup.deleted").tag("table", table).counter().count();
    }
}
