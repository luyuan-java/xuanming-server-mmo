package com.game.match.global;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 只有「完整列表里没有活着的 Pod」才算实例没了；接口报错、分页没取完、地址不是 IP 都判不了。 */
class BattlePodsTest {

    private record Reply(int status, String body) { }

    @Test
    void 只认完整列表里没有活着的Pod_结论缓存两秒_失败不缓存(@TempDir Path dir) throws Exception {
        Path token = Files.writeString(dir.resolve("token"), "fixture-token\n");
        AtomicReference<Reply> reply = new AtomicReference<>();
        List<String> seen = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            seen.add(exchange.getRequestURI().toString() + " " + exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = reply.get().body().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(reply.get().status(), body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            AtomicLong now = new AtomicLong(10_000);
            BattlePods pods = new BattlePods(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "battle", token,
                    HttpClient.newHttpClient(), now::get);

            reply.set(new Reply(200, "{\"kind\":\"PodList\",\"metadata\":{},\"items\":[{\"status\":{\"phase\":\"Failed\"}},{\"status\":{\"phase\":\"Running\"}}]}"));
            assertThat(pods.test("10.0.0.7")).as("还有一个在跑").isFalse();
            assertThat(seen).containsExactly("/api/v1/namespaces/battle/pods?limit=20&fieldSelector=status.podIP%3D10.0.0.7 Bearer fixture-token");

            reply.set(new Reply(200, "{\"kind\":\"PodList\",\"metadata\":{},\"items\":[{\"status\":{\"phase\":\"Succeeded\"}}]}"));
            assertThat(pods.test("10.0.0.7")).as("两秒内用上一次的结论").isFalse();
            now.addAndGet(2_000);
            assertThat(pods.test("10.0.0.7")).as("只剩跑完的").isTrue();

            for (Reply bad : List.of(new Reply(403, "{}"), new Reply(200, "{\"kind\":\"Status\"}"), new Reply(200, "not json"),
                    new Reply(200, "{\"kind\":\"PodList\",\"metadata\":{\"continue\":\"more\"},\"items\":[]}"))) {
                now.addAndGet(2_000);
                reply.set(bad);
                assertThat(pods.test("10.0.0.7")).as("判不了：%s", bad).isFalse();
            }
            reply.set(new Reply(200, "{\"kind\":\"PodList\",\"metadata\":{},\"items\":null}"));
            assertThat(pods.test("10.0.0.7")).as("上一次失败没有被缓存").isTrue();

            int calls = seen.size();
            assertThat(pods.test("battle-0.battle")).as("不是 IP 就不问").isFalse();
            assertThat(seen).hasSize(calls);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void 不在集群里或没配命名空间_不装() {
        assertThat(BattlePods.inCluster(Map.of(), "battle")).isEmpty();
        assertThat(BattlePods.inCluster(Map.of("KUBERNETES_SERVICE_HOST", "10.0.0.1", "KUBERNETES_SERVICE_PORT", "443"), " ")).isEmpty();
    }
}
