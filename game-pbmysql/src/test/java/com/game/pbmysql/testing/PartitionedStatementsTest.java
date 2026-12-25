package com.game.pbmysql.testing;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.pbmysql.PbMysql;
import com.game.pbmysql.TableOption;
import com.game.pbmysql.testpb.Account;
import com.game.pbmysql.testpb.ScalarRow;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 分区表语句检查自身的用例：在临时目录里摆源码，看它抓什么、放什么。 */
class PartitionedStatementsTest {

    @TempDir
    Path repository;

    private final PbMysql registry = new PbMysql();
    private String table;

    @BeforeEach
    void registerTables() {
        table = registry.register(ScalarRow.getDefaultInstance(), TableOption.withTiDBHashPartitions("id", 64)).tableName();
        registry.register(Account.getDefaultInstance());
    }

    private void source(String name, String body) throws IOException {
        Path dir = Files.createDirectories(repository.resolve("game-x/src/main/java"));
        Files.writeString(dir.resolve(name + ".java"), body.replace("TABLE", table));
    }

    private List<String> violations(Map<String, String> multiPartition, int minStatements) throws IOException {
        return PartitionedStatements.violations(repository, List.of(registry), multiPartition, minStatements);
    }

    @Test
    void 每处都带分区列的语句放行_插入与没分区的表不归它管() throws IOException {
        source("Store", """
                class Store {
                    static final String KEY = " WHERE `id` = ? AND n = ?";
                    static final String POINT = "SELECT n FROM TABLE" + KEY;
                    static final String MANY = "SELECT n FROM TABLE WHERE id IN (";
                    static final String INSERT = "INSERT INTO TABLE (id) VALUES (?)";
                    static final String OTHER = "SELECT * FROM account WHERE n = ?";
                    void run(String table) {
                        String where = " WHERE id=? AND n = ?";
                        exec("UPDATE TABLE SET n = 1" + where);
                        exec("SELECT n FROM " + table + " WHERE n = ?");
                    }
                    void exec(String sql) { }
                }
                """);
        assertThat(violations(Map.of(), 3)).isEmpty();
        assertThat(violations(Map.of(), 4)).singleElement().asString().contains("recognized only 3");
    }

    @Test
    void 缺分区列的语句报出位置_登记过的放行_登记了却没有的也报() throws IOException {
        source("Names", "class Names { static final String NAME = \"TABLE\"; }\n");
        source("Store", """
                class Store {
                    static final String SCAN = "SELECT n FROM " + Names.NAME
                            + " WHERE n = ?";
                }
                """);
        assertThat(violations(Map.of(), 1)).singleElement().asString()
                .contains("Store.java:2").contains("SELECT n FROM " + table + " WHERE n = ?");
        assertThat(violations(Map.of(table + " WHERE n = ?", "why"), 1)).isEmpty();
        assertThat(violations(Map.of(table + " WHERE n = ?", "why", "gone", "stale entry"), 1)).singleElement().asString()
                .contains("no longer in the source").contains("stale entry");
    }

    /** 按行类读只写条件、不写表名，同样要管到；按片扫描的只读本副本的分区，不归它管。 */
    @Test
    void 按行类读的调用补上表名再查() throws IOException {
        source("Store", """
                class Store {
                    static final String BY_ID = "id = ?";
                    Object one(Object c) { return db.findOne(c, ScalarRow.class, BY_ID + " AND n = ?", 1, 2); }
                    Object many(Object c) { return db.findAllByKvIn(c, com.game.pbmysql.testpb.ScalarRow.class, "id", ids); }
                    Object shards(Object c) { return db.findAllInShards(c, ScalarRow.class, shards, "n = ?", 1); }
                    Object other(Object c) { return db.findAll(c, Account.class, "n = ?", 1); }
                    Object scan(Object c) { return db.findAll(c, ScalarRow.class, "n = ?", 1); }
                }
                """);
        assertThat(violations(Map.of(), 3)).singleElement().asString()
                .contains("Store.java:7").contains("FROM " + table + " WHERE n = ?");
        assertThat(violations(Map.of(table + " WHERE n = ?", "why"), 3)).isEmpty();
    }

    /** 同一条语句用到两次就要有两处等值：只有一处的那次会把全部分区各读一遍。 */
    @Test
    void 自连接要每次都带分区列() throws IOException {
        source("Store", """
                class Store {
                    String one = "SELECT 1 FROM TABLE a JOIN TABLE b ON b.n = a.n WHERE a.id = ?";
                    String both = "SELECT 1 FROM TABLE a JOIN TABLE b ON b.id = a.id WHERE a.id = ?";
                }
                """);
        assertThat(violations(Map.of(), 2)).singleElement().asString().contains("ON b.n = a.n");
    }

    /** 参数盖住同名常量：不能拿常量的文本冒充它。 */
    @Test
    void 参数不当成同名常量() throws IOException {
        source("Store", """
                class Store {
                    static final String key = " WHERE id = ?";
                    String sql(String key) { return "SELECT n FROM TABLE" + key; }
                }
                """);
        assertThat(violations(Map.of(), 1)).hasSize(1);
    }
}
