package com.game.login.compliance;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.killswitch.KillSwitch;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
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
 * 带玩家身份的表必须写进账号注销的清单（{@code docs/design/real-name-deletion-and-role-fence.md}「注销清单」），
 * 规则同 C++ 仓 {@code tools/scripts/check_account_deletion_inventory.py}。
 *
 * <p>加表时编译和别的用例都不会问「注销要不要清它」。这里扫全仓的表声明：proto 里带表名选项的消息、{@code register(X, withTableName("…"))}、
 * SQL 与 Java 里手写的 {@code CREATE TABLE}；有一列的名字像玩家号、账号、名字、第三方标识、IP 或设备号，而清单里没有这张表，就红。
 *
 * <p>红了怎么办：先定这张表在注销时是删、去标识还是保留。要删的加进那个服务的 {@code purgeRemovedRole} 并补用例；要保留的写清楚是谁还要用它。
 * 然后把表名写进清单。查不到的：清单写了删、代码却没删；身份藏在 bytes 列里；新列的名字 {@link #IDENTITY} 认不出（把词加进去）。
 */
class AccountDeletionInventoryTest {

    private static final String INVENTORY = "docs/design/real-name-deletion-and-role-fence.md";
    private static final String UNBUILT_HEADING = "### 只在同步来的契约里、Java 不建的表";

    /** 像玩家身份的列名；前半与 C++ 版相同，buyer / payer 与 from_player / to_player 是 Java 的商城、流水表才有的写法。 */
    private static final Pattern IDENTITY = Pattern.compile("(?:^|_)(?:player\\d?_id"
            + "|(?:actor|leader|captain|author|sender|receiver|owner|applicant|invitee|entity|buyer|payer)_id"
            + "|(?:from|to)_player|account|account_id|name|nickname|open_id|ip|device_id)$");

    /** 表名 → 为什么不是玩家信息。 */
    private static final Map<String, String> NOT_PLAYER_DATA = Map.of(
            "guild_war_feud", "两个帮的约战，只有帮名",
            "sql_writer_maintenance_receipt", "运维收据，topic_name 是 Kafka 主题名",
            "zone_config", "区服配置，name 是区名",
            "zone_whitelist", "区服白名单，账号由运维给测试号手填，不来自玩家");

    /** 一条消息取到下一条顶格的 message 之前：右花括号写在哪都认得，中间夹着的注释、枚举不会被当成字段。 */
    private static final Pattern MESSAGE = Pattern.compile("^message (\\w+) \\{(.*?)(?=^message |\\z)",
            Pattern.DOTALL | Pattern.MULTILINE);
    private static final Pattern TABLE_OPTION =
            Pattern.compile("\\(\\s*(?:OptionTableName|proto2mysql\\.table_name)\\s*\\)\\s*=\\s*\"(\\w+)\"");
    private static final Pattern FIELD =
            Pattern.compile("(?:^|;)\\s*(?:repeated\\s+|optional\\s+)?[\\w.]+\\s+(\\w+)\\s*=\\s*\\d+", Pattern.MULTILINE);
    private static final Pattern REGISTER = Pattern.compile(
            "register\\(\\s*(\\w+)\\.getDefaultInstance\\(\\)\\s*,\\s*TableOption\\.withTableName\\(\\s*\"(\\w+)\"");
    private static final Pattern CREATE = Pattern.compile(
            "CREATE TABLE(?: IF NOT EXISTS)? `?([a-z_]\\w*)`?\\s*\\((.*?)(?=ENGINE|;|CREATE TABLE|\\z)", Pattern.DOTALL);
    private static final Pattern COLUMN = Pattern.compile(
            "[(,\"`\\s]([a-z_]\\w*)`?\\s+(?:BIGINT|INT|VARCHAR|VARBINARY|CHAR|BINARY|TEXT|MEDIUMTEXT)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern LISTED = Pattern.compile("`([a-z]\\w*)`");

    private static Path root;
    /** 契约目录之外的 Java 源码：路径 → 内容。 */
    private static Map<String, String> java;

    @BeforeAll
    static void 读仓库() throws IOException {
        root = Files.isDirectory(Path.of("../game-login")) ? Path.of("..") : Path.of(".");
        Assumptions.assumeTrue(Files.isRegularFile(root.resolve(INVENTORY)), "找不到仓库根（单独构建 game-login）");
        java = read("src/main", ".java");
    }

    @Test
    void 带玩家身份的表都写进了注销清单() throws IOException {
        Map<String, String> found = tables();
        // 扫描本身没瞎：五种声明方式各认得一张
        assertThat(found).containsKeys("player", "friend", "payment_intent", "team_action", "guild_war_garrison");

        Set<String> listed = names(section());
        List<String> problems = new ArrayList<>();
        found.forEach((table, where) -> {
            if (!listed.contains(table) && !NOT_PLAYER_DATA.containsKey(table)) {
                problems.add(table + " 没有归类（" + where + "）");
            }
        });
        NOT_PLAYER_DATA.keySet().stream().filter(table -> !found.containsKey(table))
                .forEach(table -> problems.add(table + " 登记过期：扫不到这张带身份列的表了"));
        assertThat(problems).as("带玩家身份的表要写进 %s 的「注销清单」，处理办法见本类说明", INVENTORY).isEmpty();
    }

    @Test
    void 写着不建的表代码里真的没有用() throws IOException {
        String section = section();
        Set<String> unbuilt = names(section.substring(section.indexOf(UNBUILT_HEADING)).split("哪一张开始用了", 2)[0]);
        assertThat(unbuilt).contains("account_role", "match_authority_ticket");

        Map<String, String> messageOf = new HashMap<>();
        for (String proto : read("src/main/proto", ".proto").values()) {
            for (Matcher m = MESSAGE.matcher(proto); m.find();) {
                Matcher option = TABLE_OPTION.matcher(m.group(2));
                if (option.find()) {
                    messageOf.put(option.group(1), m.group(1));
                }
            }
        }
        List<String> used = new ArrayList<>();
        for (String table : unbuilt) {
            String message = messageOf.getOrDefault(table, table);
            Pattern use = Pattern.compile("(?i:\\b(?:FROM|INTO|UPDATE|JOIN|TABLE)\\s+`?)" + table + "\\b"
                    + "|\\b" + message + "\\.(?:getDefaultInstance|newBuilder|parseFrom)\\b");
            java.forEach((file, source) -> {
                if ((source.contains(table) || source.contains(message)) && use.matcher(source).find()) {
                    used.add(table + " ← " + file);
                }
            });
        }
        assertThat(used).as("这些表已经在用，从「Java 不建的表」挪进逐表归类").isEmpty();
    }

    @Test
    void 每个清理接口都接进了注销执行器_也都不会被热关停() {
        List<String> interfaces = java.entrySet().stream()
                .filter(file -> file.getKey().startsWith("game-api/") && file.getValue().contains(" purgeRemovedRole("))
                .map(file -> file.getKey().replaceAll(".*/|\\.java$", "")).toList();
        assertThat(interfaces).contains("GuildInternalService", "PlayerInboxService");

        String wiring = java.get("game-login/src/main/java/com/game/login/LoginConfiguration.java");
        for (String name : interfaces) {
            assertThat(wiring).as("%s 没接进 accountDeletionService，那个域的数据没人清", name)
                    .containsPattern("private " + name + " (\\w+);[\\s\\S]*\\1\\.purgeRemovedRole\\(");
            assertThat(KillSwitch.DEFAULT_PROTECTED_METHODS).contains("/com.game.api." + name + "/purgeRemovedRole");
        }
    }

    /** 表名 → 第一次出现的文件与像玩家身份的列；没有这种列的表不收。 */
    private static Map<String, String> tables() throws IOException {
        Map<String, String> found = new TreeMap<>();
        Map<String, List<String>> fieldsOf = new HashMap<>();
        for (Map.Entry<String, String> proto : read("src/main/proto", ".proto").entrySet()) {
            for (Matcher m = MESSAGE.matcher(proto.getValue()); m.find();) {
                List<String> fields = all(FIELD, m.group(2));
                fieldsOf.put(m.group(1), fields);
                Matcher option = TABLE_OPTION.matcher(m.group(2));
                if (option.find()) {
                    add(found, option.group(1), proto.getKey(), fields);
                }
            }
        }
        Map<String, String> handwritten = new TreeMap<>(java);
        handwritten.putAll(read("src/main", ".sql"));
        handwritten.putAll(readTree(root.resolve("deploy"), ".sql"));
        handwritten.forEach((file, source) -> {
            if (!source.contains("CREATE TABLE") && !source.contains("withTableName(")) {
                return;
            }
            for (Matcher m = REGISTER.matcher(source); m.find();) {
                assertThat(fieldsOf).as("%s 注册的消息找不到 proto 定义", file).containsKey(m.group(1));
                add(found, m.group(2), file, fieldsOf.get(m.group(1)));
            }
            for (Matcher m = CREATE.matcher(source); m.find();) {
                add(found, m.group(1), file, all(COLUMN, m.group(2)));
            }
        });
        return found;
    }

    private static void add(Map<String, String> found, String table, String file, List<String> columns) {
        Set<String> identity = new TreeSet<>();
        columns.stream().filter(column -> IDENTITY.matcher(column).find()).forEach(identity::add);
        if (!identity.isEmpty()) {
            found.putIfAbsent(table, file + ": " + String.join(", ", identity));
        }
    }

    private static List<String> all(Pattern pattern, String text) {
        return pattern.matcher(text).results().map(result -> result.group(1)).toList();
    }

    private static Set<String> names(String text) {
        return new TreeSet<>(all(LISTED, text));
    }

    private static String section() throws IOException {
        String document = Files.readString(root.resolve(INVENTORY));
        return document.substring(document.indexOf("\n## 注销清单"));
    }

    /** 各 {@code game-*} 模块 {@code dir} 下的 {@code suffix} 文件：相对仓库根的路径 → 内容。 */
    private static Map<String, String> read(String dir, String suffix) throws IOException {
        Map<String, String> sources = new TreeMap<>();
        try (Stream<Path> modules = Files.list(root)) {
            for (Path module : modules.filter(path -> path.getFileName().toString().startsWith("game-")).toList()) {
                sources.putAll(readTree(module.resolve(dir), suffix));
            }
        }
        return sources;
    }

    private static Map<String, String> readTree(Path dir, String suffix) throws IOException {
        Map<String, String> sources = new TreeMap<>();
        if (!Files.isDirectory(dir)) {
            return sources;
        }
        try (Stream<Path> files = Files.walk(dir)) {
            for (Path file : files.filter(path -> path.toString().endsWith(suffix)).toList()) {
                sources.put(root.relativize(file).toString().replace('\\', '/'), Files.readString(file));
            }
        }
        return sources;
    }
}
