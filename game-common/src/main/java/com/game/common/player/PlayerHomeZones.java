package com.game.common.player;

import com.game.common.deadline.Deadline;
import com.game.common.zone.MergedZoneResolver;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link HomeZones} 的生产实现：{@code game.player.zone_id}（建角时会话所在的 zone，合服不改它）沿合服映射解析到的最终区，
 * 同 mmorpg data_service 的 {@code GetPlayerHomeZone / BatchGetPlayerHomeZone}。映射和角色在同一个事务里读，不经缓存。
 *
 * <p>查询预算取 {@code min(单次超时, 请求剩余预算)}：单次超时缺省 {@link #DEFAULT_TIMEOUT}（基线三处都是 1500 ms：
 * homezone.go:31-33、guild home_zone.go:28、trade home_zone.go:77-79 / constants.go:71），请求预算仍能截断它。
 * JDBC 的查询超时以秒为单位，实际按这个预算向上取整到秒（{@link PlayerProfiles} 的口径）。
 * 查不到行或 zone_id = 0 → 缺项；SQL 出错、映射表写坏了或预算用完 → {@code DependencyException}。
 */
public final class PlayerHomeZones implements HomeZones {

    /** 单次查询的缺省上限（基线 HomeZoneLookupTimeout = 1500 ms）。 */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofMillis(1_500);

    private final long timeoutMillis;
    private final javax.sql.DataSource authoritySource;
    /** 生产 SQL 读侧：全局写闸、玩家行与合服映射在同一个事务里读。 */
    public PlayerHomeZones(javax.sql.DataSource source,Duration timeout){
        if(timeout.isNegative()||timeout.isZero())throw new IllegalArgumentException("归属区查询预算必须为正");
        authoritySource=java.util.Objects.requireNonNull(source);timeoutMillis=timeout.toMillis();
    }
    public PlayerHomeZones(javax.sql.DataSource source){this(source,DEFAULT_TIMEOUT);}

    @Override
    public Map<Long, Integer> homeZones(List<Long> playerIds, Deadline deadline) {
        return authoritative(playerIds, Deadline.after(Math.min(timeoutMillis, deadline.remainingMillis())));
    }
    private Map<Long,Integer> authoritative(List<Long> players,Deadline budget){
        if(players.isEmpty())return Map.of();
        try(var connection=authoritySource.getConnection()){
            int network=connection.getNetworkTimeout(),isolation=connection.getTransactionIsolation();boolean auto=connection.getAutoCommit();
            if(budget.expired())throw new java.sql.SQLException("home查询预算已经耗尽");
            connection.setNetworkTimeout(Runnable::run,(int)Math.max(1,Math.min(3000,budget.remainingMillis())));
            connection.setTransactionIsolation(java.sql.Connection.TRANSACTION_READ_COMMITTED);connection.setAutoCommit(false);
            try{
                int timeout=(int)Math.max(1,Math.min(3,(budget.remainingMillis()+999)/1000));
                Map<Long,Integer> zones=new HashMap<>(PlayerRouteAuthority.readCurrentHomes(connection,players,timeout));
                MergedZoneResolver merged=MergedZoneResolver.read(connection,timeout);
                zones.replaceAll((player,zone)->merged.resolveFinalZone(zone));
                if(budget.expired())throw new java.sql.SQLException("home查询预算已经耗尽");connection.commit();return Map.copyOf(zones);
            }catch(java.sql.SQLException|RuntimeException failure){try{connection.rollback();}catch(java.sql.SQLException rollback){failure.addSuppressed(rollback);}throw failure;}
            finally{if(!connection.isClosed()){connection.setAutoCommit(auto);connection.setTransactionIsolation(isolation);connection.setNetworkTimeout(Runnable::run,network);}}
        }catch(java.sql.SQLException failure){throw new com.game.common.deadline.Deadline.DependencyException("SQL归属原件不可用或全局写闸已关",failure);}
    }
}
