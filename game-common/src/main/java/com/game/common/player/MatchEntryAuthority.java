package com.game.common.player;

import java.sql.*;
import java.util.Collection;
import java.util.HashSet;
import com.game.proto.guild.GuildTrialLaunchOriginal;
import com.game.proto.guild.GuildTrialLobbyView;

/** 已持完整route/P后的入场互斥；只消费既有票与Team/Trial原launch，不另建占位或从当前owner补权。 */
public final class MatchEntryAuthority {
    private MatchEntryAuthority(){}
    private static boolean exists(Connection c,int timeout,String sql,Object...args)throws SQLException{
        try(var q=c.prepareStatement(sql)){q.setQueryTimeout(timeout);for(int i=0;i<args.length;i++)q.setObject(i+1,args[i]);try(var rows=q.executeQuery()){return rows.next();}}
    }
    /** 「角色被占着」是业务拒绝，与库出错分开；inBattle = 占着的是一张已建房还没结清的票，其余是排队、成局中、整队或历练。 */
    public static final class OccupiedException extends SQLException{
        private final boolean inBattle;
        public OccupiedException(String message,boolean inBattle){super(message);this.inBattle=inBattle;}
        public boolean inBattle(){return inBattle;}
        /** 事务外壳会把原因包起来：沿 cause 链找，没有就回 null。 */
        public static OccupiedException in(Throwable failure){
            for(int depth=0;failure!=null&&depth<16;failure=failure.getCause(),depth++)if(failure instanceof OccupiedException found)return found;
            return null;
        }
    }
    private enum TicketHold{FREE,BATTLE,OTHER}
    /** 只认空票的入口共用的读票：上一局已结清的票当场放掉再判。 */
    private static TicketHold ticketHold(Connection c,long player,int timeout)throws SQLException{
        int state;
        try(var q=c.prepareStatement("SELECT state FROM match_global_ticket WHERE player_id=?")){
            q.setQueryTimeout(timeout);q.setObject(1,PlayerRouteAuthority.u64(player));
            try(var row=q.executeQuery()){
                if(!row.next())return TicketHold.FREE;
                state=row.getInt(1);if(row.wasNull())return TicketHold.OTHER;
            }
        }
        if(state==4||state==3&&releaseFinishedTicket(c,player,timeout))return TicketHold.FREE;
        return state==3?TicketHold.BATTLE:TicketHold.OTHER;
    }
    /**
     * 放掉上一局的票：这一局已有永久终局，且（COMPLETE 时）本人这一局的结算已被收件箱永久入账。没终局、没入账、归属不符都回 false，票原样留着。
     * 只认库里的原件，不问 battle 节点——房间不在证明不了个人到账，那一支只归 match 的后台巡检。收件箱与匹配同库，直接读它的永久收据，
     * 不等 match 的结算发件箱下一次查单。调用方须已持本人 P 锁。逐条主键点读，不写成相关子查询：半连接可能把整张完赛表扫一遍。
     */
    public static boolean releaseFinishedTicket(Connection c,long player,int timeout)throws SQLException{
        if(c.getAutoCommit()||player==0)throw new SQLException("放上一局的票需要持P原事务");
        Object id=PlayerRouteAuthority.u64(player),battle,revision;String account;
        try(var q=c.prepareStatement("SELECT formation_id,owner_account,owner_revision FROM match_global_ticket WHERE player_id=? AND state=3")){
            q.setQueryTimeout(timeout);q.setObject(1,id);
            try(var row=q.executeQuery()){
                if(!row.next()||row.getString(1)==null||row.getString(2)==null||row.getString(3)==null)return false;
                battle=PlayerRouteAuthority.u64(Long.parseUnsignedLong(row.getString(1)));account=row.getString(2);
                revision=PlayerRouteAuthority.u64(Long.parseUnsignedLong(row.getString(3)));
            }
        }
        int decision;
        try(var q=c.prepareStatement("SELECT terminal_decision FROM match_battle_completion WHERE battle_id=? AND outcome_protocol_version=1")){
            q.setQueryTimeout(timeout);q.setObject(1,battle);
            try(var row=q.executeQuery()){decision=row.next()?row.getInt(1):0;}
        }
        if(decision!=1&&decision!=2)return false;
        if(decision==1&&!exists(c,timeout,"SELECT 1 FROM match_battle_player_completion WHERE battle_id=? AND player_id=? AND owner_account=? AND owner_revision=? AND applied=1",battle,id,account,revision)
                // 2 = PLAYER_INBOX_PRODUCER_MATCH / PLAYER_INBOX_ITEM_APPLIED
                &&!exists(c,timeout,"SELECT 1 FROM player_inbox_item WHERE shard=? AND player_id=? AND producer_kind=2 AND request_id=? AND owner_account=? AND owner_revision=? AND state=2",
                    com.game.common.inbox.InboxShards.rowShard(player),id,battle,account,revision))return false;
        try(var q=c.prepareStatement("UPDATE match_global_ticket SET state=4 WHERE player_id=? AND state=3 AND formation_id=?")){
            q.setQueryTimeout(timeout);q.setObject(1,id);q.setObject(2,battle);return q.executeUpdate()==1;
        }
    }
    public static boolean occupied(Connection c,long player,String ownTeam,long ownTrial,int timeout)throws SQLException{
        if(c.getAutoCommit()||player==0||ownTeam==null)throw new SQLException("入场互斥需要全员原事务");
        return ticketHold(c,player,timeout)!=TicketHold.FREE||launchOccupied(c,player,ownTeam,ownTrial,timeout)||trialSlotOccupied(c,player,ownTrial,null,timeout);
    }
    public static void requireFree(Connection c,Collection<Long> players,String ownTeam,long ownTrial,int timeout)throws SQLException{
        if(c.getAutoCommit()||ownTeam==null)throw new SQLException("入场互斥需要全员原事务");
        for(long player:players){
            if(player==0)throw new SQLException("入场互斥需要全员原事务");
            var hold=ticketHold(c,player,timeout);
            if(hold!=TicketHold.FREE)throw new OccupiedException("角色已有未终局匹配票",hold==TicketHold.BATTLE);
            requireNoPendingLaunches(c,java.util.List.of(player),ownTeam,ownTrial,timeout);
        }
    }
    public static void requireNoPendingLaunches(Connection c,Collection<Long> players,String ownTeam,long ownTrial,int timeout)throws SQLException{
        if(c.getAutoCommit()||ownTeam==null)throw new SQLException("入场互斥需要原事务");
        for(long player:players)if(launchOccupied(c,player,ownTeam,ownTrial,timeout)
                ||trialSlotOccupied(c,player,ownTrial,null,timeout))throw new OccupiedException("角色已有另一个未终局原launch或历练大厅",false);
    }

    /** 首次历练launch尚未存在，只能以已持全P/G/大厅锁的完整同意原件排除自己的真实大厅。 */
    public static void requireFreeForTrial(Connection c,GuildTrialLaunchOriginal original,int timeout)throws SQLException{
        if(c.getAutoCommit())throw new SQLException("历练入场互斥需要原事务");
        validateOriginal(original);
        for(var role:original.getRosterList()){
            long player=role.getPlayerId();
            var hold=ticketHold(c,player,timeout);
            if(hold!=TicketHold.FREE||launchOccupied(c,player,"",original.getRequestId(),timeout)
                    ||trialSlotOccupied(c,player,original.getRequestId(),original,timeout))throw new OccupiedException("历练成员已有其它入场占用或原大厅不符",hold==TicketHold.BATTLE);
        }
    }
    private static boolean launchOccupied(Connection c,long player,String ownTeam,long ownTrial,int timeout)throws SQLException{
        // Java 4/5分别是已核原F结束/失败，且Team同tx把role置2；父终局但role仍ACTIVE不是完整释放证明。
        if(exists(c,timeout,"SELECT 1 FROM team_launch_role r LEFT JOIN team_launch l ON l.request_id=r.request_id WHERE r.player_id=? AND (l.request_id IS NULL OR l.state IS NULL OR r.state IS NULL OR NOT (r.state=2 AND l.state IN(4,5) OR r.state=1 AND l.state IN(1,2,3) AND r.request_id<>'' AND r.request_id=?)) LIMIT 1",PlayerRouteAuthority.u64(player),ownTeam))return true;
        // Trial角色只有已知CLOSED才释放；原己方PREPARED在Match消费时另核完整原件/摘要/ACTIVE投影。
        return exists(c,timeout,"SELECT 1 FROM guild_trial_launch_role r LEFT JOIN guild_trial_launch l ON l.request_id=r.request_id WHERE r.player_id=? AND (l.request_id IS NULL OR l.state IS NULL OR r.state IS NULL OR NOT (r.state=2 AND l.state=3 OR r.state=1 AND r.request_id<>0 AND r.request_id=? AND l.state=1)) LIMIT 1",PlayerRouteAuthority.u64(player),PlayerRouteAuthority.u64(ownTrial));
    }

    private static GuildTrialLaunchOriginal persistedTrial(Connection c,long request,int timeout)throws SQLException{
        try(var q=c.prepareStatement("SELECT state,original_proto,request_digest FROM guild_trial_launch WHERE request_id=?")){
            q.setQueryTimeout(timeout);q.setObject(1,PlayerRouteAuthority.u64(request));try(var row=q.executeQuery()){
                if(!row.next()||row.getInt(1)!=1)throw new SQLException("己方历练缺少原PREPARED launch");
                byte[] raw=row.getBytes(2),digest=row.getBytes(3);
                if(raw==null||raw.length==0||raw.length>65536||digest==null)throw new SQLException("己方历练原件缺失");
                try{
                    if(!java.security.MessageDigest.isEqual(java.security.MessageDigest.getInstance("SHA-256").digest(raw),digest))throw new SQLException("己方历练原件摘要损坏");
                    var original=GuildTrialLaunchOriginal.parseFrom(raw);validateOriginal(original);
                    if(original.getRequestId()!=request)throw new SQLException("己方历练原件请求不符");
                    return original;
                }catch(java.io.IOException|java.security.GeneralSecurityException failure){throw new SQLException("己方历练原件损坏",failure);}
            }
        }
    }
    private static void validateOriginal(GuildTrialLaunchOriginal original)throws SQLException{
        if(original==null||original.getRequestId()==0||original.getGuildId()==0||original.getActivityId()==0
                ||original.getPeriodKey()==0||original.getGuildPeriodKey()==0||original.getDungeonId()==0
                ||original.getCreatedMs()<=0||original.getRosterCount()<2||original.getRosterCount()>5||!original.getUnknownFields().asMap().isEmpty())throw new SQLException("历练原件范围不完整");
        var players=new HashSet<Long>();long previous=0;
        for(var role:original.getRosterList()){
            if(role.getPlayerId()==0||role.getAccount().isEmpty()||role.getOwnerRevision()<=0||!players.add(role.getPlayerId())
                    ||previous!=0&&Long.compareUnsigned(previous,role.getPlayerId())>=0)throw new SQLException("历练原授权名单未规范化");
            previous=role.getPlayerId();
        }
        if(!players.contains(original.getInitiatorPlayerId()))throw new SQLException("历练原发起者缺席");
    }
    private static boolean trialSlotOccupied(Connection c,long player,long ownTrial,GuildTrialLaunchOriginal preparing,int timeout)throws SQLException{
        try(var q=c.prepareStatement("SELECT s.lobby_id,l.state,l.view_proto,l.guild_id,l.activity_id FROM guild_activity_slot s LEFT JOIN guild_trial_lobby l ON l.lobby_id=s.lobby_id WHERE s.player_id=?")){
            q.setQueryTimeout(timeout);q.setObject(1,PlayerRouteAuthority.u64(player));try(var row=q.executeQuery()){
                if(!row.next())return ownTrial!=0; // 己方例外必须有每个原成员的实际私有slot。
                String rawLobby=row.getString(1);if(rawLobby==null)return true;
                long lobby;try{lobby=Long.parseUnsignedLong(rawLobby);}catch(NumberFormatException invalid){throw new SQLException("历练slot原ID非法",invalid);}
                if(lobby==0)return ownTrial!=0;
                int state=row.getInt(2);if(row.wasNull()||state<1||state>4)return true;
                if(state==4)return ownTrial!=0;
                // 不读expires_ms：TTL既不释放大厅，也不赋予其它匹配的进入权限。
                if(ownTrial==0||lobby!=ownTrial)return true;
                var original=preparing==null?persistedTrial(c,ownTrial,timeout):preparing;
                try{
                    byte[] rawView=row.getBytes(3);if(rawView==null||rawView.length==0||rawView.length>65536)return true;
                    var view=GuildTrialLobbyView.parseFrom(rawView);
                    var expected=original.getRosterList().stream().map(role->role.getPlayerId()).collect(java.util.stream.Collectors.toSet());
                    var actual=new HashSet<>(view.getMemberPlayerIdsList());
                    if(original.getRequestId()!=lobby||view.getLobbyId()!=lobby||view.getStateValue()!=state
                            ||original.getGuildId()!=Long.parseUnsignedLong(row.getString(4))||original.getActivityId()!=row.getInt(5)
                            ||view.getInitiatorPlayerId()!=original.getInitiatorPlayerId()||actual.size()!=view.getMemberPlayerIdsCount()
                            ||!actual.equals(expected)||!expected.contains(player))return true;
                    if(state!=(preparing!=null?1:2))return true;
                    return false;
                }catch(java.io.IOException|IllegalArgumentException invalid){throw new SQLException("历练真实大厅原件损坏",invalid);}
            }
        }
    }
}
