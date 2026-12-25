package com.game.team.store;

import com.game.common.deadline.Deadline.DependencyException;

/**
 * {@link TeamStore#endMatch} 的完整结果（基线 store.go EndMatchResult）。
 *
 * @param stop      结局
 * @param commit    {@link EndMatchStop#RELEASED} 时的清锁提交；否则为 null
 * @param conflicts 清锁提交遇到的版本冲突次数
 * @param lastError 最后一次数据库故障（循环退避后重试，只在 {@link EndMatchStop#DEADLINE} / {@link EndMatchStop#INTERRUPTED} 时有参考意义）；
 *                  没有出过故障为 null
 */
public record EndMatchResult(EndMatchStop stop, CommitResult commit, int conflicts, DependencyException lastError) {
}
