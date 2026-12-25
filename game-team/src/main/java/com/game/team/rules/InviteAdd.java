package com.game.team.rules;

/**
 * 要写进被邀请人反查表（{@code team_invite_authority}）的一项（基线 rules.go InviteIndexAdd）。
 *
 * @param inviteeId  被邀请人（无符号）
 * @param expireAtMs 邀请截止（SQL 时钟毫秒，无符号）
 */
public record InviteAdd(long inviteeId, long expireAtMs) {
}
