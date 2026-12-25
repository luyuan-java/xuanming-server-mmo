package com.game.team.rules;

/**
 * 组队规则常量（基线 go/match/internal/team/rules.go:20-35，team-spec §0.4）。写死在代码里，不做成配置。
 *
 * <p>存储层的 TTL、重试次数等常量不在这里（归存储层，基线 store.go:31-38）。
 */
public final class TeamLimits {

    /**
     * 队伍容量。必须等于引擎每队上限 {@code kMaxBattleTeamSize}（基线 rules.go:21-23；两边各自用测试钉住字面量 5，
     * team_battle_test.go:179 TestMatchLockRules）。满员的判定是 {@code 成员数 >= CAPACITY}（rules.go:441）。
     */
    public static final int CAPACITY = com.game.common.team.TeamPolicyContract.CAPACITY;

    /** 申请有效期（毫秒，SQL 时钟口径；rules.go:26）。 */
    public static final long APPLICATION_TTL_MS = com.game.common.team.TeamPolicyContract.APPLICATION_TTL_MS;

    /** 每队申请上限；超限时淘汰最早一条、本次刚加的永不淘汰，不报错（rules.go:27、:978-1002）。 */
    public static final int MAX_APPLICATIONS = com.game.common.team.TeamPolicyContract.MAX_APPLICATIONS;

    /** 邀请有效期（毫秒；rules.go:30）。 */
    public static final long INVITE_TTL_MS = com.game.common.team.TeamPolicyContract.INVITE_TTL_MS;

    /** 每队邀请上限；超限时淘汰最早一条、本次的 target 永不淘汰（rules.go:31、:1004-1028）。 */
    public static final int MAX_INVITES_PER_TEAM = com.game.common.team.TeamPolicyContract.MAX_INVITES_PER_TEAM;

    /**
     * 每个被邀请人的待处理邀请上限。规则层不判：别的队伍发给他的邀请不在本队记录里，由存储层在提交事务里锁住他的角色行之后数（超限 → 4022）。
     */
    public static final int MAX_PENDING_INVITES_PER_INVITEE = com.game.common.team.TeamPolicyContract.MAX_PENDING_INVITES_PER_INVITEE;

    /** 队长一键召集全队归队的团队级冷却（15 秒，SQL 时钟毫秒，多副本一致）。 */
    public static final long RECALL_COOLDOWN_MS = 15_000L;

    private TeamLimits() {
    }
}
