package com.game.pbmysql;

import static com.game.pbmysql.MysqlSyntax.escapeName;

import com.game.common.inbox.InboxShards;
import com.game.common.workshard.WorkShard;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.LongStream;
import javax.sql.DataSource;

/**
 * TiDB 上的表布局，MySQL 没有这些概念、一律跳过。两类：
 * <ul>
 *   <li>建表时定死的：主键聚簇（行数据按主键排）与分区。改不了，只核对（{@link #mismatches}），不符只能重建表；</li>
 *   <li>建表后补、可重复执行的：Region 合并属性与预切（{@link #place}），只在迁移里做。它们是 PD 的元数据，BR 恢复与 TiCDC 都不带，
 *       恢复或搬库之后重跑迁移补回。</li>
 * </ul>
 * 语句与核对口径同 Go 版 {@code schemamigrate} 与 {@code shared/authoritysql/catalog.go}。
 */
public final class TidbLayout {

    /** 建表连接的会话设置：没写关键字的主键也建成聚簇。 */
    public static final String CLUSTERED_SESSION_SQL = "SET SESSION tidb_enable_clustered_index=ON";
    static final String CLUSTER_SETTINGS_SQL = "SELECT @@GLOBAL.tidb_enable_check_constraint, _utf8mb4'a' COLLATE utf8mb4_unicode_ci = _utf8mb4'A'";
    private static final String NOT_PARTITIONED = "not partitioned";
    private static final String WRITER_SLOT_TABLE = "writer_slot";
    /** 预切成几段；数据多了 TiKV 会按大小继续分裂，不是上线后改不了的参数。 */
    private static final int PRESPLIT_SEGMENTS = 16;

    private TidbLayout() {
    }

    /** 把 {@code 0..shards-1} 等分成 {@value #PRESPLIT_SEGMENTS} 段的切点；给首列是片号的表用。 */
    public static List<Long> shardCuts(int shards) {
        if (shards < PRESPLIT_SEGMENTS || shards % PRESPLIT_SEGMENTS != 0) {
            throw new IllegalArgumentException("the number of shards must be a multiple of " + PRESPLIT_SEGMENTS + ": " + shards);
        }
        List<Long> cuts = new ArrayList<>();
        for (long cut = shards / PRESPLIT_SEGMENTS; cut < shards; cut += shards / PRESPLIT_SEGMENTS) {
            cuts.add(cut);
        }
        return cuts;
    }

    /** 把打散号的取值范围 [0, 2^63) 等分成 {@value #PRESPLIT_SEGMENTS} 段的切点；给首列是打散号（{@code Snowflake}）的表用。 */
    public static List<Long> scatteredIdCuts() {
        long step = Long.MAX_VALUE / PRESPLIT_SEGMENTS + 1;
        return LongStream.range(1, PRESPLIT_SEGMENTS).mapToObj(segment -> segment * step).toList();
    }

    /** Connector/J 连 TiDB 时产品名也是 MySQL，只有版本串里带 TiDB；测试用的 H2 按「不是」处理。 */
    public static boolean onTiDb(Connection conn) throws SQLException {
        String version = conn.getMetaData().getDatabaseProductVersion();
        return version != null && version.toLowerCase(Locale.ROOT).contains("tidb");
    }

    /** 装配时问一次：声明了分区的表在这个库上是不是真分了区（后台扫描据此决定要不要只列自己的分区）。 */
    public static boolean onTiDb(DataSource dataSource) throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            return onTiDb(conn);
        }
    }

    /**
     * 建表之前核集群的两项设置，不对就一张表都不建：CHECK 开关缺省是关的，建表语句里的 CHECK 会被悄悄忽略，建完再打开不一定补得上；
     * 新排序规则只在集群第一次初始化时定，关着的话不分大小写的列也按字节比，事后改不了。
     */
    public static void requireClusterSettings(Connection conn) throws SQLException {
        if (!onTiDb(conn)) {
            return;
        }
        try (Statement statement = conn.createStatement(); ResultSet rs = statement.executeQuery(CLUSTER_SETTINGS_SQL)) {
            rs.next();
            String checks = rs.getString(1);
            if (!"1".equals(checks) && !"ON".equalsIgnoreCase(checks)) {
                throw new SQLException("TiDB ignores CHECK constraints on this cluster:"
                        + " run SET GLOBAL tidb_enable_check_constraint = ON before any table is created");
            }
            if (rs.getInt(2) != 1) {
                throw new SQLException("this TiDB cluster was initialized with new_collations_enabled_on_first_bootstrap = false,"
                        + " which cannot be changed afterwards: rebuild the cluster");
            }
        }
    }

    /**
     * 布局与声明不符的表，逐条说明；空 = 一致。
     *
     * @param wholeDatabase true 时聚簇核到库里的每一张表（迁移用：手写 DDL 建的、别的服务的表也管得到；没有主键的表 TiDB 同样报非聚簇）
     */
    static List<String> mismatches(Connection conn, String database, List<TableSchema> tables, boolean wholeDatabase)
            throws SQLException {
        Map<String, TableSchema> declared = new HashMap<>();
        tables.forEach(t -> declared.put(t.tableName().toLowerCase(Locale.ROOT), t));
        List<String> problems = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT TABLE_NAME, TABLE_TYPE, TIDB_PK_TYPE FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = ? ORDER BY TABLE_NAME")) {
            ps.setString(1, database);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString(1);
                    TableSchema table = declared.get(name.toLowerCase(Locale.ROOT));
                    boolean clustered = "CLUSTERED".equalsIgnoreCase(rs.getString(3));
                    // 视图、序列没有主键布局
                    if (!clustered && "BASE TABLE".equalsIgnoreCase(rs.getString(2))
                            && (wholeDatabase || table != null) && (table == null || !table.tidbNonclusteredPk())) {
                        problems.add("table " + name + " has no clustered primary key on TiDB (nonclustered, or no primary key at all):"
                                + " this is fixed at creation, the table has to be rebuilt");
                    }
                }
            }
        }
        Map<String, String> live = partitions(conn, database);
        for (TableSchema table : tables) {
            String want = table.tidbPartitionColumn().isEmpty() ? NOT_PARTITIONED
                    : partitionText(table.tidbPartitionMethod(), table.tidbPartitionColumn(), table.tidbPartitions());
            String actual = live.getOrDefault(table.tableName().toLowerCase(Locale.ROOT), NOT_PARTITIONED);
            if (!actual.equalsIgnoreCase(want)) {
                problems.add("table " + table.tableName() + " is " + actual + " on TiDB but declared " + want
                        + ": partitioning is fixed at creation, the table has to be rebuilt");
            }
        }
        return problems;
    }

    /** 表名（小写）→ 分区方式；没分区的表在 PARTITIONS 里也有一行，方法是 NULL。 */
    private static Map<String, String> partitions(Connection conn, String database) throws SQLException {
        Map<String, String> live = new TreeMap<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT TABLE_NAME, PARTITION_METHOD, PARTITION_EXPRESSION, COUNT(*) FROM INFORMATION_SCHEMA.PARTITIONS"
                        + " WHERE TABLE_SCHEMA = ? GROUP BY TABLE_NAME, PARTITION_METHOD, PARTITION_EXPRESSION")) {
            ps.setString(1, database);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String method = rs.getString(2);
                    if (method != null && !method.isEmpty()) {
                        String expression = rs.getString(3);
                        live.put(rs.getString(1).toLowerCase(Locale.ROOT),
                                partitionText(method, expression == null ? "" : expression.replace("`", ""), rs.getInt(4)));
                    }
                }
            }
        }
        return live;
    }

    private static String partitionText(String method, String expression, int count) {
        return method + "(" + expression + ") with " + count + " partitions";
    }

    /** 建表后补的布局。先核过 {@link #mismatches} 再调：不是聚簇的表按主键值切不动。 */
    static void place(Connection conn, String database, List<TableSchema> tables) throws SQLException {
        for (TableSchema table : tables) {
            if (!table.tidbPartitionColumn().isEmpty()) {
                // 设了任何表属性，PD 就不跨分区合并；取 allow 让分区内删空的 Region 仍能合掉
                setMergeOption(conn, database, table.tableName(), "allow");
            } else if (!table.tidbPresplitCuts().isEmpty()) {
                // 先禁合并再切：空表上切出的段过了 PD 的 split-merge-interval（缺省 1 小时）又会被合回去
                setMergeOption(conn, database, table.tableName(), "deny");
                for (String split : splitStatements(database, table)) {
                    execSplit(conn, split);
                }
            }
        }
        // 写者闸门表由 fresh-schema 建，不在任何服务的登记里；它一槽一个分区，合掉就又成了全库写事务共用的一个热点
        if (partitions(conn, database).containsKey(WRITER_SLOT_TABLE)) {
            setMergeOption(conn, database, WRITER_SLOT_TABLE, "deny");
        }
        // 玩家的几张手写表也由 fresh-schema 建，同样在这里补
        if (SchemaSync.tableExists(conn, database, "player")) {
            setMergeOption(conn, database, "player", "deny");
            setMergeOption(conn, database, "player_state", "deny");
            for (String split : playerTableSplits(database)) {
                execSplit(conn, split);
            }
        }
    }

    /**
     * 开服时建角与存盘最先压上来的几张表（同 Go {@code go/db/cmd/migrate/presplit.go}）。玩家行与存档的行常驻，切完不许合并；
     * 最终存档与审计发件箱先插后删，删空的段要靠 PD 收回，所以只切、不设属性：切点管到开服那一阵，之后按大小自然分裂。
     */
    static List<String> playerTableSplits(String database) {
        String finalSave = "SPLIT TABLE " + qualified(database, "player_final_save");
        return List.of(
                "SPLIT TABLE " + qualified(database, "player") + " BY " + bounds(scatteredIdCuts(), 1),
                "SPLIT TABLE " + qualified(database, "player_state") + " BY " + bounds(scatteredIdCuts(), 1),
                finalSave + " BY " + bounds(scatteredIdCuts(), 2),
                finalSave + " INDEX " + escapeName("idx_final_save_due") + " BY " + bounds(shardCuts(WorkShard.SHARDS), 5),
                "SPLIT TABLE " + qualified(database, "player_audit_outbox") + " BY " + bounds(shardCuts(InboxShards.SHARD_COUNT), 5));
    }

    /** 设表级 Region 合并属性；已经是这个值就不再发。 */
    public static void setMergeOption(Connection conn, String database, String table, String value) throws SQLException {
        String option = "merge_option=" + value;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.ATTRIBUTES WHERE ID = ? AND ATTRIBUTES LIKE ?")) {
            ps.setString(1, ("schema/" + database + "/" + table).toLowerCase(Locale.ROOT)); // TiDB 记的是小写名
            ps.setString(2, "%" + option + "%");
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && rs.getLong(1) > 0) {
                    return;
                }
            }
        }
        SchemaSync.exec(conn, "ALTER TABLE " + qualified(database, table) + " ATTRIBUTES '" + option + "'");
    }

    /** 先切行数据（按主键值），再逐条切索引；聚簇主键与索引的每个切点都要给全每一列，首列之后补 0。 */
    static List<String> splitStatements(String database, TableSchema table) {
        String prefix = "SPLIT TABLE " + qualified(database, table.tableName());
        List<String> statements = new ArrayList<>();
        statements.add(prefix + " BY " + bounds(table.tidbPresplitCuts(), table.primaryKey().size()));
        for (String index : table.tidbPresplitIndexes()) {
            statements.add(prefix + " INDEX " + escapeName(index) + " BY "
                    + bounds(table.tidbPresplitCuts(), table.columnsOfIndex(index).size()));
        }
        return statements;
    }

    private static String bounds(List<Long> cuts, int columns) {
        List<String> bounds = new ArrayList<>();
        for (long cut : cuts) {
            bounds.add("(" + cut + ",0".repeat(columns - 1) + ")");
        }
        return String.join(", ", bounds);
    }

    private static void execSplit(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            if (!rs.next()) {
                throw new SQLException("the split returned no result row and cannot be counted as done: " + sql);
            }
        }
    }

    private static String qualified(String database, String table) {
        return escapeName(database) + "." + escapeName(table);
    }
}
