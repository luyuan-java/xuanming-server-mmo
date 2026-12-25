package com.game.guild.store;

import com.game.common.deadline.Deadline;
import com.game.common.player.PlayerRouteAuthority;
import com.game.guild.GuildSchema;
import com.game.guild.store.pb.GuildAssetOpRow;
import com.game.pbmysql.PbMysql;
import com.game.pbmysql.testing.H2Tables;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.h2.api.ErrorCode;
import org.h2.jdbcx.JdbcDataSource;

/**
 * 帮会全部表的 H2 内存库：表由登记的 proto 出的同一份建表语句建，跑的就是生产那段 SQL。H2 不认的三样方言在预编译时换掉：强制主键提示去掉，
 * {@code IF(} 换成 {@code CASEWHEN(}，按位或换成 {@code BITOR}；唯一键冲突改报 MySQL 的 1062，按错误号分支的代码才走得到。
 * 锁等待、死锁、走哪条索引，以及「没改动回 0 行」（H2 回匹配行数）要真库才能证明，见各 {@code *MysqlTest}。
 */
public final class GuildH2 implements AutoCloseable {

    public static final long NOW = GuildMysqlFixture.NOW;
    /** {@link #statements} 里「借了一条连接」的记号。 */
    public static final String BORROWED = "-- borrowed a connection";

    public final DataSource source;
    /** 依次借过的连接与预编译过的语句；要断言加锁次序的用例自己先清空。 */
    public final List<String> statements = Collections.synchronizedList(new ArrayList<>());
    private final JdbcDataSource h2 = new JdbcDataSource();

    public GuildH2() {
        h2.setURL("jdbc:h2:mem:guild_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        h2.setUser("sa");
        h2.setPassword("");
        try (Connection c = h2.getConnection(); Statement statement = c.createStatement()) {
            for (PbMysql registry : GuildSchema.registries()) {
                H2Tables.create(c, registry);
            }
            statement.execute("CREATE TABLE player(player_id NUMERIC(20) PRIMARY KEY, trade_listing_id NUMERIC(20) NOT NULL DEFAULT 0, "
                    + "account VARCHAR(64) NOT NULL DEFAULT '')");
            statement.execute("INSERT INTO guild_player_state(player_id, updated_ms) VALUES (0, " + NOW + ")");
            // 每个帮会事务开头都先核这一行：库可写、写者槽数对得上
            statement.execute("CREATE TABLE route_meta(id INT PRIMARY KEY, generation VARCHAR(36), writable INT, fence_shards INT)");
            statement.execute("INSERT INTO route_meta VALUES (1, '" + UUID.randomUUID() + "', 1, " + PlayerRouteAuthority.FENCE_SHARDS + ")");
        } catch (SQLException e) {
            throw new IllegalStateException("cannot prepare the H2 guild database", e);
        }
        source = proxy(DataSource.class, (proxy, method, args) -> {
            Object result = call(h2, method, args);
            if (result instanceof Connection raw) {
                statements.add(BORROWED);
                return dialect(raw);
            }
            return result;
        });
    }

    private Connection dialect(Connection raw) {
        return proxy(Connection.class, (proxy, method, args) -> {
            if (method.getName().equals("prepareStatement")) {
                statements.add((String) args[0]);
                args[0] = ((String) args[0]).replaceAll(" FORCE INDEX ?\\(PRIMARY\\)", "").replaceAll("\\bIF\\(", "CASEWHEN(")
                        .replaceAll("(\\w+) \\| \\?", "BITOR(CAST($1 AS BIGINT), CAST(? AS BIGINT))");
            }
            Object result = call(raw, method, args);
            return result instanceof PreparedStatement statement ? mysqlErrors(statement) : result;
        });
    }

    private static PreparedStatement mysqlErrors(PreparedStatement raw) {
        return proxy(PreparedStatement.class, (proxy, method, args) -> {
            try {
                return call(raw, method, args);
            } catch (SQLException e) {
                throw e.getErrorCode() == ErrorCode.DUPLICATE_KEY_1
                        ? new SQLException(e.getMessage(), "23000", GuildSqlErrors.ER_DUP_ENTRY, e) : e;
            }
        });
    }

    // ================================================================ 组件

    public GuildTx tx() {
        return new GuildTx(maxWaitMillis -> source.getConnection(), 10, GuildTxListener.NONE);
    }

    public BackgroundTx backgroundTx() {
        return new BackgroundTx(maxWaitMillis -> source.getConnection(), 10, BackgroundTx.Listener.NONE);
    }

    // ================================================================ 造数与查看

    public void player(long playerId) {
        update("INSERT INTO player(player_id) VALUES (?)", playerId);
    }

    /** 一个帮会和它的帮主。 */
    public void guild(long guildId, int zoneId, long leaderId) {
        update("INSERT INTO guild(guild_id, name, name_norm, leader_id, level, max_members, zone_id, create_time_ms) VALUES (?, ?, ?, ?, 1, 50, ?, ?)",
                guildId, "guild-" + guildId, "guild-" + guildId, leaderId, zoneId, NOW);
        member(guildId, leaderId, 3, 0, NOW);
    }

    /** 一名在世角色和他的成员行、状态行。 */
    public void member(long guildId, long playerId, int role, long contributionTotal, long joinedMs) {
        player(playerId);
        update("INSERT INTO guild_player_state(player_id, updated_ms) VALUES (?, ?)", playerId, NOW);
        update("INSERT INTO guild_member(guild_id, player_id, role, join_time_ms, contribution_total, contribution_balance) VALUES (?, ?, ?, ?, ?, ?)",
                guildId, playerId, role, joinedMs, contributionTotal, contributionTotal);
    }

    public void op(GuildAssetOpRow row) {
        update(AssetOpColumns.INSERT, AssetOpColumns.insertArgs(row));
    }

    /** 一行指令；没有回 null。 */
    public GuildAssetOpRow op(long opId) {
        return run(db -> db.one("SELECT " + AssetOpColumns.COLUMNS + " FROM guild_asset_op WHERE op_id = ?",
                rs -> AssetOpColumns.scan(rs, 1), opId));
    }

    public int update(String sql, Object... args) {
        return run(db -> db.update(sql, args));
    }

    /** 单个整数的查询；没有行回 0。 */
    public long number(String sql, Object... args) {
        Long value = run(db -> db.one(sql, rs -> rs.getLong(1), args));
        return value == null ? 0 : value;
    }

    public long count(String table) {
        return number("SELECT COUNT(*) FROM " + table);
    }

    @FunctionalInterface
    private interface Body<T> {
        T run(GuildJdbc db) throws SQLException;
    }

    private <T> T run(Body<T> body) {
        try (Connection c = source.getConnection()) {
            return body.run(new GuildJdbc(c, Deadline.after(30_000), 10));
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() throws SQLException {
        try (Connection c = h2.getConnection(); Statement statement = c.createStatement()) {
            statement.execute("SHUTDOWN");
        }
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(GuildH2.class.getClassLoader(), new Class<?>[] {type}, handler));
    }

    private static Object call(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException wrapped) {
            throw wrapped.getCause();
        }
    }
}
