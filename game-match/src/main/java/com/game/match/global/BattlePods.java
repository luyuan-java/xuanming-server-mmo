package com.game.match.global;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.game.common.startup.ClockCheck;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 战斗服地址上还有没有活着的 Pod（{@link BattleInstanceDeathTracker.EvidenceKind#NO_LIVE_ENDPOINT_FOR_IP}）。整台宿主机没了以后连接只会超时，
 * 目录里没有它也只说明心跳断了，能证明进程不在的只剩调度层。
 *
 * <p>{@link #test} 回 true = 已确认没有；地址不是 IP、接口报错、应答不完整都回 false（判不了）。用到的 ServiceAccount 要有战斗服命名空间里
 * {@code pods} 的 {@code list} 权限（chart 按 {@code deploy/helm/game-lib} 里的 {@code podNamespaceVar} 给）。</p>
 */
final class BattlePods implements Predicate<String> {
    private static final Logger log = LoggerFactory.getLogger(BattlePods.class);
    private static final Path TOKEN_FILE = Path.of("/var/run/secrets/kubernetes.io/serviceaccount/token");
    private static final Duration TIMEOUT = Duration.ofSeconds(2);
    private static final int MAX_BODY_BYTES = 4 << 20;
    private static final long CACHE_MS = 2_000;
    private static final long ERROR_LOG_INTERVAL_MS = 60_000;
    private static final ObjectMapper JSON = new ObjectMapper();

    private record Answer(boolean gone, long atMs) { }

    private final URI pods;
    private final Path tokenFile;
    private final HttpClient http;
    private final LongSupplier clock;
    private final Map<String, Answer> answers = new ConcurrentHashMap<>();
    private final AtomicLong lastErrorMs = new AtomicLong(-ERROR_LOG_INTERVAL_MS);

    BattlePods(URI server, String namespace, Path tokenFile, HttpClient http, LongSupplier clock) {
        if (!namespace.matches("[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?")) {
            throw new IllegalArgumentException("invalid Kubernetes namespace: " + namespace);
        }
        this.pods = server.resolve("/api/v1/namespaces/" + namespace + "/pods");
        this.tokenFile = tokenFile;
        this.http = http;
        this.clock = clock;
    }

    /** 不在 K8s 里回空；在集群里却没配命名空间也回空并报错：那样宿主机没了的局只能等硬上限。 */
    static Optional<BattlePods> inCluster(Map<String, String> env, String namespace) {
        String host = env.get("KUBERNETES_SERVICE_HOST");
        String port = env.get("KUBERNETES_SERVICE_PORT");
        if (host == null || host.isBlank() || port == null || port.isBlank()) {
            return Optional.empty();
        }
        if (namespace.isBlank()) {
            log.error("[match] game.match.global.battle-pod-namespace is not set, battles on a lost host can only be voided by the hard cap");
            return Optional.empty();
        }
        try {
            var http = HttpClient.newBuilder().sslContext(ClockCheck.clusterContext()).connectTimeout(TIMEOUT).build();
            return Optional.of(new BattlePods(URI.create("https://" + (host.contains(":") ? "[" + host + "]" : host) + ":" + port),
                    namespace, TOKEN_FILE, http, () -> System.nanoTime() / 1_000_000));
        } catch (Exception e) {
            throw new IllegalStateException("cannot build the Kubernetes client for battle pod lookup", e);
        }
    }

    @Override
    public boolean test(String host) {
        if (host == null || !host.contains(":") && !host.matches("\\d{1,3}(\\.\\d{1,3}){3}")) {
            return false;
        }
        long now = clock.getAsLong();
        answers.values().removeIf(answer -> now - answer.atMs() >= CACHE_MS);
        var known = answers.get(host);
        if (known != null) {
            return known.gone();
        }
        try {
            boolean gone = !anyLive(host);
            answers.put(host, new Answer(gone, now));
            return gone;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException | RuntimeException e) {
            long last = lastErrorMs.get();
            if (now - last >= ERROR_LOG_INTERVAL_MS && lastErrorMs.compareAndSet(last, now)) {
                log.error("[match] battle pod lookup failed, no liveness evidence from the scheduler", e);
            }
            return false;
        }
    }

    private boolean anyLive(String ip) throws IOException, InterruptedException {
        var uri = URI.create(pods + "?limit=20&fieldSelector=" + URLEncoder.encode("status.podIP=" + ip, StandardCharsets.UTF_8));
        // 令牌会轮换，每次现读
        var request = HttpRequest.newBuilder(uri).timeout(TIMEOUT).header("Accept", "application/json")
                .header("Authorization", "Bearer " + Files.readString(tokenFile).strip()).GET().build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        byte[] body;
        try (InputStream in = response.body()) {
            body = in.readNBytes(MAX_BODY_BYTES + 1);
        }
        if (response.statusCode() != 200 || body.length > MAX_BODY_BYTES) {
            throw new IOException("pod list refused: status=" + response.statusCode() + " bytes=" + body.length);
        }
        JsonNode list = JSON.readTree(body);
        JsonNode items = list.path("items");
        if (!list.path("kind").asText().equals("PodList") || !list.path("metadata").path("continue").asText().isEmpty()
                || !items.isArray() && !items.isNull() && !items.isMissingNode()) {
            throw new IOException("incomplete pod list");
        }
        for (JsonNode pod : items) {
            String phase = pod.path("status").path("phase").asText();
            if (!phase.equals("Succeeded") && !phase.equals("Failed")) {
                return true;
            }
        }
        return false;
    }
}
