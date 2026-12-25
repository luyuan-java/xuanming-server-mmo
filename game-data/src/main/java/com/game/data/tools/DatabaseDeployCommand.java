package com.game.data.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.game.common.GameNamespace;
import com.game.common.sql.WriterAuthority;
import com.game.data.tools.SqlWriterSlotRegistrar.SlotRoster;
import com.game.data.tools.WriterTableGrants.Account;
import com.game.player.store.state.SqlWriterBootGrant;
import com.game.player.store.state.SqlWriterLifecycleReceipt;
import com.google.protobuf.ByteString;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 部署时对数据库做的几步，由 Helm 钩子任务、写者 Pod 的初始化容器和定时任务调用；服务进程不引用。
 *
 * <ul>
 *   <li>{@code prepare-database}：核对库收得下最大的存档；空库建闸门表与玩家表、播种路由权威，已经备好的库什么都不动；</li>
 *   <li>{@code grant-tables --rosters <目录> --passwords <目录> --max-replicas game-login=6,…}：每次迁移之后建好槽位账号并按表授权；</li>
 *   <li>{@code register-pod-boot --roster <文件> --passwords <文件> --output <私有目录>}：按 Pod 序号占写者槽位，写出一次性启动授权；</li>
 *   <li>{@code retire-removed-slots --rosters <目录>}：结束缩容缩掉的槽位的末代；</li>
 *   <li>{@code replace-consumed-pods}：换掉启动授权已经用过的 Pod。</li>
 * </ul>
 *
 * <p>都可以重跑；库名一律等于 {@code GAME_NAMESPACE}。退出码：0 完成；1 失败，可以重试；2 参数或输入不对，重试没用。
 * 用法见 docs/ops/kubernetes.md。
 */
public final class DatabaseDeployCommand {

    /** 主容器的入口脚本发现本 Pod 的启动授权已经用过时的退出码（deploy/helm/game-lib 的入口脚本用同一个数）。 */
    static final int GRANT_CONSUMED_EXIT_CODE = 78;
    static final String WRITER_POD_LABEL = "game/sql-writer=true";

    private static final int DONE = 0;
    private static final int FAILED = 1;
    private static final int BAD_INPUT = 2;

    /** TiDB 至少要收多大的一行。玩家终存一行可达 16 MiB，TiDB 缺省只收 6 MiB：平时看不出来，存档长大之后每次写都失败。 */
    private static final long ROW_LIMIT_BYTES = 32L << 20;

    /** 子命令 → 它的全部参数；都必须给。 */
    private static final Map<String, Set<String>> COMMANDS = Map.of(
            "prepare-database", Set.of(),
            "grant-tables", Set.of("--rosters", "--passwords", "--max-replicas"),
            "register-pod-boot", Set.of("--roster", "--passwords", "--output"),
            "retire-removed-slots", Set.of("--rosters"),
            "replace-consumed-pods", Set.of());

    private static final ObjectMapper JSON = new ObjectMapper();

    private DatabaseDeployCommand() {
    }

    public static void main(String[] args) {
        System.exit(run(args, System.getenv(), System.out, System.err));
    }

    static int run(String[] args, Map<String, String> env, PrintStream out, PrintStream err) {
        String command = args.length == 0 ? "" : args[0];
        try {
            Map<String, String> options = options(args);
            boolean done = switch (command) {
                case "prepare-database" -> prepareDatabase(env, out);
                case "grant-tables" -> grantTables(options, env, out);
                case "register-pod-boot" -> registerPodBoot(options, env, out);
                case "retire-removed-slots" -> retireRemovedSlots(options, env, out, err);
                default -> replaceConsumedPods(KubernetesWorkloads.inCluster(env), out);
            };
            return done ? DONE : FAILED;
        } catch (IllegalArgumentException wrongInput) {
            err.println(command + " refused: " + wrongInput.getMessage());
            return BAD_INPUT;
        } catch (Exception failure) {
            err.println(command + " failed: " + describe(failure));
            return FAILED;
        }
    }

    private static Map<String, String> options(String[] args) {
        Set<String> known = args.length == 0 ? null : COMMANDS.get(args[0]);
        if (known == null) {
            throw new IllegalArgumentException("the first argument must be one of " + COMMANDS.keySet().stream().sorted().toList());
        }
        Map<String, String> parsed = new LinkedHashMap<>();
        for (int i = 1; i < args.length; i += 2) {
            if (!known.contains(args[i]) || i + 1 == args.length || args[i + 1].isBlank() || parsed.put(args[i], args[i + 1]) != null) {
                throw new IllegalArgumentException("unknown, repeated or incomplete option " + args[i]);
            }
        }
        if (!parsed.keySet().equals(known)) {
            throw new IllegalArgumentException("required options: " + known.stream().sorted().toList());
        }
        return parsed;
    }

    private static boolean prepareDatabase(Map<String, String> env, PrintStream out) throws Exception {
        requireDigests(env);
        try (Connection connection = open(env, "MMORPG_SQL_SCHEMA_")) {
            requireLargeRows(connection);
            boolean created = prepareDatabase(connection, database(env), required(env, "MMORPG_SQL_SCHEMA_PRINCIPAL"));
            out.println(created ? "database created" : "database is already prepared, nothing to do");
            return true;
        }
    }

    /** TiKV 那一半（{@code raftstore.raft-entry-max-size}）要 CONFIG 权限才查得到，由装集群的人核。 */
    static void requireLargeRows(Connection connection) throws SQLException, IOException {
        long limit = Long.parseLong(variable(connection, "@@global.tidb_txn_entry_size_limit"));
        if (limit == 0) { // 没有单独设过，以配置文件为准
            limit = JSON.readTree(variable(connection, "@@tidb_config")).path("performance").path("txn-entry-size-limit").asLong();
        }
        if (limit < ROW_LIMIT_BYTES) {
            throw new IllegalArgumentException("TiDB accepts rows of up to " + limit + " bytes but a player save needs " + ROW_LIMIT_BYTES
                    + "; raise tidb_txn_entry_size_limit and raftstore.raft-entry-max-size, see docs/ops/kubernetes.md");
        }
    }

    private static String variable(Connection connection, String name) throws SQLException {
        try (Statement query = connection.createStatement(); ResultSet row = query.executeQuery("SELECT " + name)) {
            row.next();
            return row.getString(1);
        }
    }

    /** @return 建了；false = 这个库早已备好 */
    static boolean prepareDatabase(Connection connection, String database, String schemaPrincipal) throws Exception {
        List<String> tables = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement("SELECT table_name FROM information_schema.tables WHERE table_schema=?")) {
            query.setString(1, database);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    tables.add(rows.getString(1));
                }
            }
        }
        if (tables.isEmpty()) {
            InitializeRouteAuthority.freshSchema(connection, database, UUID.randomUUID().toString(),
                    script("/db/game-route-authority-schema.sql") + "\n" + script("/db/game-player-schema.sql"), schemaPrincipal);
            return true;
        }
        if (!tables.contains("route_meta")) {
            throw new SQLException("the database has tables but no route authority; only an empty database can be prepared", "45000");
        }
        // 上次建到一半就断了的库没有这一行：报错停下，由人清空重来，不在半套表上补
        new SqlWriterSlotCatalog(database).currentGeneration(connection);
        return false;
    }

    private static boolean grantTables(Map<String, String> options, Map<String, String> env, PrintStream out) throws Exception {
        List<SlotRoster> rosters = rosters(Path.of(options.get("--rosters")));
        requireEnoughSlots(rosters, options.get("--max-replicas"));
        Map<Account, String> writers = new LinkedHashMap<>();
        for (SlotRoster roster : rosters) {
            List<String> passwords = passwords(Path.of(options.get("--passwords")).resolve(roster.workloadName() + ".json"), roster);
            for (int slot = 0; slot < passwords.size(); slot++) {
                writers.put(Account.parse(roster.slotPrincipals().get(slot)), passwords.get(slot));
            }
        }
        WriterTableGrants grants = new WriterTableGrants(database(env), List.copyOf(writers.keySet()),
                Account.parse(required(env, "MMORPG_SQL_OPERATOR_PRINCIPAL")), Account.parse(required(env, "MMORPG_SQL_MAINTENANCE_PRINCIPAL")),
                Account.parse(required(env, "MMORPG_SQL_REPAIR_PRINCIPAL")));
        List<String> accounts = WriterTableGrants.accountStatements(writers);
        try (Connection connection = open(env, "MMORPG_SQL_GRANTER_")) {
            WriterTableGrants.execute(connection, accounts);
            out.println("table privileges are complete writer_accounts=" + writers.size() + " statements=" + grants.apply(connection));
        }
        return true;
    }

    /** 每个工作负载最多会有几个副本（HPA 上限或固定副本数）；名册短了，多出来的 Pod 占不到槽位、永远起不来，所以在发布时就拦下。 */
    static void requireEnoughSlots(List<SlotRoster> rosters, String maxReplicas) {
        Map<String, Integer> replicas = new LinkedHashMap<>();
        for (String entry : maxReplicas.split(",")) {
            String[] pair = entry.split("=", -1);
            if (pair.length != 2 || !pair[1].matches("[1-9][0-9]{0,3}") || replicas.put(pair[0], Integer.parseInt(pair[1])) != null) {
                throw new IllegalArgumentException("--max-replicas must look like game-login=6,game-friend=4: " + entry);
            }
        }
        Set<String> workloads = rosters.stream().map(SlotRoster::workloadName).collect(Collectors.toSet());
        if (!workloads.equals(replicas.keySet())) {
            throw new IllegalArgumentException("--max-replicas and the roster files name different workloads: " + replicas.keySet() + " / " + workloads);
        }
        SqlWriterSlotRegistrar.validateRosters(rosters, replicas);
    }

    private static boolean registerPodBoot(Map<String, String> options, Map<String, String> env, PrintStream out) throws Exception {
        SlotRoster roster = roster(Path.of(options.get("--roster")));
        List<String> passwords = passwords(Path.of(options.get("--passwords")), roster);
        String pod = required(env, "POD_NAME");
        int ordinal = SqlWriterSlotRegistrar.parsePodOrdinal(pod);
        Account account = Account.parse(roster.principalForOrdinal(ordinal));
        Path output = Path.of(options.get("--output")).toAbsolutePath().normalize();
        byte[] grant;
        try (Connection connection = open(env, "MMORPG_SQL_OPERATOR_")) {
            grant = registerPodBoot(connection, database(env), roster, env, output.resolve("boot-request.pb"), KubernetesWorkloads.inCluster(env));
        }
        write(output.resolve("username"), account.user().getBytes(StandardCharsets.UTF_8));
        write(output.resolve("password"), passwords.get(ordinal).getBytes(StandardCharsets.UTF_8));
        write(output.resolve("boot-grant.json"), grant);
        write(output.resolve("boot-grant.json.sha256"),
                HexFormat.of().formatHex(SqlWriterSlotCatalog.sha256(grant).toByteArray()).getBytes(StandardCharsets.US_ASCII));
        out.println("writer slot registered pod=" + pod + " slots=" + passwords.size());
        return true;
    }

    /** @return 启动授权原文；同一个 Pod 的初始化容器重跑时逐字节相同 */
    static byte[] registerPodBoot(Connection connection, String database, SlotRoster roster, Map<String, String> env, Path bootRecord,
                                  SqlWriterSlotRegistrar.ClusterIdentityProvider cluster) throws Exception {
        String pod = required(env, "POD_NAME");
        if (!pod.equals(roster.workloadName() + "-" + SqlWriterSlotRegistrar.parsePodOrdinal(pod))) {
            throw new IllegalArgumentException("pod " + pod + " does not belong to workload " + roster.workloadName());
        }
        ByteString physicalAuthority = sha256Value(env, "MMORPG_SQL_PHYSICAL_AUTHORITY_SHA256");
        SqlWriterSlotCatalog catalog = new SqlWriterSlotCatalog(database);
        SqlWriterLifecycleReceipt registered = new SqlWriterSlotRegistrar().registerPodBoot(connection, catalog, roster, pod,
                required(env, "MMORPG_SQL_DEPLOYMENT_ID"), catalog.currentGeneration(connection), database, List.of(database),
                physicalAuthority, SqlWriterBootGrant.LockPrimitive.SELECT_ONLY, sha256Value(env, "MMORPG_SQL_LOCK_QUALIFICATION_SHA256"),
                bootRecord, true, cluster, System.currentTimeMillis()).registerReceipt();
        ByteString writerKey = SqlWriterLifecycleReceipt.Request.parseFrom(registered.getRequestProto()).getWriter().getWriterKey();
        return InitializeRouteAuthority.bootGrant(registered, catalog.registeredMs(connection, writerKey), physicalAuthority);
    }

    private static boolean retireRemovedSlots(Map<String, String> options, Map<String, String> env, PrintStream out, PrintStream err)
            throws Exception {
        List<SlotRoster> rosters = rosters(Path.of(options.get("--rosters")));
        String database = database(env);
        SqlWriterSlotCatalog catalog = new SqlWriterSlotCatalog(database);
        SqlWriterSlotRetirer retirer = new SqlWriterSlotRetirer(required(env, "POD_NAMESPACE"), database, List.of(database),
                sha256Value(env, "MMORPG_SQL_PHYSICAL_AUTHORITY_SHA256"));
        KubernetesWorkloads cluster = KubernetesWorkloads.inCluster(env);
        try (Connection connection = open(env, "MMORPG_SQL_OPERATOR_")) {
            return retireRemovedSlots(connection, catalog, retirer, rosters, cluster, out, err);
        }
    }

    /** 逐个工作负载收尾，一个失败不挡后面的。 @return 没有一个失败 */
    static boolean retireRemovedSlots(Connection connection, SqlWriterSlotCatalog catalog, SqlWriterSlotRetirer retirer, List<SlotRoster> rosters,
                                      SqlWriterSlotRetirer.ClusterObserver cluster, PrintStream out, PrintStream err) {
        boolean clean = true;
        for (SlotRoster roster : rosters) {
            try {
                var report = retirer.reconcile(connection, catalog, roster, cluster, System.currentTimeMillis());
                out.println("retire-removed-slots workload=" + roster.workloadName() + " retired=" + report.retired() + " pending=" + report.pending()
                        + " skipped=" + report.skipped() + " registered_elsewhere=" + report.registeredElsewhere() + " failed=" + report.failed());
                clean &= report.failed() == 0;
            } catch (Exception failure) {
                err.println("retire-removed-slots workload=" + roster.workloadName() + " failed: " + describe(failure));
                clean = false;
            }
        }
        return clean;
    }

    /** 启动授权只能用一次：主容器只要重启过，原 Pod 就再也起不来，删掉它，StatefulSet 会按同一个序号重建。 */
    static boolean replaceConsumedPods(KubernetesWorkloads cluster, PrintStream out) throws IOException {
        for (var pod : cluster.podsLastExitedWith(WRITER_POD_LABEL, GRANT_CONSUMED_EXIT_CODE)) {
            if (cluster.deletePod(pod)) {
                out.println("replaced pod " + pod.name() + ": its boot grant was already used");
            }
        }
        return true;
    }

    private static Connection open(Map<String, String> env, String prefix) throws Exception {
        String database = database(env);
        Connection connection = InitializeRouteAuthority.open(env, prefix);
        if (!database.equals(connection.getCatalog())) {
            connection.close();
            throw new IllegalArgumentException(prefix + "JDBC_URL does not point at database " + database);
        }
        return connection;
    }

    private static String database(Map<String, String> env) {
        return GameNamespace.of(required(env, GameNamespace.ENV), GameNamespace.ENV).value();
    }

    private static String required(Map<String, String> env, String name) {
        String value = env.get(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("environment variable " + name + " is required");
        }
        return value;
    }

    /** 发布的第一步用不到它们，先查一遍：没填的话现在就停下，不等到换 Pod 时才一个个卡住。 */
    private static void requireDigests(Map<String, String> env) {
        sha256Value(env, "MMORPG_SQL_PHYSICAL_AUTHORITY_SHA256");
        sha256Value(env, "MMORPG_SQL_LOCK_QUALIFICATION_SHA256");
    }

    private static ByteString sha256Value(Map<String, String> env, String name) {
        String hex = required(env, name);
        if (!hex.matches("[0-9a-f]{64}") || hex.matches("0+")) {
            throw new IllegalArgumentException(name + " must be a SHA-256 in lowercase hex, not the all-zero placeholder; see docs/ops/kubernetes.md");
        }
        return ByteString.copyFrom(HexFormat.of().parseHex(hex));
    }

    private static String script(String resource) throws IOException {
        try (InputStream in = DatabaseDeployCommand.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException(resource + " is not on the class path");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static List<SlotRoster> rosters(Path directory) throws IOException {
        List<Path> files;
        try (Stream<Path> entries = Files.list(directory)) {
            files = entries.filter(path -> path.getFileName().toString().endsWith(".json")).sorted().toList();
        }
        if (files.isEmpty()) {
            throw new IllegalArgumentException("no slot roster in " + directory);
        }
        List<SlotRoster> rosters = new ArrayList<>();
        for (Path file : files) {
            rosters.add(roster(file));
        }
        return rosters;
    }

    static SlotRoster roster(Path file) throws IOException {
        JsonNode json = json(file);
        SlotRoster roster = new SlotRoster(json.path("workload").asText(), strings(json.path("principals"), "principals"));
        roster.slotPrincipals().forEach(Account::parse);
        return roster;
    }

    /** 口令文件是与名册同序同数的 JSON 字符串数组。 */
    static List<String> passwords(Path file, SlotRoster roster) throws IOException {
        List<String> passwords = strings(json(file), "passwords");
        if (passwords.size() != roster.slotPrincipals().size()) {
            throw new IllegalArgumentException("the password file must hold one password for every slot of " + roster.workloadName());
        }
        return passwords;
    }

    private static List<String> strings(JsonNode array, String name) {
        List<String> values = new ArrayList<>();
        for (JsonNode value : array) {
            if (!value.isTextual() || value.textValue().isBlank()) {
                throw new IllegalArgumentException(name + " must be a list of non-empty strings");
            }
            values.add(value.textValue());
        }
        return values;
    }

    /** 解析失败只报文件名：Jackson 的报错会带一段原文，而这里读的可能是口令。 */
    private static JsonNode json(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        try {
            return JSON.readTree(bytes);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(file + " is not valid JSON");
        }
    }

    private static void write(Path file, byte[] content) throws IOException {
        Files.deleteIfExists(file); // 同一个 Pod 的初始化容器会重跑
        WriterAuthority.createPrivateControlFile(file, content);
    }

    /** 驱动抛的 SQL 异常正文可能带连接信息，只报错误码；自己抛的（没有厂商错误码）照实说。 */
    private static String describe(Exception failure) {
        if (failure instanceof SQLException sql && sql.getErrorCode() != 0) {
            return "SQL error state=" + sql.getSQLState() + " code=" + sql.getErrorCode();
        }
        if (failure instanceof SQLException sql && sql.getSQLState() != null && sql.getSQLState().startsWith("08")) {
            return "cannot reach the database, state=" + sql.getSQLState();
        }
        return failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
    }
}
