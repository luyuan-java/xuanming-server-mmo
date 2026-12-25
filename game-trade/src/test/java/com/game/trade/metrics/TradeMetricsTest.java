package com.game.trade.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.discovery.asset.AssetOpWakeSubscriber;
import com.game.discovery.asset.PendingClass;
import com.game.trade.commerce.CommerceEvents;
import com.game.trade.dispatch.TradeMethods;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * 指标的预建与标签基数（trade-spec §6；基线 StartMetrics 预建全部 result 序列，servicecontext.go:377-386）：启动即存在、计数为 0；
 * 标签值只取固定集合，不含 player_id / listing_id / zone。
 */
class TradeMetricsTest {

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final TradeMetrics metrics = new TradeMetrics(meters);

    @Test
    void 全部序列启动即预建为0() {
        for (String method : TradeMethods.CLIENT_REQUESTS) {
            for (String result : List.of("ok", "business_error", "internal_error", "overloaded", "bad_request", "unauthenticated")) {
                assertThat(meters.get("game.trade.requests").tag("method", method).tag("result", result).timer().count())
                        .as(method + "/" + result).isZero();
            }
        }
        for (String adminMethod : TradeMethods.FORBIDDEN_ADMIN_METHODS) {
            for (String result : List.of("forbidden", "bad_request", "unauthenticated")) {
                assertThat(meters.get("game.trade.requests").tag("method", adminMethod).tag("result", result).timer())
                        .as(adminMethod + "/" + result).isNotNull();
            }
        }
        assertThat(meters.get("game.trade.requests").tag("method", TradeMetrics.UNROUTED).tag("result", "unsupported").timer())
                .isNotNull();
        for (String result : List.of("ok", "unmapped", "error")) {
            assertThat(meters.get("game.trade.home.zone.lookups").tag("result", result).counter().count()).isZero();
        }
        for (String result : List.of("ok", "rejected", "error")) {
            assertThat(meters.get("game.trade.seed.listings").tag("result", result).counter().count()).isZero();
        }
        assertThat(meters.get("game.trade.favorite.retries").counter().count()).isZero();
        for (String op : List.of("seed_listing", "seller_environment", "seller_violation", "other")) {
            for (String status : List.of("200", "400", "401", "403", "500", "503")) {
                assertThat(meters.get("game.trade.admin.requests").tag("op", op).tag("status", status).counter().count()).isZero();
            }
        }
    }

    @Test
    void 计数与计时() {
        Timer.Sample sample = metrics.startTimer();
        metrics.requestCompleted(sample, TradeMethods.BROWSE_LISTINGS, TradeMetrics.RequestResult.OK);
        metrics.homeZoneLookup(TradeMetrics.LookupResult.UNMAPPED);
        metrics.seedListing(TradeMetrics.SeedResult.ERROR);
        metrics.favoriteRetry();
        metrics.adminRequest(TradeMetrics.ADMIN_OP_SEED_LISTING, 404);
        metrics.adminRequest("/任意路径", 200);

        assertThat(meters.get("game.trade.requests").tag("method", TradeMethods.BROWSE_LISTINGS).tag("result", "ok").timer().count())
                .isEqualTo(1);
        assertThat(meters.get("game.trade.home.zone.lookups").tag("result", "unmapped").counter().count()).isEqualTo(1);
        assertThat(meters.get("game.trade.seed.listings").tag("result", "error").counter().count()).isEqualTo(1);
        assertThat(meters.get("game.trade.favorite.retries").counter().count()).isEqualTo(1);
        assertThat(meters.get("game.trade.admin.requests").tag("op", "seed_listing").tag("status", "404").counter().count()).isEqualTo(1);
        assertThat(meters.get("game.trade.admin.requests").tag("op", "other").tag("status", "200").counter().count())
                .as("未知 op 一律归 other").isEqualTo(1);
    }

    @Test
    void 合同与资产指令的每个类别都有序列_流号归到两个流与其他() {
        for (String category : CommerceEvents.CONTRACT_FAILURES) {
            metrics.contractFailed(category);
            metrics.matchFailed(category);
            assertThat(count("game.trade.commerce.row.failures", "class", category)).isEqualTo(1);
            assertThat(count("game.trade.commerce.match.failures", "class", category)).isEqualTo(1);
        }
        for (String op : CommerceEvents.STORE_OPS) {
            metrics.opStoreError(op);
            assertThat(count("game.trade.assetop.store.errors", "op", op)).isEqualTo(1);
        }
        for (String reason : CommerceEvents.ABANDON_SKIPS) {
            metrics.opAbandonSkipped(reason);
            assertThat(count("game.trade.assetop.abandon.skipped", "reason", reason)).isEqualTo(1);
        }
        for (AssetOpWakeSubscriber.Result result : AssetOpWakeSubscriber.Result.values()) {
            metrics.wake(result);
            assertThat(count("game.trade.assetop.wake", "result", result.label())).isEqualTo(1);
        }
        for (int stream : new int[] {3, 4, 4, 9}) {
            metrics.opPartial(stream);
        }
        assertThat(count("game.trade.assetop.partial", "stream", "trade_debit")).isEqualTo(1);
        assertThat(count("game.trade.assetop.partial", "stream", "trade_credit")).isEqualTo(2);
        assertThat(count("game.trade.assetop.partial", "stream", "other")).isEqualTo(1);

        metrics.pendingOps(3, PendingClass.OFFLINE, 7, 90_000);
        assertThat(pending("rows", "trade_debit", "offline")).isEqualTo(7);
        assertThat(pending("oldest.age.seconds", "trade_debit", "offline")).isEqualTo(90_000);
        assertThat(pending("rows", "trade_debit", "online_retry")).as("别的类不受影响").isZero();
        assertThat(pending("oldest.age.seconds", "trade_credit", "offline")).as("别的流不受影响").isZero();

        assertThat(meters.find("game.trade.assetop.wake.subscribed.shards").gauge()).as("没订阅过就没有这条，免得误报片数不足").isNull();
        metrics.subscribedShards(20);
        metrics.subscribedShards(32);
        assertThat(meters.get("game.trade.assetop.wake.subscribed.shards").gauge().value()).isEqualTo(32);
    }

    private double count(String name, String tag, String value) {
        return meters.get(name).tag(tag, value).counter().count();
    }

    private double pending(String reading, String stream, String pendingClass) {
        return meters.get("game.trade.assetop.pending." + reading).tag("stream", stream).tag("class", pendingClass).gauge().value();
    }

    @Test
    void 标签集合有界() {
        Set<String> tagKeys = new HashSet<>();
        for (Meter meter : meters.getMeters()) {
            meter.getId().getTags().forEach(tag -> tagKeys.add(tag.getKey()));
        }
        tagKeys.remove("le"); // SLO 桶的边界（SimpleMeterRegistry 把直方图桶暴露成带 le 的计量），取值是固定的 11 个桶
        assertThat(tagKeys).containsExactlyInAnyOrder("method", "result", "op", "status", "class", "stream", "reason", "reading");
        Set<String> methods = new HashSet<>();
        meters.get("game.trade.requests").timers().forEach(t -> methods.add(t.getId().getTag("method")));
        Set<String> allowed = new HashSet<>(TradeMethods.CLIENT_REQUESTS);
        allowed.addAll(TradeMethods.FORBIDDEN_ADMIN_METHODS);
        allowed.add(TradeMetrics.UNROUTED);
        assertThat(methods).isEqualTo(allowed);
    }
}
