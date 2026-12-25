package com.game.trade.metrics;

import com.game.discovery.asset.AssetOpWakeSubscriber;
import com.game.discovery.asset.PendingClass;
import com.game.discovery.workshard.GaugeFreshness;
import com.game.trade.commerce.CommerceEvents;
import com.game.trade.dispatch.TradeMethods;
import com.game.trade.store.JdbcListingStore;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * game-trade 的低基数指标（Micrometer，经 actuator 以 Prometheus 格式导出；trade-spec §6.2，T11）。指标名与标签只在这里定义。
 *
 * <ul>
 *   <li>{@code game_trade_requests_seconds{method, result}} ← grpcstats + serverbase 的 {@code rpc_duration_seconds} / {@code rpc_inband_*}：
 *       {@code method} 只取 {@link TradeMethods#CLIENT_REQUESTS} 的 4 个方法、{@link TradeMethods#SEED_LISTING}（199 上行，只会计 forbidden /
 *       bad_request / unauthenticated）与 {@link #UNROUTED}；</li>
 *   <li>{@code game_trade_home_zone_lookups_total{result=ok|unmapped|error}} ← {@code trade_home_zone_lookup_total}（home_zone.go:46-61）；</li>
 *   <li>{@code game_trade_seed_listings_total{result=ok|rejected|error}} ← {@code trade_seed_listing_total}（admin_logic.go:57、:66-77、:123）；</li>
 *   <li>{@code game_trade_favorite_retries_total}（Java 增项）：收藏写入撞 1213 / 1205 / 9007 整条重跑的次数；</li>
 *   <li>{@code game_trade_seller_credit_cleared_total} ← {@code trade_seller_credit_cleared_total}：陌生网段上出现陌生设备、店铺信用被清 0 的次数；</li>
 *   <li>{@code game_trade_admin_requests_total{op, status}}（Java 增项）：播种接口的 HTTP 审计，op 只取已知接口；
 *       工作线程池 {@code executor_*{name="trade-worker"}} 由池自己绑定；</li>
 *   <li>{@code game_trade_commerce_*} ← {@code trade_commerce_tick_row_failures_total}、{@code trade_commerce_quarantined_total}、
 *       {@code trade_commerce_market_match_failures_total}、{@code trade_commerce_tick_truncated_total}：合同推进与撮合；</li>
 *   <li>{@code game_trade_assetop_*} ← {@code trade_asset_op_*}：资产指令的投递、停放、放弃、唤醒与清理。{@code stream} 只取
 *       {@code trade_debit}、{@code trade_credit} 与 {@code other}。含义见 {@link CommerceEvents}，告警在 {@code deploy/k8s/game-service-alerts.yaml}。</li>
 * </ul>
 *
 * <p>全部可能出现的标签组合启动时预建为 0（基线 StartMetrics，servicecontext.go:377-386：不预建的话「从没出错」与「指标不存在」分不开，
 * {@code rate(...) > 0} 的告警既不报警也不报错）。<b>标签基数</b>（AGENTS.md §5）：不以 player_id / listing_id / zone 作标签。线程安全、不抛异常。
 */
public final class TradeMetrics implements JdbcListingStore.Events, CommerceEvents {

    static final String REQUESTS = "game.trade.requests";
    static final String HOME_ZONE_LOOKUPS = "game.trade.home.zone.lookups";
    static final String SEED_LISTINGS = "game.trade.seed.listings";
    static final String FAVORITE_RETRIES = "game.trade.favorite.retries";
    static final String ADMIN_REQUESTS = "game.trade.admin.requests";
    static final String SELLER_CREDIT_CLEARED = "game.trade.seller.credit.cleared";
    static final String COMMERCE_ROW_FAILURES = "game.trade.commerce.row.failures";
    static final String COMMERCE_QUARANTINED = "game.trade.commerce.quarantined";
    static final String COMMERCE_MATCH_FAILURES = "game.trade.commerce.match.failures";
    static final String COMMERCE_TICK_TRUNCATED = "game.trade.commerce.tick.truncated";
    static final String ASSET_OP_UNKNOWN = "game.trade.assetop.unknown";
    static final String ASSET_OP_OUTCOME_FLIP = "game.trade.assetop.outcome.flip";
    static final String ASSET_OP_PARTIAL = "game.trade.assetop.partial";
    static final String ASSET_OP_POISON = "game.trade.assetop.poison";
    static final String ASSET_OP_STORE_ERRORS = "game.trade.assetop.store.errors";
    static final String ASSET_OP_PENDING_AGE = "game.trade.assetop.pending.oldest.age.seconds";
    static final String ASSET_OP_PENDING_ROWS = "game.trade.assetop.pending.rows";
    static final String ASSET_OP_ABANDONED = "game.trade.assetop.abandoned";
    static final String ASSET_OP_ABANDON_SKIPPED = "game.trade.assetop.abandon.skipped";
    static final String ASSET_OP_WAKE = "game.trade.assetop.wake";
    static final String ASSET_OP_WAKE_SHARDS = "game.trade.assetop.wake.subscribed.shards";
    static final String ASSET_OP_CLEANED = "game.trade.assetop.cleanup.deleted";

    private static final List<String> STREAMS = List.of("trade_debit", "trade_credit", "other");

    /** 不认识的消息号（契约里没有，或有但不归 trade）。 */
    public static final String UNROUTED = "unrouted";

    /** 播种接口的 op 标签（{@code /admin/trade/seed-listing}）；其余路径一律 {@link #ADMIN_OP_OTHER}。 */
    public static final String ADMIN_OP_SEED_LISTING = "seed_listing";
    public static final String ADMIN_OP_OTHER = "other";
    private static final List<String> ADMIN_OPS = List.of(ADMIN_OP_SEED_LISTING, ADMIN_OP_OTHER);

    /** 预建的 HTTP 状态（过滤器的 503 / 401 / 400，控制器的 403 / 400 / 200，处理中抛异常的 500）；别的状态首次出现时再建（状态码本身有界）。 */
    static final List<String> ADMIN_STATUSES = List.of("200", "400", "401", "403", "500", "503");

    /** 与 gate / login / friend / guild 同一套 SLO 桶（5ms～10s）。 */
    static final Duration[] LATENCY_BUCKETS = {
            Duration.ofMillis(5), Duration.ofMillis(10), Duration.ofMillis(25), Duration.ofMillis(50),
            Duration.ofMillis(100), Duration.ofMillis(250), Duration.ofMillis(500), Duration.ofSeconds(1),
            Duration.ofMillis(2500), Duration.ofSeconds(5), Duration.ofSeconds(10)};

    /** 一个客户端请求的结果（{@code game.trade.requests{result}}，trade-spec §5.3）。 */
    public enum RequestResult {
        /** 应答体没有 error_message（成功）。 */
        OK,
        /** 应答体是非故障的 tip（in-band 业务拒绝：1005 / 20000–20003）。 */
        BUSINESS_ERROR,
        /** 应答体是 in-band 1003：存储 / 归属区故障、范围配置非法、预算到期、处理器异常。 */
        INTERNAL_ERROR,
        /** 工作队列满，或请求在队列里等过了预算（in-band 1003，不带原因串；T7）。 */
        OVERLOADED,
        /** 请求体解析失败（含 proto3 非法 UTF-8；信封 1003）。 */
        BAD_REQUEST,
        /** 会话没有绑定玩家（player_id = 0；信封 1003，T6）。 */
        UNAUTHENTICATED,
        /** 上行 199 TradeAdmin.SeedListing（信封 1003；基线 PermissionDenied）。 */
        FORBIDDEN,
        /** 不认识的号（信封 1013 / 1006）。 */
        UNSUPPORTED
    }

    /** 一次归属区查询的结局（home_zone.go:46-61）。 */
    public enum LookupResult { OK, UNMAPPED, ERROR }

    /** 一次播种调用的结局（admin_logic.go：非 dev/test、参数非法、卖家无归属区 → rejected；归属区 / 发号 / 插入故障 → error）。 */
    public enum SeedResult { OK, REJECTED, ERROR }

    private final MeterRegistry registry;
    private final ConcurrentHashMap<String, Timer> requests = new ConcurrentHashMap<>();
    private final Map<LookupResult, Counter> lookups = new EnumMap<>(LookupResult.class);
    private final Map<SeedResult, Counter> seeds = new EnumMap<>(SeedResult.class);
    private final Counter favoriteRetries;
    private final Counter sellerCreditCleared;
    private final ConcurrentHashMap<String, Counter> adminRequests = new ConcurrentHashMap<>();
    private final Map<String, Counter> contractFailures;
    private final Counter contractsQuarantined;
    private final Map<String, Counter> matchFailures;
    private final Counter ticksTruncated;
    private final Map<String, Counter> opsUnknown;
    private final Map<String, Counter> opOutcomeFlips;
    private final Map<String, Counter> opsPartial;
    private final Counter opsPoisoned;
    private final Map<String, Counter> opStoreErrors;
    /** 流标签 → 类 → 读数。 */
    private final Map<String, Map<PendingClass, AtomicLong>> pendingAgeSeconds;
    private final Map<String, Map<PendingClass, AtomicLong>> pendingRows;
    /** 全部流与类由同一次查询给出，读失败时都不更新。 */
    private final GaugeFreshness oldestPendingFreshness;
    private final Map<String, Counter> opsAbandoned;
    private final Map<String, Counter> abandonsSkipped;
    private final Map<String, Counter> wakes;
    private final AtomicInteger wakeShards = new AtomicInteger();
    private final Counter opsCleaned;

    public TradeMetrics(MeterRegistry registry) {
        this.registry = registry;
        // 请求：只预建可能出现的组合（4 个 C2S 进工作线程池；199 只会被拒；不认识的号只会 unsupported）
        for (String method : TradeMethods.CLIENT_REQUESTS) {
            for (RequestResult result : List.of(RequestResult.OK, RequestResult.BUSINESS_ERROR, RequestResult.INTERNAL_ERROR,
                    RequestResult.OVERLOADED, RequestResult.BAD_REQUEST, RequestResult.UNAUTHENTICATED)) {
                timer(method, result);
            }
        }
        for (String adminMethod : TradeMethods.FORBIDDEN_ADMIN_METHODS) {
            for (RequestResult result : List.of(RequestResult.FORBIDDEN, RequestResult.BAD_REQUEST, RequestResult.UNAUTHENTICATED)) {
                timer(adminMethod, result);
            }
        }
        timer(UNROUTED, RequestResult.UNSUPPORTED);

        for (LookupResult result : LookupResult.values()) {
            lookups.put(result, Counter.builder(HOME_ZONE_LOOKUPS)
                    .description("Home zone lookups; unmapped means the player row or its zone_id is missing, error means the read failed or ran out of time")
                    .tag("result", tagValue(result)).register(registry));
        }
        for (SeedResult result : SeedResult.values()) {
            seeds.put(result, Counter.builder(SEED_LISTINGS)
                    .description("Development seed-listing calls; rejected means not dev/test, invalid input or a seller without a home zone, error means a dependency failed")
                    .tag("result", tagValue(result)).register(registry));
        }
        this.favoriteRetries = Counter.builder(FAVORITE_RETRIES)
                .description("Favorite writes retried after a deadlock, lock timeout or write conflict; expected to stay near zero")
                .register(registry);
        this.sellerCreditCleared = Counter.builder(SELLER_CREDIT_CLEARED)
                .description("Seller credits cleared because an unfamiliar device appeared on an unfamiliar network; the log names the seller")
                .register(registry);
        for (String op : ADMIN_OPS) {
            for (String status : ADMIN_STATUSES) {
                adminCounter(op, status);
            }
        }
        this.contractFailures = counters(COMMERCE_ROW_FAILURES, "Contracts that failed to advance, by failure class", "class",
                CommerceEvents.CONTRACT_FAILURES);
        this.contractsQuarantined = counter(COMMERCE_QUARANTINED, "Contracts moved to manual handling");
        this.matchFailures = counters(COMMERCE_MATCH_FAILURES, "Order book matching failures, by failure class", "class",
                CommerceEvents.CONTRACT_FAILURES);
        this.ticksTruncated = counter(COMMERCE_TICK_TRUNCATED, "Rounds that ran out of time with due contracts left");
        this.opsUnknown = counters(ASSET_OP_UNKNOWN, "Asset ops the scene answered with an unknown outcome", "stream", STREAMS);
        this.opOutcomeFlips = counters(ASSET_OP_OUTCOME_FLIP, "Asset ops that got contradicting outcomes", "stream", STREAMS);
        this.opsPartial = counters(ASSET_OP_PARTIAL, "Asset ops that were only partially applied", "stream", STREAMS);
        this.opsPoisoned = counter(ASSET_OP_POISON, "Asset op rows that cannot be decoded and were not sent");
        this.opStoreErrors = counters(ASSET_OP_STORE_ERRORS, "Asset op row or ledger access failures, by step", "op",
                CommerceEvents.STORE_OPS);
        this.oldestPendingFreshness = GaugeFreshness.expect(registry, "trade.assetop_pending_age", Duration.ofMinutes(5));
        this.pendingAgeSeconds = pendingGauges(ASSET_OP_PENDING_AGE,
                "Age of the oldest pending asset op by class, 0 when there is none; every replica reports the same table, aggregate with max");
        this.pendingRows = pendingGauges(ASSET_OP_PENDING_ROWS,
                "Pending asset ops by class among the 10000 due soonest; every replica reports the same table, aggregate with max");
        this.opsAbandoned = counters(ASSET_OP_ABANDONED, "Debits abandoned after proving the scene never saw them", "stream", STREAMS);
        this.abandonsSkipped = counters(ASSET_OP_ABANDON_SKIPPED, "Abandon candidates that were kept, by reason", "reason",
                CommerceEvents.ABANDON_SKIPS);
        this.wakes = counters(ASSET_OP_WAKE, "Player landing wake-ups, by result", "result",
                Arrays.stream(AssetOpWakeSubscriber.Result.values()).map(AssetOpWakeSubscriber.Result::label).toList());
        this.opsCleaned = counter(ASSET_OP_CLEANED, "Terminal asset op rows deleted after the retention period");
    }

    private Counter counter(String name, String description) {
        return Counter.builder(name).description(description).register(registry);
    }

    private Map<String, Counter> counters(String name, String description, String tag, List<String> values) {
        Map<String, Counter> result = new HashMap<>();
        for (String value : values) {
            result.put(value, Counter.builder(name).description(description).tag(tag, value).register(registry));
        }
        return result;
    }

    private Map<String, Map<PendingClass, AtomicLong>> pendingGauges(String name, String description) {
        Map<String, Map<PendingClass, AtomicLong>> result = new HashMap<>();
        for (String stream : STREAMS) {
            Map<PendingClass, AtomicLong> byClass = new EnumMap<>(PendingClass.class);
            for (PendingClass pendingClass : PendingClass.values()) {
                var value = new AtomicLong();
                byClass.put(pendingClass, value);
                Gauge.builder(name, value, AtomicLong::get).description(description)
                        .tag("stream", stream).tag("class", pendingClass.label()).register(registry);
            }
            result.put(stream, byClass);
        }
        return result;
    }

    private static String streamTag(int stream) {
        return switch (stream) {
            case 3 -> "trade_debit";
            case 4 -> "trade_credit";
            default -> "other";
        };
    }

    @Override
    public void contractFailed(String category) {
        contractFailures.get(category).increment();
    }

    @Override
    public void contractQuarantined() {
        contractsQuarantined.increment();
    }

    @Override
    public void matchFailed(String category) {
        matchFailures.get(category).increment();
    }

    @Override
    public void tickTruncated() {
        ticksTruncated.increment();
    }

    @Override
    public void opUnknown(int stream) {
        opsUnknown.get(streamTag(stream)).increment();
    }

    @Override
    public void opOutcomeFlip(int stream) {
        opOutcomeFlips.get(streamTag(stream)).increment();
    }

    @Override
    public void opPartial(int stream) {
        opsPartial.get(streamTag(stream)).increment();
    }

    @Override
    public void opPoisoned() {
        opsPoisoned.increment();
    }

    @Override
    public void opStoreError(String op) {
        opStoreErrors.get(op).increment();
    }

    @Override
    public void pendingOps(int stream, PendingClass pendingClass, long rows, long oldestAgeSeconds) {
        pendingRows.get(streamTag(stream)).get(pendingClass).set(rows);
        pendingAgeSeconds.get(streamTag(stream)).get(pendingClass).set(oldestAgeSeconds);
        oldestPendingFreshness.refreshed();
    }

    @Override
    public void opAbandoned(int stream) {
        opsAbandoned.get(streamTag(stream)).increment();
    }

    @Override
    public void opAbandonSkipped(String reason) {
        abandonsSkipped.get(reason).increment();
    }

    @Override
    public void opsCleaned(int count) {
        opsCleaned.increment(count);
    }

    @Override
    public void wake(AssetOpWakeSubscriber.Result result) {
        wakes.get(result.label()).increment();
    }

    /** 首次订阅时才建这条指标：没开交易写面的进程不订阅，建了的话「订阅片数不足」会一直报。 */
    @Override
    public void subscribedShards(int count) {
        wakeShards.set(count);
        Gauge.builder(ASSET_OP_WAKE_SHARDS, wakeShards, AtomicInteger::get)
                .description("Player landing wake-up shards this replica is subscribed to").register(registry);
    }

    public Timer.Sample startTimer() {
        return Timer.start(registry);
    }

    /** 记一次客户端请求的耗时与结果（从受理到应答，含工作队列排队）。 */
    public void requestCompleted(Timer.Sample sample, String method, RequestResult result) {
        sample.stop(timer(method, result));
    }

    public void homeZoneLookup(LookupResult result) {
        lookups.get(result).increment();
    }

    public void seedListing(SeedResult result) {
        seeds.get(result).increment();
    }

    @Override
    public void favoriteRetry() {
        favoriteRetries.increment();
    }

    public void sellerCreditCleared() {
        sellerCreditCleared.increment();
    }

    /** 管理端口 /admin/** 的一次调用（op 由调用方从已知路径映射，不得传任意路径）。 */
    public void adminRequest(String op, int status) {
        String normalized = ADMIN_OP_SEED_LISTING.equals(op) ? op : ADMIN_OP_OTHER;
        adminCounter(normalized, Integer.toString(status)).increment();
    }

    private Timer timer(String method, RequestResult result) {
        String key = method + '\0' + result.name();
        Timer timer = requests.get(key);
        if (timer == null) {
            timer = requests.computeIfAbsent(key, k -> Timer.builder(REQUESTS)
                    .description("Client request latency and result, from acceptance to reply, queueing included")
                    .tag("method", method).tag("result", tagValue(result))
                    .serviceLevelObjectives(LATENCY_BUCKETS)
                    .register(registry));
        }
        return timer;
    }

    private Counter adminCounter(String op, String status) {
        String key = op + '\0' + status;
        Counter counter = adminRequests.get(key);
        if (counter == null) {
            counter = adminRequests.computeIfAbsent(key, k -> Counter.builder(ADMIN_REQUESTS)
                    .description("Management port calls by HTTP status, authentication failures included")
                    .tag("op", op).tag("status", status).register(registry));
        }
        return counter;
    }

    static String tagValue(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
