package com.game.match.global;

import com.game.table.ZoneGroupTable;
import java.util.ArrayList;
import java.util.List;

/**
 * 撮合的范围树与逐级放宽，规则同 Go {@code match/internal/scope}：本区 → 大区（ZoneGroup 表）→ 全服，等得越久允许的范围越大，放宽要双方都同意。
 * 区号一律是合服解析之后的最终区，由调用方解析。不可变。
 */
final class MatchScope {

    /** 从窄到宽，次序就是大小。 */
    enum Level {
        ZONE, GROUP, GLOBAL;

        String label() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /** @param group 0 = 这个区没有登记大区，放宽时从本区直接到全服 */
    record Node(int zone, int group) {
        private int key(Level level) {
            return level == Level.ZONE ? zone : group;
        }
    }

    record Member(Node node, long enqueuedMs) {
    }

    /** 不分层：入队即全服。没有装配大区表的单测用。 */
    static final MatchScope OPEN = new MatchScope(List.of(), 0, 0);

    private final List<ZoneGroupTable> ranges;
    private final long groupAfterMs;
    private final long globalAfterMs;

    MatchScope(List<ZoneGroupTable> rows, long groupAfterMs, long globalAfterMs) {
        if (groupAfterMs > globalAfterMs) {
            throw new IllegalArgumentException("the zone group threshold must not exceed the global threshold");
        }
        List<ZoneGroupTable> sorted = new ArrayList<>(rows);
        sorted.sort((a, b) -> Integer.compareUnsigned(a.getZoneBegin(), b.getZoneBegin()));
        for (int i = 0; i < sorted.size(); i++) {
            ZoneGroupTable row = sorted.get(i);
            if (row.getGroupId() == 0 || row.getZoneBegin() == 0 || Integer.compareUnsigned(row.getZoneBegin(), row.getZoneEnd()) > 0
                    || i > 0 && Integer.compareUnsigned(sorted.get(i - 1).getZoneEnd(), row.getZoneBegin()) >= 0) {
                throw new IllegalStateException("ZoneGroup id=" + row.getId() + ": empty, inverted or overlapping zone range");
            }
        }
        this.ranges = List.copyOf(sorted);
        this.groupAfterMs = groupAfterMs;
        this.globalAfterMs = globalAfterMs;
    }

    Node node(int finalZone) {
        for (ZoneGroupTable range : ranges) {
            if (Integer.compareUnsigned(range.getZoneBegin(), finalZone) <= 0 && Integer.compareUnsigned(finalZone, range.getZoneEnd()) <= 0) {
                return new Node(finalZone, range.getGroupId());
            }
        }
        return new Node(finalZone, 0);
    }

    static long waitMs(long enqueuedMs, long now) {
        return Math.max(0, now - enqueuedMs);
    }

    /** 全员在这一层共同所属的子树；不一致或缺失是 0。 */
    static int shared(List<Member> members, Level level) {
        int first = members.getFirst().node().key(level);
        return members.stream().allMatch(member -> member.node().key(level) == first) ? first : 0;
    }

    /** 能装下全员的最窄一层；空名单、或有人没有归属区时是 null，一律不成组。 */
    static Level common(List<Member> members) {
        if (members.isEmpty() || members.stream().anyMatch(member -> member.node().zone() == 0)) {
            return null;
        }
        return shared(members, Level.ZONE) != 0 ? Level.ZONE : shared(members, Level.GROUP) != 0 ? Level.GROUP : Level.GLOBAL;
    }

    /** 一个单位此刻允许的最宽一层：等待取最短的成员；队伍自己本来就跨的范围不用再等。没有归属区时是 null。 */
    Level allowed(List<Member> unit, long now) {
        Level own = common(unit);
        if (own == null) {
            return null;
        }
        long wait = unit.stream().mapToLong(member -> waitMs(member.enqueuedMs(), now)).min().orElse(0);
        Level byWait = wait >= globalAfterMs ? Level.GLOBAL : wait >= groupAfterMs ? Level.GROUP : Level.ZONE;
        return own.compareTo(byWait) > 0 ? own : byWait;
    }

    /** 这些单位能成一局就回这一局跨到的层，不能回 null。只有一个单位时没有陌生人，不受放宽约束。 */
    Level admit(List<List<Member>> units, long now) {
        Level level = common(units.stream().flatMap(List::stream).toList());
        if (level == null || units.size() == 1) {
            return level;
        }
        for (List<Member> unit : units) {
            Level allowed = allowed(unit, now);
            if (allowed == null || allowed.compareTo(level) < 0) {
                return null;
            }
        }
        return level;
    }
}
