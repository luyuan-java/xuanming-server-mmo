package com.game.ops;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 假集群：kubectl、helm 与 game-data 的运维接口，应答照真实语义写。只有 1 区，外加全局服务的试验副本（稳定版的不记 Pod）。
 * 时钟由 {@link #waiter} 拨动：每等一次，集群往前走一步（排空中的玩家走掉一批、删掉的 Pod 退出并在当前修订上重建）。
 * 写操作按次序记在 {@link #writes}，不带集群参数。
 */
final class FakeCluster implements CommandRunner, AutoCloseable {

    static final String TOKEN = "an-admin-token-that-is-long-enough";

    /** 一个 Pod 和里面的进程。 */
    static final class Pod {
        final String workload;
        final int ordinal;
        final long node;
        String uid;
        String instance;
        String revision;
        long players;
        /** Pod 就绪、进程也登记在节点目录里。 */
        boolean ready = true;
        boolean terminating;

        private Pod(String workload, int ordinal, long node, String revision) {
            this.workload = workload;
            this.ordinal = ordinal;
            this.node = node;
            this.uid = "uid-" + node;
            this.instance = "instance-" + node;
            this.revision = revision;
        }

        String name() {
            return setName(workload) + "-" + ordinal;
        }
    }

    record Mark(String instance, long since) {
    }

    final List<String> writes = new ArrayList<>();
    final Map<String, Map<String, String>> secrets = new HashMap<>(Map.of("game-secrets", new TreeMap<>(Map.of("GAME_ADMIN_TOKEN", TOKEN))));
    final Set<String> releases = new HashSet<>();
    /** release → 渲染结果。 */
    final Map<String, String> charts = new HashMap<>();
    final Map<String, Pod> pods = new TreeMap<>();
    /** 工作负载 → 副本数；gate、scene 记模块名，试验副本记 StatefulSet 名。 */
    final Map<String, Integer> replicas = new TreeMap<>();
    final Map<Long, Mark> marks = new HashMap<>();
    /** 区服目录里 1 区那一行；null = 没有。 */
    ObjectNode zone;
    String revision = "v1";
    /** 本机检出的提交。 */
    String head = "0123456789ab" + "0".repeat(28);
    /** 每等一次，排空中的节点走掉多少人。 */
    long leavingPerStep = 1000;
    /** 写库槽位收尾任务的日志；null = 没有这个定时任务。 */
    String retirerLog = "retire-removed-slots workload=game-scene-z1 retired=1 pending=0 skipped=0 registered_elsewhere=0 failed=0";
    /** 回灌进库的审计日志行。 */
    final Set<String> replayed = new HashSet<>();
    /** false = game-data 发不出新流水号。 */
    boolean idLease = true;
    /** false = 新建的 Pod 起不来。 */
    boolean newPodsStart = true;
    /** 命令里含这一段就失败。 */
    String failing;
    Runnable onStep = () -> { };

    /** Secret 名 → 本工具写进去的键值：server-side apply 不再写某个键时，只有自己写的、之后没人改过的才会消失。 */
    private final Map<String, Map<String, String>> applied = new HashMap<>();
    private final HttpServer admin;
    private long now;
    private long nextNode = 10;

    FakeCluster() {
        try {
            admin = serve(this::admin);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 已经开着的 1 区。 */
    FakeCluster running(int gates, int scenes) {
        releases.addAll(List.of("game-platform", "game-zone-1"));
        replicas.put("game-gate", gates);
        replicas.put("game-scene", scenes);
        zone = Kube.JSON.createObjectNode().put("zone_id", 1).put("name", "一区").put("manual_status", 0).put("capacity", 5000)
                .put("maintenance_msg", "").put("recommended", false).put("sort_order", 1);
        reconcile();
        return this;
    }

    Waiter waiter() {
        return new Waiter(() -> now, pause -> {
            now += pause.toMillis();
            step();
        });
    }

    Pod pod(String name) {
        return pods.get(name);
    }

    private synchronized void step() {
        onStep.run();
        for (Pod pod : pods.values()) {
            if (marked(pod)) {
                pod.players = Math.max(0, pod.players - leavingPerStep);
            }
        }
        pods.values().removeIf(pod -> pod.terminating);
        reconcile();
    }

    /** StatefulSet 控制器：补齐缺的、收掉多的；已有的 Pod 不因修订变化而动（OnDelete）。 */
    private void reconcile() {
        replicas.forEach((workload, count) -> {
            for (int ordinal = 0; ordinal < count; ordinal++) {
                if (!pods.containsKey(setName(workload) + "-" + ordinal)) {
                    Pod pod = new Pod(workload, ordinal, nextNode++, revision);
                    pod.ready = newPodsStart;
                    pods.put(pod.name(), pod);
                }
            }
            pods.values().stream().filter(pod -> pod.workload.equals(workload) && pod.ordinal >= count).forEach(pod -> pod.terminating = true);
        });
    }

    private boolean marked(Pod pod) {
        Mark mark = marks.get(pod.node);
        return mark != null && mark.instance().equals(pod.instance);
    }

    // ---- kubectl 与 helm

    @Override
    public synchronized Result run(List<String> command, String stdin, Duration timeout) {
        String line = String.join(" ", command);
        if (failing != null && line.contains(failing)) {
            return new Result(1, "", "it broke");
        }
        if (command.get(0).equals("git")) {
            return ok(head + "\n");
        }
        if (line.startsWith("helm dependency update --skip-refresh ")) {
            return ok("");
        }
        if (line.startsWith("helm template ")) {
            return charts.containsKey(command.get(2)) ? ok(charts.get(command.get(2))) : new Result(1, "", "no such chart");
        }
        String global = command.get(0).equals("helm") ? "--kube-context test --namespace game " : "--context test --namespace game ";
        if (!line.startsWith(command.get(0) + " " + global)) {
            throw new AssertionError("no explicit cluster: " + line);
        }
        List<String> args = command.subList(5, command.size());
        String text = String.join(" ", args);
        if (command.get(0).equals("helm")) {
            return helm(args, text);
        }
        if (args.get(0).equals("get")) {
            return ok(get(args));
        }
        if (args.get(0).equals("logs")) {
            return ok("some JVM warning\n" + retirerLog + "\n");
        }
        writes.add("kubectl " + text.replaceAll("-[0-9]{10}\\b", "-<now>"));
        switch (args.get(0)) {
            case "apply" -> store(stdin);
            case "patch" -> removeKeys(args.get(2), args.get(5));
            case "scale" -> {
                replicas.put(workload(args.get(1)), Integer.parseInt(args.get(2).substring("--replicas=".length())));
                reconcile();
            }
            case "delete" -> pods.get(args.get(2)).terminating = true;
            case "rollout" -> revision += "+";
            case "create" -> {
                boolean canary = canary(args.get(3));
                if (replicas.entrySet().stream().anyMatch(e -> canary(e.getKey()) == canary && e.getValue() > 0)
                        || pods.values().stream().anyMatch(pod -> canary(pod.workload) == canary)) {
                    throw new AssertionError("writer slots are only free once the pods are gone");
                }
            }
            default -> throw new AssertionError("unexpected command " + line);
        }
        return ok("");
    }

    private Result helm(List<String> args, String text) {
        switch (args.get(0)) {
            case "list" -> {
                String name = args.get(args.size() - 1).replaceAll("[\\^$]", "");
                return ok(releases.contains(name) ? name + "\n" : "");
            }
            case "get" -> {
                return ok(charts.get(args.get(2)));
            }
            case "upgrade", "rollback" -> {
                writes.add("helm " + args.get(0) + " " + args.get(args.get(0).equals("upgrade") ? 2 : 1));
                String release = args.get(args.get(0).equals("upgrade") ? 2 : 1);
                releases.add(release);
                revision += "'";
                for (JsonNode set : Manifests.parse(List.of(charts.get(release))).ofKind("StatefulSet")) {
                    String name = set.at("/metadata/name").asText();
                    String workload = canary(name) ? name : set.at("/spec/template/metadata/labels").path("app.kubernetes.io/name").asText();
                    if (canary(name) || workload.equals("game-gate") || workload.equals("game-scene")) {
                        replicas.put(workload, set.at("/spec/replicas").asInt());
                    }
                }
                reconcile();
            }
            case "uninstall" -> {
                writes.add("helm " + text);
                releases.remove(args.get(1));
                boolean canary = canary(args.get(1));
                replicas.keySet().removeIf(workload -> canary(workload) == canary);
                pods.values().removeIf(pod -> canary(pod.workload) == canary);
            }
            default -> throw new AssertionError("unexpected helm " + text);
        }
        return ok("");
    }

    private String get(List<String> args) {
        String kind = args.get(1);
        String name = args.get(2).startsWith("-") ? null : args.get(2);
        if (kind.equals("secret")) {
            if (!secrets.containsKey(name)) {
                return "";
            }
            ObjectNode secret = Kube.JSON.createObjectNode();
            secret.putObject("metadata").put("resourceVersion", Integer.toString(Math.abs(secrets.get(name).hashCode())));
            ObjectNode data = secret.putObject("data");
            secrets.get(name).forEach((key, value) -> data.put(key, Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8))));
            return secret.toString();
        }
        if (kind.equals("cronjob")) {
            return retirerLog == null ? "" : "{}";
        }
        if (kind.equals("job")) {
            return "{\"status\": {\"conditions\": [{\"type\": \"" + (retirerLog.contains("failed=0") ? "Complete" : "Failed") + "\", \"status\": \"True\"}]}}";
        }
        if (name != null) {
            return pods.containsKey(name) ? json(pods.get(name)).toString() : "";
        }
        ObjectNode list = Kube.JSON.createObjectNode();
        ArrayNode items = list.putArray("items");
        String selector = args.get(2).equals("-l") ? args.get(3) : "";
        if (kind.equals("pod")) {
            pods.values().stream().filter(pod -> selector.equals(selector(pod.workload))).forEach(pod -> items.add(json(pod)));
        } else if (kind.equals("statefulset")) {
            replicas.keySet().stream().filter(workload -> selector.isEmpty() || selector.equals(selector(workload))).forEach(workload -> items.add(set(workload)));
        }
        return list.toString();
    }

    private static String selector(String workload) {
        return canary(workload) ? "game/track=canary" : "app.kubernetes.io/name=" + workload + ",game/zone=1";
    }

    private static boolean canary(String name) {
        return name.endsWith("-canary");
    }

    private static String setName(String workload) {
        return canary(workload) ? workload : workload + "-z1";
    }

    private static String workload(String resource) {
        return resource.replace("statefulset/", "").replace("-z1", "");
    }

    private ObjectNode set(String workload) {
        ObjectNode set = Kube.JSON.createObjectNode();
        set.putObject("metadata").put("name", setName(workload)).put("generation", 1);
        set.putObject("spec").put("replicas", replicas.get(workload));
        List<Pod> mine = pods.values().stream().filter(pod -> pod.workload.equals(workload)).toList();
        set.putObject("status").put("observedGeneration", 1).put("updateRevision", revision)
                .put("readyReplicas", mine.stream().filter(pod -> pod.ready).count())
                .put("updatedReplicas", mine.stream().filter(pod -> pod.revision.equals(revision)).count());
        return set;
    }

    private static ObjectNode json(Pod pod) {
        ObjectNode json = Kube.JSON.createObjectNode();
        ObjectNode metadata = json.putObject("metadata").put("name", pod.name()).put("uid", pod.uid);
        metadata.putObject("labels").put("controller-revision-hash", pod.revision);
        if (pod.terminating) {
            metadata.put("deletionTimestamp", "2026-12-25T00:00:00Z");
        }
        json.putObject("spec").put("terminationGracePeriodSeconds", 60);
        json.putObject("status").putArray("conditions").addObject().put("type", "Ready").put("status", pod.ready ? "True" : "False");
        return json;
    }

    private void store(String manifest) {
        try {
            JsonNode secret = Kube.JSON.readTree(manifest);
            String name = secret.at("/metadata/name").asText();
            Map<String, String> values = new TreeMap<>(secrets.getOrDefault(name, Map.of()));
            values.entrySet().removeAll(applied.getOrDefault(name, Map.of()).entrySet());
            Map<String, String> written = new HashMap<>();
            secret.path("data").properties().forEach(entry -> written.put(entry.getKey(),
                    new String(Base64.getDecoder().decode(entry.getValue().asText()), StandardCharsets.UTF_8)));
            values.putAll(written);
            applied.put(name, written);
            secrets.put(name, values);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    /** {@code data: {键: null, …}}。补丁在命令行上，别的用户看得见，所以只许有键名；也不许带引号，Windows 上会丢。 */
    private void removeKeys(String name, String patch) {
        if (!patch.matches("data: \\{[A-Z0-9_]+: null(, [A-Z0-9_]+: null)*}")) {
            throw new AssertionError("unexpected patch");
        }
        for (String entry : patch.substring("data: {".length(), patch.length() - 1).split(", ")) {
            secrets.get(name).remove(entry.substring(0, entry.indexOf(':')));
        }
    }

    private static Result ok(String stdout) {
        return new Result(0, stdout, "");
    }

    // ---- 端口转发与运维接口

    @Override
    public synchronized Tunnel forward(List<String> command) {
        if (!command.subList(1, 5).equals(List.of("--context", "test", "--namespace", "game")) || !command.get(7).equals(":mgmt")) {
            throw new AssertionError("unexpected tunnel " + command);
        }
        String target = command.get(6);
        if (target.equals("statefulset/game-data")) {
            return tunnel(admin, false);
        }
        Pod pod = pods.get(target.substring("pod/".length()));
        if (pod == null || !pod.ready) {
            throw OpsFailure.failed("kubectl port-forward failed: connection refused");
        }
        String body = Kube.JSON.createObjectNode().put("zone_id", 1).put("node_id", pod.node).put("instance_id", pod.instance).toString();
        try {
            return tunnel(serve(exchange -> reply(exchange, 200, body)), true);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Tunnel tunnel(HttpServer server, boolean stop) {
        return new Tunnel() {
            @Override
            public int localPort() {
                return server.getAddress().getPort();
            }

            @Override
            public void close() {
                if (stop) {
                    server.stop(0);
                }
            }
        };
    }

    private interface Handler {
        void handle(HttpExchange exchange) throws IOException;
    }

    private static HttpServer serve(Handler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                handler.handle(exchange);
            }
        });
        server.start();
        return server;
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
    }

    private synchronized void admin(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        byte[] raw = exchange.getRequestBody().readAllBytes();
        if (!TOKEN.equals(exchange.getRequestHeaders().getFirst("X-Game-Admin-Token")) || exchange.getRequestHeaders().getFirst("X-Game-Operator") == null) {
            reply(exchange, 401, "");
            return;
        }
        if (!method.equals("GET")) {
            writes.add(method + " " + path);
        }
        if (path.equals("/admin/audit/replay")) {
            replay(exchange, new String(raw, StandardCharsets.UTF_8));
            return;
        }
        JsonNode body = Kube.JSON.readTree(raw);
        if (path.startsWith("/admin/zones")) {
            zones(exchange, method + " " + path, body);
            return;
        }
        String workload = path.startsWith("/admin/gates") ? "game-gate" : "game-scene";
        if (method.equals("GET")) {
            reply(exchange, 200, directory(workload).toString());
        } else if (method.equals("POST")) {
            mark(exchange, workload, body);
        } else if (path.equals("/admin/scenes/zones/1")) {
            reply(exchange, directory(workload).isEmpty() ? 204 : 409, "");
        } else {
            marks.remove(Long.parseLong(path.substring(path.lastIndexOf('/') + 1)));
            reply(exchange, 204, "");
        }
    }

    /** 每行 {@code tx…} 算一条流水，按整行认重；{@code bad…} 解析不了。 */
    private void replay(HttpExchange exchange, String log) throws IOException {
        int inserted = 0;
        int malformed = 0;
        ArrayNode problems = Kube.JSON.createArrayNode();
        List<String> lines = log.lines().toList();
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).startsWith("bad")) {
                malformed++;
                problems.add("line " + (i + 1) + ": missing or malformed fields");
            } else if (lines.get(i).startsWith("tx") && !"dry_run=true".equals(exchange.getRequestURI().getQuery()) && replayed.add(lines.get(i))) {
                inserted++;
            }
        }
        ObjectNode stats = Kube.JSON.createObjectNode().put("lines", lines.size()).put("inserted", inserted).put("malformed", malformed)
                .put("aborted", !idLease);
        stats.set("problems", problems);
        reply(exchange, 200, stats.toString());
    }

    private ArrayNode directory(String workload) {
        ArrayNode views = Kube.JSON.createArrayNode();
        for (Pod pod : pods.values()) {
            if (!pod.workload.equals(workload) || !pod.ready) {
                continue;
            }
            Mark mark = marks.get(pod.node);
            ObjectNode view = views.addObject().put("node_id", pod.node).put("instance_id", pod.instance).put("player_count", pod.players)
                    .put("stale_mark", mark != null && !marked(pod));
            Long since = marked(pod) ? mark.since() : null;
            if (workload.equals("game-gate")) {
                view.put("draining_since", since).put("drained", since != null && pod.players == 0 ? "players" : null);
            } else {
                view.put("evacuating_since", since).put("evacuated", since != null && pod.players == 0);
            }
        }
        return views;
    }

    private void mark(HttpExchange exchange, String workload, JsonNode body) throws IOException {
        long node = body.path("node_id").asLong();
        List<Pod> serving = pods.values().stream().filter(pod -> pod.workload.equals(workload) && pod.ready).toList();
        Pod target = serving.stream().filter(pod -> pod.node == node).findFirst().orElse(null);
        if (target == null) {
            reply(exchange, 404, "");
            return;
        }
        boolean last = serving.stream().allMatch(pod -> pod == target || marked(pod));
        if (last && !body.path("force").asBoolean()) {
            ObjectNode problem = Kube.JSON.createObjectNode().put("status", 409)
                    .put("detail", (workload.equals("game-gate") ? "last_gate" : "last_node") + "：没有别的了");
            reply(exchange, 409, problem.toString());
            return;
        }
        boolean fresh = !marked(target);
        if (fresh) {
            marks.put(node, new Mark(target.instance, 1000 + now / 1000));
        }
        ObjectNode result = Kube.JSON.createObjectNode().put("node_id", node).put("instance_id", target.instance).put("marked", fresh);
        result.put(workload.equals("game-gate") ? "draining_since" : "evacuating_since", marks.get(node).since());
        if (workload.equals("game-gate")) {
            result.put("peer_headroom", 0);
        }
        reply(exchange, 200, result.toString());
    }

    private void zones(HttpExchange exchange, String request, JsonNode body) throws IOException {
        if (request.equals("GET /admin/zones")) {
            reply(exchange, 200, Kube.JSON.createArrayNode().add(zone).toString());
            return;
        }
        if (request.equals("POST /admin/zones")) {
            zone = body.deepCopy();
        } else if (zone == null) {
            reply(exchange, 404, "");
            return;
        }
        String version = "\"" + zone.hashCode() + "\"";
        switch (request) {
            case "POST /admin/zones/1/maintenance" -> zone.put("manual_status", 1);
            case "POST /admin/zones/1/open" -> zone.put("manual_status", 0);
            case "PUT /admin/zones/1" -> {
                if (!version.equals(exchange.getRequestHeaders().getFirst("If-Match"))) {
                    reply(exchange, 412, "");
                    return;
                }
                zone.setAll((ObjectNode) body);
            }
            default -> { }
        }
        exchange.getResponseHeaders().add("ETag", "\"" + zone.hashCode() + "\"");
        reply(exchange, 200, zone.toString());
    }

    @Override
    public void close() {
        admin.stop(0);
    }

    /** 仓库根：测试可能在模块目录里跑，也可能在根目录。 */
    static Path repo() {
        return Files.isDirectory(Path.of("../game-discovery")) ? Path.of("..") : Path.of(".");
    }
}
