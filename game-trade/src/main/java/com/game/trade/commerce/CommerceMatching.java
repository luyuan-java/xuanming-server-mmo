package com.game.trade.commerce;

import static com.game.trade.commerce.CommerceRules.*;

import com.game.common.deadline.Deadline;
import com.game.proto.*;
import com.game.proto.trade.*;
import com.game.table.TradeErrorTip;
import com.game.trade.store.pb.TradeCommerceRow;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ConcurrentModificationException;

/**
 * 价格时间订单簿与最高价竞拍；guard 只串行化同一市场 / 拍品，裁决和待办同一个 SQL 提交。
 * 加锁次序与推进、过户一致：角色行 → guard → 合同行；锁内发现预读的东西变了抛 {@link ConcurrentModificationException}，下一拍重来。
 */
public final class CommerceMatching {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(CommerceMatching.class);
    private final CommerceEngine e;
    public CommerceMatching(CommerceEngine engine) {
        e = engine;
    }
    public TradeCommerceRow bid(long me, long lotId, PlaceAuctionBidRequest input, Deadline d) throws SQLException {
        var lot = e.get(me, lotId);
        // 拍品观察在前、原请求查询在后；并发推进最高价前原出价合同必已提交，不能套用下一笔加价门槛。
        var prior = e.priorRequest(me, input.getClientRequestId(), input, d);
        if (prior != null)
            return prior;
        var w = CommerceEngine.workflow(lot);
        if (lot.getKind() != 5 || !w.getStage().equals("lot_open") || lot.getExpiresMs() <= e.clock.getAsLong())
            throw new Refusal(TradeErrorTip.trade_error.kTradeAuctionEnded_VALUE);
        if (me == lot.getSellerPlayerId())
            throw new Refusal(SELF);
        if (input.getAmount() < lot.getUnitPrice() || input.getAmount() <= 0
            || w.getHighestBid() > 0
                && (w.getMinimumIncrement() > Long.MAX_VALUE - w.getHighestBid()
                    || input.getAmount() < w.getHighestBid() + w.getMinimumIncrement()))
            throw new Refusal(TradeErrorTip.trade_error.kTradeBidTooLow_VALUE);
        return e.create(me, input.getClientRequestId(), input,
            TradeCommerceRow.newBuilder()
                .setKind(BID_KIND)
                .setStatus(ESCROWING)
                .setSellerPlayerId(me)
                .setParentId(lotId)
                .setUnitPrice(input.getAmount())
                .setCurrencyType(lot.getCurrencyType())
                .setExpiresMs(lot.getExpiresMs()),
            TradeCommerceWorkflow.newBuilder()
                .setSellerAssets(TradeAssetSelection.newBuilder()
                        .setCurrencyType(lot.getCurrencyType())
                        .setCurrencyAmount(input.getAmount()))
                .setStage("bid_freeze"),
            d);
    }
    public void acceptBid(TradeCommerceRow candidate, Deadline d) throws SQLException {
        var observed = e.store.get(candidate.getParentId());
        long lotSeller = observed == null ? 0 : observed.getSellerPlayerId();
        long lotBuyer = observed == null ? 0 : observed.getBuyerPlayerId();
        e.store.transaction(d, c -> {
            CommerceStore.lockRoles(c, candidate.getSellerPlayerId(), lotSeller, lotBuyer);
            CommerceStore.lockAuctionGuard(c, candidate.getParentId());
            var lot = e.store.lock(c, candidate.getParentId());
            // 预读之后别人的出价被接受了。必须马上重来：按故障推迟十秒，临近截止的有效出价会被拖成退款
            if (lot != null && (lot.getSellerPlayerId() != lotSeller || lot.getBuyerPlayerId() != lotBuyer))
                throw new ConcurrentModificationException("lot changed while accepting a bid");
            var bid = e.store.lock(c, candidate.getCommerceId());
            var bw = CommerceEngine.workflow(bid);
            if (!bw.getStage().equals("bid_ready"))
                return null;
            CommerceStore.checkOwners(c, CommerceEngine.originalOwners(bid, bw));
            // 拍品缺失、解不开或已换主就不可能接受这条出价：只退出价人自己冻结的钱，拍品由它自己那一行转人工
            TradeCommerceWorkflow.Builder lw = null;
            String lotDefect = "lot missing";
            if (lot != null)
                try {
                    lw = CommerceEngine.workflow(lot);
                    CommerceStore.checkOwners(c, CommerceEngine.originalOwners(lot, lw));
                } catch (CommerceEngine.CorruptContract defect) {
                    lw = null;
                    lotDefect = defect.getMessage();
                }
            if (lw == null)
                log.error("bid refunded because its lot cannot accept bids bid_id={} lot_id={} reason={}",
                    Long.toUnsignedString(bid.getCommerceId()), Long.toUnsignedString(candidate.getParentId()), lotDefect);
            long now = CommerceStore.sqlNow(c);
            boolean eligible = lw != null && lw.getStage().equals("lot_open") && !lw.getCancelRequested() && lot.getExpiresMs() > now
                && bid.getUnitPrice() >= lot.getUnitPrice()
                && (lw.getHighestBid() == 0
                    || lw.getMinimumIncrement() <= Long.MAX_VALUE - lw.getHighestBid()
                        && bid.getUnitPrice() >= lw.getHighestBid() + lw.getMinimumIncrement());
            if (!eligible) {
                bw.setStage("bid_refund");
                e.store.save(c,
                    bid.toBuilder()
                        .setStatus(CANCEL_PENDING)
                        .setWorkflowProto(bw.build().toByteString())
                        .setUpdatedMs(e.clock.getAsLong()));
                return null;
            }
            if (lw.getWinningBidId() != 0) {
                var old = e.store.lock(c, lw.getWinningBidId());
                if (old == null)
                    throw new SQLException("最高价冻结合同不存在");
                TradeCommerceWorkflow.Builder ow;
                try {
                    ow = CommerceEngine.workflow(old);
                } catch (CommerceEngine.CorruptContract corrupted) {
                    // 坏的是原最高价，不是当前出价；当前出价截止后仍须能原币退款，不能隔离错对象。
                    throw new SQLException("原最高价冻结合同损坏", corrupted);
                }
                if (!ow.getStage().equals("bid_held"))
                    throw new SQLException("最高价冻结合同损坏");
                ow.setStage("bid_refund");
                e.store.save(c,
                    old.toBuilder()
                        .setStatus(CANCEL_PENDING)
                        .setWorkflowProto(ow.build().toByteString())
                        .setUpdatedMs(e.clock.getAsLong()));
            }
            lw.setHighestBid(bid.getUnitPrice())
                .setHighestBidder(bid.getSellerPlayerId())
                .setWinningBidId(bid.getCommerceId())
                .setBuyerIdentity(bw.getSellerIdentity())
                .setBuyerAssets(bw.getSellerAssets());
            bw.setStage("bid_held");
            e.store.save(c,
                lot.toBuilder()
                    .setBuyerPlayerId(bid.getSellerPlayerId())
                    .setWorkflowProto(lw.build().toByteString())
                    .setUpdatedMs(e.clock.getAsLong()));
            e.store.save(c, bid.toBuilder().setWorkflowProto(bw.build().toByteString()).setUpdatedMs(e.clock.getAsLong()));
            return null;
        });
    }
    /**
     * 让一张挂单吃一笔。回 true 表示价格最优的对手单自己坏了，这一次没有成交，只把它移出盘口转人工：
     * 它停在最优价上会挡住这件物品的整个盘口，而吃单没有任何问题，下一拍按新的最优价再撮。
     */
    public boolean match(TradeCommerceRow taker, Deadline d) throws SQLException {
        if (taker.getKind() != 4 || taker.getSide() == 0 || !taker.getOnOrderBook()
                || taker.getQuantity() == taker.getFilledQuantity())
            return false;
        var observed = e.store.read(c -> bestCounterparty(c, taker));
        if (observed == null)
            return false;
        long matchId = e.ids.getAsLong();
        long guard = ByteBuffer.wrap(CommerceEngine.sha(("market:" + taker.getMarketId() + ":" + taker.getItemConfigId() + ":"
            + taker.getCurrencyType()).getBytes(StandardCharsets.UTF_8)).toByteArray()).getLong() | Long.MIN_VALUE;
        String counterpartyDefect = e.store.transaction(d, c -> {
            CommerceStore.lockRoles(c, taker.getSellerPlayerId(), observed.getSellerPlayerId());
            CommerceStore.lockAuctionGuard(c, guard);
            var best = bestCounterparty(c, taker);
            if (best == null)
                return null;
            // 新的最优对手没锁过角色，不拿它成交，下一拍重来
            if (best.getCommerceId() != observed.getCommerceId())
                throw new ConcurrentModificationException("best counterparty changed");
            long other = best.getCommerceId();
            long first = Long.compareUnsigned(taker.getCommerceId(), other) < 0 ? taker.getCommerceId() : other,
                 second = first == other ? taker.getCommerceId() : other;
            var a = e.store.lock(c, first);
            var b = e.store.lock(c, second);
            var counterparty = first == other ? a : b;
            String defect = defectOf(c, counterparty);
            if (defect != null) {
                e.store.quarantineLocked(c, counterparty, MANUAL_REASON_BAD_COUNTERPARTY, defect, e.clock.getAsLong());
                return defect;
            }
            var aw = CommerceEngine.workflow(a);
            var bw = CommerceEngine.workflow(b);
            CommerceStore.checkOwners(c, counterparty == a ? CommerceEngine.originalOwners(b, bw) : CommerceEngine.originalOwners(a, aw));
            if (!aw.getStage().equals("market_open") || !bw.getStage().equals("market_open") || aw.getCancelRequested()
                || bw.getCancelRequested() || a.getFilledQuantity() >= a.getQuantity()
                || b.getFilledQuantity() >= b.getQuantity())
                return null;
            var buy = a.getSide() == 1 ? a : b;
            var sell = a.getSide() == 2 ? a : b;
            if (buy.getUnitPrice() < sell.getUnitPrice() || buy.getSellerPlayerId() == sell.getSellerPlayerId())
                return null;
            var maker = a.getCreatedMs() < b.getCreatedMs()
                    || a.getCreatedMs() == b.getCreatedMs()
                        && Long.compareUnsigned(a.getCommerceId(), b.getCommerceId()) < 0
                ? a
                : b;
            long unit = maker.getUnitPrice();
            int quantity =
                Math.min(buy.getQuantity() - buy.getFilledQuantity(), sell.getQuantity() - sell.getFilledQuantity());
            long now = CommerceStore.sqlNow(c);
            long dueNow = e.clock.getAsLong();
            var buyW = buy == a ? aw : bw;
            var sellW = sell == a ? aw : bw;
            // 单子被人工改绑过时，下单人已是新角色，当初托管的是谁只有扣出腿知道
            var buyDebit = leg(buyW, "seller_debit");
            var sellDebit = leg(sellW, "seller_debit");
            if (buyDebit == null || sellDebit == null)
                throw new CommerceEngine.CorruptContract("matched order is missing its escrow debit leg");
            long buyEscrowOwner = buyDebit.getPlayerId();
            long sellEscrowOwner = sellDebit.getPlayerId();
            var mw = TradeCommerceWorkflow.newBuilder().setStage("deliver");
            mw.setSellerIdentity(sellW.getSellerIdentity())
                .setBuyerIdentity(buyW.getSellerIdentity());
            addEscrowLeg(mw, "buyer_receive", buy.getSellerPlayerId(), sellEscrowOwner,
                AssetBundle.newBuilder()
                    .addItems(ItemGrant.newBuilder().setConfigId(buy.getItemConfigId()).setCount(quantity))
                    .build());
            addEscrowLeg(mw, "seller_receive", sell.getSellerPlayerId(), buyEscrowOwner,
                AssetBundle.newBuilder()
                    .addCurrencies(
                        CurrencyAmount.newBuilder().setCurrencyType(buy.getCurrencyType()).setAmount(quantity * unit))
                    .build());
            if (buy.getUnitPrice() > unit)
                addEscrowLeg(mw, "buyer_surplus", buy.getSellerPlayerId(), buyEscrowOwner,
                    AssetBundle.newBuilder()
                        .addCurrencies(CurrencyAmount.newBuilder()
                                .setCurrencyType(buy.getCurrencyType())
                                .setAmount(quantity * (buy.getUnitPrice() - unit)))
                        .build());
            var match = TradeCommerceRow.newBuilder()
                            .setCommerceId(matchId)
                            .setRequestKey("match:" + Long.toUnsignedString(matchId))
                            .setKind(4)
                            .setStatus(DELIVERING)
                            .setSellerPlayerId(sell.getSellerPlayerId())
                            .setBuyerPlayerId(buy.getSellerPlayerId())
                            .setMarketId(buy.getMarketId())
                            .setItemConfigId(buy.getItemConfigId())
                            .setUnitPrice(unit)
                            .setQuantity(quantity)
                            .setCurrencyType(buy.getCurrencyType())
                            .setCreatedMs(now)
                            .setUpdatedMs(dueNow)
                            .setVersion(1)
                            .setWorkflowProto(mw.build().toByteString())
                            .setParentId(buy.getCommerceId())
                            .setCounterpartyId(sell.getCommerceId())
                            .build();
            CommerceStore.insert(c, "trade_commerce", match);
            var ar = a.toBuilder().setFilledQuantity(a.getFilledQuantity() + quantity).setUpdatedMs(dueNow);
            var br = b.toBuilder().setFilledQuantity(b.getFilledQuantity() + quantity).setUpdatedMs(dueNow);
            if (ar.getFilledQuantity() == ar.getQuantity())
                ar.setStatus(DELIVERING);
            if (br.getFilledQuantity() == br.getQuantity())
                br.setStatus(DELIVERING);
            e.store.save(c, ar);
            e.store.save(c, br);
            return null;
        });
        if (counterpartyDefect == null)
            return false;
        log.error("market counterparty quarantined and taken off the book counterparty_id={} taker_id={} reason={}",
            Long.toUnsignedString(observed.getCommerceId()), Long.toUnsignedString(taker.getCommerceId()), counterpartyDefect);
        return true;
    }

    /** 盘口上价格最优、同价最早的对手单；没有回 null。预读与锁内复读同一条语句。 */
    private TradeCommerceRow bestCounterparty(Connection c, TradeCommerceRow taker) throws SQLException {
        boolean buying = taker.getSide() == 1;
        var best = e.store.list(c,
            "kind=4 AND side=? AND market_id=? AND item_config_id=? AND currency_type=? AND status=3 AND on_order_book=1 AND "
                + "filled_quantity<quantity AND seller_player_id<>? AND "
                + (buying ? "unit_price<=? ORDER BY unit_price ASC" : "unit_price>=? ORDER BY unit_price DESC")
                + ",created_ms,commerce_id LIMIT 1",
            buying ? 2 : 1, taker.getMarketId(), taker.getItemConfigId(), taker.getCurrencyType(),
            taker.getSellerPlayerId(), taker.getUnitPrice());
        return best.isEmpty() ? null : best.getFirst();
    }

    /** 这张单自己的数据让它再也成交不了（解不开、缺原身份或扣出腿、原主已换）就回原因。读库失败、角色暂时冻结照常抛出。 */
    private static String defectOf(Connection c, TradeCommerceRow order) throws SQLException {
        try {
            var w = CommerceEngine.workflow(order);
            CommerceStore.checkOwners(c, CommerceEngine.originalOwners(order, w));
            return leg(w, "seller_debit") == null ? "missing escrow debit leg" : null;
        } catch (CommerceEngine.CorruptContract defect) {
            return defect.getMessage();
        }
    }
}
