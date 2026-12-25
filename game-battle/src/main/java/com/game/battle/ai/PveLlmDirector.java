package com.game.battle.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.game.battle.engine.DungeonMonsterAi;
import com.game.battle.room.BattleScheduler;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 战斗节点 PvE 异步 LLM 慢脑导演（Java 21 标准 {@link HttpClient#sendAsync} + 逻辑线程回调，默认关闭）。
 *
 * <p>采用策略/适配器模式（{@link SlowBrainTransport}）隔离业务编排与异步 HTTP 传输：
 * 所有非阻塞网络 I/O 均在 JDK HttpClient 异步通道执行，完成后统一经 {@link BattleScheduler#execute}
 * 投递回 {@code battle-logic} 线程核对房间存活与回合/阶段 epoch，绝不阻塞逻辑线程。
 */
public final class PveLlmDirector {

    private static final Logger log = LoggerFactory.getLogger(PveLlmDirector.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    public static final int MIN_TIMEOUT_MS = 300;
    public static final int MAX_TIMEOUT_MS = 10_000;
    public static final int MIN_INTERVAL_ROUNDS = 1;
    public static final int MAX_INTERVAL_ROUNDS = 10;
    public static final int MIN_MAX_INFLIGHT = 1;
    public static final int MAX_MAX_INFLIGHT = 64;
    public static final int MIN_CIRCUIT_FAILURES = 1;
    public static final int MAX_CIRCUIT_FAILURES = 50;
    public static final int MIN_CIRCUIT_COOLDOWN_MS = 1_000;
    public static final int MAX_CIRCUIT_COOLDOWN_MS = 300_000;
    /** 响应体上限（同 C++ {@code kMaxHttpResponseBytes}），超出按传输失败记。 */
    static final int MAX_RESPONSE_BYTES = 256 * 1024;

    /** 慢脑配置（缺省关闭；密钥仅用于 Authorization 头，严禁进入日志或指标）。 */
    public record Config(
            boolean enabled,
            String baseUrl,
            String apiKey,
            String model,
            int timeoutMs,
            int intervalRounds,
            int maxInflight,
            int circuitFailureThreshold,
            int circuitCooldownMs) {

        public Config {
            baseUrl = baseUrl == null ? "" : baseUrl.trim();
            apiKey = apiKey == null ? "" : apiKey.trim();
            model = (model == null || model.isBlank()) ? "qwen2.5:3b" : model.trim();
            timeoutMs = clamp(timeoutMs, MIN_TIMEOUT_MS, MAX_TIMEOUT_MS);
            intervalRounds = clamp(intervalRounds, MIN_INTERVAL_ROUNDS, MAX_INTERVAL_ROUNDS);
            maxInflight = clamp(maxInflight, MIN_MAX_INFLIGHT, MAX_MAX_INFLIGHT);
            circuitFailureThreshold = clamp(circuitFailureThreshold, MIN_CIRCUIT_FAILURES, MAX_CIRCUIT_FAILURES);
            circuitCooldownMs = clamp(circuitCooldownMs, MIN_CIRCUIT_COOLDOWN_MS, MAX_CIRCUIT_COOLDOWN_MS);
        }

        public static Config fromEnv(Function<String, String> envLookup) {
            Function<String, String> lookup = envLookup != null ? envLookup : System::getenv;
            boolean enabled = parseBool(lookup.apply("MMORPG_PVE_LLM_ENABLED"), false);
            String baseUrl = nonNull(lookup.apply("MMORPG_PVE_LLM_BASE_URL"));
            String apiKey = nonNull(lookup.apply("MMORPG_PVE_LLM_API_KEY"));
            String model = nonNull(lookup.apply("MMORPG_PVE_LLM_MODEL"));
            int timeoutMs = parseInt(lookup.apply("MMORPG_PVE_LLM_TIMEOUT_MS"), 2500);
            int intervalRounds = parseInt(lookup.apply("MMORPG_PVE_LLM_INTERVAL_ROUNDS"), 3);
            int maxInflight = parseInt(lookup.apply("MMORPG_PVE_LLM_MAX_INFLIGHT"), 8);
            int circuitFailures = parseInt(lookup.apply("MMORPG_PVE_LLM_CIRCUIT_FAILURES"), 5);
            int circuitCooldownMs = parseInt(lookup.apply("MMORPG_PVE_LLM_CIRCUIT_COOLDOWN_MS"), 30_000);
            return new Config(enabled, baseUrl, apiKey, model, timeoutMs, intervalRounds, maxInflight,
                    circuitFailures, circuitCooldownMs);
        }
    }

    public record HttpRequestSpec(URI uri, String authorizationBearer, String bodyJson, Duration timeout) {
    }

    public record HttpResult(boolean transportOk, boolean timedOut, int statusCode, String body, String error) {
        public boolean ok() {
            return transportOk && !timedOut && statusCode >= 200 && statusCode < 300;
        }
    }

    /** 策略/适配器接缝：隔离慢脑编排与底层非阻塞 HTTP 实现。 */
    public interface SlowBrainTransport {
        CompletableFuture<HttpResult> sendAsync(HttpRequestSpec request);

        void cancelAll();
    }

    /** 基于 JDK 21 标准 {@link HttpClient#sendAsync} 的非阻塞默认传输（零额外依赖）。 */
    public static final class JdkHttpSlowBrainTransport implements SlowBrainTransport {
        private final HttpClient client;
        private final Set<CompletableFuture<?>> inFlight = ConcurrentHashMap.newKeySet();

        public JdkHttpSlowBrainTransport(Duration connectTimeout) {
            this.client = HttpClient.newBuilder()
                    .connectTimeout(connectTimeout == null ? Duration.ofSeconds(2) : connectTimeout)
                    .build();
        }

        @Override
        public CompletableFuture<HttpResult> sendAsync(HttpRequestSpec spec) {
            HttpRequest.Builder builder = HttpRequest.newBuilder(spec.uri())
                    .timeout(spec.timeout())
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header("User-Agent", "mmorpg-java-battle-slow-brain/1.0")
                    .POST(HttpRequest.BodyPublishers.ofString(spec.bodyJson()));
            if (spec.authorizationBearer() != null && !spec.authorizationBearer().isEmpty()) {
                builder.header("Authorization", "Bearer " + spec.authorizationBearer());
            }
            CompletableFuture<HttpResponse<String>> rawFuture =
                    client.sendAsync(builder.build(), responseInfo -> new LimitedBody());
            inFlight.add(rawFuture);
            return rawFuture.handle((resp, ex) -> {
                inFlight.remove(rawFuture);
                if (ex != null) {
                    Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                    boolean timedOut = cause instanceof TimeoutException
                            || cause instanceof java.net.http.HttpTimeoutException;
                    return new HttpResult(false, timedOut, 0, "", cause.getClass().getSimpleName());
                }
                return new HttpResult(true, false, resp.statusCode(), resp.body() == null ? "" : resp.body(), "");
            });
        }

        @Override
        public void cancelAll() {
            for (CompletableFuture<?> f : inFlight) {
                f.cancel(true);
            }
            inFlight.clear();
        }

        /** 超过 {@link #MAX_RESPONSE_BYTES} 立即取消订阅，不让对端用无限响应体撑大节点内存。 */
        private static final class LimitedBody implements HttpResponse.BodySubscriber<String> {
            private final HttpResponse.BodySubscriber<String> delegate =
                    HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8);
            private Flow.Subscription subscription;
            private long received;
            private boolean failed;

            @Override
            public CompletionStage<String> getBody() {
                return delegate.getBody();
            }

            @Override
            public void onSubscribe(Flow.Subscription value) {
                subscription = value;
                delegate.onSubscribe(value);
            }

            @Override
            public void onNext(List<ByteBuffer> chunks) {
                if (failed) {
                    return;
                }
                for (ByteBuffer chunk : chunks) {
                    received += chunk.remaining();
                }
                if (received > MAX_RESPONSE_BYTES) {
                    failed = true;
                    subscription.cancel();
                    delegate.onError(new IOException("slow-brain response body too large"));
                    return;
                }
                delegate.onNext(chunks);
            }

            @Override
            public void onError(Throwable error) {
                if (!failed) {
                    failed = true;
                    delegate.onError(error);
                }
            }

            @Override
            public void onComplete() {
                if (!failed) {
                    delegate.onComplete();
                }
            }
        }
    }

    @FunctionalInterface
    public interface DirectiveApplier {
        boolean apply(long battleId, DungeonMonsterAi.DirectorDirective directive);
    }

    public record MetricsSnapshot(
            long applied,
            long stale,
            long timeout,
            long transportError,
            long parseError,
            long rateLimited,
            long circuitOpenRejected,
            long concurrencyFullRejected,
            long inflight,
            boolean circuitOpen) {
    }

    private final BattleScheduler scheduler;
    private final Config config;
    private final URI parsedUri;
    private final boolean activeEnabled;
    private final SlowBrainTransport transport;
    private final LongSupplier monoMillis;
    private final AtomicBoolean stopped = new AtomicBoolean(false);

    // 以下状态严格只在 battle-logic 线程读写（scheduler.assertInLoop()）。
    private int consecutiveFailures;
    private volatile boolean circuitOpen;
    private boolean halfOpenProbeInFlight;
    private long circuitOpenUntilMs;
    // 计数只由 battle-logic 线程写；volatile 供指标抓取线程读。
    private volatile long appliedCount;
    private volatile long staleCount;
    private volatile long timeoutCount;
    private volatile long transportErrorCount;
    private volatile long parseErrorCount;
    private volatile long rateLimitedCount;
    private volatile long circuitOpenRejectedCount;
    private volatile long concurrencyFullRejectedCount;
    private volatile long inflightCount;

    public PveLlmDirector(BattleScheduler scheduler, Config config,
                          SlowBrainTransport transport, LongSupplier monoMillis) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.config = Objects.requireNonNull(config, "config");
        this.monoMillis = monoMillis != null ? monoMillis : () -> System.nanoTime() / 1_000_000L;
        URI uri = config.enabled() ? parseEndpointUrl(config.baseUrl()).orElse(null) : null;
        this.parsedUri = uri;
        if (config.enabled() && uri == null) {
            log.warn("pve_llm director disabled due to invalid MMORPG_PVE_LLM_BASE_URL");
            this.transport = null;
            this.activeEnabled = false;
        } else if (config.enabled()) {
            this.transport = transport != null
                    ? transport
                    : new JdkHttpSlowBrainTransport(Duration.ofMillis(Math.min(config.timeoutMs(), 2000)));
            this.activeEnabled = true;
            log.info("pve_llm slow-brain director enabled host={} port={} scheme={} model={} timeout_ms={} interval_rounds={} max_inflight={}",
                    uri.getHost(), effectivePort(uri), uri.getScheme(), config.model(),
                    config.timeoutMs(), config.intervalRounds(), config.maxInflight());
        } else {
            this.transport = null;
            this.activeEnabled = false;
        }
    }

    public boolean isEnabled() {
        return activeEnabled && !stopped.get();
    }

    public boolean shouldTriggerForRound(int roundIndex, DungeonMonsterAi.BossPhaseId phase,
                                         int lastTriggeredRound, DungeonMonsterAi.BossPhaseId lastTriggeredPhase) {
        if (!isEnabled() || roundIndex <= 0) {
            return false;
        }
        if (lastTriggeredRound <= 0) {
            return true;
        }
        if (lastTriggeredPhase != null && lastTriggeredPhase != phase) {
            return true;
        }
        return roundIndex >= lastTriggeredRound + config.intervalRounds();
    }

    public boolean requestAdvice(DungeonMonsterAi.TacticalSummary summary, DirectiveApplier applier) {
        scheduler.assertInLoop();
        if (!isEnabled() || parsedUri == null || transport == null || summary == null || applier == null) {
            return false;
        }
        long nowMs = monoMillis.getAsLong();
        if (isCircuitOpenOnLoop(nowMs)) {
            circuitOpenRejectedCount++;
            return false;
        }
        if (inflightCount >= config.maxInflight()) {
            halfOpenProbeInFlight = false;
            concurrencyFullRejectedCount++;
            return false;
        }

        String bodyJson = buildOpenAiChatRequestJson(summary, config.model());
        if (bodyJson.isEmpty()) {
            halfOpenProbeInFlight = false;
            parseErrorCount++;
            return false;
        }

        inflightCount++;
        boolean isHalfOpen = halfOpenProbeInFlight;
        long battleId = summary.battleId();
        int issuedRound = summary.roundIndex();
        int expectedPhase = summary.bossPhase().id();

        HttpRequestSpec req = new HttpRequestSpec(
                parsedUri, config.apiKey(), bodyJson, Duration.ofMillis(config.timeoutMs()));
        CompletableFuture<HttpResult> future;
        try {
            future = transport.sendAsync(req);
        } catch (RuntimeException ex) {
            inflightCount--;
            if (isHalfOpen) {
                halfOpenProbeInFlight = false;
            }
            transportErrorCount++;
            recordFailure(nowMs);
            return false;
        }
        if (future == null) {
            inflightCount--;
            if (isHalfOpen) {
                halfOpenProbeInFlight = false;
            }
            transportErrorCount++;
            recordFailure(nowMs);
            return false;
        }

        future.whenComplete((result, ex) -> {
            if (stopped.get()) {
                return;
            }
            HttpResult resolved = ex != null
                    ? new HttpResult(false, ex instanceof TimeoutException, 0, "", ex.getClass().getSimpleName())
                    : (result != null ? result : new HttpResult(false, false, 0, "", "null_response"));
            scheduler.execute(() -> onResponseOnLoop(battleId, issuedRound, expectedPhase, isHalfOpen, resolved, applier));
        });
        return true;
    }

    private void onResponseOnLoop(long battleId, int issuedRound, int expectedPhase,
                                  boolean isHalfOpen, HttpResult resp, DirectiveApplier applier) {
        if (inflightCount > 0) {
            inflightCount--;
        }
        if (isHalfOpen && halfOpenProbeInFlight) {
            halfOpenProbeInFlight = false;
        }
        if (stopped.get()) {
            return;
        }
        if (resp.timedOut()) {
            timeoutCount++;
            recordFailure(monoMillis.getAsLong());
            return;
        }
        if (resp.transportOk() && resp.statusCode() == 429) {
            rateLimitedCount++;
            recordFailure(monoMillis.getAsLong());
            log.warn("pve_llm advice rate-limited (429) battle_id={} issued_round={}",
                    Long.toUnsignedString(battleId), issuedRound);
            return;
        }
        if (!resp.ok()) {
            transportErrorCount++;
            recordFailure(monoMillis.getAsLong());
            return;
        }
        Optional<DungeonMonsterAi.DirectorDirective> parsed =
                parseOpenAiDirectorResponse(resp.body(), issuedRound, expectedPhase);
        if (parsed.isEmpty()) {
            parseErrorCount++;
            recordFailure(monoMillis.getAsLong());
            return;
        }
        recordSuccess();
        boolean applied = applier.apply(battleId, parsed.get());
        if (applied) {
            appliedCount++;
            log.info("pve_llm advice applied battle_id={} issued_round={} stance={} ttl_rounds={}",
                    Long.toUnsignedString(battleId), issuedRound, parsed.get().stance().wireName(),
                    parsed.get().ttlRounds());
        } else {
            staleCount++;
        }
    }

    public void stop() {
        stopped.set(true);
        if (transport != null) {
            transport.cancelAll();
        }
    }

    /** 计数快照，任意线程可调（{@code BattleMetrics#bindPveLlmDirector} 在抓取线程上读）。 */
    public MetricsSnapshot metricsSnapshot() {
        return new MetricsSnapshot(
                appliedCount, staleCount, timeoutCount, transportErrorCount, parseErrorCount,
                rateLimitedCount, circuitOpenRejectedCount, concurrencyFullRejectedCount,
                inflightCount, circuitOpen);
    }

    private boolean isCircuitOpenOnLoop(long nowMs) {
        if (!circuitOpen) {
            return false;
        }
        if (nowMs < circuitOpenUntilMs) {
            return true;
        }
        if (halfOpenProbeInFlight) {
            return true;
        }
        halfOpenProbeInFlight = true;
        return false;
    }

    private void recordSuccess() {
        consecutiveFailures = 0;
        circuitOpen = false;
        halfOpenProbeInFlight = false;
    }

    private void recordFailure(long nowMs) {
        consecutiveFailures++;
        if (halfOpenProbeInFlight || consecutiveFailures >= config.circuitFailureThreshold()) {
            boolean newlyOpened = !circuitOpen;
            circuitOpen = true;
            halfOpenProbeInFlight = false;
            circuitOpenUntilMs = nowMs + config.circuitCooldownMs();
            if (newlyOpened) {
                log.warn("pve_llm circuit breaker opened consecutive_failures={} cooldown_ms={}",
                        consecutiveFailures, config.circuitCooldownMs());
            }
        }
    }

    // ---------------------------------------------------------------- 纯工具函数（单测直调）

    public static Optional<URI> parseEndpointUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return Optional.empty();
        }
        String trimmed = rawUrl.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c <= 0x20 || c >= 0x7F || c == '#') {
                return Optional.empty();
            }
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        String scheme = uri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            return Optional.empty();
        }
        if (uri.getUserInfo() != null || uri.getHost() == null || uri.getHost().isBlank()) {
            return Optional.empty();
        }
        if (uri.getPort() != -1 && (uri.getPort() <= 0 || uri.getPort() > 65535)) {
            return Optional.empty();
        }
        if (uri.getRawPath() == null || uri.getRawPath().isEmpty()) {
            try {
                uri = URI.create(trimmed + "/v1/chat/completions");
            } catch (IllegalArgumentException e) {
                return Optional.empty();
            }
        }
        return Optional.of(uri);
    }

    public static String buildOpenAiChatRequestJson(DungeonMonsterAi.TacticalSummary summary, String model) {
        ObjectNode root = JSON.createObjectNode();
        root.put("model", model);
        root.put("temperature", 0.35);
        root.put("max_tokens", 180);

        StringBuilder prompt = new StringBuilder(512);
        prompt.append("Round=").append(summary.roundIndex())
                .append(" BossPhase=").append(summary.bossPhase().wireName())
                .append(" BossHpPct=").append(summary.bossHpPermyriad() / 100)
                .append(" Archetype=").append(summary.bossArchetype().wireName())
                .append(" AliveAllies=").append(summary.aliveMonsterCount())
                .append(" CurrentStance=").append(summary.activeStance().wireName())
                .append("\nEnemies:");
        for (DungeonMonsterAi.EnemyTargetDigest e : summary.enemies()) {
            prompt.append("\n- id=").append(Long.toUnsignedString(e.actorId()))
                    .append(e.isPlayer() ? " role=player" : " role=pet")
                    .append(" hp_pct=").append(e.hpPermyriad() / 100)
                    .append(e.controlled() ? " controlled=1" : " controlled=0")
                    .append(" defend_streak=").append(e.defendStreak())
                    .append(" healer_score=").append(e.healerScore())
                    .append(" dmg_score=").append(e.damageScore());
        }

        ArrayNode messages = root.putArray("messages");
        ObjectNode sys = messages.addObject();
        sys.put("role", "system");
        sys.put("content",
                "You are a turn-based RPG boss tactical director. Reply with ONE strict JSON object only, no markdown:\n"
                        + "{\"stance\":\"hunt_healer|burst_low_hp|disrupt_carry|fortify|pressure_all|none\","
                        + "\"preferred_target_id\":0,\"ttl_rounds\":3,"
                        + "\"weight_patch\":{\"focus_low_hp\":0,\"focus_healer\":0,\"focus_threat\":0,\"skill_bias\":0,\"defend_bias\":0},"
                        + "\"callout\":\"short in-character Chinese taunt <=20 chars\"}. "
                        + "Keep every weight_patch integer within [-4000,4000].");
        ObjectNode usr = messages.addObject();
        usr.put("role", "user");
        usr.put("content", prompt.toString());
        try {
            return JSON.writeValueAsString(root);
        } catch (Exception e) {
            return "";
        }
    }

    public static Optional<DungeonMonsterAi.DirectorDirective> parseOpenAiDirectorResponse(
            String responseBody, int issuedRound, int expectedPhase) {
        if (responseBody == null || responseBody.isBlank()) {
            return Optional.empty();
        }
        JsonNode outer;
        try {
            outer = JSON.readTree(responseBody);
        } catch (Exception e) {
            return Optional.empty();
        }
        if (outer == null || !outer.isObject()) {
            return Optional.empty();
        }

        JsonNode payload = null;
        JsonNode choices = outer.path("choices");
        if (choices.isArray() && !choices.isEmpty()) {
            String content = choices.get(0).path("message").path("content").asText("");
            String extracted = extractJsonObjectSlice(content);
            if (extracted == null) {
                return Optional.empty();
            }
            try {
                payload = JSON.readTree(extracted);
            } catch (Exception e) {
                return Optional.empty();
            }
        } else if (outer.has("stance") || outer.has("weight_patch")) {
            payload = outer;
        }
        if (payload == null || !payload.isObject()) {
            return Optional.empty();
        }

        boolean hasAnySignal = false;
        DungeonMonsterAi.Stance stance = DungeonMonsterAi.Stance.NONE;
        if (payload.has("stance") && payload.get("stance").isTextual()) {
            Optional<DungeonMonsterAi.Stance> parsed = DungeonMonsterAi.Stance.parse(payload.get("stance").asText());
            if (parsed.isPresent()) {
                stance = parsed.get();
                hasAnySignal = true;
            }
        }
        long preferredTargetId = readUnsignedLong(payload.get("preferred_target_id"));
        if (preferredTargetId != 0L) {
            hasAnySignal = true;
        }
        int rawTtl = readInt(payload, "ttl_rounds").orElse(0);
        int ttlRounds = rawTtl > 0 ? rawTtl : 3;

        JsonNode patchObj = payload.has("weight_patch") && payload.get("weight_patch").isObject()
                ? payload.get("weight_patch")
                : payload;
        OptionalInt focusLowHp = readInt(patchObj, "focus_low_hp");
        OptionalInt focusHealer = readInt(patchObj, "focus_healer");
        OptionalInt focusThreat = readInt(patchObj, "focus_threat");
        OptionalInt skillBias = readInt(patchObj, "skill_bias");
        OptionalInt defendBias = readInt(patchObj, "defend_bias");
        hasAnySignal |= focusLowHp.isPresent() || focusHealer.isPresent() || focusThreat.isPresent()
                || skillBias.isPresent() || defendBias.isPresent();

        String callout = payload.has("callout") && payload.get("callout").isTextual()
                ? payload.get("callout").asText("")
                : "";
        if (!callout.isEmpty()) {
            hasAnySignal = true;
        }
        if (!hasAnySignal) {
            return Optional.empty();
        }
        return Optional.of(DungeonMonsterAi.sanitizeAndClampDirective(new DungeonMonsterAi.DirectorDirective(
                issuedRound, expectedPhase, ttlRounds, stance, preferredTargetId,
                focusLowHp.orElse(0), focusHealer.orElse(0), focusThreat.orElse(0),
                skillBias.orElse(0), defendBias.orElse(0), callout)));
    }

    private static String extractJsonObjectSlice(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String trimmed = text.trim();
        if (trimmed.startsWith("```")) {
            int nl = trimmed.indexOf('\n');
            if (nl >= 0) {
                trimmed = trimmed.substring(nl + 1);
                int fenceEnd = trimmed.lastIndexOf("```");
                if (fenceEnd >= 0) {
                    trimmed = trimmed.substring(0, fenceEnd);
                }
                trimmed = trimmed.trim();
            }
        }
        int first = trimmed.indexOf('{');
        int last = trimmed.lastIndexOf('}');
        if (first < 0 || last < first) {
            return null;
        }
        return trimmed.substring(first, last + 1);
    }

    /** 数字四舍五入（.5 远离零）后夹进 int，同 C++ {@code ReadInt32Field}；缺字段或不是数字返回空。 */
    private static OptionalInt readInt(JsonNode obj, String name) {
        JsonNode node = obj.get(name);
        if (node == null || !node.isNumber() || !Double.isFinite(node.asDouble())) {
            return OptionalInt.empty();
        }
        double value = node.asDouble();
        // double 强转 int 自带夹取
        return OptionalInt.of((int) Math.copySign(Math.round(Math.abs(value)), value));
    }

    private static long readUnsignedLong(JsonNode node) {
        if (node == null || node.isNull()) {
            return 0L;
        }
        if (node.isNumber()) {
            long v = node.asLong(0L);
            return v >= 0L ? v : 0L;
        }
        if (node.isTextual()) {
            try {
                return Long.parseUnsignedLong(node.asText().trim());
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }
        return 0L;
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    private static boolean parseBool(String raw, boolean defaultValue) {
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        String v = raw.trim().toLowerCase(Locale.ROOT);
        if ("1".equals(v) || "true".equals(v) || "yes".equals(v) || "on".equals(v)) {
            return true;
        }
        if ("0".equals(v) || "false".equals(v) || "no".equals(v) || "off".equals(v)) {
            return false;
        }
        return defaultValue;
    }

    private static int parseInt(String raw, int defaultValue) {
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }
}
