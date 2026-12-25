package com.game.match.ranked;

import com.game.common.team.TeamPolicyContract;
import com.game.match.support.MatchModes;
import com.game.proto.match.MatchMode;
import com.game.table.ConfigTables;
import com.game.table.DungeonTable;
import com.game.table.PlayModeTable;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 玩法入口白名单（PlayMode 表）与模板时长（Dungeon 表）的只读视图，与 Go {@code catalog.go} 逐条同规则：排队、整队预检、切磋邀请都先问它
 * 「这个模式配这个模板开不开放、允许几个人」，表里没有或 {@code enabled=0} 就是不开放。
 * 任何一行不合法都整体拒绝启动，不部分开放——停用的行也校验，改成启用时不至于才发现是坏的。
 */
public final class PlayModeCatalog {

    /**
     * 模板没有填 time_limit 或不在表里（切磋、江湖生死擂的模板 0）时的战斗时长。一回合 = 出手次数 × 1.5 秒 + 回合结束 3 秒
     * + 收集指令最多 25 秒，30 回合的生死擂要打得完。
     */
    public static final int DEFAULT_BATTLE_SECONDS = 1800;
    /** 单局战斗时长上限。 */
    static final int MAX_BATTLE_SECONDS = com.game.api.match.MatchBudgets.MAX_BATTLE_SECONDS;
    /** 回合上限的换算，与战斗引擎 {@code BattleRules} 同值：没有 round_limit 时按 6 秒一回合向上取整，也没有 time_limit 时 300 回合。 */
    private static final int ROUND_SECONDS = 6;
    public static final int DEFAULT_ROUND_LIMIT = 300;

    /** @param sizes 开放的人数档（升序）；人数由模式固定的入口为空 */
    private record Entry(int maxTeamSize, List<Integer> sizes) {
    }

    /**
     * 一条撮合队列：同模式、同模板、同人数的人才排到一起。
     *
     * @param players 一局人数，对战是两侧合计；与票据的 team_size 同口径
     */
    public record Pool(int mode, int configId, int players) {
    }

    private final Map<Long, Entry> open;
    private final Map<Integer, DungeonTable> dungeons;
    private final List<Pool> pools;

    private PlayModeCatalog(Map<Long, Entry> open, Map<Integer, DungeonTable> dungeons) {
        this.open = open;
        this.dungeons = dungeons;
        List<Pool> pools = new ArrayList<>();
        open.forEach((key, entry) -> {
            int mode = (int) (key >>> 32);
            if (!MatchModes.joinable(mode)) {
                return; // 切磋与生死状点名开局，没有队列
            }
            if (entry.sizes().isEmpty()) {
                pools.add(new Pool(mode, key.intValue(), MatchModes.requiredPlayers(mode, 0)));
            }
            entry.sizes().forEach(size -> pools.add(new Pool(mode, key.intValue(), TeamPolicyContract.isSidedMode(mode) ? 2 * size : size)));
        });
        pools.sort(Comparator.comparingInt(Pool::mode).thenComparingInt(Pool::configId).thenComparingInt(Pool::players));
        this.pools = List.copyOf(pools);
    }

    public static PlayModeCatalog from(ConfigTables config) {
        return of(config.playMode().all(), config.dungeon().all());
    }

    public static PlayModeCatalog of(Iterable<PlayModeTable> rows, Iterable<DungeonTable> dungeonRows) {
        Map<Integer, DungeonTable> dungeons = new HashMap<>();
        for (DungeonTable dungeon : dungeonRows) {
            dungeons.put(dungeon.getId(), dungeon);
        }
        Map<Long, Entry> open = new HashMap<>();
        Set<Long> seen = new HashSet<>();
        for (PlayModeTable row : rows) {
            long key = key(row.getMatchMode(), row.getBattleConfigId());
            String problem = seen.add(key) ? problem(row, dungeons.get(row.getBattleConfigId())) : "duplicate (match_mode, battle_config_id)";
            if (problem != null) {
                throw new IllegalStateException("PlayMode id=" + row.getId() + ": " + problem);
            }
            if (row.getEnabled()) {
                open.put(key, new Entry(row.getTeamSizeMax(), sizes(row)));
            }
        }
        return new PlayModeCatalog(Map.copyOf(open), Map.copyOf(dungeons));
    }

    private static List<Integer> sizes(PlayModeTable row) {
        List<Integer> sizes = new ArrayList<>(row.getAllowedTeamSizesList());
        if (sizes.isEmpty()) {
            for (int size = 1; size <= row.getTeamSizeMax(); size++) {
                sizes.add(size);
            }
        }
        sizes.sort(Integer::compareTo);
        return List.copyOf(sizes);
    }

    /** 这一行哪里不合法；合法返回 null。{@code dungeon} 为 null = 模板不在 Dungeon 表里。 */
    private static String problem(PlayModeTable row, DungeonTable dungeon) {
        int mode = row.getMatchMode();
        int max = row.getTeamSizeMax();
        if (row.getBattleConfigId() != 0 && dungeon == null) {
            return "battle_config_id " + row.getBattleConfigId() + " is not in the Dungeon table";
        }
        if (dungeon != null && dungeon.getBossTrialKind() == RankedTables.BOSS_TRIAL_KIND_FESTIVAL_BEAST) {
            return "a festival beast dungeon only starts through the activity entry, not the regular whitelist";
        }
        boolean monsters = dungeon != null && dungeon.getMonsterList().stream().anyMatch(id -> id != 0);
        boolean sizedByRow = false;
        if (mode == MatchModes.PVE_SOLO) {
            if (!monsters || max != 1) {
                return "PVE_SOLO needs a dungeon with monsters and team_size_max=1";
            }
        } else if (mode == MatchModes.PVE_TEAM) {
            sizedByRow = true;
            if (!monsters || max < 1 || max > Math.min(dungeon.getMaxTeamSize(), TeamPolicyContract.CAPACITY)) {
                return "PVE_TEAM needs a dungeon with monsters and team_size_max within 1..min(Dungeon.max_team_size, " + TeamPolicyContract.CAPACITY + ")";
            }
        } else if (mode == MatchModes.PVP_TEAM || mode == MatchModes.SKILL_CLONE) {
            sizedByRow = true;
            if (max < 1 || max > TeamPolicyContract.CAPACITY) {
                return "team_size_max per side must be within 1.." + TeamPolicyContract.CAPACITY;
            }
            if (mode == MatchModes.SKILL_CLONE && (dungeon == null || monsters
                    || dungeon.getBossTrialKind() < RankedTables.BOSS_TRIAL_KIND_SKILL_CLONE_GLOBAL
                    || dungeon.getBossTrialKind() > RankedTables.BOSS_TRIAL_KIND_SKILL_CLONE_SINGLE)) {
                return "SKILL_CLONE needs a monster-free skill clone dungeon";
            }
        } else if (mode == MatchModes.ONE_V_ONE || mode == MatchModes.FIVE_V_FIVE || mode == MatchModes.PVP_CHALLENGE
                || mode == MatchModes.POLARITY_5V5 || mode == MatchMode.MATCH_MODE_JIANGHU_DUEL_VALUE) {
            if (max != 0) {
                return "the team size is fixed by the mode, team_size_max must be 0";
            }
        } else {
            return "unsupported match_mode " + mode;
        }
        Set<Integer> seen = new HashSet<>();
        for (int size : row.getAllowedTeamSizesList()) {
            if (!sizedByRow) {
                return "allowed_team_sizes is not supported for a fixed-size mode";
            }
            if (size < 1 || size > max || !seen.add(size)) {
                return "allowed_team_sizes entry " + size + " is a duplicate or outside 1..team_size_max(" + max + ")";
            }
        }
        return null;
    }

    private static long key(int mode, int configId) {
        return (Integer.toUnsignedLong(mode) << 32) | Integer.toUnsignedLong(configId);
    }

    /** 开放的入口对应的全部撮合队列，次序固定。 */
    public List<Pool> pools() {
        return pools;
    }

    /** 这个模式配这个模板是不是开放的入口。 */
    public boolean open(int mode, int configId) {
        return open.containsKey(key(mode, configId));
    }

    /** PVE_TEAM = 同场人数上限，PVP_TEAM / SKILL_CLONE = 每侧人数上限；人数由模式固定的入口与没开放的入口是 0。 */
    public int maxTeamSize(int mode, int configId) {
        Entry entry = open.get(key(mode, configId));
        return entry == null ? 0 : entry.maxTeamSize();
    }

    /** 当前开放的人数档（升序）；没开放、或人数由模式固定时为空。 */
    public List<Integer> allowedTeamSizes(int mode, int configId) {
        Entry entry = open.get(key(mode, configId));
        return entry == null ? List.of() : entry.sizes();
    }

    /** 本地匹配的一条队列凑满一局要几个人；0 = 这条队列凑不成局。 */
    public int requiredPlayers(int mode, int configId) {
        return MatchModes.requiredPlayers(mode, mode == MatchModes.PVE_TEAM ? maxTeamSize(mode, configId) : 0);
    }

    public boolean isAllowedTeamSize(int mode, int configId, int size) {
        return allowedTeamSizes(mode, configId).contains(size);
    }

    /** 模板的战斗时长（秒）：成局期限 = 提交时刻 + 备战那一段 + 它。 */
    public int battleSeconds(int configId) {
        DungeonTable dungeon = dungeons.get(configId);
        return dungeon == null || dungeon.getTimeLimit() == 0 ? DEFAULT_BATTLE_SECONDS
                : (int) Math.min(Integer.toUnsignedLong(dungeon.getTimeLimit()), MAX_BATTLE_SECONDS);
    }

    /** 引擎给这个模板定的回合上限；打满时引擎判进攻方负，计分的局把它改判平局。它与 {@link #battleSeconds} 是两个量。 */
    public int roundLimit(int configId) {
        DungeonTable dungeon = dungeons.get(configId);
        if (dungeon == null) {
            return DEFAULT_ROUND_LIMIT;
        }
        if (dungeon.getRoundLimit() != 0) {
            return dungeon.getRoundLimit();
        }
        return dungeon.getTimeLimit() == 0 ? DEFAULT_ROUND_LIMIT
                : (int) ((Integer.toUnsignedLong(dungeon.getTimeLimit()) + ROUND_SECONDS - 1) / ROUND_SECONDS);
    }
}
