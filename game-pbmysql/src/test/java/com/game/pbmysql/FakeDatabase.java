package com.game.pbmysql;

import com.game.pbmysql.SchemaPlanner.ColumnMeta;
import com.game.pbmysql.SchemaPlanner.IndexColumn;
import com.game.pbmysql.SchemaPlanner.IndexMeta;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 内存里的 information_schema：只认 pbmysql 发的那几条语句，别的一律报错，新语句不会在测试里被悄悄放过。 */
final class FakeDatabase {

    static final String PRINCIPAL = "game_sc@%";

    static final class Table {
        final Map<String, ColumnMeta> columns;
        final Map<String, IndexMeta> indexes;
        IndexMeta primaryKey;
        String pkType = "CLUSTERED";
        /** method / expression / count；null = 不分区。 */
        Object[] partition;

        Table(TableSchema declared) {
            columns = new LinkedHashMap<>(SchemaPlannerTest.aligned(declared));
            indexes = new LinkedHashMap<>(SchemaPlannerTest.declaredIndexes(declared));
            primaryKey = declared.primaryKey().isEmpty() ? null : SchemaPlannerTest.pk(declared);
            if (!declared.tidbPartitionColumn().isEmpty()) {
                partition = new Object[] {declared.tidbPartitionMethod(), "`" + declared.tidbPartitionColumn() + "`", declared.tidbPartitions()};
            }
        }
    }

    final Map<String, Table> tables = new TreeMap<>();
    /** 执行过的 DDL / SET / SPLIT，按次序。 */
    final List<String> executed = new ArrayList<>();
    /** TiDB 集群设置：CHECK 开关、新排序规则。 */
    Object checkConstraints = 1;
    int newCollations = 1;
    private final Map<String, TableSchema> declared = new HashMap<>();
    private final Set<String> attributes = new HashSet<>();
    private final boolean tidb;

    FakeDatabase(boolean tidb, PbMysql... registries) {
        this.tidb = tidb;
        for (PbMysql registry : registries) {
            registry.tables().forEach(t -> declared.put(t.tableName(), t));
        }
    }

    Connection connect() {
        return proxy(Connection.class, (p, method, args) -> switch (method.getName()) {
            case "getMetaData" -> proxy(DatabaseMetaData.class, (q, m, a) -> switch (m.getName()) {
                case "getDatabaseProductVersion" -> tidb ? "8.0.11-TiDB-v8.5.0" : "8.4.0";
                case "getDatabaseProductName" -> "MySQL";
                default -> throw new UnsupportedOperationException(m.getName());
            });
            case "getAutoCommit" -> true;
            case "getNetworkTimeout" -> 4000;
            case "isClosed" -> false;
            case "setNetworkTimeout", "close" -> null;
            case "createStatement" -> statement(Statement.class, null);
            case "prepareStatement" -> statement(PreparedStatement.class, (String) args[0]);
            default -> throw new UnsupportedOperationException(method.getName());
        });
    }

    private <T extends Statement> T statement(Class<T> type, String prepared) {
        Map<Integer, Object> parameters = new TreeMap<>();
        return proxy(type, (p, method, args) -> switch (method.getName()) {
            case "setString", "setInt" -> parameters.put((Integer) args[0], args[1]);
            case "executeQuery" -> rows(query(prepared == null ? (String) args[0] : prepared, List.copyOf(parameters.values())));
            case "execute" -> {
                execute((String) args[0]);
                yield false;
            }
            case "close" -> null;
            default -> throw new UnsupportedOperationException(method.getName());
        });
    }

    private void execute(String sql) throws SQLException {
        executed.add(sql);
        Matcher create = Pattern.compile("^CREATE TABLE IF NOT EXISTS `([^`]+)`").matcher(sql);
        Matcher add = Pattern.compile("^ALTER TABLE `([^`]+)` ADD COLUMN `([^`]+)`").matcher(sql);
        Matcher attribute = Pattern.compile("^ALTER TABLE `([^`]+)`\\.`([^`]+)` ATTRIBUTES '([^']+)'$").matcher(sql);
        if (create.find()) {
            tables.putIfAbsent(create.group(1), new Table(declared.get(create.group(1))));
        } else if (add.find()) {
            String column = add.group(2);
            tables.get(add.group(1)).columns.put(column, SchemaPlannerTest.aligned(declared.get(add.group(1))).get(column));
        } else if (attribute.find()) {
            attributes.add("schema/" + attribute.group(1) + "/" + attribute.group(2) + " " + attribute.group(3));
        } else if (!sql.equals("SET SESSION tidb_enable_clustered_index=ON")) {
            throw new SQLException("假库不认识的语句: " + sql);
        }
    }

    private List<Object[]> query(String sql, List<Object> args) throws SQLException {
        List<Object[]> rows = new ArrayList<>();
        if (sql.equals("SELECT DATABASE()")) {
            rows.add(new Object[] {"game"});
        } else if (sql.equals("SELECT CURRENT_USER()")) {
            rows.add(new Object[] {PRINCIPAL});
        } else if (sql.startsWith("SELECT IS_USED_LOCK(")) {
            rows.add(new Object[] {0L});
        } else if (sql.startsWith("SELECT GET_LOCK(") || sql.startsWith("SELECT RELEASE_LOCK(")) {
            rows.add(new Object[] {1L});
        } else if (sql.startsWith("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES")) {
            rows.add(new Object[] {tables.containsKey(args.get(1)) ? 1L : 0L});
        } else if (sql.startsWith("SELECT COLUMN_NAME, COLUMN_TYPE")) {
            tables.get(args.get(1)).columns.forEach((name, c) -> rows.add(new Object[] {name, c.columnType(),
                    c.fieldNumber() == 0 ? "" : "pb:" + c.fieldNumber(), c.nullable() ? "YES" : "NO", c.defaultValue(), c.extra(),
                    c.collation()}));
        } else if (sql.startsWith("SELECT INDEX_NAME, NON_UNIQUE")) {
            Table table = tables.get(args.get(1));
            Map<String, IndexMeta> indexes = new LinkedHashMap<>();
            if (!sql.contains("= 'PRIMARY'")) {
                indexes = table.indexes;
            } else if (table.primaryKey != null) {
                indexes.put("PRIMARY", table.primaryKey);
            }
            indexes.forEach((name, index) -> {
                for (IndexColumn c : index.columns()) {
                    rows.add(new Object[] {name, index.unique() ? 0L : 1L, c.sequence(), c.name(), c.subPart()});
                }
            });
        } else if (tidb && sql.equals(TidbLayout.CLUSTER_SETTINGS_SQL)) {
            rows.add(new Object[] {checkConstraints, newCollations});
        } else if (tidb && sql.startsWith("SELECT TABLE_NAME, TABLE_TYPE, TIDB_PK_TYPE")) {
            tables.forEach((name, t) -> rows.add(new Object[] {name, "BASE TABLE", t.pkType}));
        } else if (tidb && sql.startsWith("SELECT TABLE_NAME, PARTITION_METHOD")) {
            tables.forEach((name, t) -> rows.add(t.partition == null ? new Object[] {name, null, null, 1}
                    : new Object[] {name, t.partition[0], t.partition[1], t.partition[2]}));
        } else if (tidb && sql.startsWith("SELECT COUNT(*) FROM INFORMATION_SCHEMA.ATTRIBUTES")) {
            rows.add(new Object[] {attributes.contains(args.get(0) + " " + ((String) args.get(1)).replace("%", "")) ? 1L : 0L});
        } else if (tidb && sql.startsWith("SPLIT TABLE ")) {
            executed.add(sql);
            rows.add(new Object[] {15L, 1.0});
        } else {
            throw new SQLException("假库不认识的查询: " + sql);
        }
        return rows;
    }

    private static ResultSet rows(List<Object[]> rows) {
        int[] at = {-1};
        boolean[] lastNull = {false};
        return proxy(ResultSet.class, (p, method, args) -> {
            switch (method.getName()) {
                case "next":
                    return ++at[0] < rows.size();
                case "wasNull":
                    return lastNull[0];
                case "close":
                    return null;
                default:
                    Object value = rows.get(at[0])[(Integer) args[0] - 1];
                    lastNull[0] = value == null;
                    return switch (method.getName()) {
                        case "getString" -> value == null ? null : value.toString();
                        case "getLong" -> value == null ? 0L : ((Number) value).longValue();
                        case "getInt" -> value == null ? 0 : ((Number) value).intValue();
                        case "getObject" -> value;
                        default -> throw new UnsupportedOperationException(method.getName());
                    };
            }
        });
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(FakeDatabase.class.getClassLoader(), new Class<?>[] {type}, handler));
    }
}
