package com.game.common.zone;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * 不停服合服的读侧规则：把原始区解析成最终区（同 mmorpg {@code go/shared/placement/merged_zone.go}）。
 *
 * <p>合服只往 {@code zone_merged_into} 写一行「源区 → 目标区」，角色、帮会、上架、榜单、票据里记的都还是原始区，写入时也一律写原始区。
 * 凡是按区比较、分组、查询，或者把区号给客户端看，都先解析：比较用 {@link #sameFinalZone}，{@code zone IN (...)} 用 {@link #memberZonesOf}。
 * 说「在哪」的区号不解析：场景节点、gate、登录所在的区、玩家位置、战斗落点。
 *
 * <p>不可变，线程安全。常驻服务从 {@code game-discovery} 的 {@code MergedZoneCache} 取快照，一次判定只取一次。
 */
public final class MergedZoneResolver {

    /** 连着合服（5→6→7）每次多一跳，16 跳远超运营上会发生的次数；再多只可能是表写坏了，和成环一样拒绝。 */
    public static final int MAX_HOPS = 16;

    private final Map<Integer, Integer> mergedInto;
    private final Map<Integer, Integer> finalBySource = new HashMap<>();
    private final Map<Integer, Set<Integer>> membersByFinal = new HashMap<>();

    private MergedZoneResolver(Map<Integer, Integer> mergedInto) {
        this.mergedInto = Map.copyOf(mergedInto);
        for (int source : this.mergedInto.keySet()) {
            int last = follow(source);
            finalBySource.put(source, last);
            Set<Integer> members = membersByFinal.computeIfAbsent(last, zone -> new TreeSet<>(Integer::compareUnsigned));
            members.add(last);
            members.add(source);
        }
        membersByFinal.replaceAll((zone, members) -> Collections.unmodifiableSet(members));
    }

    /**
     * @param mergedInto 源区 → 目标区（uint32 位模式）；没合过服就是空表
     * @throws IllegalStateException 有一条链成环、超过 {@link #MAX_HOPS} 跳或碰到 0 区：解析错了就是把玩家分进错的区，宁可整份不用
     */
    public static MergedZoneResolver of(Map<Integer, Integer> mergedInto) {
        return new MergedZoneResolver(mergedInto);
    }

    /**
     * 读一次 {@code zone_merged_into}。
     *
     * @throws SQLException 读不到，或者表写坏了（见 {@link #of}）：两种都不能当成「没合过服」
     */
    public static MergedZoneResolver read(Connection connection, int timeoutSeconds) throws SQLException {
        Map<Integer, Integer> mergedInto = new HashMap<>();
        try (var statement = connection.prepareStatement("SELECT zone_id,target_zone FROM zone_merged_into")) {
            statement.setQueryTimeout(timeoutSeconds);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    mergedInto.put((int) rows.getLong(1), (int) rows.getLong(2));
                }
            }
        }
        try {
            return of(mergedInto);
        } catch (IllegalStateException broken) {
            throw new SQLException("zone_merged_into is broken: " + broken.getMessage(), broken);
        }
    }

    private int follow(int source) {
        int zone = source;
        for (int hops = 0; ; hops++) {
            Integer next = mergedInto.get(zone);
            if (next == null) {
                return zone;
            }
            if (source == 0 || next == 0 || hops == MAX_HOPS) {
                throw new IllegalStateException("the merge chain of zone " + Integer.toUnsignedString(source)
                        + " has a cycle, more than " + MAX_HOPS + " hops or a zero zone, stuck at " + Integer.toUnsignedString(zone));
            }
            zone = next;
        }
    }

    /** {@code zone} 的最终区；没被合走就是它自己。 */
    public int resolveFinalZone(int zone) {
        return finalBySource.getOrDefault(zone, zone);
    }

    /** 两个区合服之后是不是同一个区。 */
    public boolean sameFinalZone(int a, int b) {
        return resolveFinalZone(a) == resolveFinalZone(b);
    }

    /**
     * 最终落在同一个区的全部原始区：含最终区自己，无符号升序，不会为空。
     * 传一个已经被合走的区，得到的也是它最终区的完整一组。
     */
    public Set<Integer> memberZonesOf(int zone) {
        int last = resolveFinalZone(zone);
        return membersByFinal.getOrDefault(last, Set.of(last));
    }

    /** 没有沿链解析的原始映射（只读）：源区 → 目标区。 */
    public Map<Integer, Integer> rawMappings() {
        return mergedInto;
    }

    /** 日志用：{@code 5->6, 6->7}。 */
    @Override
    public String toString() {
        return mergedInto.entrySet().stream().sorted(Map.Entry.comparingByKey(Integer::compareUnsigned))
                .map(merge -> Integer.toUnsignedString(merge.getKey()) + "->" + Integer.toUnsignedString(merge.getValue()))
                .collect(Collectors.joining(", "));
    }
}
