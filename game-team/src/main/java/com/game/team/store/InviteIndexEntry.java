package com.game.team.store;

/**
 * 被邀请人反查索引里的一项（基线 store.go InviteEntry）。
 *
 * @param teamId     队伍（无符号）
 * @param expireAtMs 邀请截止（毫秒，无符号）
 * @param score      {@code expireAtMs} 的十进制串，只用于 {@link TeamStore#pruneInvite} 的比较
 */
public record InviteIndexEntry(long teamId, long expireAtMs, String score) {
}
