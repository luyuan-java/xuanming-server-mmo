package com.game.gm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.gm.LoopbackServer.Answer;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 后台出网的几条界限：地址写法、口令只进请求头、不跟随重定向、正文上限、总期限。 */
class GmHttpTest {

    private LoopbackServer server;
    private GmHttp http;

    @BeforeEach
    void setUp() throws Exception {
        server = new LoopbackServer();
        http = new GmHttp(new GmAdminProperties(server.url() + "/", " data-token ", null, null, null, null, null, null, null, null));
    }

    @AfterEach
    void tearDown() {
        http.close();
        server.close();
    }

    private GmHttp.Reply read() throws Exception {
        return http.send(http.gatewayRequest("/admin/zones", "alice").GET().build(), Duration.ofSeconds(5));
    }

    @Test
    void 请求带口令与操作人_不跟随重定向() throws Exception {
        server.answers = call -> Answer.json(302, "");
        assertThat(read().status()).isEqualTo(302);
        assertThat(server.calls).hasSize(1);
        assertThat(server.lastCall().uri()).isEqualTo("/admin/zones");
        assertThat(server.lastCall().header("X-Game-Admin-Token")).isEqualTo("data-token");
        assertThat(server.lastCall().header("X-Game-Operator")).isEqualTo("alice");
    }

    @Test
    void 正文最多4MiB_超过就断开() throws Exception {
        server.answers = call -> new Answer(200, new byte[4 << 20]);
        assertThat(read().body()).hasSize(4 << 20);
        server.answers = call -> new Answer(200, new byte[(4 << 20) + 1]);
        assertThatThrownBy(this::read).isInstanceOf(IOException.class);
    }

    @Test
    void 迟迟不答的下游按期限放弃() {
        CountDownLatch release = new CountDownLatch(1);
        server.answers = call -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return Answer.json(200, "{}");
        };
        try {
            assertThatThrownBy(() -> http.send(http.gatewayRequest("/admin/zones", "alice").GET().build(), Duration.ofMillis(200)))
                    .isInstanceOf(IOException.class);
        } finally {
            release.countDown();
        }
    }

    @Test
    void 下游地址只收HTTPS_明文只给本机回环或显式放开的内网() {
        assertThat(GmHttp.base("x", "https://data.example/ops/", false)).isEqualTo("https://data.example/ops");
        assertThat(GmHttp.base("x", "http://localhost:18106", false)).isEqualTo("http://localhost:18106");
        assertThat(GmHttp.base("x", "http://game-data:18106", true)).isEqualTo("http://game-data:18106");
        for (String url : new String[] {"http://game-data:18106", "ftp://localhost", "https://user@data.example", "https://data.example/a?b=c",
                "https://data.example/#f", "https://data.example/a/../b", "https://data.example/a%2Fb", "https://data.example/a;b", "data.example", ""}) {
            assertThatThrownBy(() -> GmHttp.base("ops.mall-url", url, false)).as(url)
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("ops.mall-url");
        }
    }
}
