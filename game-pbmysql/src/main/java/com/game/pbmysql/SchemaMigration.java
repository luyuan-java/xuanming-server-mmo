package com.game.pbmysql;

import com.game.common.GameNamespace;
import com.game.common.NamespaceDatabaseCheck;
import com.game.common.sql.AuthorityDataSource;
import java.io.PrintStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import javax.sql.DataSource;

/**
 * 服务的表结构只有两个入口，同一个可执行包：
 * <ul>
 *   <li>发布步骤 {@code java -jar game-x.jar --migrate}（{@link #exitIfRequested}）：以独立 schema 主体连库，建缺的表、补缺的列、补 TiDB 布局，
 *       然后退出，不起 Spring、不接流量。退出码 0 = 结构一致；4 = 有需人工处理的项，逐条打印；3 = 另一个迁移占着锁；1 = 其它失败。
 *       没有自己的表的服务也认这个参数：{@code ServiceLauncher} 直接以 0 退出，所以发布步骤对每个服务都跑同一条命令。</li>
 *   <li>常驻启动（{@link #verify}）：只读核对，整体限时 {@link #VERIFY_TIMEOUT}；不一致、读库出错、超时都拒启并给出补救命令。
 *       常驻进程没有任何执行 DDL 的路径，也没有改成会执行的配置项。</li>
 * </ul>
 */
public final class SchemaMigration {

    /** 迁移开关是命令行参数，不是配置项。 */
    public static final String SWITCH = "--migrate";

    static final int EXIT_OK = 0;
    static final int EXIT_FAILED = 1;
    static final int EXIT_LOCK_BUSY = 3;
    static final int EXIT_NEEDS_MANUAL = 4;

    static final Duration VERIFY_TIMEOUT = Duration.ofSeconds(30);
    private static final int MIGRATE_NETWORK_TIMEOUT_MILLIS = 120_000;
    /** 迁移连接的环境变量前缀，与 InitializeRouteAuthority 的 schema 主体同一组。 */
    private static final String ENV_PREFIX = "MMORPG_SQL_SCHEMA_";
    /** 库名偏离「库名 = 命名空间」的存量部署用的应急开关，与常驻进程的 game.mysql.expect-database 同一个环境变量。 */
    private static final String EXPECT_DATABASE_ENV = "GAME_MYSQL_EXPECT_DATABASE";

    private SchemaMigration() {
    }

    /** proto 登记的表之外的只读核对（手写建表脚本 {@link SchemaScript}、依赖别的服务的表）：不符抛异常，与表结构共用一条连接和同一个限时。 */
    @FunctionalInterface
    public interface ReadOnlyCheck {
        void run(Connection connection) throws SQLException;
    }

    /**
     * 各服务 {@code main} 的第一行：命令行带 {@value #SWITCH} 时做完迁移就结束进程，不带则立即返回、照常启动。
     *
     * @param namespace  部署命名空间；目标库名必须与它相同
     * @param registries 本服务拥有的、由 proto 登记的全部表，与 {@link #verify} 用同一份
     * @param scripts    本服务拥有的手写建表脚本，同样要传给 {@link #verify}
     */
    public static void exitIfRequested(String service, String[] args, Supplier<GameNamespace> namespace,
                                       Supplier<List<PbMysql>> registries, SchemaScript... scripts) {
        if (Arrays.asList(args).contains(SWITCH)) {
            System.exit(migrate(service, System.getenv(), SchemaMigration::open, namespace, registries, System.err, scripts));
        }
    }

    @FunctionalInterface
    interface Connector {
        Connection open(Map<String, String> env) throws SQLException;
    }

    static int migrate(String service, Map<String, String> env, Connector connector, Supplier<GameNamespace> namespace,
                       Supplier<List<PbMysql>> registries, PrintStream out, SchemaScript... scripts) {
        try (Connection connection = connector.open(env)) {
            String wrongDatabase = NamespaceDatabaseCheck.verify(connection, env.get(EXPECT_DATABASE_ENV), namespace.get(),
                    "environment variable " + EXPECT_DATABASE_ENV);
            if (wrongDatabase != null) {
                out.println(service + " schema migration refused: " + wrongDatabase);
                return EXIT_FAILED;
            }
            List<String> manual = SchemaSync.migrate(connection, tables(registries.get()), List.of(scripts), env.get(ENV_PREFIX + "PRINCIPAL"));
            if (manual.isEmpty()) {
                out.println(service + " schema matches the declarations");
                return EXIT_OK;
            }
            out.println(service + " has " + manual.size() + " item(s) that need manual work; fix them and run " + SWITCH + " again:");
            manual.forEach(item -> out.println("  - " + item));
            return EXIT_NEEDS_MANUAL;
        } catch (SchemaLockException busy) {
            out.println(service + " schema migration did not run: " + busy.getMessage());
            return EXIT_LOCK_BUSY;
        } catch (SQLException | RuntimeException failure) {
            out.println(service + " schema migration failed: " + failure);
            return EXIT_FAILED;
        }
    }

    static Connection open(Map<String, String> env) throws SQLException {
        String url = required(env, "JDBC_URL");
        if (!url.startsWith("jdbc:mysql:") || url.matches("(?is).*[?&](user|password|token)=.*")) {
            throw new IllegalArgumentException(ENV_PREFIX + "JDBC_URL must be a jdbc:mysql: address without user or password");
        }
        AuthorityDataSource.validateUrl(url);
        Connection connection;
        try {
            connection = DriverManager.getConnection(url, required(env, "USER"), required(env, "PASSWORD"));
        } catch (SQLException e) {
            // 驱动的消息可能带连接串，只报错误轴
            throw new SQLException("the schema principal cannot connect (SQLState=" + e.getSQLState() + " code=" + e.getErrorCode() + ")");
        }
        try {
            connection.setNetworkTimeout(Runnable::run, MIGRATE_NETWORK_TIMEOUT_MILLIS);
            return connection;
        } catch (SQLException | RuntimeException e) {
            connection.close();
            throw e;
        }
    }

    private static String required(Map<String, String> env, String name) {
        String value = env.get(ENV_PREFIX + name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("missing environment variable " + ENV_PREFIX + name);
        }
        return value;
    }

    /** 常驻启动的只读核对；不通过抛 {@link IllegalStateException}，由 Spring 中止启动。 */
    public static void verify(String service, DataSource dataSource, List<PbMysql> registries, ReadOnlyCheck... more) {
        verify(service, dataSource, VERIFY_TIMEOUT, registries, more);
    }

    static void verify(String service, DataSource dataSource, Duration timeout, List<PbMysql> registries, ReadOnlyCheck... more) {
        // 限时要管到取连接和每一次读，所以放到单独的线程上等；超时后进程就退出，守护线程不拦
        FutureTask<List<String>> check = new FutureTask<>(() -> {
            try (Connection connection = dataSource.getConnection()) {
                int networkTimeout = connection.getNetworkTimeout();
                connection.setNetworkTimeout(Runnable::run, (int) timeout.toMillis());
                try {
                    List<String> findings = SchemaSync.findings(connection, tables(registries));
                    if (findings.isEmpty()) {
                        for (ReadOnlyCheck one : more) {
                            one.run(connection);
                        }
                    }
                    return findings;
                } finally {
                    if (!connection.isClosed()) {
                        connection.setNetworkTimeout(Runnable::run, networkTimeout);
                    }
                }
            }
        });
        Thread thread = new Thread(check, "schema-verify");
        thread.setDaemon(true);
        thread.start();
        List<String> findings;
        try {
            findings = check.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            check.cancel(true);
            throw new IllegalStateException(service + " refuses to start: the schema check did not finish within " + timeout.toSeconds()
                    + " seconds, check first whether the database is reachable");
        } catch (InterruptedException e) {
            check.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException(service + " refuses to start: the schema check was interrupted", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException(service + " refuses to start: the schema check failed. " + remedy(service), e.getCause());
        }
        if (!findings.isEmpty()) {
            throw new IllegalStateException(service + " refuses to start: the database schema does not match the declarations:\n  - "
                    + String.join("\n  - ", findings) + "\n" + remedy(service));
        }
    }

    private static String remedy(String service) {
        return "A running service never creates tables: run java -jar " + service + ".jar " + SWITCH + " as the schema principal first ("
                + ENV_PREFIX + "JDBC_URL / USER / PASSWORD / PRINCIPAL) and start again once it exits 0; on exit code 4 handle the items it lists";
    }

    private static List<TableSchema> tables(List<PbMysql> registries) {
        List<TableSchema> tables = new ArrayList<>();
        registries.forEach(registry -> tables.addAll(registry.tables()));
        return tables;
    }
}
