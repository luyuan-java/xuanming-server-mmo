package com.game.robot.scenario;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.robot.CrashWindowOptions;
import com.game.robot.CrashWindowOptions.Variant;
import com.game.robot.RobotOptions;
import com.game.robot.scenario.BattleCrashChecks.Stage;
import com.game.robot.scenario.BattleCrashChecks.State;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.FileSystemResource;

/**
 * {@code tools/local/battle-crash-window.sh}（故障变体的编排脚本）不走样：它「按 start-slice.sh 的方式」单独重启一个进程，所以重启用的函数、
 * 端口表、命令行、环境变量（与 {@code fault-drill.sh} 共用的 {@code lib/slice-restart.sh}）必须与 {@code start-slice.sh} 逐字相同
 * ——以后有人改了 start-slice.sh 而没有同步这里，本测试就会失败。
 * 另外钉住它与 robot 之间的约定（状态文件的断点信号、缺省路径、两次调用的命令行、判定版本标记、双 scene 切片的指标地址），以及脚本自己
 * 容易写错的两处：放后台的必须是 JVM 本身（否则杀不到它）、旧的 robot 包在前置里被拒绝。脚本本身要活的切片才跑得起来，这里只做文本层面的核对。
 */
class SliceScriptsTest {

    private static String startSlice;
    /** battle-crash-window.sh，其中 source 的 lib/slice-restart.sh 已经就地展开。 */
    private static String crashWindow;
    private static String stopSlice;
    private static Path root;

    @BeforeAll
    static void 读脚本() throws IOException {
        root = Files.isDirectory(Path.of("../tools/local")) ? Path.of("..") : Path.of(".");
        Path dir = root.resolve("tools/local");
        Assumptions.assumeTrue(Files.isRegularFile(dir.resolve("start-slice.sh")), "找不到 tools/local（单独构建 game-robot）");
        startSlice = Files.readString(dir.resolve("start-slice.sh"), StandardCharsets.UTF_8);
        String source = "source tools/local/lib/slice-restart.sh\n";
        crashWindow = Files.readString(dir.resolve("battle-crash-window.sh"), StandardCharsets.UTF_8);
        assertThat(crashWindow).containsOnlyOnce(source);
        crashWindow = crashWindow.replace(source, Files.readString(dir.resolve("lib/slice-restart.sh"), StandardCharsets.UTF_8));
        stopSlice = Files.readString(dir.resolve("stop-slice.sh"), StandardCharsets.UTF_8);
    }

    /** 顶格定义的 shell 函数体（{@code 名字() {} 到下一行顶格的 {@code }}）；没有这个函数为 null。 */
    private static String function(String script, String name) {
        Matcher m = Pattern.compile("(?ms)^" + Pattern.quote(name) + "\\(\\) \\{\\n(.*?)^}\\n").matcher(script);
        return m.find() ? m.group(1) : null;
    }

    private static List<String> matches(String script, String regex) {
        List<String> found = new ArrayList<>();
        Matcher m = Pattern.compile(regex, Pattern.MULTILINE).matcher(script);
        while (m.find()) {
            found.add(m.group(m.groupCount() == 0 ? 0 : 1));
        }
        return found;
    }

    @Test
    void 重启用的函数与start_slice逐字相同() {
        for (String name : List.of("launch", "wait_port", "wait_world_channels", "wait_battle_ready", "wait_match_ready")) {
            String original = function(startSlice, name);
            assertThat(original).as("start-slice.sh 里有 %s()", name).isNotNull();
            assertThat(function(crashWindow, name)).as("lib/slice-restart.sh 的 %s() 与 start-slice.sh 逐字相同", name).isEqualTo(original);
        }
        assertThat(crashWindow).containsOnlyOnce("\nGAME_SQL_BOOT_LIBRARY_ONLY=1 source tools/local/start-slice.sh\n");
        assertThat(crashWindow.indexOf("\nGAME_SQL_BOOT_LIBRARY_ONLY=1 source tools/local/start-slice.sh\n"))
                .as("先只读导入资格函数，再定义与 start-slice 逐字相同的 launch").isPositive().isLessThan(crashWindow.indexOf("\nlaunch() {\n"));
        assertThat(function(crashWindow, "launch")).doesNotContain("source ");
    }

    @Test
    void 端口表与场景节点表与start_slice相同() {
        for (String line : List.of("BATTLE_RPC_PORT=21200", "BATTLE_CLIENT_PORT=12000", "BATTLE_MGMT_PORT=18112", "MATCH_RPC_PORT=20888")) {
            assertThat(startSlice).contains("\n" + line + "\n");
            assertThat(crashWindow).contains("\n" + line + "\n");
        }

        Pattern nodes = Pattern.compile("(?ms)^SCENE_NODES=\\(\\n(.*?)^\\)\\n");
        Matcher original = nodes.matcher(startSlice);
        Matcher copy = nodes.matcher(crashWindow);
        assertThat(original.find()).isTrue();
        assertThat(copy.find()).isTrue();
        assertThat(copy.group(1)).isEqualTo(original.group(1));
        assertThat(original.group(1)).as("第一行是 game-scene：脚本重启的就是它").startsWith("  \"game-scene   21000 21100 18104\"\n");
    }

    @Test
    void 重启scene与battle的命令行和就绪判断与start_slice相同() {
        String sceneLaunch = "    launch \"$instance\" game-scene --server.port=\"$mgmt\" --game.scene.link-port=\"$link\" \\\n"
                + "        --game.scene.asset-rpc-port=\"$rpc\" --game.scene.scene-manager-url=\"$GAME_SCENE_MANAGER_URL\"\n"
                + "    wait_port \"$link\" \"$instance\"\n"
                + "    wait_port \"$rpc\" \"$instance\"\n"
                + "    wait_world_channels \"$instance\" \"$mgmt\"\n";
        assertThat(function(startSlice, "start_scene_nodes")).as("start-slice.sh 起 scene 的那几行").contains(sceneLaunch);
        // 本脚本里少一层 for 循环，缩进少两格
        assertThat(function(crashWindow, "restart_scene_node")).contains(sceneLaunch.replace("\n    ", "\n  ").replaceFirst("^    ", "  "));
        assertThat(startSlice).contains("GAME_SCENE_MANAGER_URL=\"${GAME_SCENE_MANAGER_URL:-tri://127.0.0.1:20882}\"");
        assertThat(crashWindow).contains("GAME_SCENE_MANAGER_URL=\"${GAME_SCENE_MANAGER_URL:-tri://127.0.0.1:20882}\"");

        assertThat(startSlice).contains("    launch game-battle game-battle\n    wait_battle_ready\n");
        assertThat(function(crashWindow, "restart_battle")).startsWith("  launch game-battle game-battle\n  wait_battle_ready\n");
    }

    @Test
    void start_slice导出的每个环境变量本脚本都带上_缺省值相同() {
        // 带缺省值的（${X:-v} 与只在没设时生效的 ${X-v} 两种写法）：整行相同。部署命名空间除外——它不靠本脚本的环境，
        // start-slice.sh 把切片生效的值写进 run/game-namespace、本脚本读回核对（见「部署命名空间」用例）
        List<String> defaulted = new ArrayList<>(matches(startSlice, "^(export (GAME_[A-Z_]+)=\"\\$\\{GAME_[A-Z_]+:?-[^}]*}\")$"));
        assertThat(defaulted).as("start-slice.sh 里带缺省值导出的变量").hasSizeGreaterThanOrEqualTo(11)
                .contains("export GAME_NAMESPACE=\"${GAME_NAMESPACE-game}\"");
        defaulted.remove("export GAME_NAMESPACE=\"${GAME_NAMESPACE-game}\"");
        for (String line : defaulted) {
            assertThat(crashWindow).as("本脚本有同一行 %s", line).contains("\n" + line + "\n");
        }
        // 没设就生成、写进 run/ 的秘密：本脚本从同一个文件读回
        Set<String> exported = new LinkedHashSet<>(matches(startSlice, "^export (GAME_[A-Z_]+)"));
        Set<String> withDefault = new LinkedHashSet<>(matches(startSlice, "^export (GAME_[A-Z_]+)=\"\\$\\{"));
        Set<String> generated = new LinkedHashSet<>(exported);
        generated.removeAll(withDefault);
        assertThat(generated).containsExactly("GAME_ADMIN_TOKEN", "GAME_GM_ADMIN_SECRET", "GAME_ASSET_OP_SECRET_GUILD", "GAME_BATTLE_TOKEN_SECRET",
                "GAME_SPECTATE_TOKEN_SECRET");
        Map<String, String> files = Map.of("GAME_ADMIN_TOKEN", "run/game-admin-token", "GAME_GM_ADMIN_SECRET", "run/game-gm-admin-secret",
                "GAME_ASSET_OP_SECRET_GUILD", "run/game-asset-op-secret-guild", "GAME_BATTLE_TOKEN_SECRET", "run/game-battle-token-secret",
                "GAME_SPECTATE_TOKEN_SECRET", "run/game-spectate-token-secret");
        for (String name : generated) {
            String file = files.get(name);
            assertThat(startSlice).as("start-slice.sh 把 %s 写进 %s", name, file).contains("printf \"%s\" \"$" + name + "\" > " + file);
            assertThat(crashWindow).contains("load_secret " + name + " " + file + " || exit 2");
        }
    }

    @Test
    void 动态导出的新域秘密_故障重启从同一文件读回且不重新生成() {
        // export "$secret_name" 不会被上面的字面量 export 扫描捕获，须单独守住完整循环。
        Pattern loop = Pattern.compile("(?ms)^for secret_name in (.*?)^done$");
        Matcher generated = loop.matcher(startSlice);
        Matcher recovered = loop.matcher(crashWindow);
        assertThat(generated.find()).as("start-slice 的新域秘密生成循环").isTrue();
        assertThat(recovered.find()).as("故障重启的秘密恢复循环").isTrue();
        String source = generated.group(1);
        String recovery = recovered.group(1);
        String names = source.substring(0, source.indexOf("; do"));
        assertThat(names.replace("\\\n", " ").trim().split("\\s+")).containsExactly(
                "GAME_ASSET_OP_SECRET_MAIL", "GAME_ASSET_OP_SECRET_TRADE", "MAIL_PRODUCER_SECRET_ADMIN", "MAIL_PRODUCER_SECRET_BATTLE",
                "MAIL_PRODUCER_SECRET_MATCH", "MAIL_PRODUCER_SECRET_RANK",
                "RANK_PRODUCER_SECRET_MATCH", "MMORPG_INTERNAL_SECRET_SCENE", "GAME_MALL_GATEWAY_SECRET",
                "GAME_MALL_PAYMENT_SECRET", "GAME_MALL_DELIVERY_SECRET", "GAME_MALL_ADMIN_SECRET");
        assertThat(recovery.substring(0, recovery.indexOf("; do"))).as("两端名单与顺序逐字相同").isEqualTo(names);
        assertThat(source).contains("printf '%s' \"${!secret_name}\" > \"run/${secret_name,,}\"", "export \"$secret_name\"");
        assertThat(recovery).contains("load_secret \"$secret_name\" \"run/${secret_name,,}\" || exit 2")
                .doesNotContain("/dev/urandom").doesNotContain("printf -v");
        assertThat(recovered.find()).as("不能有第二份分叉的秘密恢复循环").isFalse();
        assertThat(crashWindow.indexOf("load_secret \"$secret_name\""))
                .as("恢复失败必须在任何故障破坏动作之前退出").isLessThan(crashWindow.indexOf("kill_at_breakpoint()"));
        assertThat(function(crashWindow, "load_secret")).containsSubsequence(
                "if [[ -n \"${!name:-}\" ]]; then", "export \"$name\"", "return 0", "if [[ ! -s \"$file\" ]]; then", "return 1",
                "export \"$name=$(cat \"$file\")\"");
    }

    @Test
    void 必需的环境变量与start_slice相同() {
        List<String> required = matches(startSlice, "^: \"\\$\\{(GAME_[A-Z_]+):\\?");
        assertThat(required).containsExactly("GAME_GATE_TOKEN_SECRET", "GAME_LOGIN_DEV_PASSWORD", "GAME_NODE_LINK_SECRET",
                "GAME_DUBBO_SECRET");
        assertThat(crashWindow).contains("for required in " + String.join(" ", required) + "; do");
    }

    @Test
    void 部署命名空间_start_slice校验后记进run_本脚本读回核对_两份校验逐字相同() {
        String validate = function(startSlice, "validate_namespace");
        assertThat(validate).as("start-slice.sh 里有 validate_namespace()").isNotNull()
                .contains("[[ \"$ns\" =~ ^[a-z][a-z0-9]{0,27}$ ]]").contains("[[ \"$ns\" =~ ^(mysql|sys|public)$ ]]").contains("LC_ALL=C");
        assertThat(function(crashWindow, "validate_namespace")).as("两份校验逐字相同").isEqualTo(validate);

        // start-slice.sh：只在没设时取 game → 校验（不过退出 1）→ 写 run/game-namespace，都在起第一个进程之前
        int export = startSlice.indexOf("\nexport GAME_NAMESPACE=\"${GAME_NAMESPACE-game}\"\n");
        int check = startSlice.indexOf("\nvalidate_namespace \"$GAME_NAMESPACE\" || exit 1\n");
        int refuse = startSlice.indexOf("\nrefuse_if_slice_running || exit 1\n");
        int record = startSlice.indexOf("\nprintf \"%s\" \"$GAME_NAMESPACE\" > run/game-namespace\n");
        int processes = startSlice.indexOf("\nmkdir -p run/logs run/pids\n");
        assertThat(export).as("没设才取 game（不带冒号）").isPositive();
        assertThat(check).as("先校验").isGreaterThan(export);
        assertThat(refuse).as("再看本检出有没有切片在跑（有就拒绝）").isGreaterThan(check);
        assertThat(record).as("然后才记进 run/：有切片在跑时不覆盖它的记录").isGreaterThan(refuse);
        assertThat(startSlice.indexOf("> \"run/pids/")).as("PID 文件也在这之后才写").isGreaterThan(refuse);
        assertThat(processes).as("都在起进程之前").isGreaterThan(record);
        assertThat(startSlice).doesNotContain("${GAME_NAMESPACE:-");

        // 本脚本：读回、核对（不一致或两头都缺退出 2），在读秘密与重启任何进程之前；不取缺省值
        String resolve = function(crashWindow, "resolve_slice_namespace");
        assertThat(resolve).isNotNull().contains("recorded=$(cat run/game-namespace)").contains("${GAME_NAMESPACE+x}")
                .contains("validate_namespace \"$GAME_NAMESPACE\" || return 1").contains("export GAME_NAMESPACE");
        int resolved = crashWindow.indexOf("\nresolve_slice_namespace || exit 2\n");
        assertThat(resolved).isPositive().isLessThan(crashWindow.indexOf("\nload_secret GAME_ADMIN_TOKEN run/game-admin-token || exit 2\n"));
        assertThat(crashWindow).doesNotContain("${GAME_NAMESPACE:-").doesNotContain("${GAME_NAMESPACE-");
    }

    /**
     * PATH 上第一个能用的 bash（绝对路径）；没有为 null。按 PATH 自己找：Windows 上直接用 "bash" 时进程创建会先去 System32 找到 WSL 的 bash.exe，
     * 而不是 PATH 上 Git 自带的那个。
     */
    private static String bash() {
        for (String dir : System.getenv().getOrDefault("PATH", "").split(File.pathSeparator)) {
            for (String name : List.of("bash", "bash.exe")) {
                Path candidate = dir.isBlank() ? null : Path.of(dir, name);
                if (candidate == null || !Files.isRegularFile(candidate)) {
                    continue;
                }
                try {
                    Process p = new ProcessBuilder(candidate.toString(), "-c", "echo ok").redirectErrorStream(true).start();
                    String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
                    if (p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0 && out.equals("ok")) {
                        return candidate.toString();
                    }
                } catch (IOException e) {
                    // 换下一个
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
        return null;
    }

    /** 在 {@code dir} 里用 bash 跑本脚本的两个命名空间函数；{@code recorded} / {@code env} 为 null 表示没有文件 / 没设变量。返回「退出码|输出」。 */
    private static String resolveIn(String bash, Path dir, String recorded, String env) throws Exception {
        Files.createDirectories(dir.resolve("run"));
        Files.deleteIfExists(dir.resolve("run/game-namespace"));
        if (recorded != null) {
            Files.writeString(dir.resolve("run/game-namespace"), recorded, StandardCharsets.UTF_8);
        }
        String script = "set -u\n"
                + "validate_namespace() {\n" + function(crashWindow, "validate_namespace") + "}\n"
                + "resolve_slice_namespace() {\n" + function(crashWindow, "resolve_slice_namespace") + "}\n"
                + (env == null ? "unset GAME_NAMESPACE\n" : "export GAME_NAMESPACE='" + env + "'\n")
                + "resolve_slice_namespace 2>/dev/null || exit 2\nprintf '%s' \"$GAME_NAMESPACE\"\n";
        ProcessBuilder pb = new ProcessBuilder(bash, "-s").directory(dir.toFile()).redirectErrorStream(true);
        pb.environment().remove("GAME_NAMESPACE");
        Process p = pb.start();
        try (var stdin = p.getOutputStream()) {
            stdin.write(script.getBytes(StandardCharsets.UTF_8));
        }
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        return p.exitValue() + "|" + out;
    }

    @Test
    void 部署命名空间_读回核对的实际行为(@TempDir Path dir) throws Exception {
        String bash = bash();
        Assumptions.assumeTrue(bash != null, "PATH 上没有可用的 bash");
        assertThat(resolveIn(bash, dir, "t1", null)).as("没设变量：用切片记下的值").isEqualTo("0|t1");
        assertThat(resolveIn(bash, dir, "t1", "t1")).as("相同：照常").isEqualTo("0|t1");
        assertThat(resolveIn(bash, dir, "t1", "game")).as("不同：拒绝，不以 game 重启 t1 的切片").isEqualTo("2|");
        assertThat(resolveIn(bash, dir, "t1", "")).as("设了空串也算不同").isEqualTo("2|");
        assertThat(resolveIn(bash, dir, null, null)).as("两头都没有：拒绝，不回落 game").isEqualTo("2|");
        assertThat(resolveIn(bash, dir, null, "t2")).as("旧切片没有记录：用变量").isEqualTo("0|t2");
        assertThat(resolveIn(bash, dir, null, "")).as("空串按非法拒绝").isEqualTo("2|");
        assertThat(resolveIn(bash, dir, "Bad", null)).as("记录的值也要校验").isEqualTo("2|");
        assertThat(resolveIn(bash, dir, null, "mysql")).as("保留字").isEqualTo("2|");
        assertThat(resolveIn(bash, dir, null, "a" + "0".repeat(28))).as("29 个字符").isEqualTo("2|");
        assertThat(resolveIn(bash, dir, null, "a" + "0".repeat(27))).as("28 个字符").isEqualTo("0|a" + "0".repeat(27));
    }

    @Test
    void 断点信号_缺省状态文件_robot的命令行与robot这边对得上() throws Exception {
        // 断点 = 状态文件里有整行 stage=armed（arm 看完结局后改成 observed）
        State armed = new State(Variant.BATTLE_AFTER_STORE, Stage.ARMED, "robot_java_bct1_a", 7, 8, 0, 30, 1, 1, 0, "");
        assertThat("\n" + armed.encode()).contains("\nstage=armed\n");
        assertThat("\n" + armed.observed(5, "rescued", 30).encode()).contains("\nstage=observed\n");
        assertThat(crashWindow).contains("*$'\\nstage=armed\\n'*").contains("*$'\\nstage=observed\\n'*");
        // 脚本报告里读的两个键
        assertThat(armed.encode()).contains("\nbattle_id=8\n").contains("\naccount=robot_java_bct1_a\n");
        assertThat(crashWindow).contains("$(state_field battle_id)").contains("$(state_field account)");

        Path defaultState = CrashWindowOptions.parse(List.of("battle-settle"), Map.of()).stateFile();
        assertThat(crashWindow).contains("STATE=\"" + defaultState.toString().replace('\\', '/') + "\"");
        assertThat(crashWindow).contains("-jar \"$ROBOT_JAR\" battle-settle --crash-window \"$VARIANT\" --crash-phase \"$phase\" --crash-state \"$STATE\"");
        // 两次调用都是「先把命令行放进 ROBOT_CMD、再直接执行数组」：arm 放后台，verify 在前台
        assertThat(crashWindow).contains("\nrobot_cmd arm\n\"${ROBOT_CMD[@]}\" > \"$ARM_LOG\" 2>&1 &\nROBOT_PID=$!\n")
                .contains("\nrobot_cmd verify\n\"${ROBOT_CMD[@]}\" > \"$VERIFY_LOG\" 2>&1 || verify_status=$?\n");

        // 脚本认的变体 = robot 认的变体（去掉 none）
        List<String> wires = new ArrayList<>();
        for (Variant v : Variant.values()) {
            if (v != Variant.NONE) {
                wires.add(v.wire());
            }
        }
        assertThat(crashWindow).contains("    " + String.join("|", wires) + ")\n");
    }

    @Test
    void 脚本只对PID文件里的目标进程发kill_9_不按名字杀_不动数据() {
        List<String> kills = matches(crashWindow, "^\\s*(kill -9 [^\\n]*)$");
        assertThat(kills).as("断点处的两处 kill -9，加 --with-scene-manager 的一处，对象都是预先从 run/pids/ 读出的进程号")
                .containsExactly("kill -9 \"$target_pid\" 2>/dev/null || true", "kill -9 \"$target_pid\" 2>/dev/null || true",
                        "kill -9 \"$SCENE_MANAGER_PID\" 2>/dev/null || true");
        assertThat(crashWindow).contains("TARGET_PID=$(cat \"run/pids/$TARGET.pid\")").contains("kill_at_breakpoint \"$ROBOT_PID\" \"$TARGET_PID\"")
                .contains("SCENE_MANAGER_PID=$(cat run/pids/game-scene-manager.pid)");
        assertThat(crashWindow).doesNotContain("pkill").doesNotContain("killall").doesNotContain("//IM").doesNotContain("rm -rf")
                .doesNotContain("FLUSH").doesNotContain("DROP ").doesNotContain("redis-cli").doesNotContain("mysql ");
        // 秘密只进环境，不打印
        assertThat(matches(crashWindow, "^\\s*echo [^\\n]*\\$\\{?GAME_(ADMIN_TOKEN|GM_ADMIN_SECRET|ASSET_OP_SECRET_GUILD|BATTLE_TOKEN_SECRET|DUBBO_SECRET"
                + "|NODE_LINK_SECRET|GATE_TOKEN_SECRET|MYSQL_PASSWORD|LOGIN_DEV_PASSWORD)")).isEmpty();
    }

    @Test
    void 前置检查都在动手之前_dry_run在前置之后_杀进程之前() {
        int preflightExit = crashWindow.indexOf("if (( problems != 0 )); then\n  exit 2\nfi");
        int dryRunExit = crashWindow.indexOf("echo \"--dry-run：前置满足。没有跑 robot，没有杀进程。\"\n  exit 0");
        int firstRobot = crashWindow.indexOf("\nrobot_cmd arm\n");
        int firstKillCall = crashWindow.indexOf("kill_at_breakpoint \"$ROBOT_PID\"");
        int restart = crashWindow.indexOf("\n  restart_scene_node\n");

        assertThat(preflightExit).isPositive();
        assertThat(dryRunExit).isGreaterThan(preflightExit);
        assertThat(firstRobot).isGreaterThan(dryRunExit);
        assertThat(firstKillCall).isGreaterThan(firstRobot);
        assertThat(restart).isGreaterThan(firstKillCall);
        // --with-scene-manager：先杀 scene（断点那一刻）再杀 scene-manager；重启反过来，它就绪之后才起 scene（频道由它的领导者铺）
        int managerKill = crashWindow.indexOf("  kill -9 \"$SCENE_MANAGER_PID\"");
        int managerRestart = crashWindow.indexOf("\n  launch game-scene-manager game-scene-manager\n  wait_port 20882 game-scene-manager\n");
        assertThat(managerKill).isGreaterThan(firstKillCall);
        assertThat(managerRestart).isGreaterThan(managerKill).isLessThan(restart);
        assertThat(startSlice).as("与切片启动时同一个就绪端口").contains("\"game-scene-manager 20882\"");
    }

    @Test
    void with_scene_manager只配scene_after_150_动手之前就拒绝(@TempDir Path dir) throws Exception {
        String bash = bash();
        Assumptions.assumeTrue(bash != null, "PATH 上没有可用的 bash");
        copyScripts(dir);
        Files.writeString(dir.resolve("tools/local/battle-crash-window.sh"), crashWindow, StandardCharsets.UTF_8);
        assertThat(bashIn(bash, dir, "bash tools/local/battle-crash-window.sh battle-after-store --with-scene-manager 2>&1 || echo \"rc=$?\"\n"))
                .contains("--with-scene-manager 只配 scene-after-150").contains("rc=2");
        // 与对的变体一起给：过了这道检查，停在下一道（缺环境变量）
        assertThat(bashIn(bash, dir, "unset GAME_GATE_TOKEN_SECRET\nbash tools/local/battle-crash-window.sh scene-after-150 --with-scene-manager 2>&1 || echo \"rc=$?\"\n"))
                .contains("需要环境变量 GAME_GATE_TOKEN_SECRET").contains("rc=2");
    }

    // ------------------------------------------------------------------ 故障演练 fault-drill.sh

    @Test
    void 演练的判定_喂样例日志与阶段文件() throws Exception {
        String bash = bash();
        Assumptions.assumeTrue(bash != null, "PATH 上没有可用的 bash");
        assertThat(bashIn(bash, root, "bash tools/local/tests/fault-drill-verdicts.sh 2>&1\n")).isEqualTo("0|fault drill verdicts OK");
    }

    @Test
    void 演练认的日志原文_仍在写它的模块的源码里() throws IOException {
        String verdicts = Files.readString(root.resolve("tools/local/lib/fault-drill-verdicts.sh"), StandardCharsets.UTF_8);
        Matcher constant = Pattern.compile("(?m)^([A-Z]+)_LOG_[A-Z_]+='([^']+)'$").matcher(verdicts);
        Map<String, String> sources = AlertRuleMetricsTest.mainSources(root);
        int checked = 0;
        while (constant.find()) {
            String module = "game-" + constant.group(1).toLowerCase(java.util.Locale.ROOT) + "/";
            String text = constant.group(2);
            assertThat(sources.entrySet()).as("%s 写的日志：%s", module, text)
                    .anyMatch(file -> file.getKey().startsWith(module) && file.getValue().contains(text));
            checked++;
        }
        assertThat(checked).isEqualTo(8);
        // 故障点的名字与环境变量、场景节点表里的端口也都来自源码与 start-slice.sh
        String drill = Files.readString(root.resolve("tools/local/fault-drill.sh"), StandardCharsets.UTF_8);
        assertThat(sources.get("game-battle/src/main/java/com/game/battle/BattleFaultPoint.java"))
                .contains("\"crash_before_create_battle_reply\"").contains("GAME_BATTLE_FAULT_POINT");
        assertThat(drill).contains("GAME_BATTLE_FAULT_POINT=crash_before_create_battle_reply revive game-battle\n");
        assertThat(startSlice).as("补起 gate 的命令行与就绪端口").contains("\"game-gate 11000\"");
    }

    @Test
    void 演练只对PID文件里的进程发kill_9_不动数据_不打印秘密() throws IOException {
        String drill = Files.readString(root.resolve("tools/local/fault-drill.sh"), StandardCharsets.UTF_8);
        assertThat(matches(drill, "^\\s*(kill -9 [^\\n]*)$")).containsExactly("kill -9 \"$pid\" 2>/dev/null || true");
        assertThat(function(drill, "kill_service")).contains("pid=$(cat \"run/pids/$name.pid\")").contains("slice_process_alive \"$name\" || die");
        assertThat(drill).doesNotContain("pkill").doesNotContain("killall").doesNotContain("rm -rf").doesNotContain("redis-cli").doesNotContain("mysql ");
        assertThat(matches(drill, "^\\s*(?:say|echo) [^\\n]*(PASSWORD|SECRET|TOKEN)")).isEmpty();
    }

    @Test
    void 节点丢失与停机疏散两项_跑Java机器人的同名子命令_看完了才补起() throws Exception {
        String drill = Files.readString(root.resolve("tools/local/fault-drill.sh"), StandardCharsets.UTF_8);
        assertThat(function(drill, "place_players")).contains("\"$SCENARIO\" --crash-state \"$OUT/placed.json\"")
                .contains("NODE_ID=$(phase_field \"$OUT/placed.json\" node_id)").contains("ensure_unused_boot \"$TARGET\"");
        for (String name : List.of("node-loss", "evacuate-shutdown")) {
            assertThat(RobotOptions.parse(List.of(name), Map.of(RobotOptions.PASSWORD_ENV, "p"), 1L).scenario()).isNotNull();
            assertThat(matches(drill, "^    [a-z|-]*\\b" + name + "\\b[a-z|-]*\\) SCENARIO=\\$1 ;;$")).as("参数里认 %s", name).hasSize(1);
            assertThat(function(drill, name.replace('-', '_'))).contains("place_players").containsSubsequence("judge_java_robot", "revive \"$TARGET\"");
        }
    }

    @Test
    void 启动授权用没用过_看消费目录里的标记(@TempDir Path dir) throws Exception {
        String bash = bash();
        Assumptions.assumeTrue(bash != null, "PATH 上没有可用的 bash");
        String used = "a".repeat(64);
        Files.writeString(dir.resolve("game-scene.env"), "MMORPG_SQL_WRITER_GRANT_SHA256=" + used + "\nMMORPG_SQL_WRITER_CONSUME_DIR=consume\n");
        Files.writeString(dir.resolve("game-match.env"), "MMORPG_SQL_WRITER_GRANT_SHA256=" + "b".repeat(64) + "\nMMORPG_SQL_WRITER_CONSUME_DIR=consume\n");
        Files.writeString(dir.resolve("game-battle.env"), "MMORPG_SQL_RUNTIME_CONFIG_FILE=x\n");
        // 标记文件的写法同 WriterAuthority.consume：第一行是授权原件的 SHA-256，第二行是部署号
        Files.writeString(Files.createDirectories(dir.resolve("consume")).resolve("grant-0011.consumed"), used + "\ndev-game\n");
        String script = "set -euo pipefail\nMMORPG_SQL_BOOT_CATALOG_DIR=.\nboot_grant_used() {\n" + function(crashWindow, "boot_grant_used") + "}\n"
                + "for name in game-scene game-match game-battle game-none; do boot_grant_used $name && echo \"$name used\" || echo \"$name unused\"; done\n";
        assertThat(bashIn(bash, dir, script)).isEqualTo("0|game-scene used\ngame-match unused\ngame-battle unused\ngame-none unused");
    }

    // ------------------------------------------------------------------ 压测对比 stress-report.sh

    @Test
    void 压测对比的算法_喂样例快照() throws Exception {
        String bash = bash();
        Assumptions.assumeTrue(bash != null, "PATH 上没有可用的 bash");
        assertThat(bashIn(bash, root, "bash tools/local/tests/stress-report.sh 2>&1\n")).isEqualTo("0|stress report OK");
    }

    @Test
    void 压测对比引用的指标_名字_类型_标签都对得上注册处() throws IOException {
        String script = Files.readString(root.resolve("tools/local/stress-report.sh"), StandardCharsets.UTF_8);
        Matcher row = Pattern.compile("(?m)^[^|\\n]+\\|(rate|avg|p99|max)(?:/[0-9.e]+)?\\|([a-z_]+)(\\{[^}\\n]*})?$").matcher(script);
        List<AlertRuleMetricsTest.Expression> selectors = new ArrayList<>();
        while (row.find()) {
            String suffix = row.group(1).equals("avg") ? "_sum" : row.group(1).equals("p99") ? "_bucket" : "";
            selectors.add(new AlertRuleMetricsTest.Expression("stress-report.sh", row.group(1),
                    row.group(2) + suffix + (row.group(3) == null ? "" : row.group(3))));
        }
        assertThat(selectors).hasSizeGreaterThan(30);
        assertThat(AlertRuleMetricsTest.problems(AlertRuleMetricsTest.mainSources(root), selectors)).isEmpty();
    }

    @Test
    void 压测抓取的端口_是切片里每个进程的管理端口() throws IOException {
        Map<String, String> expected = new TreeMap<>();
        for (String module : matches(startSlice, "^  \"(game-[a-z-]+)(?: +\\d+)?\"")) {
            YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
            yaml.setResources(new FileSystemResource(root.resolve(module + "/src/main/resources/application.yaml")));
            Map<Object, Object> properties = yaml.getObject();
            String port = String.valueOf(properties.getOrDefault("management.server.port", properties.get("server.port")));
            expected.put(module, port.replaceAll("^\\$\\{[A-Z_]+:(\\d+)}$", "$1"));
        }
        // 同一模块的其余实例：管理端口是命令行参数，在启动脚本的表里排最后
        for (String instance : matches(startSlice, "^(?:  |ZONE2_[A-Z_]+=)\"(game-(?:scene|gate)[a-z0-9-]*(?: +\\d+){2,3})\"")) {
            String[] columns = instance.split(" +");
            expected.put(columns[0], columns[columns.length - 1]);
        }
        Map<String, String> scraped = new TreeMap<>();
        String script = Files.readString(root.resolve("tools/local/stress-report.sh"), StandardCharsets.UTF_8);
        Matcher target = Pattern.compile("(game-[a-z0-9-]+):(\\d+)[ \"\\n]").matcher(script);
        while (target.find()) {
            scraped.put(target.group(1), target.group(2));
        }
        assertThat(scraped).isEqualTo(expected);
    }

    // ------------------------------------------------------------------ 旧的 robot 包（评审 R-1）

    /** 脚本对 robot 帮助文本做的两道判断（照脚本的写法：子串匹配），返回它会报的问题；空 = 放行。 */
    private static List<String> helpProblems(String robotHelp, int scriptRevision) {
        List<String> problems = new ArrayList<>();
        if (!robotHelp.contains("--crash-window")) {
            problems.add("不认 --crash-window");
        } else if (!robotHelp.contains("[crash-window-rev=" + scriptRevision + "]")) {
            problems.add("判定版本不符");
        }
        return problems;
    }

    @Test
    void 旧的robot包_认crash_window但判定过期的_按帮助里的判定版本拒绝() {
        // 脚本里的版本号 = robot 的判定版本（改判定要两边一起动；只改一边这里就失败）
        List<String> revisions = matches(crashWindow, "^ROBOT_CRASH_REVISION=(\\d+)$");
        assertThat(revisions).as("脚本里恰好一处 ROBOT_CRASH_REVISION=N").containsExactly(Integer.toString(BattleCrashChecks.STATE_VERSION));
        int scriptRevision = Integer.parseInt(revisions.get(0));

        // 脚本的两道判断就是下面这两个子串匹配（helpProblems 照它写）；判定版本那一道排在「认不认选项」之后
        String optionCheck = "if [[ \"$robot_help\" != *\"--crash-window\"* ]]; then";
        String revisionCheck = "elif [[ \"$robot_help\" != *\"[crash-window-rev=$ROBOT_CRASH_REVISION]\"* ]]; then";
        assertThat(crashWindow).contains("robot_help=$(java ${GAME_ROBOT_JAVA_OPTS:-} -jar \"$ROBOT_JAR\" --help 2>/dev/null || true)\n  " + optionCheck);
        assertThat(crashWindow.indexOf(revisionCheck)).isGreaterThan(crashWindow.indexOf(optionCheck));

        // robot 这边：帮助里有这个标记，纯 ASCII、带定界符（标准输出编码不定时中文是乱码，标记不能受影响）
        String marker = BattleCrashChecks.revisionMarker();
        String help = RobotOptions.usage();
        assertThat(marker).isEqualTo("[crash-window-rev=" + BattleCrashChecks.STATE_VERSION + "]").matches("\\p{ASCII}+");
        assertThat(BattleCrashScenario.revisionMarker()).isEqualTo(marker);
        assertThat(help).containsOnlyOnce(marker);
        assertThat(helpProblems(help, scriptRevision)).as("本版 robot 的帮助过得了脚本的两道判断").isEmpty();

        // 旧包一：根本不认故障变体（帮助里没有这三个选项）
        assertThat(helpProblems("用法：java -jar game-robot.jar <smoke|movement> [选项]\n  --gateway <值>\n", scriptRevision)).containsExactly("不认 --crash-window");
        // 旧包二（2026-10-06 的实例）：帮助里有 --crash-window，但没有判定版本这一行——原来的检查只看前者，会放行
        String staleHelp = help.lines().filter(line -> !line.contains(marker)).reduce("", (a, b) -> a + b + "\n");
        assertThat(staleHelp).contains("--crash-window").doesNotContain("crash-window-rev");
        assertThat(helpProblems(staleHelp, scriptRevision)).containsExactly("判定版本不符");
        // 判定又改过一版（robot 新、脚本旧，或反过来）：两头都拒绝；2 不会被 21 蒙混
        assertThat(helpProblems(help, scriptRevision + 1)).containsExactly("判定版本不符");
        assertThat(helpProblems(help.replace(marker, "[crash-window-rev=" + scriptRevision + "1]"), scriptRevision)).containsExactly("判定版本不符");
    }

    @Test
    void 旧的robot包_jar比源码旧的_查不了新旧的_都在前置里拒绝() {
        // 改了源码 / pom 没重新打包：jar 比它们旧。find 自己失败（if ! …）按「查不了」拒绝，不当成「不旧」放行
        String staleCheck = "  if ! robot_newer=$(find game-robot/src/main game-robot/pom.xml -type f -newer \"$ROBOT_JAR\" 2>/dev/null); then\n";
        int stale = crashWindow.indexOf(staleCheck);
        int preflightExit = crashWindow.indexOf("if (( problems != 0 )); then\n  exit 2\nfi");
        assertThat(stale).as("jar 新旧检查").isPositive().isLessThan(preflightExit);
        String block = crashWindow.substring(stale, crashWindow.indexOf("  unset robot_newer\n", stale));
        assertThat(block).as("查不了、jar 旧两种情形各置一次 problems").containsSubsequence("find 失败", "problems=1", "elif [[ -n \"$robot_newer\" ]]; then",
                "比源码旧", "problems=1");
        assertThat(matches(block, "^\\s*(problems=1)$")).hasSize(2);
        // 判定版本那一道同样只置 problems、不提前退出：所有问题一次报完，然后在同一处 exit 2
        int revisionCheck = crashWindow.indexOf("elif [[ \"$robot_help\" != *\"[crash-window-rev=$ROBOT_CRASH_REVISION]\"* ]]; then");
        assertThat(revisionCheck).isPositive().isLessThan(stale);
        assertThat(crashWindow.substring(revisionCheck, stale)).contains("problems=1").doesNotContain("exit ");
    }

    // ------------------------------------------------------------------ robot 的进程号（评审 R-3）

    @Test
    void 放到后台跑的都是进程本身_不是包着函数的子shell_ROBOT_PID才杀得到JVM() {
        // 「函数 &」的 $! 是子 shell，java 是它的子进程：kill $! 只杀掉子 shell，JVM 被过继后继续跑、之后还会写状态文件。
        // 服务端先在子 shell 校验独立 boot，再显式 exec 替换成 JVM；不能依赖 bash 对函数尾命令的可变 fork 优化。
        List<String> background = matches(crashWindow, "^\\s*(\\S[^\\n]*\\S)\\s+&$");
        assertThat(background).as("脚本里放后台的命令：launch 起服务端进程、arm 阶段的 robot").containsExactly(
                "(sql_boot_environment \"$instance\" \"$module\" && exec java -jar \"$jar\" \"$@\") > \"run/logs/$instance.log\" 2>&1", "\"${ROBOT_CMD[@]}\" > \"$ARM_LOG\" 2>&1");
        assertThat(function(crashWindow, "run_robot")).as("不再有把 java 包起来的 run_robot()").isNull();
        // ROBOT_CMD 的第一个词是 java：数组直接执行时 $! 就是 JVM
        assertThat(function(crashWindow, "robot_cmd")).contains("\n  ROBOT_CMD=(java ${GAME_ROBOT_JAVA_OPTS:-} -jar \"$ROBOT_JAR\" battle-settle ");
        assertThat(matches(crashWindow, "^\\s*(ROBOT_CMD=\\([^\\n]*)$")).hasSize(1);
    }

    @Test
    void 等断点超时或中途退出时_先结束robot并等它退出_再删掉没人按它杀过进程的断点() {
        String stop = function(crashWindow, "stop_robot");
        assertThat(stop).as("stop_robot：发信号 → 轮询到进程号不在 → wait 收尸；没退出就返回 1")
                .containsSubsequence("ROBOT_PID=\"\"\n", "kill \"$pid\" 2>/dev/null || true\n", "while kill -0 \"$pid\" 2>/dev/null; do\n", "return 1\n",
                        "wait \"$pid\" 2>/dev/null || true\n");
        assertThat(function(crashWindow, "discard_unused_breakpoint")).as("只在没有按断点杀过进程时删")
                .isEqualTo("  if (( KILLED == 0 )); then\n    rm -f \"$STATE\" \"$STATE.tmp\"\n  fi\n");

        // 超时分支：robot 确实退出了才删（没退出的话它之后还会写，删了也白删）
        int timeout = crashWindow.indexOf("  if (( breakpoint == 2 )); then\n");
        assertThat(timeout).isPositive();
        String timeoutBranch = crashWindow.substring(timeout, crashWindow.indexOf("\n  else\n", timeout));
        assertThat(timeoutBranch).containsSubsequence("没有杀任何进程", "    if stop_robot; then\n      discard_unused_breakpoint\n    fi");
        // 中途退出（被打断、confirm_dead 失败经 set -e 退出……）：on_exit 同样先停 robot
        assertThat(function(crashWindow, "on_exit")).startsWith("  if [[ -n \"$ROBOT_PID\" ]]; then\n")
                .contains("    if stop_robot; then\n      discard_unused_breakpoint\n    fi\n");
        assertThat(matches(crashWindow, "^[^#\\n]*(kill \"\\$ROBOT_PID\")")).as("注释之外没有别处直接对 robot 的进程号发信号（都经 stop_robot）").isEmpty();

        // KILLED 在 kill -9 之前置位：两处 kill -9 的上一行都是 KILLED=1（脚本恰好在两者之间被打断时，on_exit 不会把真断点删掉）
        String killer = function(crashWindow, "kill_at_breakpoint");
        assertThat(matches(killer, "^\\s*KILLED=1\\n\\s*(kill -9 \"\\$target_pid\" 2>/dev/null \\|\\| true)$")).hasSize(2);
        assertThat(matches(killer, "^\\s*(kill -9 [^\\n]*)$")).hasSize(2);
    }

    // ------------------------------------------------------------------ 双 scene 切片的指标地址（评审 R-2 的脚本一侧）

    @Test
    void 不止一个scene节点在跑时_它们的管理端口都传给robot_排在调用者的参数之前() throws Exception {
        String bash = bash();
        Assumptions.assumeTrue(bash != null, "PATH 上没有可用的 bash");
        // 原样跑脚本里收集端口的那一段：哪些节点在跑由假的 slice_process_alive 说了算
        int from = crashWindow.indexOf("SCENE_METRICS_URLS=\"\"\n");
        String collect = crashWindow.substring(from, crashWindow.indexOf("\ndone\n", from) + "\ndone\n".length());
        String table = "SCENE_NODES=(\n" + block(crashWindow, "SCENE_NODES") + ")\n";
        String script = "set -euo pipefail\nproblems=0\nSCENE_INSTANCE=game-scene\n" + table
                + "slice_process_alive() { [[ \" $ALIVE \" == *\" $1 \"* ]]; }\n" + collect + "echo \"$SCENE_METRICS_URLS $problems\"\n";
        String all = "http://127.0.0.1:18104,http://127.0.0.1:18114,http://127.0.0.1:18124";
        assertThat(bashIn(bash, Path.of("."), "VARIANT=battle-after-store\nALIVE='game-scene game-scene-2 game-scene-3'\n" + script)).isEqualTo("0|" + all + " 0");
        assertThat(bashIn(bash, Path.of("."), "VARIANT=battle-after-store\nALIVE=game-scene\n" + script)).isEqualTo("0|http://127.0.0.1:18104 0");
        assertThat(BattleSettleChecks.metricsUrls(all)).as("robot 把它拆成三个地址，按节点之和判定").hasSize(3);
        // scene-after-150 要单节点：第二个或第三个在跑都拒绝
        assertThat(bashIn(bash, Path.of("."), "VARIANT=scene-after-150\nALIVE='game-scene game-scene-3'\n" + script)).startsWith("0|[game-scene-3] 在运行").endsWith(" 1");
        assertThat(bashIn(bash, Path.of("."), "VARIANT=scene-after-150\nALIVE=game-scene\n" + script)).isEqualTo("0|http://127.0.0.1:18104 0");

        // 只在不止一个节点活着、调用者又没有用环境变量指定时才给
        assertThat(crashWindow).contains("SCENE_METRICS_ARGS=()\n"
                + "if [[ -z \"${GAME_ROBOT_SCENE_METRICS_URL:-}\" && \"$SCENE_METRICS_URLS\" == *,* ]]; then\n"
                + "  SCENE_METRICS_ARGS=(--scene-metrics-url \"$SCENE_METRICS_URLS\")\n"
                + "fi\n");
        assertThat(RobotOptions.usage()).as("选项名与环境变量名和 robot 的一致").contains("--scene-metrics-url <值>").contains("GAME_ROBOT_SCENE_METRICS_URL");
        // 排在「--」之后的参数之前：robot 对同一个选项取最后一次（RobotOptionsTest 钉住），调用者显式给的仍然算数
        String cmd = function(crashWindow, "robot_cmd");
        assertThat(cmd).contains("${SCENE_METRICS_ARGS[@]+\"${SCENE_METRICS_ARGS[@]}\"} ${ROBOT_ARGS[@]+\"${ROBOT_ARGS[@]}\"})\n");
        assertThat(cmd.indexOf("SCENE_METRICS_ARGS")).isLessThan(cmd.indexOf("ROBOT_ARGS"));
        // 赋值在前置检查通过之后、第一次跑 robot 之前
        int assigned = crashWindow.indexOf("\nSCENE_METRICS_ARGS=()\n");
        assertThat(assigned).isGreaterThan(crashWindow.indexOf("if (( problems != 0 )); then\n  exit 2\nfi")).isLessThan(crashWindow.indexOf("\nrobot_cmd arm\n"));
    }

    // ------------------------------------------------------------------ 双 zone 切片（批次 6.5，GAME_ZONES=2）

    /** {@code 名字=( … )} 数组块的内容（到下一行顶格的右括号）；没有为 null。 */
    private static String block(String script, String name) {
        Matcher m = Pattern.compile("(?ms)^" + Pattern.quote(name) + "=\\(\\n(.*?)^\\)\\n").matcher(script);
        return m.find() ? m.group(1) : null;
    }

    @Test
    void 区2的实例表_端口与别的实例都不相同_不并进区1的节点表与启动清单() throws IOException {
        assertThat(startSlice).contains("\nZONE2_ID=2\nZONE2_SCENE_NODE=\"game-scene-z2 21010 21110 18115\"\nZONE2_GATE=\"game-gate-z2 11010 18123\"\n");

        // 区 1 的节点表只有区 1 的三个节点（故障变体脚本把它当作区 1 的全部节点）；含全量 20 服务的启动清单，没有区 2 的实例
        String nodes = block(startSlice, "SCENE_NODES");
        String services = block(startSlice, "SERVICES");
        assertThat(nodes).isNotNull().doesNotContain("z2");
        assertThat(matches(nodes, "\"(game-scene\\S*)")).containsExactly("game-scene", "game-scene-2", "game-scene-3");
        assertThat(startSlice).as("能起几个由表定").contains("if [[ ! \"$GAME_SCENE_NODES\" =~ ^[123]$ ]]; then\n");
        assertThat(matches(nodes, "\\b(\\d{5})\\b")).as("九个端口互不相同").hasSize(9).doesNotHaveDuplicates();
        assertThat(services).isNotNull();
        assertThat(matches(services, "^\\s*\"(game-[a-z0-9-]+)")).hasSize(20).containsExactly(
                "game-scene-manager", "game-content-guard", "game-login", "game-friend", "game-chat",
                "game-mail", "game-rank", "game-match", "game-team", "game-guild",
                "game-mall", "game-payment", "game-trade", "game-data", "game-gm-admin", "game-inbox",
                "game-scene", "game-gate", "game-gateway", "game-battle")
                .doesNotContain("game-scene-z2", "game-gate-z2");
        assertThat(services).contains("\"game-inbox 20918\"");
        // Inbox 复用通用服务路径：等它的端口就绪后，循环才能开始任何 scene 实例。
        assertThat(startSlice).contains("  launch \"$name\" \"$name\"\n  for port in $ports; do\n    wait_port \"$port\" \"$name\"\n  done\n");

        // 同机多实例：区 2 新占的五个端口互不相同，也不与别的实例相撞。别的实例的端口有两个来源：
        // ① 脚本里写着的（区 1 的节点表、清单里的就绪端口、battle / match 的端口）；
        // ② 只写在各模块 application*.yaml 里、脚本没提的缺省端口（各服务的管理端口 181xx、Dubbo 端口 208xx……）。
        // ② 才是容易撞上的那一种：管理端口是顺着编号分配的，下一个新模块顺手取的号可能正好是区 2 实例占着的；
        // 那样的冲突只在 GAME_ZONES=2 时才暴露，单 zone 切片与全量构建都是绿的
        Set<String> taken = new LinkedHashSet<>(matches(nodes, "\\b(\\d{5})\\b"));
        taken.addAll(matches(services, "^\\s*\"game-[a-z-]+ (\\d+)\""));
        taken.addAll(matches(startSlice, "^(?:BATTLE|MATCH)_[A-Z]+_PORT=(\\d+)$"));
        assertThat(taken).contains("21000", "21101", "18114", "11000", "18081", "18106", "21200", "18113");
        Map<String, List<String>> byFile = modulePorts();
        // 扫描真的扫到了东西（路径或写法变了不能悄悄变成「什么都不比」）：每个起进程的模块都有一份，脚本没提的那些端口都在
        assertThat(byFile.keySet().stream().map(file -> file.substring(0, file.indexOf('/'))).distinct())
                .as("有 application.yaml 的模块").contains("game-login", "game-scene-manager", "game-gate", "game-scene", "game-gateway", "game-data", "game-friend",
                        "game-chat", "game-team", "game-guild", "game-trade", "game-mail", "game-rank", "game-inbox", "game-battle", "game-match");
        Set<String> configured = new LinkedHashSet<>();
        byFile.values().forEach(configured::addAll);
        // 几个锚点：脚本没提、只在 yaml 里的管理端口（字面量），以及 ${环境变量:缺省} 与带前缀的键两种写法
        assertThat(configured).as("各模块 application*.yaml 里的缺省端口").contains("18101", "18103", "18105", "18107", "18111", "18116", "18117", "20881", "12000", "21100")
                .doesNotContain("0");

        // 区 2 的五个端口取自脚本里的实例表（不在这里另抄一份）：scene 的链路 / 资产通道 / 管理，gate 的客户端 / 管理
        Matcher scene = Pattern.compile("(?m)^ZONE2_SCENE_NODE=\"game-scene-z2 (\\d+) (\\d+) (\\d+)\"$").matcher(startSlice);
        Matcher gate = Pattern.compile("(?m)^ZONE2_GATE=\"game-gate-z2 (\\d+) (\\d+)\"$").matcher(startSlice);
        assertThat(scene.find() && gate.find()).as("ZONE2_SCENE_NODE / ZONE2_GATE 两行的写法").isTrue();
        List<String> zone2 = List.of(scene.group(1), scene.group(2), scene.group(3), gate.group(1), gate.group(2));
        assertThat(zone2).doesNotHaveDuplicates().doesNotContainAnyElementsOf(taken);
        for (Map.Entry<String, List<String>> entry : byFile.entrySet()) {
            assertThat(entry.getValue()).as("%s 里的缺省端口不与区 2 的实例（%s）相撞；撞了就给新端口另取一个号，或改 start-slice.sh 的 ZONE2_* 实例表",
                    entry.getKey(), zone2).doesNotContainAnyElementsOf(zone2);
        }
        // 区服目录的两个 HTTP 口就是清单里等 gateway / data 就绪的那两个端口
        assertThat(startSlice).contains("\nGATEWAY_HTTP_PORT=18081\nDATA_MGMT_PORT=18106\n");
        assertThat(services).contains("\"game-gateway 18081\"").contains("\"game-data 18106\"");
    }

    /**
     * yaml 文本里配置的端口：键是 {@code port} 或以 {@code -port} 结尾（{@code client-port}、{@code link-port}、{@code asset-rpc-port}……）的行，
     * 值是字面量或 {@code ${环境变量:缺省}} 的缺省值；0（「不配 = 跟随另一个端口」）与注释行不算。
     */
    static List<String> yamlPorts(String yaml) {
        List<String> ports = new ArrayList<>();
        Matcher m = Pattern.compile("(?m)^\\s*(?:[a-z][a-z-]*-)?port:\\s*(?:\\$\\{[A-Z_]+:)?(\\d+)}?\\s*(?:#.*)?$").matcher(yaml);
        while (m.find()) {
            if (!m.group(1).equals("0")) {
                ports.add(m.group(1));
            }
        }
        return ports;
    }

    /** 仓库里每个模块的 {@code src/main/resources/application*.yaml} → 其中配置的端口（键是「模块/文件名」）；没有端口的文件不列。 */
    private static Map<String, List<String>> modulePorts() throws IOException {
        Path root = Files.isDirectory(Path.of("../tools/local")) ? Path.of("..") : Path.of(".");
        Map<String, List<String>> ports = new TreeMap<>();
        try (DirectoryStream<Path> modules = Files.newDirectoryStream(root, Files::isDirectory)) {
            for (Path module : modules) {
                Path resources = module.resolve("src/main/resources");
                if (!Files.isDirectory(resources)) {
                    continue;
                }
                try (DirectoryStream<Path> files = Files.newDirectoryStream(resources, "application*.{yaml,yml}")) {
                    for (Path file : files) {
                        List<String> found = yamlPorts(Files.readString(file, StandardCharsets.UTF_8));
                        if (!found.isEmpty()) {
                            ports.put(module.getFileName() + "/" + file.getFileName(), found);
                        }
                    }
                }
            }
        }
        return ports;
    }

    @Test
    void 读yaml端口的办法本身_字面量与环境变量的缺省值都认_0与注释行不算() {
        String yaml = """
                # 端口可用 SERVER_PORT 覆盖（同机多实例必须各不相同）
                server:
                  port: ${SERVER_PORT:18115}
                management:
                  server:
                    port: 18105
                game:
                  gate:
                    client-port: 11000
                    advertise-port: ${GAME_GATE_ADVERTISE_PORT:0}
                  scene:
                    link-port: 21000   # 行尾注释
                    asset-rpc-port: ${GAME_SCENE_ASSET_RPC_PORT:21100}
                    # link-port: 29999
                    report: 12345
                    mode: report_only
                """;
        assertThat(yamlPorts(yaml)).containsExactly("18115", "18105", "11000", "21000", "21100");
        // 新模块顺着编号取了区 2 的 scene 管理端口：这正是用例要拦的那种冲突
        assertThat(yamlPorts("server:\n  port: 18115\n")).containsExactly("18115");
    }

    @Test
    void 区2的scene与gate_命令行只比区1多zone与端口_就绪判断相同() {
        // scene：与区 1 的那几行逐字相同，只多一个 --game.zone-id（少一层 for 循环，缩进少两格）
        assertThat(function(startSlice, "start_zone2_scene")).isEqualTo("  local instance link rpc mgmt\n"
                + "  read -r instance link rpc mgmt <<<\"$ZONE2_SCENE_NODE\"\n"
                + "  launch \"$instance\" game-scene --game.zone-id=\"$ZONE2_ID\" --server.port=\"$mgmt\" --game.scene.link-port=\"$link\" \\\n"
                + "      --game.scene.asset-rpc-port=\"$rpc\" --game.scene.scene-manager-url=\"$GAME_SCENE_MANAGER_URL\"\n"
                + "  wait_port \"$link\" \"$instance\"\n"
                + "  wait_port \"$rpc\" \"$instance\"\n"
                + "  wait_world_channels \"$instance\" \"$mgmt\"\n"
                + "  echo \"  $instance 就绪（区 $ZONE2_ID：链路 $link、资产通道 $rpc、管理端口 $mgmt）\"\n");
        // gate：只换 zone 与两个端口，Dubbo 后端地址不给（用缺省 = 与区 1 的 gate 指向同一组服务，同一个 game-match）
        String gate = function(startSlice, "start_zone2_gate");
        assertThat(gate).isEqualTo("  local instance client mgmt\n"
                + "  read -r instance client mgmt <<<\"$ZONE2_GATE\"\n"
                + "  launch \"$instance\" game-gate --game.zone-id=\"$ZONE2_ID\" --game.gate.client-port=\"$client\" --server.port=\"$mgmt\"\n"
                + "  wait_port \"$client\" \"$instance\"\n"
                + "  echo \"  $instance 就绪（区 $ZONE2_ID：客户端 $client、管理端口 $mgmt）\"\n");
        assertThat(gate).doesNotContain("game.dubbo");
    }

    @Test
    void GAME_ZONES缺省1_只认1和2_区2的实例只在等于2时起_紧跟区1的同类() {
        String validate = "\nGAME_ZONES=\"${GAME_ZONES:-1}\"\nif [[ \"$GAME_ZONES\" != \"1\" && \"$GAME_ZONES\" != \"2\" ]]; then\n"
                + "  echo \"GAME_ZONES 只能是 1 或 2：$GAME_ZONES\" >&2\n  exit 1\nfi\n";
        int loop = startSlice.indexOf("for entry in \"${SERVICES[@]}\"; do");
        assertThat(startSlice.indexOf(validate)).as("取值检查在起任何进程之前").isPositive().isLessThan(loop);
        // 不导出：它只决定脚本起哪些进程，不是进程的配置（导出的话故障变体脚本就得带同一行）
        assertThat(matches(startSlice, "^(export GAME_ZONES)")).isEmpty();

        // 区 1 的场景节点（GAME_SCENE_NODES 个）之后起区 2 的；game-gate 就绪之后起区 2 的 gate——全部 Dubbo 后端此时都已起来
        assertThat(startSlice).contains("    start_scene_nodes\n    if [[ \"$GAME_ZONES\" == \"2\" ]]; then\n      start_zone2_scene\n    fi\n    continue\n");
        assertThat(startSlice).contains("  echo \"  $name 就绪（端口 $ports）\"\n  if [[ \"$name\" == \"game-gate\" && \"$GAME_ZONES\" == \"2\" ]]; then\n"
                + "    start_zone2_gate\n  fi\ndone\n");
        assertThat(matches(startSlice, "^\\s*(start_zone2_(?:scene|gate))$")).as("各只调一次").containsExactly("start_zone2_scene", "start_zone2_gate");
        // game-gateway 的命令行两种形态下都不带区服播种参数（中文名经命令行会被代码页弄坏；区 2 由运维接口建）
        assertThat(matches(startSlice, "^[^#\\n]*(seed-zones)")).isEmpty();
        assertThat(matches(startSlice, "^(\\s*launch \"\\$name\" \"\\$name\")$")).hasSize(1);
    }

    @Test
    void 区2在区服目录里的状态跟随GAME_ZONES_经运维接口改_等区服列表反映了才报全部就绪() {
        String sync = function(startSlice, "sync_zone2_status");
        assertThat(sync).as("start-slice.sh 里有 sync_zone2_status()").isNotNull();
        // =2：open，404 则建区；=1：maintenance，404 则什么都不做；其余非 200 一律失败；再等区服列表（=2 时还要带负载档：探测看到了区 2 的 gate）
        assertThat(sync).containsSubsequence(
                "if [[ \"$GAME_ZONES\" == \"2\" ]]; then\n",
                "want=OPEN\n",
                "action=\"/admin/zones/$ZONE2_ID/open\"\n",
                "if [[ \"$code\" == \"404\" ]]; then\n",
                "action=\"/admin/zones\"\n",
                "code=$(zone_admin_post \"$action\" \"$ZONE2_CREATE_BODY\")\n",
                "else\n",
                "want=MAINTENANCE\n",
                "action=\"/admin/zones/$ZONE2_ID/maintenance\"\n",
                "code=$(zone_admin_post \"$action\" \"$ZONE2_MAINTENANCE_BODY\")\n",
                "if [[ \"$code\" == \"404\" ]]; then\n      return 0\n",
                "if [[ \"$code\" != \"200\" ]]; then\n",
                "return 1\n",
                "until entry=$(zone_list_entry \"$ZONE2_ID\") && [[ \"$entry\" == *\"\\\"status\\\":\\\"$want\\\"\"* ]] \\\n",
                "&& [[ \"$want\" != \"OPEN\" || \"$entry\" == *'\"load_level\":'* ]]; do\n",
                "if (( SECONDS > deadline )); then\n",
                "return 1\n");
        // 建区的请求体与 robot zones 场景经同一个接口发的是同一种形状（zone_id / name / manual_status / sort_order）
        assertThat(startSlice).contains("\nZONE2_CREATE_BODY=\"{\\\"zone_id\\\":$ZONE2_ID,\\\"name\\\":\\\"二区\\\",\\\"manual_status\\\":0,\\\"sort_order\\\":2}\"\n");
        assertThat(matches(startSlice, "^(ZONE2_MAINTENANCE_BODY='\\{\"maintenance_msg\":\"[^\"']+\"}')$")).hasSize(1);

        // 主循环之后、「全部就绪」之前调一次；失败（返回 1）时 set -e 让脚本以非 0 退出，不会报全部就绪
        int call = startSlice.indexOf("\ndone\n\nsync_zone2_status\n\necho \"全部就绪（");
        assertThat(call).isGreaterThan(startSlice.indexOf("for entry in \"${SERVICES[@]}\"; do"));
        assertThat(startSlice).contains("\nset -euo pipefail\n");
        assertThat(startSlice).endsWith("echo \"全部就绪（场景节点 $GAME_SCENE_NODES 个、区 $GAME_ZONES 个）。停止：tools/local/stop-slice.sh\"\n");

        // 运维调用：令牌与操作人两个头同 robot 的 AdminClient；令牌走标准输入上的 curl 配置，不上命令行、不打印
        String post = function(startSlice, "zone_admin_post");
        assertThat(post).contains("curl -sS -o /dev/null -w '%{http_code}' -K - 2>/dev/null <<EOF || true\n")
                .contains("url = \"http://127.0.0.1:$DATA_MGMT_PORT$path\"\n")
                .contains("header = \"X-Game-Admin-Token: $token\"\n")
                .contains("header = \"X-Game-Operator: start-slice\"\n")
                .contains("header = \"Content-Type: application/json\"\n")
                .contains("data-binary = \"$body\"\n")
                .doesNotContain(" -H ");
        assertThat(matches(startSlice, "^\\s*echo [^\\n]*\\$\\{?GAME_(ADMIN_TOKEN|GM_ADMIN_SECRET|ASSET_OP_SECRET_GUILD|BATTLE_TOKEN_SECRET|DUBBO_SECRET"
                + "|NODE_LINK_SECRET|GATE_TOKEN_SECRET|MYSQL_PASSWORD|LOGIN_DEV_PASSWORD)")).isEmpty();
        // 区服列表按区号取那一项：GET /api/server-list，zone_id 后面必须是逗号或右括号（2 不会被 20 蒙混）
        assertThat(function(startSlice, "zone_list_entry")).contains("\"http://127.0.0.1:$GATEWAY_HTTP_PORT/api/server-list\"")
                .contains("grep -E \"\\\"zone_id\\\":$1[,}]\"");
    }

    @Test
    void 停止脚本_区2的实例紧挨着区1的同类先停_Inbox在全部scene之后停止() {
        // game-gate 的 LocalSliceOrderTest 逐项钉着清单：battle 先向仍在线的 match 补交终局，其余按启动逆序；区 2 在循环体带上
        // scene-z2 与第三个节点在 game-scene-2 分支先停，区 1 的另外两个 scene 随后停，Inbox 最后停且早于 game-data。
        assertThat(stopSlice).contains("\nfor name in game-battle game-match game-gateway game-gate game-scene-2 game-scene game-inbox game-gm-admin game-data game-trade game-payment game-mall game-guild game-team game-rank game-mail game-chat "
                + "game-friend game-login game-content-guard game-scene-manager; do\n"
                + "  case \"$name\" in\n"
                + "    game-gate) stop_one game-gate-z2 ;;\n"
                + "    game-scene-2) stop_one game-scene-z2; stop_one game-scene-3 ;;\n"
                + "  esac\n"
                + "  stop_one \"$name\"\n"
                + "done\n");
        // 实例名与 start-slice.sh 的区 2 实例表一致（PID 文件名 = 实例名）
        assertThat(startSlice).contains("ZONE2_SCENE_NODE=\"game-scene-z2 ").contains("ZONE2_GATE=\"game-gate-z2 ");
        // 没有 PID 文件的实例跳过（单 zone 切片上区 2 的两个就是这样）；只对 PID 文件里的进程发信号
        String stopOne = function(stopSlice, "stop_one");
        assertThat(stopOne).isNotNull().containsSubsequence("pidfile=\"run/pids/$name.pid\"\n", "[[ -f \"$pidfile\" ]] || return 0\n", "pid=$(cat \"$pidfile\")\n",
                "kill \"$pid\" 2>/dev/null\n", "kill -9 \"$pid\" 2>/dev/null; }\n", "rm -f \"$pidfile\"\n");
        assertThat(stopSlice).doesNotContain("pkill").doesNotContain("killall").doesNotContain("rm -rf");
    }

    /** 在 {@code dir} 里用 bash 跑一段脚本（标准输出与标准错误合并），返回「退出码|输出」。 */
    private static String bashIn(String bash, Path dir, String script) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(bash, "-s").directory(dir.toFile()).redirectErrorStream(true);
        pb.environment().remove("GAME_NAMESPACE");
        Process p = pb.start();
        try (var stdin = p.getOutputStream()) {
            stdin.write(script.getBytes(StandardCharsets.UTF_8));
        }
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return p.exitValue() + "|" + out;
    }

    /**
     * 跑 start-slice.sh 的 {@code refuse_if_slice_running}；{@code live} 为真时先起一个（假的）game-scene 模块 jar 写进 run/pids/game-scene.pid，
     * 结束时结束它。
     */
    private static String refuseIn(String bash, Path dir, String recorded, boolean live, boolean dead) throws Exception {
        Path pids = dir.resolve("run/pids");
        Files.createDirectories(pids);
        try (DirectoryStream<Path> files = Files.newDirectoryStream(pids)) {
            for (Path f : files) {
                Files.delete(f);
            }
        }
        Files.deleteIfExists(dir.resolve("run/game-namespace"));
        if (recorded != null) {
            Files.writeString(dir.resolve("run/game-namespace"), recorded, StandardCharsets.UTF_8);
        }
        if (dead) {
            // 停掉的切片留下的 PID 文件（进程早已退出）不算在跑
            Files.writeString(pids.resolve("game-login.pid"), "999999", StandardCharsets.UTF_8);
        }
        fakeModuleJar(dir, "game-scene");
        String script = "set -euo pipefail\nGAME_NAMESPACE=game\n"
                + "slice_process_alive() {\n" + function(startSlice, "slice_process_alive") + "}\n"
                + "refuse_if_slice_running() {\n" + function(startSlice, "refuse_if_slice_running") + "}\n"
                // 后台进程不占着本 shell 的输出管道（否则读输出要等它退出）
                + (live ? "'" + java() + "' -jar game-scene/target/game-scene-1.0.jar > /dev/null 2>&1 &\nLIVE=$!\necho $LIVE > run/pids/game-scene.pid\n" : "")
                + "code=0\nrefuse_if_slice_running || code=$?\n"
                // 等它真的退出：Windows 上进程还开着 jar 时临时目录删不掉
                + (live ? "kill $LIVE\nwait $LIVE 2>/dev/null || true\n" : "")
                + "exit $code\n";
        return bashIn(bash, dir, script);
    }

    @Test
    void 已有切片在跑时start_slice拒绝启动_不改记录与PID文件_停掉的PID文件不算(@TempDir Path dir) throws Exception {
        String bash = bash();
        Assumptions.assumeTrue(bash != null, "PATH 上没有可用的 bash");
        assertThat(function(startSlice, "refuse_if_slice_running")).as("start-slice.sh 里有 refuse_if_slice_running()").isNotNull();

        assertThat(refuseIn(bash, dir, null, false, false)).as("没有 PID 文件：照常").isEqualTo("0|");
        assertThat(refuseIn(bash, dir, "t1", false, true)).as("只有停掉的切片留下的 PID 文件：照常").isEqualTo("0|");

        // 评审指出的场景：t1 的切片在跑，新开的 shell 里没设 GAME_NAMESPACE（取 game）误执行 start-slice.sh
        String refused = refuseIn(bash, dir, "t1", true, true);
        assertThat(refused).as("有活进程：拒绝，点名两个命名空间与在跑的实例").startsWith("1|").contains("\"t1\"").contains("\"game\"")
                .contains("game-scene").doesNotContain("game-login").contains("stop-slice.sh");
        assertThat(Files.readString(dir.resolve("run/game-namespace"), StandardCharsets.UTF_8)).as("记录没被改").isEqualTo("t1");

        assertThat(refuseIn(bash, dir, null, true, false)).as("在跑的切片没有记录（旧脚本起的）：同样拒绝").startsWith("1|").contains("（没有记录）");
    }

    @Test
    void stop_slice全部停完后删掉命名空间记录_还有PID文件就留着(@TempDir Path dir) throws Exception {
        String bash = bash();
        Assumptions.assumeTrue(bash != null, "PATH 上没有可用的 bash");
        // 记录的删除在停进程的循环之后
        assertThat(stopSlice.indexOf("rm -f run/game-namespace")).isGreaterThan(stopSlice.indexOf("  stop_one \"$name\"\ndone\n"));

        // 原样跑 stop-slice.sh：它 cd 到脚本所在目录的上两级，所以放进 <dir>/tools/local/ 下，run/ 就是 <dir>/run
        copyScripts(dir);
        Path pids = Files.createDirectories(dir.resolve("run/pids"));

        Files.writeString(dir.resolve("run/game-namespace"), "t1", StandardCharsets.UTF_8);
        Files.writeString(pids.resolve("game-chat.pid"), "999999", StandardCharsets.UTF_8);
        assertThat(bashIn(bash, dir, "bash tools/local/stop-slice.sh\n")).startsWith("0|").contains("已停止 game-chat");
        assertThat(dir.resolve("run/game-namespace")).as("全部停完：删掉记录").doesNotExist();
        assertThat(pids.resolve("game-chat.pid")).doesNotExist();

        Files.writeString(dir.resolve("run/game-namespace"), "t1", StandardCharsets.UTF_8);
        Files.writeString(pids.resolve("game-other.pid"), "999999", StandardCharsets.UTF_8);
        assertThat(bashIn(bash, dir, "bash tools/local/stop-slice.sh\n")).startsWith("0|");
        assertThat(dir.resolve("run/game-namespace")).as("还有不在名单上的 PID 文件：记录留着").exists();
    }

    // ------------------------------------------------------------------ 认 PID 之前核对进程身份、起进程前归档上一轮日志（2026-12-11）

    /** 假的模块 jar 的主类：睡到被结束为止。 */
    static final class SleepMain {
        public static void main(String[] args) throws InterruptedException {
            Thread.sleep(60_000);
        }
    }

    /** 跑本测试的那个 JDK 的 java（正斜杠，Git Bash 里直接当命令用）。 */
    private static String java() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString().replace('\\', '/');
    }

    /** {@code <dir>/<module>/target/<module>-1.0.jar}：命令行与 launch 起的服务进程同形的假模块。 */
    private static Path fakeModuleJar(Path dir, String module) throws IOException {
        Path jar = dir.resolve(module + "/target/" + module + "-1.0.jar");
        Files.createDirectories(jar.getParent());
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, SleepMain.class.getName());
        String entry = SleepMain.class.getName().replace('.', '/') + ".class";
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), manifest);
             InputStream in = SleepMain.class.getClassLoader().getResourceAsStream(entry)) {
            out.putNextEntry(new JarEntry(entry));
            in.transferTo(out);
        }
        return jar;
    }

    /** 把两份脚本放进 {@code <dir>/tools/local/}：它们 cd 到自己所在目录的上两级，run/ 就是 {@code <dir>/run}。 */
    private static void copyScripts(Path dir) throws IOException {
        Path local = Files.createDirectories(dir.resolve("tools/local"));
        Files.writeString(local.resolve("start-slice.sh"), startSlice, StandardCharsets.UTF_8);
        Files.writeString(local.resolve("stop-slice.sh"), stopSlice, StandardCharsets.UTF_8);
    }

    /** 现编 tools/LocalSlice.java（它不属于任何模块），取它的一个私有静态方法。 */
    private static Method localSlice(Path out, String name, Class<?>... parameters) throws Exception {
        Path source = Files.isDirectory(Path.of("../tools/local")) ? Path.of("../tools/LocalSlice.java") : Path.of("tools/LocalSlice.java");
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null, "-encoding", "UTF-8", "-d", out.toString(), source.toString())).isZero();
        Method method = new URLClassLoader(new URL[] {out.toUri().toURL()}).loadClass("LocalSlice").getDeclaredMethod(name, parameters);
        method.setAccessible(true);
        return method;
    }

    @Test
    void 认PID之前先核对进程身份_号已经是别的进程的_不算在跑也不杀(@TempDir Path dir) throws Exception {
        String bash = bash();
        Assumptions.assumeTrue(bash != null, "PATH 上没有可用的 bash");
        copyScripts(dir);
        fakeModuleJar(dir, "game-scene");
        // game-scene-2 / -3 是真的模块 jar；game-login 的号现在是别的程序；game-chat 的号是另一个模块的 jar；game-friend 早已退出
        String out = bashIn(bash, dir, "mkdir -p run/pids other/run/pids\n"
                + "'" + java() + "' -jar game-scene/target/game-scene-1.0.jar --server.port=1 > /dev/null 2>&1 &\nOURS=$!\n"
                + "sleep 60 > /dev/null 2>&1 &\nFOREIGN=$!\nsleep 1\n"
                + "echo $OURS > run/pids/game-scene-2.pid\necho $OURS > run/pids/game-scene-3.pid\necho $FOREIGN > run/pids/game-login.pid\n"
                + "echo $OURS > run/pids/game-chat.pid\necho 999999 > run/pids/game-friend.pid\n"
                + "cp run/pids/game-scene-2.pid other/run/pids/\n"
                + "GAME_SQL_BOOT_LIBRARY_ONLY=1 source tools/local/start-slice.sh\nset +e\n"
                + "for name in game-scene-2 game-scene-3 game-login game-chat game-friend; do slice_process_alive $name && echo \"$name yes\" || echo \"$name no\"; done\n"
                + "(cd other && slice_process_alive game-scene-2 && echo 'other yes' || echo 'other no')\n"
                + "rm run/pids/game-chat.pid\nbash tools/local/stop-slice.sh\n"
                + "kill -0 $OURS 2>/dev/null && echo 'ours running' || echo 'ours stopped'\n"
                + "kill -0 $FOREIGN 2>/dev/null && echo 'foreign running' || echo 'foreign killed'\n"
                + "kill $FOREIGN\n");
        assertThat(out.lines().filter(line -> line.matches("(\\d\\|)?[a-z0-9-]+ [a-z]+"))).as(out).containsExactly("0|game-scene-2 yes", "game-scene-3 yes", "game-login no",
                "game-chat no", "game-friend no", "other no", "ours stopped", "foreign running");
        assertThat(out).contains("game-login 早已退出").contains("没有动它").contains("已停止 game-scene-3");
        try (Stream<Path> left = Files.list(dir.resolve("run/pids"))) {
            assertThat(left).as("对不上的记录照样清掉").isEmpty();
        }
    }

    @Test
    void LocalSlice认PID与脚本同判据(@TempDir Path dir) throws Exception {
        Method isSliceProcess = localSlice(dir, "isSliceProcess", String.class, long.class);
        Path jar = fakeModuleJar(dir, "game-scene");
        Process ours = new ProcessBuilder(java(), "-jar", jar.toString()).start();
        try {
            // JVM 要起来一会儿才登记进 attach 的列表
            for (int i = 0; i < 100 && !(boolean) isSliceProcess.invoke(null, "game-scene-z2", ours.pid()); i++) {
                Thread.sleep(100);
            }
            assertThat(isSliceProcess.invoke(null, "game-scene-z2", ours.pid())).as("本模块的 jar").isEqualTo(true);
            assertThat(isSliceProcess.invoke(null, "game-login", ours.pid())).as("别的模块").isEqualTo(false);
            assertThat(isSliceProcess.invoke(null, "game-scene", ProcessHandle.current().pid())).as("活着、但不是切片的进程").isEqualTo(false);
            assertThat(isSliceProcess.invoke(null, "game-scene", -1L)).as("PID 文件读不出").isEqualTo(false);
        } finally {
            ours.destroyForcibly().waitFor(30, TimeUnit.SECONDS);
        }
    }

    /** 20 代旧归档 {@code run/logs/archive/old-01 … old-20/game-chat.log}（号越大越新），最旧的那个目录里另有一份别的实例的日志。 */
    private static Path oldGenerations(Path dir) throws IOException {
        Path logs = dir.resolve("run/logs");
        for (int i = 1; i <= 20; i++) {
            Path old = Files.createDirectories(logs.resolve("archive/old-%02d".formatted(i))).resolve("game-chat.log");
            Files.writeString(old, "old-" + i);
            Files.setLastModifiedTime(old, FileTime.from(Instant.parse("2026-01-01T00:00:00Z").plusSeconds(i)));
        }
        Files.writeString(logs.resolve("archive/old-01/game-login.log"), "login");
        return logs;
    }

    /** 归档里某个实例的日志所在的目录名，按名字排。 */
    private static List<String> generations(Path logs, String name) throws IOException {
        try (Stream<Path> dirs = Files.list(logs.resolve("archive"))) {
            return dirs.filter(d -> Files.exists(d.resolve(name))).map(d -> d.getFileName().toString()).sorted().toList();
        }
    }

    /** 两种实现共用的断言：{@code archive} = 对给定的日志以启动标识 {@code now} 归档一次。 */
    private static void archiveContract(Path dir, ThrowingArchive archive) throws Exception {
        Path logs = oldGenerations(dir);
        Path live = logs.resolve("game-chat.log");
        archive.run(live);
        assertThat(generations(logs, "game-chat.log")).as("没有上一轮的日志：什么都不做").hasSize(20).contains("old-01");

        Files.writeString(live, "round-1");
        archive.run(live);
        assertThat(live).as("挪走了").doesNotExist();
        assertThat(logs.resolve("archive/now/game-chat.log")).hasContent("round-1");
        assertThat(generations(logs, "game-chat.log")).as("第 21 代挤掉最旧的一代").hasSize(20).doesNotContain("old-01");
        assertThat(logs.resolve("archive/old-01/game-login.log")).as("别的实例的日志不受影响").exists();

        Files.writeString(live, "round-2");
        archive.run(live);
        assertThat(logs.resolve("archive/now/game-chat.log")).as("从不覆盖已有归档").hasContent("round-1");
        assertThat(logs.resolve("archive/now-2/game-chat.log")).hasContent("round-2");
        assertThat(logs.resolve("archive/old-02")).as("删空的目录一并删").doesNotExist();

        // 合计至多 32 MiB：两份 20 MiB 只留新的那份；最新的一代无论多大都留
        Path big = logs.resolve("game-scene.log");
        for (int i = 1; i <= 2; i++) {
            try (RandomAccessFile file = new RandomAccessFile(big.toFile(), "rw")) {
                file.setLength((i == 1 ? 20L : 40L) << 20);
            }
            archive.run(big);
        }
        assertThat(generations(logs, "game-scene.log")).containsExactly("now-2");
    }

    private interface ThrowingArchive {
        void run(Path log) throws Exception;
    }

    @Test
    void 起进程前归档上一轮日志_每个文件各留最近20代且合计不超32MiB_从不覆盖(@TempDir Path dir) throws Exception {
        String bash = bash();
        Assumptions.assumeTrue(bash != null, "PATH 上没有可用的 bash");
        copyScripts(dir);
        archiveContract(dir, log -> assertThat(bashIn(bash, dir, "GAME_SQL_BOOT_LIBRARY_ONLY=1 source tools/local/start-slice.sh\nLOG_ARCHIVE_STAMP=now\n"
                + "archive_previous_log run/logs/" + log.getFileName() + "\n")).isEqualTo("0|"));
    }

    @Test
    void LocalSlice归档上一轮日志与脚本同规则(@TempDir Path dir) throws Exception {
        Method archive = localSlice(dir, "archivePreviousLog", Path.class, String.class);
        archiveContract(dir, log -> archive.invoke(null, log, "now"));
    }

    @Test
    void 每一处把输出写进日志文件的重定向_都先归档了同一个文件() {
        for (String script : List.of(startSlice, crashWindow, stopSlice)) {
            Matcher redirect = Pattern.compile("(?m)^[^#\\n]*> (\"[^\"]+\") 2>&1").matcher(script);
            while (redirect.find()) {
                String before = script.substring(Math.max(0, redirect.start() - 120), redirect.start());
                assertThat(before).as("重定向之前没有归档：%s", redirect.group()).contains("archive_previous_log " + redirect.group(1) + "\n");
            }
        }
        assertThat(matches(startSlice, "(archive_previous_log \"[^\"]+\")")).containsExactly("archive_previous_log \"run/logs/$instance.log\"");
        assertThat(matches(crashWindow, "(archive_previous_log \"[^\"]+\")")).containsExactly("archive_previous_log \"run/logs/$instance.log\"",
                "archive_previous_log \"$ARM_LOG\"", "archive_previous_log \"$VERIFY_LOG\"");
    }

    @Test
    void 故障变体只在区1上做_robot要登录别的区的_在动手之前拒绝() {
        // 双 zone 切片上区 2 另有 game-scene-z2：玩家在区 2 时杀区 1 的 game-scene 得出的是假结论
        String guard = "ROBOT_ZONE=\"${GAME_ROBOT_ZONE:-1}\"\n"
                + "for ((i = 0; i < ${#ROBOT_ARGS[@]}; i++)); do\n"
                + "  case \"${ROBOT_ARGS[$i]}\" in\n"
                + "    --zone=*) ROBOT_ZONE=\"${ROBOT_ARGS[$i]#--zone=}\" ;;\n"
                + "    --zone) ROBOT_ZONE=\"${ROBOT_ARGS[$((i + 1))]:-}\" ;;\n"
                + "  esac\n"
                + "done\n"
                + "if [[ \"$ROBOT_ZONE\" != \"1\" ]]; then\n";
        int at = crashWindow.indexOf(guard);
        int preflightExit = crashWindow.indexOf("if (( problems != 0 )); then\n  exit 2\nfi");
        assertThat(at).as("区号检查在前置检查里：只置 problems，与别的问题一起报").isPositive().isLessThan(preflightExit);
        assertThat(crashWindow.substring(at, preflightExit)).contains("  problems=1\nfi\n").doesNotContain("exit ");
        // 选项名、环境变量名、缺省值与 robot 的一致；robot 认 --zone N 与 --zone=N 两种写法，同一个选项取最后一次
        assertThat(RobotOptions.usage()).contains("--zone <值>").contains("GAME_ROBOT_ZONE");
        // 重启用的命令行里没有 zone 参数：重启的是区 1 的节点（配置文件的缺省）
        assertThat(function(crashWindow, "restart_scene_node")).doesNotContain("zone-id");
        assertThat(crashWindow).doesNotContain("ZONE2_").doesNotContain("GAME_ZONES=\"");
    }
}
