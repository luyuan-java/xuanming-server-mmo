package com.game.robot.scenario;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * 每个 Dubbo 引用都要带重连参数（{@code DubboReconnectParameters}，按节点直连的用 {@code reconnectParameters()}）。漏了不报错，
 * 只是后端重启后要等 Dubbo 缺省的 60 秒才连回去，平时看不出来，所以按源码扫。
 */
class DubboReferenceReconnectTest {

    /** 一个引用从这里开始；注解与它的参数、编程式引用与它的 set 调用都写在后面这么多字符以内。 */
    private static final Pattern REFERENCE = Pattern.compile("@DubboReference\\(|new (?:org\\.apache\\.dubbo\\.config\\.)?ReferenceConfig<");
    private static final int WINDOW = 1_200;

    static List<String> withoutReconnect(String file, String source) {
        List<String> missing = new ArrayList<>();
        Matcher m = REFERENCE.matcher(source);
        while (m.find()) {
            String text = source.substring(m.start(), Math.min(source.length(), m.start() + WINDOW));
            // 只看到下一个引用为止，不借它的参数
            Matcher next = REFERENCE.matcher(text);
            if (next.find(1)) {
                text = text.substring(0, next.start());
            }
            if (!text.contains("DubboReconnectParameters") && !text.contains("setParameters(reconnectParameters())")) {
                missing.add(file + ":" + source.substring(0, m.start()).lines().count());
            }
        }
        return missing;
    }

    @Test
    void 全部Dubbo引用都带重连参数() throws IOException {
        Path root = Files.isDirectory(Path.of("../game-discovery")) ? Path.of("..") : Path.of(".");
        Assumptions.assumeTrue(Files.isDirectory(root.resolve("game-discovery/src/main/java")), "找不到仓库根（单独构建 game-robot）");
        List<String> missing = new ArrayList<>();
        int references = 0;
        try (Stream<Path> modules = Files.list(root)) {
            for (Path dir : modules.map(p -> p.resolve("src/main/java")).filter(Files::isDirectory).toList()) {
                try (Stream<Path> files = Files.walk(dir)) {
                    for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                        String source = Files.readString(file, StandardCharsets.UTF_8);
                        references += (int) REFERENCE.matcher(source).results().count();
                        missing.addAll(withoutReconnect(root.relativize(file).toString().replace('\\', '/'), source));
                    }
                }
            }
        }
        assertThat(references).as("扫到了引用").isGreaterThan(25);
        assertThat(missing).as("没带重连参数的 Dubbo 引用").isEmpty();
    }

    @Test
    void 自检_漏了的认得出_不会借用下一个引用的参数() {
        assertThat(withoutReconnect("A.java", """
                @DubboReference(group = "a", check = false)
                private A a;
                @DubboReference(group = "b", parameters = {HEARTBEAT_KEY, DubboReconnectParameters.HEARTBEAT_MS})
                private B b;
                var c = new ReferenceConfig<C>();
                c.setParameters(reconnectParameters());
                """)).containsExactly("A.java:1");
    }
}
