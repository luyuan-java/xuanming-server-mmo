package com.game.robot.scenario;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.game.robot.scenario.AlertRuleMetricsTest.Expression;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * {@code deploy/observability} 里写错了也不报错的几处：看板引用了不存在的指标或变量，格子就一直是空的；看板没列进 kustomization、
 * 监控对象少了 Prometheus 选用的标签，就根本没装上；镜像里不开 JSON 日志，采集就解不出字段。指标名的核对办法与 {@link AlertRuleMetricsTest} 相同。
 */
class DashboardMetricsTest {

    private static final Pattern VARIABLE = Pattern.compile("\\$\\{?([A-Za-z_]\\w*)");
    private static final Pattern MONITOR = Pattern.compile("(?m)^kind: (PrometheusRule|PodMonitor|ServiceMonitor)$");

    private static Path root;
    /** 文件名 → 看板。 */
    private static final Map<String, JsonNode> DASHBOARDS = new TreeMap<>();

    @BeforeAll
    static void 读全部看板() throws IOException {
        root = Files.isDirectory(Path.of("../deploy/observability")) ? Path.of("..") : Path.of(".");
        Path dir = root.resolve("deploy/observability/grafana/dashboards");
        Assumptions.assumeTrue(Files.isDirectory(dir), "找不到仓库根（单独构建 game-robot）");
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : files.toList()) {
                DASHBOARDS.put(file.getFileName().toString(), new ObjectMapper().readTree(Files.readString(file, StandardCharsets.UTF_8)));
            }
        }
        assertThat(DASHBOARDS).as("扫到了看板").hasSizeGreaterThan(5);
    }

    @Test
    void 看板引用的指标_名字_类型_标签都对得上注册处() throws IOException {
        List<Expression> expressions = new ArrayList<>();
        DASHBOARDS.forEach((file, dashboard) -> {
            for (JsonNode panel : dashboard.path("panels")) {
                for (JsonNode target : panel.path("targets")) {
                    expressions.add(new Expression(file, panel.path("title").asText(), target.path("expr").asText()));
                }
            }
        });
        assertThat(expressions).as("扫到了看板表达式").hasSizeGreaterThan(100);
        assertThat(AlertRuleMetricsTest.problems(AlertRuleMetricsTest.mainSources(root), expressions)).isEmpty();
    }

    @Test
    void 看板用到的变量都在本看板里定义过() {
        Set<String> problems = new TreeSet<>();
        DASHBOARDS.forEach((file, dashboard) -> {
            Set<String> defined = new HashSet<>();
            dashboard.at("/templating/list").forEach(variable -> defined.add(variable.path("name").asText()));
            Matcher used = VARIABLE.matcher(dashboard.toString());
            while (used.find()) {
                // __ 开头的是 Grafana 自带的
                if (!used.group(1).startsWith("__") && !defined.contains(used.group(1))) {
                    problems.add(file + ": $" + used.group(1));
                }
            }
        });
        assertThat(problems).isEmpty();
    }

    @Test
    void 看板的uid等于文件名_并且列进了kustomization() throws IOException {
        String kustomization = Files.readString(root.resolve("deploy/observability/kustomization.yaml"), StandardCharsets.UTF_8);
        DASHBOARDS.forEach((file, dashboard) -> {
            assertThat(dashboard.path("uid").asText() + ".json").isEqualTo(file);
            assertThat(kustomization).contains("files: [grafana/dashboards/" + file + "]");
        });
    }

    @Test
    void 告警与抓取配置都带着kube_prometheus_stack选用的标签() throws IOException {
        List<String> missing = new ArrayList<>();
        int monitors = 0;
        for (String dir : List.of("deploy/k8s", "deploy/observability")) {
            try (Stream<Path> files = Files.walk(root.resolve(dir))) {
                for (Path file : files.filter(f -> f.toString().endsWith(".yaml")).toList()) {
                    for (String document : Files.readString(file, StandardCharsets.UTF_8).split("(?m)^---\\s*$")) {
                        if (!MONITOR.matcher(document).find()) {
                            continue;
                        }
                        monitors++;
                        if (!document.contains("release: kube-prometheus-stack")) {
                            missing.add(file.toString());
                        }
                    }
                }
            }
        }
        assertThat(monitors).as("扫到了监控对象").isGreaterThan(8);
        assertThat(missing).isEmpty();
    }

    @Test
    void 镜像里缺省输出JSON日志() throws IOException {
        assertThat(Files.readString(root.resolve("deploy/docker/Dockerfile"), StandardCharsets.UTF_8)).contains("\nENV GAME_LOG_FORMAT=logstash\n");
    }
}
