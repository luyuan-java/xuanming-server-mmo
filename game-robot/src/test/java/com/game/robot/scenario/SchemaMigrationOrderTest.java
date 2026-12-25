package com.game.robot.scenario;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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
 * 建表次序的守卫（扫描仓库文件，与 {@link SliceScriptsTest} 同类）：表只由发布步骤 {@code java -jar game-x.jar --migrate} 建，常驻进程只核对、
 * 缺表就拒启。compose、start-slice.sh、LocalSlice.java 三处都要先跑完全部有表的模块再起常驻进程，建表口令也只给迁移。
 * 新服务有了自己的表却漏接某一处时，由这里点名，不等到那种部署形态起不来才发现。
 */
class SchemaMigrationOrderTest {

    private static final Pattern MIGRATE_ENTRY = Pattern.compile("SchemaMigration\\.exitIfRequested\\(\"(game-[a-z-]+)\"");
    private static final Pattern RESIDENT_CHECK = Pattern.compile("SchemaMigration\\.verify\\(\"(game-[a-z-]+)\"");
    private static final Pattern DDL = Pattern.compile("\"[^\"]*(?<!SHOW )\\b(?:CREATE|ALTER|DROP|TRUNCATE) (?:TABLE|INDEX|DATABASE)\\b");
    /** 执行 DDL 的只有迁移本身、发布步骤用的命令行工具，以及拒绝 DDL 的语句检查器与它的测试夹具。 */
    private static final List<String> DDL_ALLOWED = List.of("game-pbmysql/", "game-data/src/main/java/com/game/data/tools/",
            "game-common/src/main/java/com/game/common/sql/");

    private static Path root;
    private static Map<String, String> mainSources;
    /** main 里接了 {@code --migrate} 的模块。 */
    private static Set<String> migrated;

    @BeforeAll
    static void 扫描各模块的主代码() throws IOException {
        root = Files.isDirectory(Path.of("../game-discovery")) ? Path.of("..") : Path.of(".");
        Assumptions.assumeTrue(Files.isDirectory(root.resolve("game-discovery/src/main/java")), "找不到仓库根（单独构建 game-robot）");
        mainSources = new TreeMap<>();
        try (Stream<Path> modules = Files.list(root)) {
            for (Path sources : modules.filter(p -> p.getFileName().toString().startsWith("game-"))
                    .map(p -> p.resolve("src/main/java")).filter(Files::isDirectory).toList()) {
                try (Stream<Path> files = Files.walk(sources)) {
                    for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                        mainSources.put(root.relativize(file).toString().replace('\\', '/'), Files.readString(file, StandardCharsets.UTF_8));
                    }
                }
            }
        }
        migrated = new TreeSet<>();
        mainSources.values().forEach(source -> migrated.addAll(matches(MIGRATE_ENTRY, source)));
        assertThat(migrated).as("有自己的表的模块").hasSizeGreaterThanOrEqualTo(14);
    }

    private static List<String> matches(Pattern pattern, String text) {
        List<String> found = new ArrayList<>();
        Matcher m = pattern.matcher(text);
        while (m.find()) {
            found.add(m.group(1));
        }
        return found;
    }

    private static String read(String file) throws IOException {
        return Files.readString(root.resolve(file), StandardCharsets.UTF_8);
    }

    @Test
    void 启动时核对自己的表的服务_与有建表入口的服务是同一批() {
        Set<String> checked = new TreeSet<>();
        mainSources.values().forEach(source -> checked.addAll(matches(RESIDENT_CHECK, source)));
        // 商城的启动核对是它自己的 MallSchemaVerifier（还要核结构版本印记），不经 SchemaMigration.verify
        assertThat(mainSources.get("game-mall/src/main/java/com/game/mall/MallDatabaseConfiguration.java")).contains("MallSchemaVerifier");
        checked.add("game-mall");
        assertThat(checked).isEqualTo(migrated);
    }

    @Test
    void 常驻代码里没有DDL语句_spring也不建表() throws IOException {
        List<String> found = new ArrayList<>();
        mainSources.forEach((file, source) -> {
            if (DDL_ALLOWED.stream().noneMatch(file::startsWith)) {
                source.lines().filter(line -> DDL.matcher(line).find()).forEach(line -> found.add(file + ": " + line.strip()));
            }
        });
        assertThat(found).isEmpty();
        assertThat(DDL.matcher("x(\"ALTER TABLE a ADD b INT\")").find()).as("认得出 DDL").isTrue();
        assertThat(DDL.matcher("x(\"SHOW CREATE TABLE \" + t)").find()).as("只读的 SHOW 不算").isFalse();
        for (String module : migrated) {
            for (String file : List.of("application.yaml", "application-local.yaml", "application-nacos.yaml")) {
                Path yaml = root.resolve(module + "/src/main/resources/" + file);
                if (Files.isRegularFile(yaml)) {
                    assertThat(Files.readString(yaml, StandardCharsets.UTF_8)).as(module + "/" + file)
                            .doesNotContain("schema-locations", "data-locations", "auto-init-schema", "mode: always", "mode: embedded");
                }
            }
        }
    }

    /** {@code services:} 下每个服务的那一段，按文件里的次序。 */
    private static Map<String, String> composeServices() throws IOException {
        String yaml = read("deploy/compose/stack.yaml");
        Map<String, String> services = new LinkedHashMap<>();
        Matcher m = Pattern.compile("(?ms)^  ([a-z0-9-]+):\\n(.*?)(?=^  [a-z0-9-]+:\\n|^\\S|\\z)")
                .matcher(yaml.substring(yaml.indexOf("\nservices:\n") + "\nservices:\n".length()));
        while (m.find()) {
            services.put(m.group(1), m.group(2));
        }
        return services;
    }

    @Test
    void compose_迁移一个接一个跑完才起常驻服务_建表口令不给常驻服务() throws IOException {
        Map<String, String> services = composeServices();
        String done = ": {condition: service_completed_successfully}\n";
        Set<String> steps = new TreeSet<>();
        String previous = "route-init";
        for (Map.Entry<String, String> service : services.entrySet()) {
            if (service.getKey().startsWith("migrate-")) {
                String module = "game-" + service.getKey().substring("migrate-".length());
                steps.add(module);
                // 迁移锁按库：同时跑会互相等锁，所以串成一条链
                assertThat(service.getValue()).as(service.getKey())
                        .contains("    <<: *migrate\n", "/" + module + ":${GAME_IMAGE_TAG", "\n      " + previous + done);
                previous = service.getKey();
            }
        }
        assertThat(steps).as("compose 里的 migrate-*").isEqualTo(migrated);
        String last = "\n      " + previous + done;
        for (String module : migrated) {
            assertThat(services.get(module)).as("%s 的常驻服务", module).contains("<<: *db-java\n");
        }
        services.forEach((name, block) -> {
            if (block.contains("<<: *db-java\n")) {
                assertThat(block).as("%s 等全部迁移完成", name).contains(last);
            }
            if (!name.startsWith("migrate-") && !name.equals("route-init")) {
                assertThat(block).as("%s 是常驻服务，不跑迁移、拿不到建表口令", name).doesNotContain("*migrate", "schema-env", "MMORPG_SQL_SCHEMA_", "--migrate");
            }
        });
        String anchors = read("deploy/compose/stack.yaml");
        anchors = anchors.substring(0, anchors.indexOf("\nservices:\n"));
        assertThat(anchors).contains("x-migrate: &migrate\n  command: [\"--migrate\"]\n  environment: *schema-env\n");
        assertThat(anchors.split("\\*schema-env", -1)).as("建表口令只经 x-migrate 引用").hasSize(2);
    }

    @Test
    void 切片脚本_全部迁移跑完才起进程_建表口令不给常驻进程() throws IOException {
        String script = read("tools/local/start-slice.sh");
        Matcher list = Pattern.compile("(?ms)^MIGRATED_MODULES=\\(\\n(.*?)^\\)\\n").matcher(script);
        assertThat(list.find()).as("start-slice.sh 里有 MIGRATED_MODULES").isTrue();
        assertThat(list.group(1).trim().split("\\s+")).containsExactlyInAnyOrder(migrated.toArray(String[]::new));
        assertThat(script).contains("    java -jar \"$jar\" --migrate || { echo ");
        int migrate = script.indexOf("\nmigrate_schemas || exit 1\n");
        assertThat(migrate).as("先确认没有切片在跑，再迁移").isGreaterThan(script.indexOf("\nrefuse_if_slice_running || exit 1\n"));
        assertThat(migrate).as("起进程之前").isLessThan(script.indexOf("\nfor entry in \"${SERVICES[@]}\"; do\n"));
        assertThat(script.split("\n  unset MMORPG_SQL_SCHEMA_JDBC_URL MMORPG_SQL_SCHEMA_USER MMORPG_SQL_SCHEMA_PASSWORD\n", -1))
                .as("sql_boot_environment 进去和出来各摘一次").hasSize(3);
    }

    @Test
    void LocalSlice_全部迁移跑完才起进程_建表口令不给常驻进程() throws IOException {
        String source = read("tools/LocalSlice.java");
        Matcher list = Pattern.compile("(?s) MIGRATED_MODULES = List\\.of\\((.*?)\\);").matcher(source);
        assertThat(list.find()).as("LocalSlice.java 里有 MIGRATED_MODULES").isTrue();
        assertThat(matches(Pattern.compile("\"(game-[a-z-]+)\""), list.group(1))).containsExactlyInAnyOrderElementsOf(migrated);
        int migrate = source.indexOf("for (String module : MIGRATED_MODULES) {");
        assertThat(migrate).isPositive();
        assertThat(source.indexOf("for (ServiceSpec spec : START_ORDER) {", migrate)).as("起进程在迁移之后").isGreaterThan(migrate);
        assertThat(source).contains("pb.environment().keySet().removeIf(name -> name.startsWith(\"MMORPG_SQL_SCHEMA_\"));");
    }
}
