package com.game.chat.metrics;

import com.game.discovery.workshard.GaugeFreshness;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * game-chat 的低基数指标。对应基线 {@code chat_send_total{channel,outcome}} / {@code chat_pull_total{channel,outcome}}
 * （全部组合启动即注册），另加每个客户端请求的耗时（与 gate / login / friend 同一套 SLO 桶）。
 * 不以 player_id 作标签；频道只取枚举（未知数值记 unknown）。线程安全。
 */
public final class ChatMetrics {

    static final String SENDS = "game.chat.sends";
    static final String PULLS = "game.chat.pulls";
    static final String REQUESTS = "game.chat.requests";
    static final String PLATFORM_RECHECKS = "game.chat.world.platform.rechecks";
    static final String PLATFORM_RECHECK_LAG = "game.chat.world.platform.recheck.lag.seconds";

    public static final String UNROUTED = "unrouted";

    static final Duration[] LATENCY_BUCKETS = {
            Duration.ofMillis(5), Duration.ofMillis(10), Duration.ofMillis(25), Duration.ofMillis(50),
            Duration.ofMillis(100), Duration.ofMillis(250), Duration.ofMillis(500), Duration.ofSeconds(1),
            Duration.ofMillis(2500), Duration.ofSeconds(5), Duration.ofSeconds(10)};

    public enum Channel { WORLD, PRIVATE, TEAM, SYSTEM, UNSPECIFIED, UNKNOWN }

    /** 一次发言 / 拉取的结局（同基线 svc.Outcome*）。 */
    public enum Outcome {
        /** 写入 / 拉取成功。 */
        OK,
        /** 同 request_id 重发且首发已写入：按成功回、不重复写。 */
        DUPLICATE,
        NO_SESSION,
        BAD_REQUEST,
        CHANNEL_UNAVAILABLE,
        TOO_LONG,
        RATE_LIMITED,
        WORLD_COOLDOWN,
        CONTENT_REJECTED,
        CONTENT_UNAVAILABLE,
        CONTACT_REJECTED,
        LEVEL_TOO_LOW,
        DUPLICATE_SPAM,
        PRIVATE_TARGET_LIMIT,
        STORAGE_ERROR
    }

    /** 一个客户端请求的结果（{@code game.chat.requests{result}}）。 */
    public enum RequestResult { OK, BUSINESS_ERROR, INTERNAL_ERROR, BAD_REQUEST, UNSUPPORTED }

    /** 世界频道异步平台补审结局（对齐 Go {@code chat_world_platform_recheck_total}）。 */
    public enum PlatformRecheckOutcome { PASSED, RETRACTED, GAVE_UP, UNAVAILABLE, ERROR }

    private final MeterRegistry registry;
    private final Map<Channel, Map<Outcome, Counter>> sends = new EnumMap<>(Channel.class);
    private final Map<Channel, Map<Outcome, Counter>> pulls = new EnumMap<>(Channel.class);
    private final Map<PlatformRecheckOutcome, Counter> platformRechecks = new EnumMap<>(PlatformRecheckOutcome.class);
    private final ConcurrentHashMap<String, Timer> requests = new ConcurrentHashMap<>();
    private final AtomicLong platformRecheckLagMs = new AtomicLong();
    private volatile GaugeFreshness platformRecheckLagFreshness;

    public ChatMetrics(MeterRegistry registry) {
        this.registry = registry;
        for (Channel channel : Channel.values()) {
            Map<Outcome, Counter> send = new EnumMap<>(Outcome.class);
            Map<Outcome, Counter> pull = new EnumMap<>(Outcome.class);
            for (Outcome outcome : Outcome.values()) {
                send.put(outcome, Counter.builder(SENDS).description("Chat send requests by channel and outcome")
                        .tag("channel", tag(channel)).tag("outcome", tag(outcome)).register(registry));
                pull.put(outcome, Counter.builder(PULLS).description("Chat history pulls by channel and outcome")
                        .tag("channel", tag(channel)).tag("outcome", tag(outcome)).register(registry));
            }
            sends.put(channel, send);
            pulls.put(channel, pull);
        }
        for (PlatformRecheckOutcome outcome : PlatformRecheckOutcome.values()) {
            platformRechecks.put(outcome, Counter.builder(PLATFORM_RECHECKS).description("Platform rechecks of world chat messages by outcome")
                    .tag("outcome", tag(outcome)).register(registry));
        }
        Gauge.builder(PLATFORM_RECHECK_LAG, platformRecheckLagMs, lag -> lag.get() / 1000.0)
                .description("Age in seconds of the oldest world chat message still waiting for its platform recheck outcome, 0 when none is waiting")
                .register(registry);
    }

    /** 开始轮询补审时调用一次：认领一直失败时，直接读滞后的告警要有人知道。 */
    public void expectPlatformRecheckLag() {
        platformRecheckLagFreshness = GaugeFreshness.expect(registry, "chat.platform_recheck_lag", Duration.ofMinutes(5));
    }

    public void worldPlatformRecheckLag(long lagMs) {
        platformRecheckLagMs.set(lagMs);
        if (platformRecheckLagFreshness != null) {
            platformRecheckLagFreshness.refreshed();
        }
    }

    public void worldPlatformRecheck(PlatformRecheckOutcome outcome) {
        platformRechecks.get(outcome).increment();
    }

    public void send(Channel channel, Outcome outcome) {
        sends.get(channel).get(outcome).increment();
    }

    public void pull(Channel channel, Outcome outcome) {
        pulls.get(channel).get(outcome).increment();
    }

    public Timer.Sample startTimer() {
        return Timer.start(registry);
    }

    public void requestCompleted(Timer.Sample sample, String method, RequestResult result) {
        String key = method + '\0' + result.name();
        Timer timer = requests.get(key);
        if (timer == null) {
            timer = requests.computeIfAbsent(key, k -> Timer.builder(REQUESTS)
                    .description("Time taken by chat to handle a client request, by method and result")
                    .tag("method", method).tag("result", tag(result))
                    .serviceLevelObjectives(LATENCY_BUCKETS).register(registry));
        }
        sample.stop(timer);
    }

    static String tag(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
