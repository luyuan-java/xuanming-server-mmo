package com.game.data.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.game.common.startup.ClockCheck;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 写者登记、缩容收尾、换掉授权已用完的 Pod 要用到的那几个 Kubernetes 接口（JDK HttpClient，不引客户端库）。
 *
 * <p>只碰本 namespace。令牌每次请求重读（kubelet 会轮换投影令牌）；读不到、状态码不认识一律抛异常，不猜——
 * 把「读失败」当成「Pod 不在」会结束掉还活着的写者。「不存在」只认 404。
 */
final class KubernetesWorkloads implements SqlWriterSlotRegistrar.ClusterIdentityProvider, SqlWriterSlotRetirer.ClusterObserver {

    /** 一个 Pod 的精确身份：同名 Pod 重建后 UID 不同，删除时带上它，删不到新来的那个。 */
    record PodIdentity(String name, String uid) {
    }

    private static final Path TOKEN_FILE = Path.of("/var/run/secrets/kubernetes.io/serviceaccount/token");
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final int LIST_LIMIT = 100;
    private static final int ERROR_SNIPPET_CHARS = 256;
    private static final String OBJECT_NAME = "[a-z0-9]([-a-z0-9.]{0,251}[a-z0-9])?";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final URI server;
    private final String namespace;
    private final Path tokenFile;
    private final HttpClient http;

    KubernetesWorkloads(URI server, String namespace, Path tokenFile, HttpClient http) {
        this.server = server;
        this.namespace = segment(namespace);
        this.tokenFile = tokenFile;
        this.http = http;
    }

    /** 从 Pod 里连本集群：地址由 kubelet 注入，CA 与令牌在 ServiceAccount 投影目录，namespace 走 downward API。 */
    static KubernetesWorkloads inCluster(Map<String, String> env) throws Exception {
        String host = env.get("KUBERNETES_SERVICE_HOST");
        String port = env.get("KUBERNETES_SERVICE_PORT");
        String namespace = env.get("POD_NAMESPACE");
        if (host == null || host.isBlank() || port == null || port.isBlank() || namespace == null || namespace.isBlank()) {
            throw new IOException("not running inside a Kubernetes pod: KUBERNETES_SERVICE_HOST, KUBERNETES_SERVICE_PORT and POD_NAMESPACE are required");
        }
        HttpClient http = HttpClient.newBuilder().sslContext(ClockCheck.clusterContext()).connectTimeout(TIMEOUT).build();
        return new KubernetesWorkloads(URI.create("https://" + (host.contains(":") ? "[" + host + "]" : host) + ":" + port),
                namespace, TOKEN_FILE, http);
    }

    /** 本进程用的 ServiceAccount。SelfSubjectReview 从 Kubernetes 1.28 起默认可用，任何已认证身份都能调，不用另授权限。 */
    @Override
    public String resolveRegisteredBy() throws IOException {
        String path = "/apis/authentication.k8s.io/v1/selfsubjectreviews";
        JsonNode user = json("POST", path, "{\"apiVersion\":\"authentication.k8s.io/v1\",\"kind\":\"SelfSubjectReview\"}")
                .orElseThrow(() -> new IOException("this cluster has no SelfSubjectReview API; Kubernetes 1.28 or newer is required"))
                .path("status").path("userInfo");
        String username = user.path("username").asText();
        String[] parts = username.split(":", -1);
        String uid = user.path("uid").asText();
        if (parts.length != 4 || !parts[0].equals("system") || !parts[1].equals("serviceaccount")
                || !parts[2].equals(namespace) || parts[3].isEmpty() || uid.isEmpty()) {
            throw new IOException("the API server did not return a ServiceAccount of namespace " + namespace + ": " + username);
        }
        return new SqlWriterSlotRetirer.K8sSaIdentity(parts[2], parts[3], uid).format();
    }

    @Override
    public int desiredReplicas(String workloadName) throws IOException {
        Optional<JsonNode> statefulSet = json("GET", "/apis/apps/v1/namespaces/" + namespace + "/statefulsets/" + segment(workloadName), null);
        if (statefulSet.isEmpty()) {
            return 0;
        }
        JsonNode replicas = statefulSet.get().path("spec").path("replicas");
        if (!replicas.isInt() || replicas.intValue() < 0) {
            throw new IOException("StatefulSet " + workloadName + " has no valid spec.replicas");
        }
        return replicas.intValue();
    }

    /** 正在删除的 Pod 也算在：它的进程可能还在提交。 */
    @Override
    public boolean podExists(String workloadName, int ordinal) throws IOException {
        return json("GET", "/api/v1/namespaces/" + namespace + "/pods/" + segment(workloadName + "-" + ordinal), null).isPresent();
    }

    @Override
    public Optional<String> liveServiceAccountUid(String accountNamespace, String serviceAccountName) throws IOException {
        if (!namespace.equals(accountNamespace)) {
            return Optional.empty();
        }
        Optional<JsonNode> account = json("GET", "/api/v1/namespaces/" + namespace + "/serviceaccounts/" + segment(serviceAccountName), null);
        if (account.isEmpty()) {
            return Optional.empty();
        }
        String uid = account.get().path("metadata").path("uid").asText();
        if (uid.isEmpty()) {
            throw new IOException("ServiceAccount " + serviceAccountName + " has no uid");
        }
        return Optional.of(uid);
    }

    /** 带指定标签、还没在删、且有容器上一次以 {@code exitCode} 退出的 Pod。 */
    List<PodIdentity> podsLastExitedWith(String labelSelector, int exitCode) throws IOException {
        List<PodIdentity> found = new ArrayList<>();
        String next = "";
        do {
            String path = "/api/v1/namespaces/" + namespace + "/pods?limit=" + LIST_LIMIT + "&labelSelector=" + query(labelSelector)
                    + (next.isEmpty() ? "" : "&continue=" + query(next));
            JsonNode page = json("GET", path, null).orElseThrow(() -> new IOException("the API server has no pod list for namespace " + namespace));
            for (JsonNode pod : page.path("items")) {
                JsonNode metadata = pod.path("metadata");
                if (metadata.hasNonNull("deletionTimestamp")) {
                    continue;
                }
                for (JsonNode container : pod.path("status").path("containerStatuses")) {
                    JsonNode code = container.path("lastState").path("terminated").path("exitCode");
                    if (code.isInt() && code.intValue() == exitCode) {
                        found.add(new PodIdentity(metadata.path("name").asText(), metadata.path("uid").asText()));
                        break;
                    }
                }
            }
            next = page.path("metadata").path("continue").asText();
        } while (!next.isEmpty());
        return found;
    }

    /** @return 删掉了；false = 这个 Pod 已经不在，或同名的已经是新的一个 */
    boolean deletePod(PodIdentity pod) throws IOException {
        String body = JSON.writeValueAsString(Map.of("apiVersion", "v1", "kind", "DeleteOptions", "preconditions", Map.of("uid", pod.uid())));
        HttpResponse<byte[]> response = send("DELETE", "/api/v1/namespaces/" + namespace + "/pods/" + segment(pod.name()), body);
        if (response.statusCode() == 404 || response.statusCode() == 409) {
            return false;
        }
        requireSuccess("DELETE", response);
        return true;
    }

    /** 404 返回空；其余非 2xx 抛异常。 */
    private Optional<JsonNode> json(String method, String path, String body) throws IOException {
        HttpResponse<byte[]> response = send(method, path, body);
        if (response.statusCode() == 404) {
            return Optional.empty();
        }
        requireSuccess(method, response);
        return Optional.of(JSON.readTree(response.body()));
    }

    private HttpResponse<byte[]> send(String method, String path, String body) throws IOException {
        HttpRequest.Builder request = HttpRequest.newBuilder(server.resolve(path))
                .header("Authorization", "Bearer " + Files.readString(tokenFile).strip())
                .header("Accept", "application/json");
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        // HttpRequest.timeout 只管到响应头；这里连响应体一起限时。
        var pending = http.sendAsync(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        try {
            return pending.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while calling the Kubernetes API");
        } catch (TimeoutException e) {
            pending.cancel(true);
            throw new IOException("Kubernetes API " + method + " " + path + " did not answer within " + TIMEOUT.toSeconds() + " seconds");
        } catch (ExecutionException e) {
            throw new IOException("Kubernetes API " + method + " " + path + " failed", e.getCause());
        }
    }

    private static void requireSuccess(String method, HttpResponse<byte[]> response) throws IOException {
        if (response.statusCode() / 100 != 2) {
            String text = new String(response.body(), StandardCharsets.UTF_8);
            throw new IOException("Kubernetes API " + method + " " + response.uri().getPath() + " returned " + response.statusCode() + ": "
                    + text.substring(0, Math.min(text.length(), ERROR_SNIPPET_CHARS)));
        }
    }

    private static String segment(String name) {
        if (name == null || !name.matches(OBJECT_NAME)) {
            throw new IllegalArgumentException("not a valid Kubernetes object name: " + name);
        }
        return name;
    }

    private static String query(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
