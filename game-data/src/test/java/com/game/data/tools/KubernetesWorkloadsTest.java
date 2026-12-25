package com.game.data.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.data.tools.KubernetesWorkloads.PodIdentity;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 对着一个假 API server 核对：读失败不能当成「Pod 不在」，删 Pod 必须指名是哪一个。 */
class KubernetesWorkloadsTest {

    private record Reply(int status, String body) {
    }

    private record Call(String method, String uri, String authorization, String body) {
    }

    private static final String PODS = "/api/v1/namespaces/game-java/pods";

    @TempDir
    Path directory;

    private final Map<String, Reply> replies = new ConcurrentHashMap<>();
    private final List<Call> calls = Collections.synchronizedList(new ArrayList<>());
    private HttpServer server;
    private Path token;
    private KubernetesWorkloads cluster;

    @BeforeEach
    void startApiServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            calls.add(new Call(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                    exchange.getRequestHeaders().getFirst("Authorization"), request));
            Reply reply = replies.getOrDefault(exchange.getRequestMethod() + " " + exchange.getRequestURI(), new Reply(404, "{}"));
            byte[] body = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(reply.status(), body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        token = Files.writeString(directory.resolve("token"), "first\n");
        cluster = new KubernetesWorkloads(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "game-java", token,
                HttpClient.newHttpClient());
    }

    @AfterEach
    void stopApiServer() {
        server.stop(0);
    }

    @Test
    void onlyNotFoundMeansAbsent() throws IOException {
        assertThat(cluster.desiredReplicas("game-login")).isZero();
        assertThat(cluster.podExists("game-login", 3)).isFalse();
        assertThat(cluster.liveServiceAccountUid("game-java", "game-sql-writer")).isEmpty();

        replies.put("GET " + PODS + "/game-login-3", new Reply(403, "forbidden"));
        assertThatThrownBy(() -> cluster.podExists("game-login", 3)).isInstanceOf(IOException.class).hasMessageContaining("403");
        replies.put("GET " + PODS + "/game-login-3", new Reply(200, "{\"metadata\":{\"deletionTimestamp\":\"2026-12-24T00:00:00Z\"}}"));
        assertThat(cluster.podExists("game-login", 3)).as("a terminating pod may still be committing").isTrue();

        String statefulSet = "GET /apis/apps/v1/namespaces/game-java/statefulsets/game-login";
        replies.put(statefulSet, new Reply(200, "{\"spec\":{\"replicas\":4}}"));
        assertThat(cluster.desiredReplicas("game-login")).isEqualTo(4);
        replies.put(statefulSet, new Reply(200, "{\"spec\":{}}"));
        assertThatThrownBy(() -> cluster.desiredReplicas("game-login")).isInstanceOf(IOException.class);
    }

    @Test
    void ownIdentityComesFromTheApiServerWithAFreshToken() throws IOException {
        String review = "POST /apis/authentication.k8s.io/v1/selfsubjectreviews";
        replies.put(review, new Reply(201, "{\"status\":{\"userInfo\":{\"username\":\"system:serviceaccount:game-java:game-sql-writer\",\"uid\":\"u-1\"}}}"));
        assertThat(cluster.resolveRegisteredBy()).isEqualTo("k8s-sa:game-java/game-sql-writer/u-1");
        Files.writeString(token, "second");
        cluster.resolveRegisteredBy();
        assertThat(calls).extracting(Call::authorization).containsExactly("Bearer first", "Bearer second");

        replies.put(review, new Reply(201, "{\"status\":{\"userInfo\":{\"username\":\"system:serviceaccount:other:game-sql-writer\",\"uid\":\"u-1\"}}}"));
        assertThatThrownBy(() -> cluster.resolveRegisteredBy()).isInstanceOf(IOException.class);
    }

    @Test
    void replacesOnlyPodsWhoseGrantWasUsedAndNamesThemByUid() throws IOException {
        String list = "GET " + PODS + "?limit=100&labelSelector=game%2Fsql-writer%3Dtrue";
        replies.put(list, new Reply(200, "{\"metadata\":{\"continue\":\"n/1\"},\"items\":["
                + pod("game-login-0", "u-0", "", 78) + "," + pod("game-login-1", "u-1", "", 1) + ","
                + pod("game-login-2", "u-2", ",\"deletionTimestamp\":\"2026-12-24T00:00:00Z\"", 78) + "]}"));
        replies.put(list + "&continue=n%2F1", new Reply(200, "{\"items\":[" + pod("game-mail-0", "u-3", "", 78) + "]}"));
        replies.put("DELETE " + PODS + "/game-login-0", new Reply(200, "{}"));
        replies.put("DELETE " + PODS + "/game-mail-0", new Reply(409, "uid mismatch"));

        assertThat(cluster.podsLastExitedWith("game/sql-writer=true", 78))
                .containsExactly(new PodIdentity("game-login-0", "u-0"), new PodIdentity("game-mail-0", "u-3"));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThat(DatabaseDeployCommand.replaceConsumedPods(cluster, new PrintStream(out, true, StandardCharsets.UTF_8))).isTrue();
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("game-login-0").doesNotContain("game-mail-0");
        assertThat(calls).filteredOn(call -> call.method().equals("DELETE")).extracting(Call::body)
                .satisfiesExactly(body -> assertThat(body).contains("\"uid\":\"u-0\""), body -> assertThat(body).contains("\"uid\":\"u-3\""));
    }

    @Test
    void namesThatWouldChangeThePathAreRejected() {
        assertThatThrownBy(() -> cluster.desiredReplicas("../secrets")).isInstanceOf(IllegalArgumentException.class);
        assertThat(calls).isEmpty();
    }

    private static String pod(String name, String uid, String metadata, int lastExitCode) {
        return "{\"metadata\":{\"name\":\"" + name + "\",\"uid\":\"" + uid + "\"" + metadata + "},\"status\":{\"containerStatuses\":["
                + "{\"lastState\":{}},{\"lastState\":{\"terminated\":{\"exitCode\":" + lastExitCode + "}}}]}}";
    }
}
