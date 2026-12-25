package com.game.inbox.metrics;

import com.game.inbox.notify.NotifyResult;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * game-inbox 的低基数指标（Micrometer，经 actuator 以 Prometheus 格式导出，名字里的点变成下划线、计数器带 {@code _total}）。
 * 指标名与 label 取值对齐 mmorpg {@code go/player_inbox/internal/metrics}（前缀 {@code player_inbox_} 换成本仓库的 {@code game_inbox_}；
 * mmorpg 设计 §9.4）。label 只用有限枚举，<b>不用 player_id</b>。告警规则在 {@code deploy/k8s/player-inbox-alerts.yaml}。线程安全。
 *
 * <ul>
 *   <li>计数器（每个副本各报一份，告警一律 {@code sum()}）：enqueue{type,result}、fetch{domain,fence}、ack{domain,result}、
 *       void{domain,reason,path}、notify{result}、cursor.ahead（收件箱库落后于存档）、cursor.behind（存档落后于收件箱）、fence.regressed、
 *       gift.refund.relay{result}、gift.revoke.relay{result}、gift.item.rejected.by.scene{type}（没有下一步会补上，非 0 即人工处理）、
 *       payloads.cleared；Java 增项 consumer.gate{result}（写前门禁的结论）、table.over.budget{table,kind}。启动时按封闭集合预置零值的是
 *       notify、consumer.gate 与三个赠礼计数，不带 label 的也从 0 起。</li>
 *   <li>扫描型 gauge（只由领导者产出，卸任时归零；告警与看板一律 {@code max()}）：open.items、oldest.open.age.seconds、delivered.unacked、
 *       delivered.unacked.oldest.seconds、delivered.unacked.stale、max.delivery.count、notify.backlog。停更由 {@code GaugeFreshness}
 *       的 inbox.scan_gauges 看着。</li>
 *   <li>各表的容量读数（领导者每小时一次，卸任时摘除）：table.rows{table}、table.bytes{table}，取自库的统计信息，是估数。</li>
 * </ul>
 */
public final class InboxMetrics {

    static final String ENQUEUE = "game.inbox.enqueue";
    static final String FETCH = "game.inbox.fetch";
    static final String ACK = "game.inbox.ack";
    static final String VOID = "game.inbox.void";
    static final String NOTIFY = "game.inbox.notify";
    static final String CURSOR_AHEAD = "game.inbox.cursor.ahead";
    static final String CURSOR_BEHIND = "game.inbox.cursor.behind";
    static final String FENCE_REGRESSED = "game.inbox.fence.regressed";
    static final String CONSUMER_GATE = "game.inbox.consumer.gate";
    static final String GIFT_REFUND_RELAY = "game.inbox.gift.refund.relay";
    static final String GIFT_REVOKE_RELAY = "game.inbox.gift.revoke.relay";
    static final String GIFT_ITEM_REJECTED = "game.inbox.gift.item.rejected.by.scene";
    static final String PAYLOADS_CLEARED = "game.inbox.payloads.cleared";
    static final String TABLE_OVER_BUDGET = "game.inbox.table.over.budget";

    /** 写前门禁的结论（{@code game.inbox.consumer.gate{result}}）。 */
    public static final List<String> CONSUMER_GATE_RESULTS = List.of("open", "closed", "error");

    /** 赠礼退款投递结局：前四个删行，其余保留重试。 */
    public static final List<String> GIFT_REFUND_RELAY_RESULTS = List.of("delivered", "duplicate", "sender_removed", "conflict", "reissued",
            "role_unverified", "full", "error", "rejected");
    /** 赠礼撤回处理结局：credit_missing / credit_unknown / conflict 转人工。 */
    public static final List<String> GIFT_REVOKE_RELAY_RESULTS = List.of("delivered", "duplicate", "not_needed", "recipient_removed",
            "credit_missing", "credit_unknown", "conflict", "waiting_credit", "reissued", "role_unverified", "full", "error", "rejected");

    /** 一轮扫描型 gauge 的读数（{@link #setScanGauges}）。 */
    public record ScanGauges(long openItems, double oldestOpenAgeSeconds, long deliveredUnacked, double deliveredUnackedOldestSeconds,
                             long deliveredUnackedStale, long maxDeliveryCount, long notifyBacklog) {

        public static final ScanGauges ZERO = new ScanGauges(0, 0, 0, 0, 0, 0, 0);
    }

    /** 一张表的容量读数，取自库的统计信息，是估数（{@link #setTableUsage}）。 */
    public record TableUsage(String table, long rows, long dataBytes, long avgRowBytes) {
    }

    private final MeterRegistry registry;
    private final AtomicReference<ScanGauges> scan = new AtomicReference<>(ScanGauges.ZERO);
    private final MultiGauge tableRows;
    private final MultiGauge tableBytes;

    public InboxMetrics(MeterRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry");
        for (NotifyResult result : NotifyResult.values()) {
            registry.counter(NOTIFY, "result", result.label());
        }
        CONSUMER_GATE_RESULTS.forEach(r -> registry.counter(CONSUMER_GATE, "result", r));
        GIFT_REFUND_RELAY_RESULTS.forEach(r -> registry.counter(GIFT_REFUND_RELAY, "result", r));
        GIFT_REVOKE_RELAY_RESULTS.forEach(r -> registry.counter(GIFT_REVOKE_RELAY, "result", r));
        List.of("cosmetic_gift_refund", "cosmetic_gift_revoke").forEach(t -> registry.counter(GIFT_ITEM_REJECTED, "type", t));
        registry.counter(PAYLOADS_CLEARED);
        registry.counter(CURSOR_AHEAD);
        registry.counter(CURSOR_BEHIND);
        registry.counter(FENCE_REGRESSED);
        gauge("game.inbox.open.items", () -> scan.get().openItems());
        gauge("game.inbox.oldest.open.age.seconds", () -> scan.get().oldestOpenAgeSeconds());
        gauge("game.inbox.delivered.unacked", () -> scan.get().deliveredUnacked());
        gauge("game.inbox.delivered.unacked.oldest.seconds", () -> scan.get().deliveredUnackedOldestSeconds());
        gauge("game.inbox.delivered.unacked.stale", () -> scan.get().deliveredUnackedStale());
        gauge("game.inbox.max.delivery.count", () -> scan.get().maxDeliveryCount());
        gauge("game.inbox.notify.backlog", () -> scan.get().notifyBacklog());
        tableRows = MultiGauge.builder("game.inbox.table.rows").register(registry);
        tableBytes = MultiGauge.builder("game.inbox.table.bytes").register(registry);
    }

    /** 不出指标（单测）。 */
    public static InboxMetrics noop() {
        return new InboxMetrics(new SimpleMeterRegistry());
    }

    private void gauge(String name, java.util.function.Supplier<Number> value) {
        Gauge.builder(name, () -> value.get().doubleValue()).register(registry);
    }

    public void enqueue(String type, String result) {
        registry.counter(ENQUEUE, "type", type, "result", result).increment();
    }

    public void fetch(String domain, String fence) {
        registry.counter(FETCH, "domain", domain, "fence", fence).increment();
    }

    public void ack(String domain, String result) {
        registry.counter(ACK, "domain", domain, "result", result).increment();
    }

    public void voided(String domain, String reason, String path) {
        registry.counter(VOID, "domain", domain, "reason", reason, "path", path).increment();
    }

    public void notifyResult(NotifyResult result) {
        registry.counter(NOTIFY, "result", result.label()).increment();
    }

    public void cursorAhead() {
        registry.counter(CURSOR_AHEAD).increment();
    }

    public void cursorBehind() {
        registry.counter(CURSOR_BEHIND).increment();
    }

    public void fenceRegressed() {
        registry.counter(FENCE_REGRESSED).increment();
    }

    public void consumerGate(String result) {
        registry.counter(CONSUMER_GATE, "result", result).increment();
    }

    public void giftRefundRelay(String result) {
        registry.counter(GIFT_REFUND_RELAY, "result", result).increment();
    }

    public void giftRevokeRelay(String result) {
        registry.counter(GIFT_REVOKE_RELAY, "result", result).increment();
    }

    public void giftItemRejectedByScene(String type) {
        registry.counter(GIFT_ITEM_REJECTED, "type", type).increment();
    }

    public void payloadsCleared(long rows) {
        registry.counter(PAYLOADS_CLEARED).increment(rows);
    }

    /** 一张表超出容量预算；kind = rows / bytes / avg_row_bytes。 */
    public void tableOverBudget(String table, String kind) {
        registry.counter(TABLE_OVER_BUDGET, "table", table, "kind", kind).increment();
    }

    /** 领导者刷新扫描型 gauge。 */
    public void setScanGauges(ScanGauges gauges) {
        scan.set(Objects.requireNonNull(gauges, "gauges"));
    }

    /** 领导者刷新各表的容量读数；这次没读到的表摘掉。 */
    public void setTableUsage(List<TableUsage> tables) {
        tableRows.register(tables.stream().<MultiGauge.Row<?>>map(t -> MultiGauge.Row.of(Tags.of("table", t.table()), t.rows())).toList(), true);
        tableBytes.register(tables.stream().<MultiGauge.Row<?>>map(t -> MultiGauge.Row.of(Tags.of("table", t.table()), t.dataBytes())).toList(),
                true);
    }

    /** 卸任时归零：避免 max() 聚合里留着卸任副本的旧值。 */
    public void resetLeaderGauges() {
        setScanGauges(ScanGauges.ZERO);
        setTableUsage(List.of());
    }

    public MeterRegistry registry() {
        return registry;
    }
}
