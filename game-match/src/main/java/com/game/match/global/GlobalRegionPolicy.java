package com.game.match.global;

import com.game.api.proto.BattleNodeInfo;
import com.game.match.MatchProperties;
import com.game.match.matcher.Tolerance;
import com.game.match.support.MatchModes;
import com.game.common.release.ReleaseTrack;
import com.game.match.global.pb.*;
import com.game.proto.match.NetworkProbeReceipt;
import java.util.*;
import java.util.function.ToLongFunction;
import java.util.random.RandomGenerator;
import java.util.stream.Stream;

/** 纯规则：所有人的可信 RTT 同时合格；本区优先，只有每一人都等够才进入跨区兜底。 */
public final class GlobalRegionPolicy {
    private GlobalRegionPolicy() { }
    public static Map<Integer,Integer> latencies(GlobalProbeProfile profile,long now,int hard) {
        Map<Integer,Integer> result=new TreeMap<>(Integer::compareUnsigned);
        for(var bytes:profile.getReceiptPayloadsList()) try {
            var r=NetworkProbeReceipt.parseFrom(bytes);
            if(r.getGrant().getPhysicalRegion()!=0 && r.getGrant().getPlanId().equals(profile.getPlanId())
                    && r.getGrant().getSessionBinding().equals(profile.getSessionBinding()) && r.getSampleCount()>=3
                    && r.getRttMs()>0 && r.getRttMs()<=hard && r.getExpiresAtMs()>now && r.getMeasuredAtMs()<=now
                    && r.getMeasuredAtMs()<=r.getGrant().getExpiresAtMs() && r.getExpiresAtMs()<=r.getGrant().getExpiresAtMs()
                    && r.getGrant().getExpiresAtMs()>now) result.put(r.getGrant().getPhysicalRegion(),r.getRttMs());
        } catch(com.google.protobuf.InvalidProtocolBufferException e) { return Map.of(); }
        return result;
    }
    public static int preferred(Map<Integer,Integer> latencies, Set<Integer> available) {
        return latencies.entrySet().stream().filter(e->available.contains(e.getKey()))
                .min(Comparator.<Map.Entry<Integer,Integer>>comparingInt(Map.Entry::getValue)
                        .thenComparing((a,b)->Integer.compareUnsigned(a.getKey(),b.getKey())))
                .map(Map.Entry::getKey).orElse(0);
    }
    /** 首选区取完整有效profile，不随当前在线节点或hard阈值改变。 */
    public static int preferred(GlobalProbeProfile profile,long now) {
        var values=latencies(profile,now,Integer.MAX_VALUE);
        return preferred(values,values.keySet());
    }
    /** 按评分撮合的模式；评分关掉时一律不限分差。 */
    static boolean rated(int mode,MatchProperties.Rating rating) {return rating.enabled()&&MatchModes.rated(mode);}
    /** 等了 waitedMs 的单位此刻能接受的评分差（×100）；不计分的模式不限。 */
    static long ratingTolerance(int mode,long waitedMs,MatchProperties.Rating rating) {
        long waitedSec=Math.max(0,waitedMs/1000);
        if(mode==MatchModes.PVP_TEAM)return rating.enabled()?Tolerance.rankedHardCapCenti(waitedSec):Tolerance.UNBOUNDED;
        return Tolerance.of(rating.tolerance()).anchorCenti(rated(mode,rating),waitedSec);
    }
    /** 提交点复核：组内评分极差不超过最长等待者的容差（锚点等得不比他久，撮合选出来的组不会在这里被误拒）。 */
    static boolean spreadEligible(Collection<GlobalTicketRow> group,long now,MatchProperties.Rating rating) {
        var spread=group.stream().mapToLong(GlobalTicketRow::getRatingCenti).summaryStatistics();
        long earliest=group.stream().mapToLong(GlobalTicketRow::getEnqueuedMs).min().orElse(now);
        return Tolerance.within(spread.getMin(),spread.getMax(),ratingTolerance(group.iterator().next().getMode(),now-earliest,rating));
    }
    /** 一个单排候选；列表一律按入队先后排好。 */
    record Candidate(long playerId,long ratingCenti) { }
    /** 给锚点挑 need 个人：全组评分极差最小且不超过 tolerance 的一组，极差相同取分低的窗口；凑不出回空表，结果保持入队先后。 */
    static List<Long> closest(long anchorCenti,List<Candidate> candidates,int need,long tolerance) {
        if(candidates.size()<need)return List.of();
        var anchor=new Candidate(0,anchorCenti);List<Candidate> pool=new ArrayList<>(candidates);pool.addFirst(anchor);
        pool.sort(Comparator.comparingLong(Candidate::ratingCenti)); // 稳定排序：同分时锚点在前，其余保持入队先后
        int at=pool.indexOf(anchor),best=-1;long narrowest=Long.MAX_VALUE;
        for(int start=Math.max(0,at-need);start<=at&&start+need<pool.size();start++) {
            long low=pool.get(start).ratingCenti(),high=pool.get(start+need).ratingCenti(),spread=Tolerance.distance(low,high);
            if(Tolerance.within(low,high,tolerance)&&(best<0||spread<narrowest)){best=start;narrowest=spread;}
        }
        if(best<0)return List.of();
        var picked=new HashSet<>(pool.subList(best,best+need+1));
        return candidates.stream().filter(picked::contains).map(Candidate::playerId).toList();
    }
    private static boolean selectable(BattleNodeInfo node) {
        return node.getAccepting()&&node.getPhysicalRegion()!=0&&!node.getInstanceId().isBlank()&&!node.getRpcHost().isBlank()&&node.getRpcPort()!=0;
    }
    public static Map<Integer,BattleNodeInfo> nodes(List<BattleNodeInfo> nodes) {
        Map<Integer,BattleNodeInfo> result=new TreeMap<>(Integer::compareUnsigned);
        for(var node:nodes)if(selectable(node))result.merge(node.getPhysicalRegion(),node,(a,b)->Integer.compareUnsigned(a.getRoomCount(),b.getRoomCount())<=0?a:b);
        return result;
    }
    /** 这一组人的发布轨道：每个人领测速计划时的会话都是金丝雀才算，有一个稳定的就是稳定。 */
    static ReleaseTrack track(List<GlobalTicketRow> members)throws com.google.protobuf.InvalidProtocolBufferException {
        List<ReleaseTrack> tracks=new ArrayList<>();
        for(var member:members)tracks.add(GlobalProbeProfile.parseFrom(member.getProfile()).getCanary()?ReleaseTrack.CANARY:ReleaseTrack.STABLE);
        return ReleaseTrack.battleTrackForMembers(tracks);
    }
    /**
     * 机房里随机看两台，取负载轻的，相同取节点号小的；没有可选的回 null。规则同 Go {@code battleplace.Pick}。
     * 金丝雀局先在金丝雀节点里选，没有再退回稳定节点；稳定局永远不进金丝雀节点。
     */
    static BattleNodeInfo pick(List<BattleNodeInfo> nodes,int region,ReleaseTrack track,ToLongFunction<BattleNodeInfo> load,RandomGenerator random) {
        var open=ReleaseTrack.filterCandidates(track,nodes.stream().filter(node->node.getPhysicalRegion()==region&&selectable(node)).toList(),BattleNodeInfo::getReleaseTrack,null);
        if(open.size()<2)return open.isEmpty()?null:open.getFirst();
        int first=random.nextInt(open.size()),second=(first+1+random.nextInt(open.size()-1))%open.size();
        return Stream.of(open.get(first),open.get(second)).min(Comparator.comparingLong(load).thenComparing(BattleNodeInfo::getNodeId,Integer::compareUnsigned)).orElseThrow();
    }
    public static boolean sameLane(GlobalTicketRow a,GlobalTicketRow b) {
        return a.getMode()==b.getMode() && a.getConfigId()==b.getConfigId() && a.getTeamSize()==b.getTeamSize();
    }
    /**
     * 没有陌生人要等的一组人（单人档、固定名单）放到哪个机房：在全员都连得上的机房里取组内最大 RTT 最小的，
     * 相同再比 RTT 之和，再相同取机房号小的；没有共同机房回 null。
     */
    public static BattleNodeInfo place(List<GlobalTicketRow> members,Map<Integer,BattleNodeInfo> nodes,long now,int hardLatencyMs)
            throws com.google.protobuf.InvalidProtocolBufferException {
        List<Map<Integer,Integer>> rtts=new ArrayList<>();
        for(var member:members)rtts.add(latencies(GlobalProbeProfile.parseFrom(member.getProfile()),now,hardLatencyMs));
        return nodes.entrySet().stream().filter(entry->rtts.stream().allMatch(rtt->rtt.containsKey(entry.getKey())))
                .min(Comparator.<Map.Entry<Integer,BattleNodeInfo>>comparingInt(entry->rtts.stream().mapToInt(rtt->rtt.get(entry.getKey())).max().orElse(0))
                        .thenComparingLong(entry->rtts.stream().mapToLong(rtt->rtt.get(entry.getKey())).sum())
                        .thenComparing((a,b)->Integer.compareUnsigned(a.getKey(),b.getKey())))
                .map(Map.Entry::getValue).orElse(null);
    }
}
