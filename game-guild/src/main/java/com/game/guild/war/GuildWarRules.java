package com.game.guild.war;

import com.game.proto.BattleSettlementData;
import com.game.proto.guild.GuildWarBattleKind;
import com.game.proto.guild.GuildWarBountyStatus;
import com.game.proto.guild.GuildWarBountyTier;
import com.game.table.ConfigTables;
import com.game.table.DungeonTable;
import com.game.table.GuildWarMilestoneTable;
import com.game.table.GuildWarRuleTable;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * 帮会全天帮战 V2 的纯规则（与 Go 权威版 {@code go/guild/internal/war/rules.go} 逐项同口径，无 I/O、无墙钟、完全确定性）。
 * 奖励数值以 {@code docs/planning/guild-play-v2.md} 第 2 层奖励表为准。
 */
public final class GuildWarRules {

    public static final int RULE_ROW_ID = 1;
    public static final int SAFE_ZONE_SCENE_ID = 1;

    public static final int DEFAULT_MIN_LEVEL = 15;
    public static final int DEFAULT_LEYLINE_MAX_HP = 1000;
    public static final int DEFAULT_LEYLINE_CAPTURE_INIT_HP = 600;
    public static final int DEFAULT_LEYLINE_SHIELD_SEC = 900;
    public static final int DEFAULT_LEYLINE_PVP_DAMAGE = 120;
    public static final int DEFAULT_LEYLINE_SIEGE_DAMAGE = 80;
    public static final int DEFAULT_LEYLINE_DEFENSE_HEAL = 40;
    public static final int DEFAULT_GARRISON_MAX_SLOTS = 5;
    public static final int DEFAULT_GARRISON_REFRESH_COOLDOWN_SEC = 60;
    public static final int DEFAULT_PEACE_COOLDOWN_SEC = 60;
    public static final int DEFAULT_POST_BATTLE_PROTECT_SEC = 10;
    public static final int DEFAULT_DIMINISH_WINDOW_SEC = 1800;
    public static final int DEFAULT_DIVIDEND_INTERVAL_SEC = 3600;
    public static final int DEFAULT_DIVIDEND_GUILD_WEEKLY_CAP = 24;
    public static final int DEFAULT_DIVIDEND_PLAYER_WEEKLY_CAP = 12;
    public static final long DEFAULT_DIVIDEND_MIN_MERIT = 15L;
    public static final long DEFAULT_DIVIDEND_SILVER = 1500L;
    public static final long DEFAULT_DIVIDEND_CONTRIBUTION = 40L;
    /** 每产出一份分红，占领帮的帮会资金同时加这么多。 */
    public static final long DEFAULT_DIVIDEND_GUILD_FUNDS = 600L;
    public static final long DEFAULT_BOUNTY_NORMAL_SILVER = 5000L;
    public static final long DEFAULT_BOUNTY_HEAVY_SILVER = 15000L;
    public static final long DEFAULT_BOUNTY_PUBLIC_FUNDS = 2000L;
    public static final long DEFAULT_BOUNTY_PUBLIC_SILVER_POOL = 6000L;
    public static final int DEFAULT_BOUNTY_TAX_BPS = 1000;
    public static final int DEFAULT_BOUNTY_TTL_SEC = 86400;
    public static final int DEFAULT_BOUNTY_IMMUNITY_SEC = 1800;
    public static final int DEFAULT_BOUNTY_COUNTER_KILL_TEAR = 2;
    public static final int DEFAULT_BOUNTY_DAILY_PAYOUT_CAP = 5;
    public static final int DEFAULT_BOUNTY_PUBLIC_DAILY_LIMIT = 2;
    public static final int DEFAULT_TRACK_COOLDOWN_SEC = 15;
    public static final int DEFAULT_GOLD_LEYLINE_BONUS_BPS = 15000;
    public static final int DEFAULT_RIVALRY_BONUS_BPS = 2000;
    public static final int DEFAULT_FEUD_BONUS_BPS = 2500;
    public static final int DEFAULT_FEUD_ACCEPT_WINDOW_SEC = 900;
    public static final int DEFAULT_FEUD_DURATION_SEC = 7200;
    public static final int DEFAULT_FEUD_COOLDOWN_SEC = 86400;
    public static final int FEUD_FREE_DIMINISH_FIGHTS = 3;
    public static final int STREAK_BROADCAST_MIN = 5;
    public static final int RIVALRY_CLASH_THRESHOLD = 5;

    /**
     * 约战到点后的结算宽限：约战结束前打完、结果还在 Kafka 路上的对局，宽限内结算到照常计分；宽限过后才收官定胜负，更晚到的按非约战局结算。
     * 10 分钟盖住结果消费者对同一条结果的整条重试链（退避 1 秒起翻倍、30 秒封顶，第 20 次失败约 4 到 8 分钟后隔离）再加一次重平衡。
     * 收官晚几分钟只是战报晚到，漏计一局却可能翻转胜负。
     */
    public static final int FEUD_SETTLE_GRACE_SEC = 600;

    /** 踢同一座守旗阵 30 分钟内前几场拿全额；之后按同对手递减的同一档走。 */
    public static final int SIEGE_FREE_REPEATS = 6;

    /** 真人帮战负 / 平要过的防挂机门槛：总回合数与本人（含宝宝）手动回合数。 */
    public static final int MIN_ROUNDS_FOR_NON_WIN_REWARD = 3;
    public static final int MIN_MANUAL_ROUNDS_FOR_NON_WIN_REWARD = 2;

    // ---- guild_war_battle.bounty_outcome_tag：结算页横幅报哪一项额外奖励（0 无）。同局几项都有时后写的盖前面 ----

    /** 终结敌方连胜悬赏。 */
    public static final int TAG_STREAK_ENDED = 1;
    /** 追杀成功销单。 */
    public static final int TAG_HUNTED = 2;
    /** 目标反杀一名追兵（未到撕单数）。 */
    public static final int TAG_COUNTER_KILL = 3;
    /** 目标反杀够数撕单。 */
    public static final int TAG_TORN = 4;
    /** 破旗首功。 */
    public static final int TAG_BANNER_BREAK = 5;

    /**
     * 灵脉静态元数据。灵脉名不在服务端：客户端按 ID 显示本地化名字。
     *
     * @param guardianBattleConfigId 灵脉守卫副本模板（Dungeon 表）：没有守旗阵可打时攻旗局用它开局，守方是模板怪物组里的镇守使
     */
    public record LeylineMeta(int id, int sceneConfigId, int guardianBattleConfigId) {
    }

    /** 按 ID 升序（结算按这个次序点锁本区全部灵脉）。 */
    public static final List<LeylineMeta> ALL_LEYLINES = List.of(
            new LeylineMeta(1, 9000, 401),
            new LeylineMeta(2, 34, 402),
            new LeylineMeta(3, 30, 403)
    );

    public record GoldLeylineWindow(int leylineId, long endsAtMs) {
    }

    public record BountyTierSpec(long costSilver, long taxSilver, long poolSilver, long costGuildFunds,
                                 boolean requiresOfficer) {
    }

    /** 一方单人基础奖励；帮会资金是这一方的帮这一局拿一份（只在这一方有人拿到基础奖励时入账）。 */
    public record SideReward(long contribution, long silver, long guildFunds, long merit) {
        public static final SideReward ZERO = new SideReward(0L, 0L, 0L, 0L);
    }

    /**
     * 一局里另发给某一个人的额外奖励：帮贡、银两、战功给本人，帮会资金给他这一局所在的帮。同一个人一局拿到几种就相加；
     * 不吃同对手递减与金脉 / 宿敌倍率，各自另有防刷规则。
     */
    public record BonusReward(long contribution, long silver, long guildFunds, long merit) {
        public static final BonusReward ZERO = new BonusReward(0L, 0L, 0L, 0L);

        public BonusReward plus(BonusReward o) {
            return new BonusReward(contribution + o.contribution, silver + o.silver, guildFunds + o.guildFunds, merit + o.merit);
        }

        public boolean isZero() {
            return equals(ZERO);
        }
    }

    /** 破旗首功：最后一击把敌帮灵脉旗势打空。 */
    public static final BonusReward BANNER_BREAK_BONUS = new BonusReward(120L, 5000L, 800L, 50L);
    /** 追杀成功：银两是托管赏金（{@link BountyResolution#rewardSilver}），不在这里。 */
    public static final BonusReward BOUNTY_HUNT_BONUS = new BonusReward(100L, 0L, 200L, 25L);
    /** 反杀追兵：每一次计数的反杀都有，撕单的那一次也算（撕单另拿托管的一半）。 */
    public static final BonusReward BOUNTY_COUNTER_KILL_BONUS = new BonusReward(80L, 3000L, 150L, 20L);

    /**
     * 灵脉旗势变化与易主判定。前五项（…Before、attackerOwnsOther、attackerGuildGone）是算它时用的那份事务外快照，
     * 结算事务在行锁内逐项比对，不符就整笔重算。
     */
    public record BannerDelta(int hpBefore, long ownerBefore, long shieldUntilBefore, boolean attackerOwnsOther,
                              boolean attackerGuildGone, int hpAfter, long ownerAfter, long shieldUntilAfter,
                              boolean brokeBanner, boolean capturedByWinner, BonusReward breakBonus) {
        /** 锁住的灵脉行是否仍是算出本结果的那份快照。 */
        public boolean basisHolds(GuildWarStore.LeylineRow current, boolean currentAttackerOwnsOther) {
            return current != null && current.ownerGuildId() == ownerBefore && current.bannerHp() == hpBefore
                    && current.shieldUntilMs() == shieldUntilBefore && currentAttackerOwnsOther == attackerOwnsOther;
        }
    }

    /** 判定一张追杀令去向要用的本局事实，全部取自结算消息与开战时服务端冻结的上下文。胜负两项 = 本方赢且本人没逃跑。 */
    public record BountyFacts(GuildWarBattleKind kind, int zoneId, long hunterGuildId, long hunterId, long targetId,
                              boolean hunterWon, boolean targetWon, int counterKillTear, long nowMs) {
    }

    /**
     * 一张追杀令在本局之后的去向。touch=false 表示不动追杀令。
     *
     * @param rewardRecipientId      从追杀令拿奖励的人：追杀成功 = 猎手，反杀（含撕单那一次）= 目标
     * @param rewardSilver           他从托管里分到的银两：追杀成功 = 全部，撕单 = 一半，只反杀 = 0
     * @param issuerRefundSilver     撕单时银两档退给发布者本人的另一半
     * @param issuerRefundGuildFunds 撕单时公费档退给发单帮的另一半（与上一项至多一个非 0）
     */
    public record BountyResolution(boolean touch, int status, int counterKills, long lastCounterAttackerId,
                                   long hunterPlayerId, long resolvedAtMs, int outcomeTag, long rewardRecipientId,
                                   long rewardSilver, BonusReward bonus, long issuerRefundSilver,
                                   long issuerRefundGuildFunds) {
        public static final BountyResolution NONE =
                new BountyResolution(false, 0, 0, 0L, 0L, 0L, 0, 0L, 0L, BonusReward.ZERO, 0L, 0L);

        /** 付给领赏人的全部银两：托管份额加反杀赏金，合成一条领赏指令、占一次当日领赏次数。 */
        public long payoutSilver() {
            return rewardSilver + bonus.silver();
        }
    }

    private GuildWarRules() {
    }

    public static Optional<LeylineMeta> leylineById(int id) {
        return ALL_LEYLINES.stream().filter(meta -> meta.id() == id).findFirst();
    }

    public static Optional<LeylineMeta> leylineByScene(int sceneConfigId) {
        return ALL_LEYLINES.stream().filter(meta -> meta.sceneConfigId() == sceneConfigId).findFirst();
    }

    /** 场景号未知（<=0）或位于主城安全区（天墉城=1）时默认视为安全区，fail-closed 拦截野外帮战强开。 */
    public static boolean isSafeZoneScene(int sceneConfigId) {
        return sceneConfigId <= 0 || sceneConfigId == SAFE_ZONE_SCENE_ID;
    }

    /** 启动期配表硬校验（validateWarTables）：缺规则行、旗势 / 槽位 / 税率越界、战斗模板或守卫模板缺失、里程碑不连续都拒绝启动。 */
    public static void validate(ConfigTables tables) {
        GuildWarRuleTable rule = tables.guildWarRule().find(RULE_ROW_ID).orElseThrow(
                () -> new IllegalStateException("GuildWarRule has no rule row id=" + RULE_ROW_ID));
        require(rule.getLeylineMaxBannerHp() > 0 && rule.getLeylineCaptureInitHp() > 0
                && rule.getLeylineCaptureInitHp() <= rule.getLeylineMaxBannerHp(), "GuildWarRule banner hp range is invalid");
        require(rule.getGarrisonMaxSlots() >= 1 && rule.getGarrisonMaxSlots() <= DEFAULT_GARRISON_MAX_SLOTS,
                "GuildWarRule garrison_max_slots must be within 1..5");
        require(rule.getBountyTaxBps() >= 0 && rule.getBountyTaxBps() < 10_000, "GuildWarRule bounty_tax_bps must be below 10000");
        require(rule.getBountyNormalSilver() >= 0 && rule.getBountyHeavySilver() >= 0, "GuildWarRule bounty silver must not be negative");
        require(rule.getBountyCounterKillTear() > 0, "GuildWarRule bounty_counter_kill_tear must be positive");
        require(rule.getPeaceCooldownSec() > 0 && rule.getDividendPlayerWeeklyCap() > 0 && rule.getBountyTtlSec() > 0,
                "GuildWarRule peace cooldown, dividend weekly cap and bounty ttl must be positive");
        require(rule.getBattleConfigId() > 0 && tables.dungeon().find(rule.getBattleConfigId()).isPresent(),
                "GuildWarRule battle_config_id is not in the Dungeon table");
        // 守卫模板缺怪物组时 battle 拒绝开局（不回落成通用野怪），无主灵脉就打不了，所以启动时先拦住。
        for (LeylineMeta leyline : ALL_LEYLINES) {
            DungeonTable guardian = tables.dungeon().find(leyline.guardianBattleConfigId()).orElse(null);
            require(guardian != null && guardian.getMonsterCount() > 0,
                    "guardian dungeon " + leyline.guardianBattleConfigId() + " of leyline " + leyline.id() + " is missing or has no monster group");
        }
        List<GuildWarMilestoneTable> milestones = tables.guildWarMilestone().all().stream()
                .sorted(Comparator.comparingInt(GuildWarMilestoneTable::getId)).toList();
        require(!milestones.isEmpty() && milestones.size() <= 8, "GuildWarMilestone must have 1..8 rows");
        long previousMerit = 0L;
        for (int i = 0; i < milestones.size(); i++) {
            GuildWarMilestoneTable row = milestones.get(i);
            require(row.getId() == i + 1, "GuildWarMilestone ids must be consecutive from 1");
            require(row.getRequiredGuildMerit() > previousMerit, "GuildWarMilestone thresholds must be strictly increasing id=" + row.getId());
            previousMerit = row.getRequiredGuildMerit();
            requireReward(tables, row.getId(), row.getRewardItem1Id(), row.getRewardItem1Count());
            requireReward(tables, row.getId(), row.getRewardItem2Id(), row.getRewardItem2Count());
        }
    }

    private static void requireReward(ConfigTables tables, int milestoneId, int itemId, int count) {
        require(itemId == 0 || (count > 0 && tables.item().find(itemId).isPresent()),
                "GuildWarMilestone reward item is invalid id=" + milestoneId);
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new IllegalStateException(message);
        }
    }

    public static GoldLeylineWindow goldLeylineForHour(long nowMs) {
        long hour = Long.divideUnsigned(nowMs, 3_600_000L);
        int id = (int) (Long.remainderUnsigned(hour, 3L) + 1L);
        return new GoldLeylineWindow(id, (hour + 1L) * 3_600_000L);
    }

    public static boolean isRivalryActive(int weeklyClashes, boolean mutualBounty) {
        return weeklyClashes >= RIVALRY_CLASH_THRESHOLD || mutualBounty;
    }

    /** 同对手 30 分钟内收益递减：第 1 次 100%、第 2 次 50%、第 3 次 20%、第 4 次起 0%；约战期间前 3 场 100%、第 4 场 20%、之后 0。 */
    public static int diminishPercent(int priorMatchesInWindow, boolean feudActive) {
        if (feudActive) {
            if (priorMatchesInWindow < FEUD_FREE_DIMINISH_FIGHTS) {
                return 100;
            }
            return priorMatchesInWindow == FEUD_FREE_DIMINISH_FIGHTS ? 20 : 0;
        }
        return switch (priorMatchesInWindow) {
            case 0 -> 100;
            case 1 -> 50;
            case 2 -> 20;
            default -> 0;
        };
    }

    /** 30 分钟内打同一座守旗阵（同一帮的同一座灵脉；无主灵脉的守卫也算一座）前 6 场全额，之后按同对手递减走。 */
    public static int siegeDiminishPercent(int recentSieges) {
        return recentSieges < SIEGE_FREE_REPEATS ? 100 : diminishPercent(recentSieges - SIEGE_FREE_REPEATS + 1, false);
    }

    /**
     * 能不能拿这一局的基础奖励：逃跑的什么都不拿；赢的一方照拿；负 / 平要过防挂机门槛。
     * 没有战斗服冻结的本人结算原件时负 / 平一律不给——判不了就不发，不能把挂机送分当成有效对抗。
     */
    public static boolean earnsBaseReward(boolean won, boolean fled, BattleSettlementData settlement) {
        if (fled) {
            return false;
        }
        return won || (settlement != null && settlement.getTotalRounds() >= MIN_ROUNDS_FOR_NON_WIN_REWARD
                && settlement.getManualActionRounds() >= MIN_MANUAL_ROUNDS_FOR_NON_WIN_REWARD
                && settlement.getEffectiveCombatContribution());
    }

    public static long resolveFeudWinner(long issuerGuildId, long targetGuildId,
                                         int issuerWins, int targetWins,
                                         long issuerMerit, long targetMerit) {
        if (issuerWins > targetWins) return issuerGuildId;
        if (targetWins > issuerWins) return targetGuildId;
        if (issuerMerit > targetMerit) return issuerGuildId;
        if (targetMerit > issuerMerit) return targetGuildId;
        return 0L;
    }

    /** 约战可以收官的时刻：到点后再等结算宽限。 */
    public static long feudSettleAtMs(long endsAtMs) {
        return endsAtMs + FEUD_SETTLE_GRACE_SEC * 1000L;
    }

    /** 连胜捷报；count 为 0 = 不播。 */
    public record StreakAlert(int count, long silver) {
        public static final StreakAlert NONE = new StreakAlert(0, 0L);
    }

    /**
     * 这一局的连胜捷报报什么。终结了对方挂着悬赏的 5 连胜以上，报被终结的场数和赏银；否则胜者这一局刚涨到 5 或 8 连胜，报他的新场数、不带赏银。
     * 客户端按有没有赏银念「终结」还是「达成」，两种不能混着填。
     *
     * @param grownStreak  胜者这一局涨到的场数；没涨（半小时内又赢同一个人、打守旗阵）为 0
     * @param bountySilver 终结连胜的赏银；没人领得到为 0
     */
    public static StreakAlert streakAlert(int grownStreak, int endedStreak, long bountySilver) {
        if (endedStreak >= STREAK_BROADCAST_MIN && bountySilver > 0L) {
            return new StreakAlert(endedStreak, bountySilver);
        }
        return grownStreak == 5 || grownStreak == 8 ? new StreakAlert(grownStreak, 0L) : StreakAlert.NONE;
    }

    /** 终结连胜悬赏：被终结者连胜 >= 3 且连胜期内击败过 >= 2 名不同对手才发，按 3 / 5 / 8+ 三档。 */
    public static BonusReward streakBountyJackpot(int endedStreak, int distinctOpponents) {
        if (endedStreak < 3 || distinctOpponents < 2) {
            return BonusReward.ZERO;
        }
        if (endedStreak >= 8) {
            return new BonusReward(350L, 10_000L, 200L, 20L);
        }
        if (endedStreak >= 5) {
            return new BonusReward(200L, 6_000L, 200L, 20L);
        }
        return new BonusReward(100L, 3_000L, 200L, 20L);
    }

    public static Optional<BountyTierSpec> resolveBountyTier(GuildWarRuleTable rule, GuildWarBountyTier tier) {
        long normalSilver = rule != null && rule.getBountyNormalSilver() > 0 ? rule.getBountyNormalSilver() : DEFAULT_BOUNTY_NORMAL_SILVER;
        long heavySilver = rule != null && rule.getBountyHeavySilver() > 0 ? rule.getBountyHeavySilver() : DEFAULT_BOUNTY_HEAVY_SILVER;
        int taxBps = rule != null && rule.getBountyTaxBps() > 0 ? rule.getBountyTaxBps() : DEFAULT_BOUNTY_TAX_BPS;
        long pubFunds = rule != null && rule.getBountyPublicFunds() > 0 ? rule.getBountyPublicFunds() : DEFAULT_BOUNTY_PUBLIC_FUNDS;
        return switch (tier) {
            case GUILD_WAR_BOUNTY_TIER_NORMAL_SILVER -> {
                long tax = (normalSilver * taxBps) / 10_000L;
                yield Optional.of(new BountyTierSpec(normalSilver, tax, normalSilver - tax, 0L, false));
            }
            case GUILD_WAR_BOUNTY_TIER_HEAVY_SILVER -> {
                long tax = (heavySilver * taxBps) / 10_000L;
                yield Optional.of(new BountyTierSpec(heavySilver, tax, heavySilver - tax, 0L, false));
            }
            case GUILD_WAR_BOUNTY_TIER_GUILD_PUBLIC ->
                    Optional.of(new BountyTierSpec(0L, 0L, DEFAULT_BOUNTY_PUBLIC_SILVER_POOL, pubFunds, true));
            default -> Optional.empty();
        };
    }

    /** 这张追杀令此刻能否由 hunterGuildId 的成员在 zoneId 接单结单：同区、ACTIVE 且未过期、挂在全区江湖榜或就是本帮发的单。 */
    public static boolean bountyHuntable(GuildWarStore.BountyRow b, int zoneId, long hunterGuildId, long nowMs) {
        return b != null && b.zoneId() == zoneId
                && b.status() == GuildWarBountyStatus.GUILD_WAR_BOUNTY_STATUS_ACTIVE_VALUE
                && b.expiresAtMs() > nowMs
                && (b.publicBoard() != 0 || b.issuerGuildId() == hunterGuildId);
    }

    /** 灵脉分红的几个数：守满多久产出一份、一帮和一人每周的份数上限、领取要的本周个人战功。 */
    public record DividendRule(long intervalMs, int guildWeeklyCap, int playerWeeklyCap, long minPersonalMerit) {

        /** 配表没填的用默认值。 */
        public static DividendRule of(GuildWarRuleTable rule) {
            return new DividendRule(
                    (rule.getDividendIntervalSec() > 0 ? rule.getDividendIntervalSec() : DEFAULT_DIVIDEND_INTERVAL_SEC) * 1000L,
                    rule.getDividendGuildWeeklyCap() > 0 ? rule.getDividendGuildWeeklyCap() : DEFAULT_DIVIDEND_GUILD_WEEKLY_CAP,
                    rule.getDividendPlayerWeeklyCap() > 0 ? rule.getDividendPlayerWeeklyCap() : DEFAULT_DIVIDEND_PLAYER_WEEKLY_CAP,
                    rule.getDividendMinPersonalMerit() > 0 ? rule.getDividendMinPersonalMerit() : DEFAULT_DIVIDEND_MIN_MERIT);
        }

        /** 从 lastDividendAtMs（上一份分红算到的时刻）到 nowMs 又守满了几个周期。 */
        public long fullIntervals(long lastDividendAtMs, long nowMs) {
            return nowMs <= lastDividendAtMs ? 0L : (nowMs - lastDividendAtMs) / intervalMs;
        }

        /** 某人此刻能领几份：本帮本周已产出的份数以个人上限封顶，减去他本周领过的；本周个人战功没到门槛为 0。总览显示与领取事务共用。 */
        public int claimable(int producedThisWeek, int claimedThisWeek, long weeklyMerit) {
            return weeklyMerit < minPersonalMerit ? 0 : Math.max(0, Math.min(producedThisWeek, playerWeeklyCap) - claimedThisWeek);
        }
    }

    public static int counterKillTearOf(GuildWarRuleTable rule) {
        return rule != null && rule.getBountyCounterKillTear() > 0 ? rule.getBountyCounterKillTear() : DEFAULT_BOUNTY_COUNTER_KILL_TEAR;
    }

    /**
     * 按追杀令行与本局事实给出去向。结算事务先按普通读调一次定计划、在锁序末尾锁住追杀令行再调一次，两次结果不同就整笔重算。
     * <ul>
     *   <li>猎手胜：销单，托管全给猎手，另发追杀成功奖励；</li>
     *   <li>目标胜且这名追兵与上一名反杀的不是同一人：反杀数 +1，目标拿反杀奖励；到撕单数则撕单——托管的一半（向下取整）也给目标，
     *       其余退发布者：银两档退另一半银两，公费档退发单帮实付资金的一半（赏金池是系统配给的，不是谁出的）。</li>
     * </ul>
     */
    public static BountyResolution resolveBounty(GuildWarStore.BountyRow b, BountyFacts f) {
        if (f == null || f.kind() != GuildWarBattleKind.GUILD_WAR_BATTLE_KIND_BOUNTY_HUNT || f.hunterId() == 0L
                || !bountyHuntable(b, f.zoneId(), f.hunterGuildId(), f.nowMs()) || b.targetPlayerId() != f.targetId()) {
            return BountyResolution.NONE;
        }
        if (f.hunterWon()) {
            return new BountyResolution(true, GuildWarBountyStatus.GUILD_WAR_BOUNTY_STATUS_COMPLETED_VALUE, b.counterKills(),
                    b.lastCounterAttackerId(), f.hunterId(), f.nowMs(), TAG_HUNTED, f.hunterId(), b.escrowSilver(),
                    BOUNTY_HUNT_BONUS, 0L, 0L);
        }
        if (!f.targetWon() || f.hunterId() == b.lastCounterAttackerId()) {
            return BountyResolution.NONE;
        }
        int kills = b.counterKills() + 1;
        if (kills < f.counterKillTear()) {
            return new BountyResolution(true, b.status(), kills, f.hunterId(), b.winnerPlayerId(), b.resolvedAtMs(),
                    TAG_COUNTER_KILL, b.targetPlayerId(), 0L, BOUNTY_COUNTER_KILL_BONUS, 0L, 0L);
        }
        long half = b.escrowSilver() / 2;
        boolean guildPublic = b.tier() == GuildWarBountyTier.GUILD_WAR_BOUNTY_TIER_GUILD_PUBLIC_VALUE;
        return new BountyResolution(true, GuildWarBountyStatus.GUILD_WAR_BOUNTY_STATUS_TORN_BY_TARGET_VALUE, kills, f.hunterId(),
                b.winnerPlayerId(), f.nowMs(), TAG_TORN, b.targetPlayerId(), half, BOUNTY_COUNTER_KILL_BONUS,
                guildPublic ? 0L : b.escrowSilver() - half,
                guildPublic ? b.escrowGuildFunds() - b.escrowGuildFunds() / 2 : 0L);
    }

    /** 到期原路退给发布者本人的银两：只有银两档退（扣税后的托管银两）。 */
    public static long bountyExpiryRefundSilver(GuildWarStore.BountyRow b) {
        return b.tier() == GuildWarBountyTier.GUILD_WAR_BOUNTY_TIER_GUILD_PUBLIC_VALUE ? 0L : b.escrowSilver();
    }

    /** 到期原路退给发单帮的帮会资金：只有公费档退发单时预扣的资金。 */
    public static long bountyExpiryRefundFunds(GuildWarStore.BountyRow b) {
        return b.tier() == GuildWarBountyTier.GUILD_WAR_BOUNTY_TIER_GUILD_PUBLIC_VALUE ? b.escrowGuildFunds() : 0L;
    }

    /**
     * 一方单人基础奖励（不含连胜终结、破旗首功、追杀赏金）。基础档（帮贡 / 银两 / 帮会资金 / 战功）：
     * 真人帮战胜 80 / 3,000 / 400 / 30，负或平 35 / 1,200 / 150 / 12；踢守旗阵 / 灵脉守卫胜 40 / 1,500 / 150 / 12，负全 0（免得挂机送分）。
     */
    public static SideReward computeSideReward(GuildWarBattleKind kind, boolean won, int diminishPct,
                                               boolean goldLeyline, boolean rivalGuild, boolean feudActive,
                                               GuildWarRuleTable rule) {
        SideReward base;
        if (kind == GuildWarBattleKind.GUILD_WAR_BATTLE_KIND_GARRISON_SIEGE) {
            if (!won) {
                return SideReward.ZERO;
            }
            base = new SideReward(40L, 1500L, 150L, 12L);
        } else {
            base = won ? new SideReward(80L, 3000L, 400L, 30L) : new SideReward(35L, 1200L, 150L, 12L);
        }
        int goldBps = goldLeyline ? goldBps(rule) : 10_000;
        int bonusBps = 0;
        if (rivalGuild || feudActive) {
            bonusBps = rule != null && rule.getRivalryBonusBps() > 0 ? rule.getRivalryBonusBps() : DEFAULT_RIVALRY_BONUS_BPS;
            if (feudActive) {
                bonusBps = Math.max(bonusBps, DEFAULT_FEUD_BONUS_BPS);
            }
        }
        return new SideReward(
                scaleReward(base.contribution(), diminishPct, goldBps, bonusBps),
                scaleReward(base.silver(), diminishPct, goldBps, bonusBps),
                scaleReward(base.guildFunds(), diminishPct, goldBps, bonusBps),
                scaleReward(base.merit(), diminishPct, goldBps, bonusBps));
    }

    /** 整数倍率：先递减，再乘金脉，再乘宿敌 / 约战加成，每一步向下取整（次序影响取整，须与 Go 一致）。 */
    static long scaleReward(long base, int diminishPct, int goldBps, int bonusBps) {
        long value = base * diminishPct / 100L;
        if (goldBps > 10_000) {
            value = value * goldBps / 10_000L;
        }
        return value * (10_000L + bonusBps) / 10_000L;
    }

    private static int goldBps(GuildWarRuleTable rule) {
        return rule != null && rule.getGoldLeylineMultiplierBps() > 0 ? rule.getGoldLeylineMultiplierBps() : DEFAULT_GOLD_LEYLINE_BONUS_BPS;
    }

    /**
     * 旗势变化与易主：护盾期内不扣不回；攻方没赢时只有真人对战给守方帮回旗；攻方赢扣旗势（真人局 / 攻旗局两档，金脉再乘倍率，不吃同对手递减）。
     * 打空后：攻方帮已占着别的灵脉、或已解散 → 灵脉回归无主、没有护盾；否则归攻方帮并上护盾。
     *
     * @param leyline           事务外读到的目标灵脉行
     * @param attackerOwnsOther 攻方帮是否已占着本区别的灵脉（每帮限占 1 座）
     * @param attackerGuildGone 攻方帮已解散：占不了灵脉，否则旗会永远插在一个查不到的帮会名下
     */
    public static BannerDelta applyBannerImpact(GuildWarRuleTable rule, long nowMs, GuildWarStore.LeylineRow leyline,
                                                long attackerGuildId, boolean attackerOwnsOther, boolean attackerGuildGone,
                                                boolean attackerWon, boolean livePvp, boolean goldLeyline) {
        int hp = leyline.bannerHp();
        long owner = leyline.ownerGuildId();
        long shieldUntil = leyline.shieldUntilMs();
        if (nowMs < shieldUntil) {
            return banner(leyline, attackerOwnsOther, attackerGuildGone, hp, owner, shieldUntil, false, false, BonusReward.ZERO);
        }
        if (!attackerWon) {
            int healed = hp;
            if (livePvp && owner != 0L) {
                int maxHp = rule != null && rule.getLeylineMaxBannerHp() > 0 ? rule.getLeylineMaxBannerHp() : DEFAULT_LEYLINE_MAX_HP;
                int heal = rule != null && rule.getPvpDefendBannerHeal() > 0 ? rule.getPvpDefendBannerHeal() : DEFAULT_LEYLINE_DEFENSE_HEAL;
                healed = Math.min(maxHp, hp + heal);
            }
            return banner(leyline, attackerOwnsOther, attackerGuildGone, healed, owner, shieldUntil, false, false, BonusReward.ZERO);
        }
        long damage;
        if (livePvp) {
            damage = rule != null && rule.getPvpWinBannerDamage() > 0 ? rule.getPvpWinBannerDamage() : DEFAULT_LEYLINE_PVP_DAMAGE;
        } else {
            damage = rule != null && rule.getSiegeWinBannerDamage() > 0 ? rule.getSiegeWinBannerDamage() : DEFAULT_LEYLINE_SIEGE_DAMAGE;
        }
        if (goldLeyline && goldBps(rule) > 10_000) {
            damage = damage * goldBps(rule) / 10_000L;
        }
        if (damage < hp) {
            return banner(leyline, attackerOwnsOther, attackerGuildGone, (int) (hp - damage), owner, shieldUntil, false, false,
                    BonusReward.ZERO);
        }
        // 破旗首功只给打空敌帮战旗的一击：无主灵脉的守卫旗不算，否则已占别座的帮能对着同一座无主灵脉反复打空刷首功。
        BonusReward bonus = owner != 0L ? BANNER_BREAK_BONUS : BonusReward.ZERO;
        int initHp = rule != null && rule.getLeylineCaptureInitHp() > 0 ? rule.getLeylineCaptureInitHp() : DEFAULT_LEYLINE_CAPTURE_INIT_HP;
        if (attackerOwnsOther || attackerGuildGone) {
            return banner(leyline, attackerOwnsOther, attackerGuildGone, initHp, 0L, 0L, true, false, bonus);
        }
        int shieldSec = rule != null && rule.getLeylineShieldSec() > 0 ? rule.getLeylineShieldSec() : DEFAULT_LEYLINE_SHIELD_SEC;
        return banner(leyline, attackerOwnsOther, attackerGuildGone, initHp, attackerGuildId, nowMs + shieldSec * 1000L, true, true, bonus);
    }

    private static BannerDelta banner(GuildWarStore.LeylineRow before, boolean attackerOwnsOther, boolean attackerGuildGone,
                                      int hpAfter, long ownerAfter, long shieldUntilAfter, boolean broke, boolean captured,
                                      BonusReward breakBonus) {
        return new BannerDelta(before.bannerHp(), before.ownerGuildId(), before.shieldUntilMs(), attackerOwnsOther, attackerGuildGone,
                hpAfter, ownerAfter, shieldUntilAfter, broke, captured, breakBonus);
    }

    /** 攻方帮是否已占着本区别的灵脉。结算的事务外快照与事务内行锁共用这一处。 */
    public static boolean attackerOwnsOther(List<GuildWarStore.LeylineRow> zoneLeylines, int leylineId, long attackerGuildId) {
        return attackerGuildId != 0L && zoneLeylines.stream()
                .anyMatch(row -> row.leylineId() != leylineId && row.ownerGuildId() == attackerGuildId);
    }
}
