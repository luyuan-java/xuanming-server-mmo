package com.game.guild.store;

import static org.assertj.core.api.Assertions.assertThat;

import com.alibaba.druid.pool.DruidDataSource;
import com.game.common.sql.testing.AuthoritySqlFixture;
import com.game.discovery.sql.AuthorityDataSourcePolicy;
import com.game.discovery.sql.StrongTiDbConnectionPolicy;
import com.game.common.GameNamespace;
import com.game.common.deadline.Deadline;
import com.game.guild.rules.GuildReject;
import com.game.guild.rules.GuildRoles;
import com.game.guild.rules.GuildTableRules.ApplicationRules;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 真 MySQL 测试的公共夹具（缺省跳过：{@code -Dgame.it.mysql=jdbc:mysql://127.0.0.1:3306}，口令取环境变量 GAME_MYSQL_PASSWORD）。
 *
 * <p>每个测试类建一个一次性库 {@code game_guild_it_<随机>}（全部表（含 4.5 资产三表）按 {@link GuildTables#registry} 建，再走一遍与生产相同的只读核对），结束时删掉；
 * 绝不碰 game。连接串与生产同口径：会话级 READ COMMITTED、{@code innodb_lock_wait_timeout=1}、{@code useAffectedRows=true}
 * （不这样开池就等于在验一个与线上不同的数据库会话，基线 guild_repo_zone_test.go:42-46 同理）。每个用例前清空全部表并按启动顺序
 * 重建哨兵行（{@link GuildStartupChecks#ensureGlobalInsertGuard}）。4.5 起是 public：asset 包的真库用例也用它（经济夹具见 {@link EconomyFixtures}）。
 *
 * <p>夹具行（seedXxx）直接用 SQL 造，刻意绕开被测方法：建帮 / 申请自带一整套前置（建状态行、清申请），用它们造夹具会让
 * 「被测的那一步失败」与「夹具没造出来」混在一起。时间一律用 {@link #NOW} 显式传入，过期与否由入参决定。
 */
public final class GuildMysqlFixture implements AutoCloseable {

    public static final String BASE_URL = System.getProperty("game.it.mysql");
    public static final String USER = System.getProperty("game.it.mysql.user", "root");
    public static final String PASSWORD = System.getenv().getOrDefault("GAME_MYSQL_PASSWORD", "");
    public static final String PARAMS = "?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=utf8&useAffectedRows=true"
            + "&sessionVariables=transaction_isolation='READ-COMMITTED',sql_mode='STRICT_TRANS_TABLES',innodb_lock_wait_timeout=1";

    /** 所有用例的「当前时刻」（基线 testNowMs）。 */
    public static final long NOW = 1_700_000_000_000L;
    /** GuildRule.application_expire_hours = 72。 */
    public static final long TTL = 72L * 3_600_000L;
    /** MaxPerGuild 压到 2：队列上限的用例只需要 3 个申请人（基线 testRules）。 */
    public static final ApplicationRules RULES = new ApplicationRules(TTL, 3, 2);

    /** 测试钩子用的闸门表：解散的「提前截止」位置点锁它的 1 号行，占锁事务持有它就能把解散停在那一步。 */
    public static final String GATE_TABLE = "guild_it_gate";

    public final String database;
    public final DruidDataSource dataSource;
    private final AuthoritySqlFixture authority;
    private GuildLockWaitObserver lockWaitObserver;

    private GuildMysqlFixture(String database, DruidDataSource dataSource,AuthoritySqlFixture authority) {
        this.authority=authority;
        this.database = database;
        this.dataSource = dataSource;
    }

    public static GuildMysqlFixture create() throws SQLException {
        try{
            var options=AuthoritySqlFixture.Options.fromEnvironment(BASE_URL,USER,PASSWORD,"game_guild",!Boolean.getBoolean("game.it.require-tidb"));
            var authority=AuthoritySqlFixture.prepare(options,(connection,principal)->{
                var tables = GuildTables.registry();
                tables.register(com.game.guild.activity.pb.ActivityProgressRow.getDefaultInstance());
                tables.initializeFresh(connection,principal);
                try(var sql=connection.createStatement()){sql.execute("CREATE TABLE player(player_id BIGINT UNSIGNED PRIMARY KEY,name VARCHAR(64) NOT NULL DEFAULT 'fixture',account VARCHAR(64) NOT NULL DEFAULT 'fixture-account',owner_revision BIGINT UNSIGNED NOT NULL DEFAULT 1,trade_listing_id BIGINT UNSIGNED NOT NULL DEFAULT 0,zone_id INT UNSIGNED NOT NULL DEFAULT 7)");sql.execute("CREATE TABLE "+GATE_TABLE+" (id INT NOT NULL PRIMARY KEY) ENGINE=InnoDB");sql.execute("INSERT INTO "+GATE_TABLE+" VALUES(1)");}
            });
            DruidDataSource ds=new DruidDataSource();
            try{ds.setUrl(authority.jdbcUrl(PARAMS));ds.setUsername(authority.normalUser());ds.setPassword(authority.normalPassword());ds.setMaxActive(96);ds.setMaxWait(10_000);ds.setDefaultTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                StrongTiDbConnectionPolicy.forGuild("guild-fixture",!options.allowMySql()).postProcessBeforeInitialization(ds,"guild-fixture");
                AuthorityDataSourcePolicy.protectDruid(ds,authority.writerBoot(),!options.allowMySql());
                com.game.pbmysql.SchemaMigration.verify("game-guild",ds,List.of(GuildTables.registry()));return new GuildMysqlFixture(authority.database(),ds,authority);
            }catch(Exception failure){ds.close();try{authority.close();}catch(Exception cleanup){failure.addSuppressed(cleanup);}throw failure;}
        }catch(SQLException failure){throw failure;}catch(Exception failure){throw new SQLException("隔离公会SQL夹具初始化失败",failure);}
    }

    @Override
    public void close() throws SQLException {
        try (AuthoritySqlFixture owned = authority; GuildLockWaitObserver observation = lockWaitObserver) {
            dataSource.close();
        }
    }

    /** 清空全部表（GuildTables.NAMES）、按启动顺序重建哨兵行（updated_ms = NOW）。 */
    public void reset() throws SQLException {
        // 这些正式 proto 表没有自增列；清空行即可恢复用例初态，无须每轮发 TiDB 结构变更。
        // 仍使用真实 owner 的 admin5 受限回调；期限与 UNKNOWN 门禁不放宽，失败不继续播种。
        try {
            authority.withOwnerSchema(connection -> {
                for (String table : GuildTables.NAMES) {
                    try (var sql = connection.createStatement()) {
                        sql.setQueryTimeout(5);
                        sql.executeUpdate("DELETE FROM `" + table + "`");
                    }
                }
                try (var sql = connection.createStatement()) {
                    sql.setQueryTimeout(5);
                    sql.executeUpdate("DELETE FROM guild_activity_progress");
                }
                return null;
            });
        } catch (SQLException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new SQLException("Guild fixture reset failed", failure);
        }
        startup(GuildTxListener.NONE).ensureGlobalInsertGuard(NOW, d());
        // 占锁编排之前开独立只读诊断连接；持锁区间绝不新借NORMAL连接。
        if (lockWaitObserver != null) lockWaitObserver.close();
        lockWaitObserver = new GuildLockWaitObserver(authority.schemaConnection(), database);
    }

    /** 仅供已发布夹具的元数据、死锁历史和 EXPLAIN 诊断；业务必须继续使用 dataSource。 */
    public javax.sql.DataSource schemaDataSource() {
        return authority.schemaDataSource();
    }

    public GuildTx tx(GuildTxListener listener) {
        return new GuildTx(dataSource::getConnection, 10, listener);
    }

    public JdbcGuildStore store(GuildTxListener listener, GuildTxHooks hooks) {
        // 旧帮会协议夹具只测 G/S/M/A；角色外部资格显式替身，不代表生产 player 锁验收。
        // 新 RoleMembershipInterlockMysqlTest 使用生产构造和真实 player 行锁验证接缝。
        return new JdbcGuildStore(tx(listener), hooks, (sql, player) -> true);
    }

    /** 仅供启动哨兵的既有等待回归：同一 normal 身份、writer boot 与 SQL 守卫，网络边界缩至 200 ms。 */
    public DruidDataSource guardShortSocketDataSource() throws SQLException {
        DruidDataSource source = new DruidDataSource();
        try {
            source.setUrl(authority.jdbcUrl(PARAMS + "&socketTimeout=200"));
            source.setUsername(authority.normalUser());
            source.setPassword(authority.normalPassword());
            source.setDefaultTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            StrongTiDbConnectionPolicy.forGuild("guild-fixture-short-socket",Boolean.getBoolean("game.it.require-tidb")).postProcessBeforeInitialization(source,"guild-fixture-short-socket");
            AuthorityDataSourcePolicy.protectDruid(source, authority.writerBoot(), Boolean.getBoolean("game.it.require-tidb"));
            return source;
        } catch (SQLException | RuntimeException failure) {
            source.close();
            throw failure;
        }
    }

    public GuildStartupChecks startup(GuildTxListener listener) {
        return new GuildStartupChecks(tx(listener), GameNamespace.of("game"));
    }

    /** 每次调用一个宽裕的请求预算（关心的是 SQL 行为，不是超时；子预算照样是 1500 / 2500）。 */
    public static Deadline d() {
        return Deadline.after(30_000);
    }

    // ================================================================ 夹具

    public void exec(String sql, Object... args) throws SQLException {
        try (Connection c = authority.schemaConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            ps.executeUpdate();
        }
    }

    public long count(String sql, Object... args) throws SQLException {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    public Long queryU64(String sql, Object... args) throws SQLException {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? GuildJdbc.u64(rs, 1) : null;
            }
        }
    }

    private static void bind(PreparedStatement ps, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            ps.setObject(i + 1, GuildJdbc.bindValue(args[i]));
        }
    }

    /**
     * 直接造一个帮会：帮主 + {@code roles} 里的成员（基线 seedManagedGuild）。名字 manage-guild-&lt;id&gt; 全小写 ASCII，
     * name_norm 与原串相同（与生产写入的值一致）。
     */
    public void seedGuild(long guildId, int zone, int level, int maxMembers, long leader, Map<Long, Integer> roles) throws SQLException {
        String name = "manage-guild-" + Long.toUnsignedString(guildId);
        exec("INSERT INTO guild (guild_id, name, name_norm, leader_id, level, announcement, create_time_ms, max_members,"
                + " zone_id, score, funds) VALUES (?, ?, ?, ?, ?, '', ?, ?, ?, 0, 0)",
                guildId, name, name, leader, level, NOW, maxMembers, zone);
        seedMember(guildId, leader, GuildRoles.LEADER);
        for (Map.Entry<Long, Integer> e : roles.entrySet()) {
            seedMember(guildId, e.getKey(), e.getValue());
        }
    }

    public void seedGuild(long guildId, int zone, int maxMembers, long leader) throws SQLException {
        seedGuild(guildId, zone, 1, maxMembers, leader, Map.of());
    }

    /** 只插一行帮会（不带成员），名字须已是规范形。 */
    public void seedNamedGuild(long guildId, long leader, String name, int zone) throws SQLException {
        assertThat(com.game.guild.rules.GuildNames.nameNorm(name)).as("夹具名字必须已是规范形").isEqualTo(name);
        exec("INSERT INTO guild (guild_id, name, name_norm, leader_id, level, announcement, create_time_ms, max_members,"
                + " zone_id, score, funds) VALUES (?, ?, ?, ?, 1, '', ?, 30, ?, 0, 0)", guildId, name, name, leader, NOW, zone);
    }

    public void seedMember(long guildId, long playerId, int role) throws SQLException {
        exec("INSERT INTO guild_member (guild_id, player_id, role, join_time_ms, last_active_ms, contribution_total,"
                + " contribution_balance) VALUES (?, ?, ?, ?, ?, 0, 0)", guildId, playerId, role, NOW, NOW);
    }

    public void seedApplication(long guildId, long playerId, long applyMs, long expireMs) throws SQLException {
        exec("INSERT INTO guild_application (guild_id, player_id, apply_ms, expire_ms) VALUES (?, ?, ?, ?)",
                guildId, playerId, applyMs, expireMs);
    }

    public void seedState(long... playerIds) throws SQLException {
        for (long p : playerIds) {
            exec("INSERT INTO guild_player_state (player_id, updated_ms) VALUES (?, ?)", p, NOW);
        }
    }

    public long playerApplications(long playerId) throws SQLException {
        return count("SELECT COUNT(*) FROM guild_application WHERE player_id = ?", playerId);
    }

    public long application(long guildId, long playerId) throws SQLException {
        return count("SELECT COUNT(*) FROM guild_application WHERE guild_id = ? AND player_id = ?", guildId, playerId);
    }

    public long liveApplications(long playerId, long now) throws SQLException {
        return count("SELECT COUNT(*) FROM guild_application WHERE player_id = ? AND expire_ms > ?", playerId, now);
    }

    public Long expireOf(long guildId, long playerId) throws SQLException {
        return queryU64("SELECT expire_ms FROM guild_application WHERE guild_id = ? AND player_id = ?", guildId, playerId);
    }

    /** 成员行的权威 role；没有成员行返回 null。 */
    public Integer roleOf(long guildId, long playerId) throws SQLException {
        Long role = queryU64("SELECT role FROM guild_member WHERE guild_id = ? AND player_id = ?", guildId, playerId);
        return role == null ? null : role.intValue();
    }

    public long memberships(long playerId) throws SQLException {
        return count("SELECT COUNT(*) FROM guild_member WHERE player_id = ?", playerId);
    }

    public long officers(long guildId) throws SQLException {
        return count("SELECT COUNT(*) FROM guild_member WHERE guild_id = ? AND role = ?", guildId, GuildRoles.OFFICER);
    }

    public Long leaderOf(long guildId) throws SQLException {
        return queryU64("SELECT leader_id FROM guild WHERE guild_id = ?", guildId);
    }

    public long guildRows(long guildId) throws SQLException {
        return count("SELECT COUNT(*) FROM guild WHERE guild_id = ?", guildId);
    }

    public long stateRows(long playerId) throws SQLException {
        return count("SELECT COUNT(*) FROM guild_player_state WHERE player_id = ?", playerId);
    }

    /** 开一个 RC 占锁事务（调用方提交 / 回滚并关闭连接）。 */
    public Connection begin() throws SQLException {
        Connection c = dataSource.getConnection();
        c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        c.setAutoCommit(false);
        return c;
    }

    public static void execOn(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            if (ps.execute()) {
                try (ResultSet rs = ps.getResultSet()) {
                    while (rs.next()) {
                        // 读完游标
                    }
                }
            }
        }
    }

    public static void finish(Connection c, boolean commit) throws SQLException {
        try (c) {
            if (commit) {
                c.commit();
            } else {
                c.rollback();
            }
            c.setAutoCommit(true);
        }
    }

    /**
     * 尽力观察本库锁等待；连接已在reset中准备，网络与SQL限时共用limitMillis。
     * 诊断不支持或超时只做剩余的有界等待，不能把它当已观察到TiDB锁等待的证明。
     * JDBC毫秒粒度、线程调度和关闭仍有实际开销；不声称硬实时的墙钟上限。
     */
    public void awaitLockWaits(int n, long limitMillis) {
        if (lockWaitObserver == null) throw new IllegalStateException("锁观察连接尚未在fixture reset中准备");
        lockWaitObserver.await(n, limitMillis);
    }

    public static void sleep(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    // ================================================================ 并发与结局

    /** 一路并发参与者的结局：拒绝原因（null = 成功）或异常。 */
    public record Result(GuildReject reject, Throwable error) {
        public boolean ok() {
            return reject == null && error == null;
        }

        @Override
        public String toString() {
            return error != null ? "error:" + error : reject == null ? "ok" : reject.name();
        }
    }

    public static GuildReject rejectOf(TxOutcome<?> outcome) {
        return outcome.rejection();
    }

    private static final ExecutorService POOL = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "guild-it");
        t.setDaemon(true);
        return t;
    });

    /** 后台跑一路（结果从返回的 future 取）。 */
    public static CompletableFuture<Result> async(Callable<TxOutcome<?>> call) {
        return CompletableFuture.supplyAsync(() -> run(call), POOL);
    }

    /** 同时放行若干路（统一闸门，尽量落在同一时刻），返回与入参一一对应的结局。 */
    @SafeVarargs
    public static List<Result> concurrently(Callable<TxOutcome<?>>... calls) {
        CountDownLatch start = new CountDownLatch(1);
        List<CompletableFuture<Result>> futures = new ArrayList<>();
        for (Callable<TxOutcome<?>> call : calls) {
            futures.add(CompletableFuture.supplyAsync(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return run(call);
            }, POOL));
        }
        start.countDown();
        List<Result> out = new ArrayList<>();
        for (CompletableFuture<Result> f : futures) {
            out.add(f.join());
        }
        return out;
    }

    private static Result run(Callable<TxOutcome<?>> call) {
        try {
            return new Result(call.call().rejection(), null);
        } catch (Throwable t) {
            return new Result(null, t);
        }
    }

    public static long okCount(List<Result> results) {
        return results.stream().filter(Result::ok).count();
    }

    /** 失败的一路只能是给定的拒绝之一（异常一律不许）。 */
    public static void assertRejectIn(Result result, GuildReject... allowed) {
        assertThat(result.error()).as("不许抛异常: %s", result).isNull();
        if (result.reject() != null) {
            assertThat(result.reject()).as("结局 %s", result).isIn((Object[]) allowed);
        }
    }

    /** 记录事务基座的三类指标：锁序回归断言「被重跑吸收掉的死锁」为零次。 */
    public static final class Recorder implements GuildTxListener {
        public final List<String> deadlocks = java.util.Collections.synchronizedList(new ArrayList<>());
        public final List<String> lockWaits = java.util.Collections.synchronizedList(new ArrayList<>());
        public final List<String> budgets = java.util.Collections.synchronizedList(new ArrayList<>());

        @Override
        public void deadlockObserved(GuildTxOp op) {
            deadlocks.add(op.label());
        }

        @Override
        public void lockWaitTimeout(GuildTxOp op) {
            lockWaits.add(op.label());
        }

        @Override
        public void budgetExceeded(GuildTxOp op) {
            budgets.add(op.label());
        }

        public void assertNoDeadlocks(String what) {
            assertThat(deadlocks).as("%s：出现了被重跑吸收掉的死锁 / 写冲突（返回值看不出来），必须为 0 次", what).isEmpty();
        }
    }

    /**
     * 测试钩子：{@link #blockOn} 设为某个帮会时，该帮的「提前截止」步骤（锁序位置 O）去点锁闸门表的 1 号行——占锁事务持有它，
     * 就能确定性地把解散 / 退帮 / 踢人停在「删成员与删申请之后、提交之前」。也可设 {@link #sleepMillis} 让它睡一会儿（耗尽子预算）。
     */
    public static final class GateHooks implements GuildTxHooks {
        public volatile long blockOn;
        public volatile long sleepMillis;
        public final List<String> calls = java.util.Collections.synchronizedList(new ArrayList<>());

        @Override
        public void accelerateDonationDeadlines(GuildJdbc tx, long guildId, List<Long> playerIds, long nowMs)
                throws SQLException {
            calls.add("accelerate:" + Long.toUnsignedString(guildId) + ":" + playerIds + ":" + nowMs);
            if (blockOn != 0 && blockOn == guildId) {
                tx.exists("SELECT id FROM " + GATE_TABLE + " WHERE id = ? FOR UPDATE", 1);
            }
            if (sleepMillis > 0) {
                sleep(sleepMillis);
            }
        }

        @Override
        public void deleteGuildActivityProgress(GuildJdbc tx, long guildId) {
            calls.add("activity:" + Long.toUnsignedString(guildId));
        }
    }
}
