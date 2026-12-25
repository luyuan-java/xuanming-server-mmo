package com.game.match.ranked;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.match.support.MatchModes;
import com.game.match.testing.PlayModes;
import com.game.table.ConfigTables;
import com.game.table.DungeonTable;
import com.game.table.PlayModeTable;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 玩法入口白名单：正式表里开放与不开放的入口、人数档、时长与回合上限，以及哪些行会让进程起不来。 */
class PlayModeCatalogTest {

    private static final DungeonTable BOSS = DungeonTable.newBuilder().setId(1).setMaxTeamSize(5).addMonster(1).build();

    private static PlayModeTable.Builder row(int mode, int config, int max) {
        return PlayModeTable.newBuilder().setId(9).setMatchMode(mode).setBattleConfigId(config).setTeamSizeMax(max).setEnabled(true);
    }

    private static void refused(PlayModeTable.Builder row, DungeonTable dungeon, String why) {
        assertThatThrownBy(() -> PlayModeCatalog.of(List.of(row.build()), List.of(dungeon))).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PlayMode id=9").hasMessageContaining(why);
    }

    @Test
    void 正式表_开放的入口与人数档_时长与回合上限按模板() {
        PlayModeCatalog modes = PlayModeCatalog.from(ConfigTables.load(Path.of("..", "config-data", "tables")));

        assertThat(modes.open(MatchModes.ONE_V_ONE, 1)).isTrue();
        assertThat(modes.open(MatchModes.ONE_V_ONE, 0)).as("1V1 只开放 1 号模板").isFalse();
        assertThat(modes.open(MatchModes.PVE_SOLO, 2)).as("2 号副本没有单人入口").isFalse();
        assertThat(modes.open(MatchModes.PVE_TEAM, 101)).isTrue();
        assertThat(modes.allowedTeamSizes(MatchModes.PVE_TEAM, 101)).contains(3, 5);
        assertThat(modes.allowedTeamSizes(MatchModes.PVP_TEAM, 5)).as("论剑首测只开 1V1 与 3V3").containsExactly(1, 3);
        assertThat(modes.maxTeamSize(MatchModes.PVP_TEAM, 5)).isEqualTo(5);
        assertThat(modes.maxTeamSize(MatchModes.ONE_V_ONE, 1)).as("人数由模式固定").isZero();
        assertThat(modes.battleSeconds(1)).isEqualTo(1800);
        assertThat(modes.battleSeconds(0)).as("没有模板").isEqualTo(1800);
        assertThat(modes.roundLimit(1)).isEqualTo(300);
    }

    @Test
    void 停用的行不开放_但照样校验() {
        assertThat(PlayModeCatalog.of(List.of(row(MatchModes.PVE_TEAM, 1, 5).setEnabled(false).build()), List.of(BOSS)).open(MatchModes.PVE_TEAM, 1)).isFalse();
        refused(row(MatchModes.PVE_TEAM, 1, 6).setEnabled(false), BOSS, "PVE_TEAM");
    }

    @Test
    void 不合法的行整体拒启() {
        refused(row(MatchModes.PVE_SOLO, 2, 1), BOSS, "not in the Dungeon table");
        refused(row(MatchModes.PVE_SOLO, 1, 1), BOSS.toBuilder().clearMonster().build(), "PVE_SOLO");
        refused(row(MatchModes.PVE_TEAM, 1, 1), BOSS.toBuilder().setBossTrialKind(RankedTables.BOSS_TRIAL_KIND_FESTIVAL_BEAST).build(), "festival beast");
        refused(row(MatchModes.PVP_TEAM, 1, 5).addAllowedTeamSizes(6), BOSS, "allowed_team_sizes");
        refused(row(MatchModes.ONE_V_ONE, 1, 2), BOSS, "fixed by the mode");
        refused(row(MatchModes.THREE_V_THREE, 1, 0), BOSS, "unsupported match_mode");
        refused(row(MatchModes.SKILL_CLONE, 1, 5), BOSS, "SKILL_CLONE");
        assertThatThrownBy(() -> new PlayModes().open(MatchModes.ONE_V_ONE, 1, 1).catalog()).hasMessageContaining("duplicate");
    }
}
