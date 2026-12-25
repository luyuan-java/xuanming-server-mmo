package com.game.match.global;

import static org.junit.jupiter.api.Assertions.*;
import com.game.api.proto.BattleNodeInfo;
import com.game.common.release.ReleaseTrack;
import com.game.match.global.pb.*;
import com.game.proto.match.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class GlobalRegionPolicyTest {
    static final GlobalMatchProperties CONFIG=new GlobalMatchProperties(true,false,30,180,120,"fixture-only-probe-key-00000000000");
    static GlobalTicketRow ticket(long player,int size,long queued,Map<Integer,Integer> rtts){
        var profile=GlobalProbeProfile.newBuilder().setPlanId("plan").setSessionBinding("bound");
        rtts.forEach((region,rtt)->profile.addReceiptPayloads(NetworkProbeReceipt.newBuilder()
                .setGrant(NetworkProbeGrant.newBuilder().setPlayerId(player).setPlanId("plan").setSessionBinding("bound").setPhysicalRegion(region).setExpiresAtMs(500_000))
                .setMeasuredAtMs(1000).setExpiresAtMs(500_000).setSampleCount(3).setRttMs(rtt).build().toByteString()));
        return GlobalTicketRow.newBuilder().setPlayerId(player).setState(1).setMode(3).setConfigId(1).setTeamSize(size).setEnqueuedMs(queued)
                .setExpiresMs(500_000).setRatingCenti(150_000).setProfile(profile.build().toByteString()).setTicket("ticket-"+player).build();
    }
    static BattleNodeInfo node(int region){return BattleNodeInfo.newBuilder().setNodeId(region).setInstanceId("instance-"+region)
            .setPhysicalRegion(region).setRpcHost("127.0.0.1").setRpcPort(21200+region).setAccepting(true).build();}
    @Test void 固定的一组人放到最差延迟最小的共同机房_再比总和_再比机房号()throws Exception{
        var nodes=GlobalRegionPolicy.nodes(List.of(node(1),node(2),node(3)));
        var a=ticket(1,2,1000,Map.of(1,20,2,60,3,40));var b=ticket(2,2,1000,Map.of(1,100,2,60,3,50));
        assertEquals(3,GlobalRegionPolicy.place(List.of(a,b),nodes,2000,180).getPhysicalRegion());
        var sameWorst=ticket(3,2,1000,Map.of(1,50,2,50));var lighter=ticket(4,2,1000,Map.of(1,50,2,30));
        assertEquals(2,GlobalRegionPolicy.place(List.of(sameWorst,lighter),nodes,2000,180).getPhysicalRegion());
        assertEquals(1,GlobalRegionPolicy.place(List.of(sameWorst),nodes,2000,180).getPhysicalRegion());
    }
    @Test void 没有共同合格机房就不开_一个人时首选机房没有节点当场去别处()throws Exception{
        var a=ticket(1,2,1000,Map.of(1,20,2,100));var high=ticket(2,2,1000,Map.of(1,181,2,20));
        assertNull(GlobalRegionPolicy.place(List.of(a,high),GlobalRegionPolicy.nodes(List.of(node(1))),2000,180));
        assertNull(GlobalRegionPolicy.place(List.of(a,ticket(3,2,1000,Map.of())),GlobalRegionPolicy.nodes(List.of(node(1),node(2))),2000,180));
        assertEquals(2,GlobalRegionPolicy.place(List.of(a),GlobalRegionPolicy.nodes(List.of(node(2))),2000,180).getPhysicalRegion());
        assertNull(GlobalRegionPolicy.place(List.of(a),GlobalRegionPolicy.nodes(List.of(node(2).toBuilder().setAccepting(false).build())),2000,180));
    }
    @Test void 首选区来自完整原回执()throws Exception {
        var a=ticket(1,2,1000,Map.of(1,20,2,100));
        assertEquals(1,GlobalRegionPolicy.preferred(GlobalProbeProfile.parseFrom(a.getProfile()),2000));
    }
    private static GlobalRegionPolicy.Candidate rated(long player,long centi){return new GlobalRegionPolicy.Candidate(player,centi);}
    @Test void 挑分差最小且包含锚点的一组_结果保持入队先后_凑不出回空(){
        var queue=List.of(rated(1,100_000),rated(2,151_000),rated(3,149_000),rated(4,170_000));
        assertEquals(List.of(2L,3L),GlobalRegionPolicy.closest(150_000,queue,2,10_000));
        assertEquals(List.of(3L),GlobalRegionPolicy.closest(150_000,List.of(rated(4,170_000),rated(3,149_000)),1,30_000));
        assertEquals(List.of(),GlobalRegionPolicy.closest(150_000,queue,3,10_000));
        assertEquals(List.of(2L,3L,4L),GlobalRegionPolicy.closest(150_000,queue,3,com.game.match.matcher.Tolerance.UNBOUNDED));
        assertEquals(List.of(),GlobalRegionPolicy.closest(150_000,queue,5,com.game.match.matcher.Tolerance.UNBOUNDED));
    }
    @Test void 提交点按等得最久的人算容差(){
        var rating=new com.game.match.MatchProperties.Rating(true,new com.game.match.MatchProperties.Tolerance(100,5,100,1000,90),null);
        var fresh=ticket(1,2,5000,Map.of(1,20));var far=ticket(2,2,5000,Map.of(1,20)).toBuilder().setRatingCenti(170_000).build();
        assertFalse(GlobalRegionPolicy.spreadEligible(List.of(fresh,far),6000,rating));
        assertTrue(GlobalRegionPolicy.spreadEligible(List.of(fresh,far.toBuilder().setEnqueuedMs(1000).build()),6000,rating));
    }
    @Test void 评分容差沿既有配置_关闭及终态兜底均不限分差() {
        var enabled=new com.game.match.MatchProperties.Rating(true,new com.game.match.MatchProperties.Tolerance(100,5,100,1000,90),null);
        assertEquals(10_000,GlobalRegionPolicy.ratingTolerance(3,1_000,enabled));assertEquals(20_000,GlobalRegionPolicy.ratingTolerance(3,5_000,enabled));
        var disabled=new com.game.match.MatchProperties.Rating(false,enabled.tolerance(),null);
        assertEquals(com.game.match.matcher.Tolerance.UNBOUNDED,GlobalRegionPolicy.ratingTolerance(3,1_000,disabled));
        assertEquals(com.game.match.matcher.Tolerance.UNBOUNDED,GlobalRegionPolicy.ratingTolerance(3,90_000,enabled));
    }
    @Test void 机房里随机看两台取负载轻的_相同取节点号小的_别的机房与关闸的不选(){
        var nodes=List.of(node(1).toBuilder().setNodeId(7).setInstanceId("busy").build(),node(1).toBuilder().setNodeId(9).setInstanceId("idle").build(),
                node(1).toBuilder().setNodeId(5).setInstanceId("closed").setAccepting(false).build(),node(2));
        var load=Map.of("busy",3L,"idle",1L);var random=new Random(7);
        for(int i=0;i<20;i++){
            assertEquals("idle",GlobalRegionPolicy.pick(nodes,1,ReleaseTrack.STABLE,node->load.get(node.getInstanceId()),random).getInstanceId());
            assertEquals("busy",GlobalRegionPolicy.pick(nodes,1,ReleaseTrack.STABLE,node->0,random).getInstanceId());
        }
        assertEquals(2,GlobalRegionPolicy.pick(nodes,2,ReleaseTrack.STABLE,node->0,random).getPhysicalRegion());assertNull(GlobalRegionPolicy.pick(nodes,3,ReleaseTrack.STABLE,node->0,random));
    }
    @Test void 全员金丝雀才进金丝雀节点_选不到就退回稳定节点_稳定局永远不进() throws Exception {
        var stable=node(1);var canary=node(1).toBuilder().setInstanceId("canary").setNodeId(9).setReleaseTrack("canary").build();var random=new Random(7);
        assertEquals("canary",GlobalRegionPolicy.pick(List.of(stable,canary),1,ReleaseTrack.CANARY,n->0,random).getInstanceId());
        assertEquals(stable,GlobalRegionPolicy.pick(List.of(stable,canary.toBuilder().setAccepting(false).build()),1,ReleaseTrack.CANARY,n->0,random));
        for(int i=0;i<20;i++)assertEquals(stable,GlobalRegionPolicy.pick(List.of(stable,canary),1,ReleaseTrack.STABLE,n->0,random));
        assertNull(GlobalRegionPolicy.pick(List.of(canary),1,ReleaseTrack.STABLE,n->0,random));
        var old=ticket(1,1,0,Map.of(1,20));
        var fresh=old.toBuilder().setProfile(GlobalProbeProfile.parseFrom(old.getProfile()).toBuilder().setCanary(true).build().toByteString()).build();
        assertEquals(ReleaseTrack.CANARY,GlobalRegionPolicy.track(List.of(fresh,fresh)));
        assertEquals(ReleaseTrack.STABLE,GlobalRegionPolicy.track(List.of(fresh,old)));
    }
}
