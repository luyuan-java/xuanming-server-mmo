package com.game.match.global;

import com.game.match.completion.pb.BattleCompletionRow;
import com.game.match.global.pb.GlobalFormationRow;
import com.game.proto.BattleActivityContext;
import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.CreateBattleRequest;
import com.game.proto.match.MatchMode;
import com.google.protobuf.InvalidProtocolBufferException;
import java.util.HashSet;
import java.util.Set;

/**
 * 一局的三份原件——成局行、前置围栏行、持久建房原件——对不对得上。只看传进来的行，不碰库、不看时间。
 * 开打前落库、COMPLETE 提交、各条自动作废与人工处置（{@link StrandedCase}）都用这一份核对：自动路径认得的局人工不碰，
 * 人工能碰的局自动路径一定不认，两边不会抢同一局。
 *
 * <p>核不过时回第一项不通过的原因码（ASCII，进日志、人工处置的展示与审计行；逐条含义见 {@code docs/ops/match-stranded-formation-runbook.md}），
 * 空串 = 通过。
 */
final class FormationOriginal {

    private FormationOriginal() {
    }

    /** 围栏行：终局协议、建房前取的能力证据、执行端的采用回执。与 SQL 里的 {@code GlobalMatchStore.RECOVERABLE_SHAPE} 同一规则。 */
    static String fenceProblem(GlobalFormationRow f, BattleCompletionRow fence) {
        if (fence == null) {
            return "outcome_fence_missing";
        }
        if (fence.getOutcomeProtocolVersion() != 1) {
            return "outcome_protocol";
        }
        if (fence.getPreflightSupportedVersion() != 1) {
            return "preflight_version";
        }
        if (f.getInstanceId().isEmpty()) {
            return "target_instance_missing";
        }
        if (f.getOperationId().isEmpty()) {
            return "operation_missing";
        }
        if (!fence.getPlacementOperationId().equals(f.getOperationId()) || !fence.getTargetInstanceId().equals(f.getInstanceId())) {
            return "outcome_fence_mismatch";
        }
        if (!fence.getPreflightInstanceId().equals(f.getInstanceId())) {
            return "preflight_instance_mismatch";
        }
        return fence.getAdoptedOutcomeObserved() && fence.getAdoptedOutcomeProtocolVersion() != 1 ? "adopted_legacy" : "";
    }

    /** @param create {@link #decode} 的结果，null = 解不开 */
    static String createProblem(GlobalFormationRow f, CreateBattleRequest create) {
        if (create == null) {
            return "create_undecodable";
        }
        return create.getOutcomeProtocolVersion() != 1 ? "create_protocol" : bindingProblem(f, create);
    }

    static CreateBattleRequest decode(GlobalFormationRow f) {
        try {
            return CreateBattleRequest.parseFrom(f.getCreateRequest());
        } catch (InvalidProtocolBufferException corrupt) {
            return null;
        }
    }

    /** 建房请求正文与成局行逐项核对。 */
    static String bindingProblem(GlobalFormationRow f, CreateBattleRequest create) {
        MatchMode mode = MatchMode.forNumber(f.getMode());
        if (mode == null || mode == MatchMode.MATCH_MODE_UNSPECIFIED || mode == MatchMode.MATCH_MODE_3V3) {
            return "mode_unsupported";
        }
        if (create.getBattleId() != f.getBattleId()) {
            return "battle_id_mismatch";
        }
        if (!create.getPlacementOperationId().equals(f.getOperationId())) {
            return "operation_mismatch";
        }
        if (!create.getTargetInstanceId().equals(f.getInstanceId())) {
            return "target_instance_mismatch";
        }
        if (create.getBattleConfigId() != f.getConfigId()) {
            return "config_mismatch";
        }
        if (create.getMatchMode() != f.getMode()) {
            return "mode_mismatch";
        }
        if (create.getRequiredPhysicalRegion() != f.getRegion()) {
            return "region_mismatch";
        }
        if (create.getDeadlineMs() == 0) {
            return "deadline_missing";
        }
        if (create.getDeadlineMs() != f.getDeadlineMs()) {
            return "deadline_mismatch";
        }
        if (create.getCreatedAtMs() <= 0 || create.getCreatedAtMs() < f.getCreatedMs()) {
            return "created_before_formation";
        }
        if (create.getDeadlineMs() <= create.getCreatedAtMs()) {
            return "created_after_deadline";
        }
        if (!sameActivity(f, create)) {
            return "activity_mismatch";
        }
        return rosterProblem(f, create, mode);
    }

    private static boolean sameActivity(GlobalFormationRow f, CreateBattleRequest create) {
        try {
            return create.getActivityContext().equals(BattleActivityContext.parseFrom(f.getActivityContext()));
        } catch (InvalidProtocolBufferException corrupt) {
            return false;
        }
    }

    /** 真人按成局名单的次序在前，守旗阵的 AI 守卫在后；两侧人数合这个模式的规矩。 */
    private static String rosterProblem(GlobalFormationRow f, CreateBattleRequest create, MatchMode mode) {
        int humans = f.getMembersCount();
        int guards = mode == MatchMode.MATCH_MODE_GUILD_WAR_SIEGE ? f.getAiDefenderSnapshotsCount() : 0;
        if (create.getPlayersCount() == 0 || create.getPlayersCount() != humans + guards) {
            return "players_count_mismatch";
        }
        Set<Long> unique = new HashSet<>();
        int[] sides = new int[2];
        for (int i = 0; i < create.getPlayersCount(); i++) {
            BattlePlayerSnapshot player = create.getPlayers(i);
            boolean expected = i < humans ? player.getPlayerId() == f.getMembers(i).getPlayerId()
                    : player.getAiControlled() && player.getTeamIndex() == 1;
            if (player.getPlayerId() == 0 || !unique.add(player.getPlayerId()) || !expected) {
                return "roster_mismatch";
            }
            int side = player.getTeamIndex();
            if (side != 0 && side != 1 || mode == MatchMode.MATCH_MODE_PVP_CHALLENGE && side != i) {
                return "team_mismatch";
            }
            sides[side]++;
        }
        return sidesFit(mode, sides[0], sides[1], humans) ? "" : "team_mismatch";
    }

    private static boolean sidesFit(MatchMode mode, int attackers, int defenders, int humans) {
        return switch (mode) {
            case MATCH_MODE_5V5, MATCH_MODE_POLARITY_5V5 -> attackers == 5 && defenders == 5;
            case MATCH_MODE_1V1, MATCH_MODE_PVP_CHALLENGE -> attackers == 1 && defenders == 1;
            case MATCH_MODE_PVP_TEAM, MATCH_MODE_SEASON_TOURNAMENT, MATCH_MODE_JIANGHU_DUEL, MATCH_MODE_SKILL_CLONE ->
                    attackers == defenders && attackers >= 1 && attackers <= 5;
            case MATCH_MODE_GUILD_WAR_PVP -> attackers >= 1 && attackers <= 5 && defenders >= 1 && defenders <= 5;
            // 攻旗局：真人全在进攻方；守旗阵可以为空，守方由副本模板出镇守使怪物
            case MATCH_MODE_GUILD_WAR_SIEGE -> attackers == humans && attackers <= 5 && defenders <= 5;
            case MATCH_MODE_PVE_SOLO -> attackers == 1 && defenders == 0;
            // 其余都是打怪，全员在 0 侧
            default -> defenders == 0;
        };
    }
}
