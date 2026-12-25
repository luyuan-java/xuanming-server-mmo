package com.game.gm;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 后台对外的 HTTP 调用：建连、响应头与正文合起来不超过期限，正文不超过 4 MiB，不跟随重定向。
 * 期限内没拿到完整答复一律抛 {@link IOException}，由调用方按读还是写决定算失败还是结果未知。
 */
public final class GmHttp implements AutoCloseable {

    private static final int MAX_RESPONSE_BYTES = 4 << 20;

    public record Reply(int status, byte[] body) {
    }

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private final String gateway;
    private final String gatewayToken;

    public GmHttp(GmAdminProperties properties) {
        this.gateway = base("gateway-url", properties.gatewayUrl(), properties.allowInsecureInternalGateway());
        this.gatewayToken = properties.gatewayAdminKey();
    }

    /**
     * 核对一个下游地址并去掉末尾的斜杠：只收 HTTPS；明文 HTTP 只给本机回环，或显式放开的集群内网。
     * 不许带账号、查询串与片段，路径里不许有会被改写的写法。
     */
    static String base(String name, String url, boolean allowPlainHttp) {
        URI uri = URI.create(url);
        String host = uri.getHost();
        String path = uri.getRawPath();
        boolean loopback = "127.0.0.1".equals(host) || "localhost".equals(host) || "[::1]".equals(host);
        if (host == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || path.contains("%") || path.contains(";") || path.contains("..") || path.contains("//")
                || !("https".equals(uri.getScheme()) || ("http".equals(uri.getScheme()) && (loopback || allowPlainHttp)))) {
            throw new IllegalArgumentException("game.gm." + name
                    + " must be a plain HTTPS address, or HTTP on loopback / with allow-insecure-internal-gateway");
        }
        return url.replaceAll("/+$", "");
    }

    /** 运营数据服务（区服目录、回收、回档都在那里）的请求：口令留在服务端，操作人取登录身份。 */
    HttpRequest.Builder gatewayRequest(String path, String operator) {
        return HttpRequest.newBuilder(URI.create(gateway + path))
                .header("Content-Type", "application/json")
                .header("X-Game-Admin-Token", gatewayToken)
                .header("X-Game-Operator", operator);
    }

    Reply send(HttpRequest request, Duration timeout) throws IOException, InterruptedException {
        CompletableFuture<HttpResponse<byte[]>> pending = client.sendAsync(request, head -> new LimitedBody());
        try {
            // 正文收完 future 才完成，所以这一个期限管住了整次调用
            HttpResponse<byte[]> response = pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            return new Reply(response.statusCode(), response.body());
        } catch (TimeoutException | ExecutionException e) {
            throw new IOException("HTTP call did not complete", e);
        } finally {
            pending.cancel(true);
        }
    }

    @Override
    public void close() {
        client.shutdownNow();
    }

    /** 超过上限立即断开，不接着收无限长的错误页。 */
    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private int received;
        private boolean failed;

        @Override
        public CompletionStage<byte[]> getBody() {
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
                if (chunk.remaining() > MAX_RESPONSE_BYTES - received) {
                    failed = true;
                    subscription.cancel();
                    delegate.onError(new IOException("HTTP response is too large"));
                    return;
                }
                received += chunk.remaining();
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
