package com.game.common.player;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.common.deadline.Deadline;
import com.game.common.deadline.Deadline.DependencyException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 归属区 = player.zone_id 沿合服映射解析到的最终区（team D5、guild D3、trade T3）。基线 homezone_test / service_test.go:305
 * TestDataServiceHomeZone、trade home_zone_test.go 的 Java 对应。
 */
class PlayerHomeZonesTest {

    /** 大于 Long.MAX_VALUE 的玩家号（uint64 位模式）。 */
    private static final long BIG = 0x8000_0000_0000_0001L;

    @Test
    void 查询失败抛依赖故障_交给调用方按故障处理() throws Exception {
        var source=org.mockito.Mockito.mock(javax.sql.DataSource.class);
        org.mockito.Mockito.when(source.getConnection()).thenThrow(new java.sql.SQLException("db down"));
        HomeZones down = new PlayerHomeZones(source);
        assertThatThrownBy(() -> down.homeZones(List.of(1L), Deadline.after(3500))).isInstanceOf(DependencyException.class);
        assertThatThrownBy(() -> down.homeZoneOf(1L, Deadline.after(3500))).isInstanceOf(DependencyException.class);
    }

    @Test
    void 查询预算取单次超时与请求剩余预算的较小者_缺省单次1500毫秒() throws Exception {
        assertThat(PlayerHomeZones.DEFAULT_TIMEOUT).isEqualTo(Duration.ofMillis(1500));
        var db=new HomeSql(Map.of());
        List<Integer> budgets=new ArrayList<>();
        org.mockito.Mockito.doAnswer(call->{budgets.add(call.getArgument(1));return null;}).when(db.connection)
                .setNetworkTimeout(org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.anyInt());
        HomeZones zones = new PlayerHomeZones(db.source());
        zones.homeZones(List.of(1L), Deadline.after(60_000));
        assertThat(budgets.getFirst()).isBetween(1000, 1500);
        budgets.clear();
        zones.homeZones(List.of(1L), Deadline.after(900));
        assertThat(budgets.getFirst()).isLessThanOrEqualTo(900);
        assertThatThrownBy(() -> zones.homeZones(List.of(1L), Deadline.after(0))).as("请求预算已用完").isInstanceOf(DependencyException.class);
    }

    @Test
    void 单次超时必须为正() {
        var source=org.mockito.Mockito.mock(javax.sql.DataSource.class);
        assertThatThrownBy(() -> new PlayerHomeZones(source, Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PlayerHomeZones(source, Duration.ofMillis(-1))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 单人查询_缺项与0都按0_无符号号与区原样() {
        List<List<Long>> asked = new ArrayList<>();
        HomeZones zones = (ids, d) -> {
            asked.add(ids);
            return Map.of(BIG, -1, 2L, 0);
        };
        assertThat(zones.homeZoneOf(BIG, Deadline.after(3500))).as("zone_id 是 uint32 位模式").isEqualTo(-1);
        assertThat(zones.homeZoneOf(2L, Deadline.after(3500))).as("zone_id = 0 → 未知").isZero();
        assertThat(zones.homeZoneOf(3L, Deadline.after(3500))).as("没有行 → 未知").isZero();
        assertThat(asked).containsExactly(List.of(BIG), List.of(2L), List.of(3L));
        HomeZones nullMap = (ids, d) -> null;
        assertThat(nullMap.homeZoneOf(1L, Deadline.after(3500))).as("实现返回 null 也按未知").isZero();
    }

    @Test void 归属区一条普通读取回全部角色_zero与缺行只省略_uint32原样() throws Exception {
        var homes=new java.util.HashMap<Long,Long>();homes.put(1L,3L);homes.put(2L,0L);homes.put(BIG,0xffff_ffffL);
        var db=new HomeSql(homes);
        Map<Long,Integer> got=PlayerRouteAuthority.readCurrentHomes(db.connection,List.of(BIG,3L,2L,1L),2);
        assertThat(got).containsExactlyInAnyOrderEntriesOf(Map.of(1L,3,BIG,-1));
        assertThat(db.events).containsExactly("CURRENT","META","HOMES:1,2,3,"+Long.toUnsignedString(BIG));
        assertThat(db.timeouts).allSatisfy(seconds->assertThat(seconds).isBetween(1,2));
        org.mockito.Mockito.verify(db.fence).requireNormalTransaction();
        assertThatThrownBy(()->got.put(4L,4)).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test void 合服之后答最终区_映射和角色在同一事务里读_写坏的映射按故障() throws Exception {
        var db=new HomeSql(Map.of(1L,5L,2L,7L,3L,9L));db.merges=new long[][]{{5,6},{6,7}};
        assertThat(new PlayerHomeZones(db.source()).homeZones(List.of(1L,2L,3L),Deadline.after(10_000)))
                .containsExactlyInAnyOrderEntriesOf(Map.of(1L,7,2L,7,3L,9));
        assertThat(db.events).endsWith("HOMES:1,2,3","MERGED");
        org.mockito.Mockito.verify(db.connection).commit();
        db.merges=new long[][]{{5,6},{6,5}};
        assertThatThrownBy(()->new PlayerHomeZones(db.source()).homeZones(List.of(1L),Deadline.after(10_000))).isInstanceOf(DependencyException.class);
        org.mockito.Mockito.verify(db.connection).rollback();
    }

    @Test void 写事务只按无符号升序锁玩家行_已经合走的区照常放行() throws Exception {
        var db=new HomeSql(Map.of(1L,5L,2L,5L,BIG,6L));db.merges=new long[][]{{5,6}};
        PlayerRouteAuthority.lock(db.connection,List.of(BIG,2L,1L),2);
        assertThat(db.events).containsExactly("CURRENT","META","P:1","P:2","P:"+Long.toUnsignedString(BIG));
    }

    @Test void authoritySource生产构造将zero和缺行交给业务缺项_同事务提交恢复状态() throws Exception {
        var db=new HomeSql(Map.of(1L,3L,2L,0L));db.auto.set(true);
        assertThat(new PlayerHomeZones(db.source()).homeZones(List.of(1L,2L,3L),Deadline.after(10_000)))
                .containsExactlyInAnyOrderEntriesOf(Map.of(1L,3));
        org.mockito.Mockito.verify(db.connection).commit();
        org.mockito.Mockito.verify(db.connection,org.mockito.Mockito.never()).rollback();
        assertThat(db.auto.get()).isTrue();org.mockito.Mockito.verify(db.connection).close();
    }

    @Test void 全局写闸关着时_归属区不答_写锁也不给() throws Exception {
        var frozen=new HomeSql(Map.of(1L,3L));frozen.writable=false;
        assertThatThrownBy(()->PlayerRouteAuthority.readCurrentHomes(frozen.connection,List.of(1L),2)).isInstanceOf(java.sql.SQLException.class);
        assertThatThrownBy(()->PlayerRouteAuthority.lock(frozen.connection,List.of(1L),2)).isInstanceOf(java.sql.SQLException.class);
        assertThat(frozen.events).containsExactly("CURRENT","META","CURRENT","META");
    }

    @Test void CURRENT查询SQLNULL负值与越uint32仍拒绝_零号与无预算也拒绝() throws Exception {
        for(Long corrupt:java.util.Arrays.asList(null,-1L,0x1_0000_0000L)){
            var rows=new java.util.HashMap<Long,Long>();rows.put(1L,corrupt);var db=new HomeSql(rows);
            assertThatThrownBy(()->PlayerRouteAuthority.readCurrentHomes(db.connection,List.of(1L),2)).isInstanceOf(java.sql.SQLException.class);
            assertThatThrownBy(()->PlayerRouteAuthority.lock(db.connection,List.of(1L),2)).isInstanceOf(java.sql.SQLException.class);
        }
        var db=new HomeSql(Map.of());
        assertThatThrownBy(()->PlayerRouteAuthority.readCurrentHomes(db.connection,List.of(0L),2)).isInstanceOf(java.sql.SQLException.class);
        assertThatThrownBy(()->PlayerRouteAuthority.readCurrentHomes(db.connection,List.of(1L),0)).isInstanceOf(java.sql.SQLException.class);
        org.mockito.Mockito.verifyNoInteractions(db.fence);
    }

    @Test void 写者门禁拒绝先于任何SQL() throws Exception {
        var stopped=new HomeSql(Map.of(1L,3L));
        org.mockito.Mockito.doThrow(new java.sql.SQLException("boot退役","40001")).when(stopped.fence).requireNormalTransaction();
        assertThatThrownBy(()->PlayerRouteAuthority.readCurrentHomes(stopped.connection,List.of(1L),2)).isInstanceOf(java.sql.SQLException.class);
        assertThat(stopped.events).isEmpty();
        org.mockito.Mockito.verify(stopped.connection,org.mockito.Mockito.never()).prepareStatement(org.mockito.ArgumentMatchers.anyString());
    }

    @Test void 写锁拒绝归属区为零的角色_还没有行的放行给建角() throws Exception {
        var zero=new HomeSql(Map.of(1L,0L));
        assertThatThrownBy(()->PlayerRouteAuthority.lock(zero.connection,List.of(1L),2)).isInstanceOf(java.sql.SQLException.class).hasMessageContaining("归属区损坏");
        var missing=new HomeSql(Map.of());
        PlayerRouteAuthority.lock(missing.connection,List.of(1L),2);
        assertThat(missing.events).containsExactly("CURRENT","META","P:1");
    }

    /** 只提供确定的 JDBC 结果；真实CURRENT入口仍调用Connection.unwrap(Fence)。 */
    private static final class HomeSql {
        final java.sql.Connection connection=org.mockito.Mockito.mock(java.sql.Connection.class);
        final com.game.common.sql.AuthorityConnection.Fence fence=org.mockito.Mockito.mock(com.game.common.sql.AuthorityConnection.Fence.class);
        final java.util.concurrent.atomic.AtomicBoolean auto=new java.util.concurrent.atomic.AtomicBoolean(false);
        final List<String> events=new ArrayList<>();final List<Integer> timeouts=new ArrayList<>();
        final Map<Long,Long> homes;boolean writable=true;long[][] merges={};
        HomeSql(Map<Long,Long> homes)throws Exception{
            this.homes=new java.util.HashMap<>(homes);
            org.mockito.Mockito.when(connection.getAutoCommit()).thenAnswer(call->auto.get());
            org.mockito.Mockito.doAnswer(call->{auto.set(call.getArgument(0));return null;}).when(connection).setAutoCommit(org.mockito.ArgumentMatchers.anyBoolean());
            org.mockito.Mockito.when(connection.unwrap(com.game.common.sql.AuthorityConnection.Fence.class)).thenReturn(fence);
            org.mockito.Mockito.doAnswer(call->{events.add("CURRENT");return null;}).when(fence).requireNormalTransaction();
            org.mockito.Mockito.when(connection.prepareStatement(org.mockito.ArgumentMatchers.anyString())).thenAnswer(call->statement(call.getArgument(0)));
        }
        javax.sql.DataSource source()throws Exception{
            var source=org.mockito.Mockito.mock(javax.sql.DataSource.class);
            org.mockito.Mockito.when(source.getConnection()).thenReturn(connection);return source;
        }
        private java.sql.PreparedStatement statement(String sql)throws Exception{
            var ps=org.mockito.Mockito.mock(java.sql.PreparedStatement.class);List<Long> asked=new ArrayList<>();
            org.mockito.Mockito.doAnswer(call->{asked.add(call.<Number>getArgument(1).longValue());return null;}).when(ps).setObject(org.mockito.ArgumentMatchers.anyInt(),org.mockito.ArgumentMatchers.any());
            org.mockito.Mockito.doAnswer(call->{timeouts.add(call.getArgument(0));return null;}).when(ps).setQueryTimeout(org.mockito.ArgumentMatchers.anyInt());
            org.mockito.Mockito.when(ps.executeQuery()).thenAnswer(call->{
                var rows=org.mockito.Mockito.mock(java.sql.ResultSet.class);
                if(sql.equals("SELECT generation,writable,fence_shards FROM route_meta WHERE id=1")){
                    events.add("META");org.mockito.Mockito.when(rows.next()).thenReturn(true,false);
                    org.mockito.Mockito.when(rows.getString(1)).thenReturn("e0bded15-6e55-438c-b067-55ac20decc4e");
                    org.mockito.Mockito.when(rows.getString(2)).thenReturn(writable?"1":"0");
                    org.mockito.Mockito.when(rows.getInt(3)).thenReturn(PlayerRouteAuthority.FENCE_SHARDS);
                }else if(sql.equals("SELECT zone_id FROM player WHERE player_id=? FOR UPDATE")){
                    long id=asked.getFirst();events.add("P:"+Long.toUnsignedString(id));
                    org.mockito.Mockito.when(rows.next()).thenReturn(homes.containsKey(id),false);
                    Long value=homes.get(id);org.mockito.Mockito.when(rows.getLong(1)).thenReturn(value==null?0L:value);
                    org.mockito.Mockito.when(rows.wasNull()).thenReturn(value==null);
                }else if(sql.equals("SELECT player_id,zone_id FROM player WHERE player_id IN ("+String.join(",",java.util.Collections.nCopies(asked.size(),"?"))+")")){
                    events.add("HOMES:"+String.join(",",asked.stream().map(Long::toUnsignedString).toList()));
                    var found=asked.stream().filter(homes::containsKey).toList();int[] at={-1};
                    org.mockito.Mockito.when(rows.next()).thenAnswer(next->++at[0]<found.size());
                    org.mockito.Mockito.when(rows.getString(1)).thenAnswer(get->Long.toUnsignedString(found.get(at[0])));
                    org.mockito.Mockito.when(rows.getLong(2)).thenAnswer(get->{Long value=homes.get(found.get(at[0]));return value==null?0L:value;});
                    org.mockito.Mockito.when(rows.wasNull()).thenAnswer(get->homes.get(found.get(at[0]))==null);
                }else if(sql.equals("SELECT zone_id,target_zone FROM zone_merged_into")){
                    events.add("MERGED");int[] merge={-1};
                    org.mockito.Mockito.when(rows.next()).thenAnswer(next->++merge[0]<merges.length);
                    org.mockito.Mockito.when(rows.getLong(1)).thenAnswer(get->merges[merge[0]][0]);
                    org.mockito.Mockito.when(rows.getLong(2)).thenAnswer(get->merges[merge[0]][1]);
                }else throw new AssertionError("未声明的查询："+sql);
                return rows;
            });return ps;
        }
    }
}
