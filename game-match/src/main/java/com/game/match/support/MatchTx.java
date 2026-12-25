package com.game.match.support;

import com.game.common.deadline.Deadline;
import com.game.discovery.sql.AuthorityJdbc;
import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;

/**
 * 自己开连接的各存储共用的写事务（READ COMMITTED）。撞死锁、等锁超时、写冲突、提交前断线时整笔都没写进去，
 * {@link AuthorityJdbc#tx} 按原因计数并整笔重做，所以事务体要能从头再跑：不发消息，对外面的变量只赋值不累加。
 * COMMIT 发出以后出的错不重做：可能已经写进去了。
 */
public final class MatchTx {

    /** 一笔事务连重做在内至多这么久。 */
    private static final long BUDGET_MS = 5_000;

    private MatchTx() {
    }

    /** @param <X> 事务体自己的受检异常（业务拒绝）；抛出时整笔回滚，原样交给调用方 */
    @FunctionalInterface
    public interface Work<T, X extends Exception> {
        T run(Connection c) throws SQLException, X;
    }

    @SuppressWarnings("unchecked")
    public static <T, X extends Exception> T run(DataSource source, Work<T, X> work) throws SQLException, X {
        try {
            return new AuthorityJdbc(source).tx(Deadline.after(BUDGET_MS), session -> {
                try {
                    return work.run(session.connection());
                } catch (SQLException | RuntimeException e) {
                    throw e;
                } catch (Exception refused) {
                    throw new Refused(refused);
                }
            });
        } catch (Refused refused) {
            throw (X) refused.getCause();
        }
    }

    /** 底座只认 SQL 与运行时异常，别的受检异常会绕过它的回滚，所以套一层带出来。 */
    private static final class Refused extends RuntimeException {
        Refused(Exception cause) {
            super(null, cause, false, false);
        }
    }
}
