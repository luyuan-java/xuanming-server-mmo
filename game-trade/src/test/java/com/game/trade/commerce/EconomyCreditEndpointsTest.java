package com.game.trade.commerce;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.proto.common.base.CurrencyType;
import com.game.proto.trade.*;
import com.game.trade.commerce.SellerCreditService.EnvironmentEvent;
import com.game.trade.commerce.SellerCreditService.Ruling;
import com.game.trade.commerce.SellerCreditService.Seller;
import com.game.trade.dispatch.TradeMethods;
import com.game.trade.rules.TradeTips;
import com.game.trade.store.pb.TradeCommerceRow;
import com.game.trade.store.pb.TradeSellerCreditRow;
import com.game.trade.store.pb.TradeSellerReviewRow;
import com.google.protobuf.Message;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 聚宝斋 481-484 客户端信用 / 行情 / 当面限额接口、挂货时登记来源、结案时记成交，以及 RMB 定向买家与争议冻结字段的解析。 */
class EconomyCreditEndpointsTest {

    private static final long NOW_MS = 1_760_000_000_000L;

    private final TradeH2 db = new TradeH2();
    private final SellerCreditService credits = new SellerCreditService(db.store,
            new SellerCreditService.SqlRoleOwnershipLookup(db.source), SellerCreditService.Policy.defaults(), () -> NOW_MS, () -> { });
    private final CommerceEngine engine = new CommerceEngine(db.store, new AtomicLong(100)::incrementAndGet,
            new CommerceRules.Policy(Set.of(10), Set.of(), Set.of(1), false, List.of()), () -> NOW_MS).withSellerCreditService(credits);

    @AfterEach
    void close() throws SQLException {
        db.close();
    }

    @Test
    void 卖家信用_参考价与当面限额客户端接口全链路脱敏与校验() throws Exception {
        db.player(7001, "acct-7001", 2);
        var seller = new Seller(7001, "acct-7001", 2);
        credits.recordEnvironment(new EnvironmentEvent(seller, "203.0.113.1", "dev-home", NOW_MS - 5000, false), deadline());
        credits.recordViolation(61, seller, new Ruling(NOW_MS - 3000, "alice", "fraud", "", ""), true, deadline());
        assertThat(credits.recordEnvironment(new EnvironmentEvent(seller, "198.51.100.77", "dev-stranger", NOW_MS - 1000, false),
                deadline())).isTrue();

        var policy = new PlayerTradeGuard.Policy(
                PlayerTradeGuard.MODE_STRICT_CONSUMABLES,
                Set.of(502, 501),
                10_000L,
                CurrencyType.CURRENCY_TYPE_GOLD_VALUE,
                0L, 0, 0L, false);
        var refReader = (ReferencePrice.Reader) (item, currency, now) ->
                new ReferencePrice.View(item, currency, 24_800L, 26, false);
        var guard = new PlayerTradeGuard(policy, null, refReader, (player, currency, dayStart) -> 2_500L);

        var service = new CommerceClientService(
                null, null, null, null, RmbConsignmentService.TextGuard.ALLOW,
                credits, refReader, guard, () -> NOW_MS);
        var session = SessionContext.newBuilder().setPlayerId(8001L).build();

        // 1) GetSellerCredit：命中异地换机清 0 且保留违约，返回受限档且完全脱敏
        SellerCreditResponse creditResp = call(service, TradeMethods.GET_SELLER_CREDIT, session,
                GetSellerCreditRequest.newBuilder().setSellerPlayerId(7001L).build(), SellerCreditResponse.getDefaultInstance());
        assertThat(creditResp.hasErrorMessage()).isFalse();
        assertThat(creditResp.getServerNowMs()).isEqualTo(NOW_MS);
        assertThat(creditResp.getProfile().getEnvCreditCleared()).isTrue();
        assertThat(creditResp.getProfile().getCreditScore()).isZero();
        assertThat(creditResp.getProfile().getStarRatingTenths()).isEqualTo(10);
        assertThat(creditResp.getProfile().getViolationCount()).isEqualTo(1);
        assertThat(creditResp.getProfile().getRiskTier()).isEqualTo("restricted");
        assertThat(creditResp.getProfile().getListingLimit()).as("别人的在售上限不给看").isZero();

        // 2) GetMarketReferencePrice：返回真实近 7 日 p50 与有效样本量；非法参数返回 INVALID
        GetMarketReferencePriceResponse p50Resp = call(service, TradeMethods.GET_MARKET_REFERENCE_PRICE, session,
                GetMarketReferencePriceRequest.newBuilder()
                        .setItemConfigId(3403)
                        .setCurrencyType(CurrencyType.CURRENCY_TYPE_GOLD_VALUE).build(),
                GetMarketReferencePriceResponse.getDefaultInstance());
        assertThat(p50Resp.hasErrorMessage()).isFalse();
        assertThat(p50Resp.getMedianUnitPrice()).isEqualTo(24_800L);
        assertThat(p50Resp.getSampleCount()).isEqualTo(26);
        assertThat(p50Resp.getInsufficientSample()).isFalse();
        assertThat(p50Resp.getWindowDays()).isEqualTo(7);

        GetMarketReferencePriceResponse badP50 = call(service, TradeMethods.GET_MARKET_REFERENCE_PRICE, session,
                GetMarketReferencePriceRequest.newBuilder().setItemConfigId(0).setCurrencyType(999).build(),
                GetMarketReferencePriceResponse.getDefaultInstance());
        assertThat(badP50.getErrorMessage().getId()).isEqualTo(TradeTips.INVALID_PARAMETER);

        // 3) GetPlayerTradeQuota：返回方案 A 与今日剩余额度 7,500 / 10,000（耗材列表按升序确定性输出）
        var quotaRequest = GetPlayerTradeQuotaRequest.newBuilder().setCurrencyType(CurrencyType.CURRENCY_TYPE_GOLD_VALUE).build();
        GetPlayerTradeQuotaResponse quotaResp = call(service, TradeMethods.GET_PLAYER_TRADE_QUOTA, session, quotaRequest,
                GetPlayerTradeQuotaResponse.getDefaultInstance());
        assertThat(quotaResp.hasErrorMessage()).isFalse();
        assertThat(quotaResp.getMode()).isEqualTo(PlayerTradeGuard.MODE_STRICT_CONSUMABLES);
        assertThat(quotaResp.getDailyCurrencyLimit()).isEqualTo(10_000L);
        assertThat(quotaResp.getDailyCurrencyUsed()).isEqualTo(2_500L);
        assertThat(quotaResp.getDailyCurrencyRemaining()).isEqualTo(7_500L);
        assertThat(quotaResp.getConsumableItemIdsList()).containsExactly(501, 502);

        // 4) acquaintance_locked 模式缺省阈值自动回填
        var bGuard = new PlayerTradeGuard(
                new PlayerTradeGuard.Policy(PlayerTradeGuard.MODE_ACQUAINTANCE_LOCKED, Set.of(), 0L, 0, 0L, 0, 0L, true),
                null, null, null);
        var bService = new CommerceClientService(null, null, null, null, null, null, null, bGuard, () -> NOW_MS);
        GetPlayerTradeQuotaResponse bQuota = call(bService, TradeMethods.GET_PLAYER_TRADE_QUOTA, session, quotaRequest,
                GetPlayerTradeQuotaResponse.getDefaultInstance());
        assertThat(bQuota.getMinFriendDurationMs()).isEqualTo(PlayerTradeGuard.DEFAULT_MIN_FRIEND_DURATION_MS);
        assertThat(bQuota.getMaxReferenceDeviationPct()).isEqualTo(PlayerTradeGuard.DEFAULT_MAX_REFERENCE_DEVIATION_PCT);
        assertThat(bQuota.getCoolingLockDurationMs()).isEqualTo(PlayerTradeGuard.DEFAULT_COOLING_LOCK_DURATION_MS);
    }

    @Test
    void 买家评价校验权威订单归属_评语内容安全与幂等重放() throws Exception {
        db.player(7001, "acct-seller", 1);
        db.player(8001, "acct-buyer", 1);
        db.insert("trade_commerce", TradeCommerceRow.newBuilder().setCommerceId(9001).setRequestKey("req-1").setKind(3)
                .setStatus(CommerceRules.SETTLED).setSellerPlayerId(7001).setBuyerPlayerId(8001).setUnitPrice(50_000).setQuantity(1)
                .setCreatedMs(NOW_MS - 10_000).setUpdatedMs(NOW_MS - 10_000).setVersion(2)
                .setWorkflowProto(TradeCommerceWorkflow.newBuilder().setStage("done")
                        .setSellerIdentity(TradeRoleIdentity.newBuilder().setAccount("acct-seller").setOwnerRevision(1))
                        .setBuyerIdentity(TradeRoleIdentity.newBuilder().setAccount("acct-buyer").setOwnerRevision(1))
                        .build().toByteString())
                .build());
        RmbConsignmentService.TextGuard guard = (player, account, text, d) ->
                text.contains("违禁词") ? CommerceRules.TITLE_SENSITIVE : 0;
        var service = new CommerceClientService(engine, null, null, null, guard);
        var buyer = SessionContext.newBuilder().setPlayerId(8001L).setAccount("acct-buyer").setOwnerRevision(1)
                .setClientIp("192.0.2.8").setClientDeviceDigest("dev-buyer").build();
        var praise = SubmitSellerReviewRequest.newBuilder().setOrderId("commerce:9001")
                .setRating(SellerReviewRating.SELLER_REVIEW_RATING_POSITIVE).build();

        assertThat(review(service, buyer, praise.toBuilder().setComment("这里有违禁词").build()).getErrorMessage().getId())
                .as("敏感评语先被内容安全拒绝").isEqualTo(TradeTips.TITLE_SENSITIVE);
        assertThat(review(service, SessionContext.newBuilder().setPlayerId(8002L).setAccount("acct-other").build(), praise)
                .getErrorMessage().getId()).as("不是买家").isEqualTo(TradeTips.ORDER_NOT_FOUND);
        assertThat(review(service, SessionContext.newBuilder().setPlayerId(8001L).setAccount("acct-new-owner").build(), praise)
                .getErrorMessage().getId()).as("角色换主后新账号冒充原买家").isEqualTo(TradeTips.ORDER_NOT_FOUND);
        assertThat(db.count("SELECT COUNT(*) FROM trade_seller_review")).isZero();

        // 正常好评计分并入账，买家来源取自会话；同评重放返回 replayed=true；改评返回 REQUEST_CONFLICT
        var first = review(service, buyer, praise.toBuilder().setComment("  发货很快  ").build());
        assertThat(first.hasErrorMessage()).isFalse();
        assertThat(first.getCountedForScore()).isTrue();
        assertThat(first.getReplayed()).isFalse();
        assertThat(first.getProfile().getPositiveReviews()).isEqualTo(1);
        assertThat(first.getProfile().getCreditScore()).isEqualTo(62);
        assertThat(db.row(TradeSellerReviewRow.getDefaultInstance(), "trade_seller_review", "order_id=?", "commerce:9001"))
                .satisfies(saved -> {
                    assertThat(saved.getBuyerIp()).isEqualTo("192.0.2.8");
                    assertThat(saved.getBuyerDeviceId()).isEqualTo("dev-buyer");
                    assertThat(saved.getComment()).isEqualTo("发货很快");
                });

        var replay = review(service, buyer, praise.toBuilder().setOrderId("9001").build());
        assertThat(replay.hasErrorMessage()).isFalse();
        assertThat(replay.getReplayed()).isTrue();
        assertThat(review(service, buyer, praise.toBuilder().setRating(SellerReviewRating.SELLER_REVIEW_RATING_NEGATIVE).build())
                .getErrorMessage().getId()).isEqualTo(TradeTips.REQUEST_CONFLICT);
    }

    @Test
    void 挂货先登记会话来源_登记不上不建单_查自己的信用也登记但不替没卖过的人建行() throws Exception {
        db.player(11);
        db.player(12);
        var service = new CommerceClientService(engine, null);
        var offer = CreateConsignmentRequest.newBuilder().setClientRequestId("offer-request-1")
                .setAssets(TradeAssetSelection.newBuilder().putItems(10, 1)).setCurrencyType(1).setPrice(50).setDurationMs(60_000).build();
        var own = GetSellerCreditRequest.getDefaultInstance();

        SellerCreditResponse viewed = call(service, TradeMethods.GET_SELLER_CREDIT, session(12), own, SellerCreditResponse.getDefaultInstance());
        assertThat(viewed.getProfile().getListingLimit()).isEqualTo(CommerceEngine.BASE_MARKET_LISTING_LIMIT);
        assertThat(db.count("SELECT COUNT(*) FROM trade_seller_credit")).as("没卖过东西的人不建行").isZero();

        CommerceOrderResponse created = call(service, "CreateConsignment", session(11), offer, CommerceOrderResponse.getDefaultInstance());
        assertThat(created.hasErrorMessage()).isFalse();
        assertThat(credit(11).getLastIp()).isEqualTo("192.0.2.11");
        assertThat(credit(11).getKnownDevicesJson()).isEqualTo("[\"dev-11\"]");
        call(service, TradeMethods.GET_SELLER_CREDIT, session(11).toBuilder().setClientIp("192.0.2.99").build(), own,
                SellerCreditResponse.getDefaultInstance());
        assertThat(credit(11).getLastIp()).as("进游戏查自己的信用时顺带登记").isEqualTo("192.0.2.99");

        CommerceOrderResponse refused = call(service, "CreateConsignment", session(13), offer, CommerceOrderResponse.getDefaultInstance());
        assertThat(refused.getErrorMessage().getId()).as("角色已删，来源登记不上").isEqualTo(CommerceRules.CONFLICT);
        assertThat(db.count("SELECT COUNT(*) FROM trade_commerce")).isEqualTo(1);
    }

    @Test
    void 寄售结案的那笔事务给卖家加一笔成交_没结案不算_再推进不重复加() throws Exception {
        db.player(11);
        db.player(21);
        var offer = engine.consignment(11, CreateConsignmentRequest.newBuilder().setClientRequestId("offer-request-1")
                .setAssets(TradeAssetSelection.newBuilder().putItems(10, 3)).setCurrencyType(1).setPrice(50).setDurationMs(60_000)
                .build(), deadline());
        advanceAfterAssets(offer.getCommerceId()); // 卖家物品进托管
        engine.mutate(21, offer.getCommerceId(), "buy", deadline(), "buy-request-21");
        for (String leg : List.of("买家扣款", "买家到账", "卖家到账")) {
            assertThat(credit(11)).as("没结案不算成交，还差" + leg).isNull();
            advanceAfterAssets(offer.getCommerceId());
        }
        assertThat(engine.store.get(offer.getCommerceId()).getStatus()).isEqualTo(CommerceRules.SETTLED);
        assertThat(credit(11).getCompletedOrders()).isEqualTo(1);
        assertThat(credit(11).getOwnerAccount()).isEqualTo("account-11");
        engine.advance(engine.store.get(offer.getCommerceId()), deadline());
        assertThat(credit(11).getCompletedOrders()).isEqualTo(1);
    }

    @Test
    void RMB寄售收入争议冻结字段与定向买家标记准确映射到协议() throws Exception {
        var json = new ObjectMapper();
        var income = RmbConsignmentClient.income(json.readTree(
                "{\"orderId\":\"ord-1\",\"grossFen\":10000,\"feeFen\":500,\"netFen\":9500,"
                        + "\"reservedFen\":1000,\"paidFen\":2000,\"forfeitedFen\":0,"
                        + "\"disputeFrozenFen\":3000,\"disputeCaseId\":\"CASE-DISP-9\",\"availableMs\":1760000000000}"));
        assertThat(income.getDisputeFrozenFen()).isEqualTo(3000L);
        assertThat(income.getDisputeCaseId()).isEqualTo("CASE-DISP-9");

        var designatedListing = RmbConsignmentClient.listing(json.readTree(
                "{\"listingId\":\"101\",\"sellerPlayerId\":\"7001\",\"marketZone\":1,\"assetKind\":\"ITEMS\","
                        + "\"title\":\"龙鳞\",\"priceFen\":8800,\"feeBps\":500,\"coolingMs\":0,"
                        + "\"noticeEndMs\":1000,\"saleEndMs\":9000,\"state\":\"LISTED\",\"phase\":\"ON_SALE\","
                        + "\"orderId\":null,\"designatedBuyerAccount\":\"acct-buyer\"}"));
        assertThat(designatedListing.getDesignatedOnly()).isTrue();

        var publicListing = RmbConsignmentClient.listing(json.readTree(
                "{\"listingId\":\"102\",\"sellerPlayerId\":\"7001\",\"marketZone\":1,\"assetKind\":\"ITEMS\","
                        + "\"title\":\"玄铁\",\"priceFen\":8800,\"feeBps\":500,\"coolingMs\":0,"
                        + "\"noticeEndMs\":1000,\"saleEndMs\":9000,\"state\":\"LISTED\",\"phase\":\"ON_SALE\","
                        + "\"orderId\":null,\"designatedBuyerAccount\":null}"));
        assertThat(publicListing.getDesignatedOnly()).isFalse();
    }

    /** 推进一步发出待发的腿，把它们记成 scene 已到账，再推进一步。 */
    private void advanceAfterAssets(long commerceId) throws SQLException {
        engine.advance(engine.store.get(commerceId), deadline());
        db.update("UPDATE trade_asset_op SET status=2,durable=1 WHERE status=1");
        engine.advance(engine.store.get(commerceId), deadline());
    }

    private TradeSellerCreditRow credit(long player) throws SQLException {
        return db.row(TradeSellerCreditRow.getDefaultInstance(), "trade_seller_credit", "seller_player_id=?", player);
    }

    private static SessionContext session(long player) {
        return SessionContext.newBuilder().setPlayerId(player).setAccount("account-" + player).setOwnerRevision(1)
                .setClientIp("192.0.2." + player).setClientDeviceDigest("dev-" + player).build();
    }

    private static SubmitSellerReviewResponse review(CommerceClientService service, SessionContext session, SubmitSellerReviewRequest in) {
        return call(service, TradeMethods.SUBMIT_SELLER_REVIEW, session, in, SubmitSellerReviewResponse.getDefaultInstance());
    }

    @SuppressWarnings("unchecked")
    private static <T extends Message> T call(CommerceClientService service, String method, SessionContext session, Message in, T prototype) {
        return (T) service.handle(method, session, in, prototype, deadline());
    }

    private static Deadline deadline() {
        return Deadline.after(20_000);
    }
}
