package com.game.pbmysql;

import static com.game.pbmysql.TableOption.withIndexes;
import static com.game.pbmysql.TableOption.withTiDBHashPartitions;
import static com.game.pbmysql.TableOption.withTiDBKeyPartitions;
import static com.game.pbmysql.TableOption.withTiDBPresplit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.game.common.GameNamespace;
import com.game.pbmysql.testpb.Account;
import com.game.pbmysql.testpb.ScalarRow;
import com.game.pbmysql.testpb.ThirdPartyAccount;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/** 迁移入口与常驻核对（假库，没有连真 MySQL / TiDB）。 */
class SchemaMigrationTest {

    private static final List<Long> CUTS = TidbLayout.shardCuts(64);

    private final PbMysql registry = new PbMysql();
    private final ByteArrayOutputStream printed = new ByteArrayOutputStream();

    private int migrate(FakeDatabase database, Map<String, String> env) {
        return SchemaMigration.migrate("game-x", env, ignored -> database.connect(), () -> GameNamespace.of("game"),
                () -> List.of(registry), new PrintStream(printed, true, StandardCharsets.UTF_8));
    }

    private int migrate(FakeDatabase database) {
        return migrate(database, Map.of("MMORPG_SQL_SCHEMA_PRINCIPAL", FakeDatabase.PRINCIPAL));
    }

    private String output() {
        return printed.toString(StandardCharsets.UTF_8);
    }

    private static DataSource source(FakeDatabase database) throws SQLException {
        DataSource source = mock(DataSource.class);
        when(source.getConnection()).thenAnswer(ignored -> database.connect());
        return source;
    }

    @Test
    void 空库建全部表_再跑一次什么都不做_之后常驻核对通过且不发DDL() throws Exception {
        TableSchema account = registry.register(Account.getDefaultInstance());
        TableSchema scalar = registry.register(ScalarRow.getDefaultInstance(), withTiDBHashPartitions("id", 64));
        FakeDatabase database = new FakeDatabase(false, registry);
        assertThat(migrate(database)).isEqualTo(SchemaMigration.EXIT_OK);
        assertThat(database.executed).containsExactly(account.buildCreateTableSql(), scalar.buildCreateTableSql());
        database.executed.clear();
        assertThat(migrate(database)).isEqualTo(SchemaMigration.EXIT_OK);
        SchemaMigration.verify("game-x", source(database), List.of(registry));
        assertThat(database.executed).isEmpty();
    }

    @Test
    void 缺列自动补_缺索引与同名索引列不同列为需人工() throws Exception {
        registry.register(ScalarRow.getDefaultInstance(), withIndexes("i64", "u64,id"));
        FakeDatabase database = new FakeDatabase(false, registry);
        migrate(database);
        database.executed.clear();
        FakeDatabase.Table table = database.tables.get("scalar_row");
        table.columns.remove("text");
        table.indexes.remove("idx_scalar_row_1");
        assertThatThrownBy(() -> SchemaMigration.verify("game-x", source(database), List.of(registry)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("game-x refuses to start").hasMessageContaining("missing columns: ADD COLUMN `text`")
                .hasMessageContaining("ADD INDEX `idx_scalar_row_1` (`u64`,`id`)")
                .hasMessageContaining("java -jar game-x.jar --migrate");
        assertThat(database.executed).isEmpty();

        assertThat(migrate(database)).isEqualTo(SchemaMigration.EXIT_NEEDS_MANUAL);
        assertThat(database.executed).containsExactly("ALTER TABLE `scalar_row` ADD COLUMN `text` MEDIUMTEXT COMMENT 'pb:9'");
        assertThat(output()).contains("ALTER TABLE `scalar_row` ADD INDEX `idx_scalar_row_1` (`u64`,`id`)");

        // 索引名只是序号：同名索引还是旧的列，常驻与迁移都要认出来，迁移不自动改
        table.indexes.put("idx_scalar_row_1", table.indexes.get("idx_scalar_row_0"));
        database.executed.clear();
        assertThatThrownBy(() -> SchemaMigration.verify("game-x", source(database), List.of(registry)))
                .hasMessageContaining("index idx_scalar_row_1 definition mismatch (online=INDEX(1:i64), proto=INDEX(1:u64,2:id))");
        assertThat(migrate(database)).isEqualTo(SchemaMigration.EXIT_NEEDS_MANUAL);
        assertThat(database.executed).isEmpty();
    }

    @Test
    void 唯一键列不同同样拒启() throws Exception {
        registry.register(Account.getDefaultInstance());
        FakeDatabase database = new FakeDatabase(false, registry);
        migrate(database);
        FakeDatabase.Table table = database.tables.get("account");
        table.indexes.put("uk_account", SchemaPlanner.expectedIndexMeta(registry.schema(Account.class), "id,email", true));
        assertThatThrownBy(() -> SchemaMigration.verify("game-x", source(database), List.of(registry)))
                .hasMessageContaining("unique index uk_account definition mismatch");
    }

    @Test
    void TiDB上先钉聚簇再建表_分区表放开合并_预切表先禁合并再切行与索引() {
        registry.register(Account.getDefaultInstance(), withTiDBPresplit(List.of(4L, 8L)));
        registry.register(ScalarRow.getDefaultInstance(), withTiDBHashPartitions("id", 64));
        FakeDatabase database = new FakeDatabase(true, registry);
        assertThat(migrate(database)).isEqualTo(SchemaMigration.EXIT_OK);
        assertThat(database.executed.getFirst()).isEqualTo("SET SESSION tidb_enable_clustered_index=ON");
        assertThat(database.executed.subList(3, database.executed.size())).containsExactly(
                "ALTER TABLE `game`.`account` ATTRIBUTES 'merge_option=deny'",
                "SPLIT TABLE `game`.`account` BY (4), (8)",
                "ALTER TABLE `game`.`scalar_row` ATTRIBUTES 'merge_option=allow'");
        database.executed.clear();
        assertThat(migrate(database)).isEqualTo(SchemaMigration.EXIT_OK);
        assertThat(database.executed).as("属性已设就不再发；重复切不产生新 Region").containsExactly(
                "SET SESSION tidb_enable_clustered_index=ON", "SPLIT TABLE `game`.`account` BY (4), (8)");
    }

    @Test
    void TiDB的CHECK开关或新排序规则没开时一张表都不建() {
        registry.register(ScalarRow.getDefaultInstance());
        FakeDatabase database = new FakeDatabase(true, registry);
        database.checkConstraints = 0;
        assertThat(migrate(database)).isEqualTo(SchemaMigration.EXIT_FAILED);
        assertThat(output()).contains("SET GLOBAL tidb_enable_check_constraint = ON");
        database.checkConstraints = "ON";
        database.newCollations = 0;
        assertThat(migrate(database)).isEqualTo(SchemaMigration.EXIT_FAILED);
        assertThat(output()).contains("new_collations_enabled_on_first_bootstrap");
        assertThat(database.executed).isEmpty();
        database.newCollations = 1;
        assertThat(migrate(database)).isEqualTo(SchemaMigration.EXIT_OK);
    }

    @Test
    void 库里有写者闸门表时任何服务的迁移都给它补上禁止合并() {
        registry.register(ScalarRow.getDefaultInstance());
        FakeDatabase database = new FakeDatabase(true, registry);
        FakeDatabase.Table gate = new FakeDatabase.Table(TableSchema.of(Account.getDefaultInstance()));
        gate.partition = new Object[] {"HASH", "`slot`", 64};
        database.tables.put("writer_slot", gate);
        assertThat(migrate(database)).isEqualTo(SchemaMigration.EXIT_OK);
        assertThat(database.executed.getLast()).isEqualTo("ALTER TABLE `game`.`writer_slot` ATTRIBUTES 'merge_option=deny'");
        database.executed.clear();
        assertThat(migrate(database)).isEqualTo(SchemaMigration.EXIT_OK);
        assertThat(database.executed).containsExactly("SET SESSION tidb_enable_clustered_index=ON");
    }

    @Test
    void 库里有玩家表时任何服务的迁移都给它们补预切_行常驻的两张才禁止合并() {
        registry.register(ScalarRow.getDefaultInstance());
        FakeDatabase database = new FakeDatabase(true, registry);
        database.tables.put("player", new FakeDatabase.Table(TableSchema.of(Account.getDefaultInstance())));
        assertThat(migrate(database)).isEqualTo(SchemaMigration.EXIT_OK);
        assertThat(database.executed.subList(2, 4)).containsExactly("ALTER TABLE `game`.`player` ATTRIBUTES 'merge_option=deny'",
                "ALTER TABLE `game`.`player_state` ATTRIBUTES 'merge_option=deny'");
        assertThat(database.executed.subList(4, database.executed.size())).isEqualTo(TidbLayout.playerTableSplits("game")).hasSize(5)
                .anySatisfy(sql -> assertThat(sql).startsWith("SPLIT TABLE `game`.`player` BY (576460752303423488), "))
                .anySatisfy(sql -> assertThat(sql).startsWith("SPLIT TABLE `game`.`player_final_save` BY (576460752303423488,0), "))
                .anySatisfy(sql -> assertThat(sql).startsWith("SPLIT TABLE `game`.`player_final_save` INDEX `idx_final_save_due` BY (4,0,0,0,0), "))
                .anySatisfy(sql -> assertThat(sql).startsWith("SPLIT TABLE `game`.`player_audit_outbox` BY (4,0,0,0,0), "));
    }

    @Test
    void 预切语句给全每一列_首列之后补0_字符串打头的索引不切() {
        TableSchema table = TableSchema.of(ScalarRow.getDefaultInstance(), TableOption.withPrimaryKey("u32", "id", "u64"),
                withIndexes("u32,i64", "text,u32"), TableOption.withUniqueKey("u32,i32,u64"), withTiDBPresplit(CUTS));
        assertThat(CUTS).containsExactly(4L, 8L, 12L, 16L, 20L, 24L, 28L, 32L, 36L, 40L, 44L, 48L, 52L, 56L, 60L);
        assertThat(TidbLayout.splitStatements("game", table)).hasSize(3)
                .anySatisfy(sql -> assertThat(sql).startsWith("SPLIT TABLE `game`.`scalar_row` INDEX `uk_scalar_row` BY (4,0,0), "))
                .anySatisfy(sql -> assertThat(sql).startsWith("SPLIT TABLE `game`.`scalar_row` BY (4,0,0), (8,0,0), ").endsWith(", (60,0,0)"))
                .anySatisfy(sql -> assertThat(sql).startsWith("SPLIT TABLE `game`.`scalar_row` INDEX `idx_scalar_row_0` BY (4,0), "));
    }

    @Test
    void 打散号的切点把63位等分成16段() {
        assertThat(TidbLayout.scatteredIdCuts()).hasSize(15).startsWith(1L << 59, 2L << 59).endsWith(15L << 59);
    }

    @Test
    void 分区方式也核_声明KEY而库里是HASH拒启() throws Exception {
        registry.register(ThirdPartyAccount.getDefaultInstance(), TableOption.withPrimaryKey("provider"), TableOption.withUniqueKey(""),
                TableOption.withMaxLengths(Map.of("provider", 32)), withIndexes("id"), withTiDBKeyPartitions("provider", 64));
        FakeDatabase database = new FakeDatabase(true, registry);
        assertThat(migrate(database)).isEqualTo(SchemaMigration.EXIT_OK);
        SchemaMigration.verify("game-x", source(database), List.of(registry));
        database.tables.get("third_party_account").partition[0] = "HASH";
        assertThatThrownBy(() -> SchemaMigration.verify("game-x", source(database), List.of(registry)))
                .hasMessageContaining("is HASH(provider) with 64 partitions on TiDB but declared KEY(provider) with 64 partitions");
    }

    @Test
    void TiDB上分区或聚簇不符拒启且迁移不做后续布局_聚簇核到整库() throws Exception {
        registry.register(ScalarRow.getDefaultInstance(), withTiDBHashPartitions("id", 64));
        FakeDatabase database = new FakeDatabase(true, registry);
        migrate(database);
        database.executed.clear();
        database.tables.get("scalar_row").partition[2] = 16;
        assertThatThrownBy(() -> SchemaMigration.verify("game-x", source(database), List.of(registry)))
                .hasMessageContaining("table scalar_row is HASH(id) with 16 partitions on TiDB but declared HASH(id) with 64 partitions");
        assertThat(migrate(database)).isEqualTo(SchemaMigration.EXIT_NEEDS_MANUAL);
        assertThat(database.executed).containsExactly("SET SESSION tidb_enable_clustered_index=ON");

        // 别的服务（或手写 DDL）建的非聚簇表：不拦本服务启动，但拦迁移
        database.tables.get("scalar_row").partition[2] = 64;
        FakeDatabase.Table foreign = new FakeDatabase.Table(TableSchema.of(Account.getDefaultInstance()));
        foreign.pkType = "NONCLUSTERED";
        database.tables.put("someone_else", foreign);
        SchemaMigration.verify("game-x", source(database), List.of(registry));
        assertThat(migrate(database)).isEqualTo(SchemaMigration.EXIT_NEEDS_MANUAL);
        assertThat(output()).contains("table someone_else has no clustered primary key on TiDB");

        database.tables.get("scalar_row").pkType = "NONCLUSTERED";
        assertThatThrownBy(() -> SchemaMigration.verify("game-x", source(database), List.of(registry)))
                .hasMessageContaining("table scalar_row has no clustered primary key on TiDB");
    }

    @Test
    void 主体不符_库名不符_缺环境变量都在发DDL之前失败() {
        registry.register(ScalarRow.getDefaultInstance());
        FakeDatabase database = new FakeDatabase(false, registry);
        assertThat(migrate(database, Map.of("MMORPG_SQL_SCHEMA_PRINCIPAL", "game_app@%"))).isEqualTo(SchemaMigration.EXIT_FAILED);
        assertThat(migrate(database, Map.of())).isEqualTo(SchemaMigration.EXIT_FAILED);
        assertThat(migrate(database, Map.of("MMORPG_SQL_SCHEMA_PRINCIPAL", FakeDatabase.PRINCIPAL,
                "GAME_MYSQL_EXPECT_DATABASE", "other"))).isEqualTo(SchemaMigration.EXIT_FAILED);
        assertThat(output()).contains("库名核对失败");
        assertThat(SchemaMigration.migrate("game-x", Map.of(), SchemaMigration::open, () -> GameNamespace.of("game"),
                () -> List.of(registry), new PrintStream(printed, true, StandardCharsets.UTF_8))).isEqualTo(SchemaMigration.EXIT_FAILED);
        assertThat(output()).contains("missing environment variable MMORPG_SQL_SCHEMA_JDBC_URL");
        assertThat(database.executed).isEmpty();
    }

    @Test
    void 咨询锁被占用退出码3() {
        registry.register(ScalarRow.getDefaultInstance());
        assertThat(SchemaMigration.migrate("game-x", Map.of(), ignored -> {
            throw new SchemaLockException("占用");
        }, () -> GameNamespace.of("game"), () -> List.of(registry), new PrintStream(printed, true, StandardCharsets.UTF_8)))
                .isEqualTo(SchemaMigration.EXIT_LOCK_BUSY);
    }

    @Test
    void 常驻核对超时_读库出错_附加核对不过都拒启() throws Exception {
        registry.register(ScalarRow.getDefaultInstance());
        CountDownLatch never = new CountDownLatch(1);
        DataSource stuck = mock(DataSource.class);
        when(stuck.getConnection()).thenAnswer(ignored -> {
            never.await();
            return null;
        });
        assertThatThrownBy(() -> SchemaMigration.verify("game-x", stuck, Duration.ofMillis(50), List.of(registry)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("did not finish within");

        DataSource down = mock(DataSource.class);
        when(down.getConnection()).thenThrow(new SQLException("连不上"));
        assertThatThrownBy(() -> SchemaMigration.verify("game-x", down, List.of(registry)))
                .isInstanceOf(IllegalStateException.class).hasCauseInstanceOf(SQLException.class);

        FakeDatabase database = new FakeDatabase(false, registry);
        migrate(database);
        assertThatThrownBy(() -> SchemaMigration.verify("game-x", source(database), List.of(registry), connection -> {
            throw new SQLException("别的服务的表不对");
        })).isInstanceOf(IllegalStateException.class).cause().hasMessage("别的服务的表不对");
        assertThat(SchemaMigration.VERIFY_TIMEOUT).isEqualTo(Duration.ofSeconds(30));
    }
}
