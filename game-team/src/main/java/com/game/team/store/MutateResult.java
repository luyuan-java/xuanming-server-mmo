package com.game.team.store;

import com.game.team.rules.Decision;

/**
 * {@link TeamStore#mutate} 的完整结果（基线 store.go MutateResult；服务层的映射见 team-spec §3.1 {@code runMutate}）。
 *
 * @param outcome   结局
 * @param code      {@link Outcome#REJECTED} 时的 tip 码（规则拒绝、4003 / 4022 索引拒绝、4029 冲突耗尽）；其余结局为 0
 * @param param     tip 的 parameters[0]（十进制 player_id；0 = 不带）
 * @param snapshot  最后一轮事务里读到的（调用者 tid / epoch + 绑定队伍的记录）；冲突耗尽时为 null
 * @param decision  最后一轮规则输出（从未跑到规则时是零值 {@link Decision#unchanged()}）。{@code decision.code() != 0} 表示
 *                  规则拒绝——此时视图可与 snapshot 同源；为 0 的 REJECTED（索引拒绝 / 冲突耗尽）改用自由读
 * @param commit    {@link Outcome#COMMITTED} 时的提交；其余为 null
 * @param conflicts 本次遇到的版本冲突次数（服务层记 {@code team_commit_retry_total}）；用尽时等于 {@link TeamStore#COMMIT_RETRIES}
 */
public record MutateResult(Outcome outcome, int code, long param, Snapshot snapshot, Decision decision,
                           CommitResult commit, int conflicts) {

    public MutateResult {
        decision = decision == null ? Decision.unchanged() : decision;
    }

    MutateResult withConflicts(int count) {
        return new MutateResult(outcome, code, param, snapshot, decision, commit, count);
    }
}
