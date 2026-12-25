package com.game.common.player;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * 玩家写事务的提交核对。归属区只认 player.zone_id，不从 Redis 或备份补权。
 * 领域事务一开始先核全局写闸（route_meta），再按无符号升序锁住涉及的全部玩家行：次序一致，两个事务锁同一批人不会互等。
 * 没有按区的闸：不停服合服只写映射，角色仍记源区、照常登录和存盘，读的时候才算目标区（{@link com.game.common.zone.MergedZoneResolver}）。
 * 别再给每个区加锁行：TiDB 没有共享的行锁，只想看一眼的事务也要排他，同一个区的写事务会一笔一笔排队。
 */
public final class PlayerRouteAuthority {
    /** {@code route_meta.fence_shards} 登记的值：每个写者有这么多个闸门槽。 */
    public static final int FENCE_SHARDS=64;
    public static final int MAX_PLAYERS=1024;
    private PlayerRouteAuthority(){}

    public static Object u64(long player){return player<0?new BigInteger(Long.toUnsignedString(player)):player;}
    /** 启动只读核验，不建行、不把旧缓存变成SQL原件。 */
    public static void verifySchema(Connection connection)throws SQLException{
        requireMeta(connection,3,false);
        for(var definition:Map.of("route_meta",List.of("id","generation","writable","fence_shards","writer_epoch","catalog_revision","freeze_run_id"),"zone_merged_into",List.of("zone_id","target_zone","run_id","revision")).entrySet()){
            try(var statement=connection.prepareStatement("SELECT "+String.join(",",definition.getValue())+" FROM "+definition.getKey()+" WHERE 1=0")){statement.setQueryTimeout(3);try(var rows=statement.executeQuery()){
                var fields=rows.getMetaData();for(int i=1;i<=fields.getColumnCount();i++){
                    String name=definition.getValue().get(i-1);int type=fields.getColumnType(i);
                    if(fields.isNullable(i)!=java.sql.ResultSetMetaData.columnNoNulls||type!=(name.equals("generation")||name.equals("run_id")?java.sql.Types.VARCHAR:name.equals("freeze_run_id")?java.sql.Types.VARBINARY:java.util.Set.of("revision","writer_epoch","catalog_revision").contains(name)?java.sql.Types.BIGINT:java.sql.Types.INTEGER))throw new SQLException("路由围栏正式列形状不符");
                    if((name.equals("generation")||name.equals("run_id"))&&fields.getPrecision(i)<36)throw new SQLException("路由原件列不能容纳UUID");
                }
            }}
            var keys=new TreeMap<Short,String>();String schema;try{schema=connection.getSchema();}catch(java.sql.SQLFeatureNotSupportedException unsupported){schema=null;}
            String table=connection.getMetaData().storesUpperCaseIdentifiers()?definition.getKey().toUpperCase(java.util.Locale.ROOT):definition.getKey();
            try(var rows=connection.getMetaData().getPrimaryKeys(connection.getCatalog(),schema,table)){while(rows.next())keys.put(rows.getShort("KEY_SEQ"),rows.getString("COLUMN_NAME").toLowerCase(java.util.Locale.ROOT));}
            if(!List.copyOf(keys.values()).equals(List.of(definition.getKey().equals("route_meta")?"id":"zone_id")))throw new SQLException("SQL路由围栏主键不符");
        }
    }
    /** 锁住涉及的全部玩家行。行还不存在的（建角、导入）锁不住，由插入时的主键与唯一键挡重复。 */
    public static void lock(Connection connection,Collection<Long> players,int timeout)throws SQLException{
        var ordered=ordered(connection,players,timeout);
        long until=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(timeout);
        requireMeta(connection,left(until),true);
        for(long player:ordered){
            try(var statement=connection.prepareStatement("SELECT zone_id FROM player WHERE player_id=? FOR UPDATE")){
                statement.setQueryTimeout(left(until));statement.setObject(1,u64(player));
                try(var rows=statement.executeQuery()){if(rows.next()&&home(rows,1)==0)throw new SQLException("SQL角色归属区损坏");}
            }
        }
        left(until);
    }
    /**
     * 查归属区：一条普通读，不加锁。缺行与 0 在结果里省略；NULL、负值与超出 uint32 的是坏数据，整次拒绝。
     * 返回玩家行里记的原始区（uint32 位模式），没有按合服解析；调用方持有本事务并负责提交/回滚。
     */
    public static Map<Long,Integer> readCurrentHomes(Connection connection,Collection<Long> players,int timeout)throws SQLException{
        var ordered=ordered(connection,players,timeout);
        long until=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(timeout);
        requireMeta(connection,left(until),true);
        var homes=new HashMap<Long,Integer>();
        try(var statement=connection.prepareStatement("SELECT player_id,zone_id FROM player WHERE player_id IN ("+String.join(",",Collections.nCopies(ordered.size(),"?"))+")")){
            statement.setQueryTimeout(left(until));int index=1;for(long player:ordered)statement.setObject(index++,u64(player));
            try(var rows=statement.executeQuery()){while(rows.next()){long home=home(rows,2);if(home!=0)homes.put(Long.parseUnsignedLong(rows.getString(1)),(int)home);}}
        }
        left(until);return Map.copyOf(homes);
    }
    private static TreeSet<Long> ordered(Connection connection,Collection<Long> players,int timeout)throws SQLException{
        if(connection.getAutoCommit()||timeout<=0||players.isEmpty()||players.size()>MAX_PLAYERS)throw new SQLException("路由核对缺少有界事务或完整角色集合");
        var ordered=new TreeSet<Long>(Long::compareUnsigned);ordered.addAll(players);
        if(ordered.contains(0L))throw new SQLException("角色零号没有归属");
        com.game.common.sql.AuthorityConnection.require(connection);
        return ordered;
    }
    private static long home(java.sql.ResultSet rows,int column)throws SQLException{
        long value=rows.getLong(column);if(rows.wasNull()||value<0||value>0xffff_ffffL)throw new SQLException("SQL角色归属区损坏");return value;
    }

    private static int left(long until)throws java.sql.SQLTimeoutException{long nanos=until-System.nanoTime();if(nanos<=0||Thread.currentThread().isInterrupted())throw new java.sql.SQLTimeoutException("路由事务预算耗尽或已取消");return (int)Math.max(1,java.util.concurrent.TimeUnit.NANOSECONDS.toSeconds(nanos+999_999_999L));}
    public static void requireMeta(Connection connection,int timeout,boolean shared)throws SQLException{
        try(var statement=connection.prepareStatement("SELECT generation,writable,fence_shards FROM route_meta WHERE id=1")){
            statement.setQueryTimeout(timeout);
            try(var rows=statement.executeQuery()){
                if(!rows.next())throw new SQLException("缺少显式初始化的SQL路由meta，禁止从缓存推断归属");
                String generation=rows.getString(1);String writable=rows.getString(2);int shards=rows.getInt(3);
                try{if(!UUID.fromString(generation).toString().equals(generation)||generation.equals("00000000-0000-0000-0000-000000000000"))throw new IllegalArgumentException();}
                catch(RuntimeException invalid){throw new SQLException("SQL路由世代原件无效");}
                if(!"1".equals(writable)||shards!=FENCE_SHARDS)throw new SQLException("SQL路由写者冻结或围栏分片契约不符");
            }
        }
    }
}
