package com.game.discovery.team;

import com.game.discovery.proto.TeamInfo;

/**
 * 一个玩家此刻的组队成员关系：{@link TeamMembershipReader#readAsync} 从同一次 SQL 快照读出的永久成员关系与队伍投影。
 *
 * <p>三态对应基线 C++ {@code TeamIndexReplyKind}（cpp/libs/services/scene/player/system/player_team.h:38-45）：
 * 没有成员行 = 从没进过队（{@code keyMissing}，按无队处理）；有成员行 = 存在（tid 可以为 0：已离队但保留 epoch）；
 * 读不出或对不上 = 未知——Java 不构造本类，{@code readAsync} 异常完成。
 *
 * @param teamId     所在队（无符号）；0 = 无队（已离队，或从没进过队）
 * @param epoch      成员关系版本（无符号，只在 tid 变化时变）；从没进过队时为 0
 * @param keyMissing 没有永久成员行
 * @param info       队伍原件中的投影；{@code teamId = 0} 时恒为 null。
 *                   调用方仍核对 team_id / members / leader_id 以及成员 epoch，不将未知覆盖成无队。
 */
public record TeamMembership(long teamId, long epoch, boolean keyMissing, TeamInfo info) {

    /** 没有成员行（从没进过队）。 */
    public static final TeamMembership KEY_MISSING = new TeamMembership(0, 0, true, null);

    public TeamMembership {
        if (keyMissing && (teamId != 0 || epoch != 0 || info != null)) {
            throw new IllegalArgumentException("a player without a member row has no team, epoch or projection");
        }
        if (teamId == 0 && info != null) {
            throw new IllegalArgumentException("a player without a team has no projection");
        }
    }

    /** 在队（tid ≠ 0）。 */
    public boolean inTeam() {
        return teamId != 0;
    }
}
