package com.game.trade.commerce;

import static com.game.trade.commerce.TradeH2.ops;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.game.api.proto.PlayerTradeCommand.Operation;
import com.game.api.proto.PlayerTradeCommand;
import com.game.api.proto.PlayerTradeReply;
import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.proto.AssetBundle;
import com.game.proto.ItemGrant;
import com.game.proto.trade.BuyRmbConsignmentRequest;
import com.game.proto.trade.CancelRmbConsignmentRequest;
import com.game.proto.trade.GetRmbConsignmentRequest;
import com.game.proto.trade.RmbConsignmentResponse;
import com.game.proto.trade.RmbConsignmentView;
import com.game.proto.trade.TradeCommerceLeg;
import com.game.proto.trade.TradeCommerceWorkflow;
import com.game.proto.trade.TradeRmbConsignmentWorkflow;
import com.game.table.LoginErrorTip;
import com.game.trade.store.pb.TradeAssetOpRow;
import com.game.trade.store.pb.TradeCommerceRow;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 人民币寄售付了款却发不了货、挂单没挂成时的几条出口：钱退给买家，角色或资产还给卖家，转人工的两边都看得见。 */
class RmbConsignmentRefundTest {

    private static final long LISTING = 7001;
    private static final String ORDER = "00000000-0000-0000-0000-000000000001";

    private final TradeH2 db = new TradeH2();
    private final long now = db.clock.get();
    private final ObjectMapper json = new ObjectMapper();
    private final PlayerTradeClient players = mock(PlayerTradeClient.class);
    private final RmbConsignmentClient mall = mock(RmbConsignmentClient.class);
    /** 角色目录按操作排队应答，最后一个一直重复；没排的就是目录不可用。 */
    private final Map<Operation, Deque<PlayerTradeReply>> directory = new EnumMap<>(Operation.class);
    private final List<Operation> asked = new ArrayList<>();
    private final CommerceEngine engine = new CommerceEngine(db.store, new AtomicLong(1_000)::incrementAndGet,
            new CommerceRules.Policy(Set.of(10), Set.of(), Set.of(0), false, List.of()), db.clock::get);
    private final RmbConsignmentService service = new RmbConsignmentService(engine, mall, players, Set.of(0));

    @BeforeEach
    void setUp() throws Exception {
        db.player(11);
        db.player(22);
        when(players.execute(any(PlayerTradeCommand.Builder.class), any())).thenAnswer(call -> {
            Operation operation = call.<PlayerTradeCommand.Builder>getArgument(0).getOperation();
            asked.add(operation);
            var queue = directory.get(operation);
            if (queue == null) {
                throw new IllegalStateException("role directory is down");
            }
            return queue.size() > 1 ? queue.poll() : queue.peek();
        });
        directory(Operation.PROFILE, reply("OK", "AVAILABLE"));
        page("deliveries/poll", null);
        page("returns/poll", null);
    }

    @AfterEach
    void close() throws SQLException {
        db.close();
    }

    @Test
    void 买的是角色而账号已满就不让付款_查不到就放行() throws Exception {
        contract("rmb_open", CommerceRules.WAITING, true, false);
        when(mall.call(eq("buy"), any(), any())).thenThrow(new OfficialMallClient.HttpFailure(409));
        var buy = BuyRmbConsignmentRequest.newBuilder().setListingId(LISTING).setClientRequestId("buy-request-1").build();

        directory(Operation.ROLE_SLOT, reply("OK", "FULL"));
        assertTip(LoginErrorTip.login_error.kLoginAccountPlayerFull_VALUE, () -> service.client("BuyRmbConsignment", session(22), buy, deadline()));
        verify(mall, never()).call(eq("buy"), any(), any());

        directory.remove(Operation.ROLE_SLOT);
        assertThatThrownBy(() -> service.client("BuyRmbConsignment", session(22), buy, deadline()))
                .as("放行之后才会问到商城").isInstanceOf(OfficialMallClient.HttpFailure.class);
    }

    @Test
    void 付款之后买家满位_先回报退款再把角色还给卖家() throws Exception {
        contract("rmb_open", CommerceRules.WAITING, true, false);
        directory(Operation.ROLE_SLOT, reply("OK", "FULL"));
        page("deliveries/poll", intent("account-22", 22));
        service.poll(deadline());
        assertThat(stage()).isEqualTo("rmb_refund");
        assertThat(row().getStatus()).isEqualTo(8);
        assertThat(asked).as("还没进交付，不必过户").doesNotContain(Operation.TRANSFER);

        step();
        verify(mall).httpReceipt(eq(ORDER), eq(LISTING), any(), eq("REFUND_PENDING"), any());
        assertThat(stage()).isEqualTo("rmb_character_return");
        directory(Operation.CANCEL, reply("OK", "UNLOCKED"));
        step();
        step();
        verify(mall).call(eq("returns/receipt"), any(), any());
        assertThat(row().getStatus()).isEqualTo(CommerceRules.CANCELLED);
    }

    @Test
    void 买卖同账号的付款意图只退款不发货() throws Exception {
        db.player(12, "account-11", 1);
        contract("rmb_open", CommerceRules.WAITING, false, false);
        page("deliveries/poll", intent("account-11", 12));
        service.poll(deadline());
        assertThat(stage()).isEqualTo("rmb_refund");
        assertThat(ops(db.store, "ref_id=? AND stream=4", LISTING)).isEmpty();
    }

    @Test
    void 过户被拒先撤掉冻结才退款_撤不掉就一直停在过户() throws Exception {
        contract("rmb_transfer", CommerceRules.DELIVERING, true, true);
        directory(Operation.TRANSFER, reply("FULL", ""));
        directory(Operation.CANCEL, reply("NOT_READY", ""));
        assertThatThrownBy(this::step).isInstanceOf(IllegalStateException.class);
        assertThat(stage()).as("冻结没撤成，过户还可能提交，不能退款").isEqualTo("rmb_transfer");

        directory(Operation.CANCEL, reply("OK", "UNLOCKED"));
        step();
        assertThat(stage()).isEqualTo("rmb_refund");
        assertThat(row().getStatus()).isEqualTo(8);
    }

    @Test
    void 过户回冲突其实早已提交_用原事务号拿回执照常完成() throws Exception {
        contract("rmb_transfer", CommerceRules.DELIVERING, true, true);
        db.transfer(11, "account-22", 2);
        directory(Operation.TRANSFER, reply("CONFLICT", ""), reply("OK", "TRANSFERRED", 2));
        directory(Operation.CANCEL, reply("OK", "TRANSFERRED"));
        step();
        assertThat(stage()).isEqualTo("rmb_receipt");

        contractStage("rmb_transfer", CommerceRules.DELIVERING);
        directory(Operation.TRANSFER, reply("CONFLICT", ""));
        assertTip(CommerceRules.CONFLICT, this::step);
        assertThat(stage()).as("重放还是被拒：不退款，等人看").isEqualTo("rmb_transfer");
    }

    @Test
    void 冻结到期还没成就撤掉_撤单先到目录的不再冻结() throws Exception {
        contract("rmb_freeze", CommerceRules.ESCROWING, true, false);
        directory(Operation.BEGIN, reply("CONFLICT", ""));
        assertTip(CommerceRules.CONFLICT, this::step);
        db.clock.set(now + 60_000);
        directory(Operation.CANCEL, reply("OK", "UNLOCKED"));
        asked.clear();
        step();
        assertThat(asked).containsExactly(Operation.CANCEL);
        assertThat(row().getStatus()).isEqualTo(CommerceRules.CANCELLED);

        db.clock.set(now);
        contractStage("rmb_freeze", CommerceRules.ESCROWING);
        directory(Operation.BEGIN, reply("OK", "UNLOCKED"));
        step();
        assertThat(row().getStatus()).isEqualTo(CommerceRules.CANCELLED);
    }

    @Test
    void 撤单只收买家付款之前的阶段_扣款当场截止_转了人工的不许改走() throws Exception {
        contract("rmb_escrow", CommerceRules.ESCROWING, false, false);
        assertTip(CommerceRules.MISSING, () -> cancel(22));
        var accepted = cancel(11).getListing();
        assertThat(accepted.getState()).isEqualTo("CANCEL_PENDING");
        assertThat(accepted.getPhase()).isEqualTo("CANCEL_PENDING");
        assertThat(row().getStatus()).isEqualTo(CommerceRules.CANCEL_PENDING);
        assertThat(ops(db.store, "ref_id=?", LISTING)).extracting(TradeAssetOpRow::getDeadlineMs).containsExactly(now);

        for (String stage : List.of("rmb_transfer", "rmb_deliver", "rmb_receipt", "rmb_refund", "manual")) {
            contractStage(stage, stage.equals("manual") ? CommerceRules.MANUAL : CommerceRules.DELIVERING);
            var before = row();
            assertTip(CommerceRules.CONFLICT, () -> cancel(11));
            assertThat(row()).as(stage).isEqualTo(before);
        }
        for (String stage : List.of("rmb_return", "rmb_character_return", "rmb_return_receipt", "done")) {
            contractStage(stage, stage.equals("done") ? CommerceRules.CANCELLED : CommerceRules.CANCEL_PENDING);
            var before = row();
            assertThat(cancel(11).getListing().getState()).isEqualTo("CANCEL_PENDING");
            assertThat(row()).as("%s 再撤一次照样成功，但合同不许变：退回凭证是它的摘要", stage).isEqualTo(before);
        }
    }

    @Test
    void 有人在付款时撤单请求留着_付成了由交付意图清掉() throws Exception {
        contract("rmb_open", CommerceRules.WAITING, false, false);
        cancel(11);
        when(mall.call(eq("cancel"), any(), any())).thenThrow(new OfficialMallClient.HttpFailure(409));
        step();
        assertThat(stage()).isEqualTo("rmb_open");
        assertThat(CommerceEngine.workflow(row()).getCancelRequested()).isTrue();
        assertThat(row().getStatus()).isEqualTo(CommerceRules.CANCEL_PENDING);

        page("deliveries/poll", intent("account-22", 22));
        service.poll(deadline());
        assertThat(stage()).isEqualTo("rmb_deliver");
        assertThat(CommerceEngine.workflow(row()).getCancelRequested()).isFalse();
        assertThat(asked).as("只有角色寄售才占买家的名额").doesNotContain(Operation.ROLE_SLOT);
    }

    @Test
    void 转了人工的合同回报商城_商城说在退的不碰人工合同() throws Exception {
        contract("rmb_open", CommerceRules.WAITING, false, false);
        page("deliveries/poll", intent("account-22", 22));
        service.poll(deadline());
        verify(mall, never()).httpReceipt(anyString(), anyLong(), any(), anyString(), any());

        contractStage("manual", CommerceRules.MANUAL);
        service.poll(deadline());
        verify(mall).httpReceipt(eq(ORDER), eq(LISTING), any(), eq("MANUAL"), any());

        page("deliveries/poll", null);
        page("returns/poll", returned());
        assertTip(CommerceRules.CONFLICT, () -> service.poll(deadline()));
        assertThat(stage()).isEqualTo("manual");
    }

    @Test
    void 商城说在退就开始还_已经在还的不重复写() throws Exception {
        contract("rmb_refund", 8, false, true);
        page("returns/poll", returned());
        service.poll(deadline());
        assertThat(stage()).isEqualTo("rmb_return");
        assertThat(row().getStatus()).isEqualTo(CommerceRules.CANCEL_PENDING);
        var returning = row();
        service.poll(deadline());
        assertThat(row()).isEqualTo(returning);
    }

    @Test
    void 还没上架的只给卖家自己看_阶段名与状态按两版共用的给客户端() throws Exception {
        contract("rmb_freeze", CommerceRules.ESCROWING, true, false);
        contractStage("rmb_confirm", CommerceRules.ESCROWING, w -> w.getRmbBuilder().clearRegisteredListing());
        assertTip(CommerceRules.MISSING, () -> get(22));
        assertThat(get(11).getListing().getState()).isEqualTo("ESCROWING");
        assertThat(get(11).getListing().getPhase()).isEqualTo("rmb_freezing");
        contractStage("rmb_character_return", CommerceRules.CANCEL_PENDING);
        assertThat(get(11).getListing().getState()).isEqualTo("CANCEL_PENDING");
        assertThat(get(11).getListing().getPhase()).isEqualTo("rmb_return");
        contractStage("done", CommerceRules.CANCELLED);
        assertThat(get(11).getListing().getState()).isEqualTo("RETURNED");
        assertThat(get(11).getListing().getPhase()).isEqualTo("rmb_returned");
    }

    /** 11 号卖出：角色寄售，或一件已经扣进托管的物品；{@code bound} 是已经绑好 22 号买家的付款意图。 */
    private void contract(String stage, int status, boolean character, boolean bound) throws SQLException {
        var rmb = TradeRmbConsignmentWorkflow.newBuilder().setSellerAccount("account-11").setSellerOwnerRevision(1)
                .setCharacterPlayerId(character ? 11 : 0).setAssetKind(character ? "CHARACTER" : "ITEMS").setTitle("寄售").setPriceFen(100)
                .setEscrowReference(Long.toString(LISTING)).setEscrowProof("a".repeat(64))
                .setRegisteredListing(RmbConsignmentView.newBuilder().setListingId(LISTING).setSellerPlayerId(11));
        if (bound) {
            rmb.setMallOrderId(ORDER).setBuyerAccount("account-22").setBuyerOwnerRevision(1).setTransferTxId(501);
        }
        var workflow = TradeCommerceWorkflow.newBuilder().setStage(stage).setRmb(rmb);
        if (!character) {
            var goods = AssetBundle.newBuilder().addItems(ItemGrant.newBuilder().setConfigId(10).setCount(1)).build();
            boolean pending = stage.equals("rmb_escrow");
            workflow.addLegs(TradeCommerceLeg.newBuilder().setRole("seller_debit").setPlayerId(11).setStream(3).setOpId(9001)
                    .setOutcome(pending ? 0 : 2).setBundle(goods));
            db.insert("trade_asset_op", TradeAssetOpRow.newBuilder().setOpId(9001).setPlayerId(11).setStream(3).setStreamEpoch(1).setSeq(1)
                    .setStatus(pending ? CommerceStore.OP_PENDING : CommerceStore.OP_APPLIED).setDurable(!pending).setRefKind(2).setRefId(LISTING)
                    .setPayload(goods.toByteString()).setDeadlineMs(now + 60_000).setCreatedMs(now).build());
        }
        db.insert("trade_commerce", TradeCommerceRow.newBuilder().setCommerceId(LISTING).setRequestKey("rmb-refund-fixture").setKind(6)
                .setStatus(status).setSellerPlayerId(11).setBuyerPlayerId(bound ? 22 : 0).setExpiresMs(now + 60_000).setVersion(1)
                .setCreatedMs(now).setUpdatedMs(now).setWorkflowProto(workflow.build().toByteString()).build());
    }

    private void contractStage(String stage, int status) throws SQLException {
        contractStage(stage, status, w -> { });
    }

    private void contractStage(String stage, int status, java.util.function.Consumer<TradeCommerceWorkflow.Builder> change) throws SQLException {
        var workflow = CommerceEngine.workflow(row()).setStage(stage);
        change.accept(workflow);
        db.update("UPDATE trade_commerce SET status=?,workflow_proto=? WHERE commerce_id=?", status, workflow.build().toByteArray(), LISTING);
    }

    private TradeCommerceRow row() throws SQLException {
        return db.store.get(LISTING);
    }

    private String stage() throws SQLException {
        return CommerceEngine.workflow(row()).getStage();
    }

    private void step() throws Exception {
        service.advance(row(), deadline());
    }

    private RmbConsignmentResponse cancel(long player) throws Exception {
        return (RmbConsignmentResponse) service.client("CancelRmbConsignment", session(player),
                CancelRmbConsignmentRequest.newBuilder().setListingId(LISTING).build(), deadline());
    }

    private RmbConsignmentResponse get(long player) throws Exception {
        return (RmbConsignmentResponse) service.client("GetRmbConsignment", session(player),
                GetRmbConsignmentRequest.newBuilder().setListingId(LISTING).build(), deadline());
    }

    private void directory(Operation operation, PlayerTradeReply... replies) {
        directory.put(operation, new ArrayDeque<>(List.of(replies)));
    }

    private static PlayerTradeReply reply(String code, String state) {
        return reply(code, state, 1);
    }

    private static PlayerTradeReply reply(String code, String state, long revision) {
        return PlayerTradeReply.newBuilder().setCode(code).setState(state).setOwnerRevision(revision).setHomeZone(1).build();
    }

    /** 商城的一页意图，{@code intent} 为 null 就是空页。 */
    private void page(String suffix, JsonNode intent) throws Exception {
        var page = json.createObjectNode();
        var entries = page.putArray("entries");
        if (intent != null) {
            var entry = entries.addObject();
            entry.set("intent", intent);
            entry.put("cursor", "");
        }
        when(mall.call(eq(suffix), any(), any())).thenReturn(page);
    }

    private JsonNode intent(String account, long buyer) {
        return json.createObjectNode().put("orderId", ORDER).put("buyerPlayerId", Long.toString(buyer)).put("buyerAccount", account)
                .put("buyerOwnerRevision", "1").put("listingId", Long.toString(LISTING)).put("escrowReference", Long.toString(LISTING))
                .put("escrowProof", "a".repeat(64)).put("amountFen", 100);
    }

    private JsonNode returned() {
        return json.createObjectNode().put("listingId", Long.toString(LISTING)).put("sellerPlayerId", "11").put("sellerAccount", "account-11")
                .put("escrowReference", Long.toString(LISTING)).put("escrowProof", "a".repeat(64));
    }

    private static SessionContext session(long player) {
        return SessionContext.newBuilder().setPlayerId(player).setAccount("account-" + player).setOwnerRevision(1).build();
    }

    private static void assertTip(int tip, org.assertj.core.api.ThrowableAssert.ThrowingCallable refused) {
        assertThatThrownBy(refused).isInstanceOfSatisfying(CommerceRules.Refusal.class, denied -> assertThat(denied.tip()).isEqualTo(tip));
    }

    private static Deadline deadline() {
        return Deadline.after(20_000);
    }
}
