package com.game.match.global;

import com.game.match.matcher.Tolerance;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 在一条队列的一页排队单位里一次切出尽可能多的组，规则同 Go {@code match/internal/poolgroup}。不读库、不看时钟、不选节点：
 * 挑错人不会成错局，只会让提交失败，正确性只在提交点（{@link GlobalMatchStore#claim}）。
 *
 * <p>按排队先后逐个当锚点：先本机房（全员首选机房相同），再跨机房（全员都等满阈值）；每个阶段里从同区到同大区到全服，
 * 锚点只走到它此刻允许的那一层，候选也必须已经等到这一层。
 */
final class PoolGrouping {

    /** 5V5 两侧合计。 */
    private static final int MAX_TARGET = 10;
    /** 每个机房阶段最多真正展开搜索的锚点数。 */
    private static final int MAX_ANCHORS = 256;
    /** 一个锚点在一个机房里最多收的候选。计分的单排要在大量候选里找分差最小的窗口，放宽一些。 */
    private static final int MAX_CANDIDATES = 64;
    private static final int MAX_RATED_CANDIDATES = 512;

    /**
     * 一个不可拆的排队单位：一张单排票，或一支完整的队伍。
     *
     * @param party     名单、排队时刻与评分
     * @param members   与名单一一对应：归属区在范围树里的位置、原始入队时刻
     * @param preferred 全员共同的首选机房；不一致是 0，只能参加跨机房阶段
     * @param rtt       全员都在硬延迟之内的机房 → 成员里最大的 RTT
     */
    record Unit(PvpTeamMatchPlanner.Unit party, List<MatchScope.Member> members, int preferred, Map<Integer, Integer> rtt) {
        private long ratingCenti() {
            return party.teamRatingCenti(PvpTeamMatchPlanner.DEFAULT_TEAM_BONUS_CENTI);
        }
    }

    /** 跑哪些机房阶段。{@code CROSS} 照常跑本机房阶段但不产出：能在首选机房成组的单位让给机房段去提交，剩下的才跨机房。 */
    enum Passes { BOTH, LOCAL, CROSS }

    /**
     * @param target 一局人数（对战是两侧合计）
     * @param rated  计分（1V1、5V5、论剑）
     * @param sides  要分成人数相等的两侧，队伍整体落在同一侧
     */
    record Policy(int target, MatchScope scope, long crossAfterMs, boolean rated, boolean sides,
                  PvpTeamMatchPlanner.ToleranceCurve tolerance, Passes passes) {
    }

    /**
     * @param units 输入列表的下标
     * @param sides 每个人在哪一侧；不分边时为空
     * @param cross 有单位的首选机房不是 {@code region}
     */
    record Group(List<Integer> units, Map<Long, Integer> sides, int region, MatchScope.Level level, boolean cross) {
    }

    private record State(boolean placeable, MatchScope.Level allowed, long waitMs, int zone, int zoneGroup) {
    }

    /** 某个机房里凑出来的一组，还没过范围复核。 */
    private record Pick(List<Integer> units, Map<Long, Integer> sides, int region, int maxRtt, long totalRtt) {
        private boolean closerThan(Pick other) {
            if (maxRtt != other.maxRtt) {
                return maxRtt < other.maxRtt;
            }
            return totalRtt < other.totalRtt; // 机房按号从小到大试，全相同时留先试的
        }
    }

    private final List<Unit> units;
    private final Set<Integer> regions;
    private final long now;
    private final Policy policy;
    /** null = 这一页里不能参加。 */
    private final State[] states;
    private final boolean[] taken;

    private PoolGrouping(List<Unit> units, Set<Integer> regions, long now, Policy policy) {
        this.units = units;
        this.regions = regions;
        this.now = now;
        this.policy = policy;
        this.states = new State[units.size()];
        this.taken = new boolean[units.size()];
        // 同一个人出现在两个单位里，说明这一页读到的票与单位不一致：涉及的单位这一轮都不参加
        Map<Long, Integer> seen = new HashMap<>();
        units.forEach(unit -> unit.party().playerIds().forEach(player -> seen.merge(player, 1, Integer::sum)));
        for (int i = 0; i < states.length; i++) {
            Unit unit = units.get(i);
            if (unit.party().playerIds().stream().allMatch(player -> player != 0 && seen.get(player) == 1)) {
                states[i] = inspect(unit);
            }
        }
    }

    /**
     * @param units   按排队先后排好
     * @param regions 此刻有可选战斗节点的机房
     * @return 互不共用单位与玩家的若干组
     */
    static List<Group> form(List<Unit> units, Set<Integer> regions, long now, Policy policy) {
        if (policy.target() < 1 || policy.target() > MAX_TARGET || policy.sides() && policy.target() % 2 != 0) {
            return List.of();
        }
        return new PoolGrouping(units, regions, now, policy).run();
    }

    private List<Group> run() {
        List<Group> formed = new ArrayList<>();
        for (boolean cross : new boolean[] {false, true}) {
            if (cross && policy.passes() == Passes.LOCAL) {
                break;
            }
            int tried = 0;
            for (int anchor = 0; anchor < states.length && tried < MAX_ANCHORS; anchor++) {
                if (!free(anchor) || !canAnchor(anchor, cross)) {
                    continue;
                }
                tried++;
                Group group = around(anchor, cross);
                if (group != null) {
                    group.units().forEach(unit -> taken[unit] = true);
                    if (cross || policy.passes() != Passes.CROSS) {
                        formed.add(group);
                    }
                }
            }
        }
        return formed;
    }

    private State inspect(Unit unit) {
        int size = unit.party().size();
        if (size > (policy.sides() ? policy.target() / 2 : policy.target()) || unit.members().size() != size || unit.rtt().isEmpty()
                || policy.rated() && !policy.sides() && size != 1) {
            return null;
        }
        MatchScope.Level allowed = policy.scope().allowed(unit.members(), now);
        if (allowed == null) {
            return null;
        }
        long wait = unit.members().stream().mapToLong(member -> MatchScope.waitMs(member.enqueuedMs(), now)).min().orElse(0);
        return new State(unit.rtt().keySet().stream().anyMatch(regions::contains), allowed, wait,
                MatchScope.shared(unit.members(), MatchScope.Level.ZONE), MatchScope.shared(unit.members(), MatchScope.Level.GROUP));
    }

    private boolean free(int unit) {
        return !taken[unit] && states[unit] != null;
    }

    private int size(int unit) {
        return units.get(unit).party().size();
    }

    private boolean reachable(int unit, int region) {
        return regions.contains(region) && units.get(unit).rtt().containsKey(region);
    }

    private boolean canAnchor(int anchor, boolean cross) {
        if (!states[anchor].placeable()) {
            return false;
        }
        if (size(anchor) == policy.target()) {
            return !cross; // 自己就满员：没有陌生人可等，只在第一个阶段放一次
        }
        int preferred = units.get(anchor).preferred();
        return cross ? states[anchor].waitMs() >= policy.crossAfterMs() : preferred != 0 && reachable(anchor, preferred);
    }

    private Group around(int anchor, boolean cross) {
        if (size(anchor) == policy.target()) {
            return alone(anchor);
        }
        long tolerance = policy.rated() ? policy.tolerance().toleranceCenti(states[anchor].waitMs()) : Tolerance.UNBOUNDED;
        List<Integer> tryRegions = cross
                ? units.get(anchor).rtt().keySet().stream().filter(regions::contains).sorted(Integer::compareUnsigned).toList()
                : List.of(units.get(anchor).preferred());
        for (MatchScope.Level level : MatchScope.Level.values()) {
            if (level.compareTo(states[anchor].allowed()) > 0) {
                break;
            }
            Pick best = null;
            for (int region : tryRegions) {
                Pick pick = pack(anchor, candidates(anchor, level, cross, tolerance, region), tolerance, region);
                if (pick != null && (best == null || pick.closerThan(best))) {
                    best = pick;
                }
            }
            if (best == null) {
                continue;
            }
            MatchScope.Level spans = policy.scope().admit(best.units().stream().map(unit -> units.get(unit).members()).toList(), now);
            if (spans != null && spans.compareTo(level) <= 0) {
                int region = best.region();
                return new Group(best.units(), best.sides(), region, spans, best.units().stream().anyMatch(unit -> units.get(unit).preferred() != region));
            }
        }
        return null;
    }

    /** 没有陌生人的单位：首选机房可用就用它，否则取可用机房里 RTT 最小的，相同取机房号小的。 */
    private Group alone(int anchor) {
        Unit unit = units.get(anchor);
        MatchScope.Level spans = MatchScope.common(unit.members());
        if (spans == null) {
            return null;
        }
        int region = unit.preferred();
        if (region == 0 || !reachable(anchor, region)) {
            region = unit.rtt().entrySet().stream().filter(entry -> regions.contains(entry.getKey()))
                    .min(Map.Entry.<Integer, Integer>comparingByValue().thenComparing((a, b) -> Integer.compareUnsigned(a.getKey(), b.getKey())))
                    .orElseThrow().getKey();
        }
        Map<Long, Integer> sides = Map.of();
        return new Group(List.of(anchor), sides, region, spans, region != unit.preferred());
    }

    private List<Integer> candidates(int anchor, MatchScope.Level level, boolean cross, long tolerance, int region) {
        int limit = policy.rated() && !policy.sides() ? MAX_RATED_CANDIDATES : MAX_CANDIDATES;
        int room = policy.target() - size(anchor);
        List<Integer> found = new ArrayList<>();
        for (int peer = 0; peer < states.length && found.size() < limit; peer++) {
            if (peer == anchor || !free(peer) || size(peer) > room || states[peer].allowed().compareTo(level) < 0
                    || !sameSubtree(states[anchor], states[peer], level) || !units.get(peer).rtt().containsKey(region)) {
                continue;
            }
            if (cross ? states[peer].waitMs() < policy.crossAfterMs() : units.get(peer).preferred() != region) {
                continue;
            }
            if (Tolerance.within(units.get(peer).ratingCenti(), units.get(anchor).ratingCenti(), tolerance)) {
                found.add(peer);
            }
        }
        return found;
    }

    private static boolean sameSubtree(State a, State b, MatchScope.Level level) {
        return switch (level) {
            case ZONE -> a.zone() != 0 && a.zone() == b.zone();
            case GROUP -> a.zoneGroup() != 0 && a.zoneGroup() == b.zoneGroup();
            case GLOBAL -> true;
        };
    }

    /** 从候选里给锚点凑满一局；凑不满是 null。 */
    private Pick pack(int anchor, List<Integer> peers, long tolerance, int region) {
        List<Integer> picked;
        Map<Long, Integer> sides = Map.of();
        if (policy.sides()) {
            Map<String, Integer> byId = new HashMap<>();
            byId.put(units.get(anchor).party().unitId(), anchor);
            peers.forEach(peer -> byId.put(units.get(peer).party().unitId(), peer));
            var plan = PvpTeamMatchPlanner.planMatch(policy.target() / 2, units.get(anchor).party(),
                    peers.stream().map(peer -> units.get(peer).party()).toList(), now, PvpTeamMatchPlanner.DEFAULT_TEAM_BONUS_CENTI,
                    PvpTeamMatchPlanner.DEFAULT_PREMADE_STEP_MS, policy.tolerance()).orElse(null);
            if (plan == null) {
                return null;
            }
            picked = Stream.concat(plan.side0().stream(), plan.side1().stream()).map(unit -> byId.get(unit.unitId())).toList();
            sides = plan.memberTeams();
        } else if (policy.rated()) {
            Map<Long, Integer> byPlayer = new HashMap<>();
            peers.forEach(peer -> byPlayer.put(units.get(peer).party().playerIds().getFirst(), peer));
            List<Long> closest = GlobalRegionPolicy.closest(units.get(anchor).ratingCenti(),
                    peers.stream().map(peer -> new GlobalRegionPolicy.Candidate(units.get(peer).party().playerIds().getFirst(), units.get(peer).ratingCenti())).toList(),
                    policy.target() - 1, tolerance);
            picked = closest.isEmpty() ? null : Stream.concat(Stream.of(anchor), closest.stream().map(byPlayer::get)).toList();
        } else {
            picked = exact(anchor, peers);
        }
        if (picked == null) {
            return null;
        }
        var rtts = picked.stream().mapToInt(unit -> units.get(unit).rtt().get(region)).summaryStatistics();
        return new Pick(picked, sides, region, rtts.getMax(), rtts.getSum());
    }

    /** 按排队先后精确装箱：队伍整体进出，优先排在前面的单位。 */
    private List<Integer> exact(int anchor, List<Integer> peers) {
        int target = policy.target();
        int start = size(anchor);
        List<List<Integer>> solutions = new ArrayList<>(Collections.nCopies(target + 1, null));
        solutions.set(start, List.of(anchor));
        for (int peer : peers) {
            for (int count = target; count >= start + size(peer); count--) {
                List<Integer> before = solutions.get(count - size(peer));
                if (solutions.get(count) == null && before != null) {
                    solutions.set(count, Stream.concat(before.stream(), Stream.of(peer)).toList());
                }
            }
            if (solutions.get(target) != null) {
                break;
            }
        }
        return solutions.get(target);
    }
}
