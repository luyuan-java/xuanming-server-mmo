package com.game.data.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.data.tools.WriterTableGrants.Account;
import com.game.data.tools.WriterTableGrants.Held;
import com.game.data.tools.WriterTableGrants.Privilege;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** 逐表授权：闸门能不能拦住写者，全看运行账号在闸门表上有没有写权限。 */
class WriterTableGrantsTest {

    private static final Account LOGIN_0 = new Account("game_login_0", "%");
    private static final Account LOGIN_1 = new Account("game_login_1", "%");
    private static final Account REGISTRAR = new Account("game_op", "%");
    private static final Account MAINTENANCE = new Account("game_maint", "%");
    private static final Account REPAIR = new Account("game_repair", "%");
    private static final WriterTableGrants GRANTS = new WriterTableGrants("game", List.of(LOGIN_0, LOGIN_1), REGISTRAR, MAINTENANCE, REPAIR);
    /** 闸门、合服映射与历史。 */
    private static final List<String> GATE_AND_MERGE_TABLES = List.of("route_meta", "writer_registry", "writer_slot", "writer_lifecycle_receipt",
            "sql_writer_drain_run", "sql_writer_freeze_ticket", "sql_writer_maintenance_receipt", "zone_merged_into", "zone_merge_history");

    @Test
    void runtimeAccountsCanOnlyReadTheGateAndMergeTables() {
        for (String table : GATE_AND_MERGE_TABLES) {
            assertThat(GRANTS.wanted(table).get(LOGIN_0)).as(table).containsExactly(Privilege.SELECT);
        }
        assertThat(GRANTS.wanted("maintenance_recovery_target").get(LOGIN_0)).as("the marker that authorizes a recovery").containsExactly(Privilege.SELECT);
        assertThat(GRANTS.wanted("player").get(LOGIN_0)).containsExactlyInAnyOrder(Privilege.values());
        assertThat(GRANTS.wanted("player")).as("the registrar never touches business tables").doesNotContainKey(REGISTRAR);
    }

    @Test
    void theRepairAccountReadsEverythingAndWritesOnlyWhatTheToolsWrite() {
        for (String table : GATE_AND_MERGE_TABLES) {
            assertThat(GRANTS.wanted(table).get(REPAIR)).as(table + ": it must not be able to lift a write freeze").containsExactly(Privilege.SELECT);
        }
        assertThat(GRANTS.wanted("mail").get(REPAIR)).as("no tool writes it").containsExactly(Privilege.SELECT);
        assertThat(GRANTS.wanted("player").get(REPAIR)).containsExactlyInAnyOrder(Privilege.SELECT, Privilege.UPDATE);
        assertThat(WriterTableGrants.REPAIR.values()).as("the evidence is always read first").allSatisfy(wanted ->
                assertThat(wanted).contains(Privilege.SELECT).hasSizeGreaterThan(1));
    }

    /** 表名写错一个字，授权悄悄落空，要等到真去修的那天才发现。 */
    @Test
    void everyTableTheRepairAccountWritesIsReallyDeclared() throws Exception {
        StringBuilder declarations = new StringBuilder();
        try (var modules = Files.newDirectoryStream(Path.of(".."), "game-*")) {
            for (Path module : modules) {
                if (Files.isDirectory(module.resolve("src/main")) && !module.endsWith("game-proto")) {
                    try (var files = Files.walk(module.resolve("src/main"))) {
                        for (Path file : files.filter(path -> path.toString().endsWith(".sql") || path.toString().endsWith("_tables.proto")).toList()) {
                            declarations.append(Files.readString(file));
                        }
                    }
                }
            }
        }
        assertThat(WriterTableGrants.REPAIR.keySet()).allSatisfy(table -> assertThat(declarations.toString())
                .containsPattern("CREATE TABLE IF NOT EXISTS " + table + " |\\(proto2mysql\\.table_name\\) = \"" + table + "\""));
    }

    @Test
    void historyIsAppendOnlyForEveryone() {
        assertThat(GRANTS.wanted("zone_merge_history").get(MAINTENANCE)).containsExactlyInAnyOrder(Privilege.SELECT, Privilege.INSERT);
        assertThat(GRANTS.wanted("player").get(MAINTENANCE)).as("a merge only records the mapping").containsExactly(Privilege.SELECT);
        assertThat(GRANTS.wanted("writer_lifecycle_receipt").values()).allSatisfy(privileges ->
                assertThat(privileges).doesNotContain(Privilege.UPDATE, Privilege.DELETE));
        assertThat(GRANTS.wanted("writer_registry").values()).allSatisfy(privileges -> assertThat(privileges).doesNotContain(Privilege.DELETE));
    }

    @Test
    void onlyMissingPrivilegesAreGrantedAndEqualGapsShareOneStatement() {
        Map<Held, Set<Privilege>> held = Map.of(new Held(MAINTENANCE, "mail"), EnumSet.of(Privilege.SELECT),
                new Held(REPAIR, "mail"), EnumSet.of(Privilege.SELECT));
        assertThat(GRANTS.statements(List.of("mail"), held))
                .containsExactly("GRANT SELECT,INSERT,UPDATE,DELETE ON `game`.`mail` TO 'game_login_0'@'%','game_login_1'@'%'");

        held = Map.of(new Held(MAINTENANCE, "mail"), EnumSet.of(Privilege.SELECT), new Held(REPAIR, "mail"), EnumSet.of(Privilege.SELECT),
                new Held(LOGIN_0, "mail"), EnumSet.allOf(Privilege.class), new Held(LOGIN_1, "mail"), EnumSet.of(Privilege.SELECT));
        assertThat(GRANTS.statements(List.of("mail"), held))
                .containsExactly("GRANT INSERT,UPDATE,DELETE ON `game`.`mail` TO 'game_login_1'@'%'");
    }

    @Test
    void everySlotAccountIsCreatedAndItsPasswordAligned() {
        Map<Account, String> passwords = new LinkedHashMap<>();
        passwords.put(LOGIN_0, "a".repeat(32));
        passwords.put(LOGIN_1, "B-_9".repeat(8));
        String accounts = "'game_login_0'@'%' IDENTIFIED BY '" + "a".repeat(32) + "','game_login_1'@'%' IDENTIFIED BY '" + "B-_9".repeat(8) + "'";
        assertThat(WriterTableGrants.accountStatements(passwords))
                .containsExactly("CREATE USER IF NOT EXISTS " + accounts, "ALTER USER " + accounts);
        for (String unusable : List.of("short", "a".repeat(31) + "'", "a".repeat(32) + "\\", "a".repeat(129))) {
            assertThatThrownBy(() -> WriterTableGrants.accountStatements(Map.of(LOGIN_0, unusable)))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("game_login_0").hasMessageNotContaining(unusable);
        }
    }

    @Test
    void accountsMustBeDistinctAndSafeToQuote() {
        assertThatThrownBy(() -> new WriterTableGrants("game", List.of(LOGIN_0, LOGIN_0), REGISTRAR, MAINTENANCE, REPAIR))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WriterTableGrants("game", List.of(LOGIN_0), LOGIN_0, MAINTENANCE, REPAIR))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WriterTableGrants("game", List.of(LOGIN_0), REGISTRAR, MAINTENANCE, MAINTENANCE))
                .isInstanceOf(IllegalArgumentException.class);
        for (String principal : List.of("no-host", "a'b@%", "a@%'", "@%", "a@")) {
            assertThatThrownBy(() -> Account.parse(principal)).as(principal).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(Account.parse("game_login_0@10.0.%")).isEqualTo(new Account("game_login_0", "10.0.%"));
    }
}
