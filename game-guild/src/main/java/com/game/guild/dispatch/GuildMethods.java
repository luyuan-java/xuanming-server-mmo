package com.game.guild.dispatch;

import java.util.List;
import java.util.stream.Stream;

/**
 * {@code guildpb.GuildService} 的全部方法名（消息号只取自 {@code MessageIdRegistry}，代码里不写数字）。
 * 指标的 {@code method} 标签也只取这里的名字或 {@code unrouted}（AGENTS.md §5）。
 *
 * <p>只有两种处置：{@link #FORBIDDEN}（内部的 UpdateGuildScore 与两个推送）不收客户端上行，基线会话白名单不含它们（session.go）→
 * PermissionDenied → 路由服信封 1003；其余 {@link #handled()} 都进工作线程池处理，分组只为启动日志看得清。
 */
public final class GuildMethods {

    /** 服务裸名（{@code message_id.txt} 的键前缀，如 {@code 8=GuildServiceUpdateGuildScore}）。 */
    public static final String SERVICE = "GuildService";

    // ---- 帮会核心 ----
    public static final String CREATE_GUILD = "CreateGuild";
    public static final String GET_GUILD = "GetGuild";
    public static final String GET_PLAYER_GUILD = "GetPlayerGuild";
    public static final String LEAVE_GUILD = "LeaveGuild";
    public static final String DISBAND_GUILD = "DisbandGuild";
    public static final String SET_ANNOUNCEMENT = "SetAnnouncement";
    public static final String RENAME_GUILD = "RenameGuild";
    public static final String SET_GUILD_MEMBER_ROLE = "SetGuildMemberRole";
    public static final String KICK_GUILD_MEMBER = "KickGuildMember";
    public static final String TRANSFER_GUILD_LEADER = "TransferGuildLeader";
    public static final String APPLY_JOIN_GUILD = "ApplyJoinGuild";
    public static final String CANCEL_GUILD_APPLICATION = "CancelGuildApplication";
    public static final String LIST_MY_GUILD_APPLICATIONS = "ListMyGuildApplications";
    public static final String LIST_GUILD_APPLICATIONS = "ListGuildApplications";
    public static final String REVIEW_GUILD_APPLICATION = "ReviewGuildApplication";
    public static final String GET_GUILD_RANK = "GetGuildRank";
    public static final String GET_GUILD_RANK_BY_GUILD = "GetGuildRankByGuild";

    // ---- 客户端不得上行：内部方法与推送 ----
    public static final String UPDATE_GUILD_SCORE = "UpdateGuildScore";
    public static final String NOTIFY_GUILD_CHANGED = "NotifyGuildChanged";
    public static final String NOTIFY_GUILD_WAR_ALERT = "NotifyGuildWarAlert";

    // ---- 经济 ----
    public static final String GET_GUILD_DONATE_OPTIONS = "GetGuildDonateOptions";
    public static final String DONATE_TO_GUILD = "DonateToGuild";
    public static final String UPGRADE_GUILD = "UpgradeGuild";
    public static final String GET_GUILD_SHOP = "GetGuildShop";
    public static final String BUY_GUILD_SHOP_GOODS = "BuyGuildShopGoods";
    public static final String UNLOCK_GUILD_EMBLEM = "UnlockGuildEmblem";
    public static final String EQUIP_GUILD_EMBLEM = "EquipGuildEmblem";

    // ---- 活动 ----
    public static final String GET_GUILD_ACTIVITIES = "GetGuildActivities";
    public static final String LIGHT_GUILD_LANTERN = "LightGuildLantern";
    public static final String CLAIM_GUILD_REUNION = "ClaimGuildReunion";
    public static final String START_GUILD_TRIAL = "StartGuildTrial";
    public static final String RESPOND_GUILD_TRIAL_INVITE = "RespondGuildTrialInvite";

    // ---- 帮战 ----
    public static final String GET_GUILD_WAR_OVERVIEW = "GetGuildWarOverview";
    public static final String SET_GUILD_WAR_STANCE = "SetGuildWarStance";
    public static final String REGISTER_GUILD_WAR_GARRISON = "RegisterGuildWarGarrison";
    public static final String START_GUILD_WAR_BATTLE = "StartGuildWarBattle";
    public static final String CLAIM_GUILD_WAR_MILESTONE = "ClaimGuildWarMilestone";
    public static final String CLAIM_GUILD_WAR_DIVIDEND = "ClaimGuildWarDividend";
    public static final String POST_GUILD_WAR_BOUNTY = "PostGuildWarBounty";
    public static final String TRACK_GUILD_WAR_BOUNTY = "TrackGuildWarBounty";
    public static final String GET_GUILD_WAR_BATTLE_RESULT = "GetGuildWarBattleResult";
    public static final String INSPECT_FIELD_WAR_TARGETS = "InspectFieldWarTargets";
    public static final String ISSUE_GUILD_WAR_FEUD = "IssueGuildWarFeud";
    public static final String RESPOND_GUILD_WAR_FEUD = "RespondGuildWarFeud";

    // ---- 江湖恩怨墙 ----
    public static final String GET_GUILD_JIANGHU_GRUDGE_WALL = "GetGuildJianghuGrudgeWall";

    public static final List<String> CLIENT_REQUESTS = List.of(CREATE_GUILD, GET_GUILD, GET_PLAYER_GUILD, LEAVE_GUILD,
            DISBAND_GUILD, SET_ANNOUNCEMENT, RENAME_GUILD, SET_GUILD_MEMBER_ROLE, KICK_GUILD_MEMBER, TRANSFER_GUILD_LEADER,
            APPLY_JOIN_GUILD, CANCEL_GUILD_APPLICATION, LIST_MY_GUILD_APPLICATIONS, LIST_GUILD_APPLICATIONS,
            REVIEW_GUILD_APPLICATION, GET_GUILD_RANK, GET_GUILD_RANK_BY_GUILD);

    public static final List<String> ECONOMY_REQUESTS = List.of(GET_GUILD_DONATE_OPTIONS, DONATE_TO_GUILD, UPGRADE_GUILD,
            GET_GUILD_SHOP, BUY_GUILD_SHOP_GOODS, UNLOCK_GUILD_EMBLEM, EQUIP_GUILD_EMBLEM);

    public static final List<String> FORBIDDEN = List.of(UPDATE_GUILD_SCORE, NOTIFY_GUILD_CHANGED, NOTIFY_GUILD_WAR_ALERT);

    public static final List<String> ACTIVITY_REQUESTS = List.of(GET_GUILD_ACTIVITIES, LIGHT_GUILD_LANTERN, CLAIM_GUILD_REUNION,
            START_GUILD_TRIAL, RESPOND_GUILD_TRIAL_INVITE);

    public static final List<String> WAR_REQUESTS = List.of(GET_GUILD_WAR_OVERVIEW, SET_GUILD_WAR_STANCE,
            REGISTER_GUILD_WAR_GARRISON, START_GUILD_WAR_BATTLE, CLAIM_GUILD_WAR_MILESTONE, CLAIM_GUILD_WAR_DIVIDEND,
            POST_GUILD_WAR_BOUNTY, TRACK_GUILD_WAR_BOUNTY, GET_GUILD_WAR_BATTLE_RESULT, INSPECT_FIELD_WAR_TARGETS,
            ISSUE_GUILD_WAR_FEUD, RESPOND_GUILD_WAR_FEUD);

    public static final List<String> JIANGHU_REQUESTS = List.of(GET_GUILD_JIANGHU_GRUDGE_WALL);

    private GuildMethods() {
    }

    /** 进处理器的全部方法。 */
    public static List<String> handled() {
        return Stream.of(CLIENT_REQUESTS, ECONOMY_REQUESTS, ACTIVITY_REQUESTS, WAR_REQUESTS, JIANGHU_REQUESTS)
                .flatMap(List::stream).toList();
    }

    /** 契约里的全部方法（启动校验：每个都必须在 message_id.txt 里）。 */
    public static List<String> all() {
        return Stream.concat(handled().stream(), FORBIDDEN.stream()).toList();
    }
}
