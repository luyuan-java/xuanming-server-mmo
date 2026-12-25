package com.game.trade.commerce;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.proto.trade.TradeCommerceWorkflow;
import com.game.proto.trade.TradeRmbConsignmentWorkflow;
import com.game.proto.trade.TradeRoleIdentity;
import com.game.trade.commerce.CommerceRules.Refusal;
import com.game.trade.commerce.ManualContractPlanner.NotAllowedException;
import com.game.trade.commerce.ManualContractPlanner.VersionChangedException;
import com.game.trade.commerce.SellerCreditService.CompletedTradeFact;
import com.game.trade.commerce.SellerCreditService.EnvironmentEvent;
import com.game.trade.commerce.SellerCreditService.Policy;
import com.game.trade.commerce.SellerCreditService.Rating;
import com.game.trade.commerce.SellerCreditService.ReviewRequest;
import com.game.trade.commerce.SellerCreditService.ReviewSubmission;
import com.game.trade.commerce.SellerCreditService.RiskTier;
import com.game.trade.commerce.SellerCreditService.Ruling;
import com.game.trade.commerce.SellerCreditService.Seller;
import com.game.trade.rules.TradeTips;
import com.game.trade.store.pb.TradeCommerceRow;
import com.game.trade.store.pb.TradeSellerCreditRow;
import com.game.trade.store.pb.TradeSellerReviewRow;
import com.game.trade.store.pb.TradeSellerViolationRow;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 卖家信用的规则与落库（对照 Go {@code seller_credit_test.go}、{@code seller_credit_tidb_test.go}），跑在 {@link TradeH2} 上。 */
class SellerCreditServiceTest {

    private static final long NOW = 1_760_000_000_000L;

    private final TradeH2 db = new TradeH2();
    private final AtomicInteger clearings = new AtomicInteger();

    @AfterEach
    void close() throws SQLException {
        db.close();
    }

    @Test
    void 成交与好评攒成高信誉店_过户后清空_前任迟到的评价与结案不算在新主人头上() throws Exception {
        var credits = service(new Policy(0, 0, 0, 100, 0));
        db.player(1001, "old-owner", 1);
        var former = new Seller(1001, "old-owner", 1);
        for (int i = 1; i <= 20; i++) {
            db.player(2000 + i);
            var trade = trade("order-old-" + i, former, 2000 + i, NOW + i * 1000L);
            complete(credits, trade);
            var submitted = credits.submitReview(review(trade, "", "", Rating.POSITIVE), trade.settledAtMs() + 500, deadline());
            assertThat(submitted.replayed()).isFalse();
            assertThat(submitted.review().getCountedForScore()).isTrue();
        }
        var earned = credits.getProfile(1001);
        assertThat(earned.getCompletedOrders()).isEqualTo(20);
        assertThat(earned.getPositiveReviews()).isEqualTo(20);
        assertThat(earned.getCreditScore()).isEqualTo(100);
        assertThat(earned.getStarRatingTenths()).isEqualTo(50);
        assertThat(earned.getPositiveRateBps()).isEqualTo(10_000);
        assertThat(earned.getRiskTier()).isEqualTo(RiskTier.TRUSTED.wireName());
        assertThat(earned.getOwnershipChanged()).isFalse();

        long transferredAt = NOW + 100_000;
        transfer(credits, 1001, "new-owner", 2, transferredAt);
        var fresh = credits.getProfile(1001);
        assertThat(fresh.getOwnerAccount()).isEqualTo("new-owner");
        assertThat(fresh.getOwnerRevision()).isEqualTo(2);
        assertThat(fresh.getOwnershipChanged()).isTrue();
        assertThat(fresh.getOwnershipChangedAtMs()).isEqualTo(transferredAt);
        assertThat(fresh.getPositiveRateBps()).isZero();
        assertThat(fresh.getStarRatingTenths()).isEqualTo(SellerCreditService.INITIAL_STAR_TENTHS);
        assertThat(fresh.getRiskTier()).isEqualTo(RiskTier.NEW_OR_TRANSFERRED.wireName());
        assertUntouched(fresh);

        db.player(2999);
        var late = trade("order-old-late", former, 2999, transferredAt - 1_000);
        complete(credits, late);
        var submitted = credits.submitReview(review(late, "", "", Rating.POSITIVE), transferredAt + 2_000, deadline());
        assertThat(submitted.review().getCountedForScore()).as("前任的迟到评价只留痕").isFalse();
        assertThat(submitted.review().getSellerOwnerRevision()).as("归档在前任名下").isEqualTo(1);
        assertThat(submitted.profile().getOwnerRevision()).as("回给买家看的是现任的档案").isEqualTo(2);
        assertUntouched(credits.getProfile(1001));
    }

    @Test
    void 查一个不存在的角色_说的是对方不存在_不是订单不存在() {
        assertRefused(TradeTips.COUNTERPARTY_UNKNOWN, () -> service(Policy.defaults()).getProfile(9999));
    }

    @Test
    void 自评被拒_小额与短期重复好评只留痕_违约扣重分_外部过户也从初始重算() throws Exception {
        var credits = service(new Policy(0, 0, 1, 100, 0));
        db.player(3001, "seller-acct", 1);
        db.player(4001);
        db.player(4002);
        var seller = new Seller(3001, "seller-acct", 1);

        var self = new CompletedTradeFact("self-order", seller, 3002, "seller-acct", 1000, NOW);
        assertRefused(CommerceRules.SELF, () -> credits.submitReview(review(self, "", "", Rating.POSITIVE), NOW + 100, deadline()));

        var tiny = credits.submitReview(review(new CompletedTradeFact("tiny-order", seller, 4001, "account-4001", 1, NOW),
                "", "", Rating.POSITIVE), NOW + 100, deadline());
        assertThat(tiny.review().getCountedForScore()).isFalse();
        assertThat(tiny.profile().getPositiveReviews()).isZero();
        assertThat(tiny.profile().getCreditScore()).isEqualTo(SellerCreditService.INITIAL_SCORE);

        var first = trade("pair-order-1", seller, 4002, NOW);
        assertThat(credits.submitReview(review(first, "", "", Rating.POSITIVE), NOW + 200, deadline()).profile().getCreditScore())
                .isEqualTo(62);
        assertThat(credits.submitReview(review(first, "", "", Rating.POSITIVE), NOW + 300, deadline()).replayed()).isTrue();
        assertRefused(CommerceRules.REQUEST_CONFLICT,
                () -> credits.submitReview(review(first, "", "", Rating.NEGATIVE), NOW + 300, deadline()));
        assertRefused(CommerceRules.ENDED, () -> credits.submitReview(review(trade("too-late", seller, 4002, NOW), "", "",
                Rating.POSITIVE), NOW + SellerCreditService.DEFAULT_REVIEW_WINDOW_MS + 1, deadline()));
        var repeated = credits.submitReview(review(trade("pair-order-2", seller, 4002, NOW), "", "", Rating.POSITIVE),
                NOW + 400, deadline());
        assertThat(repeated.review().getCountedForScore()).as("同一买家 7 天内只计一次").isFalse();
        assertThat(repeated.profile().getCreditScore()).isEqualTo(62);

        var violation = credits.recordViolation(8001, seller, ruling("", NOW + 500), true, deadline());
        assertThat(violation.before().getCreditScore()).isEqualTo(62);
        assertThat(violation.after().getViolationCount()).isEqualTo(1);
        assertThat(violation.after().getCreditScore()).isEqualTo(37);
        assertThat(violation.after().getRiskTier()).isEqualTo(RiskTier.RESTRICTED.wireName());
        assertNotAllowed(() -> credits.recordViolation(8001, seller, ruling("", NOW + 600), true, deadline()));
        assertThat(credits.getProfile(3001).getCreditScore()).isEqualTo(37);

        db.transfer(3001, "brand-new-owner", 2); // 没有走过户回调
        var recomputed = credits.getProfile(3001);
        assertThat(recomputed.getOwnershipChanged()).isTrue();
        assertThat(recomputed.getViolationCount()).isZero();
        assertUntouched(recomputed);
    }

    @Test
    void 异地陌生设备清0后_冷静期与同环境互评不涨分_违约洗不掉_过户才干净() throws Exception {
        var credits = service(new Policy(0, 0, 1, 100, 5_000));
        db.player(5001);
        var seller = seller(5001);
        assertThat(enter(credits, seller, "203.0.113.10", "DEV-AAA", NOW)).isFalse();
        for (int i = 1; i <= 2; i++) {
            assertThat(reviewBy(credits, seller, 5900 + i, "192.0.2." + i, "init-dev-" + i, NOW + 500, NOW + 1_000)
                    .review().getCountedForScore()).isTrue();
        }
        assertThat(enter(credits, seller, "198.51.100.22", "dev-aaa", NOW + 2_000)).as("常用设备换城市").isFalse();
        assertThat(enter(credits, seller, "198.51.100.22", "dev-home-pc", NOW + 3_000)).as("家里换电脑").isFalse();
        assertThat(enter(credits, seller, "198.51.100.33", "dev-aaa", NOW + 4_000)).as("切回常用手机").isFalse();
        assertThat(credits.getProfile(5001).getCreditScore()).isEqualTo(64);

        assertThat(enter(credits, seller, "192.0.2.200", "dev-ccc", NOW + 8_000)).isTrue();
        assertThat(clearings).hasValue(1);
        var wiped = credits.getProfile(5001);
        assertThat(wiped.getEnvCreditCleared()).isTrue();
        assertThat(wiped.getEnvResetCount()).isEqualTo(1);
        assertThat(wiped.getCreditScore()).isZero();
        assertThat(wiped.getStarRatingTenths()).isEqualTo(10);
        assertThat(wiped.getPositiveReviews()).isZero();
        assertThat(wiped.getRiskTier()).isEqualTo(RiskTier.RESTRICTED.wireName());
        assertThat(wiped.getKnownDevicesJson()).isEqualTo("[\"dev-ccc\"]");
        assertThat(wiped.getKnownNetworksJson()).isEqualTo("[\"192.0.2.0/24\"]");

        assertThat(reviewBy(credits, seller, 6001, "192.0.2.10", "dev-buyer-1", NOW + 9_000, NOW + 10_000)
                .review().getCountedForScore()).as("冷静期里突击好评").isFalse();
        assertThat(reviewBy(credits, seller, 6002, "192.0.2.200", "dev-buyer-2", NOW + 14_000, NOW + 15_000)
                .review().getCountedForScore()).as("买家和卖家同地址").isFalse();
        assertThat(reviewBy(credits, seller, 6003, "192.0.2.30", "DEV-CCC", NOW + 14_000, NOW + 15_000)
                .review().getCountedForScore()).as("买家用着卖家的设备").isFalse();
        var real = reviewBy(credits, seller, 6010, "192.0.2.50", "emu-phone-1", NOW + 15_000, NOW + 16_000);
        assertThat(real.review().getCountedForScore()).isTrue();
        assertThat(real.profile().getCreditScore()).as("从 0 分重新攒，不回到 60").isEqualTo(2);
        assertThat(reviewBy(credits, seller, 6011, "192.0.2.51", "emu-phone-1", NOW + 15_000, NOW + 16_100)
                .review().getCountedForScore()).as("换小号、同设备").isFalse();
        assertThat(reviewBy(credits, seller, 6012, "192.0.2.50", "emu-phone-2", NOW + 15_000, NOW + 16_200)
                .review().getCountedForScore()).as("换小号、同地址").isFalse();

        credits.recordViolation(9001, seller, ruling("", NOW + 17_000), true, deadline());
        assertThat(enter(credits, seller, "198.51.100.99", "dev-wash-attempt", NOW + 18_000)).isTrue();
        var washed = credits.getProfile(5001);
        assertThat(washed.getViolationCount()).as("违约不因换机洗掉").isEqualTo(1);
        assertThat(washed.getCreditScore()).isZero();

        transfer(credits, 5001, "new-clean-owner", 2, NOW + 25_000);
        var fresh = credits.getProfile(5001);
        assertThat(fresh.getEnvResetCount() + fresh.getViolationCount()).isZero();
        assertThat(fresh.getLastIp() + fresh.getKnownDevicesJson() + fresh.getKnownNetworksJson()
                + fresh.getClearedCreditJson()).as("前任的地址、设备、网段与留底都不跟着过户").isEmpty();
        assertUntouched(fresh);
    }

    private record Source(String name, String ip, String device, String devices, String networks, boolean changed, boolean cleared) {}

    @Test
    void 陌生设备出现在陌生网段才清0_其余只是记住() throws Exception {
        var credits = service(Policy.defaults());
        String home = "\"203.0.113.0/24\"";
        String office = "\"198.51.100.0/24\"";
        long player = 100;
        for (var c : List.of(
                new Source("来源没变", "203.0.113.10", "phone", "[\"phone\"]", "[" + home + "]", false, false),
                new Source("同一网段换了地址", "203.0.113.99", "phone", "[\"phone\"]", "[" + home + "]", true, false),
                new Source("常用设备到了新网段", "198.51.100.22", "phone", "[\"phone\"]", "[" + home + "," + office + "]", true, false),
                new Source("在家换了新设备", "203.0.113.99", "laptop", "[\"phone\",\"laptop\"]", "[" + home + "]", true, false),
                new Source("陌生设备出现在陌生网段", "192.0.2.77", "stranger", "[\"stranger\"]", "[\"192.0.2.0/24\"]", true, true),
                new Source("没报设备：不判，也不把网段记成常用", "192.0.2.77", "", "[\"phone\"]", "[" + home + "]", true, false),
                new Source("看不到来源地址：只记设备", "", "laptop", "[\"phone\",\"laptop\"]", "[" + home + "]", true, false))) {
            db.player(++player);
            db.insert("trade_seller_credit", familiar(player).setCompletedOrders(3).setPositiveReviews(2).setNeutralReviews(1)
                    .setNegativeReviews(1).setViolationCount(1).build());
            int transactions = db.transactions.get();
            assertThat(enter(credits, seller(player), c.ip(), c.device(), NOW)).as(c.name()).isEqualTo(c.cleared());
            assertThat(db.transactions.get() - transactions).as(c.name()).isEqualTo(c.changed() ? 1 : 0);
            var p = stored(player);
            assertThat(p.getKnownDevicesJson()).as(c.name()).isEqualTo(c.devices());
            assertThat(p.getKnownNetworksJson()).as(c.name()).isEqualTo(c.networks());
            assertThat(p.getEnvCreditCleared()).as(c.name()).isEqualTo(c.cleared());
            assertThat(p.getNegativeReviews()).as("差评不因换机洗掉").isEqualTo(1);
            assertThat(p.getViolationCount()).as("违约不因换机洗掉").isEqualTo(1);
            if (c.cleared()) {
                assertThat(p.getCompletedOrders() + p.getPositiveReviews() + p.getNeutralReviews() + p.getCreditScore()).isZero();
                assertThat(new ObjectMapper().readValue(p.getClearedCreditJson(), SellerCreditService.ClearedCredit.class))
                        .as("清掉的留底，误清时凭它补回")
                        .isEqualTo(new SellerCreditService.ClearedCredit(3, 2, 1, List.of("phone"), List.of("203.0.113.0/24"), null));
            } else {
                assertThat(p.getCompletedOrders()).isEqualTo(3);
                assertThat(p.getClearedCreditJson()).isEmpty();
            }
        }
    }

    @Test
    void 网段只能由常用设备带进来_常用设备最多记8台丢最久没用过的() throws Exception {
        var credits = service(Policy.defaults());
        for (long player = 11; player <= 13; player++) {
            db.player(player);
            db.insert("trade_seller_credit", familiar(player).build());
        }
        enter(credits, seller(11), "198.51.100.22", "phone", 1);
        assertThat(enter(credits, seller(11), "198.51.100.90", "new-phone", 2)).as("常用设备去过的地方换新设备").isFalse();

        enter(credits, seller(12), "192.0.2.77", "", 1);
        assertThat(enter(credits, seller(12), "192.0.2.77", "stranger", 2)).as("先不报设备登一次绕不过去").isTrue();

        for (int n = 1; n <= SellerCreditService.MAX_KNOWN_DEVICES; n++) {
            enter(credits, seller(13), "203.0.113.10", "d" + n, n);
        }
        enter(credits, seller(13), "203.0.113.10", "d1", 100);
        assertThat(stored(13).getKnownDevicesJson()).isEqualTo("[\"d2\",\"d3\",\"d4\",\"d5\",\"d6\",\"d7\",\"d8\",\"d1\"]");
    }

    @Test
    void 网段按运营商分配的粒度比_认不出的回空() {
        assertThat(SellerCreditService.networkOf("203.0.113.10")).isEqualTo("203.0.113.0/24");
        assertThat(SellerCreditService.networkOf("2408:8000:1:2::")).endsWith("/48")
                .isEqualTo(SellerCreditService.networkOf("2408:8000:1:ffff::"))
                .isNotEqualTo(SellerCreditService.networkOf("2408:8000:2::"));
        assertThat(SellerCreditService.networkOf("")).isEmpty();
        assertThat(SellerCreditService.networkOf("not-an-address")).isEmpty();
        assertThat(SellerCreditService.networkOf("localhost")).isEmpty();
    }

    @Test
    void 只看不写_进游戏时没档案的不建行_来源没变不开事务() throws Exception {
        var credits = service(Policy.defaults());
        db.player(7001);
        var viewed = credits.getProfile(7001);
        assertThat(viewed.getCreditScore()).isEqualTo(SellerCreditService.INITIAL_SCORE);
        assertThat(viewed.getOwnershipChanged()).isFalse();
        assertThat(viewed.getEpochStartedAtMs()).as("不知道当任从哪天开始").isZero();

        var session = SessionContext.newBuilder().setPlayerId(7001).setClientIp("203.0.113.10").setClientDeviceDigest("phone").build();
        credits.recordSession(session, seller(7001), true, deadline());
        credits.recordSession(session.toBuilder().clearClientIp().clearClientDeviceDigest().build(), seller(7001), false, deadline());
        assertThat(db.transactions).hasValue(0);
        assertThat(db.count("SELECT COUNT(*) FROM trade_seller_credit")).isZero();

        credits.recordSession(session, seller(7001), false, deadline()); // 挂货时建档案
        assertThat(db.transactions).hasValue(1);
        credits.recordSession(session, seller(7001), true, deadline());
        assertThat(db.transactions).as("来源没变").hasValue(1);
        credits.recordSession(session.toBuilder().setClientIp("198.51.100.22").build(), seller(7001), true, deadline());
        assertThat(db.transactions).as("来源变了才开事务").hasValue(2);
        assertThat(stored(7001).getLastIp()).isEqualTo("198.51.100.22");
    }

    @Test
    void 违约一张合同只登一次_同批准号重放回当初那次_前任的违约不扣现任的分() throws Exception {
        var credits = service(Policy.defaults());
        db.player(5201);
        var seller = seller(5201);
        assertThat(credits.recordViolation(61, seller, ruling("900", 1_000), false, deadline()).after().getViolationCount()).isEqualTo(1);
        assertThat(stored(5201)).as("试算不写").isNull();
        assertThat(violation(61)).isNull();

        credits.recordViolation(61, seller, ruling("900", 1_000), true, deadline());
        assertThat(stored(5201).getViolationCount()).isEqualTo(1);
        assertThat(credits.recordViolation(61, seller, ruling("900", 2_000), true, deadline()).replayed()).isEqualTo(ruling("900", 1_000));
        assertNotAllowed(() -> credits.recordViolation(61, seller, ruling("901", 2_000), true, deadline()));
        assertThat(stored(5201).getViolationCount()).isEqualTo(1);

        transfer(credits, 5201, "acct-new", 2, 3_000);
        var late = credits.recordViolation(62, seller, ruling("902", 4_000), true, deadline());
        assertThat(late.after()).isEqualTo(late.before());
        assertThat(violation(62).getSellerAccount()).as("只留凭证").isEqualTo("account-5201");
        assertThat(stored(5201).getOwnerAccount()).isEqualTo("acct-new");
        assertThat(stored(5201).getViolationCount()).isZero();
    }

    @Test
    void 撤销违约把分还一次_凭证留着_不能再登记也不能再撤销() throws Exception {
        var credits = service(Policy.defaults());
        db.player(5301);
        var seller = seller(5301);
        assertNotAllowed(() -> credits.revokeViolation(61, seller, ruling("900", 1_000), true, deadline()));
        for (long contract : List.of(61L, 62L)) {
            credits.recordViolation(contract, seller, ruling("901", 2_000), true, deadline());
        }
        assertThat(stored(5301).getCreditScore()).isEqualTo(10);

        assertThat(credits.revokeViolation(61, seller, ruling("902", 3_000), false, deadline()).after().getViolationCount()).isEqualTo(1);
        assertThat(stored(5301).getViolationCount()).as("试算不写").isEqualTo(2);
        var done = credits.revokeViolation(61, seller, ruling("902", 3_000), true, deadline());
        assertThat(done.after().getCreditScore()).isEqualTo(35);
        assertThat(stored(5301).getCreditScore()).isEqualTo(35);
        assertThat(violation(61)).satisfies(v -> {
            assertThat(v.getRecordedMs()).as("登记时的依据还在").isEqualTo(2_000);
            assertThat(v.getApprovalId()).isEqualTo("901");
            assertThat(v.getRevokedMs()).isEqualTo(3_000);
            assertThat(v.getRevokeApprovalId()).isEqualTo("902");
        });

        assertThat(credits.revokeViolation(61, seller, ruling("902", 4_000), true, deadline()).replayed().atMs()).isEqualTo(3_000);
        assertNotAllowed(() -> credits.revokeViolation(61, seller, ruling("903", 4_000), true, deadline()));
        assertNotAllowed(() -> credits.recordViolation(61, seller, ruling("904", 4_000), true, deadline()));
        assertThat(stored(5301).getViolationCount()).isEqualTo(1);
    }

    @Test
    void 撤销只还给当初被扣的那一任_换主与改绑之后不动别人的违约() throws Exception {
        var credits = service(Policy.defaults());
        db.player(5311);
        db.player(5312);
        var former = seller(5311);
        var rebound = seller(5312);
        for (long contract : List.of(71L, 72L)) {
            credits.recordViolation(contract, former, ruling("900", 1_000), true, deadline());
        }
        transfer(credits, 5311, "acct-new", 2, 2_000);
        credits.recordViolation(73, new Seller(5311, "acct-new", 2), ruling("901", 3_000), true, deadline());
        credits.recordViolation(74, rebound, ruling("901", 3_000), true, deadline());

        credits.revokeViolation(71, former, ruling("902", 4_000), true, deadline());
        credits.revokeViolation(72, rebound, ruling("903", 4_000), true, deadline()); // 合同改绑之后，合同上的卖家是 5312
        assertThat(stored(5311).getViolationCount()).isEqualTo(1);
        assertThat(stored(5312).getViolationCount()).isEqualTo(1);
        assertThat(violation(71).getRevokedMs()).isEqualTo(4_000);
        assertThat(violation(72).getRevokedMs()).isEqualTo(4_000);
    }

    @Test
    void 误清的信用补回_前后清过两次的都在_同批准号只补一次_不跟着过户() throws Exception {
        var credits = service(Policy.defaults());
        db.player(5401);
        var seller = seller(5401);
        db.insert("trade_seller_credit", TradeSellerCreditRow.newBuilder().setSellerPlayerId(5401).setOwnerAccount("account-5401")
                .setOwnerRevision(1).setCompletedOrders(48).setPositiveReviews(40).setNeutralReviews(1).setNegativeReviews(1).build());
        assertThat(enter(credits, seller, "203.0.113.9", "old-phone", 1_000)).isFalse();
        assertNotAllowed(() -> credits.restoreClearedCredit(seller, 1, ruling("900", 1_500), true, deadline()));

        assertThat(enter(credits, seller, "198.51.100.7", "new-phone", 2_000)).as("搬了家又换了手机").isTrue();
        db.update("UPDATE trade_seller_credit SET completed_orders=2 WHERE seller_player_id=5401");
        assertThat(enter(credits, seller, "203.0.113.9", "old-phone", 3_000)).as("回老家翻出旧手机").isTrue();
        assertThat(credits.envResetCount(5401)).isEqualTo(2);

        assertThatThrownBy(() -> credits.restoreClearedCredit(seller, 1, ruling("901", 4_000), true, deadline()))
                .as("操作人看过之后又清过一次").isInstanceOf(VersionChangedException.class);
        assertThat(credits.restoreClearedCredit(seller, 2, ruling("901", 4_000), false, deadline()).after().getCompletedOrders())
                .isEqualTo(50);
        assertThat(stored(5401).getEnvCreditCleared()).as("试算不写").isTrue();

        credits.restoreClearedCredit(seller, 2, ruling("901", 4_000), true, deadline());
        var restored = stored(5401);
        assertThat(restored.getCompletedOrders()).isEqualTo(50);
        assertThat(List.of(restored.getPositiveReviews(), restored.getNeutralReviews(), restored.getNegativeReviews()))
                .containsExactly(40L, 1L, 1L);
        assertThat(restored.getRiskTier()).isEqualTo(RiskTier.TRUSTED.wireName());
        assertThat(restored.getEnvCreditCleared()).isFalse();
        assertThat(restored.getLastEnvChangedAtMs()).as("冷静期结束").isZero();
        assertThat(restored.getEnvResetCount()).as("清过几次照实留着").isEqualTo(2);
        assertThat(enter(credits, seller, "198.51.100.7", "new-phone", 5_000)).as("两处的设备与网段都认得").isFalse();

        assertThat(credits.restoreClearedCredit(seller, 2, ruling("901", 6_000), true, deadline()).replayed().atMs()).isEqualTo(4_000);
        assertNotAllowed(() -> credits.restoreClearedCredit(seller, 2, ruling("902", 6_000), true, deadline()));
        assertThat(stored(5401).getCompletedOrders()).isEqualTo(50);

        transfer(credits, 5401, "acct-new", 2, 7_000);
        assertThat(stored(5401).getClearedCreditJson()).as("留底不跟着角色过户").isEmpty();
        assertNotAllowed(() -> credits.restoreClearedCredit(seller, 2, ruling("903", 8_000), true, deadline()));
    }

    @Test
    void 角色删掉之后一行都写不进去() throws Exception {
        var credits = service(Policy.defaults());
        db.player(12); // 11 已删
        assertRefused(CommerceRules.CONFLICT, () -> credits.recordViolation(1, seller(11), ruling("900", NOW), true, deadline()));
        assertRefused(CommerceRules.CONFLICT, () -> enter(credits, seller(11), "203.0.113.10", "phone", NOW));
        assertRefused(CommerceRules.CONFLICT, () -> credits.submitReview(
                review(trade("seller-removed", seller(11), 12, NOW), "", "", Rating.POSITIVE), NOW, deadline()));
        assertRefused(CommerceRules.CONFLICT, () -> credits.submitReview(
                review(trade("buyer-removed", seller(12), 11, NOW), "", "", Rating.POSITIVE), NOW, deadline()));
        for (String table : List.of("trade_seller_credit", "trade_seller_review", "trade_seller_violation")) {
            assertThat(db.count("SELECT COUNT(*) FROM " + table)).as(table).isZero();
        }
    }

    @Test
    void 换主之后抹掉前任写过的评价_只留订单号与评分_一批抹不完接着抹() throws Exception {
        var credits = service(Policy.defaults());
        int former = 2 * SellerCreditService.FORGET_BATCH_ROWS + 1;
        for (int n = 0; n < former; n++) {
            insertReview("former-" + n, 7, "acct-old");
        }
        insertReview("new-owner", 7, "acct-new");
        insertReview("someone-else", 8, "acct-old");

        credits.forgetFormerBuyer(7, "acct-new", deadline());
        assertThat(db.count("SELECT COUNT(*) FROM trade_seller_review WHERE buyer_player_id=7 AND rating=1 AND buyer_account='' "
                + "AND buyer_ip='' AND buyer_device_id='' AND comment=''")).isEqualTo(former);
        assertThat(db.row(TradeSellerReviewRow.getDefaultInstance(), "trade_seller_review", "order_id=?", "new-owner").getComment())
                .isEqualTo("good");
        assertThat(db.row(TradeSellerReviewRow.getDefaultInstance(), "trade_seller_review", "order_id=?", "someone-else")
                .getBuyerAccount()).isEqualTo("acct-old");
    }

    @Test
    void 结案事实只取官方托管成交_不计当面交易角色过户与自成交() {
        // 当面交易（kind=2）防熟人互刷，不计。
        assertThat(settled(TradeCommerceRow.newBuilder().setCommerceId(11).setKind(2), identified("acct-buyer"))).isEmpty();

        var consignment = settled(TradeCommerceRow.newBuilder().setCommerceId(12).setKind(3).setUnitPrice(8800), identified("acct-buyer"));
        assertThat(consignment).hasValueSatisfying(fact -> {
            assertThat(fact.orderId()).isEqualTo("commerce:12");
            assertThat(fact.amountMinor()).isEqualTo(8800);
            assertThat(fact.seller()).isEqualTo(new Seller(101, "acct-seller", 2));
        });

        // 集市母单（side!=0）不计，成交子单计。
        assertThat(settled(TradeCommerceRow.newBuilder().setCommerceId(13).setKind(4).setSide(2).setUnitPrice(100).setQuantity(5),
                identified("acct-buyer"))).isEmpty();
        assertThat(settled(TradeCommerceRow.newBuilder().setCommerceId(14).setKind(4).setUnitPrice(100).setQuantity(5),
                identified("acct-buyer"))).hasValueSatisfying(fact -> assertThat(fact.amountMinor()).isEqualTo(500));

        // 拍卖取最高出价者与成交价。
        assertThat(settled(TradeCommerceRow.newBuilder().setCommerceId(15).setKind(5),
                identified("acct-buyer").setHighestBidder(303).setHighestBid(12000))).hasValueSatisfying(fact -> {
                    assertThat(fact.buyerPlayerId()).isEqualTo(303);
                    assertThat(fact.amountMinor()).isEqualTo(12000);
                });

        // 人民币寄售：物品与宝宝计，用商城订单号；角色过户走换档案那条路，不计。
        var rmb = TradeRmbConsignmentWorkflow.newBuilder().setSellerAccount("acct-seller").setSellerOwnerRevision(2)
                .setBuyerAccount("acct-buyer").setPriceFen(3500).setMallOrderId("00112233-4455-6677-8899-aabbccddeeff");
        assertThat(settled(TradeCommerceRow.newBuilder().setCommerceId(16).setKind(6), TradeCommerceWorkflow.newBuilder().setRmb(rmb)))
                .hasValueSatisfying(fact -> {
                    assertThat(fact.orderId()).isEqualTo("00112233-4455-6677-8899-aabbccddeeff");
                    assertThat(fact.amountMinor()).isEqualTo(3500);
                });
        assertThat(settled(TradeCommerceRow.newBuilder().setCommerceId(17).setKind(6),
                TradeCommerceWorkflow.newBuilder().setRmb(rmb.setCharacterPlayerId(101)))).isEmpty();

        // 同账号自成交不计。
        assertThat(settled(TradeCommerceRow.newBuilder().setCommerceId(18).setKind(3).setUnitPrice(500), identified("acct-seller"))).isEmpty();
    }

    private static Optional<CompletedTradeFact> settled(TradeCommerceRow.Builder row, TradeCommerceWorkflow.Builder workflow) {
        return SellerCreditService.settledTradeFact(row.setStatus(CommerceRules.SETTLED).setSellerPlayerId(101)
                .setBuyerPlayerId(202).build(), workflow.build(), NOW);
    }

    private static TradeCommerceWorkflow.Builder identified(String buyerAccount) {
        return TradeCommerceWorkflow.newBuilder()
                .setSellerIdentity(TradeRoleIdentity.newBuilder().setAccount("acct-seller").setOwnerRevision(2))
                .setBuyerIdentity(TradeRoleIdentity.newBuilder().setAccount(buyerAccount).setOwnerRevision(1));
    }

    private SellerCreditService service(Policy policy) {
        return new SellerCreditService(db.store, new SellerCreditService.SqlRoleOwnershipLookup(db.source), policy, db.clock::get,
                clearings::incrementAndGet);
    }

    private static Seller seller(long playerId) {
        return new Seller(playerId, "account-" + playerId, 1);
    }

    private static CompletedTradeFact trade(String orderId, Seller seller, long buyer, long settledAtMs) {
        return new CompletedTradeFact(orderId, seller, buyer, "account-" + buyer, 500, settledAtMs);
    }

    private static ReviewRequest review(CompletedTradeFact trade, String buyerIp, String buyerDevice, Rating rating) {
        return new ReviewRequest(trade, buyerIp, buyerDevice, rating, "");
    }

    private ReviewSubmission reviewBy(SellerCreditService credits, Seller seller, long buyer, String ip, String device,
            long settledAtMs, long nowMs) throws SQLException {
        db.player(buyer);
        return credits.submitReview(review(trade("order-" + buyer, seller, buyer, settledAtMs), ip, device, Rating.POSITIVE),
                nowMs, deadline());
    }

    private static Ruling ruling(String approvalId, long atMs) {
        return new Ruling(atMs, "alice", "ticket", approvalId.isEmpty() ? "" : "bob", approvalId);
    }

    private static boolean enter(SellerCreditService credits, Seller seller, String ip, String device, long atMs) throws SQLException {
        return credits.recordEnvironment(new EnvironmentEvent(seller, ip, device, atMs, false), deadline());
    }

    private void complete(SellerCreditService credits, CompletedTradeFact trade) throws SQLException {
        db.store.transaction(deadline(), c -> {
            CommerceStore.lockRoles(c, trade.seller().playerId());
            credits.recordCompletedTradeTx(c, trade);
            return null;
        });
    }

    private void transfer(SellerCreditService credits, long player, String account, long revision, long atMs) throws SQLException {
        db.transfer(player, account, revision);
        db.store.transaction(deadline(), c -> {
            CommerceStore.lockRoles(c, player);
            credits.onCharacterTransferredTx(c, new Seller(player, account, revision), atMs);
            return null;
        });
    }

    /** 常用一台 phone、常用网段 203.0.113.0/24 的档案。 */
    private static TradeSellerCreditRow.Builder familiar(long player) {
        return TradeSellerCreditRow.newBuilder().setSellerPlayerId(player).setOwnerAccount("account-" + player).setOwnerRevision(1)
                .setLastIp("203.0.113.10").setKnownDevicesJson("[\"phone\"]").setKnownNetworksJson("[\"203.0.113.0/24\"]");
    }

    private void insertReview(String orderId, long buyer, String account) throws SQLException {
        db.insert("trade_seller_review", TradeSellerReviewRow.newBuilder().setOrderId(orderId).setSellerPlayerId(1)
                .setBuyerPlayerId(buyer).setBuyerAccount(account).setBuyerIp("192.0.2.1").setBuyerDeviceId("dev-1").setRating(1)
                .setComment("good").build());
    }

    private TradeSellerCreditRow stored(long player) throws SQLException {
        return db.row(TradeSellerCreditRow.getDefaultInstance(), "trade_seller_credit", "seller_player_id=?", player);
    }

    private TradeSellerViolationRow violation(long commerceId) throws SQLException {
        return db.row(TradeSellerViolationRow.getDefaultInstance(), "trade_seller_violation", "commerce_id=?", commerceId);
    }

    private static void assertUntouched(TradeSellerCreditRow profile) {
        assertThat(profile.getCompletedOrders()).isZero();
        assertThat(profile.getPositiveReviews()).isZero();
        assertThat(profile.getCreditScore()).isEqualTo(SellerCreditService.INITIAL_SCORE);
    }

    private static void assertRefused(int tip, ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(Refusal.class, refused -> assertThat(refused.tip()).isEqualTo(tip));
    }

    private static void assertNotAllowed(ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOf(NotAllowedException.class);
    }

    private static Deadline deadline() {
        return Deadline.after(20_000);
    }
}
