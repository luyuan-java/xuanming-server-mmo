package com.game.player.store;

import static org.junit.jupiter.api.Assertions.*;

import com.game.common.deadline.Deadline;
import com.game.common.player.PlayerHomeZones;
import com.game.common.player.PlayerRouteAuthority;
import com.game.common.player.RouteAuthorityInitializer;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/** 正式DDL、显式初始化与真实事务。缺省H2仅验证SQL行为；game.it.mysql真TiDB运行才提供TiDB锁证据。 */
class PlayerRouteAuthoritySqlTest {
    private static final Duration BUDGET=Duration.ofSeconds(5);
    @Test void 缺meta拒绝建角_不自动补原件()throws Exception{
        try(var f=new PlayerTradeStoreTest.Fixture()){
            f.sql.update("DELETE FROM route_meta");assertThrows(RuntimeException.class,()->f.player(1,"seller"));assertEquals(0,f.count("player"));
            if(f.endpoint!=null)try(var connection=f.schemaConnection()){assertThrows(SQLException.class,()->RouteAuthorityInitializer.initialize(connection,UUID.randomUUID().toString(),schemaPrincipal(connection)));}
        }
    }
    @Test void 初始化只能以同一世代重跑_换世代或已冻结都拒绝()throws Exception{
        try(var f=new PlayerTradeStoreTest.Fixture()){
            String generation=f.sql.queryForObject("SELECT generation FROM route_meta WHERE id=1",String.class);
            try(var connection=f.schemaConnection()){if(f.endpoint==null)RouteAuthorityInitializer.initialize(connection,generation,schemaPrincipal(connection));else assertThrows(SQLException.class,()->RouteAuthorityInitializer.initialize(connection,generation,schemaPrincipal(connection)));assertThrows(SQLException.class,()->RouteAuthorityInitializer.initialize(connection,UUID.randomUUID().toString(),schemaPrincipal(connection)));}
            f.sql.update("UPDATE route_meta SET writable=0 WHERE id=1");try(var connection=f.schemaConnection()){assertThrows(SQLException.class,()->RouteAuthorityInitializer.initialize(connection,generation,schemaPrincipal(connection)));}
            assertEquals(0,f.sql.queryForObject("SELECT writable FROM route_meta WHERE id=1",Integer.class));
        }
    }
    @Test void 同一个区的两名玩家各锁各的行_写事务互不等待()throws Exception{
        try(var f=new PlayerTradeStoreTest.Fixture()){
            f.player(1,"seller");f.player(2,"buyer");
            var tx=new TransactionTemplate(f.manager);tx.setTimeout(10);
            tx.executeWithoutResult(status->{
                f.players.lockRoutes(List.of(1L));
                // 第一笔还没提交；以前两笔都要锁住本区的围栏行，这里会等到超时
                assertDoesNotThrow(()->java.util.concurrent.CompletableFuture.runAsync(()->lock(f,List.of(2L))).get(5,TimeUnit.SECONDS));
            });
        }
    }
    @Test void 不停服合服只写一行映射_源区玩家照常夺权和提交_归属区读成最终区_撤销后读回原区()throws Exception{
        try(var f=new PlayerTradeStoreTest.Fixture()){
            f.player(1,"seller");var homes=new PlayerHomeZones(f.source);
            f.sql.update("INSERT INTO zone_merged_into(zone_id,target_zone,run_id,revision) VALUES(7,2,?,1),(2,3,?,1)",UUID.randomUUID().toString(),UUID.randomUUID().toString());
            assertEquals(3,homes.homeZoneOf(1,Deadline.after(3000)));
            assertInstanceOf(PlayerStore.ClaimResult.Claimed.class,f.players.claimOwnership(1,BUDGET));lock(f,List.of(1L));
            assertEquals(7,f.row(1).getZoneId());
            f.sql.update("DELETE FROM zone_merged_into");assertEquals(7,homes.homeZoneOf(1,Deadline.after(3000)));
        }
    }
    @Test void SQLmeta冻结拒绝夺权和全员事务_资产与旧E不变()throws Exception{
        try(var f=new PlayerTradeStoreTest.Fixture()){
            f.player(1,"seller");var before=f.row(1);f.sql.update("UPDATE route_meta SET writable=0 WHERE id=1");assertThrows(RuntimeException.class,()->f.players.claimOwnership(1,BUDGET));assertEquals(before.getOwnerEpoch(),f.sql.queryForObject("SELECT owner_epoch FROM player WHERE player_id=1",Long.class));assertEquals(before.getOwnerRevision(),f.sql.queryForObject("SELECT owner_revision FROM player WHERE player_id=1",Long.class));
        }
    }
    @Test void 全员跨zone反向输入及uint64高半区P并发不死锁()throws Exception{
        try(var f=new PlayerTradeStoreTest.Fixture()){
            long high=Long.MIN_VALUE+7;f.player(1,"seller");
            // H2的BIGINT UNSIGNED仍只有有符号64位；本例单独扩夹具列，保留真实高半区契约且不跳过。
            if(f.endpoint==null)f.sql.execute("ALTER TABLE player ALTER COLUMN player_id DECIMAL(20,0)");
            // 直接以uint64 JDBC绑定造高半区P，验证本路由锁接缝，不借MyBatis有符号Long映射假造覆盖。
            f.sql.update("INSERT INTO player(player_id,account,zone_id,name,name_key,class_id,gender,created_at,updated_at) VALUES(?,'buyer',2,'高号','高号',1,1,1,1)",PlayerRouteAuthority.u64(high));
            var barrier=new CyclicBarrier(2);try(var threads=Executors.newFixedThreadPool(2)){
                var a=threads.submit(()->{barrier.await();lock(f,List.of(high,1L));return true;});var b=threads.submit(()->{barrier.await();lock(f,List.of(1L,high));return true;});assertTrue(a.get(10,TimeUnit.SECONDS));assertTrue(b.get(10,TimeUnit.SECONDS));
            }
            assertEquals(2,new PlayerHomeZones(f.source).homeZoneOf(high,Deadline.after(3000)));
        }
    }
    private static void lock(PlayerTradeStoreTest.Fixture f,List<Long> players){var tx=new TransactionTemplate(f.manager);tx.setTimeout(5);tx.execute(status->new org.springframework.jdbc.core.JdbcTemplate(f.source).execute((ConnectionCallback<Void>)connection->{PlayerRouteAuthority.lock(connection,players,3);return null;}));}
    private static String schemaPrincipal(java.sql.Connection connection)throws SQLException{try(var statement=connection.createStatement();var rows=statement.executeQuery("SELECT CURRENT_USER()")){if(!rows.next())throw new SQLException("缺实际schema主体");return rows.getString(1);}}
}
