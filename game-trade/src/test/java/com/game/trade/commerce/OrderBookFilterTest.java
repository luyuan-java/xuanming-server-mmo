package com.game.trade.commerce;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.game.common.deadline.Deadline;
import com.game.proto.AssetBundle;
import com.game.proto.ItemGrant;
import com.game.proto.trade.GetMarketDepthRequest;
import com.game.proto.trade.GetMarketDepthResponse;
import com.game.proto.trade.MarketDepthLevel;
import com.game.proto.trade.TradeCommerceLeg;
import com.game.proto.trade.TradeCommerceWorkflow;
import com.game.proto.trade.TradeMarketView;
import com.game.proto.trade.TradeRoleIdentity;
import com.game.trade.store.TradeTables;
import com.game.trade.store.pb.TradeCommerceRow;
import com.google.protobuf.ByteString;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** 聚宝斋材料盘口只收已托管订单（on_order_book 列、索引、撮合入口守卫、选单与深度 SQL 过滤）。 */
class OrderBookFilterTest {

    @Test
    void 合同表结构包含在盘标记列与扩展盘口索引() {
        String ddl = TradeTables.registry().createTableSql(TradeCommerceRow.class);
        assertThat(ddl).contains("`on_order_book`");
        assertThat(ddl).contains(
                "INDEX `idx_trade_commerce_3` (`kind`,`market_id`,`item_config_id`,`side`,`status`,`on_order_book`,`unit_price`,`commerce_id`)");
    }

    @Test
    void 在盘标记仅对kind4买卖单且market_open为真_其余阶段与损坏原件为假() {
        TradeCommerceRow openBuy = TradeCommerceRow.newBuilder()
                .setKind(4).setSide(1).setStatus(CommerceRules.ESCROWING)
                .setWorkflowProto(TradeCommerceWorkflow.newBuilder().setStage("market_open").build().toByteString())
                .build();
        TradeCommerceRow escrowingSell = openBuy.toBuilder()
                .setSide(2)
                .setWorkflowProto(TradeCommerceWorkflow.newBuilder().setStage("escrow").build().toByteString())
                .build();
        TradeCommerceRow matchChild = openBuy.toBuilder().setSide(0).build();
        TradeCommerceRow consignment = openBuy.toBuilder().setKind(3).build();
        TradeCommerceRow corrupt = openBuy.toBuilder()
                .setWorkflowProto(ByteString.copyFrom(new byte[] {(byte) 0xff})).build();

        assertThat(CommerceStore.computeOnOrderBook(openBuy)).isTrue();
        assertThat(CommerceStore.computeOnOrderBook(escrowingSell)).isFalse();
        assertThat(CommerceStore.computeOnOrderBook(matchChild)).isFalse();
        assertThat(CommerceStore.computeOnOrderBook(consignment)).isFalse();
        assertThat(CommerceStore.computeOnOrderBook(corrupt)).isFalse();
    }

    @Test
    void 托管中材料单不发起撮合_不发成交号也不抢盘口守卫锁() throws Exception {
        CommerceStore store = mock(CommerceStore.class);
        AtomicInteger idCalls = new AtomicInteger();
        CommerceEngine engine = new CommerceEngine(store, () -> {
            idCalls.incrementAndGet();
            return 9001L;
        }, new CommerceRules.Policy(Set.of(10), Set.of(), Set.of(1), false, List.of()), () -> 1_000_000L);
        CommerceMatching matching = new CommerceMatching(engine);

        TradeCommerceRow escrowingOrder = TradeCommerceRow.newBuilder()
                .setCommerceId(501L).setKind(4).setSide(1).setStatus(CommerceRules.ESCROWING)
                .setMarketId(1).setItemConfigId(10).setCurrencyType(1).setUnitPrice(100).setQuantity(5)
                .setOnOrderBook(false)
                .setWorkflowProto(TradeCommerceWorkflow.newBuilder().setStage("escrow").build().toByteString())
                .build();

        matching.match(escrowingOrder, Deadline.after(5_000));

        assertThat(idCalls.get()).isZero();
        verify(store, never()).transaction(any(), any());
    }

    @Test
    void 撮合选对手与深度都只看在盘的单_没托管好的低价单两边都看不见() throws Exception {
        try (var db = new TradeH2()) {
            TradeMarketView market = TradeMarketView.newBuilder().setMarketId(1).setItemConfigId(10).setCurrencyType(1).build();
            CommerceEngine engine = new CommerceEngine(db.store, new AtomicLong(9000)::incrementAndGet,
                    new CommerceRules.Policy(Set.of(10), Set.of(), Set.of(1), false, List.of(market)), db.clock::get);
            db.player(1);
            db.player(2);
            db.player(3);
            db.insert("trade_commerce", order(601, 1, 1, 100, 5, 0, "market_open"));
            db.insert("trade_commerce", order(602, 2, 2, 80, 5, 0, "escrow"));
            db.insert("trade_commerce", order(603, 3, 2, 90, 7, 4, "market_open"));

            CommerceClientService client = new CommerceClientService(engine, null);
            var depth = (GetMarketDepthResponse) client.depth(
                    GetMarketDepthRequest.newBuilder().setMarketId(1).setItemConfigId(10).setLimit(10).build(), Deadline.after(5_000));
            assertThat(depth.getBidsList()).extracting(MarketDepthLevel::getUnitPrice, MarketDepthLevel::getQuantity).containsExactly(tuple(100L, 5L));
            assertThat(depth.getAsksList()).extracting(MarketDepthLevel::getUnitPrice, MarketDepthLevel::getQuantity).containsExactly(tuple(90L, 3L));

            assertThat(new CommerceMatching(engine).match(db.store.get(601), Deadline.after(5_000))).isFalse();
            assertThat(db.store.list("side=0")).singleElement().satisfies(fill -> {
                assertThat(fill.getCounterpartyId()).isEqualTo(603);
                assertThat(fill.getQuantity()).isEqualTo(3);
                assertThat(fill.getUnitPrice()).as("后挂的 603 号更晚，按先挂的买价成交").isEqualTo(100);
            });
        }
    }

    private static TradeCommerceRow order(long id, long player, int side, long price, int quantity, int filled, String stage) {
        AssetBundle escrow = AssetBundle.newBuilder().addItems(ItemGrant.newBuilder().setConfigId(10).setCount(quantity)).build();
        return TradeCommerceRow.newBuilder()
                .setCommerceId(id).setRequestKey("order-" + id).setKind(4).setSide(side).setStatus(CommerceRules.ESCROWING)
                .setSellerPlayerId(player).setMarketId(1).setItemConfigId(10).setCurrencyType(1).setUnitPrice(price)
                .setQuantity(quantity).setFilledQuantity(filled).setCreatedMs(id).setUpdatedMs(id).setVersion(1)
                .setWorkflowProto(TradeCommerceWorkflow.newBuilder().setStage(stage)
                        .setSellerIdentity(TradeRoleIdentity.newBuilder().setAccount("account-" + player).setOwnerRevision(1))
                        .addLegs(TradeCommerceLeg.newBuilder().setRole("seller_debit").setPlayerId(player).setStream(3)
                                .setOpId(id * 10).setOutcome(2).setBundle(escrow))
                        .build().toByteString())
                .build();
    }
}
