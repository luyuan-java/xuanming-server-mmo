package com.game.battle.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.battle.engine.DungeonMonsterAi;
import com.game.battle.room.BattleScheduler;
import com.game.battle.room.Cancellable;
import com.game.battle.testing.ManualBattleScheduler;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Java 版异步 PvE LLM 慢脑导演单测（对齐 C++ pve_llm_director_test.cpp）。 */
class PveLlmDirectorTest {

    private static final class FakeTransport implements PveLlmDirector.SlowBrainTransport {
        final Deque<CompletableFuture<PveLlmDirector.HttpResult>> pending = new ArrayDeque<>();
        int sendCount;
        int cancelCount;

        @Override
        public CompletableFuture<PveLlmDirector.HttpResult> sendAsync(PveLlmDirector.HttpRequestSpec request) {
            sendCount++;
            CompletableFuture<PveLlmDirector.HttpResult> f = new CompletableFuture<>();
            pending.add(f);
            return f;
        }

        @Override
        public void cancelAll() {
            cancelCount++;
            pending.forEach(f -> f.cancel(true));
            pending.clear();
        }

        void completeNext(PveLlmDirector.HttpResult result) {
            CompletableFuture<PveLlmDirector.HttpResult> next = pending.poll();
            assertThat(next).isNotNull();
            next.complete(result);
        }
    }

    private static DungeonMonsterAi.TacticalSummary sampleSummary(long battleId, int round) {
        return new DungeonMonsterAi.TacticalSummary(
                battleId,
                round,
                0x8000000000000001L,
                201,
                DungeonMonsterAi.BossPhaseId.OPENING,
                8500,
                DungeonMonsterAi.Archetype.TACTICIAN,
                2,
                1,
                DungeonMonsterAi.Stance.NONE,
                List.of(9701),
                List.of(new DungeonMonsterAi.EnemyTargetDigest(9102L, true, 7500, false, 0, 10000, 3000)));
    }

    private static PveLlmDirector.Config enabledConfig(int maxInflight, int failureThreshold, int cooldownMs) {
        return new PveLlmDirector.Config(
                true,
                "http://127.0.0.1:11434/v1/chat/completions",
                "",
                "qwen2.5:3b",
                1500,
                3,
                maxInflight,
                failureThreshold,
                cooldownMs);
    }

    private static PveLlmDirector.HttpResult okOpenAi(String contentJson) {
        String escaped = contentJson.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
        String body = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"" + escaped + "\"}}]}";
        return new PveLlmDirector.HttpResult(true, false, 200, body, "");
    }

    @Test
    void 端点URL校验支持Http与Https并拒绝非法格式() {
        assertThat(PveLlmDirector.parseEndpointUrl("http://127.0.0.1:11434/v1/chat/completions")).isPresent();
        assertThat(PveLlmDirector.parseEndpointUrl("https://api.groq.com/openai/v1/chat/completions")).isPresent();
        assertThat(PveLlmDirector.parseEndpointUrl("ftp://example.com/v1")).isEmpty();
        assertThat(PveLlmDirector.parseEndpointUrl("https://user:pass@api.groq.com/v1")).isEmpty();
        assertThat(PveLlmDirector.parseEndpointUrl("http://bad host/v1")).isEmpty();
    }

    @Test
    void 解析OpenAI响应剥离Markdown围栏并硬夹紧权重() {
        String fenced = """
                ```json
                {"stance":"hunt_healer","preferred_target_id":"9102","ttl_rounds":9,
                 "weight_patch":{"focus_healer":99999,"focus_low_hp":-88888,"skill_bias":1200},
                 "callout":"别躲后面偷奶！"}
                ```
                """;
        var parsed = PveLlmDirector.parseOpenAiDirectorResponse(okOpenAi(fenced).body(), 3, 2).orElseThrow();
        assertThat(parsed.issuedRound()).isEqualTo(3);
        assertThat(parsed.expectedPhase()).isEqualTo(2);
        assertThat(parsed.stance()).isEqualTo(DungeonMonsterAi.Stance.HUNT_HEALER);
        assertThat(parsed.preferredTargetId()).isEqualTo(9102L);
        assertThat(parsed.ttlRounds()).isEqualTo(DungeonMonsterAi.MAX_DIRECTOR_TTL_ROUNDS);
        assertThat(parsed.focusHealerDelta()).isEqualTo(DungeonMonsterAi.MAX_DIRECTOR_WEIGHT_DELTA);
        assertThat(parsed.focusLowHpDelta()).isEqualTo(-DungeonMonsterAi.MAX_DIRECTOR_WEIGHT_DELTA);
        assertThat(parsed.skillBiasDelta()).isEqualTo(1200);
        assertThat(parsed.callout()).isEqualTo("别躲后面偷奶！");
        assertThat(PveLlmDirector.parseOpenAiDirectorResponse("not json", 1, 2)).isEmpty();
    }

    @Test
    void 整数字段四舍五入并夹进int_不是数字的忽略() {
        var parsed = PveLlmDirector.parseOpenAiDirectorResponse(okOpenAi("""
                {"ttl_rounds":1.6,"weight_patch":{"focus_threat":-1200.5,"focus_low_hp":99999999999,"skill_bias":"12"}}
                """).body(), 3, 2).orElseThrow();
        assertThat(parsed.ttlRounds()).isEqualTo(2);
        assertThat(parsed.focusThreatDelta()).isEqualTo(-1201);
        assertThat(parsed.focusLowHpDelta()).isEqualTo(DungeonMonsterAi.MAX_DIRECTOR_WEIGHT_DELTA);
        assertThat(parsed.skillBiasDelta()).isZero();
    }

    @Test
    void 响应体超过上限按传输失败收场() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            // 长度传 0 = 分块发送，对端不带 Content-Length
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(new byte[PveLlmDirector.MAX_RESPONSE_BYTES + 1]);
            } catch (java.io.IOException expected) {
                // 客户端超限即断开，写到一半失败是预期
            }
        });
        server.start();
        try {
            var uri = java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions");
            var result = new PveLlmDirector.JdkHttpSlowBrainTransport(java.time.Duration.ofSeconds(2))
                    .sendAsync(new PveLlmDirector.HttpRequestSpec(uri, "", "{}", java.time.Duration.ofSeconds(5)))
                    .get(10, TimeUnit.SECONDS);
            assertThat(result.transportOk()).isFalse();
            assertThat(result.timedOut()).isFalse();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void 异步建议新鲜生效且过期战场记为Stale不触发熔断() {
        ManualBattleScheduler scheduler = new ManualBattleScheduler(1_000_000L);
        FakeTransport transport = new FakeTransport();
        PveLlmDirector director = new PveLlmDirector(scheduler, enabledConfig(4, 2, 5000), transport, () -> 1000L);

        AtomicReference<DungeonMonsterAi.DirectorDirective> applied = new AtomicReference<>();
        assertThat(director.requestAdvice(sampleSummary(1001L, 2), (bid, dir) -> {
            assertThat(bid).isEqualTo(1001L);
            applied.set(dir);
            return true;
        })).isTrue();
        assertThat(director.metricsSnapshot().inflight()).isEqualTo(1L);

        transport.completeNext(okOpenAi("{\"stance\":\"burst_low_hp\",\"weight_patch\":{\"focus_low_hp\":1500}}"));
        scheduler.runPending();
        assertThat(applied.get()).isNotNull();
        assertThat(applied.get().stance()).isEqualTo(DungeonMonsterAi.Stance.BURST_LOW_HP);
        assertThat(director.metricsSnapshot().applied()).isEqualTo(1L);
        assertThat(director.metricsSnapshot().inflight()).isZero();

        // 过期 epoch（applier 返回 false）记 stale，不开熔断
        assertThat(director.requestAdvice(sampleSummary(1002L, 1), (bid, dir) -> false)).isTrue();
        transport.completeNext(okOpenAi("{\"stance\":\"fortify\"}"));
        scheduler.runPending();
        assertThat(director.metricsSnapshot().stale()).isEqualTo(1L);
        assertThat(director.metricsSnapshot().circuitOpen()).isFalse();
    }

    @Test
    void 连续429触发熔断且冷却到期后允许半开探测恢复() {
        ManualBattleScheduler scheduler = new ManualBattleScheduler(1_000_000L);
        FakeTransport transport = new FakeTransport();
        AtomicLong nowMs = new AtomicLong(100_000L);
        PveLlmDirector director = new PveLlmDirector(scheduler, enabledConfig(4, 2, 5000), transport, nowMs::get);

        for (int i = 0; i < 2; i++) {
            assertThat(director.requestAdvice(sampleSummary(9L, 1), (bid, dir) -> true)).isTrue();
            transport.completeNext(new PveLlmDirector.HttpResult(true, false, 429, "", ""));
            scheduler.runPending();
        }
        assertThat(director.metricsSnapshot().circuitOpen()).isTrue();
        assertThat(director.metricsSnapshot().rateLimited()).isEqualTo(2L);

        // 冷却期内拒绝
        assertThat(director.requestAdvice(sampleSummary(9L, 1), (bid, dir) -> true)).isFalse();
        assertThat(director.metricsSnapshot().circuitOpenRejected()).isEqualTo(1L);

        // 冷却到期后允许唯一半开探测
        nowMs.addAndGet(6_000L);
        assertThat(director.requestAdvice(sampleSummary(9L, 1), (bid, dir) -> true)).isTrue();
        assertThat(director.requestAdvice(sampleSummary(9L, 1), (bid, dir) -> true)).isFalse();
        transport.completeNext(okOpenAi("{\"stance\":\"pressure_all\"}"));
        scheduler.runPending();
        assertThat(director.metricsSnapshot().circuitOpen()).isFalse();
        assertThat(director.metricsSnapshot().applied()).isEqualTo(1L);
    }

    @Test
    void 并发上限拦截超额请求且停机先Stop后滞后回调零副作用() {
        ManualBattleScheduler scheduler = new ManualBattleScheduler(1_000_000L);
        FakeTransport transport = new FakeTransport();
        PveLlmDirector director = new PveLlmDirector(scheduler, enabledConfig(1, 5, 5000), transport, () -> 1000L);

        AtomicBoolean applyCalled = new AtomicBoolean(false);
        assertThat(director.requestAdvice(sampleSummary(1L, 1), (bid, dir) -> {
            applyCalled.set(true);
            return true;
        })).isTrue();
        assertThat(director.requestAdvice(sampleSummary(2L, 1), (bid, dir) -> true)).isFalse();
        assertThat(director.metricsSnapshot().concurrencyFullRejected()).isEqualTo(1L);

        CompletableFuture<PveLlmDirector.HttpResult> stolen = transport.pending.peek();
        assertThat(stolen).isNotNull();
        director.stop();
        // 即使底层有滞后回调到达，也必须被静默丢弃
        stolen.complete(okOpenAi("{\"stance\":\"hunt_healer\"}"));
        scheduler.runPending();
        assertThat(applyCalled.get()).isFalse();
    }

    @Test
    void 真实JdkHttpClient回环端到端走完异步请求与解析() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<String> seenAuth = new AtomicReference<>("");
        server.createContext("/v1/chat/completions", exchange -> {
            seenAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = ("{\"choices\":[{\"message\":{\"content\":\"{\\\"stance\\\":\\\"disrupt_carry\\\","
                    + "\\\"weight_patch\\\":{\\\"focus_threat\\\":2200},\\\"callout\\\":\\\"封住主力！\\\"}\"}}]}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            CountDownLatch latch = new CountDownLatch(1);
            AtomicReference<DungeonMonsterAi.DirectorDirective> got = new AtomicReference<>();
            Thread testThread = Thread.currentThread();
            ConcurrentLinkedQueue<Runnable> queue = new ConcurrentLinkedQueue<>();
            BattleScheduler scheduler = new BattleScheduler() {
                @Override
                public boolean inLoop() {
                    return Thread.currentThread() == testThread;
                }

                @Override
                public void execute(Runnable task) {
                    queue.add(task);
                }

                @Override
                public Cancellable after(long delayMs, Runnable task) {
                    return () -> {};
                }

                @Override
                public Cancellable every(long periodMs, Runnable task) {
                    return () -> {};
                }

                @Override
                public int pendingTasks() {
                    return queue.size();
                }
            };
            PveLlmDirector.Config cfg = new PveLlmDirector.Config(
                    true, "http://127.0.0.1:" + port + "/v1/chat/completions", "test-secret",
                    "qwen2.5:3b", 2000, 3, 4, 5, 5000);
            PveLlmDirector director = new PveLlmDirector(scheduler, cfg, null, null);
            assertThat(director.requestAdvice(sampleSummary(5555L, 1), (bid, dir) -> {
                got.set(dir);
                latch.countDown();
                return true;
            })).isTrue();

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (latch.getCount() > 0 && System.nanoTime() < deadline) {
                Runnable task;
                while ((task = queue.poll()) != null) {
                    task.run();
                }
                Thread.sleep(10);
            }
            assertThat(latch.getCount()).isZero();
            assertThat(got.get().stance()).isEqualTo(DungeonMonsterAi.Stance.DISRUPT_CARRY);
            assertThat(got.get().focusThreatDelta()).isEqualTo(2200);
            assertThat(got.get().callout()).isEqualTo("封住主力！");
            assertThat(seenAuth.get()).isEqualTo("Bearer test-secret");
            director.stop();
        } finally {
            server.stop(0);
        }
    }
}
