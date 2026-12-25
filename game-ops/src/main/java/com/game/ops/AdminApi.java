package com.game.ops;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * game-data 的运维接口 {@code /admin/**}，经 kubectl port-forward 访问（端口只在集群内）。隧道断了重开一次再试：
 * 用到的写接口重复调用结果都相同。写操作先打印再调，{@code --dry-run} 只打印。
 */
final class AdminApi implements AutoCloseable {

    static final String TARGET = "statefulset/" + Workloads.DATA;
    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /** @param body 空应答是 MissingNode */
    record Reply(int status, String etag, JsonNode body) {

        /** 接口给的原因代码（{@code last_gate} 之类），没有就是空串。 */
        String reason() {
            String text = body.path("reason_code").asText(body.path("code").asText(body.path("detail").asText("")));
            int end = 0;
            while (end < text.length() && (Character.isLetterOrDigit(text.charAt(end)) && text.charAt(end) < 128 || text.charAt(end) == '_')) {
                end++;
            }
            return text.substring(0, end);
        }
    }

    private final Kube kube;
    private final String token;
    private final String operator;
    private final PrintStream out;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(TIMEOUT).build();
    private CommandRunner.Tunnel tunnel;

    private AdminApi(Kube kube, String token, String operator, PrintStream out) {
        this.kube = kube;
        this.token = token;
        this.operator = operator;
        this.out = out;
    }

    /** 令牌从集群里的 Secret 读：能跑这些命令的人本来就读得到它，不用另外抄一份到本机。 */
    static AdminApi open(Kube kube, String operator, PrintStream out) {
        String token = kube.secret(Workloads.SECRETS).get("GAME_ADMIN_TOKEN");
        // 不能放进 HTTP 头的字符在这里拦：JDK 的客户端会把整个取值写进异常
        if (token == null || !token.matches("[\\x21-\\x7e]+")) {
            throw OpsFailure.unusable("secret " + Workloads.SECRETS + " has no usable GAME_ADMIN_TOKEN; run deploy secrets and deploy platform-up first");
        }
        return new AdminApi(kube, token, operator, out);
    }

    Reply get(String path) {
        return send("GET", path, null, null);
    }

    Reply post(String path, Object body) {
        return write("POST", path, body, null);
    }

    Reply put(String path, Object body, String etag) {
        return write("PUT", path, body, etag);
    }

    Reply delete(String path) {
        return write("DELETE", path, null, null);
    }

    /** 交一批日志原文，只打印有多大。只看不做时照样发：由接口自己的 {@code dry_run} 参数决定写不写。 */
    Reply upload(String path, String text) {
        byte[] content = text.getBytes(StandardCharsets.UTF_8);
        out.println("+ POST " + path + " (" + content.length + " bytes)");
        return send("POST", path, content, null);
    }

    /** 2xx 的应答体；其余按失败抛出，带接口给的原因。 */
    static JsonNode ok(Reply reply, String action) {
        if (reply.status() / 100 == 2) {
            return reply.body();
        }
        throw OpsFailure.failed(action + " failed: HTTP " + reply.status() + (reply.reason().isEmpty() ? "" : " " + reply.reason()));
    }

    private Reply write(String method, String path, Object body, String etag) {
        out.println((kube.dryRun() ? "[dry-run] " : "+ ") + method + " " + path + (body == null ? "" : " " + Kube.JSON.valueToTree(body)));
        return kube.dryRun() ? new Reply(200, null, MissingNode.getInstance()) : send(method, path, body, etag);
    }

    private Reply send(String method, String path, Object body, String etag) {
        try {
            return exchange(method, path, body, etag);
        } catch (IOException e) {
            close(); // 隧道断了：重开一次再试
        }
        try {
            return exchange(method, path, body, etag);
        } catch (IOException e) {
            throw OpsFailure.failed(method + " " + path + " got no answer: " + e);
        }
    }

    private Reply exchange(String method, String path, Object body, String etag) throws IOException {
        if (tunnel == null) {
            tunnel = kube.forward(TARGET);
        }
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + tunnel.localPort() + path)).timeout(TIMEOUT)
                .header("X-Game-Admin-Token", token).header("X-Game-Operator", operator);
        if (etag != null) {
            request.header("If-Match", etag);
        }
        if (body == null) {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        } else if (body instanceof byte[] text) {
            request.header("Content-Type", "text/plain; charset=utf-8").method(method, HttpRequest.BodyPublishers.ofByteArray(text));
        } else {
            request.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofByteArray(Kube.JSON.writeValueAsBytes(body)));
        }
        HttpResponse<String> response = send(http, request.build());
        return new Reply(response.statusCode(), response.headers().firstValue("ETag").orElse(null), parse(response.body()));
    }

    static HttpResponse<String> send(HttpClient http, HttpRequest request) throws IOException {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw OpsFailure.failed("interrupted while calling " + request.uri().getPath());
        }
    }

    static JsonNode parse(String body) {
        try {
            return body.isBlank() ? MissingNode.getInstance() : Kube.JSON.readTree(body);
        } catch (JsonProcessingException e) {
            return MissingNode.getInstance();
        }
    }

    @Override
    public void close() {
        if (tunnel != null) {
            tunnel.close();
            tunnel = null;
        }
    }
}
