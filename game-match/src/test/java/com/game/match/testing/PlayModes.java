package com.game.match.testing;

import com.game.match.ranked.PlayModeCatalog;
import com.game.match.support.MatchModes;
import com.game.table.DungeonTable;
import com.game.table.PlayModeTable;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 测试用的玩法入口白名单：按「模式 + 副本」造出合法的 PlayMode 行，并补上它引用的 Dungeon 行。 */
public final class PlayModes {

    private final List<PlayModeTable> rows = new ArrayList<>();
    private final Map<Integer, DungeonTable> dungeons = new LinkedHashMap<>();

    /** 多数用例够用的一份：1V1、5V5 开放 0 与 1 号，单人试炼 1 号，组队副本 1 号 5 人。 */
    public static PlayModeCatalog defaults() {
        return new PlayModes().open(MatchModes.ONE_V_ONE, 0, 1).open(MatchModes.FIVE_V_FIVE, 0, 1).open(MatchModes.PVE_SOLO, 1).pveTeam(1, 5).catalog();
    }

    /** 开放人数由模式固定的入口。 */
    public PlayModes open(int mode, int... configIds) {
        for (int configId : configIds) {
            row(mode, configId, mode == MatchModes.PVE_SOLO ? 1 : 0);
        }
        return this;
    }

    public PlayModes pveTeam(int configId, int maxTeamSize) {
        return row(MatchModes.PVE_TEAM, configId, maxTeamSize);
    }

    /** 分两侧的对战（论剑、技能克隆）；{@code allowed} 为空 = 1..上限全开。 */
    public PlayModes sided(int mode, int configId, int maxPerSide, Integer... allowed) {
        return row(mode, configId, maxPerSide, allowed);
    }

    private PlayModes row(int mode, int configId, int maxTeamSize, Integer... allowed) {
        rows.add(PlayModeTable.newBuilder().setId(rows.size() + 1).setMatchMode(mode).setBattleConfigId(configId).setEnabled(true)
                .setTeamSizeMax(maxTeamSize).addAllAllowedTeamSizes(List.of(allowed)).build());
        if (configId != 0) {
            // 技能克隆的模板不许有怪；其余模式有没有怪都合法
            boolean clone = mode == MatchModes.SKILL_CLONE;
            DungeonTable.Builder dungeon = DungeonTable.newBuilder().setId(configId).setMaxTeamSize(5);
            dungeons.putIfAbsent(configId, (clone ? dungeon.setBossTrialKind(15) : dungeon.addMonster(1)).build());
        }
        return this;
    }

    public PlayModeCatalog catalog() {
        return PlayModeCatalog.of(rows, dungeons.values());
    }
}
