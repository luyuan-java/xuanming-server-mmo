package com.game.trade.commerce;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

import com.game.common.deadline.Deadline;
import com.game.discovery.asset.ReliableAssetDelivery;
import com.game.player.store.asset.PersistedAssetLedgerReader;
import com.game.proto.AssetBundle;
import com.game.proto.trade.TradeCommerceLeg;
import com.game.proto.trade.TradeCommerceWorkflow;
import com.game.proto.trade.TradeRoleIdentity;
import com.game.trade.metrics.TradeMetrics;
import com.game.trade.store.pb.TradeCommerceRow;
import com.google.protobuf.ByteString;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.util.ConcurrentModificationException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;

/** 撮合与竞拍：哪张单坏了就只处理哪张（H2 上跑真 SQL；两条线程抢同一个市场要真 TiDB，见 {@link CommerceTiDbTest}）。 */
class CommerceMatchingTest {

    private static final CommerceRules.Policy POLICY = new CommerceRules.Policy(Set.of(10), Set.of(), Set.of(1), false, List.of());
    private static final ByteString UNREADABLE = ByteString.copyFrom(new byte[] {(byte) 0xff, 1, 2});

    @FunctionalInterface
    private interface Damage {
        void apply(TradeH2 db) throws SQLException;
    }

    // ================================================================ 盘口

    @Test
    void 最优对手单自己坏了就当场转人工移出盘口_吃单不动_下一次跟次优的成交() throws Exception {
        Map<String, Damage> damages = new LinkedHashMap<>();
        damages.put("工作流解不开", db -> db.update("UPDATE trade_commerce SET workflow_proto=? WHERE commerce_id=602", UNREADABLE));
        damages.put("缺原身份", db -> rewrite(db, 602, workflow(db, 602).clearSellerIdentity()));
        damages.put("缺扣出腿", db -> rewrite(db, 602, workflow(db, 602).clearLegs()));
        damages.put("原主已换", db -> db.transfer(2, "someone-else", 2));
        damages.put("角色已删", db -> db.update("DELETE FROM player WHERE player_id=2"));
        for (var damage : damages.entrySet()) {
            String what = damage.getKey();
            try (var db = market()) {
                db.insert("trade_commerce", order(602, 2, 2, 80).build());
                damage.getValue().apply(db);
                var matching = new CommerceMatching(engine(db, new AtomicLong(9_000)::incrementAndGet));
                var taker = db.store.get(601);

                assertThat(matching.match(taker, deadline())).as(what).isTrue();
                assertThat(db.store.get(602).getStatus()).as(what).isEqualTo(CommerceRules.MANUAL);
                assertThat(db.store.get(602).getOnOrderBook()).as(what).isFalse();
                assertThat(db.store.get(601)).as(what).isEqualTo(taker);
                assertThat(db.store.list("side=0")).as(what).isEmpty();

                assertThat(matching.match(taker, deadline())).as(what).isFalse();
                assertThat(db.store.list("side=0")).as(what).extracting(TradeCommerceRow::getCounterpartyId).containsExactly(603L);
            }
        }
    }

    @Test
    void 预读之后来了更优的对手单_不拿没锁过角色的成交_抛冲突下一拍重来() throws Exception {
        try (var db = market()) {
            // 成交号在预读之后、开事务之前取，正好在这个空当里挂出更低的卖价
            var matching = new CommerceMatching(engine(db, () -> {
                try {
                    db.insert("trade_commerce", order(602, 2, 2, 80).build());
                } catch (SQLException failure) {
                    throw new IllegalStateException(failure);
                }
                return 9_001;
            }));
            var taker = db.store.get(601);
            assertThatThrownBy(() -> matching.match(taker, deadline())).isInstanceOf(ConcurrentModificationException.class);
            assertThat(db.store.list("side=0 OR filled_quantity<>0")).isEmpty();
        }
    }

    @Test
    void 撮合没成不推迟吃单_拉回来下一拍再撮_单独计数() throws Exception {
        try (var db = market()) {
            long now = db.clock.get();
            db.update("UPDATE trade_commerce SET updated_ms=? WHERE commerce_id=603", now + 60_000);
            db.update("UPDATE player SET trade_listing_id=5 WHERE player_id=3"); // 对手的角色正挂着寄售，暂时冻结
            var meters = new SimpleMeterRegistry();
            try (var runtime = new CommerceRuntime(engine(db, new AtomicLong(9_000)::incrementAndGet), mock(ReliableAssetDelivery.class),
                    mock(PersistedAssetLedgerReader.class)).withEvents(new TradeMetrics(meters))) {
                runtime.tick(Deadline.after(10_000));
            }
            assertThat(db.store.get(601).getUpdatedMs()).as("推进刚把它排到一小时后").isEqualTo(now);
            assertThat(db.store.get(603).getStatus()).as("暂时冻结不算坏单").isEqualTo(CommerceRules.ESCROWING);
            assertThat(meters.get("game.trade.commerce.match.failures").tag("class", "role_conflict").counter().count()).isEqualTo(1);
            assertThat(meters.get("game.trade.commerce.row.failures").tag("class", "role_conflict").counter().count()).isZero();
        }
    }

    // ================================================================ 竞拍

    @Test
    void 拍品缺失_解不开_已换主就不可能接受出价_只退出价人的钱() throws Exception {
        Map<String, Damage> damages = new LinkedHashMap<>();
        damages.put("拍品不在", db -> db.update("DELETE FROM trade_commerce WHERE commerce_id=700"));
        damages.put("拍品解不开", db -> db.update("UPDATE trade_commerce SET workflow_proto=? WHERE commerce_id=700", UNREADABLE));
        damages.put("拍品换了主人", db -> db.transfer(2, "someone-else", 2));
        damages.put("好好的", db -> { });
        for (var damage : damages.entrySet()) {
            String what = damage.getKey();
            try (var db = auction()) {
                damage.getValue().apply(db);
                var lot = db.store.get(700);
                new CommerceMatching(engine(db, new AtomicLong(9_000)::incrementAndGet)).acceptBid(db.store.get(701), deadline());
                boolean accepted = what.equals("好好的");
                assertThat(stage(db, 701)).as(what).isEqualTo(accepted ? "bid_held" : "bid_refund");
                if (!accepted) {
                    assertThat(db.store.get(701).getStatus()).as(what).isEqualTo(CommerceRules.CANCEL_PENDING);
                    assertThat(db.store.get(700)).as("%s：拍品由它自己那一行处理", what).isEqualTo(lot);
                }
            }
        }
    }

    @Test
    void 预读拍品之后别人的出价先被接受_抛冲突马上重来_不当成出价无效() throws Exception {
        try (var db = auction()) {
            var store = spy(db.store);
            doAnswer(call -> {
                Object lot = call.callRealMethod();
                db.update("UPDATE trade_commerce SET buyer_player_id=3 WHERE commerce_id=700");
                return lot;
            }).when(store).get(700);
            var matching = new CommerceMatching(new CommerceEngine(store, () -> 9_001, POLICY, db.clock::get));
            var bid = db.store.get(701);
            assertThatThrownBy(() -> matching.acceptBid(bid, deadline())).isInstanceOf(ConcurrentModificationException.class);
            assertThat(stage(db, 701)).isEqualTo("bid_ready");
        }
    }

    // ================================================================ 夹具

    /** 601 出价 100 收，603 出价 90 卖。 */
    private static TradeH2 market() throws SQLException {
        var db = new TradeH2();
        for (long player = 1; player <= 3; player++) {
            db.player(player);
        }
        db.insert("trade_commerce", order(601, 1, 1, 100).build());
        db.insert("trade_commerce", order(603, 3, 2, 90).build());
        return db;
    }

    /** 拍品 700 底价 10，1 号出价 50 已扣到钱、等着接受。 */
    private static TradeH2 auction() throws SQLException {
        var db = new TradeH2();
        for (long player = 1; player <= 3; player++) {
            db.player(player);
        }
        long end = db.clock.get() + 60_000;
        db.insert("trade_commerce", row(700, 5, 2).setCurrencyType(1).setUnitPrice(10).setExpiresMs(end)
                .setWorkflowProto(held(2, "lot_open", "seller_debit").setMinimumIncrement(1).build().toByteString()).build());
        db.insert("trade_commerce", row(701, CommerceRules.BID_KIND, 1).setCurrencyType(1).setUnitPrice(50).setExpiresMs(end).setParentId(700)
                .setWorkflowProto(held(1, "bid_ready", "bid_debit").build().toByteString()).build());
        return db;
    }

    private static TradeCommerceRow.Builder order(long id, long player, int side, long price) {
        return row(id, 4, player).setSide(side).setMarketId(1).setItemConfigId(10).setCurrencyType(1).setUnitPrice(price).setQuantity(5)
                .setWorkflowProto(held(player, "market_open", "seller_debit").build().toByteString());
    }

    private static TradeCommerceRow.Builder row(long id, int kind, long owner) {
        return TradeCommerceRow.newBuilder().setCommerceId(id).setRequestKey("request-" + id).setKind(kind).setStatus(CommerceRules.ESCROWING)
                .setSellerPlayerId(owner).setCreatedMs(id).setUpdatedMs(id).setVersion(1);
    }

    /** 托管已经扣到的合同。 */
    private static TradeCommerceWorkflow.Builder held(long owner, String stage, String debitRole) {
        return TradeCommerceWorkflow.newBuilder().setStage(stage)
                .setSellerIdentity(TradeRoleIdentity.newBuilder().setAccount("account-" + owner).setOwnerRevision(1))
                .addLegs(TradeCommerceLeg.newBuilder().setRole(debitRole).setPlayerId(owner).setStream(3).setOpId(owner).setOutcome(2)
                        .setBundle(AssetBundle.getDefaultInstance()));
    }

    private static CommerceEngine engine(TradeH2 db, LongSupplier ids) {
        return new CommerceEngine(db.store, ids, POLICY, db.clock::get);
    }

    private static TradeCommerceWorkflow.Builder workflow(TradeH2 db, long id) throws SQLException {
        return CommerceEngine.workflow(db.store.get(id));
    }

    private static String stage(TradeH2 db, long id) throws SQLException {
        return workflow(db, id).getStage();
    }

    private static void rewrite(TradeH2 db, long id, TradeCommerceWorkflow.Builder workflow) throws SQLException {
        db.update("UPDATE trade_commerce SET workflow_proto=? WHERE commerce_id=?", workflow.build().toByteString(), id);
    }

    private static Deadline deadline() {
        return Deadline.after(20_000);
    }
}
