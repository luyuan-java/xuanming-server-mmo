package com.game.match.global;

import com.game.match.global.pb.*;
import com.game.pbmysql.PbMysql;
import com.google.protobuf.ByteString;
import java.sql.*;
import java.util.*;

/** 组队类玩法（组队副本、论剑、技能克隆）整队与单排共用的排队单位：建、续、撤、成局与终局都整单进退。怎么挑人见 {@link PoolGrouping}，这里只在提交点复核。 */
final class GlobalQueueUnits {
    private final PbMysql db;
    private final com.game.match.MatchProperties.Rating rating;
    GlobalQueueUnits(PbMysql db,com.game.match.MatchProperties.Rating rating){this.db=db;this.rating=rating;}
    /** 这种玩法的票都挂在排队单位下；其余（1V1、5V5、极化、单人副本）是散票。 */
    static boolean used(int mode){return mode==com.game.proto.match.MatchMode.MATCH_MODE_PVE_TEAM_VALUE||com.game.common.team.TeamPolicyContract.isSidedMode(mode);}
    /** 一张散票当成一个单位来撮合；不落库。 */
    static GlobalQueueUnitRow solo(GlobalTicketRow ticket){
        return GlobalQueueUnitRow.newBuilder().setUnitId(soloId(ticket)).setState(ticket.getState()).setMode(ticket.getMode()).setConfigId(ticket.getConfigId()).setTargetSize(ticket.getTeamSize())
            .setMemberCount(1).setEnqueuedMs(ticket.getEnqueuedMs()).setNotBeforeMs(ticket.getNotBeforeMs()).setExpiresMs(ticket.getExpiresMs()).addOriginalTickets(ticket).build();
    }
    static String soloId(GlobalTicketRow row){return "s:"+Long.toUnsignedString(row.getPlayerId())+":"+row.getTicket();}
    static String teamId(com.game.proto.team.TeamLaunchOriginal original){return "t:"+Long.toUnsignedString(original.getTeamId())+":"+original.getRequest().getRequestId();}
    GlobalQueueUnitRow find(Connection c,String id,boolean lock)throws SQLException {
        var key=GlobalQueueUnitRow.newBuilder().setUnitId(id).build();return (lock?db.findOneByPkForUpdate(c,key):db.findOneByPk(c,key)).orElse(null);
    }
    private List<GlobalTicketRow> current(Connection c,GlobalQueueUnitRow unit)throws SQLException {
        List<GlobalTicketRow> result=new ArrayList<>();for(var original:unit.getOriginalTicketsList()){
            var row=db.findOneByPk(c,GlobalTicketRow.newBuilder().setPlayerId(original.getPlayerId()).build()).orElseThrow();
            if(!row.getQueueUnitId().equals(unit.getUnitId())||!row.getTicket().equals(original.getTicket())||!row.getOwnerAccount().equals(original.getOwnerAccount())||row.getOwnerRevision()!=original.getOwnerRevision())throw new SQLException("完整匹配单位原票或归属不同");result.add(row);
        }return result;
    }
    private GlobalQueueUnitRow shape(Connection c,GlobalQueueUnitRow base,List<GlobalTicketRow> rows)throws Exception {
        if(rows.isEmpty()||rows.size()>5||rows.size()!=base.getMemberCount()||rows.size()>partyLimit(base))throw new SQLException("完整匹配单位人数无效");
        long expiry=Long.MAX_VALUE,notBefore=0;int preferred=rows.getFirst().getPreferredRegion(),home=rows.getFirst().getZoneId();
        var hash=java.security.MessageDigest.getInstance("SHA-256");
        for(var row:rows){
            if(row.getMode()!=base.getMode()||row.getConfigId()!=base.getConfigId()||row.getTeamSize()!=base.getTargetSize()||!row.getQueueUnitId().equals(base.getUnitId()))throw new SQLException("匹配单位lane或票据关联不同");
            if(row.getZoneId()==0||row.getZoneId()!=home(c,row.getPlayerId()))throw new SQLException("匹配单位原home与已锁路由不同，不能重写旧投影");
            if(home!=row.getZoneId())home=0;
            expiry=Math.min(expiry,row.getExpiresMs());notBefore=Math.max(notBefore,row.getNotBeforeMs());if(row.getPreferredRegion()!=preferred)preferred=0;
            byte[] bytes=com.game.common.token.NetworkProbes.bytes(row);hash.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());hash.update(bytes);
        }
        return base.toBuilder().setHomeZone(home).clearOriginalTickets().addAllOriginalTickets(rows).setExpiresMs(expiry).setNotBeforeMs(notBefore).setPreferredRegion(preferred).setProfileDigest(ByteString.copyFrom(hash.digest())).build();
    }
    static int home(Connection c,long player)throws SQLException {
        try(var q=c.prepareStatement("SELECT zone_id FROM player WHERE player_id=?")){q.setQueryTimeout(1);q.setObject(1,PbMysql.uint64(player));try(var row=q.executeQuery()){
            if(!row.next())throw new SQLException("匹配单位缺少真实home");long zone=row.getLong(1);if(row.wasNull()||zone==0||zone>0xffff_ffffL)throw new SQLException("匹配单位真实home无效");return (int)zone;
        }}
    }
    void create(Connection c,List<GlobalTicketRow> rows,ByteString launch)throws Exception {
        var first=rows.getFirst();var base=GlobalQueueUnitRow.newBuilder().setUnitId(first.getQueueUnitId()).setState(1).setMode(first.getMode()).setConfigId(first.getConfigId())
            .setTargetSize(first.getTeamSize()).setMemberCount(rows.size()).setEnqueuedMs(first.getEnqueuedMs()).setTeamId(first.getTeamId()).setLaunchOriginal(launch).build();
        db.insert(c,shape(c,base,rows));
    }
    void refresh(Connection c,String id)throws Exception {
        if(id.isEmpty())return;var unit=find(c,id,true);if(unit==null)throw new SQLException("原票缺少完整匹配单位");
        if(unit.getState()!=1)return;var rows=current(c,unit);if(rows.stream().anyMatch(row->row.getState()!=1))throw new SQLException("排队单位存在半单票据状态");
        db.updateByPk(c,shape(c,unit,rows));
    }
    private static boolean sided(GlobalQueueUnitRow unit){return com.game.common.team.TeamPolicyContract.isSidedMode(unit.getMode());}
    /** 一个单位最多几个人：对战整队必须同侧，不能超过一侧的人数。 */
    private static int partyLimit(GlobalQueueUnitRow unit){return sided(unit)?unit.getTargetSize()/2:unit.getTargetSize();}
    static PvpTeamMatchPlanner.Unit party(GlobalQueueUnitRow unit){
        var tickets=unit.getOriginalTicketsList();
        return new PvpTeamMatchPlanner.Unit(unit.getUnitId(),tickets.size(),Math.round(tickets.stream().mapToLong(GlobalTicketRow::getRatingCenti).average().orElseThrow()),
            unit.getEnqueuedMs(),tickets.stream().map(GlobalTicketRow::getPlayerId).toList());
    }
    private PvpTeamMatchPlanner.ToleranceCurve curve(int mode){return waitedMs->GlobalRegionPolicy.ratingTolerance(mode,waitedMs,rating);}
    /** 选出来的一局的成员，与各单位的原票同序；不分边的一律在 0 侧，整队的发起人记成队长。 */
    static List<GlobalMember> members(List<GlobalQueueUnitRow> units,Map<Long,Integer> sides){
        List<GlobalMember> members=new ArrayList<>();
        for(var unit:units){
            long captain=unit.getLaunchOriginal().isEmpty()?0:GlobalTeamLaunchAuthority.original(unit.getLaunchOriginal()).getActor().getPlayerId();
            for(var ticket:unit.getOriginalTicketsList())
                members.add(GlobalMember.newBuilder().setPlayerId(ticket.getPlayerId()).setTeamIndex(sides.getOrDefault(ticket.getPlayerId(),0)).setCaptain(ticket.getPlayerId()==captain).build());
        }
        return members;
    }
    /** 有成员的原票已经终止、换成了新票或归了别的单位。 */
    boolean broken(Connection c,GlobalQueueUnitRow unit)throws SQLException {
        for(var original:unit.getOriginalTicketsList()){
            var row=db.findOneByPk(c,GlobalTicketRow.newBuilder().setPlayerId(original.getPlayerId()).build());
            if(row.isEmpty()||row.get().getState()==4||!row.get().getQueueUnitId().equals(unit.getUnitId())||!row.get().getTicket().equals(original.getTicket()))return true;
        }
        return false;
    }
    /** 提交点复核对战的两侧：人人有边、两侧各满、整队不拆、队伍分极差不超过最长等待者的容差。 */
    private void requireSides(List<GlobalQueueUnitRow> units,GlobalFormationRow formation,long stamp)throws SQLException {
        Map<Long,Integer> teams=new HashMap<>();for(var member:formation.getMembersList())if(member.getTeamIndex()>1||teams.put(member.getPlayerId(),member.getTeamIndex())!=null)throw new SQLException("对战成员阵营无效");
        for(var unit:units)if(unit.getOriginalTicketsList().stream().map(ticket->teams.get(ticket.getPlayerId())).distinct().count()!=1||!teams.containsKey(unit.getOriginalTickets(0).getPlayerId()))throw new SQLException("对战整队必须同侧");
        int perSide=units.getFirst().getTargetSize()/2;
        if(teams.size()!=perSide*2||teams.values().stream().filter(side->side==0).count()!=perSide)throw new SQLException("对战两侧人数不等");
        if(!PvpTeamMatchPlanner.commitSpreadValid(units.stream().map(GlobalQueueUnits::party).toList(),stamp,PvpTeamMatchPlanner.DEFAULT_TEAM_BONUS_CENTI,curve(formation.getMode())))throw new SQLException("对战队伍分差超过容差");
    }
    /** 调用方已完成全员route/P；先全Team，再原launch，再单位，最后才可拿票/F。 */
    void claim(Connection c,List<GlobalTicketRow> expected,GlobalFormationRow formation)throws Exception {
        var ids=expected.stream().map(GlobalTicketRow::getQueueUnitId).filter(id->!id.isEmpty()).distinct().sorted().toList();if(ids.isEmpty())return;
        if(expected.stream().anyMatch(t->t.getQueueUnitId().isEmpty()))throw new SQLException("排队单位不能与无单位的票混合成局");
        List<GlobalQueueUnitRow> units=new ArrayList<>();for(String id:ids){var unit=find(c,id,false);if(unit==null)throw new SQLException("原单位缺失");units.add(unit);}
        lockTeams(c,units);
        for(var unit:units.stream().filter(u->!u.getLaunchOriginal().isEmpty()).sorted(Comparator.comparing(u->GlobalTeamLaunchAuthority.original(u.getLaunchOriginal()).getRequest().getRequestId())).toList())
            if(GlobalTeamLaunchAuthority.lock(c,GlobalTeamLaunchAuthority.original(unit.getLaunchOriginal()),unit.getLaunchOriginal(),unit.getOriginalTicketsList())>=4)throw new SQLException("已终局队伍不能再次成局");
        lockDirects(c,units);
        int count=0;long stamp=now(c);
        for(var seen:units){var unit=find(c,seen.getUnitId(),true);if(unit==null||unit.getState()!=1||!unit.equals(seen)||unit.getNotBeforeMs()>stamp||unit.getExpiresMs()<=stamp)throw new SQLException("原单位已变化或过期");
            var actual=expected.stream().filter(t->t.getQueueUnitId().equals(unit.getUnitId())).toList();
            if(!actual.equals(unit.getOriginalTicketsList())||actual.size()!=unit.getMemberCount()||unit.getMode()!=formation.getMode()||unit.getConfigId()!=formation.getConfigId())throw new SQLException("禁止拆队、换序或改变原单位");
            count+=actual.size();db.updateByPk(c,unit.toBuilder().setState(2).setBattleId(formation.getBattleId()).build());teamState(c,unit,3,formation.getBattleId(),stamp);
            if(!unit.getLaunchOriginal().isEmpty())directBattle(c,unit,formation.getBattleId());
        }
        if(count!=expected.size()||count!=units.getFirst().getTargetSize())throw new SQLException("完整单位未精确凑满目标人数");
        if(sided(units.getFirst()))requireSides(units,formation,stamp);
    }
    private static long now(Connection c)throws SQLException {try(var q=c.createStatement();var r=q.executeQuery("SELECT CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS UNSIGNED)")){if(!r.next())throw new SQLException("缺SQL单位时钟");return r.getLong(1);}}
    static void lockTeams(Connection c,List<GlobalQueueUnitRow> units)throws SQLException {
        for(long team:units.stream().map(GlobalQueueUnitRow::getTeamId).filter(id->id!=0).distinct().sorted(Long::compareUnsigned).toList())try(var q=c.prepareStatement("SELECT team_id FROM team_authority WHERE team_id=? FOR UPDATE")){q.setQueryTimeout(3);q.setObject(1,PbMysql.uint64(team));try(var r=q.executeQuery()){if(!r.next())throw new SQLException("完整单位缺Team原件");}}
    }
    private void directBattle(Connection c,GlobalQueueUnitRow unit,long battle)throws Exception {
        var launch=GlobalTeamLaunchAuthority.original(unit.getLaunchOriginal());var actor=launch.getActor();var key=GlobalMatchStore.directUuidKey(DirectIntentKinds.PLAYER_LAUNCH,actor.getPlayerId(),launch.getRequest().getRequestId());
        var original=db.findOneByPkForUpdate(c,key).orElseThrow();if(original.getBattleId()!=0||original.getCancelled()||!original.getPayload().equals(launch.getRequest().toByteString())||!original.getOwnerAccount().equals(actor.getOwnerAccount())||original.getOwnerRevision()!=actor.getOwnerRevision())throw new SQLException("整队单位direct原意图已改变");
        db.updateByPk(c,original.toBuilder().setBattleId(battle).build());
    }
    private void lockDirects(Connection c,List<GlobalQueueUnitRow> units)throws Exception {
        for(var unit:units.stream().filter(u->!u.getLaunchOriginal().isEmpty()).sorted(Comparator.comparing(GlobalQueueUnitRow::getUnitId)).toList()){
            var launch=GlobalTeamLaunchAuthority.original(unit.getLaunchOriginal());var key=GlobalMatchStore.directUuidKey(DirectIntentKinds.PLAYER_LAUNCH,launch.getActor().getPlayerId(),launch.getRequest().getRequestId());
            var original=db.findOneByPkForUpdate(c,key).orElseThrow();if(!original.getPayload().equals(launch.getRequest().toByteString())||!original.getOwnerAccount().equals(launch.getActor().getOwnerAccount())||original.getOwnerRevision()!=launch.getActor().getOwnerRevision())throw new SQLException("原整队direct载荷变化");
        }
    }
    Map<String,GlobalQueueUnitRow> beforeFinish(Connection c,List<GlobalTicketRow> tickets)throws Exception {
        List<GlobalQueueUnitRow> units=new ArrayList<>();for(String id:tickets.stream().map(GlobalTicketRow::getQueueUnitId).filter(v->!v.isEmpty()).distinct().sorted().toList()){
            var unit=find(c,id,false);if(unit==null)throw new SQLException("终局缺原匹配单位");units.add(unit);
        }
        lockTeams(c,units);
        for(var unit:units.stream().filter(u->!u.getLaunchOriginal().isEmpty()).sorted(Comparator.comparing(u->GlobalTeamLaunchAuthority.original(u.getLaunchOriginal()).getRequest().getRequestId())).toList())
            GlobalTeamLaunchAuthority.lock(c,GlobalTeamLaunchAuthority.original(unit.getLaunchOriginal()),unit.getLaunchOriginal(),unit.getOriginalTicketsList());
        lockDirects(c,units);Map<String,GlobalQueueUnitRow> result=new HashMap<>();for(var unit:units)result.put(unit.getUnitId(),find(c,unit.getUnitId(),true));return result;
    }
    private static void teamState(Connection c,GlobalQueueUnitRow unit,int state,long battle,long stamp)throws Exception {
        if(unit.getLaunchOriginal().isEmpty())return;var launch=GlobalTeamLaunchAuthority.original(unit.getLaunchOriginal());
        try(var q=c.prepareStatement("UPDATE team_launch SET state=?,battle_id=?,updated_ms=? WHERE request_id=? AND original_proto=?")){q.setQueryTimeout(3);q.setInt(1,state);q.setObject(2,PbMysql.uint64(battle));q.setLong(3,stamp);q.setString(4,launch.getRequest().getRequestId());q.setBytes(5,unit.getLaunchOriginal().toByteArray());if(q.executeUpdate()!=1)throw new SQLException("整队单位原launch字节发生变化");}
    }
    void closed(Connection c,GlobalQueueUnitRow unit,long stamp)throws Exception {
        db.updateByPk(c,unit.toBuilder().setState(4).build());teamState(c,unit,5,unit.getBattleId(),stamp);
    }
    /** culprit = 确定由自己导致这一局没打成的成员，0 = 没有；他所在的单位关单并点他的名。 */
    void finished(Connection c,GlobalFormationRow f,List<GlobalTicketRow> after,boolean success,long stamp,long culprit)throws Exception {
        for(String id:after.stream().map(GlobalTicketRow::getQueueUnitId).filter(v->!v.isEmpty()).distinct().sorted().toList()){
            var unit=find(c,id,true);if(unit==null||unit.getState()!=2||unit.getBattleId()!=f.getBattleId())throw new SQLException("终局单位并非原formation");
            Map<Long,GlobalTicketRow> changed=new HashMap<>();after.stream().filter(t->t.getQueueUnitId().equals(id)).forEach(t->changed.put(t.getPlayerId(),t));
            var rows=unit.getOriginalTicketsList().stream().map(t->changed.get(t.getPlayerId())).toList();if(rows.stream().anyMatch(Objects::isNull)||changed.size()!=unit.getMemberCount())throw new SQLException("终局不能只处理部分单位");
            int state=success?3:rows.stream().allMatch(t->t.getState()==1)?1:4;
            var ended=unit.toBuilder().setState(state).setBattleId(state==1?0:f.getBattleId());
            if(state==4)ended.setEndReason(com.game.common.player.TeamQueueAuthority.END_MEMBER_NOT_READY).setEndedBy(changed.containsKey(culprit)?culprit:0);
            var next=shape(c,ended.build(),rows);db.updateByPk(c,next);teamState(c,next,state==1?2:success?4:5,next.getBattleId(),stamp);
            if(state==1&&!unit.getLaunchOriginal().isEmpty()){
                var launch=GlobalTeamLaunchAuthority.original(unit.getLaunchOriginal());var key=GlobalMatchStore.directUuidKey(DirectIntentKinds.PLAYER_LAUNCH,launch.getActor().getPlayerId(),launch.getRequest().getRequestId());var original=db.findOneByPkForUpdate(c,key).orElseThrow();
                if(original.getBattleId()!=f.getBattleId())throw new SQLException("重排direct并非原失败formation");db.updateByPk(c,original.toBuilder().setBattleId(0).build());
            }
        }
    }
}
