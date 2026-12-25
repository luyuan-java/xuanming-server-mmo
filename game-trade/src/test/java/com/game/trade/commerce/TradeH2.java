package com.game.trade.commerce;

import com.game.common.player.RouteAuthorityInitializer;
import com.game.common.sql.AuthorityConnection;
import com.game.pbmysql.testing.H2Tables;
import com.game.trade.store.TradeTables;
import com.game.trade.store.pb.TradeAssetOpRow;
import com.google.protobuf.Message;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcDataSource;

/**
 * 交易各表的 H2 内存库：表由 pbmysql 按 trade_tables.proto 出的同一份 DDL 建，角色行与路由围栏也是真表，所以事务、锁行、回滚走的是生产那段 SQL。
 * 只替换 H2 没有的三样：建表方言、写者资格（{@link AuthorityConnection.Fence}）、取库时的 {@code UNIX_TIMESTAMP}。
 * 锁等待、死锁和走哪条索引要真 TiDB 才能证明，在 {@link CommerceTiDbTest}。
 */
final class TradeH2 implements AutoCloseable {

    private static final String SQL_NOW = "SELECT CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS UNSIGNED)";

    /** 库时，也给服务当时钟用。 */
    final AtomicLong clock = new AtomicLong(1_760_000_000_000L);
    /** 开过几次事务。 */
    final AtomicInteger transactions = new AtomicInteger();
    final DataSource source;
    final CommerceStore store;
    private final JdbcDataSource h2 = new JdbcDataSource();

    TradeH2() {
        h2.setURL("jdbc:h2:mem:trade_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        h2.setUser("sa");
        h2.setPassword("");
        try (var c = h2.getConnection(); var statement = c.createStatement()) {
            H2Tables.create(c, TradeTables.registry());
            statement.execute("CREATE TABLE player(player_id NUMERIC(20) PRIMARY KEY,account VARCHAR(191) NOT NULL,name VARCHAR(191) NOT NULL DEFAULT '',"
                    + "owner_revision BIGINT NOT NULL,trade_listing_id NUMERIC(20) NOT NULL DEFAULT 0,zone_id BIGINT NOT NULL DEFAULT 1)");
            for (String ddl : routeDdl().split(";")) {
                if (!ddl.isBlank()) {
                    statement.execute(ddl);
                }
            }
            String principal;
            try (var row = statement.executeQuery("SELECT CURRENT_USER()")) {
                row.next();
                principal = row.getString(1);
            }
            RouteAuthorityInitializer.initialize(c, UUID.randomUUID().toString(), principal);
        } catch (SQLException | IOException e) {
            throw new IllegalStateException("cannot prepare the H2 trade database", e);
        }
        source = proxy(DataSource.class, (proxy, method, args) -> {
            Object result = call(h2, method, args);
            return result instanceof Connection raw ? connection(raw) : result;
        });
        store = new CommerceStore(source);
    }

    /** 建一名在世角色，账号 {@code account-<角色号>}，归属修订 1。 */
    void player(long playerId) throws SQLException {
        player(playerId, "account-" + playerId, 1);
    }

    void player(long playerId, String account, long ownerRevision) throws SQLException {
        update("INSERT INTO player(player_id,account,owner_revision) VALUES(?,?,?)", playerId, account, ownerRevision);
    }

    /** 过户：角色还是那名角色，账号与归属修订换成新主人的。 */
    void transfer(long playerId, String account, long ownerRevision) throws SQLException {
        update("UPDATE player SET account=?,owner_revision=? WHERE player_id=?", account, ownerRevision, playerId);
    }

    void insert(String table, Message row) throws SQLException {
        store.read(c -> {
            CommerceStore.insert(c, table, row);
            return null;
        });
    }

    int update(String sql, Object... args) throws SQLException {
        return store.read(c -> CommerceStore.execute(c, sql, args));
    }

    int count(String sql, Object... args) throws SQLException {
        return store.read(c -> CommerceStore.queryInt(c, sql, args));
    }

    /** 按条件取资产指令行。生产代码一律按完整主键或片读，这个只给断言用。 */
    static List<TradeAssetOpRow> ops(CommerceStore store, String where, Object... args) throws SQLException {
        return store.read(c -> CommerceStore.query(c, TradeAssetOpRow.getDefaultInstance(), "SELECT * FROM trade_asset_op WHERE " + where, args));
    }

    /** 按条件取一行，没有回 null。 */
    <T extends Message> T row(T prototype, String table, String where, Object... args) throws SQLException {
        return store.read(c -> CommerceStore.one(c, prototype, table, where, args));
    }

    @Override
    public void close() throws SQLException {
        try (var c = h2.getConnection(); var statement = c.createStatement()) {
            statement.execute("SHUTDOWN");
        }
    }

    private Connection connection(Connection raw) {
        return proxy(Connection.class, (proxy, method, args) -> {
            if (method.getName().equals("unwrap") && args[0] == AuthorityConnection.Fence.class) {
                return (AuthorityConnection.Fence) () -> { };
            }
            if (method.getName().equals("setAutoCommit") && !(Boolean) args[0]) {
                transactions.incrementAndGet();
            }
            Object result = call(raw, method, args);
            return method.getName().equals("createStatement") ? clocked((Statement) result) : result;
        });
    }

    private Statement clocked(Statement raw) {
        return proxy(Statement.class, (proxy, method, args) ->
                call(raw, method, args != null && SQL_NOW.equals(args[0]) ? new Object[] {"SELECT " + clock.get()} : args));
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(TradeH2.class.getClassLoader(), new Class<?>[] {type}, handler);
    }

    private static Object call(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException wrapped) {
            throw wrapped.getCause();
        }
    }

    private static String routeDdl() throws IOException {
        try (var input = TradeH2.class.getClassLoader().getResourceAsStream("db/game-route-authority-schema.sql")) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8).replaceAll("(?i)ENGINE\\s*=\\s*InnoDB[^;]*", "");
        }
    }
}
