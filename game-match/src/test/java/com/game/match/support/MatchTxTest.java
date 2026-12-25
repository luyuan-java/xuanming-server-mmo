package com.game.match.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.match.rating.RatingTestDatabase;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 整笔没写进去才重做；提交了没有不知道时不重做；业务拒绝回滚并原样抛出。 */
public class MatchTxTest {

    private final RatingTestDatabase db = RatingTestDatabase.h2();
    private final AtomicInteger runs = new AtomicInteger();

    @AfterEach
    void close() {
        db.close();
    }

    @Test
    void 死锁整笔重做_只生效一次() throws SQLException {
        int run = MatchTx.run(db.dataSource, c -> {
            insertPlayer(c);
            if (runs.incrementAndGet() == 1) {
                throw new SQLException("Deadlock found when trying to get lock", "40001", 1213);
            }
            return runs.get();
        });
        assertThat(run).isEqualTo(2);
        assertThat(db.count("player")).isEqualTo(1);
    }

    @Test
    void 提交时断线不重做() {
        DataSource source = failing(db.dataSource, sql -> {
            if (sql.isEmpty()) {
                throw new SQLException("Communications link failure", "08S01", 0);
            }
        });
        assertThatThrownBy(() -> MatchTx.run(source, c -> {
            insertPlayer(c);
            return runs.incrementAndGet();
        })).hasMessage("Communications link failure");
        assertThat(runs).hasValue(1);
    }

    @Test
    void 业务拒绝回滚并原样抛出() {
        assertThatThrownBy(() -> MatchTx.run(db.dataSource, c -> {
            insertPlayer(c);
            if (runs.incrementAndGet() > 0) {
                throw new IOException("refused");
            }
            return 0;
        })).isExactlyInstanceOf(IOException.class).hasMessage("refused");
        assertThat(runs).hasValue(1);
        assertThat(db.count("player")).isZero();
    }

    private static void insertPlayer(Connection c) throws SQLException {
        try (PreparedStatement insert = c.prepareStatement("INSERT INTO player(player_id) VALUES(7)")) {
            insert.executeUpdate();
        }
    }

    @FunctionalInterface
    public interface Fault {
        /** @param sql 正要预编译的语句；空串 = 正要提交 */
        void before(String sql) throws SQLException;
    }

    /** 在预编译语句或提交之前插一脚的数据源。 */
    public static DataSource failing(DataSource source, Fault fault) {
        return (DataSource) Proxy.newProxyInstance(MatchTxTest.class.getClassLoader(), new Class<?>[]{DataSource.class}, (self, method, args) -> {
            Object result = invoke(source, method, args);
            return !(result instanceof Connection connection) ? result
                    : Proxy.newProxyInstance(MatchTxTest.class.getClassLoader(), new Class<?>[]{Connection.class}, (inner, call, callArgs) -> {
                        if (call.getName().equals("prepareStatement")) {
                            fault.before((String) callArgs[0]);
                        } else if (call.getName().equals("commit")) {
                            fault.before("");
                        }
                        return invoke(connection, call, callArgs);
                    });
        });
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
