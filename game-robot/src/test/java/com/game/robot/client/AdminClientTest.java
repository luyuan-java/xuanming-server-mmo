package com.game.robot.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/** game-data 运维客户端：区服整行替换（PUT）必须带 If-Match，不带会被 game-data 回 428。 */
class AdminClientTest {

    @Test
    void PUT带If_Match_其余方法不带() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            seen.add(exchange.getRequestMethod() + " " + exchange.getRequestHeaders().getFirst("If-Match"));
            byte[] out = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
        try {
            AdminClient client = new AdminClient("http://127.0.0.1:" + server.getAddress().getPort(), "tok", Duration.ofSeconds(5));
            client.put("/admin/zones/1", "{}");
            client.post("/admin/zones/1/open", "{}");
            client.get("/admin/zones/1");
        } finally {
            server.stop(0);
        }

        assertThat(seen).containsExactly("PUT *", "POST null", "GET null");
    }
}
