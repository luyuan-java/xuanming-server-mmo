package com.game.common.player;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

/** 明确维护命令的初始化：播种 route_meta 那一行（全局写闸与世代）。不在任何服务启动或缺行恢复中调用。 */
public final class RouteAuthorityInitializer {
    private RouteAuthorityInitializer(){}
    /** 显式离线schema装配可注入独立主体；实际连接身份仍须读回一致，normal不得持有该凭据。 */
    public static void initialize(Connection connection,String generation,String schemaPrincipal)throws SQLException{
        UUID id=UUID.fromString(generation);if(!id.toString().equals(generation)||id.equals(new UUID(0,0)))throw new IllegalArgumentException("初始化需要新的非零规范世代UUID");
        requirePrincipal(connection,schemaPrincipal);
        for(String table:java.util.List.of("writer_registry","sql_writer_drain_run"))try(var s=connection.createStatement();var r=s.executeQuery("SELECT 1 FROM "+table+" LIMIT 1")){if(r.next())throw new SQLException("已有writer或维护run，拒绝fresh初始化");}
        if(!connection.getAutoCommit())throw new SQLException("路由初始化必须使用独立连接事务");
        connection.setAutoCommit(false);
        try{
            try(var statement=connection.prepareStatement("INSERT INTO route_meta(id,generation,writable,fence_shards,writer_epoch,catalog_revision,freeze_run_id) VALUES(1,?,1,64,1,1,?) ON DUPLICATE KEY UPDATE id=id")){statement.setQueryTimeout(5);statement.setString(1,generation);statement.setBytes(2,new byte[0]);statement.executeUpdate();}
            // 已有的一行只有世代相同、写闸开着才算重跑；冻结着的要走经审核的解冻或全库恢复，初始化不能代替。
            try(var statement=connection.prepareStatement("SELECT generation,writable,fence_shards FROM route_meta WHERE id=1 FOR UPDATE")){statement.setQueryTimeout(5);try(var rows=statement.executeQuery()){
                if(!rows.next()||!generation.equals(rows.getString(1))||!"1".equals(rows.getString(2))||rows.getInt(3)!=PlayerRouteAuthority.FENCE_SHARDS)throw new SQLException("路由世代已有不同原件或写闸已冻结，禁止自动修复或替换");
            }}
            connection.commit();
        }catch(SQLException|RuntimeException failure){try{connection.rollback();}catch(SQLException rollback){failure.addSuppressed(rollback);connection.close();}throw failure;}
        finally{if(!connection.isClosed())connection.setAutoCommit(true);}
    }
    private static void requirePrincipal(Connection connection,String schemaPrincipal)throws SQLException{
        if(schemaPrincipal==null||schemaPrincipal.isBlank())throw new SQLException("初始化仅允许独立fresh-prestart schema主体");
        try(var s=connection.createStatement();var r=s.executeQuery("SELECT CURRENT_USER()")){if(!r.next()||!schemaPrincipal.equals(r.getString(1)))throw new SQLException("实际schema主体不符");}
    }
}
