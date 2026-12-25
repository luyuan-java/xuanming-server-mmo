package com.game.team.store;

import com.game.proto.TipInfoMessage;
import com.game.team.rules.Decision;
import java.util.Map;

/**
 * 一次成功的提交（基线 store.go CommitResult）。不可变。
 *
 * @param teamId   提交的队伍
 * @param version  提交后的 ver（解散时是被删记录的最后一版 +1）
 * @param decision 提交的决策
 * @param indexes  joined / kept / left 每个人提交后的 {@code (tid, epoch)}，与提交同一事务（不可变）
 * @param nowMs    本事务读到的数据库时钟（规则用的 now）
 * @param pushTip  快照推送附带的原因（{@code TeamSnapshotS2C.tip}，基线 store.go PushTip）；null = 不带。只有整队没打成就退出排队的
 *                 MATCH_QUEUE_CANCELED 带（放锁时按单位记下的原因填）；只随推送下发，不进存储
 */
public record CommitResult(long teamId, long version, Decision decision, Map<Long, IndexEntry> indexes, long nowMs,
                           TipInfoMessage pushTip) {

    /** 不带推送原因的提交结果。 */
    public CommitResult(long teamId, long version, Decision decision, Map<Long, IndexEntry> indexes, long nowMs) {
        this(teamId, version, decision, indexes, nowMs, null);
    }

    /** 同一次提交、换上推送原因的副本（{@code tip} 为 null 即去掉原因）。 */
    public CommitResult withPushTip(TipInfoMessage tip) {
        return new CommitResult(teamId, version, decision, indexes, nowMs, tip);
    }
}
