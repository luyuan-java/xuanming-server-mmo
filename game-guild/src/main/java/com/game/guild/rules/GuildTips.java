package com.game.guild.rules;

import com.game.table.CommonErrorTip;
import com.game.table.GuildErrorTip;
import java.util.Set;

/**
 * 帮会的 tip 码（基线 go/guild/internal/constants/constants.go:62-136，guild-spec §0.4）与仓储拒绝 → 答复的映射（§2.7 mapWriteErr）。
 *
 * <p>码值只能取自导表生成的 {@code GuildErrorTip.guild_error} / {@code CommonErrorTip.common_error}，不许手写数字（同基线
 * constants_test.go TestNoHandWrittenTipCodes；Java 侧由 {@code GuildTipsTest} 扫描本文件钉住）。帮会段 14000–14041 全部列出：
 * 4.4 发 14000–14021，14022–14031 是 4.5 的经济段（guild-economy-spec §0.4），14032–14041 是 4.6 的活动段（批次 0.3 契约同步到
 * mmorpg 73b852f3 才进 Java 契约；4.6 落地前只有常量，没有发生点）。
 * 经济事务的哨兵经 {@link #forReject} 映射（基线 economyTip 先认经济哨兵、余下交 mapWriteErr，economy_logic.go:313-344）；
 * 通道关闭（14026）、配表缺行（故障）、op_id 发号失败（14008）是服务层的答复，不经 {@link GuildReject}（§7.9）。
 *
 * <p>故障分类：基线由 Tip.xlsx 的 fault 列生成（go/shared/generated/tip/faults.go:61-62），帮会段是 14008（发号器坏了）与 4.6 的
 * 14041（历练调 match 失败）两个故障（指标计 {@code fault}，仍以 in-band 回客户端）。Java 的配置表没有 fault 列，所以这里写死
 * {@link #FAULTS} = {14008, 14041}，并用测试钉住。
 *
 * <p>每个 tip 的英文原因串在 {@link GuildTip}（按发生点列出）。
 */
public final class GuildTips {

    /** 成功（不设 {@code error_message}）。 */
    public static final int OK = GuildErrorTip.guild_error.kGuild_errorOK_VALUE;

    // ---- 帮会段：4.4 发的码（guild_error_tip.proto:9-54） ----

    public static final int ALREADY_IN_GUILD = GuildErrorTip.guild_error.kGuildAlreadyInGuild_VALUE;
    public static final int GUILD_NOT_FOUND = GuildErrorTip.guild_error.kGuildNotFound_VALUE;
    public static final int NOT_IN_GUILD = GuildErrorTip.guild_error.kGuildNotInGuild_VALUE;
    public static final int GUILD_FULL = GuildErrorTip.guild_error.kGuildFull_VALUE;
    public static final int LEADER_CANT_LEAVE = GuildErrorTip.guild_error.kGuildLeaderCantLeave_VALUE;
    /** 只用于解散（guild_logic.go:494-498）。 */
    public static final int NOT_LEADER = GuildErrorTip.guild_error.kGuildNotLeader_VALUE;
    public static final int NO_PERMISSION = GuildErrorTip.guild_error.kGuildNoPermission_VALUE;
    public static final int NOT_RANKED = GuildErrorTip.guild_error.kGuildNotRanked_VALUE;
    /** 发号器不可用：帮会段唯一的 in-band 故障码。 */
    public static final int ID_GEN_UNAVAILABLE = GuildErrorTip.guild_error.kGuildIdGenUnavailable_VALUE;
    public static final int NAME_INVALID = GuildErrorTip.guild_error.kGuildNameInvalid_VALUE;
    public static final int NAME_TAKEN = GuildErrorTip.guild_error.kGuildNameTaken_VALUE;
    public static final int ANNOUNCEMENT_TOO_LONG = GuildErrorTip.guild_error.kGuildAnnouncementTooLong_VALUE;
    public static final int HOME_ZONE_UNKNOWN = GuildErrorTip.guild_error.kGuildHomeZoneUnknown_VALUE;
    public static final int ZONE_MERGING = GuildErrorTip.guild_error.kGuildZoneMerging_VALUE;
    public static final int TARGET_NOT_MEMBER = GuildErrorTip.guild_error.kGuildTargetNotMember_VALUE;
    public static final int CANNOT_TARGET_SELF = GuildErrorTip.guild_error.kGuildCannotTargetSelf_VALUE;
    public static final int RANK_TOO_LOW = GuildErrorTip.guild_error.kGuildRankTooLow_VALUE;
    public static final int OFFICER_LIMIT = GuildErrorTip.guild_error.kGuildOfficerLimit_VALUE;
    public static final int APPLICATION_NOT_FOUND = GuildErrorTip.guild_error.kGuildApplicationNotFound_VALUE;
    public static final int APPLICATION_LIMIT = GuildErrorTip.guild_error.kGuildApplicationLimit_VALUE;
    public static final int APPLICATION_QUEUE_FULL = GuildErrorTip.guild_error.kGuildApplicationQueueFull_VALUE;
    /** 写冲突 / 过载：玩家原地重试一次即可。 */
    public static final int BUSY_RETRY = GuildErrorTip.guild_error.kGuildBusyRetry_VALUE;

    // ---- 帮会段：4.5 经济段（guild_error_tip.proto:55-74；4.4 不发） ----

    public static final int FUNDS_INSUFFICIENT = GuildErrorTip.guild_error.kGuildFundsInsufficient_VALUE;
    public static final int MAX_LEVEL = GuildErrorTip.guild_error.kGuildMaxLevel_VALUE;
    public static final int DONATE_LIMIT = GuildErrorTip.guild_error.kGuildDonateLimit_VALUE;
    public static final int CURRENCY_INSUFFICIENT = GuildErrorTip.guild_error.kGuildCurrencyInsufficient_VALUE;
    public static final int ASSET_PENDING = GuildErrorTip.guild_error.kGuildAssetPending_VALUE;
    public static final int ASSET_REJECTED = GuildErrorTip.guild_error.kGuildAssetRejected_VALUE;
    public static final int SHOP_GOODS_NOT_FOUND = GuildErrorTip.guild_error.kGuildShopGoodsNotFound_VALUE;
    public static final int SHOP_LEVEL_TOO_LOW = GuildErrorTip.guild_error.kGuildShopLevelTooLow_VALUE;
    public static final int SHOP_LIMIT = GuildErrorTip.guild_error.kGuildShopLimit_VALUE;
    public static final int CONTRIBUTION_INSUFFICIENT = GuildErrorTip.guild_error.kGuildContributionInsufficient_VALUE;

    // ---- 帮会段：4.6 活动段（guild_error_tip.proto:76-94；批次 0.3 随契约同步进来，Java 的 4.6 还没落地，暂无发生点） ----

    /** 活动行不存在 / 未启用 / 不在档期 / 不是该类型当前选中的行（基线 ErrActivityNotOpen）。 */
    public static final int ACTIVITY_NOT_OPEN = GuildErrorTip.guild_error.kGuildActivityNotOpen_VALUE;
    /** 本人本游戏日参与次数已用完。 */
    public static final int ACTIVITY_ALREADY_CLAIMED = GuildErrorTip.guild_error.kGuildActivityAlreadyClaimed_VALUE;
    /** 中秋团圆未锁存且满足入帮时长的在线成员不足阈值。 */
    public static final int ACTIVITY_THRESHOLD_NOT_REACHED = GuildErrorTip.guild_error.kGuildActivityThresholdNotReached_VALUE;
    /** 历练名单不合法（人数越界、重复、不含发起人、有人离线 / 在战斗 / 不在本帮）。 */
    public static final int TRIAL_TEAM_INVALID = GuildErrorTip.guild_error.kGuildTrialTeamInvalid_VALUE;
    /** 帮会等级低于活动的 min_guild_level。 */
    public static final int ACTIVITY_LEVEL_TOO_LOW = GuildErrorTip.guild_error.kGuildActivityLevelTooLow_VALUE;
    /** 入帮未满 GuildRule.activity_join_min_hours 小时。 */
    public static final int ACTIVITY_JOIN_TOO_RECENT = GuildErrorTip.guild_error.kGuildActivityJoinTooRecent_VALUE;
    /** 历练邀请房间不存在 / 已过期 / 已结束，或调用者不在名单里。 */
    public static final int TRIAL_INVITE_EXPIRED = GuildErrorTip.guild_error.kGuildTrialInviteExpired_VALUE;
    /** 有人婉拒或发起人取消，房间已解散。 */
    public static final int TRIAL_INVITE_DECLINED = GuildErrorTip.guild_error.kGuildTrialInviteDeclined_VALUE;
    /** 同一发起人两次建房间隔不足 GuildRule.trial_invite_cooldown_seconds。 */
    public static final int TRIAL_INVITE_COOLDOWN = GuildErrorTip.guild_error.kGuildTrialInviteCooldown_VALUE;
    /** match 不可用 / 超时 / 出错，或剩余预算不够调它：活动段唯一的 in-band 故障码。 */
    public static final int TRIAL_SERVICE_BUSY = GuildErrorTip.guild_error.kGuildTrialServiceBusy_VALUE;
    /**
     * 历练已登记对局、之后被 match 作废（开局后 SQL ABORT 或发房前中止）：业务拒绝（基线 constants.go:180 ErrTrialBattleAborted，
     * 2026-11-11）。Java 历练链路尚未改用它（仍按旧口径处理），PARITY 登记 Java 待做。
     */
    public static final int TRIAL_BATTLE_ABORTED = GuildErrorTip.guild_error.kGuildTrialBattleAborted_VALUE;

    // ---- 内容安全与帮会改名（14043–14047） ----

    /** 帮名命中敏感词。 */
    public static final int NAME_SENSITIVE = GuildErrorTip.guild_error.kGuildNameSensitive_VALUE;
    /** 公告命中敏感词。 */
    public static final int ANNOUNCEMENT_SENSITIVE = GuildErrorTip.guild_error.kGuildAnnouncementSensitive_VALUE;
    /** 内容安全服务不可达或超时（fault = 1）。 */
    public static final int TEXT_CHECK_UNAVAILABLE = GuildErrorTip.guild_error.kGuildTextCheckUnavailable_VALUE;
    /** 帮会改名冷却中。 */
    public static final int RENAME_COOLDOWN = GuildErrorTip.guild_error.kGuildRenameCooldown_VALUE;
    /** 新帮名与当前帮名相同。 */
    public static final int RENAME_SAME_NAME = GuildErrorTip.guild_error.kGuildRenameSameName_VALUE;

    // ---- 全天帮战 V2 段（14048–14071） ----

    public static final int WAR_NOT_OPEN = GuildErrorTip.guild_error.kGuildWarNotOpen_VALUE;
    public static final int WAR_LEVEL_TOO_LOW = GuildErrorTip.guild_error.kGuildWarLevelTooLow_VALUE;
    public static final int WAR_SAME_GUILD = GuildErrorTip.guild_error.kGuildWarSameGuild_VALUE;
    public static final int WAR_TARGET_PEACE_MODE = GuildErrorTip.guild_error.kGuildWarTargetPeaceMode_VALUE;
    public static final int WAR_SELF_PEACE_MODE = GuildErrorTip.guild_error.kGuildWarSelfPeaceMode_VALUE;
    public static final int WAR_PEACE_COOLDOWN = GuildErrorTip.guild_error.kGuildWarPeaceCooldown_VALUE;
    public static final int WAR_TARGET_PROTECTED = GuildErrorTip.guild_error.kGuildWarTargetProtected_VALUE;
    public static final int WAR_TARGET_IN_BATTLE = GuildErrorTip.guild_error.kGuildWarTargetInBattle_VALUE;
    public static final int WAR_TARGET_OFFLINE = GuildErrorTip.guild_error.kGuildWarTargetOffline_VALUE;
    public static final int WAR_SAFE_ZONE = GuildErrorTip.guild_error.kGuildWarSafeZone_VALUE;
    public static final int WAR_TEAM_INVALID = GuildErrorTip.guild_error.kGuildWarTeamInvalid_VALUE;
    public static final int WAR_TEAM_SIZE_EXCEEDS_ROAD_LIMIT = GuildErrorTip.guild_error.kGuildWarTeamSizeExceedsRoadLimit_VALUE;
    public static final int WAR_LEYLINE_NOT_FOUND = GuildErrorTip.guild_error.kGuildWarLeylineNotFound_VALUE;
    public static final int WAR_GARRISON_FULL = GuildErrorTip.guild_error.kGuildWarGarrisonFull_VALUE;
    public static final int WAR_GARRISON_COOLDOWN = GuildErrorTip.guild_error.kGuildWarGarrisonCooldown_VALUE;
    public static final int WAR_MILESTONE_LOCKED = GuildErrorTip.guild_error.kGuildWarMilestoneLocked_VALUE;
    public static final int WAR_MILESTONE_CLAIMED = GuildErrorTip.guild_error.kGuildWarMilestoneClaimed_VALUE;
    public static final int WAR_DIVIDEND_EMPTY = GuildErrorTip.guild_error.kGuildWarDividendEmpty_VALUE;
    public static final int WAR_BOUNTY_INVALID_TARGET = GuildErrorTip.guild_error.kGuildWarBountyInvalidTarget_VALUE;
    public static final int WAR_BOUNTY_ALREADY_ACTIVE = GuildErrorTip.guild_error.kGuildWarBountyAlreadyActive_VALUE;
    public static final int WAR_BOUNTY_LIMIT = GuildErrorTip.guild_error.kGuildWarBountyLimit_VALUE;
    public static final int WAR_BOUNTY_NOT_FOUND = GuildErrorTip.guild_error.kGuildWarBountyNotFound_VALUE;
    public static final int WAR_TRACK_COOLDOWN = GuildErrorTip.guild_error.kGuildWarTrackCooldown_VALUE;
    /** 帮战匹配或外部服务不可用（fault = 1）。 */
    public static final int WAR_SERVICE_BUSY = GuildErrorTip.guild_error.kGuildWarServiceBusy_VALUE;
    /** 帮战 V2.5 · 宿敌约战战书（14072–14075）。 */
    public static final int WAR_FEUD_COOLDOWN = GuildErrorTip.guild_error.kGuildWarFeudCooldown_VALUE;
    public static final int WAR_FEUD_ALREADY_ACTIVE = GuildErrorTip.guild_error.kGuildWarFeudAlreadyActive_VALUE;
    public static final int WAR_FEUD_NOT_FOUND = GuildErrorTip.guild_error.kGuildWarFeudNotFound_VALUE;
    public static final int WAR_FEUD_INVALID_TARGET = GuildErrorTip.guild_error.kGuildWarFeudInvalidTarget_VALUE;

    /** B3 帮会定制帮徽（14076–14079）。 */
    public static final int EMBLEM_INVALID = GuildErrorTip.guild_error.kGuildEmblemInvalid_VALUE;
    public static final int EMBLEM_ALREADY_UNLOCKED = GuildErrorTip.guild_error.kGuildEmblemAlreadyUnlocked_VALUE;
    public static final int EMBLEM_NOT_UNLOCKED = GuildErrorTip.guild_error.kGuildEmblemNotUnlocked_VALUE;
    public static final int EMBLEM_PRICE_CHANGED = GuildErrorTip.guild_error.kGuildEmblemPriceChanged_VALUE;

    // ---- 通用段（tip_text.json） ----

    /** 信封故障：依赖故障、处理器异常、无会话、请求体非法、上行 8 / 220（§7.3）。 */
    public static final int SERVICE_UNAVAILABLE = CommonErrorTip.common_error.kServiceUnavailable_VALUE;
    /** D13：4.5 / 4.6 的号在 4.4 期间回 in-band；契约里有但不归 guild 的号回信封（§7.3）。 */
    public static final int FEATURE_UNAVAILABLE = CommonErrorTip.common_error.kFeatureUnavailable_VALUE;
    /** 契约里没有的消息号（信封；§7.3）。 */
    public static final int MESSAGE_ID_NOT_FOUND = CommonErrorTip.common_error.kMessageIdNotFound_VALUE;
    /**
     * 客户端幂等键复用了却换了参数（另一个选项 / 商品 / 份数，或跨方法），或去重记录指向的指令已不在：in-band 业务拒绝、不写入
     * （基线 economy_logic.go clientRequestMismatch；mmorpg 05-economy.md 顶部「客户端幂等键」覆盖块）。
     */
    public static final int INVALID_PARAMETER = CommonErrorTip.common_error.kInvalidParameter_VALUE;

    /** 帮会段内的 in-band 故障码集合（基线 faults.go：GuildIdGenUnavailable、GuildTrialServiceBusy、GuildTextCheckUnavailable、GuildWarServiceBusy）。 */
    public static final Set<Integer> FAULTS = Set.of(ID_GEN_UNAVAILABLE, TRIAL_SERVICE_BUSY, TEXT_CHECK_UNAVAILABLE, WAR_SERVICE_BUSY);

    /** 故障答复（ErrLeaderMismatch / ErrGuildLevelConfigMissing）的基线 gRPC 文案（guild_manage_logic.go:325）。 */
    public static final String INCONSISTENT_REASON = "guild data or configuration is inconsistent";

    /**
     * guild 段的声明（基线 go/shared/generated/tip/segments.go:43，源头是 Tip.xlsx 组头 {@code //guild_error base=14000 width=1000}）。
     * 这是段声明而不是 tip 码；Java 没有生成的段表，只能照抄。
     */
    private static final int SEGMENT_BASE = 14000;
    private static final int SEGMENT_WIDTH = 1000;

    private static final RejectReply.Fault INCONSISTENT = new RejectReply.Fault(INCONSISTENT_REASON);

    private GuildTips() {
    }

    /** 是否是 in-band 故障（指标计 {@code fault}、打 ERROR）；其余非 0 码都是业务拒绝。 */
    public static boolean isFault(int code) {
        return FAULTS.contains(code);
    }

    /** 码是否落在 guild 段 {@code [14000, 15000)} 内（基线判属看 [Base, Base+Width)，不看已分配上界）。 */
    public static boolean isGuildCode(int code) {
        return code >= SEGMENT_BASE && code < SEGMENT_BASE + SEGMENT_WIDTH;
    }

    /**
     * 仓储拒绝 → 答复（基线 mapWriteErr 整表，guild_manage_logic.go:281-329；单测 guild_manage_logic_test.go:397）。
     *
     * <p>与基线的一处结构差异：基线 mapWriteErr 不认 ErrGuildNameTaken / ErrAnnouncementForbidden（落到 default 当故障），
     * 它们只在建帮 / 改公告的调用点先行映射成 14010 / 14006（guild_logic.go:274-275、:544-546）。这两个拒绝也只会由那两个事务产生，
     * 所以 Java 直接并进本表，结果与基线相同。解散的 RANK_TOO_LOW 要回 14005，用 {@link #forDisbandReject}。
     */
    public static RejectReply forReject(GuildReject reject) {
        return switch (reject) {
            // 别区的帮会与不存在的帮会同一答复，不向客户端透露「它在别的区」。
            case GUILD_GONE, ZONE_MISMATCH -> tip(GuildTip.GUILD_NOT_FOUND, RejectReply.MappingRepair.VERIFY_AGAINST_CACHED);
            case NOT_MEMBER -> tip(GuildTip.NOT_A_MEMBER, RejectReply.MappingRepair.VERIFY_AGAINST_CACHED);
            case TARGET_NOT_MEMBER -> tip(GuildTip.TARGET_NOT_MEMBER);
            case RANK_TOO_LOW -> tip(GuildTip.RANK_TOO_LOW);
            case OFFICER_LIMIT -> tip(GuildTip.OFFICER_LIMIT);
            case LEADER_CANT_LEAVE -> tip(GuildTip.LEADER_CANT_LEAVE);
            case GUILD_FULL -> tip(GuildTip.GUILD_FULL);
            // 缓存说他没入帮、MySQL 说他入了：以 MySQL 为准，顺手把 0 映射纠正回来。
            case ALREADY_IN_GUILD -> tip(GuildTip.ALREADY_IN_GUILD, RejectReply.MappingRepair.VERIFY_AGAINST_ZERO);
            case NAME_TAKEN -> tip(GuildTip.NAME_TAKEN);
            case ANNOUNCEMENT_FORBIDDEN -> tip(GuildTip.NO_PERMISSION);
            case APPLICATION_NOT_FOUND -> tip(GuildTip.APPLICATION_NOT_FOUND);
            case APPLICATION_LIMIT -> tip(GuildTip.APPLICATION_LIMIT);
            case QUEUE_FULL -> tip(GuildTip.APPLICATION_QUEUE_FULL);
            case ZONE_MERGING -> tip(GuildTip.ZONE_MERGING);
            // 记 INFO 不记 ERROR；绝不能回信封（会让客户端进重连隔离）。
            case WRITE_CONFLICT -> tip(GuildTip.WRITE_CONFLICT);
            // 双存储互相矛盾 / 配表缺行：不是玩家能修的，必须以故障形式暴露出来让人看见。
            case LEADER_MISMATCH, LEVEL_CONFIG_MISSING -> INCONSISTENT;
            // ---- 4.5 经济哨兵（economyTip，economy_logic.go:313-344；先认经济哨兵，余下才走 mapWriteErr） ----
            // 捐献选项的 min_guild_level 与商品的 required_guild_level 共用一个码（05 §5.12）。
            case LEVEL_TOO_LOW -> tip(GuildTip.GUILD_LEVEL_TOO_LOW);
            case DONATE_LIMIT -> tip(GuildTip.DONATE_LIMIT);
            case SHOP_LIMIT -> tip(GuildTip.SHOP_LIMIT);
            case CONTRIBUTION_INSUFFICIENT -> tip(GuildTip.CONTRIBUTION_INSUFFICIENT);
            case MAX_LEVEL -> tip(GuildTip.MAX_LEVEL);
            case FUNDS_INSUFFICIENT -> tip(GuildTip.FUNDS_INSUFFICIENT);
            // 守卫拒绝不是故障（再发新指令会破坏 scene 账本窗口的正确性证明）：服务记 INFO，不记 ERROR。
            case TOO_MANY_PENDING -> tip(GuildTip.TOO_MANY_PENDING);
            // 经济服务在映射之前就拦下它（按去重记录回首次结果）；别的写事务不会产生它。万一漏到这里回「忙，请重试」：
            // 客户端带同一个键重发，会在事务前的查重里直接拿到首次结果，不会重复执行。
            case CLIENT_REQUEST_REPLAYED -> tip(GuildTip.WRITE_CONFLICT);
            case RENAME_COOLDOWN -> tip(GuildTip.RENAME_COOLDOWN);
            case RENAME_SAME_NAME -> tip(GuildTip.RENAME_SAME_NAME);
            case EMBLEM_ALREADY_UNLOCKED -> tip(GuildTip.EMBLEM_ALREADY_UNLOCKED);
            case EMBLEM_NOT_UNLOCKED -> tip(GuildTip.EMBLEM_NOT_UNLOCKED);
        };
    }

    /**
     * 解散专用：RANK_TOO_LOW 回 14005「not guild leader」（解散只有帮主能做，沿用「只有会长可以执行该操作」文案；
     * guild_logic.go:491-498 在 mapWriteErr 之前拦截），其余同 {@link #forReject}。
     *
     * <p>NOT_MEMBER 同样回 14005、不自愈映射：存储为 expected_guild_id（mmorpg client-request-ordering.md O14）才把「已不是本帮成员」从
     * RANK_TOO_LOW 里分出来，带了该字段的请求在服务层先行截走；走到这里的只有旧客户端（expected = 0），答复与区分之前逐字相同。
     */
    public static RejectReply forDisbandReject(GuildReject reject) {
        return reject == GuildReject.RANK_TOO_LOW || reject == GuildReject.NOT_MEMBER ? tip(GuildTip.NOT_GUILD_LEADER)
                : forReject(reject);
    }

    private static RejectReply tip(GuildTip tip) {
        return new RejectReply.Tip(tip, RejectReply.MappingRepair.NONE);
    }

    private static RejectReply tip(GuildTip tip, RejectReply.MappingRepair repair) {
        return new RejectReply.Tip(tip, repair);
    }
}
