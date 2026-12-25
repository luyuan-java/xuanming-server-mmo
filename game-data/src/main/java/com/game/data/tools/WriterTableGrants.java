package com.game.data.tools;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 四种库账号对每张表各有什么权限——全仓唯一一份，由部署命令行在每次迁移之后逐表授予；运行账号本身也在这里建。
 *
 * <ul>
 *   <li><b>运行账号</b>（每个写者槽位一个）：业务表增删改查；闸门表、合服映射与历史只读——写闸门拦的就是它，它自己不能改闸门；</li>
 *   <li><b>登记账号</b>：只碰写者登记用到的六张闸门表；</li>
 *   <li><b>维护账号</b>：排空、冻结、合服；合服历史只能增、不能改也不能删；</li>
 *   <li><b>修复账号</b>：人工修复工具共用一个，全部表可读，只能写那几个工具真会写的表。</li>
 * </ul>
 *
 * <p>逐表授而不授整库：整库授权会把闸门表一起放开，TiDB 又不能在整库授权里挖掉几张表。{@code SELECT … FOR UPDATE} 在 TiDB 上只要
 * SELECT，所以运行账号锁闸门行不需要写权限（锁原语 {@code SELECT_ONLY}）。
 */
final class WriterTableGrants {

    enum Privilege { SELECT, INSERT, UPDATE, DELETE }

    /** 库账号 {@code user@host}；两段都限定字符集，可以直接放进引号里。 */
    record Account(String user, String host) {
        Account {
            if (user == null || !user.matches("[A-Za-z0-9_-]{1,32}") || host == null || !host.matches("[A-Za-z0-9_.%:-]{1,255}")) {
                throw new IllegalArgumentException("not a valid SQL account: " + user + "@" + host);
            }
        }

        static Account parse(String principal) {
            int at = principal == null ? -1 : principal.lastIndexOf('@');
            if (at < 0) {
                throw new IllegalArgumentException("SQL principal must be user@host: " + principal);
            }
            return new Account(principal.substring(0, at), principal.substring(at + 1));
        }

        private String quoted() {
            return "'" + user + "'@'" + host + "'";
        }
    }

    record Held(Account account, String table) {
    }

    /** 运行账号只读的表：闸门、合服映射与历史。 */
    private static final Set<String> READ_ONLY = Set.of("route_meta", "writer_registry", "writer_slot", "writer_lifecycle_receipt",
            "sql_writer_drain_run", "sql_writer_freeze_ticket", "sql_writer_maintenance_receipt",
            "zone_merged_into", "zone_merge_history");

    private static final Map<String, Set<Privilege>> REGISTRAR = Map.of(
            "route_meta", EnumSet.of(Privilege.SELECT, Privilege.UPDATE),
            "writer_registry", EnumSet.of(Privilege.SELECT, Privilege.INSERT, Privilege.UPDATE),
            "writer_slot", EnumSet.of(Privilege.SELECT, Privilege.INSERT, Privilege.DELETE),
            "writer_lifecycle_receipt", EnumSet.of(Privilege.SELECT, Privilege.INSERT),
            "sql_writer_drain_run", EnumSet.of(Privilege.SELECT),
            "sql_writer_maintenance_receipt", EnumSet.of(Privilege.SELECT));

    /** 除此之外维护账号对其余表一律只读：合服只写映射与历史，不碰业务表。 */
    private static final Map<String, Set<Privilege>> MAINTENANCE = Map.ofEntries(
            Map.entry("route_meta", EnumSet.of(Privilege.SELECT, Privilege.UPDATE)),
            Map.entry("writer_registry", EnumSet.of(Privilege.SELECT, Privilege.UPDATE)),
            Map.entry("writer_slot", EnumSet.of(Privilege.SELECT, Privilege.UPDATE, Privilege.DELETE)),
            Map.entry("writer_lifecycle_receipt", EnumSet.of(Privilege.SELECT, Privilege.INSERT)),
            Map.entry("sql_writer_drain_run", EnumSet.of(Privilege.SELECT, Privilege.INSERT, Privilege.UPDATE)),
            Map.entry("sql_writer_freeze_ticket", EnumSet.of(Privilege.SELECT, Privilege.INSERT, Privilege.UPDATE)),
            Map.entry("sql_writer_maintenance_receipt", EnumSet.of(Privilege.SELECT, Privilege.INSERT)),
            Map.entry("zone_merged_into", EnumSet.of(Privilege.SELECT, Privilege.INSERT, Privilege.DELETE)),
            Map.entry("zone_merge_history", EnumSet.of(Privilege.SELECT, Privilege.INSERT)));

    /**
     * 修复账号除只读以外能做的，照着各个工具真会执行的语句列；其余表一律只读。写闸门 {@code route_meta} 也只读：能改它的话，冻结写入就拦不住这个账号。
     * 玩家表没有新增：把线上玩家导入成本机角色的工具只许写本机。
     */
    static final Map<String, Set<Privilege>> REPAIR = Map.ofEntries(
            // 开通口令账号、补口令哈希：com.game.login.tools.PasswordAdmin
            Map.entry("account", EnumSet.of(Privilege.SELECT, Privilege.INSERT, Privilege.UPDATE)),
            // 终结卡死的帮会资产指令：com.game.guild.asset.fix.AssetOpFixMain
            Map.entry("guild_asset_op", EnumSet.of(Privilege.SELECT, Privilege.UPDATE)),
            Map.entry("guild", EnumSet.of(Privilege.SELECT, Privilege.UPDATE)),
            Map.entry("guild_member", EnumSet.of(Privilege.SELECT, Privilege.UPDATE)),
            Map.entry("guild_war_bounty", EnumSet.of(Privilege.SELECT, Privilege.UPDATE)),
            Map.entry("guild_daily_counter", EnumSet.of(Privilege.SELECT, Privilege.UPDATE)),
            Map.entry("guild_emblem_refund_owed", EnumSet.of(Privilege.SELECT, Privilege.INSERT)),
            // 终结卡死的交易资产指令：com.game.trade.commerce.TradeAssetOpFixMain
            Map.entry("trade_asset_op", EnumSet.of(Privilege.SELECT, Privilege.UPDATE)),
            Map.entry("trade_commerce", EnumSet.of(Privilege.SELECT, Privilege.UPDATE)),
            // 退休旧的入场登记：com.game.data.tools.playerbundle.RecoverTradeAdmission
            Map.entry("player", EnumSet.of(Privilege.SELECT, Privilege.UPDATE)),
            Map.entry("player_final_save", EnumSet.of(Privilege.SELECT, Privilege.DELETE)),
            Map.entry("player_trade_drain", EnumSet.of(Privilege.SELECT, Privilege.INSERT, Privilege.UPDATE)),
            Map.entry("player_trade_admission_recovery", EnumSet.of(Privilege.SELECT, Privilege.INSERT)));

    /** 运维要恢复旧入场时才手工建的标记表，平时没有；运行账号对它也只读，写得了它就能自己放行自己。 */
    private static final String RECOVERY_TARGET = "maintenance_recovery_target";

    private final String schema;
    private final List<Account> runtime;
    private final Account registrar;
    private final Account maintenance;
    private final Account repair;

    WriterTableGrants(String schema, List<Account> runtime, Account registrar, Account maintenance, Account repair) {
        if (!schema.matches("[a-z][a-z0-9_]{0,63}")) {
            throw new IllegalArgumentException("not a valid database name: " + schema);
        }
        Set<Account> distinct = new HashSet<>(runtime);
        if (distinct.size() != runtime.size() || !distinct.add(registrar) || !distinct.add(maintenance) || !distinct.add(repair)) {
            throw new IllegalArgumentException("every writer slot, the registrar, the maintenance and the repair role need their own SQL account");
        }
        this.schema = schema;
        this.runtime = List.copyOf(runtime);
        this.registrar = registrar;
        this.maintenance = maintenance;
        this.repair = repair;
    }

    /** 建好每个槽位的账号，口令一律对齐到部署方给的那一份；口令没换时重设一遍不影响已有连接。 */
    static List<String> accountStatements(Map<Account, String> passwords) {
        List<String> accounts = new ArrayList<>();
        passwords.forEach((account, password) -> {
            if (!password.matches("[A-Za-z0-9_-]{32,128}")) { // 口令要放进引号里：限定字符集，不做转义
                throw new IllegalArgumentException("the password of " + account.user() + " must be 32 to 128 letters, digits, '-' or '_'");
            }
            accounts.add(account.quoted() + " IDENTIFIED BY '" + password + "'");
        });
        return List.of("CREATE USER IF NOT EXISTS " + String.join(",", accounts), "ALTER USER " + String.join(",", accounts));
    }

    static void execute(Connection connection, List<String> statements) throws SQLException {
        for (String sql : statements) {
            try (var statement = connection.createStatement()) {
                statement.setQueryTimeout(30);
                statement.execute(sql);
            }
        }
    }

    /** 补齐缺的授权；已经有的不再发，所以没有新表、新账号时一条语句都没有。 @return 发出的语句数 */
    int apply(Connection connection) throws SQLException {
        List<String> tables = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT table_name FROM information_schema.tables WHERE table_schema=? AND table_type='BASE TABLE' ORDER BY table_name")) {
            query.setString(1, schema);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    tables.add(rows.getString(1));
                }
            }
        }
        if (!tables.containsAll(READ_ONLY)) {
            Set<String> absent = new TreeSet<>(READ_ONLY);
            tables.forEach(absent::remove);
            throw new SQLException("tables are missing, run the migrations first: " + absent);
        }
        Map<Held, Set<Privilege>> held = new HashMap<>();
        try (PreparedStatement query = connection.prepareStatement("SELECT User,Host,Table_name,Table_priv FROM mysql.tables_priv WHERE Db=?")) {
            query.setString(1, schema);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    Account account;
                    try {
                        account = new Account(rows.getString(1), rows.getString(2));
                    } catch (IllegalArgumentException someoneElse) {
                        continue;
                    }
                    held.put(new Held(account, rows.getString(3)), privileges(rows.getString(4)));
                }
            }
        }
        List<String> statements = statements(tables, held);
        execute(connection, statements);
        return statements.size();
    }

    /** @param held 库里已有的授权 */
    List<String> statements(Collection<String> tables, Map<Held, Set<Privilege>> held) {
        List<String> out = new ArrayList<>();
        for (String table : tables) {
            if (!table.matches("[A-Za-z0-9_]{1,64}")) {
                throw new IllegalArgumentException("not a valid table name: " + table);
            }
            // 缺同一组权限的账号并进一条语句：槽位一多，逐个账号发会有上万条
            Map<Set<Privilege>, List<Account>> missing = new LinkedHashMap<>();
            wanted(table).forEach((account, wanted) -> {
                Set<Privilege> lacking = EnumSet.copyOf(wanted);
                lacking.removeAll(held.getOrDefault(new Held(account, table), Set.of()));
                if (!lacking.isEmpty()) {
                    missing.computeIfAbsent(lacking, ignored -> new ArrayList<>()).add(account);
                }
            });
            missing.forEach((lacking, accounts) -> out.add("GRANT " + String.join(",", lacking.stream().map(Enum::name).toList())
                    + " ON `" + schema + "`.`" + table + "` TO " + String.join(",", accounts.stream().map(Account::quoted).toList())));
        }
        return out;
    }

    /** 目标：这张表上每个账号应有的权限（没有任何权限的不列）。 */
    Map<Account, Set<Privilege>> wanted(String table) {
        Map<Account, Set<Privilege>> wanted = new LinkedHashMap<>();
        Set<Privilege> business = READ_ONLY.contains(table) || table.equals(RECOVERY_TARGET)
                ? EnumSet.of(Privilege.SELECT) : EnumSet.allOf(Privilege.class);
        runtime.forEach(account -> wanted.put(account, business));
        if (REGISTRAR.containsKey(table)) {
            wanted.put(registrar, REGISTRAR.get(table));
        }
        wanted.put(maintenance, MAINTENANCE.getOrDefault(table, EnumSet.of(Privilege.SELECT)));
        wanted.put(repair, REPAIR.getOrDefault(table, EnumSet.of(Privilege.SELECT)));
        return wanted;
    }

    /** {@code mysql.tables_priv.Table_priv} 是 SET 列，读出来是 {@code Select,Insert,…}；不认识的权限不关心。 */
    private static Set<Privilege> privileges(String set) {
        Set<Privilege> out = EnumSet.noneOf(Privilege.class);
        for (String name : (set == null ? "" : set).toUpperCase(Locale.ROOT).split(",")) {
            for (Privilege privilege : Privilege.values()) {
                if (privilege.name().equals(name.strip())) {
                    out.add(privilege);
                }
            }
        }
        return out;
    }
}
