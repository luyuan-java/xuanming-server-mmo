package com.game.match.tournament;

import com.game.match.global.GlobalRegionPolicy;
import com.game.match.global.pb.GlobalProbeProfile;
import com.game.match.global.pb.GlobalProfileRow;
import com.game.pbmysql.PbMysql;
import com.google.protobuf.InvalidProtocolBufferException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 一批参赛者此刻的开战条件。只作开局前的筛选；准入事务照样逐人复核。
 *
 * @param regions 区域探测有效的人 → 硬延迟内可用的机房
 * @param busy    票被别的排队或对局占着的人
 */
public record TournamentFighters(Map<Long, Set<Integer>> regions, Set<Long> busy) {

    @FunctionalInterface
    public interface Source {
        TournamentFighters load(Connection c, Collection<Long> players, long nowMs) throws SQLException;
    }

    /** 一次查出这批人的探测档案与票（各一条 IN 查询）。 */
    public static Source global(int hardLatencyMs) {
        PbMysql db = new PbMysql();
        db.register(GlobalProfileRow.getDefaultInstance());
        return (c, players, nowMs) -> {
            if (players.isEmpty()) {
                return new TournamentFighters(Map.of(), Set.of());
            }
            Map<Long, Set<Integer>> regions = new HashMap<>();
            for (GlobalProfileRow row : db.findAllByKvIn(c, GlobalProfileRow.class, "player_id", players)) {
                if (row.getExpiresMs() <= nowMs) {
                    continue;
                }
                try {
                    Set<Integer> usable = GlobalRegionPolicy.latencies(
                            GlobalProbeProfile.parseFrom(row.getPayload()), nowMs, hardLatencyMs).keySet();
                    if (!usable.isEmpty()) {
                        regions.put(row.getPlayerId(), usable);
                    }
                } catch (InvalidProtocolBufferException undecodable) {
                    // 认不出的探测档案按没探测处理：重新探测即可，不是库的错误
                }
            }
            // 不占着的四种：已终止；上一局的票（3，准入时会核那一局打完没有，打完当场放掉、没打完这次就开不成）；排队过期还没人回收；从没用过的占位行
            List<Long> busy = TournamentSql.numbers(c, "SELECT player_id FROM match_global_ticket WHERE player_id IN("
                    + TournamentSql.marks(players.size()) + ") AND state NOT IN(3,4) AND NOT (state=1 AND expires_ms<=? AND queue_unit_id='')"
                    + " AND NOT (state=0 AND ticket='' AND request_id='' AND formation_id=0)", players, nowMs);
            return new TournamentFighters(regions, Set.copyOf(busy));
        };
    }

    /** 这几个阵容的人都能开战，而且至少有一个机房对所有人都在硬延迟内。空阵容不能开战。 */
    @SafeVarargs
    final boolean canFight(List<Long>... lineups) {
        Set<Integer> common = null;
        for (List<Long> lineup : lineups) {
            if (lineup.isEmpty()) {
                return false;
            }
            for (long player : lineup) {
                Set<Integer> usable = regions.get(player);
                if (usable == null || busy.contains(player)) {
                    return false;
                }
                if (common == null) {
                    common = new HashSet<>(usable);
                } else {
                    common.retainAll(usable);
                }
            }
        }
        return common != null && !common.isEmpty();
    }

    /** 这个阵容的人区域探测都有效。离线超过探测有效期的人没有，驱动据此撤掉离线队的等待单。 */
    boolean probed(List<Long> lineup) {
        return !lineup.isEmpty() && regions.keySet().containsAll(lineup);
    }
}
