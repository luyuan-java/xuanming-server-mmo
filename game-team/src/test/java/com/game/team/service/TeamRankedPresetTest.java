package com.game.team.service;

import static com.game.team.service.TeamServiceFixture.actor;
import static com.game.team.service.TeamServiceFixture.deadline;
import static com.game.team.service.TeamServiceFixture.requestId;
import static com.game.team.service.TeamServiceFixture.startRequest;
import static org.assertj.core.api.Assertions.assertThat;

import com.game.proto.match.MatchMode;
import com.game.proto.team.ConfirmRankedPresetRequest;
import com.game.proto.team.StartTeamMatchRequest;
import com.game.proto.team.TeamChangeReason;
import com.game.proto.team.TeamMemberView;
import com.game.proto.team.TeamResponse;
import com.game.table.ConfigTables;
import com.game.team.rules.TeamRankedRules;
import com.game.team.rules.TeamTips;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 队伍排位预设确认（452）、名单变动失效与 PVP_TEAM 开战门禁回归。 */
class TeamRankedPresetTest {

    private static TeamResponse confirm(TeamServiceFixture fx, long caller, long teamId, int character, int pet) {
        return fx.service.confirmRankedPreset(actor(caller), ConfirmRankedPresetRequest.newBuilder().setExpectedTeamId(teamId)
                .setCharacterPresetId(character).setPetPresetId(pet).setRuleVersion(1).setRequestId(requestId()).build(), deadline());
    }

    @Test
    void 真实配表加载与非法预设版本校验() {
        TeamRankedRules rules = TeamRankedRules.from(ConfigTables.load(Path.of("../config-data/tables")));
        assertThat(rules.ruleVersion()).isEqualTo(2);
        assertThat(rules.isValidSelection(101, 201, 2)).isTrue();
        assertThat(rules.isValidSelection(103, 203, 2)).isTrue();
        assertThat(rules.isValidSelection(201, 101, 2)).isFalse();
        assertThat(rules.isValidSelection(101, 201, 1)).isFalse();
        assertThat(rules.isValidSelection(999, 201, 2)).isFalse();
        // 五行试炼志 V3 试炼誓约支持白名单与掩码边界
        assertThat(rules.supportsTrialVows(101)).isTrue();
        assertThat(rules.supportsTrialVows(112)).isTrue();
        assertThat(rules.supportsTrialVows(113)).isTrue();
        assertThat(rules.supportsTrialVows(114)).isTrue();
        assertThat(rules.supportsTrialVows(115)).isTrue();
        assertThat(rules.supportsTrialVows(109)).isFalse();
        assertThat(rules.supportsTrialVows(202)).isFalse();
        assertThat(TeamRankedRules.isValidTrialVowMask(TeamRankedRules.TRIAL_VOW_MASK_ALL)).isTrue();
        assertThat(TeamRankedRules.isValidTrialVowMask(0x10)).isFalse();
    }

    @Test
    void 队员确认预设_名单变更失效_PVP开战门禁与全员确认放行() {
        TeamServiceFixture fx = new TeamServiceFixture();
        long[] team = fx.team(2);
        long teamId = team[0];
        long leader = team[1];
        long member = team[2];

        // 1. 非法预设直接回 4034
        assertThat(confirm(fx, leader, teamId, 999, 201).getErrorMessage().getId()).isEqualTo(TeamTips.RANKED_PRESET_INVALID);

        // 2. 正式人宠会武(PVP_TEAM)已解耦为本人真实养成：仅校验规则版本（不匹配回 4034，同 Go service.go）
        assertThat(fx.start(leader, startRequest(teamId).setMatchMode(MatchMode.MATCH_MODE_PVP_TEAM).setRankedRuleVersion(99).build())
                .getErrorMessage().getId()).isEqualTo(TeamTips.RANKED_PRESET_INVALID);

        // 3. 队长确认后视图仅队长已确认，整体仍未全员确认，且向队友推送 RANKED_PRESET_CONFIRMED
        TeamResponse cLeader = confirm(fx, leader, teamId, 102, 202);
        assertThat(cLeader.hasErrorMessage()).isFalse();
        assertThat(cLeader.getTeam().getRankedPresetsAllConfirmed()).isFalse();
        assertThat(cLeader.getTeam().getRankedRuleVersion()).isEqualTo(1);
        TeamMemberView leaderView = cLeader.getTeam().getMembers(0);
        assertThat(leaderView.getRankedCharacterPresetId()).isEqualTo(102);
        assertThat(leaderView.getRankedPetPresetId()).isEqualTo(202);
        assertThat(leaderView.getRankedPresetConfirmed()).isTrue();
        assertThat(TeamServiceFixture.byReason(fx.takePushes(), TeamChangeReason.TEAM_CHANGE_REASON_RANKED_PRESET_CONFIRMED)).hasSize(1);

        // 4. 队友确认 -> 全员已确认
        TeamResponse cMember = confirm(fx, member, teamId, 103, 201);
        assertThat(cMember.hasErrorMessage()).isFalse();
        assertThat(cMember.getTeam().getRankedPresetsAllConfirmed()).isTrue();

        // 5. 新成员加入使原全员确认失效，但保留各自上次预设选择
        long third = fx.player();
        assertThat(fx.apply(third, leader).hasErrorMessage()).isFalse();
        TeamResponse joined = fx.handle(leader, third, true, teamId);
        assertThat(joined.hasErrorMessage()).isFalse();
        assertThat(joined.getTeam().getRankedPresetsAllConfirmed()).isFalse();
        assertThat(joined.getTeam().getMembers(0).getRankedPresetConfirmed()).isFalse();
        assertThat(joined.getTeam().getMembers(0).getRankedCharacterPresetId()).isEqualTo(102);

        // 6. 三人均确认后踢出一人 -> 留队两人确认态再次失效
        for (long p : new long[] {leader, member, third}) {
            assertThat(confirm(fx, p, teamId, 101, 203).hasErrorMessage()).isFalse();
        }
        TeamResponse kicked = fx.kick(leader, third, teamId);
        assertThat(kicked.hasErrorMessage()).isFalse();
        assertThat(kicked.getTeam().getRankedPresetsAllConfirmed()).isFalse();
        assertThat(kicked.getTeam().getMembersList()).allSatisfy(m -> assertThat(m.getRankedPresetConfirmed()).isFalse());

        // 7. 规则版本对得上，PVP_TEAM 开战放行
        assertThat(fx.start(leader, startRequest(teamId).setMatchMode(MatchMode.MATCH_MODE_PVP_TEAM).setRankedRuleVersion(1).build())
                .hasErrorMessage()).isFalse();
    }

    @Test
    void 整队开战非法誓约掩码与随机补人带誓约均拒收() {
        TeamServiceFixture fx = new TeamServiceFixture();
        long[] team = fx.team(2);
        for (StartTeamMatchRequest.Builder bad : List.of(
                startRequest(team[0]).setBattleConfigId(101).setMatchMode(MatchMode.MATCH_MODE_PVE_TEAM).setTrialVowMask(0x10),
                startRequest(team[0]).setBattleConfigId(101).setMatchMode(MatchMode.MATCH_MODE_PVE_TEAM).setTargetTeamSize(3).setTrialVowMask(1),
                startRequest(team[0]).setBattleConfigId(5).setMatchMode(MatchMode.MATCH_MODE_PVP_TEAM).setTrialVowMask(1))) {
            assertThat(fx.start(team[1], bad.build()).getErrorMessage().getId()).isEqualTo(TeamTips.DUNGEON_NOT_OPEN);
        }
    }
}
