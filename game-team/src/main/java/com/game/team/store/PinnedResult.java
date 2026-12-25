package com.game.team.store;

import com.game.team.rules.TeamTips;

/**
 * 钉版本提交（开战锁 / EndMatch 清锁）的结果（基线 store.go PinnedResult）。三种互斥的形态：
 * <ul>
 *   <li>{@code code != 0}：规则拒绝，没有写入；</li>
 *   <li>{@code commit != null}：已提交；</li>
 *   <li>{@code retry}：版本已变，没有写入。开战整轮重来（重新读记录、重排名单、重新预检）；EndMatch 重读。</li>
 * </ul>
 *
 * @param code   规则拒绝的 tip 码；0 = 没有拒绝
 * @param param  tip 的 parameters[0]（十进制 player_id；0 = 不带）
 * @param commit 已提交时的提交结果；否则为 null
 * @param retry  没有提交、需要重来
 */
public record PinnedResult(int code, long param, CommitResult commit, boolean retry) {

    static PinnedResult rejected(int code, long param) {
        return new PinnedResult(code, param, null, false);
    }

    static PinnedResult committed(CommitResult commit) {
        return new PinnedResult(TeamTips.OK, 0, commit, false);
    }

    static PinnedResult conflict() {
        return new PinnedResult(TeamTips.OK, 0, null, true);
    }
}
