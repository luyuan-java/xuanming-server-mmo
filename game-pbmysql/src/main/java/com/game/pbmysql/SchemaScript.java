package com.game.pbmysql;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 手写的建表脚本：proto 生成不出来的表（定长字节、列宽、外键、检查约束）用它。口径与 proto 登记的表相同——只有
 * {@link SchemaMigration#SWITCH} 执行它，常驻进程启动时把它当只读核对传给 {@link SchemaMigration#verify}。
 *
 * <p>脚本里只许写 {@code CREATE TABLE IF NOT EXISTS} 与 {@code INSERT IGNORE}（登记版本行），所以可以重复执行。已有的表一律不改：
 * 缺表、缺列、主键不同、缺索引逐条报出来由人处理。核对走 JDBC 元数据，MySQL、TiDB 与测试用的 H2 都认。
 */
public final class SchemaScript implements SchemaMigration.ReadOnlyCheck {

    private record Key(boolean unique, List<String> columns) {
        @Override
        public String toString() {
            return (unique ? "unique key" : "index") + " (" + String.join(", ", columns) + ")";
        }
    }

    private record Table(String name, List<String> columns, List<String> primaryKey, List<Key> keys) {
    }

    /** 注释与字符串：找分号、逗号、括号时跳过它们；执行的仍是原文，{@code /*T! *}{@code /} 布局注释要原样交给 TiDB。 */
    private static final Pattern NOT_CODE = Pattern.compile("--[^\\n]*|/\\*.*?\\*/|'[^']*'", Pattern.DOTALL);
    private static final Pattern CREATE_TABLE =
            Pattern.compile("(?is)\\s*CREATE\\s+TABLE\\s+IF\\s+NOT\\s+EXISTS\\s+`?(\\w+)`?\\s*\\((.*)\\)[^()]*");
    private static final Pattern INSERT_IGNORE = Pattern.compile("(?is)\\s*INSERT\\s+IGNORE\\s+INTO\\s.*");
    private static final Pattern PRIMARY_KEY = Pattern.compile("(?is)PRIMARY\\s+KEY\\s*\\((.*)\\)");
    private static final Pattern KEY =
            Pattern.compile("(?is)(?:CONSTRAINT\\s+\\w+\\s+)?(UNIQUE(?:\\s+(?:KEY|INDEX))?|KEY|INDEX)\\b\\s*`?\\w*`?\\s*\\((.*)\\)");
    private static final Pattern RULE = Pattern.compile("(?is)(?:CONSTRAINT\\s+\\w+\\s+)?(?:CHECK|FOREIGN\\s+KEY)\\b.*");
    private static final Pattern COLUMN = Pattern.compile("(?is)`?(\\w+)`?\\s+(.*)");

    private final String resource;
    private final List<String> statements = new ArrayList<>();
    private final List<Table> tables = new ArrayList<>();

    /** @param resource 类路径上的脚本，如 {@code /db/gm-schema.sql} */
    public SchemaScript(String resource) {
        this(resource, read(resource));
    }

    SchemaScript(String resource, String sql) {
        this.resource = resource;
        String code = NOT_CODE.matcher(sql).replaceAll(match -> " ".repeat(match.group().length()));
        int start = 0;
        for (int end = code.indexOf(';'); start < code.length(); end = code.indexOf(';', start)) {
            int stop = end < 0 ? code.length() : end;
            if (!code.substring(start, stop).isBlank()) {
                parse(code.substring(start, stop));
                statements.add(sql.substring(start, stop).strip());
            }
            start = stop + 1;
        }
        if (tables.isEmpty()) {
            throw new IllegalArgumentException(resource + " declares no table");
        }
    }

    private static String read(String resource) {
        try (InputStream in = SchemaScript.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalArgumentException(resource + " is not on the class path");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void parse(String statement) {
        Matcher create = CREATE_TABLE.matcher(statement);
        if (!create.matches()) {
            if (INSERT_IGNORE.matcher(statement).matches()) {
                return;
            }
            throw new IllegalArgumentException(resource + " may only contain CREATE TABLE IF NOT EXISTS and INSERT IGNORE: "
                    + statement.strip().lines().findFirst().orElse(""));
        }
        String table = create.group(1);
        List<String> columns = new ArrayList<>();
        List<String> primaryKey = new ArrayList<>();
        List<Key> keys = new ArrayList<>();
        for (String item : topLevelItems(create.group(2))) {
            Matcher primary = PRIMARY_KEY.matcher(item);
            Matcher key = KEY.matcher(item);
            Matcher column = COLUMN.matcher(item);
            if (primary.matches()) {
                primaryKey.addAll(names(table, primary.group(1)));
            } else if (key.matches()) {
                keys.add(new Key(key.group(1).toUpperCase(Locale.ROOT).startsWith("UNIQUE"), names(table, key.group(2))));
            } else if (RULE.matcher(item).matches()) {
                continue; // 外键与检查约束由库自己执行，不核对
            } else if (column.matches()) {
                String name = column.group(1).toLowerCase(Locale.ROOT);
                String definition = column.group(2).toUpperCase(Locale.ROOT);
                columns.add(name);
                if (definition.matches("(?s).*\\bPRIMARY\\s+KEY\\b.*")) {
                    primaryKey.add(name);
                } else if (definition.matches("(?s).*\\bUNIQUE\\b.*")) {
                    keys.add(new Key(true, List.of(name)));
                }
            } else {
                throw new IllegalArgumentException(resource + " table " + table + ": cannot read \"" + item + "\"");
            }
        }
        if (primaryKey.isEmpty()) {
            throw new IllegalArgumentException(resource + " table " + table + " has no primary key");
        }
        tables.add(new Table(table, columns, primaryKey, keys));
    }

    private static List<String> topLevelItems(String body) {
        List<String> items = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i <= body.length(); i++) {
            char c = i == body.length() ? ',' : body.charAt(i);
            depth += c == '(' ? 1 : c == ')' ? -1 : 0;
            if (c == ',' && depth == 0) {
                items.add(body.substring(start, i).strip());
                start = i + 1;
            }
        }
        return items;
    }

    private List<String> names(String table, String list) {
        List<String> names = new ArrayList<>();
        for (String one : list.split(",")) {
            String name = one.strip().replace("`", "");
            if (!name.matches("\\w+")) {
                throw new IllegalArgumentException(resource + " table " + table + ": only plain columns are allowed in a key: " + one.strip());
            }
            names.add(name.toLowerCase(Locale.ROOT));
        }
        return names;
    }

    /** 建缺的表；调用方（{@link SchemaSync#migrate}）持迁移锁，并已把 TiDB 会话钉成主键聚簇。 */
    void create(Connection connection) throws SQLException {
        for (String statement : statements) {
            SchemaSync.exec(connection, statement);
        }
    }

    /** 库里的表与脚本不符之处；空 = 一致。 */
    List<String> findings(Connection connection) throws SQLException {
        DatabaseMetaData live = connection.getMetaData();
        String catalog = connection.getCatalog();
        List<String> findings = new ArrayList<>();
        for (Table table : tables) {
            String name = live.storesUpperCaseIdentifiers() ? table.name().toUpperCase(Locale.ROOT) : table.name();
            String at = "table " + table.name() + " (" + resource + ") ";
            Set<String> columns = new HashSet<>();
            try (ResultSet rows = live.getColumns(catalog, null, name, "%")) {
                while (rows.next()) {
                    // 表名参数是 LIKE 模式，下划线会多匹配到别的表
                    if (table.name().equalsIgnoreCase(rows.getString("TABLE_NAME"))) {
                        columns.add(rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
                    }
                }
            }
            if (columns.isEmpty()) {
                findings.add(at + "is missing");
                continue;
            }
            List<String> missing = table.columns().stream().filter(column -> !columns.contains(column)).toList();
            if (!missing.isEmpty()) {
                findings.add(at + "is missing columns " + String.join(", ", missing));
            }
            Map<Short, String> primaryKey = new TreeMap<>();
            try (ResultSet rows = live.getPrimaryKeys(catalog, null, name)) {
                while (rows.next()) {
                    primaryKey.put(rows.getShort("KEY_SEQ"), rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
                }
            }
            if (!List.copyOf(primaryKey.values()).equals(table.primaryKey())) {
                findings.add(at + "has primary key " + primaryKey.values() + " but declares " + table.primaryKey());
            }
            Set<Key> keys = keys(live, catalog, name);
            table.keys().stream().filter(key -> !keys.contains(key)).forEach(key -> findings.add(at + "is missing " + key));
        }
        return findings;
    }

    private static Set<Key> keys(DatabaseMetaData live, String catalog, String table) throws SQLException {
        Map<String, Boolean> unique = new HashMap<>();
        Map<String, TreeMap<Short, String>> columns = new HashMap<>();
        try (ResultSet rows = live.getIndexInfo(catalog, null, table, false, true)) {
            while (rows.next()) {
                String index = rows.getString("INDEX_NAME");
                String column = rows.getString("COLUMN_NAME");
                if (index != null && column != null) {
                    unique.put(index, !rows.getBoolean("NON_UNIQUE"));
                    columns.computeIfAbsent(index, ignored -> new TreeMap<>())
                            .put(rows.getShort("ORDINAL_POSITION"), column.toLowerCase(Locale.ROOT));
                }
            }
        }
        Set<Key> keys = new HashSet<>();
        columns.forEach((index, byPosition) -> keys.add(new Key(unique.get(index), List.copyOf(byPosition.values()))));
        return keys;
    }

    @Override
    public void run(Connection connection) throws SQLException {
        List<String> findings = findings(connection);
        if (!findings.isEmpty()) {
            throw new SQLException(String.join("; ", findings));
        }
    }
}
