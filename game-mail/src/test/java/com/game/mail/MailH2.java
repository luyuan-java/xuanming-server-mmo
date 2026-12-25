package com.game.mail;

import com.game.common.deadline.Deadline;
import com.game.common.player.PlayerRouteAuthority;
import com.game.discovery.sql.AuthorityIds;
import com.game.discovery.sql.AuthorityJdbc;
import com.game.pbmysql.testing.H2Tables;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.h2.jdbcx.JdbcDataSource;

/** 邮件各表的 H2 内存库：表由 mail_tables.proto 出的同一份建表语句建，跑的就是生产那段 SQL。并发互斥与走哪条索引在 {@link MailStoreTiDbTest}。 */
final class MailH2 implements AutoCloseable {

    final AtomicLong clock = new AtomicLong(1_760_000_000_000L);
    final AuthorityJdbc jdbc;
    final MailStore store;
    private final JdbcDataSource source = new JdbcDataSource();

    MailH2() {
        source.setURL("jdbc:h2:mem:mail_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        source.setUser("sa");
        source.setPassword("");
        jdbc = new AuthorityJdbc(source);
        store = new MailStore(jdbc, new AuthorityIds(jdbc, "mail_id_sequence"), item -> true, clock::get);
        try (var c = source.getConnection(); var statement = c.createStatement()) {
            H2Tables.create(c, MailTables.registry());
            statement.execute("CREATE TABLE player(player_id NUMERIC(20) PRIMARY KEY)");
            statement.execute("CREATE TABLE guild_member(player_id NUMERIC(20) PRIMARY KEY,guild_id NUMERIC(20) NOT NULL)");
            statement.execute("CREATE TABLE route_meta(id INT PRIMARY KEY,generation VARCHAR(36),writable INT,fence_shards INT)");
            statement.execute("INSERT INTO route_meta VALUES(1,'" + UUID.randomUUID() + "',1," + PlayerRouteAuthority.FENCE_SHARDS + ")");
        } catch (SQLException e) {
            throw new IllegalStateException("cannot prepare the H2 mail database", e);
        }
    }

    static Deadline budget() {
        return Deadline.after(20_000);
    }

    int update(String sql, Object... args) throws SQLException {
        return jdbc.tx(budget(), s -> s.update(sql, args));
    }

    long count(String sql, Object... args) throws SQLException {
        return jdbc.read(budget(), s -> s.count(sql, args));
    }

    @Override
    public void close() throws SQLException {
        try (var c = source.getConnection(); var statement = c.createStatement()) {
            statement.execute("SHUTDOWN");
        }
    }
}
