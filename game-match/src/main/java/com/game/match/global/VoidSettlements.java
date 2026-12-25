package com.game.match.global;

import com.game.proto.BattleSettlementData;
import com.game.proto.eBattleOutcome;

/**
 * 作废战斗结算（{@code BATTLE_OUTCOME_VOID = 4}）只由 match 的作废决定产出，绝不携带任何奖励、消耗、血蓝终值或活动扩展字段；
 * 「只许出现哪些字段」由收的一方核（game-inbox 登记时、场景入账时）。
 */
public final class VoidSettlements {

    private VoidSettlements() {
    }

    public static BattleSettlementData build(long battleId, long playerId, int teamIndex,
                                             long finishedAtMs, int matchMode, int battleConfigId) {
        if (battleId == 0 || playerId == 0) {
            throw new IllegalArgumentException("作废结算必须携带非零 battle_id 与 player_id");
        }
        BattleSettlementData.Builder builder = BattleSettlementData.newBuilder()
                .setBattleId(battleId)
                .setPlayerId(playerId)
                .setOutcome(eBattleOutcome.BATTLE_OUTCOME_VOID);
        if (teamIndex != 0) {
            builder.setPlayerTeamIndex(teamIndex);
        }
        if (finishedAtMs != 0) {
            builder.setFinishedAtMs(finishedAtMs);
        }
        if (matchMode != 0) {
            builder.setMatchMode(matchMode);
        }
        if (battleConfigId != 0) {
            builder.setBattleConfigId(battleConfigId);
        }
        return builder.build();
    }
}
