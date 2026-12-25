package com.game.trade.commerce;

import static com.game.trade.commerce.CommerceStore.*;
import static com.game.trade.commerce.TradeH2.ops;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.game.api.asset.AssetOpSignatures;
import com.game.api.asset.AssetRpc;
import com.game.api.proto.AssetBundle;
import com.game.api.proto.AssetCurrency;
import com.game.api.proto.AssetOpResponse;
import com.game.api.proto.AssetOutcome;
import com.game.common.deadline.Deadline;
import com.game.discovery.asset.PendingClass;
import com.game.discovery.asset.ReliableAssetDelivery;
import com.game.discovery.asset.ReliableAssetDelivery.Delivery;
import com.game.player.store.asset.AssetLedgerRules;
import com.game.player.store.asset.PersistedAssetLedger;
import com.game.player.store.asset.PersistedAssetLedgerReader;
import com.game.player.store.asset.PersistedAssetLedgerReader.Owned;
import com.game.player.store.asset.PersistedAssetLedgerReader.Ownership;
import com.game.player.store.asset.PersistedAssetLedgerReader.Read;
import com.game.player.store.state.AssetOpLedgerState;
import com.game.player.store.state.AssetOpReceiptState;
import com.game.player.store.state.AssetOpRejectionState;
import com.game.player.store.state.AssetOpStreamLedgerState;
import com.game.trade.metrics.TradeMetrics;
import com.game.trade.store.pb.TradeAssetOpRow;
import com.game.trade.store.pb.TradeCommerceRow;
import com.google.protobuf.ByteString;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 资产指令的投递与善后：SQL 是真的（H2），scene 的答复与玩家存档由用例给定。 */
class TradeAssetOpLoopTest {

    private static final long PLAYER = 11, CONTRACT = 900, EPOCH = 1_700_000_000_000L;
    private static final AssetBundle GOLD = AssetBundle.newBuilder()
            .addCurrencies(AssetCurrency.newBuilder().setCurrencyType(1).setAmount(50)).build();
    private static final Read NEVER_SEEN = new Read.Loaded(PersistedAssetLedger.empty());
    /** 没发出去，玩家确实不在线。 */
    private static final Delivery OFFLINE = new Delivery(answer(AssetOutcome.ASSET_OUTCOME_NOT_HERE), true, true, null);

    private final TradeH2 db = new TradeH2();
    private final long now = db.clock.get();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final ReliableAssetDelivery delivery = mock(ReliableAssetDelivery.class);
    private final PersistedAssetLedgerReader ledger = mock(PersistedAssetLedgerReader.class);
    private final TradeAssetOpLoop loop = new TradeAssetOpLoop(db.store, delivery, ledger, db.clock::get);
    private final List<AssetRpc> sent = new CopyOnWriteArrayList<>();
    private volatile Delivery reply = OFFLINE;
    private volatile Read saved = NEVER_SEEN;
    private volatile Ownership ownership = Ownership.RELEASED;

    @BeforeEach
    void wire() throws SQLException {
        loop.withEvents(new TradeMetrics(meters));
        when(delivery.deliver(any(), any(), any())).thenAnswer(call -> {
            sent.add(call.getArgument(0));
            return CompletableFuture.completedFuture(reply);
        });
        when(ledger.read(anyLong())).thenAnswer(call -> saved);
        when(ledger.readWithOwner(anyLong())).thenAnswer(call -> new Owned(ownership, saved));
        db.insert("trade_commerce", TradeCommerceRow.newBuilder().setCommerceId(CONTRACT).setRequestKey("contract").setKind(3)
                .setStatus(CommerceRules.ESCROWING).setSellerPlayerId(PLAYER).setUpdatedMs(now + 30_000).setVersion(1).build());
    }

    @AfterEach
    void close() throws SQLException {
        loop.close();
        db.close();
    }

    // ================================================================ 终结

    @Test
    void 存档证明之后才终结_并把合同叫醒_带快照的等着请scene释放收据() throws Exception {
        var snapshot = ByteString.copyFromUtf8("snapshot");
        saved = applied(insert(op(1, 3)), false, snapshot);
        reply = Delivery.answered(answer(AssetOutcome.ASSET_OUTCOME_APPLIED));
        loop.tick();

        var done = row(1);
        assertThat(done.getStatus()).isEqualTo(OP_APPLIED);
        assertThat(done.getDurable()).isTrue();
        assertThat(done.getEscrowSnapshot()).isEqualTo(snapshot);
        assertThat(done.getReceiptAckPending()).isTrue();
        assertThat(done.getNextAttemptMs()).as("终结时刻，清理按它判龄").isEqualTo(now);
        assertThat(db.store.get(CONTRACT).getUpdatedMs()).as("合同不用等半分钟的兜底").isEqualTo(now);
        assertThat(sent).containsExactly(AssetRpc.DEBIT);
    }

    @Test
    void scene说有结局而存档里还没有_不终结_头一次半秒后再看_之后照常退避() throws Exception {
        insert(op(1, 4));
        reply = Delivery.answered(answer(AssetOutcome.ASSET_OUTCOME_APPLIED));
        loop.tick();
        assertThat(row(1).getStatus()).isEqualTo(OP_PENDING);
        assertThat(row(1).getNextAttemptMs()).isEqualTo(now + TradeAssetOpLoop.FLUSH_WAIT_MS);
        assertThat(sent).containsExactly(AssetRpc.CREDIT);

        db.clock.addAndGet(TradeAssetOpLoop.FLUSH_WAIT_MS);
        loop.tick();
        assertThat(row(1).getNextAttemptMs() - db.clock.get()).isBetween(1_600L, 2_400L);
    }

    @Test
    void 没发出去的投到第三次改读存档_里面有结论也算数() throws Exception {
        var first = insert(op(1, 3).setAttempts(2));
        var third = insert(op(2, 3).setAttempts(3));
        saved = applied(first, false, ByteString.EMPTY);
        loop.tick();
        assertThat(row(1).getStatus()).isEqualTo(OP_PENDING);

        saved = applied(third, false, ByteString.EMPTY);
        assertThat(loop.wakePlayer(PLAYER, Deadline.after(10_000))).isEqualTo(2);
        assertThat(row(2).getStatus()).isEqualTo(OP_APPLIED);
    }

    @Test
    void 过了截止改发中止_没扣到记中止_按原因拒的仍记拒绝() throws Exception {
        saved = rejected(insert(op(1, 3).setDeadlineMs(now)), 0);
        reply = Delivery.answered(answer(AssetOutcome.ASSET_OUTCOME_REJECTED));
        loop.tick();
        assertThat(row(1).getStatus()).isEqualTo(OP_ABORTED);

        saved = rejected(insert(op(2, 3).setDeadlineMs(now)), 27_001);
        loop.tick();
        assertThat(row(2).getStatus()).isEqualTo(OP_REJECTED);
        assertThat(row(2).getLastReason()).isEqualTo(27_001);

        saved = rejected(insert(op(3, 3).setDeadlineMs(now + 1)), 0);
        loop.tick();
        assertThat(row(3).getStatus()).as("没过截止发的是扣款，不是中止").isEqualTo(OP_REJECTED);
        assertThat(sent).containsExactly(AssetRpc.ABORT_DEBIT, AssetRpc.ABORT_DEBIT, AssetRpc.DEBIT);
    }

    @Test
    void 部分到账单列一档_存档_答复_此前记下的原因任何一处说部分都算() throws Exception {
        reply = Delivery.answered(answer(AssetOutcome.ASSET_OUTCOME_APPLIED));
        saved = applied(insert(op(1, 4)), true, ByteString.EMPTY);
        loop.tick();
        saved = applied(insert(op(2, 4).setLastReason(REASON_PARTIAL)), false, ByteString.EMPTY);
        loop.tick();
        reply = Delivery.answered(answer(AssetOutcome.ASSET_OUTCOME_APPLIED).toBuilder().setPartial(true).build());
        saved = applied(insert(op(3, 4)), false, ByteString.EMPTY);
        loop.tick();
        for (long opId = 1; opId <= 3; opId++) {
            assertThat(row(opId).getStatus()).as("op %s", opId).isEqualTo(OP_PARTIAL);
            assertThat(row(opId).getLastReason()).as("op %s", opId).isEqualTo(REASON_PARTIAL);
        }
        assertThat(count("game.trade.assetop.partial", "stream", "trade_credit")).isEqualTo(3);
    }

    @Test
    void 扣走的是具体一件装备而存档没给原件_不算证据() throws Exception {
        saved = applied(insert(op(1, 3).setPayload(AssetBundle.newBuilder().addItemUuids(77).build().toByteString())), false, ByteString.EMPTY);
        reply = Delivery.answered(answer(AssetOutcome.ASSET_OUTCOME_APPLIED));
        loop.tick();
        assertThat(row(1).getStatus()).isEqualTo(OP_PENDING);
    }

    // ================================================================ 没有结论

    @Test
    void 确实离线又投满次数才停放半小时_换节点或重连中的照常退避() throws Exception {
        insert(op(1, 3).setAttempts(TradeAssetOpLoop.PARK_AFTER_ATTEMPTS));
        insert(op(2, 3).setAttempts(TradeAssetOpLoop.PARK_AFTER_ATTEMPTS - 1));
        loop.tick();
        assertThat(row(1).getNextAttemptMs() - now).isBetween((long) (TradeAssetOpLoop.PARK_MS * 0.8), (long) (TradeAssetOpLoop.PARK_MS * 1.2));
        assertThat(row(2).getNextAttemptMs() - now).isBetween(12_800L, 19_200L);
        assertThat(row(1).getLastSendMs()).as("一直没发出去").isEqualTo(now - 1_000);

        reply = new Delivery(answer(AssetOutcome.ASSET_OUTCOME_NOT_HERE), true, false, null);
        insert(op(3, 3).setAttempts(40));
        loop.tick();
        assertThat(row(3).getNextAttemptMs() - now).isLessThanOrEqualTo((long) (TradeAssetOpLoop.MAX_BACKOFF_MS * 1.2));
    }

    @Test
    void 结局前后矛盾或不认识_不终结_一分钟后再来并计数() throws Exception {
        saved = applied(insert(op(1, 3)), false, ByteString.EMPTY);
        reply = Delivery.answered(answer(AssetOutcome.ASSET_OUTCOME_REJECTED));
        loop.tick();
        insert(op(2, 3));
        reply = Delivery.failed(new ReliableAssetDelivery.OutcomeFlipException());
        loop.tick();
        insert(op(3, 3));
        reply = Delivery.answered(answer(AssetOutcome.ASSET_OUTCOME_UNKNOWN));
        loop.tick();
        for (long opId = 1; opId <= 3; opId++) {
            assertThat(row(opId).getStatus()).as("op %s", opId).isEqualTo(OP_PENDING);
            assertThat(row(opId).getNextAttemptMs()).as("op %s", opId).isEqualTo(now + TradeAssetOpLoop.MAX_BACKOFF_MS);
            assertThat(row(opId).getLastSendMs()).as("op %s", opId).isEqualTo(now);
        }
        assertThat(count("game.trade.assetop.outcome.flip", "stream", "trade_debit")).isEqualTo(2);
        assertThat(count("game.trade.assetop.unknown", "stream", "trade_debit")).isEqualTo(1);
    }

    @Test
    void 流号不认识或载荷坏了就不投_推后一小时_算要人看() throws Exception {
        insert(op(1, 9));
        insert(op(2, 3).setPayload(ByteString.EMPTY));
        insert(op(3, 3).setPayload(ByteString.copyFrom(new byte[] {(byte) 0xff, 1, 2})));
        loop.tick();
        for (long opId = 1; opId <= 3; opId++) {
            assertThat(row(opId).getNextAttemptMs()).as("op %s", opId).isEqualTo(now + TradeAssetOpLoop.POISON_DELAY_MS);
            assertThat(row(opId).getLastSendMs()).as("op %s", opId).isEqualTo(now - 1_000);
        }
        assertThat(sent).isEmpty();
        assertThat(meters.get("game.trade.assetop.poison").counter().count()).isEqualTo(3);
        loop.refreshPending();
        assertThat(pending("rows", "trade_debit", PendingClass.ALERT)).isEqualTo(2);
        assertThat(pending("rows", "trade_debit", PendingClass.ONLINE_RETRY)).isZero();
    }

    @Test
    void 一条出错只放着等租约到期_同一拍的别人照做() throws Exception {
        insert(op(1, 3).setPlayerId(12));
        saved = applied(insert(op(2, 3)), false, ByteString.EMPTY);
        reply = Delivery.answered(answer(AssetOutcome.ASSET_OUTCOME_APPLIED));
        doThrow(new IllegalStateException("broken archive")).when(ledger).read(12);
        loop.tick();
        assertThat(row(1).getStatus()).isEqualTo(OP_PENDING);
        assertThat(row(1).getLeaseUntilMs()).isGreaterThan(now);
        assertThat(row(2).getStatus()).isEqualTo(OP_APPLIED);
        assertThat(count("game.trade.assetop.store.errors", "op", "settle")).isEqualTo(1);
    }

    // ================================================================ 落地唤醒与关停

    @Test
    void 玩家落地立刻投他停放中的指令_不碰别人的_关停后不再领() throws Exception {
        long parked = now + TradeAssetOpLoop.PARK_MS;
        saved = applied(insert(op(1, 4).setAttempts(9).setNextAttemptMs(parked)), false, ByteString.EMPTY);
        insert(op(2, 4).setPlayerId(12).setNextAttemptMs(parked));
        reply = Delivery.answered(answer(AssetOutcome.ASSET_OUTCOME_APPLIED));
        assertThat(loop.wakePlayer(PLAYER, Deadline.after(TradeAssetOpLoop.ROW_MS / 2))).as("剩余时间不够做完一条就不开始").isZero();
        assertThat(loop.wakePlayer(PLAYER, Deadline.after(10_000))).isEqualTo(1);
        assertThat(row(1).getStatus()).isEqualTo(OP_APPLIED);
        assertThat(row(2).getStatus()).isEqualTo(OP_PENDING);

        loop.close();
        assertThat(loop.wakePlayer(12, Deadline.after(10_000))).isZero();
        assertThat(row(2).getLeaseUntilMs()).isZero();
    }

    // ================================================================ 自动放弃

    @Test
    void 半年没扣到又证实scene从没见过才放弃_合同按没扣到往下走() throws Exception {
        insert(old(1));
        insert(old(2).setTxType(CommerceRules.TX_PAYMENT_REVERSAL));
        insert(old(3).setStream(4));
        insert(old(4).setCreatedMs(now - TradeAssetOpLoop.ABANDON_AFTER_MS));
        loop.abandonRound();
        assertThat(row(1).getStatus()).isEqualTo(OP_ABANDONED);
        assertThat(row(1).getDurable()).as("没有 scene 的答复，对账要分得清").isFalse();
        assertThat(db.store.get(CONTRACT).getUpdatedMs()).isEqualTo(now);
        assertThat(count("game.trade.assetop.abandoned", "stream", "trade_debit")).isEqualTo(1);
        for (long opId = 2; opId <= 4; opId++) {
            assertThat(row(opId).getStatus()).as("官方扣回、发放、没到半年的都不是候选 op %s", opId).isEqualTo(OP_PENDING);
        }
        assertThat(sent).isEmpty();
    }

    @Test
    void 证据缺一样就不放弃_租约还回去_次数与时刻不动() throws Exception {
        record Missing(String reason, Ownership ownership, Read saved, long lastSendMs) {
        }
        long quiet = now - TradeAssetOpLoop.ABANDON_QUIET_MS;
        long opId = 0;
        for (var missing : List.of(
                new Missing("not_candidate", Ownership.RELEASED, NEVER_SEEN, 0),
                new Missing("located", Ownership.HELD, NEVER_SEEN, quiet),
                new Missing("ledger_unknown", Ownership.MISSING, NEVER_SEEN, quiet),
                new Missing("ledger_error", Ownership.UNKNOWN, NEVER_SEEN, quiet),
                new Missing("recent", Ownership.RELEASED, NEVER_SEEN, quiet + 1),
                new Missing("ledger_error", Ownership.RELEASED, new Read.Failed("timeout", null), quiet),
                new Missing("ledger_unknown", Ownership.RELEASED, new Read.Absent(), quiet))) {
            insert(old(++opId).setLastSendMs(missing.lastSendMs()).setAttempts(7).setNextAttemptMs(now + 5));
            ownership = missing.ownership();
            saved = missing.saved();
            double before = count("game.trade.assetop.abandon.skipped", "reason", missing.reason());
            loop.abandonRound();
            var kept = row(opId);
            assertThat(kept.getStatus()).as(missing.reason()).isEqualTo(OP_PENDING);
            assertThat(kept.getLeaseUntilMs()).as(missing.reason()).isZero();
            assertThat(kept.getAttempts()).as(missing.reason()).isEqualTo(7);
            assertThat(kept.getNextAttemptMs()).as(missing.reason()).isEqualTo(now + 5);
            assertThat(count("game.trade.assetop.abandon.skipped", "reason", missing.reason())).as(missing.reason()).isEqualTo(before + 1);
            db.update("DELETE FROM trade_asset_op");
        }
    }

    @Test
    void 放弃前发现存档里已有结论就按结论终结_别人领着的跳过() throws Exception {
        saved = applied(insert(old(1)), false, ByteString.EMPTY);
        insert(old(2).setLeaseUntilMs(now));
        loop.abandonRound();
        assertThat(row(1).getStatus()).isEqualTo(OP_APPLIED);
        assertThat(row(2).getStatus()).isEqualTo(OP_PENDING);
        assertThat(count("game.trade.assetop.abandon.skipped", "reason", "ledger_seen")).isEqualTo(1);
        assertThat(count("game.trade.assetop.abandon.skipped", "reason", "lease_lost")).isEqualTo(1);
    }

    // ================================================================ 清理与未决读数

    @Test
    void 清理轮删掉过期的终态行并计数_未决按流与原因分开报() throws Exception {
        long expired = now - TradeAssetOpLoop.CLEANUP_KEEP_MS - 1;
        insert(op(1, 3).setStatus(OP_APPLIED).setBusinessConsumed(true).setNextAttemptMs(expired));
        insert(op(2, 3).setStatus(OP_APPLIED).setBusinessConsumed(true).setNextAttemptMs(expired + 1));
        insert(op(3, 3).setCreatedMs(now - 90_000));
        insert(op(4, 3).setCreatedMs(now - 5_000));
        loop.cleanupRound();
        loop.refreshPending();
        assertThat(ops(db.store, "1=1 ORDER BY op_id")).extracting(TradeAssetOpRow::getOpId).containsExactly(2L, 3L, 4L);
        assertThat(meters.get("game.trade.assetop.cleanup.deleted").counter().count()).isEqualTo(1);
        assertThat(pending("oldest.age.seconds", "trade_debit", PendingClass.ONLINE_RETRY)).isEqualTo(90);
        assertThat(pending("rows", "trade_debit", PendingClass.ONLINE_RETRY)).isEqualTo(2);
        assertThat(pending("rows", "trade_credit", PendingClass.ONLINE_RETRY)).isZero();

        loop.tick(); // 玩家不在线，两条都没发出去
        loop.refreshPending();
        assertThat(pending("rows", "trade_debit", PendingClass.ONLINE_RETRY)).as("清空的一类归零，不停在旧值上").isZero();
        assertThat(pending("oldest.age.seconds", "trade_debit", PendingClass.ONLINE_RETRY)).isZero();
        assertThat(pending("rows", "trade_debit", PendingClass.OFFLINE)).isEqualTo(2);
    }

    // ================================================================ 夹具

    private static TradeAssetOpRow.Builder op(long opId, int stream) {
        return TradeAssetOpRow.newBuilder().setOpId(opId).setPlayerId(PLAYER).setStream(stream).setStreamEpoch(EPOCH).setSeq(opId)
                .setStatus(OP_PENDING).setTxType(stream).setRefKind(2).setRefId(CONTRACT).setPayload(GOLD.toByteString());
    }

    /** 半年多以前建的扣款，早就没有在途请求了。 */
    private TradeAssetOpRow.Builder old(long opId) {
        return op(opId, 3).setCreatedMs(now - TradeAssetOpLoop.ABANDON_AFTER_MS - 1).setLastSendMs(now - TradeAssetOpLoop.ABANDON_QUIET_MS);
    }

    /** 没写的时刻补上：一秒前建的，现在到期。 */
    private TradeAssetOpRow insert(TradeAssetOpRow.Builder op) throws SQLException {
        if (op.getCreatedMs() == 0) {
            op.setCreatedMs(now - 1_000).setLastSendMs(now - 1_000);
        }
        if (op.getNextAttemptMs() == 0) {
            op.setNextAttemptMs(now);
        }
        var row = op.build();
        db.insert("trade_asset_op", row);
        return row;
    }

    private TradeAssetOpRow row(long opId) throws SQLException {
        return ops(db.store, "op_id=?", opId).getFirst();
    }

    private double count(String name, String tag, String value) {
        return meters.get(name).tag(tag, value).counter().count();
    }

    private double pending(String reading, String stream, PendingClass pendingClass) {
        return meters.get("game.trade.assetop.pending." + reading).tag("stream", stream).tag("class", pendingClass.label()).gauge().value();
    }

    private static AssetOpResponse answer(AssetOutcome outcome) {
        return AssetOpResponse.newBuilder().setOutcome(outcome).build();
    }

    static Read applied(TradeAssetOpRow op, boolean partial, ByteString snapshot) throws Exception {
        var stream = AssetOpStreamLedgerState.newBuilder();
        if (partial) {
            stream.addPartialSeqs(op.getSeq());
        }
        return ledgerWith(stream, op, true, snapshot);
    }

    /** 原因 0 = 中止时占的位。 */
    static Read rejected(TradeAssetOpRow op, int reason) throws Exception {
        var stream = AssetOpStreamLedgerState.newBuilder();
        if (reason != 0) {
            stream.addRejections(AssetOpRejectionState.newBuilder().setSeq(op.getSeq()).setReasonTipId(reason));
        }
        return ledgerWith(stream, op, false, ByteString.EMPTY);
    }

    /** 玩家已落盘的账本，里面只记着这一条。 */
    private static Read ledgerWith(AssetOpStreamLedgerState.Builder stream, TradeAssetOpRow op, boolean applied, ByteString snapshot)
            throws Exception {
        long bit = 1L << (op.getSeq() - 1);
        stream.setStream(op.getStream()).setStreamEpoch(op.getStreamEpoch()).setMaxSeq(op.getSeq())
                .addReceipts(AssetOpReceiptState.newBuilder().setSeq(op.getSeq()).setCorrelationId(op.getOpId()).setSnapshotProto(snapshot)
                        .setRequestDigest(AssetOpSignatures.requestDigest(TradeAssetOpLoop.request(op))));
        for (int word = 0; word < AssetLedgerRules.WINDOW_WORDS; word++) {
            stream.addSeenBits(word == 0 ? bit : 0).addAppliedBits(word == 0 && applied ? bit : 0);
        }
        var persisted = PersistedAssetLedger.restore(AssetOpLedgerState.newBuilder().addStreams(stream).build());
        assertThat(persisted.invalidReason()).isNull();
        return new Read.Loaded(persisted);
    }
}
