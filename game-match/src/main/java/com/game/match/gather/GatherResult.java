package com.game.match.gather;

import java.util.Objects;

/**
 * 一次开局的结果（{@code global.GlobalMatchService#runTeam} 的 future 的值）。
 *
 * @param ok       true = 已建房（{@code outcome} 是 {@link GatherOutcome#SUCCESS}）；false = 没开成，或此刻还不知道（见各结局的说明）
 * @param outcome  结局标签（指标、日志、{@code TeamGatherReply.outcome}）
 * @param battleId 这一局的 battle_id：成功时非 0；失败时能确定是哪一局就带上，否则为 0，只进日志
 */
public record GatherResult(boolean ok, GatherOutcome outcome, long battleId) {

    public GatherResult {
        Objects.requireNonNull(outcome, "outcome");
        if (ok != (outcome == GatherOutcome.SUCCESS)) {
            throw new IllegalArgumentException("ok does not match outcome: ok=" + ok + " outcome=" + outcome);
        }
        if (ok && battleId == 0) {
            throw new IllegalArgumentException("a successful launch must carry a battle_id");
        }
    }

    public static GatherResult success(long battleId) {
        return new GatherResult(true, GatherOutcome.SUCCESS, battleId);
    }

    /** @param outcome 不能是 {@link GatherOutcome#SUCCESS} */
    public static GatherResult failed(GatherOutcome outcome, long battleId) {
        return new GatherResult(false, outcome, battleId);
    }
}
