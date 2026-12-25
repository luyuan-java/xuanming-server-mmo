package com.game.trade.commerce;

import static com.game.trade.commerce.TradeH2.ops;
import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.deadline.Deadline;
import com.game.proto.AssetBundle;
import com.game.proto.CurrencyAmount;
import com.game.proto.trade.CreateConsignmentRequest;
import com.game.proto.trade.ManualContractMode;
import com.game.proto.trade.ManualContractVerdict;
import com.game.proto.trade.ResolveManualContractRequest;
import com.game.proto.trade.TradeAssetSelection;
import com.game.proto.trade.TradeCommerceLeg;
import com.game.proto.trade.TradeCommerceWorkflow;
import com.game.proto.trade.TradeRoleIdentity;
import com.game.trade.store.pb.TradeAssetOpRow;
import com.game.trade.store.pb.TradeCommerceRow;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 托管扣款还没有结局时撤单、只扣到一部分时转人工（H2 上跑真 SQL）。 */
class CommerceEscrowTest {

    private final TradeH2 db = new TradeH2();
    private final long now = db.clock.get();
    private final CommerceEngine engine = new CommerceEngine(db.store, new AtomicLong(1_000)::incrementAndGet,
            new CommerceRules.Policy(Set.of(10), Set.of(), Set.of(1), false, List.of()), db.clock::get);

    @BeforeEach
    void players() throws SQLException {
        db.player(11);
        db.player(21);
    }

    @AfterEach
    void close() throws SQLException {
        db.close();
    }

    @Test
    void 托管还没扣到就撤单_扣款当场截止_没扣到便直接取消() throws Exception {
        long id = consignInEscrow();
        assertThat(engine.mutate(11, id, "cancel", deadline()).getStatus()).isEqualTo(CommerceRules.CANCEL_PENDING);
        assertThat(ops(db.store, "ref_id=?", id)).singleElement().satisfies(op ->
                assertThat(op.getDeadlineMs()).as("投递从此改发中止").isEqualTo(now));

        db.update("UPDATE trade_asset_op SET status=?,durable=1 WHERE ref_id=?", CommerceStore.OP_ABORTED, id);
        engine.advance(db.store.get(id), deadline());
        assertThat(db.store.get(id).getStatus()).isEqualTo(CommerceRules.CANCELLED);
        assertThat(ops(db.store, "ref_id=?", id)).as("什么都没扣到，也就没有要退的").hasSize(1);
    }

    @Test
    void 撤单时其实已经扣到_收下再原样退回才算取消() throws Exception {
        long id = consignInEscrow();
        engine.mutate(11, id, "cancel", deadline());
        db.update("UPDATE trade_asset_op SET status=?,durable=1 WHERE ref_id=?", CommerceStore.OP_APPLIED, id);
        engine.advance(db.store.get(id), deadline());
        assertThat(db.store.get(id).getStatus()).isEqualTo(CommerceRules.CANCEL_PENDING);
        assertThat(ops(db.store, "ref_id=? AND stream=4", id)).singleElement().satisfies(back -> {
            assertThat(back.getPlayerId()).isEqualTo(11);
            assertThat(back.getPayload()).isEqualTo(ops(db.store, "ref_id=? AND stream=3", id).getFirst().getPayload());
        });

        db.update("UPDATE trade_asset_op SET status=?,durable=1 WHERE ref_id=? AND stream=4", CommerceStore.OP_APPLIED, id);
        engine.advance(db.store.get(id), deadline());
        assertThat(db.store.get(id).getStatus()).isEqualTo(CommerceRules.CANCELLED);
    }

    @Test
    void 一方只扣到一部分就转人工_另一方没扣到的截止_腿上不记结局_只能用partial处理() throws Exception {
        db.insert("trade_commerce", TradeCommerceRow.newBuilder().setCommerceId(100).setRequestKey("face-to-face").setKind(2)
                .setStatus(CommerceRules.ESCROWING).setSellerPlayerId(11).setBuyerPlayerId(21).setExpiresMs(now + 60_000).setVersion(2)
                .setWorkflowProto(TradeCommerceWorkflow.newBuilder().setStage("escrow").setSellerIdentity(identity(11)).setBuyerIdentity(identity(21))
                        .addLegs(debit("seller_debit", 11, 1)).addLegs(debit("buyer_debit", 21, 2)).build().toByteString())
                .build());
        db.insert("trade_asset_op", escrowOp(1, 11, CommerceStore.OP_PARTIAL));
        db.insert("trade_asset_op", escrowOp(2, 21, CommerceStore.OP_PENDING));

        var row = engine.advance(db.store.get(100), deadline());
        assertThat(row.getStatus()).isEqualTo(CommerceRules.MANUAL);
        var workflow = CommerceEngine.workflow(row);
        assertThat(workflow.getQuarantine().getReason()).isEqualTo(CommerceRules.MANUAL_REASON_APPLIED_PARTIAL);
        assertThat(workflow.getLegsList()).extracting(TradeCommerceLeg::getOutcome).containsExactly(0, 0);
        assertThat(ops(db.store, "op_id=2")).extracting(TradeAssetOpRow::getDeadlineMs).containsExactly(now);

        var manual = new ManualContractService(db.store, new ManualContractService.SqlRoleFactReader(db.source), null, db.clock::get, "test");
        var refused = manual.resolve(ResolveManualContractRequest.newBuilder().setCommerceId(100)
                .setMode(ManualContractMode.MANUAL_CONTRACT_MODE_DRY_RUN).setAction("resume").setExpectVersion(row.getVersion())
                .setExpectTarget("test").setOperator("ops-alice").setReason("ticket 7").build(), deadline());
        assertThat(refused.getVerdict()).isEqualTo(ManualContractVerdict.MANUAL_CONTRACT_VERDICT_REFUSED);
        assertThat(refused.getRefusal()).contains("partial");
    }

    /** 11 号寄售 3 件，扣款已发出、还没有结局。 */
    private long consignInEscrow() throws SQLException {
        long id = engine.consignment(11, CreateConsignmentRequest.newBuilder().setClientRequestId("offer-request-1")
                .setAssets(TradeAssetSelection.newBuilder().putItems(10, 3)).setCurrencyType(1).setPrice(50).setDurationMs(60_000).build(),
                deadline()).getCommerceId();
        engine.advance(db.store.get(id), deadline());
        return id;
    }

    private static TradeRoleIdentity identity(long player) {
        return TradeRoleIdentity.newBuilder().setAccount("account-" + player).setOwnerRevision(1).build();
    }

    private static TradeCommerceLeg debit(String role, long player, long opId) {
        return TradeCommerceLeg.newBuilder().setRole(role).setPlayerId(player).setStream(3).setOpId(opId).setBundle(coins()).build();
    }

    private TradeAssetOpRow escrowOp(long opId, long player, int status) {
        return TradeAssetOpRow.newBuilder().setOpId(opId).setPlayerId(player).setStream(3).setStreamEpoch(1).setSeq(1).setStatus(status)
                .setRefKind(2).setRefId(100).setPayload(coins().toByteString()).setDeadlineMs(now + 60_000).setCreatedMs(now).build();
    }

    private static AssetBundle coins() {
        return AssetBundle.newBuilder().addCurrencies(CurrencyAmount.newBuilder().setCurrencyType(1).setAmount(50)).build();
    }

    private static Deadline deadline() {
        return Deadline.after(20_000);
    }
}
