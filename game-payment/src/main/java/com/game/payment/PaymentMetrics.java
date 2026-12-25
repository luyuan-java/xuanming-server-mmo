package com.game.payment;

import com.game.discovery.workshard.GaugeFreshness;
import com.game.payment.channel.ChannelTypes.ChannelException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 支付服务低基数监控指标（绝不以玩家号、订单号、交易号作 label）。
 *
 * <p>计数器在启动时按全部取值预建为 0：用到才注册的话，第一次出现就是 1，{@code increase()} 看不到这一次，
 * 而「写库失败」「商城拒收」恰恰一次就该告警。
 */
public final class PaymentMetrics {

    private final MeterRegistry registry;
    private final AtomicReference<Double> mallOldestPendingSec = new AtomicReference<>(0.0);
    private final AtomicReference<Double> finalizeOldestPendingSec = new AtomicReference<>(0.0);
    private volatile GaugeFreshness mallOldestPendingFreshness;
    private volatile GaugeFreshness finalizeOldestPendingFreshness;

    public PaymentMetrics(MeterRegistry registry) {
        this.registry = registry;
        Gauge.builder("payment.mall.oldest.pending.seconds", mallOldestPendingSec, AtomicReference::get)
                .description("Age of the oldest payment fact the mall has not acknowledged yet")
                .register(registry);
        Gauge.builder("payment.finalize.oldest.pending.seconds", finalizeOldestPendingSec, AtomicReference::get)
                .description("Age of the oldest payment still waiting for the channel-side finalize call (Google consume)")
                .register(registry);
        List.of("bound", "refund_queued", "revision", "rejected", "retry").forEach(this::mallPushes);
        List.of("adult", "platform_managed", "reserved", "real_name_required", "under_8", "currency", "single_limit",
                "daily_limit", "monthly_limit", "lookup_failed", "late_payment_admitted", "late_payment_over_limit",
                "recounted_over_limit").forEach(this::minorGate);
    }

    /** 后台循环开着的进程起来时调用一次：两个「最老未完成」一直读不出来时，直接读它们的告警要有人知道。 */
    public void expectOldestPending() {
        mallOldestPendingFreshness = GaugeFreshness.expect(registry, "payment.mall_oldest_pending", Duration.ofMinutes(5));
        finalizeOldestPendingFreshness = GaugeFreshness.expect(registry, "payment.finalize_oldest_pending", Duration.ofMinutes(5));
    }

    /** 按启用的渠道预建各渠道的计数器。 */
    public void registerChannels(Collection<String> channels) {
        for (String channel : channels) {
            for (String op : List.of("prepare", "query", "close", "refund", "finalize", "history", "verify")) {
                List.of("ok", "rejected", "error").forEach(outcome -> channelCalls(channel, op, outcome));
            }
            List.of("handled", "rejected", "retry").forEach(outcome -> notifications(channel, outcome));
            List.of("created", "prepared", "closed").forEach(outcome -> intents(channel, outcome));
            List.of("recorded", "duplicate", "orphan", "conflict", "revoked", "reinstated", "store_error")
                    .forEach(outcome -> facts(channel, outcome));
            List.of("succeeded", "processing", "failed").forEach(outcome -> refunds(channel, outcome));
        }
    }

    public void observeChannelCall(String channel, String op, Throwable err) {
        String outcome;
        if (err == null) {
            outcome = "ok";
        } else if (err instanceof ChannelException ce && ce.kind() == ChannelException.Kind.CALL_ERROR) {
            outcome = "rejected";
        } else {
            outcome = "error";
        }
        channelCalls(channel, op, outcome).increment();
    }

    public void countNotification(String channel, String outcome) {
        notifications(channel, outcome).increment();
    }

    public void countIntent(String channel, String outcome) {
        intents(channel, outcome).increment();
    }

    public void countFact(String channel, String outcome) {
        facts(channel, outcome).increment();
    }

    public void countMallPush(String outcome) {
        mallPushes(outcome).increment();
    }

    public void countRefund(String channel, String outcome) {
        refunds(channel, outcome).increment();
    }

    public void countMinorGate(String outcome) {
        minorGate(outcome).increment();
    }

    public void setMallOldestPendingSeconds(double seconds) {
        mallOldestPendingSec.set(Math.max(0.0, seconds));
        if (mallOldestPendingFreshness != null) {
            mallOldestPendingFreshness.refreshed();
        }
    }

    public void setFinalizeOldestPendingSeconds(double seconds) {
        finalizeOldestPendingSec.set(Math.max(0.0, seconds));
        if (finalizeOldestPendingFreshness != null) {
            finalizeOldestPendingFreshness.refreshed();
        }
    }

    private Counter channelCalls(String channel, String op, String outcome) {
        return Counter.builder("payment.channel.calls")
                .description("Calls to payment channels by operation and outcome")
                .tag("channel", channel).tag("op", op).tag("outcome", outcome)
                .register(registry);
    }

    private Counter notifications(String channel, String outcome) {
        return Counter.builder("payment.notifications")
                .description("Channel notifications by outcome; retry asks the channel to send it again")
                .tag("channel", channel).tag("outcome", outcome)
                .register(registry);
    }

    private Counter intents(String channel, String outcome) {
        return Counter.builder("payment.intents")
                .description("Payment intents created, prepared and closed without a payment")
                .tag("channel", channel).tag("outcome", outcome)
                .register(registry);
    }

    private Counter facts(String channel, String outcome) {
        return Counter.builder("payment.facts")
                .description("Payment facts by outcome; orphan and conflict need manual handling, store_error is money without a record yet")
                .tag("channel", channel).tag("outcome", outcome)
                .register(registry);
    }

    private Counter mallPushes(String outcome) {
        return Counter.builder("payment.mall.pushes")
                .description("Payment facts pushed to the mall by outcome; rejected needs manual handling")
                .tag("outcome", outcome)
                .register(registry);
    }

    private Counter refunds(String channel, String outcome) {
        return Counter.builder("payment.refunds")
                .description("Refunds requested at the channels by outcome; failed needs manual handling")
                .tag("channel", channel).tag("outcome", outcome)
                .register(registry);
    }

    private Counter minorGate(String outcome) {
        return Counter.builder("payment.minor.gate")
                .description("Verdicts of the minor top-up limit gate; the over_limit outcomes need manual handling")
                .tag("outcome", outcome)
                .register(registry);
    }
}
