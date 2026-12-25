package com.game.mail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.game.api.asset.AssetOpSignatures;
import com.game.api.asset.AssetRpc;
import com.game.api.proto.AssetBundle;
import com.game.api.proto.AssetCurrency;
import com.game.api.proto.AssetOpResponse;
import com.game.api.proto.AssetOutcome;
import com.game.discovery.asset.PendingClass;
import com.game.discovery.asset.ReliableAssetDelivery;
import com.game.player.store.asset.PersistedAssetLedger;
import com.game.player.store.asset.PersistedAssetLedgerReader;
import com.game.player.store.state.AssetOpLedgerState;
import com.game.player.store.state.AssetOpReceiptState;
import com.game.player.store.state.AssetOpStreamLedgerState;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

/** 邮件资产重投循环的单条故障隔离与退避推进。 */
class MailDeliveryWorkerTest {

    /** 记到行上归「要人看」一类。 */
    private static final AssetOpResponse NEEDS_REVIEW = AssetOpResponse.getDefaultInstance();

    private static MailStore.Operation operation(long opId, long playerId, long seq) {
        byte[] bundle = AssetBundle.newBuilder()
                .addCurrencies(AssetCurrency.newBuilder().setCurrencyType(0).setAmount(100))
                .build().toByteArray();
        return new MailStore.Operation(opId, playerId, 1000L + opId, 1L, seq, 10L, bundle, 77L + opId);
    }

    static PersistedAssetLedger committedLedger(MailStore.Operation op, boolean applied) throws Exception {
        var stream = AssetOpStreamLedgerState.newBuilder()
                .setStream(5)
                .setStreamEpoch(op.epoch())
                .setMaxSeq(op.seq());
        for (int i = 0; i < com.game.player.store.asset.AssetLedgerRules.WINDOW_WORDS; i++) {
            long seen = i == (op.seq() - 1) / 64 ? 1L << ((op.seq() - 1) % 64) : 0;
            stream.addSeenBits(seen).addAppliedBits(applied ? seen : 0);
        }
        stream.addReceipts(AssetOpReceiptState.newBuilder()
                .setSeq(op.seq())
                .setCorrelationId(op.id())
                .setRequestDigest(AssetOpSignatures.requestDigest(op.request())));
        return PersistedAssetLedger.restore(AssetOpLedgerState.newBuilder().addStreams(stream).build());
    }

    private static MailStore.OpKey key(long opId, long playerId) {
        return new MailStore.OpKey(opId, playerId);
    }

    @Test
    void 投递异常与账本读取异常仍推进settle退避_不阻塞同批后续操作() throws Exception {
        MailStore store = mock(MailStore.class);
        ReliableAssetDelivery delivery = mock(ReliableAssetDelivery.class);
        PersistedAssetLedgerReader ledger = mock(PersistedAssetLedgerReader.class);

        var op1 = operation(101, 11, 1);
        var op2 = operation(102, 12, 1);
        var op3 = operation(103, 13, 1);
        var committed3 = committedLedger(op3, true);

        when(store.due(any(), anyLong(), any())).thenReturn(List.of(key(101, 11), key(102, 12), key(103, 13)));
        when(store.lease(any(), eq(key(101, 11)), anyLong(), anyLong())).thenReturn(op1);
        when(store.lease(any(), eq(key(102, 12)), anyLong(), anyLong())).thenReturn(op2);
        when(store.lease(any(), eq(key(103, 13)), anyLong(), anyLong())).thenReturn(op3);

        when(delivery.deliver(eq(AssetRpc.CREDIT), eq(op1.request()), any()))
                .thenReturn(CompletableFuture.failedFuture(new TimeoutException("scene timeout")));
        when(delivery.deliver(eq(AssetRpc.CREDIT), eq(op2.request()), any()))
                .thenReturn(CompletableFuture.completedFuture(ReliableAssetDelivery.Delivery.answered(
                        AssetOpResponse.newBuilder().setOutcome(AssetOutcome.ASSET_OUTCOME_APPLIED).build())));
        when(delivery.deliver(eq(AssetRpc.CREDIT), eq(op3.request()), any()))
                .thenReturn(CompletableFuture.completedFuture(ReliableAssetDelivery.Delivery.answered(
                        AssetOpResponse.newBuilder().setOutcome(AssetOutcome.ASSET_OUTCOME_APPLIED).build())));

        when(ledger.read(11L)).thenReturn(new PersistedAssetLedgerReader.Read.Absent());
        when(ledger.read(12L)).thenThrow(new RuntimeException("ledger sql timeout"));
        when(ledger.read(13L)).thenReturn(new PersistedAssetLedgerReader.Read.Loaded(committed3));

        new MailDeliveryWorker(store, delivery, ledger).pollDue();

        var applied = AssetOpResponse.newBuilder().setOutcome(AssetOutcome.ASSET_OUTCOME_APPLIED).build();
        verify(store).settle(any(), eq(op1), isNull(), isNull());
        verify(store).settle(any(), eq(op2), isNull(), eq(applied));
        verify(store).settle(any(), eq(op3), eq(committed3), eq(applied));
    }

    @Test
    void 投递超时但SQL账本已落盘时直接带证据结案() throws Exception {
        MailStore store = mock(MailStore.class);
        ReliableAssetDelivery delivery = mock(ReliableAssetDelivery.class);
        PersistedAssetLedgerReader ledger = mock(PersistedAssetLedgerReader.class);

        var op = operation(201, 21, 1);
        var committed = committedLedger(op, true);

        when(store.lease(any(), eq(key(201, 21)), anyLong(), anyLong())).thenReturn(op);
        when(delivery.deliver(eq(AssetRpc.CREDIT), eq(op.request()), any()))
                .thenReturn(CompletableFuture.failedFuture(new TimeoutException("rpc reply lost")));
        when(ledger.read(21L)).thenReturn(new PersistedAssetLedgerReader.Read.Loaded(committed));

        new MailDeliveryWorker(store, delivery, ledger).process(key(201, 21));

        verify(store).settle(any(), eq(op), eq(committed), isNull());
    }

    @Test
    void 单条lease异常或结局翻转不阻断同批后续操作_翻转的不终结等人看() throws Exception {
        MailStore store = mock(MailStore.class);
        ReliableAssetDelivery delivery = mock(ReliableAssetDelivery.class);
        PersistedAssetLedgerReader ledger = mock(PersistedAssetLedgerReader.class);

        var opFlipped = operation(302, 32, 1);
        var opOk = operation(303, 33, 1);
        var committedFlipped = committedLedger(opFlipped, false);
        var committedOk = committedLedger(opOk, true);

        when(store.due(any(), anyLong(), any())).thenReturn(List.of(key(301, 31), key(302, 32), key(303, 33)));
        when(store.lease(any(), eq(key(301, 31)), anyLong(), anyLong())).thenThrow(new SQLException("lock timeout"));
        when(store.lease(any(), eq(key(302, 32)), anyLong(), anyLong())).thenReturn(opFlipped);
        when(store.lease(any(), eq(key(303, 33)), anyLong(), anyLong())).thenReturn(opOk);

        when(delivery.deliver(eq(AssetRpc.CREDIT), eq(opFlipped.request()), any()))
                .thenReturn(CompletableFuture.completedFuture(ReliableAssetDelivery.Delivery.answered(
                        AssetOpResponse.newBuilder().setOutcome(AssetOutcome.ASSET_OUTCOME_APPLIED).build())));
        when(delivery.deliver(eq(AssetRpc.CREDIT), eq(opOk.request()), any()))
                .thenReturn(CompletableFuture.completedFuture(ReliableAssetDelivery.Delivery.answered(
                        AssetOpResponse.newBuilder().setOutcome(AssetOutcome.ASSET_OUTCOME_APPLIED).build())));

        when(ledger.read(32L)).thenReturn(new PersistedAssetLedgerReader.Read.Loaded(committedFlipped));
        when(ledger.read(33L)).thenReturn(new PersistedAssetLedgerReader.Read.Loaded(committedOk));

        new MailDeliveryWorker(store, delivery, ledger).pollDue();
        verify(store).settle(any(), eq(opFlipped), isNull(), eq(NEEDS_REVIEW));
        verify(store).settle(any(), eq(opOk), eq(committedOk),
                eq(AssetOpResponse.newBuilder().setOutcome(AssetOutcome.ASSET_OUTCOME_APPLIED).build()));
    }

    @Test
    void 在线两次答复相反_有落盘证据也不终结() throws Exception {
        MailStore store = mock(MailStore.class);
        ReliableAssetDelivery delivery = mock(ReliableAssetDelivery.class);
        PersistedAssetLedgerReader ledger = mock(PersistedAssetLedgerReader.class);
        var op = operation(401, 41, 1);
        var committed = committedLedger(op, true);
        when(store.lease(any(), eq(key(401, 41)), anyLong(), anyLong())).thenReturn(op);
        when(delivery.deliver(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(
                ReliableAssetDelivery.Delivery.failed(new ReliableAssetDelivery.OutcomeFlipException())));
        when(ledger.read(41L)).thenReturn(new PersistedAssetLedgerReader.Read.Loaded(committed));

        new MailDeliveryWorker(store, delivery, ledger).process(key(401, 41));
        verify(store).settle(any(), eq(op), isNull(), eq(NEEDS_REVIEW));
    }

    @Test
    void 载荷解不开的不投_记成要人看() throws Exception {
        MailStore store = mock(MailStore.class);
        ReliableAssetDelivery delivery = mock(ReliableAssetDelivery.class);
        PersistedAssetLedgerReader ledger = mock(PersistedAssetLedgerReader.class);
        var broken = new MailStore.Operation(501, 51, 1, 1, 1, 10, new byte[] {(byte) 0xff, 1, 2}, 77);
        when(store.lease(any(), eq(key(501, 51)), anyLong(), anyLong())).thenReturn(broken);

        new MailDeliveryWorker(store, delivery, ledger).process(key(501, 51));
        verify(store).settle(any(), eq(broken), isNull(), eq(NEEDS_REVIEW));
        verifyNoInteractions(delivery, ledger);
    }

    @Test
    void 未决读数按原因分开_清空的一类归零_读不到时留着上次的值() throws Exception {
        MailStore store = mock(MailStore.class);
        var meters = new SimpleMeterRegistry();
        var worker = new MailDeliveryWorker(store, mock(ReliableAssetDelivery.class), mock(PersistedAssetLedgerReader.class))
                .withMetrics(meters);
        long hourAgo = System.currentTimeMillis() - 3_600_000;
        when(store.pendingByClass(any()))
                .thenReturn(List.of(new MailStore.PendingGroup(PendingClass.ONLINE_RETRY, 2, hourAgo)))
                .thenReturn(List.of(new MailStore.PendingGroup(PendingClass.OFFLINE, 3, hourAgo)))
                .thenThrow(new SQLException("query timeout"));

        worker.refreshPending();
        assertThat(pending(meters, "rows", PendingClass.ONLINE_RETRY)).isEqualTo(2);
        assertThat(pending(meters, "oldest.age.seconds", PendingClass.ONLINE_RETRY)).isGreaterThanOrEqualTo(3_600);
        for (int i = 0; i < 2; i++) {
            worker.refreshPending();
            assertThat(pending(meters, "rows", PendingClass.ONLINE_RETRY)).isZero();
            assertThat(pending(meters, "oldest.age.seconds", PendingClass.ONLINE_RETRY)).isZero();
            assertThat(pending(meters, "rows", PendingClass.OFFLINE)).isEqualTo(3);
        }
    }

    private static double pending(SimpleMeterRegistry meters, String reading, PendingClass pendingClass) {
        return meters.get("game.mail.assetop.pending." + reading).tag("class", pendingClass.label()).gauge().value();
    }
}
