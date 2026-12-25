package com.game.common.sql;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.*;
import java.util.*;
import java.util.logging.Logger;

/**
 * 池内侧的physical DataSource adapter。每次新连接先初始化/核验，再交受管Connection；
 * getConnection(user,password)不提供切换principal的旁门。
 */
public final class AuthorityDataSource implements DataSource {
    public static final String STRONG_SESSION_SQL="SET SESSION tidb_snapshot='',tidb_read_staleness=0,"
            +"tidb_low_resolution_tso=OFF,tidb_read_consistency='strict',tidb_replica_read='leader',"
            +"tidb_txn_mode='pessimistic',transaction_isolation='READ-COMMITTED',"
            +"sql_mode=CONCAT(@@SESSION.sql_mode,',STRICT_TRANS_TABLES')";
    /** 好友与全球匹配已有的固定短锁等待策略；只许可完整等集，不开放任意 SET。 */
    public static final String STRONG_SHORT_LOCK_WAIT_SQL=STRONG_SESSION_SQL+",innodb_lock_wait_timeout=3";
    /** 仅由公会池显式声明；业务SQL通道仍拒绝会话SET。 */
    public static final String GUILD_FAIR_LOCKING_OFF_SQL="SET SESSION tidb_pessimistic_txn_fair_locking=OFF";
    private static final String MALL_INIT="SET SESSION tidb_snapshot='',tidb_txn_mode='pessimistic',tidb_replica_read='leader',tidb_read_consistency='strict',"
            +"tidb_read_staleness=0,tidb_low_resolution_tso=OFF,"
            +"sql_mode=CONCAT(@@SESSION.sql_mode,',STRICT_TRANS_TABLES'),innodb_lock_wait_timeout=5";
    private static final String MALL_MYSQL="SET SESSION sql_mode=CONCAT(@@SESSION.sql_mode,',STRICT_TRANS_TABLES'),innodb_lock_wait_timeout=5";
    private final String url;
    private final Properties properties;
    private final AuthorityConnection.Gate authority;
    private final boolean requireTiDb;
    private final List<String> initialization;
    public AuthorityDataSource(String url,Properties credentials,AuthorityConnection.Gate authority,boolean requireTiDb,List<String> initialization)throws SQLException {
        this.url=Objects.requireNonNull(url);this.properties=new Properties();this.properties.putAll(credentials);
        this.authority=Objects.requireNonNull(authority);this.requireTiDb=requireTiDb;
        validateUrl(url);
        this.initialization=checkedInitialization(initialization);
        validateProperties(credentials);
        validateProperties(this.properties);
    }
    /**
     * 人工修复工具的连接：用专门的修复账号（{@link RepairAuthority}），不用服务的运行账号，也不要写者启动授权。
     * 连接串里不许带账号口令：它会留在 shell 历史里，驱动的报错也会原样带出来。
     */
    public static AuthorityDataSource fromEnvironment(String url,Map<String,String> env)throws SQLException{
        if(url==null||url.matches("(?is).*[?&](user|password|token)=.*"))throw new SQLException("the JDBC URL is missing or carries credentials, pass the account in MMORPG_SQL_REPAIR_USER and MMORPG_SQL_REPAIR_PASSWORD");
        String user=env.get("MMORPG_SQL_REPAIR_USER"),password=env.get("MMORPG_SQL_REPAIR_PASSWORD"),principal=env.get("MMORPG_SQL_REPAIR_PRINCIPAL");
        if(user==null||user.isBlank()||password==null||principal==null||principal.isBlank())
            throw new SQLException("MMORPG_SQL_REPAIR_USER, MMORPG_SQL_REPAIR_PASSWORD and MMORPG_SQL_REPAIR_PRINCIPAL (user@host) are required");
        Properties credentials=new Properties();credentials.setProperty("user",user);credentials.setProperty("password",password);
        return new AuthorityDataSource(url,credentials,new RepairAuthority(principal),true,List.of());
    }
    public static List<String> checkedInitialization(Collection<String> sqls)throws SQLException {
        List<String> result=new ArrayList<>();
        for(String sql:sqls){
            if(!Set.of(STRONG_SESSION_SQL,STRONG_SHORT_LOCK_WAIT_SQL,MALL_INIT,MALL_MYSQL,GUILD_FAIR_LOCKING_OFF_SQL).contains(sql))throw new SQLException("未批准的池初始化SQL，不能在受管前执行");
            if(!result.contains(sql))result.add(sql);
        }
        return List.copyOf(result);
    }
    private static final Set<String> FORBIDDEN_BOOLEAN_PROPERTIES=Set.of("allowmultiqueries","autoreconnect","autoreconnectforpools","reconnectattxend","createdatabaseifnotexist");
    private static void validateProperty(String key,String value)throws SQLException{
        String name=key.toLowerCase(Locale.ROOT);
        if(name.equals("useconfigs")||name.equals("propertiestransform"))throw new SQLException("normal连接不得加载隐藏属性变换");
        // Connector/J还接受YES等真值。这里只接受明确false，未知值也不能放行给driver解释。
        if(FORBIDDEN_BOOLEAN_PROPERTIES.contains(name)&&!"false".equalsIgnoreCase(value))throw new SQLException("normal连接不得启用重放、多语句或建库属性");
    }
    public static void validateProperties(Properties properties)throws SQLException{
        if(properties==null)return;
        for(Object key:properties.keySet()){
            if(!(key instanceof String name)||!(properties.get(key) instanceof String value))throw new SQLException("JDBC属性必须为字符串");
            validateProperty(name,value);
        }
        for(String name:properties.stringPropertyNames())validateProperty(name,properties.getProperty(name));
    }
    public static void validateUrl(String url)throws SQLException{
        if(url==null)throw new SQLException("JDBC URL缺失");
        int query=url.indexOf('?');
        String target=query<0?url:url.substring(0,query);
        if(target.indexOf('(')>=0||target.indexOf(')')>=0)throw new SQLException("受管physical URL不接受内嵌连接属性");
        if(query<0)return;
        for(String entry:url.substring(query+1).split("[&;]",-1)){
            if(entry.isEmpty())continue;
            int equals=entry.indexOf('=');
            try{
                String key=java.net.URLDecoder.decode(equals<0?entry:entry.substring(0,equals),java.nio.charset.StandardCharsets.UTF_8);
                String value=equals<0?"":java.net.URLDecoder.decode(entry.substring(equals+1),java.nio.charset.StandardCharsets.UTF_8);
                validateProperty(key,value);
            }catch(IllegalArgumentException malformed){throw new SQLException("JDBC URL属性编码无效");}
        }
    }
    @Override public Connection getConnection()throws SQLException{
        Connection raw=DriverManager.getConnection(url,properties);
        try{initialize(raw,requireTiDb,initialization);return AuthorityConnection.wrap(raw,authority);}
        catch(SQLException|RuntimeException|Error failure){try{raw.close();}catch(SQLException close){failure.addSuppressed(close);}throw failure;}
    }
    /** 仅physical adapter安装阶段使用；输入必须是上面已审固定SQL等集。 */
    public static void initialize(Connection raw,boolean requireTiDb,List<String> sqls)throws SQLException{
        if(!raw.getAutoCommit())throw new SQLException("新physical连接已有事务");
        List<String> accepted=checkedInitialization(sqls);
        String product=raw.getMetaData().getDatabaseProductName();
        boolean h2="H2".equals(product);
        boolean tidb=false;
        if(!h2)try(var s=raw.createStatement();var r=s.executeQuery("SELECT VERSION()")){tidb=r.next()&&r.getString(1).toLowerCase(Locale.ROOT).contains("tidb");}
        if(requireTiDb&&!tidb)throw new SQLException("normal生产连接必须是真实TiDB");
        for(String sql:accepted){
            if(sql.equals(STRONG_SESSION_SQL)||sql.equals(GUILD_FAIR_LOCKING_OFF_SQL))continue;
            if(h2)throw new SQLException("H2 fixture不能伪执行TiDB初始化");
            if(!tidb&&sql.contains("tidb_"))throw new SQLException("非TiDB不能接受TiDB会话初始化");
            try(var statement=raw.createStatement()){statement.execute(sql);}
        }
        if(tidb){
            try(var s=raw.createStatement()){s.execute(STRONG_SESSION_SQL);}
            try(var s=raw.createStatement();var r=s.executeQuery("SELECT @@SESSION.tidb_snapshot,@@SESSION.tidb_read_staleness,@@SESSION.tidb_low_resolution_tso,@@SESSION.tidb_read_consistency,@@SESSION.tidb_replica_read,@@SESSION.tidb_txn_mode,@@SESSION.transaction_isolation")){
                if(!r.next()||!r.getString(1).isEmpty()||r.getLong(2)!=0||r.getBoolean(3)
                        ||!"strict".equalsIgnoreCase(r.getString(4))||!"leader".equalsIgnoreCase(r.getString(5))
                        ||!"pessimistic".equalsIgnoreCase(r.getString(6))||!"READ-COMMITTED".equalsIgnoreCase(r.getString(7)))
                    throw new SQLException("physical强会话初始化没有精确读回");
            }
            if(accepted.contains(STRONG_SHORT_LOCK_WAIT_SQL)){
                try(var statement=raw.createStatement();var rows=statement.executeQuery("SELECT @@SESSION.innodb_lock_wait_timeout")){
                    if(!rows.next()||rows.getLong(1)!=3||rows.wasNull()||rows.next())
                        throw new SQLException("物理连接短锁等待策略未精确生效");
                }
            }
            // 公会固定策略只在真实TiDB新physical上执行；MySQL/H2不发送此变量。
            if(accepted.contains(GUILD_FAIR_LOCKING_OFF_SQL)){
                try(var statement=raw.createStatement()){statement.execute(GUILD_FAIR_LOCKING_OFF_SQL);}
                try(var statement=raw.createStatement();var rows=statement.executeQuery("SELECT @@SESSION.tidb_pessimistic_txn_fair_locking")){
                    if(!rows.next())throw new SQLException("公会公平锁初始化缺少唯一读回");
                    String fair=rows.getString(1);
                    if(!("0".equals(fair)||"OFF".equalsIgnoreCase(fair)||"FALSE".equalsIgnoreCase(fair))||rows.next())
                        throw new SQLException("公会物理连接公平锁未关闭或读回不唯一");
                }
            }
        }
    }
    @Override public Connection getConnection(String user,String password)throws SQLException{
        if(!Objects.equals(user,properties.getProperty("user"))||!Objects.equals(password,properties.getProperty("password")))
            throw new SQLException("受管DataSource不能切换启动principal");
        return getConnection();
    }
    @Override public PrintWriter getLogWriter(){return DriverManager.getLogWriter();}
    @Override public void setLogWriter(PrintWriter out){DriverManager.setLogWriter(out);}
    @Override public void setLoginTimeout(int seconds){DriverManager.setLoginTimeout(seconds);}
    @Override public int getLoginTimeout(){return DriverManager.getLoginTimeout();}
    @Override public Logger getParentLogger(){return Logger.getLogger("com.game.common.sql");}
    @Override public boolean isWrapperFor(Class<?> type){return type!=null&&type.isInstance(this);}
    @Override public <T>T unwrap(Class<T> type)throws SQLException{
        if(isWrapperFor(type))return type.cast(this);throw new SQLException("不能unwrap原physical DataSource");
    }
}

