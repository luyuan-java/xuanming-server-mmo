package com.game.gateway.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.discovery.killswitch.KillSwitchAutoConfiguration;
import com.game.proto.common.base.eNodeType;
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
 * 提供内部接口又连着 Redis 的进程（加上接客户端的 gate）都要装热关停，后台也要收得下它们的类型规则。漏了哪一头都不报错，
 * 只是出事时规则写不进去、或者写成功了谁也不停，所以按源码和配置扫。
 *
 * <p>不连 Redis 的（排行、支付）没处读规则，它们的客户端方法由 gate 按全局规则关。
 */
class KillSwitchCoverageTest {

    private static final Pattern PROVIDES_RPC = Pattern.compile("@DubboService|new ServiceConfig<");
    private static final Pattern USES_REDIS = Pattern.compile("\\bRedissonClient\\b");
    private static final Pattern ENABLED = Pattern.compile("(?m)^  killswitch:\\R    enabled: true\\s*$");

    @Test
    void 接请求又连着Redis的进程都装热关停_类型名合法_后台收得下类型规则() throws IOException {
        Path root = Files.isDirectory(Path.of("../game-discovery")) ? Path.of("..") : Path.of(".");
        Assumptions.assumeTrue(Files.isDirectory(root.resolve("game-discovery/src/main/java")), "找不到仓库根（单独构建 game-gateway）");
        List<String> checked = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        try (Stream<Path> modules = Files.list(root)) {
            for (Path module : modules.sorted().toList()) {
                Path yaml = module.resolve("src/main/resources/application.yaml");
                if (!Files.isRegularFile(yaml)) {
                    continue;
                }
                String name = module.getFileName().toString();
                String source = mainSource(module);
                boolean serves = name.equals("game-gate") || PROVIDES_RPC.matcher(source).find();
                if (!serves || !USES_REDIS.matcher(source).find()) {
                    continue;
                }
                checked.add(name);
                Matcher enabled = ENABLED.matcher(Files.readString(yaml, StandardCharsets.UTF_8));
                if (!enabled.find()) {
                    problems.add(name + ": game.killswitch.enabled 没有打开");
                }
                String type = KillSwitchAutoConfiguration.inferNodeType(name);
                if (Stream.of(eNodeType.values()).noneMatch(t -> t.name().equals(type))) {
                    problems.add(name + ": 类型名 \"" + type + "\" 不在 eNodeType 里");
                }
                // 占节点号的，后台按目录或租约核对在线实例；不占的查不到，要列进 TYPES_WITHOUT_NODE_ID 才收得下类型规则
                boolean takesNodeId = source.contains("NodeIdLease.acquire");
                if (takesNodeId == KillSwitchRuleStore.TYPES_WITHOUT_NODE_ID.contains(type)) {
                    problems.add(name + ": 占节点号=" + takesNodeId + "，与 KillSwitchRuleStore.TYPES_WITHOUT_NODE_ID 对不上");
                }
            }
        }
        assertThat(checked).as("扫描本身要扫得到").contains("game-gate", "game-scene", "game-chat", "game-content-guard");
        assertThat(problems).isEmpty();
    }

    private static String mainSource(Path module) throws IOException {
        try (Stream<Path> files = Files.walk(module.resolve("src/main/java"))) {
            List<Path> java = files.filter(f -> f.toString().endsWith(".java")).toList();
            StringBuilder all = new StringBuilder();
            for (Path file : java) {
                all.append(Files.readString(file, StandardCharsets.UTF_8)).append('\n');
            }
            return all.toString();
        }
    }
}
