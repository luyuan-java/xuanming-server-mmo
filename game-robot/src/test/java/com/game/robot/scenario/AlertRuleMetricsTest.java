package com.game.robot.scenario;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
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
 * 告警规则引用的指标都真的注册过（扫描仓库文件，与 NamespaceLiteralGuardTest 同类）。指标名、类型后缀或标签写错时 Prometheus 不报错，
 * 规则只是永远不响。这里把 {@code deploy/k8s} 每个 {@code expr} 里本项目的指标还原成 Micrometer 名字，核对：
 * <ul>
 *   <li>名字在 main 代码里注册过，类型与后缀相符：{@code _total} = Counter，{@code _seconds_count / _sum / _bucket / _max} = Timer，
 *       {@code _count / _sum / _bucket / _max} = DistributionSummary，其余 = Gauge；</li>
 *   <li>选择器的标签键出现在注册它的文件里（抓取目标标签与进程公共标签除外），标签取值（{@code =~} 的备选逐个）在代码里出现过。</li>
 * </ul>
 * shortcut: 类型按「注册语句里有没有 counter / timer / gauge / summary 字样」判断，不解析 Java；包装函数的名字看不出类型时会误报，那时给它改名。
 */
class AlertRuleMetricsTest {

    enum Kind { COUNTER, TIMER, GAUGE, SUMMARY }

    record Expression(String file, String alert, String text) {
    }

    private static final String NAME = "(?:game|gate|battle|payment)(?:[._][a-z0-9]+)+";
    private static final Pattern LITERAL = Pattern.compile("\"(" + NAME + ")\"");
    private static final Pattern CONSTANT = Pattern.compile("\\b([A-Z][A-Z0-9_]*)\\s*=\\s*\"(" + NAME + ")\"");
    private static final Pattern CONSTANT_WITH_SUFFIX = Pattern.compile("\\b([A-Z][A-Z0-9_]*)\\s*\\+\\s*\"(\\.[a-z0-9._]+)\"");
    private static final Pattern SELECTOR = Pattern.compile("\\b((?:game|gate|battle|payment)_[a-z0-9_]+)\\b(?:\\{([^}]*)})?");
    private static final Pattern LABEL_MATCHER = Pattern.compile("(\\w+)\\s*(=~|!~|!=|=)\\s*\"([^\"]*)\"");
    /** 注释，或一个字符串字面量（第 1 组，原样留下：路径字面量里的「/**」不是注释开头）。 */
    private static final Pattern COMMENT = Pattern.compile("(\"(?:[^\"\\\\\n]++|\\\\.)*+\")|/\\*(?s:.*?)\\*/|//[^\n]*");
    /** 抓取目标标签（ops-release-spec §5.13）、进程公共标签（application.yaml 的 management.metrics.tags）与直方图的 le。 */
    private static final Set<String> OUTER_LABELS =
            Set.of("namespace", "zone", "instance", "job", "pod", "application", "release_track", "le");

    private static Path root;

    @BeforeAll
    static void 找仓库根() {
        root = Files.isDirectory(Path.of("../deploy/k8s")) ? Path.of("..") : Path.of(".");
        Assumptions.assumeTrue(Files.isDirectory(root.resolve("deploy/k8s")), "找不到仓库根（单独构建 game-robot）");
    }

    @Test
    void 告警表达式里的指标_名字_类型_标签都对得上注册处() throws IOException {
        List<Expression> expressions = new ArrayList<>();
        try (Stream<Path> files = Files.list(root.resolve("deploy/k8s"))) {
            for (Path file : files.filter(f -> f.toString().endsWith(".yaml")).sorted().toList()) {
                expressions.addAll(expressions(file.getFileName().toString(), Files.readString(file, StandardCharsets.UTF_8)));
            }
        }
        assertThat(expressions).as("扫到了告警表达式").hasSizeGreaterThan(60);
        assertThat(problems(mainSources(root), expressions)).isEmpty();
    }

    @Test
    void 核对办法本身抓得住四类写错() {
        Map<String, String> sources = Map.of("game-x/src/main/java/X.java", """
                /** 注释里的 "game.x.commented" 不算。 */
                static final String ROUTE = "/admin/**";
                static final String CALLS = "game.x.calls";
                Timer t = Timer.builder(CALLS).tag("result", ok ? "ok" : "error").register(registry);
                Counter c = Counter.builder(CALLS + ".errors").register(registry);
                Gauge.builder("game.x.age", this, X::age).baseUnit("seconds").register(registry);
                DistributionSummary.builder("game.x.wait").baseUnit("seconds").register(registry);
                """);
        assertThat(problems(sources, List.of(expression("sum(rate(game_x_calls_seconds_count{result=~\"ok|error\",zone=\"1\"}[5m])) > 0"
                + " and game_x_calls_errors_total > 0 and game_x_age_seconds > 1 and game_x_wait_seconds_count > 0")))).isEmpty();
        assertThat(problems(sources, List.of(expression("game_x_calls_total > 0")))).as("计时器当计数器用").hasSize(1);
        assertThat(problems(sources, List.of(expression("game_x_missing_total > 0")))).as("没有注册").hasSize(1);
        assertThat(problems(sources, List.of(expression("game_x_calls_seconds_count{track=\"a\"} > 0")))).as("没有这个标签").hasSize(1);
        assertThat(problems(sources, List.of(expression("game_x_calls_seconds_count{result=\"failed\"} > 0")))).as("没有这个取值").hasSize(1);
        assertThat(problems(sources, List.of(expression("game_x_commented > 0")))).as("只在注释里出现").hasSize(1);
    }

    private static Expression expression(String text) {
        return new Expression("x.yaml", "X", text);
    }

    /** 逐个选择器核对，返回全部对不上的（空 = 都对得上）。 */
    static List<String> problems(Map<String, String> sources, List<Expression> expressions) {
        Map<String, Map<Kind, Set<String>>> meters = meters(sources);
        String allCode = String.join("\n", sources.values());
        Set<String> problems = new TreeSet<>();
        for (Expression expression : expressions) {
            Matcher selector = SELECTOR.matcher(expression.text());
            while (selector.find()) {
                String at = expression.file() + " " + expression.alert() + " " + selector.group(1);
                Set<String> registrars = registrars(meters, selector.group(1));
                if (registrars == null) {
                    problems.add(at + ": no meter of that name and type is registered in src/main");
                    continue;
                }
                Matcher label = LABEL_MATCHER.matcher(selector.group(2) == null ? "" : selector.group(2));
                while (label.find()) {
                    String key = label.group(1);
                    if (OUTER_LABELS.contains(key)) {
                        continue;
                    }
                    if (registrars.stream().noneMatch(file -> sources.get(file).contains("\"" + key + "\""))) {
                        problems.add(at + ": label " + key + " is not set in " + registrars);
                        continue;
                    }
                    String[] values = label.group(2).endsWith("~") ? label.group(3).split("\\|") : new String[] {label.group(3)};
                    for (String value : values) {
                        // 带通配的备选不核对；取值要么是字面量，要么是枚举常量转小写
                        if (!value.matches("[A-Za-z0-9_-]+") || allCode.contains("\"" + value + "\"")
                                || Pattern.compile("\\b" + value.toUpperCase(Locale.ROOT) + "\\b").matcher(allCode).find()) {
                            continue;
                        }
                        problems.add(at + ": label " + key + " never takes the value " + value);
                    }
                }
            }
        }
        return List.copyOf(problems);
    }

    /** 导出名对应的注册文件；名字没注册过，或后缀与类型不符，为 null。 */
    private static Set<String> registrars(Map<String, Map<Kind, Set<String>>> meters, String exported) {
        if (exported.endsWith("_total")) {
            // Micrometer 给 Counter 补 _total，名字本来就以它结尾时不重复补
            Set<String> plain = meters.getOrDefault(exported, Map.of()).get(Kind.COUNTER);
            return plain != null ? plain
                    : meters.getOrDefault(exported.substring(0, exported.length() - "_total".length()), Map.of()).get(Kind.COUNTER);
        }
        Matcher timer = Pattern.compile("(.*)_seconds_(count|sum|bucket|max)").matcher(exported);
        if (timer.matches()) {
            Map<Kind, Set<String>> kinds = meters.getOrDefault(timer.group(1), Map.of());
            // 基本单位写在 baseUnit("seconds") 里的 DistributionSummary，导出名与 Timer 一样
            Set<String> inSeconds = kinds.containsKey(Kind.TIMER) ? kinds.get(Kind.TIMER) : kinds.get(Kind.SUMMARY);
            if (inSeconds != null) {
                return inSeconds;
            }
        }
        Matcher summary = Pattern.compile("(.*)_(count|sum|bucket|max)").matcher(exported);
        if (summary.matches() && meters.getOrDefault(summary.group(1), Map.of()).containsKey(Kind.SUMMARY)) {
            return meters.get(summary.group(1)).get(Kind.SUMMARY);
        }
        Set<String> gauge = meters.getOrDefault(exported, Map.of()).get(Kind.GAUGE);
        return gauge != null || !exported.endsWith("_seconds") ? gauge
                // 基本单位写在 baseUnit("seconds") 里的 Gauge，导出名会带上单位
                : meters.getOrDefault(exported.substring(0, exported.length() - "_seconds".length()), Map.of()).get(Kind.GAUGE);
    }

    /** main 代码里注册的指标：导出名（点换成下划线）→ 类型 → 出现的文件。 */
    private static Map<String, Map<Kind, Set<String>>> meters(Map<String, String> sources) {
        Map<String, Map<Kind, Set<String>>> meters = new HashMap<>();
        sources.forEach((file, source) -> {
            Map<String, String> constants = new HashMap<>();
            Matcher constant = CONSTANT.matcher(source);
            while (constant.find()) {
                constants.put(constant.group(1), constant.group(2));
            }
            if (constants.isEmpty() && !LITERAL.matcher(source).find()) {
                return;
            }
            String code = COMMENT.matcher(source).replaceAll("$1");
            for (String statement : code.split("[;{}]")) {
                String lower = statement.toLowerCase(Locale.ROOT);
                for (Kind kind : Kind.values()) {
                    if (!lower.contains(kind.name().toLowerCase(Locale.ROOT))) {
                        continue;
                    }
                    names(statement, constants).forEach(name -> meters.computeIfAbsent(name.replace('.', '_'), k -> new EnumMap<>(Kind.class))
                            .computeIfAbsent(kind, k -> new TreeSet<>()).add(file));
                }
            }
        });
        return meters;
    }

    /** 一条语句里出现的指标名：字面量、本文件常量、「常量 + 后缀字面量」。 */
    private static Set<String> names(String statement, Map<String, String> constants) {
        Set<String> names = new TreeSet<>();
        Matcher literal = LITERAL.matcher(statement);
        while (literal.find()) {
            names.add(literal.group(1));
        }
        Matcher suffixed = CONSTANT_WITH_SUFFIX.matcher(statement);
        while (suffixed.find()) {
            if (constants.containsKey(suffixed.group(1))) {
                names.add(constants.get(suffixed.group(1)) + suffixed.group(2));
            }
        }
        constants.forEach((name, value) -> {
            if (Pattern.compile("\\b" + name + "\\b(?!\\s*=|\\s*\\+\\s*\")").matcher(statement).find()) {
                names.add(value);
            }
        });
        return names;
    }

    /** 一份规则文件里全部 {@code expr:}（单行或 {@code |} 块），带所属告警名。 */
    static List<Expression> expressions(String file, String yaml) {
        List<Expression> expressions = new ArrayList<>();
        String[] lines = yaml.split("\\R", -1);
        String alert = "?";
        for (int i = 0; i < lines.length; i++) {
            String text = lines[i].strip();
            if (text.startsWith("- alert:")) {
                alert = text.substring("- alert:".length()).strip();
            }
            if (!text.startsWith("expr:")) {
                continue;
            }
            StringBuilder body = new StringBuilder(text.substring("expr:".length()).strip());
            if (body.toString().matches("[|>]-?")) {
                body.setLength(0);
                int indent = lines[i].indexOf("expr:");
                while (i + 1 < lines.length && (lines[i + 1].isBlank() || lines[i + 1].length() - lines[i + 1].stripLeading().length() > indent)) {
                    body.append(lines[++i]).append('\n');
                }
            }
            expressions.add(new Expression(file, alert, body.toString()));
        }
        return expressions;
    }

    static Map<String, String> mainSources(Path root) throws IOException {
        Map<String, String> sources = new TreeMap<>();
        try (Stream<Path> modules = Files.list(root)) {
            for (Path module : modules.filter(m -> m.getFileName().toString().startsWith("game-")).toList()) {
                Path dir = module.resolve("src/main/java");
                if (!Files.isDirectory(dir)) {
                    continue;
                }
                try (Stream<Path> files = Files.walk(dir)) {
                    for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                        sources.put(root.relativize(file).toString().replace('\\', '/'), Files.readString(file, StandardCharsets.UTF_8));
                    }
                }
            }
        }
        assertThat(sources).as("扫到了 main 源码").hasSizeGreaterThan(300);
        return sources;
    }
}
