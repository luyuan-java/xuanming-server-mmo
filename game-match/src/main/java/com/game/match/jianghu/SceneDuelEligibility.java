package com.game.match.jianghu;

import com.game.common.deadline.Deadline;
import com.game.match.gather.ScenePreparer;
import com.game.match.jianghu.JianghuDuelService.EligibilityCheck;
import com.game.proto.CheckJianghuDuelEligibilityRequest;
import com.game.proto.CheckJianghuDuelEligibilityResponse;
import com.game.proto.JianghuDuelPrepareFee;
import com.game.proto.JianghuPlayerEligibilityEntry;
import com.game.proto.match.JianghuWritTier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 下战书前向参战者所在的各个 scene 核对：人都在场、谁开了闭关免战、下战书的队长付不付得起。同一个 scene 上的人合成一次问。 */
public final class SceneDuelEligibility {

    /** 十个人的定位加各场景的问答合计。 */
    private static final long BUDGET_MS = 3_000;

    private SceneDuelEligibility() {
    }

    /** 读不到位置、场景答不出来都抛运行时异常。 */
    public static EligibilityCheck check(ScenePreparer scenes, List<Long> sideA, List<Long> sideB, long payerId, JianghuDuelPrepareFee fee) {
        Deadline deadline = Deadline.after(BUDGET_MS);
        List<Long> everyone = new ArrayList<>(sideA);
        everyone.addAll(sideB);
        Map<ScenePreparer.Endpoint, List<Long>> byScene = new LinkedHashMap<>();
        for (long playerId : everyone) {
            Optional<ScenePreparer.Endpoint> at = scenes.find(playerId, deadline);
            if (at.isEmpty()) {
                return EligibilityCheck.OFFLINE;
            }
            byScene.computeIfAbsent(at.get(), scene -> new ArrayList<>()).add(playerId);
        }
        boolean selfRefuses = false;
        boolean targetRefuses = false;
        boolean sufficientFee = false;
        boolean feePending = false;
        boolean anyOffline = false;
        for (Map.Entry<ScenePreparer.Endpoint, List<Long>> group : byScene.entrySet()) {
            boolean payerHere = group.getValue().contains(payerId);
            CheckJianghuDuelEligibilityRequest.Builder request = CheckJianghuDuelEligibilityRequest.newBuilder().addAllPlayerIds(group.getValue());
            if (payerHere) {
                request.setPayerPlayerId(payerId).setWritTier(fee.getWritTier());
                if (fee.getWritTier() == JianghuWritTier.JIANGHU_WRIT_TIER_GOLD_ITEM_VALUE) {
                    request.setItemConfigId(fee.getItemConfigId());
                } else {
                    request.setSilverCost(fee.getSilverCost());
                }
            }
            CheckJianghuDuelEligibilityResponse answer = scenes.duelEligibility(group.getKey(), request.build(), deadline);
            if (answer.getPlayersCount() != group.getValue().size()) {
                throw new IllegalStateException("duel eligibility reply misses players scene=" + group.getKey());
            }
            if (payerHere) {
                sufficientFee = answer.getPayerHasSufficientFee();
                feePending = answer.getPayerSilverFeePending();
            }
            for (JianghuPlayerEligibilityEntry player : answer.getPlayersList()) {
                anyOffline |= !player.getOnlineOnNode();
                if (player.getDuelRefuseStrangers()) {
                    selfRefuses |= sideA.contains(player.getPlayerId());
                    targetRefuses |= sideB.contains(player.getPlayerId());
                }
            }
        }
        return new EligibilityCheck(selfRefuses, targetRefuses, sufficientFee, feePending, anyOffline);
    }
}
