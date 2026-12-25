package com.game.discovery.sql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.game.common.deadline.Deadline;
import com.game.common.sql.AuthorityConnection;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RolledBackTransactionMetricsTest {

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final DataSource source = mock(DataSource.class);
    private final Connection healthy = mock(Connection.class);

    @BeforeEach
    void bind() throws SQLException {
        new AuthorityDataSourcePolicy().rolledBackTransactionMetrics().bindTo(meters);
        when(source.getConnection()).thenReturn(healthy);
    }

    @Test
    void 死锁重做成功也计一次_业务错误不重做也不计() throws Exception {
        assertThat(meters.find("game.sql.tx.rolled.back").functionCounters())
                .extracting(counter -> counter.getId().getTag("cause")).containsExactlyInAnyOrder("1213", "1205", "9007", "aborted");
        double before = rolledBack("1213");
        AtomicInteger attempts = new AtomicInteger();

        String result = new AuthorityJdbc(source).snapshot(Deadline.after(5_000), session -> {
            if (attempts.incrementAndGet() == 1) {
                throw new SQLException("Deadlock found when trying to get lock", "40001", 1213);
            }
            return "done";
        });

        assertThat(result).isEqualTo("done");
        assertThat(rolledBack("1213") - before).isEqualTo(1);

        attempts.set(0);
        assertThatThrownBy(() -> new AuthorityJdbc(source).snapshot(Deadline.after(5_000), session -> {
            attempts.incrementAndGet();
            throw new SQLException("Duplicate entry", "23000", 1062);
        })).hasMessage("Duplicate entry");
        assertThat(attempts).hasValue(1);
        assertThat(rolledBack("1213") - before).isEqualTo(1);
    }

    @Test
    void 提交前断开也整笔重做_还原连接设置时再抛错盖不掉原因() throws Exception {
        Connection broken = mock(Connection.class);
        when(broken.getAutoCommit()).thenReturn(true);
        doThrow(new SQLException("连接已断")).when(broken).setAutoCommit(true);
        when(source.getConnection()).thenReturn(broken, healthy);
        double before = rolledBack("aborted");

        String result = new AuthorityJdbc(source).snapshot(Deadline.after(5_000), session -> {
            if (session.connection() == broken) {
                throw new SQLTransientConnectionException("lost before commit", AuthorityConnection.PRE_COMMIT_ABORTED_SQL_STATE, 0);
            }
            return "done";
        });

        assertThat(result).isEqualTo("done");
        assertThat(rolledBack("aborted") - before).isEqualTo(1);
    }

    /** 计数是进程级的：别的用例也会加，只看差值。 */
    private double rolledBack(String cause) {
        return meters.get("game.sql.tx.rolled.back").tag("cause", cause).functionCounter().count();
    }
}
