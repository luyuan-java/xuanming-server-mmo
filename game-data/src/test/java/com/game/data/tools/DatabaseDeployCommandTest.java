package com.game.data.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.game.common.player.RouteAuthorityInitializer;
import com.game.data.tools.SqlWriterSlotRegistrar.SlotRoster;
import com.game.player.store.state.SqlWriterBootGrant;
import com.google.protobuf.ByteString;
import com.google.protobuf.util.JsonFormat;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 部署命令行：参数、槽位登记的重放与换代、逐个工作负载收尾、库收得下最大的存档、已备好的库不重建。 */
class DatabaseDeployCommandTest {

    private static final String SHA = "ab".repeat(32);
    private static final SlotRoster LOGIN = new SlotRoster("game-login", List.of("game_login_0@%", "game_login_1@%"));
    private static final SlotRoster MAIL = new SlotRoster("game-mail", List.of("game_mail_0@%"));

    @TempDir
    Path directory;

    @Test
    void wrongUsageExitsWithTwoBeforeTouchingAnything() {
        assertThat(run()).isEqualTo(2);
        assertThat(run("migrate-everything")).isEqualTo(2);
        assertThat(run("retire-removed-slots")).isEqualTo(2);
        assertThat(run("retire-removed-slots", "--rosters")).isEqualTo(2);
        assertThat(run("retire-removed-slots", "--rosters", "a", "--rosters", "b")).isEqualTo(2);
        assertThat(run("retire-removed-slots", "--rosters", "a", "--mode", "x")).isEqualTo(2);
        assertThat(run("prepare-database")).as("no database settings in the environment").isEqualTo(2);
    }

    @Test
    void aDigestLeftAtItsPlaceholderStopsTheReleaseBeforeTheDatabaseIsOpened() {
        for (String digest : List.of("0".repeat(64), "not-a-digest")) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            PrintStream print = new PrintStream(output, true, StandardCharsets.UTF_8);
            assertThat(DatabaseDeployCommand.run(new String[] {"prepare-database"}, Map.of("GAME_NAMESPACE", "game",
                    "MMORPG_SQL_PHYSICAL_AUTHORITY_SHA256", SHA, "MMORPG_SQL_LOCK_QUALIFICATION_SHA256", digest), print, print)).isEqualTo(2);
            assertThat(output.toString(StandardCharsets.UTF_8)).contains("MMORPG_SQL_LOCK_QUALIFICATION_SHA256 must be");
        }
    }

    @Test
    void aRosterShorterThanTheReplicaCeilingStopsTheRelease() {
        DatabaseDeployCommand.requireEnoughSlots(List.of(LOGIN, MAIL), "game-login=2,game-mail=1");
        for (String replicas : List.of("game-login=3,game-mail=1", "game-login=2", "game-login=2,game-mail=1,game-rank=1",
                "game-login=0,game-mail=1", "game-login,game-mail=1", "game-login=2,game-login=2,game-mail=1")) {
            assertThatThrownBy(() -> DatabaseDeployCommand.requireEnoughSlots(List.of(LOGIN, MAIL), replicas)).as(replicas)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> DatabaseDeployCommand.requireEnoughSlots(List.of(LOGIN, new SlotRoster("game-mail", LOGIN.slotPrincipals())),
                "game-login=2,game-mail=2")).as("one account in two workloads").isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rosterFilesAreCheckedAndNeverQuotedInErrors() throws IOException {
        Path good = Files.writeString(directory.resolve("good.json"), "{\"workload\":\"game-login\",\"principals\":[\"game_login_0@%\"]}");
        assertThat(DatabaseDeployCommand.roster(good)).isEqualTo(new SlotRoster("game-login", List.of("game_login_0@%")));
        Path broken = Files.writeString(directory.resolve("broken.json"), "[\"do-not-print-me\"");
        assertThatThrownBy(() -> DatabaseDeployCommand.roster(broken)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("broken.json").hasMessageNotContaining("do-not-print-me").hasNoCause();
        Path noHost = Files.writeString(directory.resolve("nohost.json"), "{\"workload\":\"game-login\",\"principals\":[\"game_login_0\"]}");
        assertThatThrownBy(() -> DatabaseDeployCommand.roster(noHost)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void passwordsMustMatchTheRosterSlotForSlot() throws IOException {
        Path file = Files.writeString(directory.resolve("game-login.json"), "[\"first\",\"second\"]");
        assertThat(DatabaseDeployCommand.passwords(file, LOGIN)).containsExactly("first", "second");
        assertThatThrownBy(() -> DatabaseDeployCommand.passwords(file, MAIL)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("game-mail").hasMessageNotContaining("first");
    }

    @Test
    void rerunInTheSamePodReplaysAndANewPodTakesTheSlotOver() throws Exception {
        try (Connection connection = preparedDatabase()) {
            byte[] first = register(connection, "game-login-1", "pod-uid-1", "first.pb");
            assertThat(register(connection, "game-login-1", "pod-uid-1", "first.pb")).as("same pod, same boot record").isEqualTo(first);
            assertThat(WriterSlotRows.activeWriters(connection, "game")).isEqualTo(1);

            SqlWriterBootGrant grant = grant(first);
            assertThat(grant.getSqlPrincipal()).isEqualTo(ByteString.copyFromUtf8("game_login_1@%"));
            assertThat(grant.getDeploymentId()).isEqualTo("pod-uid-1");
            assertThat(grant.getLockPrimitive()).isEqualTo(SqlWriterBootGrant.LockPrimitive.SELECT_ONLY);
            assertThat(grant.getProtectedSchemasList()).containsExactly("game");

            SqlWriterBootGrant replacement = grant(register(connection, "game-login-1", "pod-uid-2", "second.pb"));
            assertThat(replacement.getWriterKey()).isNotEqualTo(grant.getWriterKey());
            assertThat(WriterSlotRows.activeWriters(connection, "game")).as("the previous generation ended").isEqualTo(1);
        }
    }

    @Test
    void aPodOfAnotherWorkloadOrBeyondTheRosterGetsNoSlot() throws Exception {
        try (Connection connection = preparedDatabase()) {
            for (String pod : List.of("game-mail-0", "x-game-login-0", "game-login-2", "game-login")) {
                assertThatThrownBy(() -> register(connection, pod, "pod-uid", pod + ".pb")).as(pod).isInstanceOf(IllegalArgumentException.class);
            }
            assertThat(WriterSlotRows.activeWriters(connection, "game")).isZero();
        }
    }

    @Test
    void oneUnreadableWorkloadDoesNotStopTheOthers() throws Exception {
        try (Connection connection = preparedDatabase()) {
            register(connection, "game-login-1", "pod-uid-1", "login.pb");
            var mail = Map.of("POD_NAME", "game-mail-0", "MMORPG_SQL_DEPLOYMENT_ID", "pod-uid-3",
                    "MMORPG_SQL_PHYSICAL_AUTHORITY_SHA256", SHA, "MMORPG_SQL_LOCK_QUALIFICATION_SHA256", SHA);
            DatabaseDeployCommand.registerPodBoot(connection, "game", MAIL, mail, directory.resolve("mail.pb"), DatabaseDeployCommandTest::identity);
            var cluster = new SqlWriterSlotRetirer.ClusterObserver() {
                @Override
                public int desiredReplicas(String workload) throws IOException {
                    if (workload.equals("game-login")) {
                        throw new IOException("api server unavailable");
                    }
                    return 0;
                }

                @Override
                public boolean podExists(String workload, int ordinal) {
                    return false;
                }

                @Override
                public Optional<String> liveServiceAccountUid(String namespace, String account) {
                    return Optional.of("u-1");
                }
            };
            SqlWriterSlotCatalog catalog = new SqlWriterSlotCatalog("game");
            var retirer = new SqlWriterSlotRetirer("game-java", "game", List.of("game"), ByteString.copyFrom(new byte[32]));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            PrintStream print = new PrintStream(out, true, StandardCharsets.UTF_8);
            assertThat(DatabaseDeployCommand.retireRemovedSlots(connection, catalog, retirer, List.of(LOGIN, MAIL), cluster, print, print)).isFalse();
            assertThat(out.toString(StandardCharsets.UTF_8)).contains("workload=game-login failed: api server unavailable")
                    .contains("workload=game-mail retired=1 pending=0");
            assertThat(WriterSlotRows.activeWriters(connection, "game")).as("only the login slot is left").isEqualTo(1);
        }
    }

    @Test
    void aDatabaseThatCannotHoldTheLargestPlayerSaveIsRefused() throws Exception {
        DatabaseDeployCommand.requireLargeRows(rowLimit("33554432", null));
        DatabaseDeployCommand.requireLargeRows(rowLimit("0", "{\"performance\":{\"txn-entry-size-limit\":33554432}}"));
        for (Connection small : List.of(rowLimit("6291456", null), rowLimit("0", "{\"performance\":{\"txn-entry-size-limit\":6291456}}"),
                rowLimit("0", "{}"))) {
            assertThatThrownBy(() -> DatabaseDeployCommand.requireLargeRows(small)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("raft-entry-max-size");
        }
    }

    /** H2 没有这两个变量，只好造一个连接。{@code variable} 为 0 时看配置文件里的值。 */
    private static Connection rowLimit(String variable, String config) throws SQLException {
        Connection connection = mock(Connection.class, RETURNS_DEEP_STUBS);
        when(connection.createStatement().executeQuery("SELECT @@global.tidb_txn_entry_size_limit").getString(1)).thenReturn(variable);
        when(connection.createStatement().executeQuery("SELECT @@tidb_config").getString(1)).thenReturn(config);
        return connection;
    }

    @Test
    void onlyAnEmptyDatabaseIsEverCreated() throws Exception {
        try (Connection connection = preparedDatabase()) {
            assertThat(DatabaseDeployCommand.prepareDatabase(connection, "game", "SA")).isFalse();
        }
        try (Connection connection = h2()) {
            connection.createStatement().execute("CREATE TABLE leftover(id INT PRIMARY KEY)");
            assertThatThrownBy(() -> DatabaseDeployCommand.prepareDatabase(connection, "game", "SA"))
                    .isInstanceOf(SQLException.class).hasMessageContaining("only an empty database");
        }
    }

    @Test
    void thePackagedPlayerSchemaIsAcceptedAsIs() throws Exception {
        assertThat(InitializeRouteAuthority.ddlStatements(resource("/db/game-player-schema.sql")))
                .isNotEmpty().allSatisfy(sql -> assertThat(sql).startsWith("CREATE TABLE"));
        assertThatThrownBy(() -> InitializeRouteAuthority.ddlStatements("CREATE TABLE other.t(id INT) COMMENT='a.b';")).isInstanceOf(SQLException.class);
    }

    private static int run(String... args) {
        PrintStream discard = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        return DatabaseDeployCommand.run(args, Map.of("GAME_NAMESPACE", "game"), discard, discard);
    }

    private byte[] register(Connection connection, String pod, String podUid, String bootRecord) throws Exception {
        return DatabaseDeployCommand.registerPodBoot(connection, "game", LOGIN, Map.of("POD_NAME", pod, "MMORPG_SQL_DEPLOYMENT_ID", podUid,
                "MMORPG_SQL_PHYSICAL_AUTHORITY_SHA256", SHA, "MMORPG_SQL_LOCK_QUALIFICATION_SHA256", SHA),
                directory.resolve(bootRecord), DatabaseDeployCommandTest::identity);
    }

    private static String identity() {
        return "k8s-sa:game-java/game-sql-writer/u-1";
    }

    private static SqlWriterBootGrant grant(byte[] encoded) throws Exception {
        SqlWriterBootGrant.Builder grant = SqlWriterBootGrant.newBuilder();
        JsonFormat.parser().merge(new String(encoded, StandardCharsets.UTF_8), grant);
        return grant.build();
    }

    /** 用正式建表脚本建闸门表（H2 忽略 TiDB 注释），再走正式初始化。 */
    private static Connection preparedDatabase() throws Exception {
        Connection connection = h2();
        try (var statement = connection.createStatement()) {
            for (String sql : resource("/db/game-route-authority-schema.sql").replaceAll("(?i)ENGINE\\s*=\\s*InnoDB[^;]*", "").split(";")) {
                if (!sql.isBlank()) {
                    statement.execute(sql);
                }
            }
            statement.execute("CREATE TABLE player(player_id BIGINT PRIMARY KEY, zone_id BIGINT NOT NULL)");
        }
        RouteAuthorityInitializer.initialize(connection, UUID.randomUUID().toString(), principal(connection));
        return connection;
    }

    private static Connection h2() throws SQLException {
        return DriverManager.getConnection("jdbc:h2:mem:deploy_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;"
                + "INIT=CREATE SCHEMA IF NOT EXISTS game\\;SET SCHEMA game", "sa", "");
    }

    private static String principal(Connection connection) throws SQLException {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery("SELECT CURRENT_USER()")) {
            rows.next();
            return rows.getString(1);
        }
    }

    private static String resource(String name) throws IOException {
        try (InputStream in = DatabaseDeployCommandTest.class.getResourceAsStream(name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
