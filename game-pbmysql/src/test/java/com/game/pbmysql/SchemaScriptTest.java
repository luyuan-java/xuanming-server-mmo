package com.game.pbmysql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** 手写建表脚本的执行与核对（H2 的 MySQL 模式；真 TiDB 上由部署冒烟的 --migrate 走到）。 */
class SchemaScriptTest {

    private static final String SCRIPT = """
            -- 注释里有 ; 和 ' 都不算
            CREATE TABLE IF NOT EXISTS parent (
                id VARCHAR(20) PRIMARY KEY,
                kind INT NOT NULL DEFAULT 0 COMMENT '一,二;(三)',
                created_ms BIGINT NOT NULL,
                CONSTRAINT uq_parent_kind UNIQUE (kind, id),
                KEY idx_parent_kind (kind, created_ms),
                CHECK (kind IN (0,1))
            ) /*T! PARTITION BY HASH(id) PARTITIONS 4 */;
            CREATE TABLE IF NOT EXISTS child (
                parent_id VARCHAR(20) NOT NULL, seq INT NOT NULL,
                PRIMARY KEY (parent_id, seq), UNIQUE(seq),
                CONSTRAINT fk_child FOREIGN KEY (parent_id) REFERENCES parent(id)
            );
            INSERT IGNORE INTO child(parent_id, seq) SELECT id, 1 FROM parent;
            """;

    private static Connection database() throws SQLException {
        return DriverManager.getConnection("jdbc:h2:mem:script_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
    }

    private static void change(Connection connection, String sql) throws SQLException {
        SchemaSync.exec(connection, sql);
    }

    @Test
    void 可重复执行_少列少索引主键不同缺表都点名() throws SQLException {
        SchemaScript script = new SchemaScript("/db/x.sql", SCRIPT);
        try (Connection connection = database()) {
            assertThat(script.findings(connection)).containsExactly(
                    "table parent (/db/x.sql) is missing", "table child (/db/x.sql) is missing");
            script.create(connection);
            script.create(connection);
            script.run(connection);

            change(connection, "DROP INDEX idx_parent_kind");
            change(connection, "ALTER TABLE parent DROP COLUMN created_ms");
            change(connection, "DROP TABLE child");
            change(connection, "CREATE TABLE child (parent_id VARCHAR(20) NOT NULL, seq INT NOT NULL, PRIMARY KEY (seq, parent_id))");
            script.create(connection);
            assertThat(script.findings(connection)).containsExactly(
                    "table parent (/db/x.sql) is missing columns created_ms",
                    "table parent (/db/x.sql) is missing index (kind, created_ms)",
                    "table child (/db/x.sql) has primary key [seq, parent_id] but declares [parent_id, seq]",
                    "table child (/db/x.sql) is missing unique key (seq)");
            assertThatThrownBy(() -> script.run(connection)).isInstanceOf(SQLException.class).hasMessageContaining("is missing unique key (seq)");
        }
    }

    @Test
    void 别的语句_没主键的表_读不懂的键都拒绝() {
        assertThatThrownBy(() -> new SchemaScript("/db/x.sql", SCRIPT + "DROP TABLE child;")).hasMessageContaining("may only contain");
        assertThatThrownBy(() -> new SchemaScript("/db/x.sql", "CREATE TABLE t (id INT PRIMARY KEY);")).hasMessageContaining("may only contain");
        assertThatThrownBy(() -> new SchemaScript("/db/x.sql", "INSERT IGNORE INTO t VALUES (1);")).hasMessageContaining("declares no table");
        assertThatThrownBy(() -> new SchemaScript("/db/x.sql", "CREATE TABLE IF NOT EXISTS t (id INT NOT NULL);"))
                .hasMessageContaining("has no primary key");
        assertThatThrownBy(() -> new SchemaScript("/db/x.sql", "CREATE TABLE IF NOT EXISTS t (id INT PRIMARY KEY, KEY k (id DESC));"))
                .hasMessageContaining("only plain columns");
        assertThatThrownBy(() -> new SchemaScript("/db/none.sql")).hasMessageContaining("is not on the class path");
    }

    /** 各服务交给迁移的每一份脚本都能读懂、建得出来、建完核对得过，而且能重跑。 */
    @Test
    void 仓库里的每份手写脚本都建得出来并核对通过() throws IOException, SQLException {
        Pattern use = Pattern.compile("new SchemaScript\\(\"([^\"]+)\"\\)");
        TreeMap<String, Path> scripts = new TreeMap<>();
        try (var modules = Files.newDirectoryStream(Path.of(".."), "game-*")) {
            for (Path module : modules) {
                Path sources = module.resolve("src/main/java");
                if (!Files.isDirectory(sources)) {
                    continue;
                }
                try (var files = Files.walk(sources)) {
                    for (Path source : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                        var match = use.matcher(Files.readString(source));
                        while (match.find()) {
                            scripts.put(match.group(1), module);
                        }
                    }
                }
            }
        }
        assertThat(scripts.keySet()).as("少于这些说明扫描失灵了").contains("/db/chat-authority.sql", "/db/game-data-schema.sql",
                "/db/game-gateway-schema.sql", "/db/gm-schema.sql", "/db/migration/V1__official_sku.sql", "/db/payment-authority.sql");
        for (var entry : scripts.entrySet()) {
            Path file = entry.getValue().resolve("src/main/resources" + entry.getKey());
            SchemaScript script = new SchemaScript(entry.getKey(), Files.readString(file, StandardCharsets.UTF_8));
            try (Connection connection = database()) {
                script.create(connection);
                script.create(connection);
                assertThat(script.findings(connection)).as(entry.getKey()).isEmpty();
            }
        }
    }
}
