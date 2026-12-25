package com.game.match.rating;

import com.game.discovery.sql.AuthorityJdbc;
import java.sql.SQLException;

/**
 * 评分入账遇到的 SQL 错误分类（match-spec §5.2 第 2、7 步，§5.3）。错误号 / SQLState 沿 cause 链取，不做文本匹配
 * （写法同 game-guild 的 {@code GuildSqlErrors}；不能直接依赖那个模块）。纯函数。
 *
 * <table>
 *   <caption>两类</caption>
 *   <tr><td>{@link #isDuplicateKey}</td><td>入账标记撞主键 = 这一局已经入过账（重复投递），不是故障</td></tr>
 *   <tr><td>{@link #isRetryable}</td><td>死锁 / 锁等待超时 / 写冲突：事务已整体回滚，整笔重跑是安全的</td></tr>
 * </table>
 * 两类都不是的（库不可达、超时、表还没建、数据被库拒绝……）一律上抛：消费者暂停、退避、原记录重试，不提交位点、不跳过。
 */
public final class RatingSqlErrors {

    /** 主键 / 唯一键冲突。 */
    static final int ER_DUP_ENTRY = 1062;
    /** 标准 SQLState：唯一约束冲突（MySQL 对 1062 给的是 23000；H2 等给这个）。 */
    static final String STATE_UNIQUE_VIOLATION = "23505";
    /** 标准 SQLState：串行化失败 / 死锁（MySQL 的 1213 也是它）。 */
    static final String STATE_SERIALIZATION_FAILURE = "40001";

    private RatingSqlErrors() {
    }

    /** cause 链上第一个带错误号或 SQLState 的 {@link SQLException}；没有为 null。 */
    static SQLException sqlCause(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && (sql.getErrorCode() != 0 || sql.getSQLState() != null)) {
                return sql;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return null;
    }

    /** 主键冲突：MySQL 1062，或标准 SQLState 23505。 */
    public static boolean isDuplicateKey(Throwable error) {
        SQLException sql = sqlCause(error);
        return sql != null && (sql.getErrorCode() == ER_DUP_ENTRY || STATE_UNIQUE_VIOLATION.equals(sql.getSQLState()));
    }

    /** 整笔重跑：死锁、锁等待超时、TiDB 写冲突、提交之前连接就断了（{@link AuthorityJdbc#rolledBackCause}），或 SQLState 40001。 */
    public static boolean isRetryable(Throwable error) {
        SQLException sql = sqlCause(error);
        return sql != null && (AuthorityJdbc.rolledBackCause(sql, false) != null || STATE_SERIALIZATION_FAILURE.equals(sql.getSQLState()));
    }
}
