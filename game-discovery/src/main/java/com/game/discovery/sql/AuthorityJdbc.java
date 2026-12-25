package com.game.discovery.sql;

import com.game.common.deadline.Deadline;
import com.game.common.sql.AuthorityConnection;
import java.math.BigInteger;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.LongAdder;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** mail/rank共用有界JDBC接缝；只统一预算、uint64和事务，领域锁序/幂等仍归各仓储。 */
public final class AuthorityJdbc {
    @FunctionalInterface public interface Work<T>{T apply(Session session)throws SQLException;}
    @FunctionalInterface public interface Row<T>{T apply(ResultSet row)throws SQLException;}
    private static final Logger log = LoggerFactory.getLogger(AuthorityJdbc.class);
    /** 提交之前连接断开：受管连接确定整笔没有写进库（同 Go 的 {@code ErrTxAbortedBeforeCommit}）。 */
    private static final String ABORTED = "aborted";
    /**
     * 整笔没有写进库、重做不会重复生效的原因（库的错误号：死锁、等锁超时、写冲突；或 {@link #ABORTED}）→ 本进程发生的次数，
     * 经 {@link AuthorityDataSourcePolicy} 导出。重做会把它们盖住，调用方与返回值都看不出来，所以按原因计数。
     */
    static final Map<String, LongAdder> ROLLED_BACK = Map.of("1213", new LongAdder(), "1205", new LongAdder(), "9007", new LongAdder(),
            ABORTED, new LongAdder());
    private final DataSource source;
    private boolean sessionBound;
    private long actorPlayer, actorRevision;
    private String actorAccount;
    public AuthorityJdbc(DataSource source){this.source=Objects.requireNonNull(source);}
    public AuthorityJdbc forActor(long player, String account, long revision) {
        var bound = new AuthorityJdbc(source); bound.sessionBound = true;
        bound.actorPlayer = player; bound.actorAccount = account; bound.actorRevision = revision; return bound;
    }
    public static Object u64(long bits){return bits>=0?bits:new BigInteger(Long.toUnsignedString(bits));}
    public static long u64(ResultSet row,int column)throws SQLException{Object value=row.getObject(column);if(value instanceof Number number)return number.longValue();throw new SQLException("uint64列不可解码");}
    public <T>T read(Deadline budget,Work<T> work)throws SQLException{return execute(budget,work,false,false);}
    public <T>T snapshot(Deadline budget,Work<T> work)throws SQLException{return execute(budget,work,true,true);}
    public <T>T tx(Deadline budget,Work<T> work)throws SQLException{return execute(budget,work,true,false);}
    private <T>T execute(Deadline budget,Work<T> work,boolean transaction,boolean snapshot)throws SQLException{
        for(int attempt=0;attempt<3;attempt++){
            check(budget);boolean committing=false;Exception pending=null;
            try(Connection connection=source.getConnection()){
                int oldIsolation=connection.getTransactionIsolation(),oldTimeout=connection.getNetworkTimeout();boolean oldAuto=connection.getAutoCommit();
                connection.setNetworkTimeout(Runnable::run,(int)Math.max(1,Math.min(5000,budget.remainingMillis())));
                try{
                    if(transaction){connection.setTransactionIsolation(snapshot?Connection.TRANSACTION_REPEATABLE_READ:Connection.TRANSACTION_READ_COMMITTED);connection.setAutoCommit(false);}
                    // 无actor后台同样先持全局metaS；维护Freeze持metaX排空，不能漏过奖励/邮件/排名写。
                    if(transaction && !snapshot) com.game.common.player.PlayerRouteAuthority.requireMeta(connection,
                        (int)Math.max(1,Math.min(3,(budget.remainingMillis()+999)/1000)),true);
                    if(transaction && sessionBound) com.game.common.player.PlayerSessionAuthority.lock(connection,
                        actorPlayer, actorAccount, actorRevision, (int)Math.max(1,Math.min(3,(budget.remainingMillis()+999)/1000)));
                    // TiDB8.5默认拒START TRANSACTION READ ONLY；snapshot仅执行SELECT，不启用全局noop。
                    T result=work.apply(new Session(connection,budget));check(budget);
                    if(transaction){committing=true;connection.commit();}check(budget);return result;
                }catch(SQLException|RuntimeException failure){pending=failure;if(transaction)try{connection.rollback();}catch(SQLException rollback){failure.addSuppressed(rollback);}throw failure;}
                finally{
                    try{if(!connection.isClosed()){connection.setAutoCommit(oldAuto);connection.setTransactionIsolation(oldIsolation);connection.setNetworkTimeout(Runnable::run,oldTimeout);}}
                    // 连接已断时还原设置也会抛：不能盖掉原来的错误，它决定能不能重做
                    catch(SQLException restore){if(pending==null)throw restore;pending.addSuppressed(restore);}
                }
            }catch(SQLException failure){
                String cause=transaction?rolledBackCause(failure,committing):null;
                if(cause==null)throw failure;
                countRolledBack(cause,attempt+1,failure);
                if(attempt==2)throw failure;
                check(budget);try{Thread.sleep((attempt+1)*10L);}catch(InterruptedException cancelled){Thread.currentThread().interrupt();throw new SQLException("SQL事务重试被取消",cancelled);}
            }
        }
        throw new SQLException("SQL事务重试已耗尽");
    }
    /** 整笔确定没有写进库的原因；null = 不能自动重做（业务错误，或 COMMIT 响应未知，调用方按原业务 ID 复查）。 */
    public static String rolledBackCause(SQLException failure,boolean committing){
        String code=Integer.toString(failure.getErrorCode());
        // 受管连接只在确定没有提交时用这一型：提交阶段库明确回滚的也算
        if(failure instanceof SQLTransientConnectionException&&AuthorityConnection.PRE_COMMIT_ABORTED_SQL_STATE.equals(failure.getSQLState()))
            return ROLLED_BACK.containsKey(code)?code:ABORTED;
        return !committing&&ROLLED_BACK.containsKey(code)?code:null;
    }
    /** 记一次整笔回滚并留日志；自己带重做循环的仓库也调它，否则死锁告警看不见它们。 */
    public static void countRolledBack(String cause,int attempt,Throwable failure){
        ROLLED_BACK.get(cause).increment();
        // 死锁说明有两处加锁顺序相反：带上堆栈才知道是哪一处
        log.warn("transaction rolled back, nothing was written: cause={} attempt={}",cause,attempt,cause.equals("1213")?failure:null);
    }
    public static void check(Deadline budget)throws SQLException{if(budget==null||budget.expired()||Thread.currentThread().isInterrupted())throw new SQLException("SQL请求已取消或预算到期");}
    public static final class Session{
        private final Connection connection;private final Deadline budget;
        Session(Connection connection,Deadline budget){this.connection=connection;this.budget=budget;}
        public Connection connection()throws SQLException{check(budget);return connection;}
        private PreparedStatement prepare(String sql,Object...args)throws SQLException{
            check(budget);PreparedStatement statement=connection.prepareStatement(sql);boolean ready=false;
            try{statement.setQueryTimeout((int)Math.max(1,Math.min(3,(budget.remainingMillis()+999)/1000)));for(int i=0;i<args.length;i++)statement.setObject(i+1,args[i]);ready=true;return statement;}finally{if(!ready)statement.close();}
        }
        public int update(String sql,Object...args)throws SQLException{try(PreparedStatement statement=prepare(sql,args)){return statement.executeUpdate();}}
        public <T>List<T> list(String sql,Row<T> row,Object...args)throws SQLException{try(PreparedStatement statement=prepare(sql,args);ResultSet result=statement.executeQuery()){List<T> values=new ArrayList<>();while(result.next()){check(budget);values.add(row.apply(result));}return values;}}
        public <T>T one(String sql,Row<T> row,Object...args)throws SQLException{List<T> values=list(sql,row,args);if(values.size()>1)throw new SQLException("单行SQL返回多行");return values.isEmpty()?null:values.getFirst();}
        public long count(String sql,Object...args)throws SQLException{Long count=one(sql,row->row.getLong(1),args);if(count==null)throw new SQLException("SQL计数没有结果");return count;}
    }
}
