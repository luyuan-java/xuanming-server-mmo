package com.game.trade.commerce;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.game.proto.AssetBundle;
import com.game.proto.ItemGrant;
import com.game.proto.trade.TradeCommerceWorkflow;
import com.game.trade.store.pb.TradeCommerceRow;
import org.junit.jupiter.api.Test;

/** 验证官方商城订单渠道撤单扣回、争议胜诉补发、余额不足转人工与扣回页游标校验。 */
class OfficialReversalTest {

    private static final CommerceRules.Policy POLICY = new CommerceRules.Policy(
            java.util.Set.of(0), java.util.Set.of(1001), java.util.Set.of(), true, java.util.List.of());

    private static AssetBundle bundle() {
        return AssetBundle.newBuilder()
                .addItems(ItemGrant.newBuilder().setConfigId(1001).setCount(2))
                .build();
    }

    @Test
    void 已发货订单撤单扣回成功收敛REVERSED_争议胜诉rev2补发收敛DELIVERED() {
        var r = TradeCommerceRow.newBuilder().setKind(1).setStatus(CommerceRules.DELIVERING).setBuyerPlayerId(42L);
        var w = TradeCommerceWorkflow.newBuilder()
                .setStage(CommerceRules.STAGE_OFFICIAL_DELIVER)
                .setOfficialBundle(bundle());

        // 首次发货
        CommerceRules.plan(r, w, 1000L, POLICY);
        assertThat(w.getLegsCount()).isEqualTo(1);
        assertThat(w.getLegs(0).getRole()).isEqualTo("official_credit");
        assertThat(w.getLegs(0).getStream()).isEqualTo(4);
        w.getLegsBuilder(0).setOutcome(2);
        CommerceRules.plan(r, w, 1001L, POLICY);
        assertThat(r.getStatus()).isEqualTo(CommerceRules.SETTLED);
        assertThat(w.getStage()).isEqualTo("done");

        // rev=1 渠道撤单 -> 建立扣回腿 official_reverse_1 (stream=3)
        w.setPaymentRevision(1).setPaymentRevoked(true).setStage(CommerceRules.STAGE_OFFICIAL_DELIVER);
        r.setStatus(CommerceRules.DELIVERING);
        CommerceRules.plan(r, w, 2000L, POLICY);
        assertThat(w.getLegsCount()).isEqualTo(2);
        assertThat(w.getLegs(1).getRole()).isEqualTo("official_reverse_1");
        assertThat(w.getLegs(1).getStream()).isEqualTo(3);
        assertThat(CommerceRules.isOfficialReverseLeg(w.getLegs(1).getRole())).isTrue();
        assertThat(CommerceRules.officialReversalState(r.build(), w.build())).isEmpty();

        // 扣回成功 -> CANCELLED + official_reversed -> 回执 REVERSED
        w.getLegsBuilder(1).setOutcome(2);
        CommerceRules.plan(r, w, 2001L, POLICY);
        assertThat(r.getStatus()).isEqualTo(CommerceRules.CANCELLED);
        assertThat(w.getStage()).isEqualTo(CommerceRules.STAGE_OFFICIAL_REVERSED);
        assertThat(CommerceRules.officialReversalState(r.build(), w.build())).isEqualTo("REVERSED");

        // rev=2 争议胜诉 -> 建立补发腿 official_regrant_2 (stream=4) -> 成功后 DELIVERED
        w.setPaymentRevision(2).setPaymentRevoked(false).setStage(CommerceRules.STAGE_OFFICIAL_DELIVER);
        r.setStatus(CommerceRules.DELIVERING);
        CommerceRules.plan(r, w, 3000L, POLICY);
        assertThat(w.getLegsCount()).isEqualTo(3);
        assertThat(w.getLegs(2).getRole()).isEqualTo("official_regrant_2");
        assertThat(w.getLegs(2).getStream()).isEqualTo(4);
        w.getLegsBuilder(2).setOutcome(2);
        CommerceRules.plan(r, w, 3001L, POLICY);
        assertThat(r.getStatus()).isEqualTo(CommerceRules.SETTLED);
        assertThat(CommerceRules.officialReversalState(r.build(), w.build())).isEqualTo("DELIVERED");
    }

    @Test
    void 道具已用掉扣回被拒转人工MANUAL_未发货前撤单零资产腿直接REVERSED() {
        // 1. 已发货后道具被消耗，扣回腿被拒 -> 转 MANUAL
        var r = TradeCommerceRow.newBuilder().setKind(1).setStatus(CommerceRules.DELIVERING).setBuyerPlayerId(42L);
        var w = TradeCommerceWorkflow.newBuilder()
                .setStage(CommerceRules.STAGE_OFFICIAL_DELIVER)
                .setOfficialBundle(bundle())
                .setPaymentRevision(1).setPaymentRevoked(true);
        w.addLegsBuilder().setRole("official_credit").setPlayerId(42L).setStream(4).setBundle(bundle()).setOutcome(2);
        CommerceRules.plan(r, w, 1000L, POLICY);
        w.getLegsBuilder(1).setOutcome(3); // REJECTED
        CommerceRules.plan(r, w, 1001L, POLICY);
        assertThat(r.getStatus()).isEqualTo(CommerceRules.MANUAL);
        assertThat(CommerceRules.officialReversalState(r.build(), w.build())).isEqualTo("MANUAL");

        // 2. 尚未发货就收到 rev=1 撤单 -> 零资产腿直接收敛 REVERSED
        var unissued = TradeCommerceRow.newBuilder().setKind(1).setStatus(CommerceRules.DELIVERING).setBuyerPlayerId(42L);
        var unissuedWf = TradeCommerceWorkflow.newBuilder()
                .setStage(CommerceRules.STAGE_OFFICIAL_DELIVER)
                .setOfficialBundle(bundle())
                .setPaymentRevision(1).setPaymentRevoked(true);
        CommerceRules.plan(unissued, unissuedWf, 2000L, POLICY);
        assertThat(unissuedWf.getLegsCount()).isZero();
        assertThat(unissued.getStatus()).isEqualTo(CommerceRules.CANCELLED);
        assertThat(CommerceRules.officialReversalState(unissued.build(), unissuedWf.build())).isEqualTo("REVERSED");
    }

    @Test
    void 发放被拒_订单不交付由商城退原款_之后付款再被撤销只等零资产收敛() {
        var r = TradeCommerceRow.newBuilder().setKind(1).setStatus(CommerceRules.DELIVERING).setBuyerPlayerId(42L);
        var w = TradeCommerceWorkflow.newBuilder().setStage(CommerceRules.STAGE_OFFICIAL_DELIVER).setOfficialBundle(bundle());
        CommerceRules.plan(r, w, 1000L, POLICY);
        w.getLegsBuilder(0).setOutcome(3);
        CommerceRules.plan(r, w, 1001L, POLICY);

        assertThat(w.getStage()).isEqualTo(CommerceRules.STAGE_OFFICIAL_REFUND);
        assertThat(r.getStatus()).isEqualTo(CommerceRules.CANCELLED);
        assertThat(CommerceRules.officialDeliveryState(r.build(), w)).isEqualTo("REFUND_PENDING");
        assertThat(CommerceRules.officialReversalState(r.build(), w)).isEqualTo("REFUND_PENDING");

        w.setPaymentRevision(1).setPaymentRevoked(true).setStage(CommerceRules.STAGE_OFFICIAL_DELIVER);
        r.setStatus(CommerceRules.DELIVERING);
        CommerceRules.plan(r, w, 2000L, POLICY);
        assertThat(w.getStage()).isEqualTo(CommerceRules.STAGE_OFFICIAL_REVERSED);
        assertThat(w.getLegsCount()).as("没发到过，就没有东西可扣").isEqualTo(1);
        assertThat(CommerceRules.officialReversalState(r.build(), w)).isEqualTo("REVERSED");
        assertThat(CommerceRules.officialDeliveryState(r.build(), w)).isEqualTo("VOIDED");
    }

    @Test
    void 交付待办只问原发放到没到() {
        assertThat(deliveryState(CommerceRules.DELIVERING, CommerceRules.STAGE_OFFICIAL_DELIVER, 0)).as("还没有结论").isEmpty();
        assertThat(deliveryState(CommerceRules.SETTLED, "done", 2)).isEqualTo("DELIVERED");
        assertThat(deliveryState(CommerceRules.CANCELLED, CommerceRules.STAGE_OFFICIAL_REVERSED, 2)).as("发到过又扣回，归扣回待办").isEqualTo("DELIVERED");
        assertThat(deliveryState(CommerceRules.CANCELLED, CommerceRules.STAGE_OFFICIAL_REVERSED, 3)).isEqualTo("VOIDED");
        assertThat(deliveryState(CommerceRules.CANCELLED, CommerceRules.STAGE_OFFICIAL_REFUND, 3)).isEqualTo("REFUND_PENDING");
        assertThat(deliveryState(CommerceRules.CANCELLED, CommerceRules.STAGE_OFFICIAL_WRITTEN_OFF, 2)).isEqualTo("MANUAL");
        assertThat(deliveryState(CommerceRules.MANUAL, "manual", 2)).isEqualTo("MANUAL");
    }

    private static String deliveryState(int status, String stage, int creditOutcome) {
        var w = TradeCommerceWorkflow.newBuilder().setStage(stage);
        w.addLegsBuilder().setRole(CommerceRules.OFFICIAL_CREDIT_ROLE).setPlayerId(42L).setStream(4).setOutcome(creditOutcome);
        return CommerceRules.officialDeliveryState(TradeCommerceRow.newBuilder().setKind(1).setStatus(status).build(), w);
    }

    /** 对拍 Go TestOfficialBundleIsItemsOrCurrency。 */
    @Test
    void 官方发放物是物品或货币二选一_银两种类0也算货币_其余组合一律拒绝() {
        var item = OfficialMallClient.officialBundle(grant(10, 2, 0, 0));
        assertThat(item.getItemsList()).singleElement().satisfies(i -> {
            assertThat(i.getConfigId()).isEqualTo(10);
            assertThat(i.getCount()).isEqualTo(2);
        });
        assertThat(item.getCurrenciesCount()).isZero();
        var diamonds = OfficialMallClient.officialBundle(grant(0, 0, 1, 60));
        assertThat(diamonds.getCurrenciesList()).singleElement().satisfies(c -> {
            assertThat(c.getCurrencyType()).isEqualTo(1);
            assertThat(c.getAmount()).isEqualTo(60);
        });
        assertThat(diamonds.getItemsCount()).isZero();
        assertThat(OfficialMallClient.officialBundle(grant(0, 0, 0, 5)).getCurrencies(0).getCurrencyType()).isZero();
        for (var bad : java.util.List.of(grant(0, 0, 0, 0), grant(10, 0, 0, 0), grant(10, 4097, 0, 0), grant(10, 1, 0, 1),
                grant(0, 0, 999, 1), grant(0, 0, 1, 0))) {
            assertThatThrownBy(() -> OfficialMallClient.officialBundle(bad)).as("%s", bad)
                    .isInstanceOfSatisfying(CommerceRules.Refusal.class, r -> assertThat(r.tip()).isEqualTo(CommerceRules.INVALID));
        }
    }

    private static com.fasterxml.jackson.databind.JsonNode grant(int itemConfigId, int itemCount, int currencyType, long currencyAmount) {
        return new ObjectMapper().valueToTree(java.util.Map.of("itemConfigId", itemConfigId, "itemCount", itemCount,
                "currencyType", currencyType, "currencyAmount", currencyAmount));
    }

    /** 对拍 Go TestMallAnswerVersionIsStrictlyMonotonicAcrossReversals。 */
    @Test
    void 商城订单版本号随付款修订来回翻转只增不减() {
        record Step(String state, int revision) {}
        long previous = 0;
        for (var step : java.util.List.of(new Step("AWAITING_PAYMENT", 0), new Step("DELIVERY_PENDING", 0), new Step("DELIVERED", 0),
                new Step("REVERSING", 1), new Step("REVERSED", 1), new Step("REVERSING", 2), new Step("DELIVERED", 2), new Step("MANUAL", 2))) {
            long version = OfficialMallClient.orderVersion(step.revision(), OfficialMallClient.orderState(step.state()));
            assertThat(version).as("%s", step).isGreaterThan(previous);
            previous = version;
        }
    }

    @Test
    void 扣回页校验拒绝修订号与entitled奇偶冲突() throws Exception {
        ObjectMapper json = new ObjectMapper();
        var bad = json.readTree("""
                {"entries":[{"intent":{"orderId":"11111111-1111-1111-1111-111111111111"},"revision":1,"entitled":true,"cursor":""}]}
                """);
        assertThatThrownBy(() -> OfficialMallClient.reversalPage(bad, ""))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("奇偶");

        var ok = json.readTree("""
                {"entries":[{"intent":{"orderId":"11111111-1111-1111-1111-111111111111"},"revision":1,"entitled":false,"cursor":""}]}
                """);
        var entries = OfficialMallClient.reversalPage(ok, "");
        assertThat(entries).hasSize(1);
        assertThat(entries.getFirst().revision()).isEqualTo(1);
        assertThat(entries.getFirst().entitled()).isFalse();
    }

    @Test
    void 待办页须按订单号升序_游标是本项订单号_只有末项能是空串() throws Exception {
        String a = "11111111-1111-1111-1111-111111111111", b = "22222222-2222-2222-2222-222222222222";
        assertThat(OfficialMallClient.deliveryPage(page(a, a, b, ""), ""))
                .extracting(OfficialMallClient.DeliveryEntry::cursor).containsExactly(a, "");
        assertThat(OfficialMallClient.deliveryPage(page(b, b), a)).hasSize(1);
        for (var bad : java.util.List.of(page(b, b, a, ""), page(a, a, a, ""), page(a, "", b, ""), page(a, b, b, ""))) {
            assertThatThrownBy(() -> OfficialMallClient.deliveryPage(bad, "")).isInstanceOf(IllegalStateException.class);
        }
        // 商城没有接着上一页往后给
        assertThatThrownBy(() -> OfficialMallClient.deliveryPage(page(a, a), a)).isInstanceOf(IllegalStateException.class);
    }

    /** 依次给出每一项的订单号与游标。 */
    private static com.fasterxml.jackson.databind.JsonNode page(String... orderThenCursor) {
        var page = new ObjectMapper().createObjectNode();
        var entries = page.putArray("entries");
        for (int i = 0; i < orderThenCursor.length; i += 2) {
            var entry = entries.addObject().put("cursor", orderThenCursor[i + 1]);
            entry.putObject("intent").put("orderId", orderThenCursor[i]);
        }
        return page;
    }
}
