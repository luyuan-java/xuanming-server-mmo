package com.game.ops;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一个 K8s namespace 上的 kubectl 与 helm。集群上下文必须显式给，不用本机当前的那个。
 * 读操作总是执行；写操作先把命令打出来再执行，{@code --dry-run} 只打印。stdin 里的内容（秘密）从不打印。
 */
final class Kube {

    static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration QUICK = Duration.ofSeconds(60);

    private final CommandRunner runner;
    private final String context;
    private final String namespace;
    private final boolean dryRun;
    private final PrintStream out;

    Kube(CommandRunner runner, String context, String namespace, boolean dryRun, PrintStream out) {
        this.runner = runner;
        this.context = context;
        this.namespace = namespace;
        this.dryRun = dryRun;
        this.out = out;
    }

    String namespace() {
        return namespace;
    }

    boolean dryRun() {
        return dryRun;
    }

    /** {@code kubectl get <what...> -o json}；对象不存在返回 null。 */
    JsonNode get(String... what) {
        List<String> command = kubectl("get");
        command.addAll(Arrays.asList(what));
        command.addAll(List.of("--ignore-not-found", "-o", "json"));
        String text = checked(command, null, QUICK).strip();
        if (text.isEmpty()) {
            return null;
        }
        try {
            return JSON.readTree(text);
        } catch (JsonProcessingException e) {
            throw OpsFailure.failed("kubectl get " + String.join(" ", what) + " did not return JSON");
        }
    }

    /** 列表里的对象，selector 为 null = 全部；没有匹配的返回空列表。 */
    List<JsonNode> list(String kind, String selector) {
        JsonNode found = selector == null ? get(kind) : get(kind, "-l", selector);
        List<JsonNode> items = new ArrayList<>();
        if (found != null) {
            found.path("items").forEach(items::add);
        }
        return items;
    }

    /** Secret 的明文，只在内存里用；不存在返回空表。 */
    Map<String, String> secret(String name) {
        Map<String, String> values = new LinkedHashMap<>();
        JsonNode secret = get("secret", name);
        if (secret != null) {
            secret.path("data").properties().forEach(entry -> values.put(entry.getKey(),
                    new String(Base64.getDecoder().decode(entry.getValue().asText()), StandardCharsets.UTF_8)));
        }
        return values;
    }

    /** 对象的某个 condition 是不是 True；对象不存在算不是。 */
    static boolean condition(JsonNode object, String type) {
        if (object != null) {
            for (JsonNode condition : object.path("status").path("conditions")) {
                if (type.equals(condition.path("type").asText())) {
                    return "True".equals(condition.path("status").asText());
                }
            }
        }
        return false;
    }

    /** 一个 Pod 或 Job 的日志。 */
    String logs(String target) {
        return checked(kubectl("logs", target), null, QUICK);
    }

    void write(Duration timeout, String stdin, String... args) {
        List<String> command = kubectl(args);
        announce(command);
        if (!dryRun) {
            checked(command, stdin, timeout);
        }
    }

    /** 把 chart 引用的本地模板库打进它的 {@code charts/}（不入库的目录）。每次都重打：模板改过才用得上。 */
    void vendor(String chart) {
        checked(List.of("helm", "dependency", "update", "--skip-refresh", chart), null, QUICK);
    }

    /** 渲染 chart，不碰集群；先要 {@link #vendor}。 */
    String template(HelmRelease release) {
        List<String> command = new ArrayList<>(List.of("helm", "template", release.name(), release.chart(), "--namespace", namespace));
        release.values().forEach(file -> command.addAll(List.of("--values", file)));
        return checked(command, null, QUICK);
    }

    /** 某一版已装 release 的清单（含钩子以外的全部对象）。 */
    String manifest(String release, long revision) {
        return checked(helm("get", "manifest", release, "--revision", Long.toString(revision)), null, QUICK);
    }

    void helm(Duration timeout, String... args) {
        List<String> command = helm(args);
        announce(command);
        if (!dryRun) {
            checked(command, null, timeout);
        }
    }

    /** 这个 release 装过没有。 */
    boolean installed(String release) {
        return !checked(helm("list", "--all", "--quiet", "--filter", "^" + release + "$"), null, QUICK).isBlank();
    }

    /** 转发到 Pod 或工作负载的管理端口（容器端口名 mgmt），本地端口随机。 */
    CommandRunner.Tunnel forward(String target) {
        return runner.forward(kubectl("port-forward", target, ":mgmt"));
    }

    private List<String> kubectl(String... args) {
        List<String> command = new ArrayList<>(List.of("kubectl", "--context", context, "--namespace", namespace));
        command.addAll(Arrays.asList(args));
        return command;
    }

    private List<String> helm(String... args) {
        List<String> command = new ArrayList<>(List.of("helm", "--kube-context", context, "--namespace", namespace));
        command.addAll(Arrays.asList(args));
        return command;
    }

    private void announce(List<String> command) {
        out.println((dryRun ? "[dry-run] " : "+ ") + String.join(" ", command));
    }

    private String checked(List<String> command, String stdin, Duration timeout) {
        CommandRunner.Result result = runner.run(command, stdin, timeout);
        if (!result.ok()) {
            throw OpsFailure.failed(String.join(" ", command) + " exited with " + result.exitCode() + ": " + result.stderr().strip());
        }
        return result.stdout();
    }
}
