package com.game.payment.channel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.common.deadline.Deadline;
import com.game.payment.channel.ChannelTypes.ChannelException;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 对外调用的总时限与应答体上限，以及共用抓取不随第一个请求一起放弃。 */
class BoundedHttpTest {

    private final CountDownLatch release = new CountDownLatch(1);
    private final ExecutorService handlers = Executors.newCachedThreadPool();
    private final HttpClient client = HttpClient.newHttpClient();
    private HttpServer server;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(handlers);
        server.start();
    }

    @AfterEach
    void stop() {
        release.countDown();
        server.stop(0);
        handlers.shutdownNow();
    }

    @Test
    void 对端发一半正文就卡住_到截止就返回() {
        server.createContext("/half", exchange -> {
            exchange.sendResponseHeaders(200, 100);
            OutputStream body = exchange.getResponseBody();
            body.write(new byte[50]);
            body.flush();
            awaitQuietly(release);
            exchange.close();
        });
        long started = System.nanoTime();
        assertThatThrownBy(() -> BoundedHttp.exchange(client, get("/half"), 1024, Deadline.after(300L)))
                .isInstanceOf(HttpTimeoutException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));
    }

    @Test
    void 应答体超过上限就不再接收_刚好等于上限的照收() throws Exception {
        server.createContext("/size", exchange -> {
            int size = Integer.parseInt(exchange.getRequestURI().getQuery());
            exchange.sendResponseHeaders(200, size);
            try (OutputStream body = exchange.getResponseBody()) {
                body.write(new byte[size]);
            }
        });
        assertThat(BoundedHttp.exchange(client, get("/size?1024"), 1024, Deadline.after(10_000L)).body()).hasSize(1024);
        assertThatThrownBy(() -> BoundedHttp.exchange(client, get("/size?1025"), 1024, Deadline.after(10_000L)))
                .isInstanceOf(IOException.class)
                .hasStackTraceContaining("answer is larger than 1024 bytes");
    }

    @Test
    void 第一个等的人放弃之后抓取照常做完_后来的直接用_失效之后才再抓() throws Exception {
        CountDownLatch answered = new CountDownLatch(1);
        AtomicInteger fetches = new AtomicInteger();
        AccessTokenCache tokens = new AccessTokenCache(deadline -> {
            int nth = fetches.incrementAndGet();
            awaitQuietly(answered);
            return new AccessTokenCache.Token("token-" + nth, Instant.now().plusSeconds(3600));
        }, Clock.systemUTC());

        assertThatThrownBy(() -> tokens.get(Deadline.after(50L))).isInstanceOf(ChannelException.class);
        answered.countDown();
        assertThat(tokens.get(Deadline.after(10_000L))).isEqualTo("token-1");
        assertThat(tokens.get(Deadline.after(10_000L))).isEqualTo("token-1");
        assertThat(fetches).hasValue(1);

        tokens.invalidate("some-older-token");
        assertThat(tokens.get(Deadline.after(10_000L))).isEqualTo("token-1");
        tokens.invalidate("token-1");
        assertThat(tokens.get(Deadline.after(10_000L))).isEqualTo("token-2");
    }

    private HttpRequest get(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path)).GET().build();
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
