package com.game.trade.commerce;

import static com.game.trade.commerce.CommerceStore.*;
import static com.game.trade.commerce.TradeH2.ops;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.game.api.proto.AssetOpResponse;
import com.game.api.proto.AssetOutcome;
import com.game.common.deadline.Deadline;
import com.game.common.sql.AuthorityConnection;
import com.game.common.workshard.WorkShard;
import com.game.discovery.asset.PendingClass;
import com.game.proto.trade.MarketDepthLevel;
import com.game.proto.trade.TradeAssetSelection;
import com.game.proto.trade.TradeCommerceWorkflow;
import com.game.proto.trade.TradeRoleIdentity;
import com.game.table.AssetErrorTip;
import com.game.trade.rules.TradeTips;
import com.game.trade.store.pb.TradeAssetOpRow;
import com.game.trade.store.pb.TradeCommerceRow;
import com.google.protobuf.ByteString;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.AdditionalAnswers;

/** 合同与资产指令的 SQL 语义，跑在 H2 上；锁等待与走哪条索引要真 TiDB，见 {@link CommerceTiDbTest}。 */
class CommerceStoreSqlTest {

    private static final WorkShard.SqlFilter ALL = WorkShard.SqlFilter.ALL;

    private final TradeH2 db = new TradeH2();
    private final long now = db.clock.get();

    @AfterEach
    void close() throws SQLException {
        db.close();
    }

    // ================================================================ 事务

    @Test
    void 撞死锁整笔从头重做只落一次_第二遍还撞就报错() throws SQLException {
        int[] runs = {0};
        db.store.transaction(deadline(), c -> {
            insert(c, "trade_commerce", contract(1, 3, 11, 0, now).build());
            if (++runs[0] == 1) {
                throw new SQLException("deadlock", "40001", 1213);
            }
            return null;
        });
        assertThat(runs[0]).isEqualTo(2);
        assertThat(db.count("SELECT COUNT(*) FROM trade_commerce")).isEqualTo(1);

        assertThatThrownBy(() -> db.store.transaction(deadline(), c -> {
            runs[0]++;
            throw new SQLException("deadlock", "40001", 1213);
        })).isInstanceOf(SQLException.class);
        assertThat(runs[0]).isEqualTo(4);
    }

    @Test
    void 提交时出的错不重做_不知道提交成功没有_除非受管连接说明确定没写() throws SQLException {
        int[] runs = {0};
        assertThatThrownBy(() -> new CommerceStore(failingCommit(new SQLException("write conflict", "HY000", 9007)))
                .transaction(deadline(), c -> ++runs[0])).isInstanceOf(CommerceStore.CommitOutcomeUnknownException.class);
        assertThat(runs[0]).isEqualTo(1);

        var aborted = new SQLTransientConnectionException("aborted before commit", AuthorityConnection.PRE_COMMIT_ABORTED_SQL_STATE, 0);
        assertThatThrownBy(() -> new CommerceStore(failingCommit(aborted)).transaction(deadline(), c -> ++runs[0])).isSameAs(aborted);
        assertThat(runs[0]).as("整笔重做过一遍").isEqualTo(3);
    }

    private DataSource failingCommit(SQLException failure) throws SQLException {
        DataSource flaky = mock(DataSource.class);
        when(flaky.getConnection()).thenAnswer(call -> {
            Connection failing = mock(Connection.class, AdditionalAnswers.delegatesTo(db.source.getConnection()));
            doThrow(failure).when(failing).commit();
            return failing;
        });
        return flaky;
    }

    @Test
    void 锁参与者_对方的角色没了回找不到对方_自己没了或谁被冻结回冲突() throws SQLException {
        db.player(11);
        assertLockRefused(TradeTips.COUNTERPARTY_UNKNOWN, 11, 12);
        assertLockRefused(CommerceRules.CONFLICT, 12, 11);
        db.player(12);
        db.update("UPDATE player SET trade_listing_id=900 WHERE player_id=12");
        assertLockRefused(CommerceRules.CONFLICT, 11, 12);
    }

    private void assertLockRefused(int tip, long me, long other) {
        assertThatThrownBy(() -> db.store.transaction(deadline(), c -> {
            lockAssetOwners(c, me, other);
            return null;
        })).isInstanceOfSatisfying(CommerceRules.Refusal.class, refusal -> assertThat(refusal.tip()).isEqualTo(tip));
    }

    // ================================================================ 合同

    @Test
    void 能推出来的列每次落行都现算() throws SQLException {
        db.insert("trade_commerce", contract(70, 4, 11, 12, 500).setSide(0).setStatus(CommerceRules.DELIVERING).build());
        var fill = db.store.get(70);
        assertThat(fill.getWorkShard()).isEqualTo(70 % WorkShard.SHARDS);
        assertThat(fill.getFillSettledMs()).as("没结案").isZero();
        assertThat(fill.getSellerHistoryMs()).isEqualTo(500);
        assertThat(fill.getBuyerHistoryMs()).isEqualTo(500);
        db.store.transaction(deadline(), c -> db.store.save(c, fill.toBuilder().setStatus(CommerceRules.SETTLED).setUpdatedMs(900)));
        assertThat(db.store.get(70).getFillSettledMs()).isEqualTo(900);

        db.insert("trade_commerce", contract(71, 3, 11, 0, 500).build());
        assertThat(db.store.get(71).getBuyerHistoryMs()).as("还没有买家").isZero();
    }

    @Test
    void 我的交易两侧合着翻页_同一毫秒的也不重不漏_不含官方订单与别人的() throws SQLException {
        db.insert("trade_commerce", contract(5, 3, 11, 0, 100).build());
        db.insert("trade_commerce", contract(3, 3, 21, 11, 100).build());
        db.insert("trade_commerce", contract(9, 2, 11, 21, 200).build());
        db.insert("trade_commerce", contract(1, 2, 21, 11, 200).build());
        db.insert("trade_commerce", contract(7, 1, 0, 11, 150).build());
        db.insert("trade_commerce", contract(4, 3, 21, 22, 150).build());

        var seen = new ArrayList<Long>();
        var last = TradeCommerceRow.getDefaultInstance();
        for (var page = db.store.history(11, 0, 0, 3); !page.isEmpty(); page = db.store.history(11, last.getCreatedMs(), last.getCommerceId(), 3)) {
            for (var row : page) {
                seen.add(row.getCommerceId());
            }
            last = page.getLast();
        }
        assertThat(seen).containsExactly(3L, 5L, 1L, 9L);
    }

    @Test
    void 到期扫描只取自己片里到点且没结束的() throws SQLException {
        db.insert("trade_commerce", contract(1, 3, 11, 0, 100).setUpdatedMs(now).build());
        db.insert("trade_commerce", contract(65, 3, 11, 0, 100).setUpdatedMs(now - 1).build());
        db.insert("trade_commerce", contract(2, 3, 11, 0, 100).setUpdatedMs(now).build());
        db.insert("trade_commerce", contract(129, 3, 11, 0, 100).setUpdatedMs(now + 1).build());
        db.insert("trade_commerce", contract(193, 3, 11, 0, 100).setUpdatedMs(now).setStatus(CommerceRules.MANUAL).build());
        var shardOne = WorkShard.shardColumnFilter(key -> key.equals(WorkShard.shardKey("trade_commerce", 1)), "trade_commerce", "work_shard");
        assertThat(db.store.due(now, 100, shardOne)).extracting(TradeCommerceRow::getCommerceId).containsExactly(65L, 1L);
        assertThat(db.store.due(now, 1, WorkShard.allShardsColumnFilter("work_shard"))).extracting(TradeCommerceRow::getCommerceId)
                .containsExactly(65L);
        assertThat(db.store.due(now, 100, WorkShard.SqlFilter.NONE)).isEmpty();
    }

    @Test
    void 隔离先把没扣到的托管截止_工作流解不开时原件一个字节不动() throws SQLException {
        var broken = ByteString.copyFrom(new byte[] {(byte) 0xff, 1, 2});
        db.insert("trade_commerce", contract(7, 3, 11, 0, 100).setVersion(4).setWorkflowProto(broken).build());
        db.insert("trade_asset_op", op(1, 11).setRefId(7).setStream(3).setDeadlineMs(now + 999_999).build());
        db.insert("trade_asset_op", op(2, 11).setRefId(7).setStream(4).build());
        db.insert("trade_asset_op", op(3, 11).setRefId(8).setStream(3).setDeadlineMs(now + 999_999).build());
        var seen = db.store.get(7);

        assertThat(db.store.quarantine(seen, "corrupt", "bad bytes", now, deadline())).isTrue();
        var row = db.store.get(7);
        assertThat(row.getStatus()).isEqualTo(CommerceRules.MANUAL);
        assertThat(row.getVersion()).isEqualTo(5);
        assertThat(row.getUpdatedMs()).isEqualTo(now);
        assertThat(row.getWorkflowProto()).isEqualTo(broken);
        assertThat(ops(db.store, "1=1 ORDER BY op_id")).extracting(TradeAssetOpRow::getDeadlineMs)
                .as("只截止这份合同还没扣到的扣款").containsExactly(now, 0L, now + 999_999);
        assertThat(db.store.quarantine(seen, "corrupt", "bad bytes", now, deadline())).as("版本已经变了").isFalse();
    }

    // ================================================================ 行情

    @Test
    void 盘口同价并档_至多五十档_最优价在前() throws SQLException {
        for (int price = 1; price <= CommerceStore.DEPTH_LEVELS + 5; price++) {
            db.insert("trade_commerce", ask(price, price, 10, 4).build());
        }
        db.insert("trade_commerce", ask(900, 1, 3, 0).build());
        db.insert("trade_commerce", ask(901, 1, 3, 0).setCurrencyType(2).build());
        var asks = db.store.marketDepth(1, 10, 1, deadline()).asks();
        assertThat(asks).hasSize(CommerceStore.DEPTH_LEVELS);
        assertThat(asks.getFirst()).isEqualTo(MarketDepthLevel.newBuilder().setUnitPrice(1).setQuantity(6 + 3).build());
        assertThat(asks.getLast().getUnitPrice()).isEqualTo(CommerceStore.DEPTH_LEVELS);
    }

    @Test
    void 参考价按结案时刻取_当天流出额按建立时刻取() throws SQLException {
        long week = ReferencePrice.DEFAULT_REFERENCE_WINDOW_MS;
        db.insert("trade_commerce", fill(1, 100, now - 2 * week, now - 1_000).build());
        db.insert("trade_commerce", fill(2, 900, now - 2 * week, now - week - 1).build());
        db.insert("trade_commerce", fill(3, 900, now - 1_000, now - 1_000).setStatus(CommerceRules.DELIVERING).build());
        var view = new ReferencePrice.SqlReader(db.source, week, 1).referencePrice(10, 1, now);
        assertThat(view.sampleCount()).isEqualTo(1);
        assertThat(view.medianUnitPrice()).isEqualTo(100);

        long dayStart = now - 10_000;
        db.insert("trade_commerce", gift(11, 11, 12, 30, dayStart).build());
        db.insert("trade_commerce", gift(12, 11, 12, 500, dayStart - 1).build());
        db.insert("trade_commerce", gift(13, 11, 12, 500, dayStart).setStatus(CommerceRules.CANCELLED).build());
        assertThat(new PlayerTradeGuard.SqlDailyTracker(db.source).dailyCurrencyOutflow(11, 1, dayStart)).isEqualTo(30);
    }

    // ================================================================ 资产指令

    @Test
    void 到期指令先取没怎么投过的_离线老行占不满一拍() throws SQLException {
        for (int i = 1; i <= 3; i++) {
            db.insert("trade_asset_op", op(i, 11).setAttempts(9).setNextAttemptMs(now - 100 + i).build());
        }
        db.insert("trade_asset_op", op(10, 12).setNextAttemptMs(now - 1).build());
        db.insert("trade_asset_op", op(11, 12).setAttempts(2).setNextAttemptMs(now).build());
        db.insert("trade_asset_op", op(12, 12).setNextAttemptMs(now + 1).build());
        db.insert("trade_asset_op", op(13, 12).setNextAttemptMs(now - 5).setLeaseUntilMs(now).build());
        db.insert("trade_asset_op", op(14, 12).setNextAttemptMs(now - 5).setStatus(OP_APPLIED).build());
        assertThat(db.store.pendingOps(now, 3, ALL)).extracting(OpKey::opId).containsExactly(10L, 11L, 1L);

        var shardOfTwelve = WorkShard.sqlFilter(key -> key.equals(WorkShard.shardKey("trade_op", 12)), "trade_op", "player_id");
        assertThat(db.store.pendingOps(now, 100, shardOfTwelve)).containsExactly(new OpKey(10, 12), new OpKey(11, 12));
        assertThat(db.store.pendingOpsOf(12, 32)).extracting(OpKey::opId).as("不看下次时刻，停放中的也在内").containsExactly(10L, 11L, 12L, 13L);
    }

    @Test
    void 领取认租约不认时刻_旧租约折进最后发送时刻_被接管后旧结果作废() throws SQLException {
        var key = new OpKey(1, 11);
        db.insert("trade_asset_op", op(1, 11).setNextAttemptMs(now + 1_800_000).setLastSendMs(now - 90_000).build());
        var first = db.store.claimOp(key, now, now + 10_000, 71, deadline());
        assertThat(first.getLastSendMs()).isEqualTo(now - 90_000);
        assertThat(db.store.claimOp(key, now + 10_000, now + 20_000, 72, deadline())).as("租约还没过").isNull();
        var second = db.store.claimOp(key, now + 10_001, now + 20_000, 72, deadline());
        assertThat(second.getLastSendMs()).as("上一个领取人可能在租约之内发出过").isEqualTo(now + 10_000);

        var retry = AssetOpResponse.newBuilder().setOutcome(AssetOutcome.ASSET_OUTCOME_RETRY).setReason(5).build();
        assertThat(db.store.rescheduleOp(first, now + 60_000, now + 10_002, true, retry, deadline())).isFalse();
        assertThat(db.store.rescheduleOp(second, now + 60_000, now + 10_002, false, retry, deadline())).isTrue();
        var row = ops(db.store, "op_id=1").getFirst();
        assertThat(row.getAttempts()).isEqualTo(1);
        assertThat(row.getLeaseUntilMs()).isZero();
        assertThat(row.getNextAttemptMs()).isEqualTo(now + 60_000);
        assertThat(row.getLastReason()).isEqualTo(5);
        assertThat(row.getLastSendMs()).as("这次没发出去").isEqualTo(now + 10_000);
    }

    @Test
    void 没有答复记成稍后再试_不冒充scene答过不知道() throws SQLException {
        var key = new OpKey(1, 11);
        db.insert("trade_asset_op", op(1, 11).build());
        db.store.rescheduleOp(db.store.claimOp(key, now, now + 1, 71, deadline()), now, now, true, null, deadline());
        assertThat(ops(db.store, "op_id=1").getFirst().getLastOutcome()).as("人工终结按 0 挑行").isEqualTo(AssetOutcome.ASSET_OUTCOME_RETRY_VALUE);
    }

    /** 「卡住了」只算在线重试：离线玩家的指令放多少天都正常，说不清结局的另有告警。判断次序同 Go audit_test.go。 */
    @Test
    void 未决指令按原因归类_离线的不算卡住_说不清结局的单列() throws SQLException {
        int notHere = AssetOutcome.ASSET_OUTCOME_NOT_HERE_VALUE;
        long day = 86_400_000;
        db.insert("trade_asset_op", op(1, 11).setCreatedMs(now - 5_000).build()); // 还没投过
        db.insert("trade_asset_op", answered(2, AssetOutcome.ASSET_OUTCOME_RETRY_VALUE, 0).setCreatedMs(now - 9_000).build());
        db.insert("trade_asset_op", answered(3, notHere, AssetErrorTip.asset_error.kAssetPlayerNotHere_VALUE) // scene 说人刚走
                .setCreatedMs(now - 7_000).build());
        db.insert("trade_asset_op", answered(4, notHere, 0).setCreatedMs(now - 90 * day).build());
        db.insert("trade_asset_op", answered(5, notHere, REASON_PARTIAL).setCreatedMs(now - day).build()); // 原因是粘着的
        db.insert("trade_asset_op", answered(6, AssetOutcome.ASSET_OUTCOME_UNKNOWN_VALUE, 0).setStream(4).setCreatedMs(now - 60_000).build());
        db.insert("trade_asset_op", answered(7, notHere, 0).setStream(4).setStatus(OP_REJECTED).build());
        assertThat(db.store.pendingByClass()).containsExactlyInAnyOrder(
                new PendingGroup(3, PendingClass.ONLINE_RETRY, 3, now - 9_000),
                new PendingGroup(3, PendingClass.OFFLINE, 2, now - 90 * day),
                new PendingGroup(4, PendingClass.ALERT, 1, now - 60_000));
    }

    @Test
    void 人工终结带回原件的也等scene释放收据_没带回的不等() throws SQLException {
        db.insert("trade_asset_op", op(1, 11).build());
        db.insert("trade_asset_op", op(2, 11).build());
        var original = ByteString.copyFromUtf8("original");
        assertThat(db.store.resolveOp(ops(db.store, "op_id=1").getFirst(), OP_APPLIED, original, "ops", "ticket 7", now, deadline())).isTrue();
        assertThat(db.store.resolveOp(ops(db.store, "op_id=2").getFirst(), OP_APPLIED, ByteString.EMPTY, "ops", "ticket 7", now, deadline()))
                .isTrue();
        assertThat(db.store.ackDue(0, 10, ALL)).extracting(TradeAssetOpRow::getOpId)
                .as("没人释放的话，他的原件总额会一直占着").containsExactly(1L);
        db.store.ackDone(new OpKey(1, 11), deadline());
        assertThat(db.store.ackDue(0, 10, ALL)).isEmpty();
    }

    @Test
    void 部分发放的原因记下之后不被后来的答复盖掉() throws SQLException {
        var key = new OpKey(1, 11);
        db.insert("trade_asset_op", op(1, 11).build());
        var partial = AssetOpResponse.newBuilder().setOutcome(AssetOutcome.ASSET_OUTCOME_APPLIED).setPartial(true).setReason(9).build();
        db.store.rescheduleOp(db.store.claimOp(key, now, now + 1, 71, deadline()), now, now, true, partial, deadline());
        var retry = AssetOpResponse.newBuilder().setOutcome(AssetOutcome.ASSET_OUTCOME_RETRY).setReason(5).build();
        db.store.rescheduleOp(db.store.claimOp(key, now, now + 1, 72, deadline()), now, now, true, retry, deadline());
        var row = ops(db.store, "op_id=1").getFirst();
        assertThat(row.getLastReason()).isEqualTo(CommerceStore.REASON_PARTIAL);
        assertThat(row.getLastSendMs()).isEqualTo(now);
        assertThat(row.getAttempts()).isEqualTo(2);
    }

    @Test
    void 只清过了保留期又没人再用的终态行() throws SQLException {
        long before = now;
        List<TradeAssetOpRow.Builder> removable = List.of(
                finished(1, OP_APPLIED), finished(2, OP_REJECTED), finished(3, OP_ABORTED), finished(4, OP_ABANDONED),
                finished(5, OP_APPLIED).setRefKind(0).setBusinessConsumed(false));
        List<TradeAssetOpRow.Builder> kept = List.of(
                finished(11, OP_APPLIED).setReceiptAckPending(true),
                finished(12, OP_APPLIED).setBusinessConsumed(false),
                finished(13, OP_PARTIAL),
                finished(14, OP_PENDING),
                finished(15, OP_APPLIED).setNextAttemptMs(before));
        for (var row : removable) {
            db.insert("trade_asset_op", row.build());
        }
        for (var row : kept) {
            db.insert("trade_asset_op", row.build());
        }
        assertThat(db.store.terminalOps(before, 100, ALL)).extracting(OpKey::opId).containsExactly(1L, 2L, 3L, 4L, 5L);
        for (var row : removable) {
            assertThat(db.store.deleteTerminalOp(new OpKey(row.getOpId(), 11), before, deadline())).as("op %s", row.getOpId()).isTrue();
        }
        for (var row : kept) {
            assertThat(db.store.deleteTerminalOp(new OpKey(row.getOpId(), 11), before, deadline())).as("op %s", row.getOpId()).isFalse();
        }
        assertThat(db.count("SELECT COUNT(*) FROM trade_asset_op")).isEqualTo(kept.size());
    }

    // ================================================================ 夹具

    private static TradeCommerceRow.Builder contract(long id, int kind, long seller, long buyer, long createdMs) {
        return TradeCommerceRow.newBuilder().setCommerceId(id).setRequestKey("request-" + id).setKind(kind).setStatus(CommerceRules.WAITING)
                .setSellerPlayerId(seller).setBuyerPlayerId(buyer).setCreatedMs(createdMs).setUpdatedMs(createdMs).setVersion(1)
                .setWorkflowProto(TradeCommerceWorkflow.newBuilder().setStage("open").build().toByteString());
    }

    /** 在盘的卖单。 */
    private static TradeCommerceRow.Builder ask(long id, long price, int quantity, int filled) {
        return contract(id, 4, 11, 0, id).setSide(2).setStatus(CommerceRules.ESCROWING).setMarketId(1).setItemConfigId(10).setCurrencyType(1)
                .setUnitPrice(price).setQuantity(quantity).setFilledQuantity(filled)
                .setWorkflowProto(TradeCommerceWorkflow.newBuilder().setStage("market_open").build().toByteString());
    }

    /** 市场成交子单，结案时刻 = 最后一次落行的时刻。 */
    private static TradeCommerceRow.Builder fill(long id, long price, long createdMs, long settledMs) {
        return contract(id, 4, 11, 12, createdMs).setSide(0).setStatus(CommerceRules.SETTLED).setItemConfigId(10).setCurrencyType(1)
                .setUnitPrice(price).setQuantity(1).setUpdatedMs(settledMs)
                .setWorkflowProto(TradeCommerceWorkflow.newBuilder().setStage("done")
                        .setSellerIdentity(TradeRoleIdentity.newBuilder().setAccount("account-11").setOwnerRevision(1))
                        .setBuyerIdentity(TradeRoleIdentity.newBuilder().setAccount("account-12").setOwnerRevision(1)).build().toByteString());
    }

    /** 当面交易：卖家给出这么多银两。 */
    private static TradeCommerceRow.Builder gift(long id, long seller, long buyer, long amount, long createdMs) {
        return contract(id, 2, seller, buyer, createdMs).setWorkflowProto(TradeCommerceWorkflow.newBuilder().setStage("confirm")
                .setSellerAssets(TradeAssetSelection.newBuilder().setCurrencyType(1).setCurrencyAmount(amount)).build().toByteString());
    }

    private static TradeAssetOpRow.Builder op(long opId, long player) {
        return TradeAssetOpRow.newBuilder().setOpId(opId).setPlayerId(player).setStream(3).setStreamEpoch(1).setSeq(opId).setStatus(OP_PENDING)
                .setRefKind(2).setRefId(900);
    }

    /** 投过几次还没有结论的指令。 */
    private static TradeAssetOpRow.Builder answered(long opId, int lastOutcome, int lastReason) {
        return op(opId, 11).setAttempts(9).setLastOutcome(lastOutcome).setLastReason(lastReason);
    }

    /** 一条早就终结、合同也已消费的指令。 */
    private TradeAssetOpRow.Builder finished(long opId, int status) {
        return op(opId, 11).setStatus(status).setBusinessConsumed(true).setNextAttemptMs(now - 1);
    }

    private static Deadline deadline() {
        return Deadline.after(20_000);
    }
}
