package com.game.guild.war;

import com.game.api.proto.AssetBundle;
import com.game.api.proto.AssetStream;
import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.common.player.PlayerRouteAuthority;
import com.game.common.player.PlayerSessionAuthority;
import com.game.common.workshard.WorkShard;
import com.game.common.zone.MergedZoneResolver;
import com.game.guild.asset.AssetOp;
import com.game.guild.rules.GuildLimits;
import com.game.guild.rules.GuildRoles;
import com.game.guild.store.AssetOpColumns;
import com.game.guild.store.GuildJdbc;
import com.game.guild.store.GuildSqlErrors;
import com.game.guild.store.JdbcGuildStore;
import com.game.guild.store.pb.GuildAssetOpKind;
import com.game.guild.store.pb.GuildAssetOpRow;
import com.game.guild.store.pb.GuildAssetOpStatus;
import com.game.guild.store.pb.GuildDailyCounterKind;
import com.game.guild.war.GuildWarRules.BannerDelta;
import com.game.guild.war.GuildWarRules.BountyFacts;
import com.game.guild.war.GuildWarRules.BountyResolution;
import com.game.guild.war.GuildWarRules.BountyTierSpec;
import com.game.guild.war.GuildWarRules.DividendRule;
import com.game.guild.war.GuildWarRules.LeylineMeta;
import com.game.proto.TransactionType;
import com.game.proto.eBattleOutcome;
import com.game.proto.guild.GuildWarBattleKind;
import com.game.proto.guild.GuildWarBountyStatus;
import com.game.proto.guild.GuildWarBountyTier;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongConsumer;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 帮会全天帮战 V2 的 JDBC 仓储（对照 Go {@code go/guild/internal/data/war_repo.go}）。
 *
 * <p>写事务一律 READ COMMITTED，锁序：护栏副本(player) → guild → guild_member → guild_player_op_seq → guild_asset_op →
 * guild_daily_counter → 灵脉 → 守旗阵 → 周进度 → 个人态 → 追杀令 → 对局 → 宿敌 → 约战 → 待入账。锁序靠后却要在靠前步骤里用的数据，
 * 一律「先普通读定计划、到它的锁序位置锁住复核」，不符抛 {@link SettleStaleException} 整笔回滚，由调用方重读重算。
 */
public class GuildWarStore {

    private static final Logger log = LoggerFactory.getLogger(GuildWarStore.class);

    // ================================================================ 行

    /** lastDividendAtMs = 分红时钟：主人的分红已经结到哪一刻。 */
    public record LeylineRow(int zoneId, int leylineId, long ownerGuildId, int bannerHp, long shieldUntilMs,
                             long capturedAtMs, long lastDividendAtMs, long lastSiegeAlertMs, long updatedMs) {
    }

    /** snapshotPayload 只有 {@link #listGarrison} 带；{@link #listGarrisonSlots} 给空数组。 */
    public record GarrisonRow(long guildId, int slotIndex, long playerId, String playerName, int level,
                              String appearanceId, String petName, int petTableId, byte[] snapshotPayload,
                              long updatedMs) {
    }

    /** week_key = 0 的那一行是建帮首胜史记（只有 firstWin 三列有意义），一直留着。 */
    public record WeeklyProgressRow(long guildId, int weekKey, long guildMerit, int dividendPoolCount,
                                    long mvp1PlayerId, long mvp1Merit, long mvp2PlayerId, long mvp2Merit,
                                    long firstWinPlayer1Id, long firstWinPlayer2Id, long firstWinAtMs, long updatedMs) {
    }

    public record PlayerStateRow(long playerId, int zoneId, int peaceMode, long peaceReadyAtMs, int openChallenge,
                                 long protectUntilMs, int streakCount, int streakDistinctCount,
                                 long lastStreakOpponentId, int weekKey, long weeklyMerit, int milestoneClaimedMask,
                                 int dividendClaimedCount, long bountyImmunityUntilMs,
                                 long nextGarrisonRefreshMs, long nextTrackAtMs, long updatedMs) {
    }

    /** winnerPlayerId = 销单的猎手。 */
    public record BountyRow(long bountyId, int zoneId, long issuerPlayerId, long issuerGuildId, long targetPlayerId,
                            long targetGuildId, int tier, long escrowSilver, long taxSilver, int publicBoard,
                            int status, int counterKills, long lastCounterAttackerId, long escrowOpId,
                            long createdAtMs, long expiresAtMs, long resolvedAtMs, long winnerPlayerId,
                            long escrowGuildFunds) {
    }

    /**
     * 一局帮战的落定记录。attacker… / defender… 的帮贡 / 银两 / 战功是单人基础档，funds 是这一方帮会合计入账；
     * jackpot… 是胜方首人这一局拿到的全部额外奖励。
     */
    public record BattleRow(long battleId, int zoneId, int warBattleKind, int leylineId, long bountyId,
                            long attackerGuildId, long defenderGuildId, int outcome, int totalRounds,
                            int bannerHpBefore, int bannerHpAfter, int bannerShielded, int bountyOutcomeTag,
                            long jackpotContribution, long jackpotSilver, long jackpotMerit, int diminishPercent,
                            long attackerContribution, long attackerSilver, long attackerFunds, long attackerMerit,
                            long defenderContribution, long defenderSilver, long defenderFunds, long defenderMerit,
                            byte[] summaryPayload, long finishedAtMs) {

        /** 追杀令去向定下之后补进记录：横幅标记换成追杀令的，额外奖励与领赏人那一方的帮会资金累加。 */
        BattleRow withBounty(BountyResolution plan, boolean toAttacker) {
            long funds = plan.bonus().guildFunds();
            return new BattleRow(battleId, zoneId, warBattleKind, leylineId, bountyId, attackerGuildId, defenderGuildId,
                    outcome, totalRounds, bannerHpBefore, bannerHpAfter, bannerShielded, plan.outcomeTag(),
                    jackpotContribution + plan.bonus().contribution(), jackpotSilver + plan.payoutSilver(),
                    jackpotMerit + plan.bonus().merit(), diminishPercent,
                    attackerContribution, attackerSilver, attackerFunds + (toAttacker ? funds : 0L), attackerMerit,
                    defenderContribution, defenderSilver, defenderFunds + (toAttacker ? 0L : funds), defenderMerit,
                    summaryPayload, finishedAtMs);
        }
    }

    public record FeudRow(long feudId, int zoneId, long issuerGuildId, String issuerGuildName,
                          long targetGuildId, String targetGuildName, int status,
                          int issuerWins, int targetWins, long issuerMerit, long targetMerit,
                          long createdAtMs, long acceptDeadlineMs, long startedAtMs, long endsAtMs,
                          long winnerGuildId, long updatedMs) {
    }

    /** 玩家所在的帮；没有帮是 {@link #NONE}。zoneId 是帮会行上的原始区，比较之前先折成最终区。 */
    public record PlayerGuild(long guildId, int zoneId, String name) {
        public static final PlayerGuild NONE = new PlayerGuild(0L, 0, "");
    }

    /** 个人态里决定「此刻能不能打他」的几项，连同连胜；没开过免战、没打过帮战的人没有行，按 {@link #DEFAULT}。 */
    public record PlayerStance(boolean peaceMode, boolean openChallenge, long protectUntilMs, int streakCount,
                               int streakDistinctCount, long lastStreakOpponentId, long updatedMs) {
        public static final PlayerStance DEFAULT = new PlayerStance(false, false, 0L, 0, 0, 0L, 0L);
    }

    /** justFinished 只在这一次调用真的把约战收了官时才有（调用方据此播报一次）。 */
    public record FeudLookup(Optional<FeudRow> activeOrPending, Optional<FeudRow> justFinished) {
    }

    // ================================================================ 结算入参与结果

    /** 插资产指令时一并占住的投递租约：提交后由调用方当场投递，投不出去到点由重投循环接手。 */
    public record Lease(long untilMs, long token) {
    }

    /** 单名真人参战者的入账计划。opId 为 0 或 bundle 为空 = 本局不给他发银两。excludedFromStreak：AI 局赢了不叠连胜、输了不断。 */
    public record PlayerCredit(long playerId, long guildId, int teamIndex, boolean won, boolean draw,
                               long contribution, long merit, long opId, AssetBundle bundle, long opponentId,
                               boolean repeatOpponent, boolean excludedFromStreak) {
    }

    /**
     * 事务外算奖励时读到的一名参战者个人态里结算会改的几列。终结连胜的悬赏按输方首人的连胜算，同对手、同守旗阵递减按之后读到的近期对局逐人数，
     * 都假定读的时候没有另一局涉及同一人的结算正在提交。结算锁住他的行之后逐项比对：每一局结算都会改 updated_ms，不符就说明期间有别的写入
     * 先提交了，整笔重算。否则同一段连胜会被并发的两局各终结一次，或互刷的两局谁也看不见对方、都按 100% 发。
     */
    public record PlayerStateBasis(long playerId, long updatedMs, int streakCount, int streakDistinctCount, long lastStreakOpponentId) {
        public static PlayerStateBasis of(long playerId, PlayerStance st) {
            return new PlayerStateBasis(playerId, st.updatedMs(), st.streakCount(), st.streakDistinctCount(), st.lastStreakOpponentId());
        }

        boolean holds(PlayerStateRow locked) {
            return updatedMs == locked.updatedMs() && streakCount == locked.streakCount()
                    && streakDistinctCount == locked.streakDistinctCount() && lastStreakOpponentId == locked.lastStreakOpponentId();
        }
    }

    /** 一方帮这一局入账的帮会资金与帮会周战功（不含追杀令奖励，那部分由事务内定下的去向另加）。 */
    public record SideTotals(long guildFunds, long merit) {
    }

    /** 挂钩的追杀令：两枚指令号在事务前发好，用不上就丢弃。silverBundle 只许装银两一种货币（scene 按此校验退款）。 */
    public record BountyTransfer(BountyFacts facts, long rewardOpId, long refundOpId, LongFunction<AssetBundle> silverBundle) {
    }

    public record SettleRules(int protectSec, int peaceCooldownSec, int bountyProtectSec, int dailyPayoutLimit) {
    }

    /**
     * @param nowMs  本局结束时刻（保护、免挂、到期都按它判，不用处理到这条消息的墙钟）
     * @param banner 事务外按快照算好的灵脉变化；null = 本局不动灵脉
     * @param feudId 非 0：按两帮进行中的约战结算，事务里锁行复核并计分
     * @param bounty null = 没有挂钩追杀令
     */
    public record SettleInput(BattleRow battle, int weekKey, int dayKey, long nowMs, SettleRules rules,
                              SideTotals attacker, SideTotals defender, BannerDelta banner,
                              List<PlayerStateBasis> stateBases, long feudId, List<PlayerCredit> credits,
                              BountyTransfer bounty, Lease lease) {
    }

    /** 追杀令本局整笔不转移的原因。 */
    public enum BountyHeld {
        NONE, DAILY_LIMIT, RECIPIENT_REMOVED
    }

    /**
     * @param settled          false = 这一局早已落定（幂等命中），其余字段没有意义
     * @param bounty           提交成功的追杀令去向；没动时是 {@link BountyResolution#NONE}
     * @param issuerGuildGone  公费档撕单要退给发单帮的那一半，因为帮会已解散而没退
     * @param grownStreaks     这一局让谁的连胜又涨了一场 → 涨到几场；半小时内又赢同一个对手、打守旗阵都不涨，不在里面
     */
    public record SettleResult(boolean settled, BattleRow battle, List<AssetOp> createdOps, int owedCredits,
                               BountyResolution bounty, long bountyIssuerGuildId, BountyHeld held, long heldPlayerId,
                               boolean issuerGuildGone, List<Long> frozenPlayers, List<Long> removedPlayers,
                               Map<Long, Integer> grownStreaks) {
        static SettleResult alreadyDone(BattleRow battle) {
            return new SettleResult(false, battle, List.of(), 0, BountyResolution.NONE, 0L, BountyHeld.NONE, 0L, false,
                    List.of(), List.of(), Map.of());
        }
    }

    /** issuerGuildGone / refundAbandoned = 发单帮已解散 / 发布者已注销，那一半托管没有退（调用方记日志）。 */
    public record ExpireBountyResult(boolean expired, AssetOp refundOp, boolean issuerGuildGone, boolean refundAbandoned) {
        static final ExpireBountyResult SKIPPED = new ExpireBountyResult(false, null, false, false);
    }

    public record MilestoneClaimResult(int mask, AssetOp assetOp) {
    }

    public record DividendClaimResult(int shares, AssetOp assetOp, int producedThisWeek, int claimedThisWeek) {
    }

    public record PostBountyResult(BountyRow bounty, AssetOp escrowOp) {
    }

    /** needOfficer：发布人不是受害者本人，只有长老以上能替帮里发；公费档一律要长老以上，不看这一项。 */
    public record BountyDraft(long bountyId, int zoneId, long issuerPlayerId, long issuerGuildId, long targetPlayerId,
                              long targetGuildId, GuildWarBountyTier tier, BountyTierSpec spec, boolean publicBoard,
                              boolean needOfficer) {
    }

    public record GarrisonRegistration(List<GarrisonRow> slots, long nextRefreshMs) {
    }

    /** 业务拒绝；code 由服务层翻成 tip。 */
    public static final class WarRuleException extends RuntimeException {
        public final String code;

        public WarRuleException(String code) {
            super(code);
            this.code = code;
        }
    }

    /** 结算 / 收尾依据的快照已过时：整笔已回滚，调用方重读重算。 */
    public static final class SettleStaleException extends RuntimeException {
        public SettleStaleException(String what) {
            super(what, null, false, false);
        }
    }

    // ================================================================ 角色护栏

    /** 角色入账护栏状态：NORMAL=可入账，FROZEN=过户/冻结中记待入账，DELETED=已注销不写任何记录。 */
    public enum CreditFenceState {
        NORMAL, FROZEN, DELETED
    }

    /** 事务内按 player_id 锁并判别角色状态（写事务的第一把锁）。 */
    @FunctionalInterface
    public interface RoleFence {
        CreditFenceState classifyInTx(Connection c, long playerId) throws SQLException;

        /** 两名角色是不是同一个账号的。前置：两行都已由 {@link #classifyInTx} 锁住。 */
        default boolean sameAccountInTx(Connection c, long playerId, long otherPlayerId) throws SQLException {
            return false;
        }

        RoleFence OPEN = (c, playerId) -> CreditFenceState.NORMAL;

        RoleFence PLAYER_TABLE = new RoleFence() {
            @Override
            public CreditFenceState classifyInTx(Connection c, long playerId) throws SQLException {
                if (playerId == 0L) {
                    return CreditFenceState.NORMAL;
                }
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT trade_listing_id FROM player WHERE player_id = ? FOR UPDATE")) {
                    ps.setLong(1, playerId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            return CreditFenceState.DELETED;
                        }
                        return rs.getLong(1) != 0L ? CreditFenceState.FROZEN : CreditFenceState.NORMAL;
                    }
                }
            }

            @Override
            public boolean sameAccountInTx(Connection c, long playerId, long otherPlayerId) throws SQLException {
                try (PreparedStatement ps = c.prepareStatement("SELECT account FROM player WHERE player_id IN (?, ?)")) {
                    ps.setLong(1, playerId);
                    ps.setLong(2, otherPlayerId);
                    try (ResultSet rs = ps.executeQuery()) {
                        String first = rs.next() ? rs.getString(1) : null;
                        return first != null && !first.isEmpty() && rs.next() && first.equals(rs.getString(1));
                    }
                }
            }
        };
    }

    // ================================================================ 常量与列

    /** 终态追杀令保留期：30 天后分批清理。 */
    public static final long TERMINAL_BOUNTY_RETENTION_MS = 30L * 24 * 3600 * 1000L;
    /** 银两档托管扣款的截止：过了还没扣成就中止，追杀令作废。 */
    private static final long ESCROW_DEADLINE_MS = 60_000L;
    /** 一次写事务的预算；结算一局要锁两帮与双方全部真人，取帮会写事务里最宽的那一档。 */
    private static final long TX_BUDGET_MS = GuildLimits.TX_BUDGET_DISBAND_MS;
    private static final long READ_BUDGET_MS = 2_000L;
    private static final int QUERY_TIMEOUT_SEC = 3;
    /** 按主键批量读一条语句带多少个号；再多就分几条。 */
    private static final int KEYS_PER_QUERY = 100;
    /** 近期对局查询每个方向的上限（30 分钟窗口内远打不到这个数）。 */
    private static final int RECENT_WINDOW_LIMIT = 200;
    /** 同一座灵脉两次围攻警报至少隔这么久。 */
    private static final long SIEGE_ALERT_INTERVAL_MS = 60_000L;
    private static final int DAILY_COUNTER_REF = 1;
    private static final int GUILD_CREDIT = AssetStream.ASSET_STREAM_GUILD_CREDIT_VALUE;

    private static final int FEUD_PENDING = 1;
    private static final int FEUD_ACTIVE = 2;
    private static final int FEUD_FINISHED = 3;
    private static final int FEUD_DECLINED = 4;
    private static final int FEUD_EXPIRED = 5;

    private static final String LEYLINE_COLS = "zone_id, leyline_id, owner_guild_id, banner_hp, shield_until_ms, captured_at_ms, "
            + "last_dividend_at_ms, last_siege_alert_ms, updated_ms";
    private static final String PROGRESS_COLS = "guild_id, week_key, guild_merit, dividend_pool_count, mvp1_player_id, mvp1_merit, "
            + "mvp2_player_id, mvp2_merit, first_win_player1_id, first_win_player2_id, first_win_at_ms, updated_ms";
    private static final String STATE_COLS = "player_id, zone_id, peace_mode, peace_ready_at_ms, open_challenge, protect_until_ms, "
            + "streak_count, streak_distinct_count, last_streak_opponent_id, week_key, weekly_merit, milestone_claimed_mask, "
            + "dividend_claimed_count, bounty_immunity_until_ms, next_garrison_refresh_ms, next_track_at_ms, updated_ms";
    private static final String GARRISON_SLOT_COLS = "guild_id, slot_index, player_id, player_name, level, appearance_id, pet_name, "
            + "pet_table_id, updated_ms";
    private static final String BOUNTY_COLS = "bounty_id, zone_id, issuer_player_id, issuer_guild_id, target_player_id, target_guild_id, "
            + "tier, escrow_silver, tax_silver, public_board, status, counter_kills, last_counter_attacker_id, escrow_op_id, "
            + "created_at_ms, expires_at_ms, resolved_at_ms, winner_player_id, escrow_guild_funds";
    private static final String BATTLE_COLS = "battle_id, zone_id, war_battle_kind, leyline_id, bounty_id, attacker_guild_id, "
            + "defender_guild_id, outcome, total_rounds, banner_hp_before, banner_hp_after, banner_shielded, bounty_outcome_tag, "
            + "jackpot_contribution, jackpot_silver, jackpot_merit, diminish_percent, attacker_contribution, attacker_silver, "
            + "attacker_funds, attacker_merit, defender_contribution, defender_silver, defender_funds, defender_merit, "
            + "summary_payload, finished_at_ms";
    private static final String FEUD_COLS = "feud_id, zone_id, issuer_guild_id, issuer_guild_name, target_guild_id, target_guild_name, "
            + "status, issuer_wins, target_wins, issuer_merit, target_merit, created_at_ms, accept_deadline_ms, started_at_ms, "
            + "ends_at_ms, winner_guild_id, updated_ms";

    /** 后台扫描用的片号条件：不按片分工，每次列出全部片号，好让查询走 work_shard 打头的索引；实参排在其余实参之前。 */
    private static final WorkShard.SqlFilter EVERY_SHARD = WorkShard.allShardsColumnFilter("work_shard");

    private final DataSource dataSource;
    /** 发起请求的会话；null = 后台与对局结算。 */
    private final SessionContext actor;
    private volatile RoleFence roleFence = RoleFence.OPEN;
    private volatile LongConsumer guildCommitted = guildId -> { };
    private volatile Supplier<MergedZoneResolver> mergedZones = () -> MergedZoneResolver.of(Map.of());

    public GuildWarStore(DataSource dataSource) {
        this(dataSource, null);
    }

    private GuildWarStore(DataSource dataSource, SessionContext actor) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.actor = actor;
    }

    /** 绑定发起请求的会话：之后每个写事务都先锁住他的角色行，核对仍归原账号、原归属修订且没有被冻结，再取别的锁。 */
    public GuildWarStore forActor(SessionContext session) {
        return new GuildWarStore(dataSource, Objects.requireNonNull(session, "session"))
                .withRoleFence(roleFence).onGuildCommitted(guildCommitted).withMergedZones(mergedZones);
    }

    public GuildWarStore withRoleFence(RoleFence fence) {
        this.roleFence = Objects.requireNonNull(fence, "roleFence");
        return this;
    }

    /** 合区映射。行里记的都是写入那一刻的原始区：按区列出、给追杀令判区，都先折成最终区。 */
    public GuildWarStore withMergedZones(Supplier<MergedZoneResolver> zones) {
        this.mergedZones = Objects.requireNonNull(zones, "zones");
        return this;
    }

    /** 提交成功且改过帮会行 / 成员行（资金、帮贡）之后对每个受影响的帮会调一次，用来失效帮会缓存。 */
    public GuildWarStore onGuildCommitted(LongConsumer callback) {
        this.guildCommitted = Objects.requireNonNull(callback, "callback");
        return this;
    }

    // ================================================================ 事务基座

    @FunctionalInterface
    private interface TxBody<T> {
        T run(GuildJdbc tx, Connection c) throws SQLException;
    }

    @FunctionalInterface
    private interface ReadBody<T> {
        T run(GuildJdbc db) throws SQLException;
    }

    private <T> T inTx(TxBody<T> body) throws SQLException {
        return inTx(0L, body);
    }

    /**
     * 1213 / 9007 整体重跑（体内结果只经返回值交出，每次从零开始）；其余错误回滚后上抛。
     *
     * @param targetPlayerId 这个请求还要锁谁的角色行（0 = 没有）：两行要在事务开头按同一个方向取锁，不能进了事务体再去锁第二个人
     */
    private <T> T inTx(long targetPlayerId, TxBody<T> body) throws SQLException {
        for (int attempt = 1; ; attempt++) {
            try {
                return runOnce(targetPlayerId, body);
            } catch (SQLException e) {
                if (attempt >= GuildLimits.MAX_TX_ATTEMPTS || !GuildSqlErrors.isRetryable(e)) {
                    throw e;
                }
                try {
                    Thread.sleep(ThreadLocalRandom.current().nextLong(10L, 51L));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /**
     * 每个写事务的前缀：先核库可写；请求发起的再锁住发起人（与 targetPlayerId）的角色行，核对他的会话仍然有效。过户、删角之后的旧会话和
     * 冻结中的角色在这里整笔拒绝（{@link SecurityException}），与帮会其他写事务同一个判据。
     */
    private void guardWriter(Connection c, long targetPlayerId) throws SQLException {
        if (actor == null) {
            PlayerRouteAuthority.requireMeta(c, QUERY_TIMEOUT_SEC, true);
            return;
        }
        if (targetPlayerId != 0L) {
            PlayerRouteAuthority.lock(c, List.of(actor.getPlayerId(), targetPlayerId), QUERY_TIMEOUT_SEC);
        }
        PlayerSessionAuthority.lock(c, actor.getPlayerId(), actor.getAccount(), actor.getOwnerRevision(), QUERY_TIMEOUT_SEC);
    }

    private <T> T runOnce(long targetPlayerId, TxBody<T> body) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            int isolation = c.getTransactionIsolation();
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            c.setAutoCommit(false);
            boolean committed = false;
            try {
                guardWriter(c, targetPlayerId);
                T out = body.run(new GuildJdbc(c, Deadline.after(TX_BUDGET_MS), QUERY_TIMEOUT_SEC), c);
                c.commit();
                committed = true;
                return out;
            } finally {
                if (!committed) {
                    c.rollback();
                }
                c.setAutoCommit(true);
                c.setTransactionIsolation(isolation);
            }
        }
    }

    private <T> T read(ReadBody<T> body) throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            return body.run(new GuildJdbc(c, Deadline.after(READ_BUDGET_MS), QUERY_TIMEOUT_SEC));
        }
    }

    private void committed(long... guildIds) {
        for (long guildId : guildIds) {
            if (guildId == 0L) {
                continue;
            }
            try {
                guildCommitted.accept(guildId);
            } catch (RuntimeException e) {
                log.warn("[guild-war] guild cache invalidation after commit failed guild={}", Long.toUnsignedString(guildId), e);
            }
        }
    }

    // ================================================================ 灵脉

    /**
     * 本区全部灵脉；缺行的先补建再读一遍。一个区只在头一回用到时建一次，之后都只是一次按主键前缀的读：总览是高频读，
     * 不能每次都去写结算要锁的那几行。
     */
    public List<LeylineRow> ensureZoneLeylines(int zoneId, long nowMs) throws SQLException {
        return read(db -> {
            List<LeylineRow> rows = listLeylines(db, zoneId);
            if (zoneId == 0 || rows.size() == GuildWarRules.ALL_LEYLINES.size()) {
                return rows;
            }
            for (LeylineMeta meta : GuildWarRules.ALL_LEYLINES) {
                if (rows.stream().noneMatch(row -> row.leylineId() == meta.id())) {
                    db.update("INSERT IGNORE INTO guild_war_leyline (zone_id, leyline_id, banner_hp, last_dividend_at_ms, updated_ms) VALUES (?, ?, ?, ?, ?)",
                            zoneId, meta.id(), GuildWarRules.DEFAULT_LEYLINE_CAPTURE_INIT_HP, nowMs, nowMs);
                }
            }
            return listLeylines(db, zoneId);
        });
    }

    private static List<LeylineRow> listLeylines(GuildJdbc db, int zoneId) throws SQLException {
        return db.list("SELECT " + LEYLINE_COLS + " FROM guild_war_leyline WHERE zone_id = ? ORDER BY leyline_id",
                GuildWarStore::readLeyline, zoneId);
    }

    /** 分红时钟不晚于 lastDividendAtMost 的有主灵脉，欠得最久的在前。 */
    public List<LeylineRow> listDueDividendLeylines(long lastDividendAtMost, int limit) throws SQLException {
        return read(db -> db.list("SELECT " + LEYLINE_COLS + " FROM guild_war_leyline WHERE owner_guild_id > 0 AND last_dividend_at_ms <= ? ORDER BY last_dividend_at_ms LIMIT ?",
                GuildWarStore::readLeyline, lastDividendAtMost, limit));
    }

    /**
     * 占下这一分钟的围攻警报：灵脉此刻还归 guildId、离上一次警报满一分钟，才由这次调用去报，返回此刻的旗势；其余为空。
     * 先普通读再条件更新：多数时候这一分钟已经报过，不去和结算抢行锁。
     */
    public OptionalInt claimSiegeAlert(int zoneId, int leylineId, long guildId, long nowMs) throws SQLException {
        String due = " WHERE zone_id = ? AND leyline_id = ? AND owner_guild_id = ? AND last_siege_alert_ms <= ?";
        long lastAlertAtMost = nowMs - SIEGE_ALERT_INTERVAL_MS;
        return read(db -> {
            Integer bannerHp = db.one("SELECT banner_hp FROM guild_war_leyline" + due, rs -> rs.getInt(1), zoneId, leylineId, guildId, lastAlertAtMost);
            boolean claimed = bannerHp != null && db.update("UPDATE guild_war_leyline SET last_siege_alert_ms = ?" + due,
                    nowMs, zoneId, leylineId, guildId, lastAlertAtMost) > 0;
            return claimed ? OptionalInt.of(bannerHp) : OptionalInt.empty();
        });
    }

    /** 按 leyline_id 升序逐行点锁本区全部灵脉（完整主键，不做范围锁）。所有结算者同序取锁，只会排队、不会成环。 */
    private static List<LeylineRow> lockZoneLeylinesTx(GuildJdbc tx, int zoneId) throws SQLException {
        List<LeylineRow> out = new ArrayList<>();
        for (LeylineMeta meta : GuildWarRules.ALL_LEYLINES) {
            LeylineRow row = tx.one("SELECT " + LEYLINE_COLS + " FROM guild_war_leyline WHERE zone_id = ? AND leyline_id = ? FOR UPDATE",
                    GuildWarStore::readLeyline, zoneId, meta.id());
            if (row != null) {
                out.add(row);
            }
        }
        return out;
    }

    /** 帮会行是否还在（直读库，不读缓存：解散提交之后的缓存失效可能落后）。 */
    public boolean guildExists(long guildId) throws SQLException {
        return guildId != 0L && read(db -> db.exists("SELECT 1 FROM guild WHERE guild_id = ?", guildId));
    }

    /** 一批玩家各在哪个帮，没有帮的不在结果里。「一次看很多别人」的地方用它：逐人查归属要把每个帮连成员整个读回来。 */
    public Map<Long, PlayerGuild> guildsOfPlayers(Collection<Long> playerIds) throws SQLException {
        return readByKeys(playerIds, "SELECT m.player_id, g.guild_id, g.zone_id, g.name FROM guild_member m JOIN guild g ON g.guild_id = m.guild_id WHERE m.player_id IN (",
                ")", rs -> Map.entry(rs.getLong(1), new PlayerGuild(rs.getLong(2), rs.getInt(3), rs.getString(4))));
    }

    /** 一批帮会的名字；号可以重复、可以是 0，查不到的不在结果里。 */
    public Map<Long, String> guildNames(Collection<Long> guildIds) throws SQLException {
        return readByKeys(guildIds, "SELECT guild_id, name FROM guild WHERE guild_id IN (", ")",
                rs -> Map.entry(rs.getLong(1), rs.getString(2)));
    }

    /**
     * 按一批号读，每 {@link #KEYS_PER_QUERY} 个一条语句；0 与重复的号先去掉，没有号就不碰库。
     *
     * @param head   到 {@code IN (} 为止
     * @param tail   从右括号起，后面条件的实参依次放 tailArgs
     * @param mapper 把一行映射成（号，值）
     */
    private <V> Map<Long, V> readByKeys(Collection<Long> keys, String head, String tail, GuildJdbc.RowMapper<Map.Entry<Long, V>> mapper,
                                        Object... tailArgs) throws SQLException {
        List<Long> wanted = keys.stream().filter(key -> key != 0L).distinct().toList();
        Map<Long, V> found = new HashMap<>();
        if (wanted.isEmpty()) {
            return found;
        }
        return read(db -> {
            for (int from = 0; from < wanted.size(); from += KEYS_PER_QUERY) {
                List<Long> batch = wanted.subList(from, Math.min(from + KEYS_PER_QUERY, wanted.size()));
                List<Object> args = new ArrayList<>(batch);
                args.addAll(List.of(tailArgs));
                db.forEach(head + JdbcGuildStore.placeholders(batch.size()) + tail, mapper,
                        row -> found.put(row.getKey(), row.getValue()), args.toArray());
            }
            return found;
        });
    }

    // ================================================================ 周进度与个人态

    public WeeklyProgressRow getOrDefaultWeeklyProgress(long guildId, int weekKey) throws SQLException {
        return read(db -> readProgress(db, guildId, weekKey, false));
    }

    private static WeeklyProgressRow readProgress(GuildJdbc db, long guildId, int weekKey, boolean forUpdate) throws SQLException {
        WeeklyProgressRow row = db.one("SELECT " + PROGRESS_COLS + " FROM guild_war_weekly_progress WHERE guild_id = ? AND week_key = ?"
                        + (forUpdate ? " FOR UPDATE" : ""),
                rs -> new WeeklyProgressRow(rs.getLong(1), rs.getInt(2), rs.getLong(3), rs.getInt(4), rs.getLong(5), rs.getLong(6),
                        rs.getLong(7), rs.getLong(8), rs.getLong(9), rs.getLong(10), rs.getLong(11), rs.getLong(12)),
                guildId, weekKey);
        return row != null ? row : new WeeklyProgressRow(guildId, weekKey, 0L, 0, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L);
    }

    /** 锁住本帮某一周的进度行，没有就先建。往周的行没有读者：谁建了新一周的行，谁就把本帮往周的删掉（week_key=0 的首胜史记留着）。 */
    private static WeeklyProgressRow lockProgressTx(GuildJdbc tx, long guildId, int weekKey) throws SQLException {
        String lock = "SELECT 1 FROM guild_war_weekly_progress WHERE guild_id = ? AND week_key = ? FOR UPDATE";
        if (!tx.exists(lock, guildId, weekKey)) {
            int created = tx.update("INSERT IGNORE INTO guild_war_weekly_progress (guild_id, week_key) VALUES (?, ?)", guildId, weekKey);
            if (created > 0 && weekKey > 0) {
                tx.update("DELETE FROM guild_war_weekly_progress WHERE guild_id = ? AND week_key > 0 AND week_key < ?", guildId, weekKey);
            }
        }
        return readProgress(tx, guildId, weekKey, true);
    }

    /** 按某人的本周战功改本帮功臣榜前两名。调用方必须已锁住这一行，否则读到的旧名次会盖掉并发结算刚写的。 */
    private static void updateMvpTx(GuildJdbc tx, long guildId, int weekKey, long playerId, long merit, long nowMs) throws SQLException {
        WeeklyProgressRow row = readProgress(tx, guildId, weekKey, false);
        long firstId = row.mvp1PlayerId();
        long first = row.mvp1Merit();
        long secondId = row.mvp2PlayerId();
        long second = row.mvp2Merit();
        if (playerId == firstId) {
            first = merit;
        } else if (merit > first) {
            secondId = firstId;
            second = first;
            firstId = playerId;
            first = merit;
        } else if (playerId == secondId || merit > second) {
            secondId = playerId;
            second = merit;
        } else {
            return;
        }
        tx.update("UPDATE guild_war_weekly_progress SET mvp1_player_id = ?, mvp1_merit = ?, mvp2_player_id = ?, mvp2_merit = ?, updated_ms = ? WHERE guild_id = ? AND week_key = ?",
                firstId, first, secondId, second, nowMs, guildId, weekKey);
    }

    public PlayerStateRow getOrDefaultPlayerState(long playerId, int zoneId, int weekKey) throws SQLException {
        return read(db -> readState(db, playerId, zoneId, weekKey, false));
    }

    /** weekKey = 0 表示不关心周数据；存的是往周的行时，周战功、宝箱位与分红次数按 0 给。 */
    private static PlayerStateRow readState(GuildJdbc db, long playerId, int zoneId, int weekKey, boolean forUpdate) throws SQLException {
        PlayerStateRow row = db.one("SELECT " + STATE_COLS + " FROM guild_war_player_state WHERE player_id = ?" + (forUpdate ? " FOR UPDATE" : ""),
                GuildWarStore::readPlayerState, playerId);
        if (row == null) {
            return new PlayerStateRow(playerId, zoneId, 0, 0L, 0, 0L, 0, 0, 0L, weekKey, 0L, 0, 0, 0L, 0L, 0L, 0L);
        }
        if (weekKey <= row.weekKey()) {
            return row;
        }
        return new PlayerStateRow(row.playerId(), row.zoneId(), row.peaceMode(), row.peaceReadyAtMs(), row.openChallenge(),
                row.protectUntilMs(), row.streakCount(), row.streakDistinctCount(), row.lastStreakOpponentId(), weekKey, 0L, 0, 0,
                row.bountyImmunityUntilMs(), row.nextGarrisonRefreshMs(), row.nextTrackAtMs(), row.updatedMs());
    }

    /**
     * 锁住个人态，没有就先建；跨周时顺手把周数据归零落库，之后的写都可以只改自己那几列。
     * 存的已经是更新的一周（跨周时刻提交得晚的上周对局）时<b>不往回翻</b>：翻回去会清掉这一周的宝箱位与分红次数，等于可以再领一遍。
     * 刚建的行 updated_ms 留 0：和「没有行」时读到的一样，结算按它比对 {@link PlayerStateBasis}。
     */
    private static PlayerStateRow lockStateTx(GuildJdbc tx, long playerId, int zoneId, int weekKey) throws SQLException {
        Integer storedWeek = tx.one("SELECT week_key FROM guild_war_player_state WHERE player_id = ? FOR UPDATE", rs -> rs.getInt(1), playerId);
        if (storedWeek == null) {
            tx.update("INSERT IGNORE INTO guild_war_player_state (player_id, zone_id, open_challenge, week_key) VALUES (?, ?, 0, ?)",
                    playerId, zoneId, weekKey);
            storedWeek = tx.one("SELECT week_key FROM guild_war_player_state WHERE player_id = ? FOR UPDATE", rs -> rs.getInt(1), playerId);
        }
        if (storedWeek != null && storedWeek < weekKey) {
            tx.update("UPDATE guild_war_player_state SET week_key = ?, weekly_merit = 0, milestone_claimed_mask = 0, dividend_claimed_count = 0 WHERE player_id = ?",
                    weekKey, playerId);
        }
        return readState(tx, playerId, zoneId, weekKey, true);
    }

    /** 一批玩家此刻的和平免战、保护期与连胜；没有行的不在结果里（按 {@link PlayerStance#DEFAULT}）。 */
    public Map<Long, PlayerStance> playerStances(Collection<Long> playerIds) throws SQLException {
        return readByKeys(playerIds, "SELECT player_id, peace_mode, open_challenge, protect_until_ms, streak_count, streak_distinct_count, last_streak_opponent_id, updated_ms FROM guild_war_player_state WHERE player_id IN (",
                ")", rs -> Map.entry(rs.getLong(1), new PlayerStance(rs.getInt(2) != 0, rs.getInt(3) != 0, rs.getLong(4), rs.getInt(5),
                        rs.getInt(6), rs.getLong(7), rs.getLong(8))));
    }

    /** 本区（含并进来的区）挂牌迎战的真人，最近活动的在前。 */
    public List<PlayerStateRow> listOpenChallengePlayers(int zoneId, int limit) throws SQLException {
        return listStatesOfZone(zoneId, "open_challenge = 1 AND peace_mode = 0 ORDER BY updated_ms DESC", limit);
    }

    /** 本区（含并进来的区）连胜榜，高的在前。 */
    public List<PlayerStateRow> listStreakLeaders(int zoneId, int limit) throws SQLException {
        return listStatesOfZone(zoneId, "streak_count >= 3 AND streak_distinct_count >= 2 ORDER BY streak_count DESC, updated_ms DESC", limit);
    }

    private List<PlayerStateRow> listStatesOfZone(int zoneId, String filterAndOrder, int limit) throws SQLException {
        List<Object> args = new ArrayList<>(mergedZones.get().memberZonesOf(zoneId));
        String sql = "SELECT " + STATE_COLS + " FROM guild_war_player_state WHERE zone_id IN (" + JdbcGuildStore.placeholders(args.size())
                + ") AND " + filterAndOrder + " LIMIT ?";
        args.add(limit);
        return read(db -> db.list(sql, GuildWarStore::readPlayerState, args.toArray()));
    }

    /**
     * 改战意。转入和平免战要过脱战冷却，人在主城里（inSafeZone）不用等；转入时关掉接受挑战，从和平转回重新计冷却。
     */
    public PlayerStateRow updateStance(long playerId, int zoneId, int weekKey, boolean peaceMode, boolean openChallenge,
                                       boolean inSafeZone, long nowMs, int cooldownSec) throws SQLException {
        return inTx((tx, c) -> {
            PlayerStateRow st = lockStateTx(tx, playerId, zoneId, weekKey);
            boolean wasPeace = st.peaceMode() != 0;
            if (peaceMode && !wasPeace && !inSafeZone && nowMs < st.peaceReadyAtMs()) {
                throw new WarRuleException("peace_cooldown");
            }
            long readyAt = !peaceMode && wasPeace && cooldownSec > 0 ? nowMs + cooldownSec * 1000L : st.peaceReadyAtMs();
            tx.update("UPDATE guild_war_player_state SET zone_id = ?, peace_mode = ?, peace_ready_at_ms = ?, open_challenge = ?, updated_ms = ? WHERE player_id = ?",
                    zoneId, peaceMode ? 1 : 0, readyAt, !peaceMode && openChallenge ? 1 : 0, nowMs, playerId);
            return readState(tx, playerId, zoneId, weekKey, false);
        });
    }

    public long markTrackCooldown(long playerId, int zoneId, int weekKey, long nowMs, int cooldownSec) throws SQLException {
        return inTx((tx, c) -> {
            if (nowMs < lockStateTx(tx, playerId, zoneId, weekKey).nextTrackAtMs()) {
                throw new WarRuleException("track_cooldown");
            }
            long next = nowMs + cooldownSec * 1000L;
            tx.update("UPDATE guild_war_player_state SET next_track_at_ms = ?, updated_ms = ? WHERE player_id = ?", next, nowMs, playerId);
            return next;
        });
    }

    // ================================================================ 守旗阵（写者都先锁本帮 guild 行，持锁之后普通读出的槽位就是提交点的事实）

    /** 本帮槽位（不带快照字节，面板用）。 */
    public List<GarrisonRow> listGarrisonSlots(long guildId) throws SQLException {
        return read(db -> readSlots(db, guildId));
    }

    /** 本帮槽位连同开战快照（攻旗开局用）。 */
    public List<GarrisonRow> listGarrison(long guildId) throws SQLException {
        return read(db -> db.list("SELECT " + GARRISON_SLOT_COLS + ", snapshot_payload FROM guild_war_garrison WHERE guild_id = ? ORDER BY slot_index",
                rs -> readGarrison(rs, rs.getBytes(10)), guildId));
    }

    private static List<GarrisonRow> readSlots(GuildJdbc db, long guildId) throws SQLException {
        return db.list("SELECT " + GARRISON_SLOT_COLS + " FROM guild_war_garrison WHERE guild_id = ? ORDER BY slot_index",
                rs -> readGarrison(rs, new byte[0]), guildId);
    }

    /** 登记 / 刷新本人的守旗阵槽位。快照由调用方在事务之外抓好；冷却按本人上次登记算，与有没有槽位无关（下阵再上阵也要等）。 */
    public GarrisonRegistration registerGarrison(int zoneId, int weekKey, GarrisonRow rec, long nowMs, int maxSlots, int cooldownSec)
            throws SQLException {
        long guildId = rec.guildId();
        long playerId = rec.playerId();
        return inTx((tx, c) -> {
            lockGarrisonGuildTx(tx, guildId);
            if (lockMemberRoleTx(tx, guildId, playerId) == null) {
                throw new WarRuleException("not_member");
            }
            List<GarrisonRow> slots = readSlots(tx, guildId);
            Optional<GarrisonRow> mine = slots.stream().filter(s -> s.playerId() == playerId).findFirst();
            if (mine.isPresent()) {
                tx.update("UPDATE guild_war_garrison SET player_name = ?, level = ?, appearance_id = ?, pet_name = ?, pet_table_id = ?, snapshot_payload = ?, updated_ms = ? WHERE guild_id = ? AND slot_index = ?",
                        rec.playerName(), rec.level(), rec.appearanceId(), rec.petName(), rec.petTableId(), rec.snapshotPayload(), nowMs,
                        guildId, mine.get().slotIndex());
            } else {
                int slot = 1;
                while (slot <= maxSlots && isOccupied(slots, slot)) {
                    slot++;
                }
                if (slot > maxSlots) {
                    throw new WarRuleException("garrison_full");
                }
                tx.update("INSERT INTO guild_war_garrison (guild_id, slot_index, player_id, player_name, level, appearance_id, pet_name, pet_table_id, snapshot_payload, updated_ms) VALUES (?,?,?,?,?,?,?,?,?,?)",
                        guildId, slot, playerId, rec.playerName(), rec.level(), rec.appearanceId(), rec.petName(), rec.petTableId(),
                        rec.snapshotPayload(), nowMs);
            }
            if (nowMs < lockStateTx(tx, playerId, zoneId, weekKey).nextGarrisonRefreshMs()) {
                throw new WarRuleException("garrison_cooldown");
            }
            long next = nowMs + cooldownSec * 1000L;
            tx.update("UPDATE guild_war_player_state SET next_garrison_refresh_ms = ?, updated_ms = ? WHERE player_id = ?", next, nowMs, playerId);
            return new GarrisonRegistration(readSlots(tx, guildId), next);
        });
    }

    private static boolean isOccupied(List<GarrisonRow> slots, int slotIndex) {
        return slots.stream().anyMatch(s -> s.slotIndex() == slotIndex);
    }

    /** 下阵：本人撤自己，或帮主 / 长老撤别人。目标没有槽位按幂等成功；不动冷却。 */
    public List<GarrisonRow> withdrawGarrison(long guildId, long actorId, long targetId) throws SQLException {
        return inTx((tx, c) -> {
            lockGarrisonGuildTx(tx, guildId);
            lockGarrisonOperatorTx(tx, guildId, actorId, targetId, false);
            deleteGarrisonTx(tx, guildId, targetId);
            return readSlots(tx, guildId);
        });
    }

    /** 置顶：目标移到当前占用的最小槽号，排在它前面的按原顺序各后移一格（只在已占用的槽号之间轮换）。攻旗开局取前几名，置顶就是让他一定上场。 */
    public List<GarrisonRow> promoteGarrison(long guildId, long actorId, long targetId) throws SQLException {
        return inTx((tx, c) -> {
            lockGarrisonGuildTx(tx, guildId);
            lockGarrisonOperatorTx(tx, guildId, actorId, targetId, true);
            List<GarrisonRow> slots = readSlots(tx, guildId);
            int at = 0;
            while (at < slots.size() && slots.get(at).playerId() != targetId) {
                at++;
            }
            if (at == 0 || at == slots.size()) {
                return slots;
            }
            // 槽号是主键：先把目标挪到不会有人占的 0 号，再由后往前逐个让位。
            moveSlotTx(tx, guildId, slots.get(at).slotIndex(), 0);
            for (int i = at - 1; i >= 0; i--) {
                moveSlotTx(tx, guildId, slots.get(i).slotIndex(), slots.get(i + 1).slotIndex());
            }
            moveSlotTx(tx, guildId, 0, slots.getFirst().slotIndex());
            return readSlots(tx, guildId);
        });
    }

    private static void moveSlotTx(GuildJdbc tx, long guildId, int from, int to) throws SQLException {
        tx.updateExactlyOne("move garrison slot", "UPDATE guild_war_garrison SET slot_index = ? WHERE guild_id = ? AND slot_index = ?", to, guildId, from);
    }

    private static void lockGarrisonGuildTx(GuildJdbc tx, long guildId) throws SQLException {
        if (!lockGuildTx(tx, guildId)) {
            throw new WarRuleException("guild_gone");
        }
    }

    /** 锁住操作者（与目标）的成员行并核对权限；两人时按 player_id 升序取锁。 */
    private static void lockGarrisonOperatorTx(GuildJdbc tx, long guildId, long actorId, long targetId, boolean officerOnly) throws SQLException {
        Integer actorRole;
        Integer targetRole;
        if (Long.compareUnsigned(actorId, targetId) <= 0) {
            actorRole = lockMemberRoleTx(tx, guildId, actorId);
            targetRole = actorId == targetId ? actorRole : lockMemberRoleTx(tx, guildId, targetId);
        } else {
            targetRole = lockMemberRoleTx(tx, guildId, targetId);
            actorRole = lockMemberRoleTx(tx, guildId, actorId);
        }
        if (actorRole == null) {
            throw new WarRuleException("not_member");
        }
        if (targetRole == null) {
            throw new WarRuleException("target_not_member");
        }
        if ((officerOnly || actorId != targetId) && !GuildRoles.rank(actorRole).atLeast(GuildRoles.Rank.OFFICER)) {
            throw new WarRuleException("rank_too_low");
        }
    }

    /** 前置：已持本帮 guild 行锁。先读槽号再按完整主键点删，不写按 player_id 的删除（锁集会随执行计划变）。 */
    private static void deleteGarrisonTx(GuildJdbc tx, long guildId, long playerId) throws SQLException {
        for (int slot : tx.list("SELECT slot_index FROM guild_war_garrison WHERE guild_id = ? AND player_id = ?", rs -> rs.getInt(1), guildId, playerId)) {
            tx.update("DELETE FROM guild_war_garrison WHERE guild_id = ? AND slot_index = ?", guildId, slot);
        }
    }

    // ================================================================ 周宝箱与灵脉分红

    public MilestoneClaimResult claimMilestone(long playerId, long guildId, int zoneId, int weekKey, int milestoneId,
                                               long requiredGuildMerit, long minPersonalMerit, long contribution,
                                               long opId, AssetBundle bundle, Lease lease, long nowMs) throws SQLException {
        MilestoneClaimResult result = inTx((tx, c) -> {
            if (lockMemberRoleTx(tx, guildId, playerId) == null) {
                throw new WarRuleException("not_member");
            }
            if (readProgress(tx, guildId, weekKey, false).guildMerit() < requiredGuildMerit) {
                throw new WarRuleException("milestone_locked");
            }
            AssetOp op = null;
            if (opId != 0L && bundle != null) {
                op = insertCreditTx(tx, lockSeqTx(tx, playerId, GUILD_CREDIT, nowMs), playerId, guildId, opId,
                        GuildAssetOpKind.GUILD_ASSET_OP_KIND_WAR_REWARD, TransactionType.TX_GUILD_WAR_REWARD_VALUE, bundle,
                        milestoneId, 1, weekKey, lease, nowMs);
                if (op == null) {
                    throw new WarRuleException("asset_pending");
                }
            }
            PlayerStateRow st = lockWeekStateTx(tx, playerId, zoneId, weekKey);
            if (st.weeklyMerit() < minPersonalMerit) {
                throw new WarRuleException("milestone_locked");
            }
            int bit = 1 << (milestoneId - 1);
            if ((st.milestoneClaimedMask() & bit) != 0) {
                throw new WarRuleException("milestone_claimed");
            }
            int mask = st.milestoneClaimedMask() | bit;
            tx.update("UPDATE guild_war_player_state SET milestone_claimed_mask = ?, updated_ms = ? WHERE player_id = ?", mask, nowMs, playerId);
            addContributionTx(tx, guildId, playerId, contribution);
            return new MilestoneClaimResult(mask, op);
        });
        committed(guildId);
        return result;
    }

    /** 领取类写操作要求库里的周不比本次请求的新：副本时钟落后半拍时回冲突，下一次按新一周重来。 */
    private static PlayerStateRow lockWeekStateTx(GuildJdbc tx, long playerId, int zoneId, int weekKey) throws SQLException {
        PlayerStateRow st = lockStateTx(tx, playerId, zoneId, weekKey);
        if (st.weekKey() != weekKey) {
            throw new WarRuleException("write_conflict");
        }
        return st;
    }

    /**
     * 给占领帮结一座灵脉的分红，返回产出的份数。每守满一个周期一份：记进本帮本周的分红池（成员按份来领），帮会资金同时加一份。
     * 没守满、灵脉已经不归 ownerGuildId、帮会已解散，都是 0。
     *
     * <p>分红时钟就是灵脉行上的 last_dividend_at_ms，锁住这一行现算现推：哪个副本都能来结，几个副本撞在一起、或撞上易主结算，同一段时间也只算一次。
     * 本周份数满了时钟照样往前走，多出来的不攒到下周。锁序 guild → 灵脉 → 周进度。
     */
    public int accrueLeylineDividend(int zoneId, int leylineId, long ownerGuildId, int weekKey, DividendRule rule, long nowMs) throws SQLException {
        int shares = inTx((tx, c) -> {
            if (!lockGuildTx(tx, ownerGuildId)) {
                return 0;
            }
            LeylineRow row = tx.one("SELECT " + LEYLINE_COLS + " FROM guild_war_leyline WHERE zone_id = ? AND leyline_id = ? FOR UPDATE",
                    GuildWarStore::readLeyline, zoneId, leylineId);
            long intervals = row == null || row.ownerGuildId() != ownerGuildId ? 0L : rule.fullIntervals(row.lastDividendAtMs(), nowMs);
            if (intervals == 0L) {
                return 0;
            }
            tx.update("UPDATE guild_war_leyline SET last_dividend_at_ms = ?, updated_ms = ? WHERE zone_id = ? AND leyline_id = ?",
                    row.lastDividendAtMs() + intervals * rule.intervalMs(), nowMs, zoneId, leylineId);
            int pool = lockProgressTx(tx, ownerGuildId, weekKey).dividendPoolCount();
            int added = (int) Math.max(0L, Math.min(intervals, rule.guildWeeklyCap() - pool));
            if (added > 0) {
                tx.update("UPDATE guild_war_weekly_progress SET dividend_pool_count = ?, updated_ms = ? WHERE guild_id = ? AND week_key = ?",
                        pool + added, nowMs, ownerGuildId, weekKey);
                tx.update("UPDATE guild SET funds = funds + ? WHERE guild_id = ?", added * GuildWarRules.DEFAULT_DIVIDEND_GUILD_FUNDS, ownerGuildId);
            }
            return added;
        });
        if (shares > 0) {
            committed(ownerGuildId);
        }
        return shares;
    }

    /** 放掉 ownerGuildId 占着的一座灵脉；主人已经换了就不动。 */
    public void releaseLeyline(int zoneId, int leylineId, long ownerGuildId, long nowMs) throws SQLException {
        read(db -> db.update("UPDATE guild_war_leyline SET owner_guild_id = 0, shield_until_ms = 0, updated_ms = ? WHERE zone_id = ? AND leyline_id = ? AND owner_guild_id = ?",
                nowMs, zoneId, leylineId, ownerGuildId));
    }

    /**
     * 把某人此刻能领的分红一次领完。份数由 {@link #accrueLeylineDividend} 产出，这里只领。指令里要写银两数，而能领几份要看锁序排在它后面的个人态，
     * 所以先普通读定下份数，锁住个人态之后再核一遍。分红池一周之内只增不减，普通读到的份数一定还在，不用去锁全帮共用的那一行。
     */
    public DividendClaimResult claimDividend(long playerId, long guildId, int zoneId, int weekKey, DividendRule rule, long silverPerShare,
                                             long contributionPerShare, long opId, LongFunction<AssetBundle> silverBundle, Lease lease,
                                             long nowMs) throws SQLException {
        DividendClaimResult result = inTx((tx, c) -> {
            if (lockMemberRoleTx(tx, guildId, playerId) == null) {
                throw new WarRuleException("not_member");
            }
            int produced = readProgress(tx, guildId, weekKey, false).dividendPoolCount();
            PlayerStateRow before = readState(tx, playerId, zoneId, weekKey, false);
            if (before.weeklyMerit() < rule.minPersonalMerit()) {
                throw new WarRuleException("milestone_locked");
            }
            int shares = rule.claimable(produced, before.dividendClaimedCount(), before.weeklyMerit());
            if (shares == 0) {
                throw new WarRuleException("dividend_empty");
            }
            AssetOp op = insertCreditTx(tx, lockSeqTx(tx, playerId, GUILD_CREDIT, nowMs), playerId, guildId, opId,
                    GuildAssetOpKind.GUILD_ASSET_OP_KIND_WAR_REWARD, TransactionType.TX_GUILD_WAR_REWARD_VALUE,
                    silverBundle.apply(shares * silverPerShare), weekKey, shares, weekKey, lease, nowMs);
            if (op == null) {
                throw new WarRuleException("asset_pending");
            }
            if (lockWeekStateTx(tx, playerId, zoneId, weekKey).dividendClaimedCount() != before.dividendClaimedCount()) {
                throw new WarRuleException("write_conflict");
            }
            int claimed = before.dividendClaimedCount() + shares;
            tx.update("UPDATE guild_war_player_state SET dividend_claimed_count = ?, updated_ms = ? WHERE player_id = ?", claimed, nowMs, playerId);
            addContributionTx(tx, guildId, playerId, shares * contributionPerShare);
            return new DividendClaimResult(shares, op, produced, claimed);
        });
        committed(guildId);
        return result;
    }

    // ================================================================ 追杀令

    /** 挂追杀令：公费档扣帮会资金并占当日公费次数，银两档插托管扣款指令（扣成才转 ACTIVE）。 */
    public PostBountyResult postBounty(BountyDraft draft, int weekKey, int dayKey, int publicDailyLimit, int ttlSec, long nowMs,
                                       long opId, AssetBundle debitBundle, Lease lease) throws SQLException {
        BountyTierSpec spec = draft.spec();
        PostBountyResult result = inTx(draft.targetPlayerId(), (tx, c) -> {
            lockBountyRolesTx(c, draft.issuerPlayerId(), draft.targetPlayerId());
            if (spec.costGuildFunds() > 0) {
                Long funds = tx.one("SELECT funds FROM guild WHERE guild_id = ? FOR UPDATE", rs -> GuildJdbc.u64(rs, 1), draft.issuerGuildId());
                if (funds == null) {
                    throw new WarRuleException("guild_gone");
                }
                if (Long.compareUnsigned(funds, spec.costGuildFunds()) < 0) {
                    throw new WarRuleException("funds_insufficient");
                }
                tx.update("UPDATE guild SET funds = funds - ? WHERE guild_id = ?", spec.costGuildFunds(), draft.issuerGuildId());
            }
            Integer role = lockMemberRoleTx(tx, draft.issuerGuildId(), draft.issuerPlayerId());
            if (role == null) {
                throw new WarRuleException("not_member");
            }
            if ((draft.needOfficer() || spec.requiresOfficer()) && !GuildRoles.rank(role).atLeast(GuildRoles.Rank.OFFICER)) {
                throw new WarRuleException("rank_too_low");
            }
            AssetOp escrowOp = null;
            if (spec.costSilver() > 0) {
                Seq seq = lockSeqTx(tx, draft.issuerPlayerId(), AssetStream.ASSET_STREAM_GUILD_DEBIT_VALUE, nowMs);
                escrowOp = insertOpTx(tx, seq, draft.issuerPlayerId(), draft.issuerGuildId(), opId,
                        GuildAssetOpKind.GUILD_ASSET_OP_KIND_BOUNTY_ESCROW, TransactionType.TX_GUILD_BOUNTY_ESCROW_VALUE,
                        debitBundle, draft.tier().getNumber(), 1, dayKey, nowMs + ESCROW_DEADLINE_MS, lease, nowMs);
                if (escrowOp == null) {
                    throw new WarRuleException("asset_pending");
                }
            } else if (!takeDailyCountTx(tx, draft.issuerGuildId(), GuildDailyCounterKind.GUILD_DAILY_COUNTER_KIND_WAR_BOUNTY_PUBLIC,
                    dayKey, publicDailyLimit, nowMs)) {
                throw new WarRuleException("bounty_limit");
            }
            // 同一目标的并发发单在他的个人态行上串行，之后的查重才算数。
            if (nowMs < lockStateTx(tx, draft.targetPlayerId(), draft.zoneId(), weekKey).bountyImmunityUntilMs()
                    || tx.exists("SELECT 1 FROM guild_war_bounty WHERE target_player_id = ? AND status IN (1, 2) AND expires_at_ms > ?",
                    draft.targetPlayerId(), nowMs)) {
                throw new WarRuleException("bounty_active");
            }
            BountyRow row = new BountyRow(draft.bountyId(), draft.zoneId(), draft.issuerPlayerId(), draft.issuerGuildId(),
                    draft.targetPlayerId(), draft.targetGuildId(), draft.tier().getNumber(), spec.poolSilver(), spec.taxSilver(),
                    draft.publicBoard() ? 1 : 0,
                    escrowOp != null ? GuildWarBountyStatus.GUILD_WAR_BOUNTY_STATUS_ESCROW_PENDING_VALUE
                            : GuildWarBountyStatus.GUILD_WAR_BOUNTY_STATUS_ACTIVE_VALUE,
                    0, 0L, escrowOp != null ? opId : 0L, nowMs, nowMs + ttlSec * 1000L, 0L, 0L, spec.costGuildFunds());
            tx.update("INSERT INTO guild_war_bounty (" + BOUNTY_COLS + ", work_shard) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    row.bountyId(), row.zoneId(), row.issuerPlayerId(), row.issuerGuildId(), row.targetPlayerId(), row.targetGuildId(),
                    row.tier(), row.escrowSilver(), row.taxSilver(), row.publicBoard(), row.status(), row.counterKills(),
                    row.lastCounterAttackerId(), row.escrowOpId(), row.createdAtMs(), row.expiresAtMs(), row.resolvedAtMs(),
                    row.winnerPlayerId(), row.escrowGuildFunds(), WorkShard.shardOf(row.bountyId()));
            if (draft.targetGuildId() != 0L && draft.targetGuildId() != draft.issuerGuildId()) {
                markRivalryTx(tx, draft.issuerGuildId(), draft.targetGuildId(), weekKey, 0, true, nowMs);
            }
            return new PostBountyResult(row, escrowOp);
        });
        if (spec.costGuildFunds() > 0) {
            committed(draft.issuerGuildId());
        }
        return result;
    }

    /** 按 player_id 升序锁住发布人与目标的角色行：谁冻结着、已删除都发不了；两人是同一个账号的不许发，免得自己挂单自己领赏。 */
    private void lockBountyRolesTx(Connection c, long issuerId, long targetId) throws SQLException {
        boolean issuerFirst = Long.compareUnsigned(issuerId, targetId) <= 0;
        for (long playerId : issuerFirst ? new long[] {issuerId, targetId} : new long[] {targetId, issuerId}) {
            if (roleFence.classifyInTx(c, playerId) != CreditFenceState.NORMAL) {
                throw new WarRuleException("write_conflict");
            }
        }
        if (roleFence.sameAccountInTx(c, issuerId, targetId)) {
            throw new WarRuleException("bounty_same_account");
        }
    }

    /** 本区（含并进来的区）的江湖榜，加本帮发的单（含扣款确认中的），最多 50 张。 */
    public List<BountyRow> listActiveBounties(int zoneId, long guildId, long nowMs) throws SQLException {
        List<Object> args = new ArrayList<>(mergedZones.get().memberZonesOf(zoneId));
        String sql = "SELECT " + BOUNTY_COLS + " FROM guild_war_bounty WHERE zone_id IN (" + JdbcGuildStore.placeholders(args.size())
                + ") AND status IN (1, 2) AND expires_at_ms > ? AND (public_board = 1 OR issuer_guild_id = ?) ORDER BY created_at_ms DESC LIMIT 50";
        args.add(nowMs);
        args.add(guildId);
        return read(db -> db.list(sql, this::readBounty, args.toArray()));
    }

    /** 某人今天领过几次赏金 / 某帮今天发过几次公费追杀令。 */
    public int bountyPayoutsToday(long playerId, int dayKey) throws SQLException {
        return read(db -> usedDailyCount(db, playerId, GuildDailyCounterKind.GUILD_DAILY_COUNTER_KIND_WAR_BOUNTY_PAYOUT, dayKey));
    }

    public int publicBountiesToday(long guildId, int dayKey) throws SQLException {
        return read(db -> usedDailyCount(db, guildId, GuildDailyCounterKind.GUILD_DAILY_COUNTER_KIND_WAR_BOUNTY_PUBLIC, dayKey));
    }

    /** 一批玩家身上挂着的追杀令（追杀中且未到期），没有的不在结果里。一人同一时刻至多一张：发单锁着目标的个人态判重。 */
    public Map<Long, BountyRow> activeBountiesByTargets(Collection<Long> targetPlayerIds, long nowMs) throws SQLException {
        return readByKeys(targetPlayerIds, "SELECT " + BOUNTY_COLS + " FROM guild_war_bounty WHERE target_player_id IN (",
                ") AND status = 2 AND expires_at_ms > ?", rs -> {
                    BountyRow bounty = readBounty(rs);
                    return Map.entry(bounty.targetPlayerId(), bounty);
                }, nowMs);
    }

    public Optional<BountyRow> getBounty(long bountyId) throws SQLException {
        return Optional.ofNullable(read(db -> db.one("SELECT " + BOUNTY_COLS + " FROM guild_war_bounty WHERE bounty_id = ?",
                this::readBounty, bountyId)));
    }

    /** 到期时刻不晚于 dueBeforeMs 的 ACTIVE 追杀令，按 (到期时刻, 追杀令号) 翻页：after 为上一页最后一张，null = 从头。 */
    public List<BountyRow> listDueBounties(long dueBeforeMs, BountyRow after, int limit) throws SQLException {
        long afterExpires = after == null ? 0L : after.expiresAtMs();
        long afterId = after == null ? 0L : after.bountyId();
        return read(db -> db.list("SELECT " + BOUNTY_COLS + " FROM guild_war_bounty WHERE " + EVERY_SHARD.sql()
                        + " AND status = 2 AND expires_at_ms <= ? AND expires_at_ms >= ? AND (expires_at_ms > ? OR bounty_id > ?) ORDER BY expires_at_ms, bounty_id LIMIT ?",
                this::readBounty, EVERY_SHARD.argsThen(dueBeforeMs, afterExpires, afterExpires, afterId, limit)));
    }

    /** 到期收尾：置 EXPIRED 并原路退托管（银两档退发布者，公费档退发单帮资金）。锁住后与 candidate 不符就什么也不做。 */
    public ExpireBountyResult expireBounty(BountyRow candidate, long refundOpId, LongFunction<AssetBundle> silverBundle,
                                           Lease lease, long nowMs) throws SQLException {
        long silver = GuildWarRules.bountyExpiryRefundSilver(candidate);
        long funds = GuildWarRules.bountyExpiryRefundFunds(candidate);
        ExpireBountyResult result;
        try {
            result = inTx((tx, c) -> {
                CreditFenceState issuer = silver > 0 ? roleFence.classifyInTx(c, candidate.issuerPlayerId()) : CreditFenceState.NORMAL;
                boolean guildGone = funds > 0 && !addGuildFundsTx(tx, candidate.issuerGuildId(), funds);
                CreditOutcome refund = CreditOutcome.NONE;
                OwedCredit owed = null;
                if (silver > 0 && issuer != CreditFenceState.DELETED) {
                    lockMemberRoleTx(tx, candidate.issuerGuildId(), candidate.issuerPlayerId());
                    owed = new OwedCredit(candidate.issuerPlayerId(), refundOpId, candidate.issuerGuildId(),
                            GuildAssetOpKind.GUILD_ASSET_OP_KIND_BOUNTY_PAYOUT, TransactionType.TX_GUILD_BOUNTY_REFUND_VALUE,
                            candidate.tier(), 0, silverBundle.apply(silver));
                    refund = creditOrOweTx(tx, owed, issuer == CreditFenceState.FROZEN, lease, nowMs);
                }
                BountyRow locked = lockBountyTx(tx, candidate.bountyId());
                if (locked == null || locked.status() != GuildWarBountyStatus.GUILD_WAR_BOUNTY_STATUS_ACTIVE_VALUE || locked.expiresAtMs() > nowMs
                        || GuildWarRules.bountyExpiryRefundSilver(locked) != silver || GuildWarRules.bountyExpiryRefundFunds(locked) != funds) {
                    throw new SettleStaleException("bounty already closed by another transaction");
                }
                tx.updateExactlyOne("expire bounty", "UPDATE guild_war_bounty SET status = ?, resolved_at_ms = ? WHERE bounty_id = ?",
                        GuildWarBountyStatus.GUILD_WAR_BOUNTY_STATUS_EXPIRED_VALUE, nowMs, candidate.bountyId());
                if (refund.owed()) {
                    insertOwedTx(tx, owed, nowMs);
                }
                return new ExpireBountyResult(true, refund.op(), guildGone, silver > 0 && issuer == CreditFenceState.DELETED);
            });
        } catch (SettleStaleException alreadyHandled) {
            return ExpireBountyResult.SKIPPED;
        }
        if (funds > 0) {
            committed(candidate.issuerGuildId());
        }
        return result;
    }

    private BountyRow lockBountyTx(GuildJdbc tx, long bountyId) throws SQLException {
        return tx.one("SELECT " + BOUNTY_COLS + " FROM guild_war_bounty WHERE bounty_id = ? FOR UPDATE", this::readBounty, bountyId);
    }

    /**
     * 清理超过 30 天保留期的终态追杀令：一行一短事务，主键点锁复核终态后删，绝不删状态 1 / 2。按到期时刻判龄：
     * 终态最晚落在到期之后十几分钟（收尾的宽限加一轮），比保留期短得多。候选不排序，先删哪张都一样。
     */
    public int purgeTerminalBounties(long nowMs, int limit) throws SQLException {
        long cutoff = nowMs - TERMINAL_BOUNTY_RETENTION_MS;
        if (cutoff <= 0L) {
            return 0;
        }
        List<Long> candidates = read(db -> db.ids("SELECT bounty_id FROM guild_war_bounty WHERE " + EVERY_SHARD.sql()
                        + " AND status IN (3, 4, 5, 6) AND expires_at_ms < ? LIMIT ?",
                EVERY_SHARD.argsThen(cutoff, Math.max(1, limit))));
        int deleted = 0;
        for (long bountyId : candidates) {
            deleted += inTx((tx, c) -> {
                BountyRow row = lockBountyTx(tx, bountyId);
                boolean purgeable = row != null && row.status() >= GuildWarBountyStatus.GUILD_WAR_BOUNTY_STATUS_COMPLETED_VALUE
                        && row.status() <= GuildWarBountyStatus.GUILD_WAR_BOUNTY_STATUS_ESCROW_FAILED_VALUE
                        && row.expiresAtMs() < cutoff;
                return purgeable ? tx.update("DELETE FROM guild_war_bounty WHERE bounty_id = ?", bountyId) : 0;
            });
        }
        return deleted;
    }

    // ================================================================ 近期对局与宿敌

    /** 本周的宿敌帮（交手够数，或互挂过追杀令）。两列各有索引，各查一次再合起来：写成 OR 两条索引都用不上。 */
    public List<Long> listRivals(long guildId, int weekKey) throws SQLException {
        String hot = " AND week_key = ? AND (clash_count >= " + GuildWarRules.RIVALRY_CLASH_THRESHOLD + " OR mutual_bounty = 1)";
        return read(db -> db.ids("SELECT guild_b_id FROM guild_war_rivalry WHERE guild_a_id = ?" + hot
                + " UNION ALL SELECT guild_a_id FROM guild_war_rivalry WHERE guild_b_id = ?" + hot, guildId, weekKey, guildId, weekKey));
    }

    /** 记一次交手或互挂追杀。一对帮会一周一行；谁建了新一周的行，谁就把这一对往周的行删掉。 */
    private static void markRivalryTx(GuildJdbc tx, long guild1, long guild2, int weekKey, int addClash, boolean bountyMark, long nowMs)
            throws SQLException {
        long low = Long.compareUnsigned(guild1, guild2) < 0 ? guild1 : guild2;
        long high = low == guild1 ? guild2 : guild1;
        String key = " WHERE guild_a_id = ? AND guild_b_id = ? AND week_key = ?";
        if (!tx.exists("SELECT 1 FROM guild_war_rivalry" + key + " FOR UPDATE", low, high, weekKey)
                && tx.update("INSERT IGNORE INTO guild_war_rivalry (guild_a_id, guild_b_id, week_key) VALUES (?, ?, ?)", low, high, weekKey) > 0) {
            tx.update("DELETE FROM guild_war_rivalry WHERE guild_a_id = ? AND guild_b_id = ? AND week_key < ?", low, high, weekKey);
        }
        tx.update("UPDATE guild_war_rivalry SET clash_count = clash_count + ?, mutual_bounty = GREATEST(mutual_bounty, ?), updated_ms = ?" + key,
                addClash, bountyMark ? 1 : 0, nowMs, low, high, weekKey);
    }

    /** 本帮参与的最近 limit 局，新的在前。 */
    public List<BattleRow> listRecentBattles(long guildId, int limit) throws SQLException {
        return read(db -> db.list("(SELECT " + BATTLE_COLS + " FROM guild_war_battle WHERE attacker_guild_id = ? ORDER BY finished_at_ms DESC LIMIT ?)"
                        + " UNION ALL (SELECT " + BATTLE_COLS + " FROM guild_war_battle WHERE defender_guild_id = ? ORDER BY finished_at_ms DESC LIMIT ?)"
                        + " ORDER BY finished_at_ms DESC, battle_id DESC LIMIT ?",
                GuildWarStore::readBattle, guildId, limit, guildId, limit, limit));
    }

    /** 两帮之间（两个方向）自 sinceMs 起的对局，结算判同对手递减用。 */
    public List<BattleRow> listRecentBattlesBetween(long guildA, long guildB, long sinceMs) throws SQLException {
        String side = "(SELECT " + BATTLE_COLS + " FROM guild_war_battle WHERE attacker_guild_id = ? AND defender_guild_id = ? AND finished_at_ms >= ? ORDER BY finished_at_ms DESC LIMIT "
                + RECENT_WINDOW_LIMIT + ")";
        return read(db -> db.list(side + " UNION ALL " + side, GuildWarStore::readBattle, guildA, guildB, sinceMs, guildB, guildA, sinceMs));
    }

    /** 攻方帮自 sinceMs 起打同一座守旗阵（同一守方帮、同一灵脉；守方帮 0 = 无主灵脉的守卫）的对局。 */
    public List<BattleRow> listRecentSieges(long attackerGuildId, long defenderGuildId, int leylineId, long sinceMs) throws SQLException {
        return read(db -> db.list("SELECT " + BATTLE_COLS + " FROM guild_war_battle WHERE attacker_guild_id = ? AND defender_guild_id = ? AND finished_at_ms >= ? AND war_battle_kind = ? AND leyline_id = ? ORDER BY finished_at_ms DESC LIMIT "
                        + RECENT_WINDOW_LIMIT,
                GuildWarStore::readBattle, attackerGuildId, defenderGuildId, sinceMs,
                GuildWarBattleKind.GUILD_WAR_BATTLE_KIND_GARRISON_SIEGE_VALUE, leylineId));
    }

    /** 本帮自 sinceMs 起打输的对局，攻方输与守方输各取最近的 {@value #RECENT_WINDOW_LIMIT} 局。 */
    public List<BattleRow> listLostBattles(long guildId, long sinceMs) throws SQLException {
        return read(db -> db.list(lostBattles("attacker_guild_id", eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN_VALUE) + " UNION ALL "
                        + lostBattles("defender_guild_id", eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN_VALUE),
                GuildWarStore::readBattle, guildId, sinceMs, guildId, sinceMs));
    }

    private static String lostBattles(String side, int opponentWins) {
        return "(SELECT " + BATTLE_COLS + " FROM guild_war_battle WHERE " + side + " = ? AND finished_at_ms >= ? AND outcome = " + opponentWins
                + " ORDER BY finished_at_ms DESC LIMIT " + RECENT_WINDOW_LIMIT + ")";
    }

    public Optional<BattleRow> getBattle(long battleId) throws SQLException {
        return Optional.ofNullable(read(db -> db.one("SELECT " + BATTLE_COLS + " FROM guild_war_battle WHERE battle_id = ?",
                GuildWarStore::readBattle, battleId)));
    }

    /** 一局一行、只插不改的去重表 → 判龄的时刻列。历练不在这里：它要整组删（GuildActivityStore.purgeEndedTrials）。 */
    private static final Map<String, String> SETTLED_ROW_TABLES = Map.of(
            "guild_war_battle", "finished_at_ms", "guild_jianghu_grudge_applied", "applied_ms");

    /** 删掉超过保留期的对局去重行，每张表一轮至多 limit 行（保留期比结算入口的重放窗长，删掉的局不会再被结算一遍）。 */
    public int purgeSettledRows(long nowMs, int limit) throws SQLException {
        return read(db -> {
            int deleted = 0;
            for (Map.Entry<String, String> table : SETTLED_ROW_TABLES.entrySet()) {
                for (long battleId : db.ids("SELECT battle_id FROM " + table.getKey() + " WHERE " + EVERY_SHARD.sql() + " AND "
                        + table.getValue() + " < ? LIMIT ?", EVERY_SHARD.argsThen(nowMs - GuildLimits.SETTLED_ROW_RETENTION_MS, limit))) {
                    deleted += db.update("DELETE FROM " + table.getKey() + " WHERE battle_id = ?", battleId);
                }
            }
            return deleted;
        });
    }

    // ================================================================ 结算

    /**
     * 在一个事务里落一局帮战的全部结算；重复投递幂等（返回 settled=false）。
     *
     * <p>两类基准「先普通读定计划、到锁序位置锁住复核」：灵脉旗势由调用方按事务外快照算好（{@link SettleInput#banner}），第 4 步点锁本区灵脉
     * 逐项比对，破旗时第 1 步还锁攻方帮会行复核它没被解散；追杀令去向在第 0 步普通读定下，第 7 步点锁重算一遍。转账、奖励与状态变更因此
     * 同事务提交，不会出现「追杀令已结、赏金没发」。全部真人参战者的个人态与约战行同理。任何一项不符抛 {@link SettleStaleException}。
     *
     * <p>入账按人分流：冻结中或未决已满的只把他那一笔记进待入账，已注销的什么都不写，一个人的状态挡不住同局其他人。
     */
    public SettleResult settleBattle(SettleInput in) throws SQLException {
        BattleRow battle = in.battle();
        Set<Long> touched = new LinkedHashSet<>();
        SettleResult result;
        try {
            result = inTx((tx, c) -> {
                touched.clear();
                return settleTx(tx, c, in, touched);
            });
        } catch (SQLException e) {
            // 同一局被并发重复投递：两边都没读到旧行，后插的撞主键，整笔已回滚。
            if (GuildSqlErrors.isDuplicateKey(e) && getBattle(battle.battleId()).isPresent()) {
                return SettleResult.alreadyDone(battle);
            }
            throw e;
        }
        if (result.settled()) {
            touched.forEach(this::committed);
        }
        return result;
    }

    private SettleResult settleTx(GuildJdbc tx, Connection c, SettleInput in, Set<Long> touchedGuilds) throws SQLException {
        BattleRow battle = in.battle();
        if (tx.exists("SELECT 1 FROM guild_war_battle WHERE battle_id = ?", battle.battleId())) {
            return SettleResult.alreadyDone(battle);
        }
        long attackerGuild = battle.attackerGuildId();
        long defenderGuild = battle.defenderGuildId();

        // 0. 追杀令去向计划（普通读）。领赏人当日已领满：整笔不转移、追杀令原样保留——满上限还结单，要么把托管退回发布者（猎手白打），
        //    要么没收（销毁玩家的钱），两样都不对。
        BountyHeld held = BountyHeld.NONE;
        long heldPlayer = 0L;
        BountyResolution plan = BountyResolution.NONE;
        BountyRow bounty = null;
        if (in.bounty() != null) {
            bounty = tx.one("SELECT " + BOUNTY_COLS + " FROM guild_war_bounty WHERE bounty_id = ?", this::readBounty, battle.bountyId());
            plan = GuildWarRules.resolveBounty(bounty, in.bounty().facts());
            if (plan.payoutSilver() > 0 && usedDailyCount(tx, plan.rewardRecipientId(),
                    GuildDailyCounterKind.GUILD_DAILY_COUNTER_KIND_WAR_BOUNTY_PAYOUT, in.dayKey()) >= in.rules().dailyPayoutLimit()) {
                held = BountyHeld.DAILY_LIMIT;
                heldPlayer = plan.rewardRecipientId();
                plan = BountyResolution.NONE;
            }
        }

        // F. 护栏副本（第一把锁）：本局每个可能被写到的玩家按 player_id 升序逐个判。
        TreeSet<Long> targets = new TreeSet<>(Long::compareUnsigned);
        in.credits().forEach(credit -> targets.add(credit.playerId()));
        if (plan.touch()) {
            targets.add(plan.rewardRecipientId());
            if (plan.issuerRefundSilver() > 0) {
                targets.add(bounty.issuerPlayerId());
            }
        }
        Map<Long, CreditFenceState> fences = new HashMap<>();
        for (long playerId : targets) {
            fences.put(playerId, roleFence.classifyInTx(c, playerId));
        }
        if (plan.touch() && fences.get(plan.rewardRecipientId()) == CreditFenceState.DELETED) {
            held = BountyHeld.RECIPIENT_REMOVED;
            heldPlayer = plan.rewardRecipientId();
            plan = BountyResolution.NONE;
        }
        final BountyResolution settledPlan = plan;
        boolean bonusToAttacker = in.bounty() != null && settledPlan.rewardRecipientId() == in.bounty().facts().hunterId();
        long bonusGuild = bonusToAttacker ? attackerGuild : defenderGuild;

        // 1. 按 guild_id 升序锁涉及帮会并加资金；破旗时攻方帮没有资金入账也要锁，复核它没在算旗势之后解散。
        TreeMap<Long, Long> funds = new TreeMap<>(Long::compareUnsigned);
        funds.merge(attackerGuild, in.attacker().guildFunds(), Long::sum);
        funds.merge(defenderGuild, in.defender().guildFunds(), Long::sum);
        funds.merge(bonusGuild, settledPlan.bonus().guildFunds(), Long::sum);
        if (settledPlan.issuerRefundGuildFunds() > 0) {
            funds.merge(bounty.issuerGuildId(), settledPlan.issuerRefundGuildFunds(), Long::sum);
        }
        boolean verifyAttacker = in.banner() != null && in.banner().brokeBanner();
        boolean issuerGuildGone = false;
        for (Map.Entry<Long, Long> entry : funds.entrySet()) {
            long guildId = entry.getKey();
            boolean verify = verifyAttacker && guildId == attackerGuild;
            if (guildId == 0L || (entry.getValue() == 0L && !verify)) {
                continue;
            }
            boolean exists = lockGuildTx(tx, guildId);
            if (verify && exists == in.banner().attackerGuildGone()) {
                throw new SettleStaleException("attacker guild existence changed after the banner impact was computed");
            }
            if (exists && entry.getValue() > 0L) {
                tx.update("UPDATE guild SET funds = funds + ? WHERE guild_id = ?", entry.getValue(), guildId);
                touchedGuilds.add(guildId);
            }
            issuerGuildGone |= !exists && settledPlan.issuerRefundGuildFunds() > 0 && guildId == bounty.issuerGuildId();
        }

        // 2. 追杀令奖励的帮贡与战功先并进领赏人的入账，再按 (guild_id, player_id) 升序锁成员行加帮贡；撕单退银两时一并锁发布者的成员行。
        //    名单先按 player_id 升序：首胜史记取的是前两名，个人态也按这个次序加锁。
        List<PlayerCredit> credits = withBountyBonus(in.credits(), settledPlan);
        credits.sort(Comparator.comparing(PlayerCredit::playerId, Long::compareUnsigned));
        record MemberKey(long guildId, long playerId, long contribution) {
        }
        List<MemberKey> members = new ArrayList<>();
        credits.forEach(credit -> members.add(new MemberKey(credit.guildId(), credit.playerId(), credit.contribution())));
        if (settledPlan.issuerRefundSilver() > 0) {
            members.add(new MemberKey(bounty.issuerGuildId(), bounty.issuerPlayerId(), 0L));
        }
        members.sort(Comparator.comparing(MemberKey::guildId, Long::compareUnsigned).thenComparing(MemberKey::playerId, Long::compareUnsigned));
        for (MemberKey member : members) {
            if (member.guildId() == 0L || fences.get(member.playerId()) == CreditFenceState.DELETED) {
                continue;
            }
            if (lockMemberRoleTx(tx, member.guildId(), member.playerId()) != null && member.contribution() > 0L) {
                addContributionTx(tx, member.guildId(), member.playerId(), member.contribution());
                touchedGuilds.add(member.guildId());
            }
        }

        // 3. 按 player_id 升序建 seq、插入账指令：战后奖励与追杀令转账并成一个序列。领赏与退本金分开记类型：退的是他本人托管的本金，
        //    scene 不判获取封禁；按领赏类型退的话，被封禁的发布人这笔退款会记成终局拒绝、本金就此消失。
        List<OwedCredit> transfers = new ArrayList<>();
        for (PlayerCredit credit : credits) {
            if (credit.opId() != 0L && credit.bundle() != null) {
                transfers.add(new OwedCredit(credit.playerId(), credit.opId(), credit.guildId(), GuildAssetOpKind.GUILD_ASSET_OP_KIND_WAR_REWARD,
                        TransactionType.TX_GUILD_WAR_REWARD_VALUE, battle.leylineId(), in.weekKey(), credit.bundle()));
            }
        }
        if (settledPlan.payoutSilver() > 0) {
            transfers.add(new OwedCredit(settledPlan.rewardRecipientId(), in.bounty().rewardOpId(), bonusGuild,
                    GuildAssetOpKind.GUILD_ASSET_OP_KIND_BOUNTY_PAYOUT, TransactionType.TX_GUILD_BOUNTY_PAYOUT_VALUE, bounty.tier(),
                    in.dayKey(), in.bounty().silverBundle().apply(settledPlan.payoutSilver())));
        }
        if (settledPlan.issuerRefundSilver() > 0) {
            transfers.add(new OwedCredit(bounty.issuerPlayerId(), in.bounty().refundOpId(), bounty.issuerGuildId(),
                    GuildAssetOpKind.GUILD_ASSET_OP_KIND_BOUNTY_PAYOUT, TransactionType.TX_GUILD_BOUNTY_REFUND_VALUE, bounty.tier(),
                    0, in.bounty().silverBundle().apply(settledPlan.issuerRefundSilver())));
        }
        transfers.sort(Comparator.comparing(OwedCredit::playerId, Long::compareUnsigned));
        List<AssetOp> createdOps = new ArrayList<>();
        List<OwedCredit> owed = new ArrayList<>();
        for (OwedCredit transfer : transfers) {
            CreditFenceState fence = fences.get(transfer.playerId());
            if (fence == CreditFenceState.DELETED) {
                continue;
            }
            CreditOutcome outcome = creditOrOweTx(tx, transfer, fence == CreditFenceState.FROZEN, in.lease(), in.nowMs());
            if (outcome.owed()) {
                owed.add(transfer);
            } else {
                createdOps.add(outcome.op());
            }
        }

        // 3b. 占领赏人当日次数（记进待入账也占：钱只是晚到）。第 0 步还没满、此刻被并发占满 → 重算，下一次走「整笔不转移」。
        if (settledPlan.payoutSilver() > 0 && !takeDailyCountTx(tx, settledPlan.rewardRecipientId(),
                GuildDailyCounterKind.GUILD_DAILY_COUNTER_KIND_WAR_BOUNTY_PAYOUT, in.dayKey(), in.rules().dailyPayoutLimit(), in.nowMs())) {
            throw new SettleStaleException("daily payout limit of the bounty recipient was just used up");
        }

        // 4. 灵脉归属、旗势与护盾。
        if (in.banner() != null) {
            applyBannerTx(tx, battle, in.banner(), in.nowMs());
        }

        // 5. 两方帮的本周进度行按 guild_id 升序锁住（没加战功也没赢的一方也锁：第 6 步要改它的功臣榜），加战功、记建帮首胜。
        long attackerMerit = in.attacker().merit() + (bonusToAttacker ? settledPlan.bonus().merit() : 0L);
        long defenderMerit = in.defender().merit() + (bonusToAttacker ? 0L : settledPlan.bonus().merit());
        boolean attackerWon = battle.outcome() == eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN_VALUE;
        boolean defenderWon = battle.outcome() == eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN_VALUE;
        SqlStep attackerSide = () -> updateSideProgressTx(tx, in, credits, attackerGuild, 0, attackerMerit, attackerWon);
        SqlStep defenderSide = () -> updateSideProgressTx(tx, in, credits, defenderGuild, 1, defenderMerit, defenderWon);
        if (Long.compareUnsigned(attackerGuild, defenderGuild) <= 0) {
            attackerSide.run();
            defenderSide.run();
        } else {
            defenderSide.run();
            attackerSide.run();
        }

        // 6. 个人态（按 player_id 升序）：战后保护、脱战冷却、连胜、周战功、功臣榜。已注销的不建不写。
        long immuneTarget = settledPlan.status() == GuildWarBountyStatus.GUILD_WAR_BOUNTY_STATUS_COMPLETED_VALUE ? bounty.targetPlayerId() : 0L;
        Map<Long, Integer> grownStreaks = new HashMap<>();
        for (PlayerCredit credit : credits) {
            int grown = fences.get(credit.playerId()) == CreditFenceState.DELETED ? 0 : updateParticipantTx(tx, in, credit, immuneTarget);
            if (grown > 0) {
                grownStreaks.put(credit.playerId(), grown);
            }
        }

        // 7. 点锁追杀令，按锁内的行再算一次去向，与计划逐字段相同才写。
        if (settledPlan.touch()) {
            if (!settledPlan.equals(GuildWarRules.resolveBounty(lockBountyTx(tx, battle.bountyId()), in.bounty().facts()))) {
                throw new SettleStaleException("bounty changed by another transaction");
            }
            tx.update("UPDATE guild_war_bounty SET status = ?, counter_kills = ?, last_counter_attacker_id = ?, winner_player_id = ?, resolved_at_ms = ? WHERE bounty_id = ?",
                    settledPlan.status(), settledPlan.counterKills(), settledPlan.lastCounterAttackerId(), settledPlan.hunterPlayerId(),
                    settledPlan.resolvedAtMs(), battle.bountyId());
            battle = battle.withBounty(settledPlan, bonusToAttacker);
        }

        // 8. 对局幂等记录。
        tx.update("INSERT INTO guild_war_battle (" + BATTLE_COLS + ", work_shard) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                battle.battleId(), battle.zoneId(), battle.warBattleKind(), battle.leylineId(), battle.bountyId(),
                battle.attackerGuildId(), battle.defenderGuildId(), battle.outcome(), battle.totalRounds(), battle.bannerHpBefore(),
                battle.bannerHpAfter(), battle.bannerShielded(), battle.bountyOutcomeTag(), battle.jackpotContribution(),
                battle.jackpotSilver(), battle.jackpotMerit(), battle.diminishPercent(), battle.attackerContribution(),
                battle.attackerSilver(), battle.attackerFunds(), battle.attackerMerit(), battle.defenderContribution(),
                battle.defenderSilver(), battle.defenderFunds(), battle.defenderMerit(), battle.summaryPayload(), battle.finishedAtMs(),
                WorkShard.shardOf(battle.battleId()));

        // 9. 宿敌交手次数；9b. 约战比分与战功（锁住约战行复核仍在进行，已结束就整笔重算：本局的约战加成不该再给）。
        if (attackerGuild != 0L && defenderGuild != 0L && attackerGuild != defenderGuild) {
            markRivalryTx(tx, attackerGuild, defenderGuild, in.weekKey(), 1, false, in.nowMs());
        }
        if (in.feudId() != 0L) {
            recordFeudBattleTx(tx, in.feudId(), attackerGuild, defenderGuild, attackerWon, defenderWon, attackerMerit, defenderMerit, in.nowMs());
        }

        // 10. 待入账行。
        for (OwedCredit credit : owed) {
            insertOwedTx(tx, credit, in.nowMs());
        }
        return new SettleResult(true, battle, createdOps, owed.size(), settledPlan, settledPlan.touch() ? bounty.issuerGuildId() : 0L,
                held, heldPlayer, issuerGuildGone, playersIn(fences, CreditFenceState.FROZEN), playersIn(fences, CreditFenceState.DELETED),
                grownStreaks);
    }

    @FunctionalInterface
    private interface SqlStep {
        void run() throws SQLException;
    }

    private static List<Long> playersIn(Map<Long, CreditFenceState> fences, CreditFenceState state) {
        return fences.entrySet().stream().filter(e -> e.getValue() == state).map(Map.Entry::getKey).sorted(Long::compareUnsigned).toList();
    }

    /** 领赏人一定是本局参战者（猎手 / 目标就是攻 / 守方首人）；找不到说明调用方给的入账不全，报错不提交。 */
    private static List<PlayerCredit> withBountyBonus(List<PlayerCredit> credits, BountyResolution plan) {
        List<PlayerCredit> out = new ArrayList<>(credits);
        if (!plan.touch()) {
            return out;
        }
        for (int i = 0; i < out.size(); i++) {
            PlayerCredit p = out.get(i);
            if (p.playerId() == plan.rewardRecipientId()) {
                out.set(i, new PlayerCredit(p.playerId(), p.guildId(), p.teamIndex(), p.won(), p.draw(),
                        p.contribution() + plan.bonus().contribution(), p.merit() + plan.bonus().merit(), p.opId(), p.bundle(),
                        p.opponentId(), p.repeatOpponent(), p.excludedFromStreak()));
                return out;
            }
        }
        throw new IllegalStateException("bounty reward recipient is not among the credited participants player=" + Long.toUnsignedString(plan.rewardRecipientId()));
    }

    private static void applyBannerTx(GuildJdbc tx, BattleRow battle, BannerDelta banner, long nowMs) throws SQLException {
        List<LeylineRow> rows = lockZoneLeylinesTx(tx, battle.zoneId());
        LeylineRow current = rows.stream().filter(row -> row.leylineId() == battle.leylineId()).findFirst().orElse(null);
        if (!banner.basisHolds(current, GuildWarRules.attackerOwnsOther(rows, battle.leylineId(), battle.attackerGuildId()))) {
            throw new SettleStaleException("leyline snapshot is stale");
        }
        // 新主人的分红从占下的这一刻算起，不白拿他来之前的那段；原主人守满的几份，调用方在本事务之前已经结给他。时钟只进不退：
        // 这一局结算来得晚，那段时间已经给原主人算过的，不再给新主人算一遍。
        boolean captured = banner.capturedByWinner();
        tx.update("UPDATE guild_war_leyline SET owner_guild_id = ?, banner_hp = ?, shield_until_ms = ?, captured_at_ms = ?, last_dividend_at_ms = ?, updated_ms = ? WHERE zone_id = ? AND leyline_id = ?",
                banner.ownerAfter(), banner.hpAfter(), banner.shieldUntilAfter(), captured ? nowMs : current.capturedAtMs(),
                captured ? Math.max(current.lastDividendAtMs(), nowMs) : current.lastDividendAtMs(), nowMs, battle.zoneId(), battle.leylineId());
    }

    private static void updateSideProgressTx(GuildJdbc tx, SettleInput in, List<PlayerCredit> credits, long guildId, int teamIndex,
                                             long merit, boolean won) throws SQLException {
        if (guildId == 0L) {
            return;
        }
        lockProgressTx(tx, guildId, in.weekKey());
        if (merit > 0L) {
            tx.update("UPDATE guild_war_weekly_progress SET guild_merit = guild_merit + ?, updated_ms = ? WHERE guild_id = ? AND week_key = ?",
                    merit, in.nowMs(), guildId, in.weekKey());
        }
        // 首胜史记记的是打赢的真人：守旗阵的守方是 AI、没有入账，守住了也不算本帮首胜。
        List<Long> winners = !won ? List.of() : credits.stream()
                .filter(p -> p.guildId() == guildId && p.teamIndex() == teamIndex).map(PlayerCredit::playerId).limit(2).toList();
        if (!winners.isEmpty() && lockProgressTx(tx, guildId, 0).firstWinAtMs() == 0L) {
            tx.update("UPDATE guild_war_weekly_progress SET first_win_player1_id = ?, first_win_player2_id = ?, first_win_at_ms = ?, updated_ms = ? WHERE guild_id = ? AND week_key = 0",
                    winners.get(0), winners.size() > 1 ? winners.get(1) : 0L, in.nowMs(), in.nowMs(), guildId);
        }
    }

    /** 返回他的连胜涨到了几场；这一局没涨为 0。 */
    private static int updateParticipantTx(GuildJdbc tx, SettleInput in, PlayerCredit credit, long immuneTarget) throws SQLException {
        long playerId = credit.playerId();
        PlayerStateRow st = lockStateTx(tx, playerId, in.battle().zoneId(), in.weekKey());
        for (PlayerStateBasis basis : in.stateBases()) {
            if (basis.playerId() == playerId && !basis.holds(st)) {
                throw new SettleStaleException("participant state changed by another settlement");
            }
        }
        int streak = st.streakCount();
        int distinct = st.streakDistinctCount();
        long lastOpponent = st.lastStreakOpponentId();
        if (!credit.excludedFromStreak()) {
            if (credit.won()) {
                if (!credit.repeatOpponent()) {
                    streak++;
                    if (credit.opponentId() != 0L && credit.opponentId() != lastOpponent) {
                        distinct++;
                        lastOpponent = credit.opponentId();
                    }
                }
            } else if (!credit.draw()) {
                streak = 0;
                distinct = 0;
                lastOpponent = 0L;
            }
        }
        // 上周打完、跨周之后才结算的对局：战功只记进上周的帮会进度，不加到这一周的个人战功上。
        boolean currentWeek = st.weekKey() == in.weekKey();
        long merit = st.weeklyMerit() + (currentWeek ? credit.merit() : 0L);
        tx.update("UPDATE guild_war_player_state SET protect_until_ms = ?, peace_ready_at_ms = ?, streak_count = ?, streak_distinct_count = ?, last_streak_opponent_id = ?, weekly_merit = ?, bounty_immunity_until_ms = ?, updated_ms = ? WHERE player_id = ?",
                // 先打完的一局可能后结算：只往后延，不把后一局给的保护和冷却拨回去。
                Math.max(st.protectUntilMs(), in.nowMs() + in.rules().protectSec() * 1000L),
                Math.max(st.peaceReadyAtMs(), in.nowMs() + in.rules().peaceCooldownSec() * 1000L), streak, distinct, lastOpponent, merit,
                playerId == immuneTarget ? in.nowMs() + in.rules().bountyProtectSec() * 1000L : st.bountyImmunityUntilMs(),
                in.nowMs(), playerId);
        if (currentWeek && credit.guildId() != 0L && merit > 0L) {
            updateMvpTx(tx, credit.guildId(), in.weekKey(), playerId, merit, in.nowMs());
        }
        return streak > st.streakCount() ? streak : 0;
    }

    // ================================================================ 待入账

    /** 一笔给玩家的入账：能插指令就插，插不了（冻结中 / 未决已满）原样记进 guild_war_credit_owed，由后台循环用同一个 op_id 补插。 */
    private record OwedCredit(long playerId, long opId, long guildId, GuildAssetOpKind kind, int txType, int refId, int periodKey,
                              AssetBundle bundle) {
    }

    /** op 与 owed 至多一个有值；都没有 = 这一笔放弃或不存在。 */
    private record CreditOutcome(AssetOp op, boolean owed) {
        static final CreditOutcome NONE = new CreditOutcome(null, false);
    }

    /** 冻结中也照锁 seq 行：占当日领赏次数的写者靠它串行。 */
    private static CreditOutcome creditOrOweTx(GuildJdbc tx, OwedCredit credit, boolean frozen, Lease lease, long nowMs) throws SQLException {
        if (credit.opId() == 0L) {
            throw new IllegalStateException("war credit has no pre-minted op id kind=" + credit.kind());
        }
        Seq seq = lockSeqTx(tx, credit.playerId(), GUILD_CREDIT, nowMs);
        AssetOp op = frozen ? null : insertCreditTx(tx, seq, credit.playerId(), credit.guildId(), credit.opId(), credit.kind(), credit.txType(),
                credit.bundle(), credit.refId(), 1, credit.periodKey(), lease, nowMs);
        return new CreditOutcome(op, op == null);
    }

    private static void insertOwedTx(GuildJdbc tx, OwedCredit credit, long nowMs) throws SQLException {
        tx.update("INSERT INTO guild_war_credit_owed (player_id, op_id, guild_id, kind, tx_type, ref_id, period_key, payload, next_attempt_ms, created_ms, updated_ms) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                credit.playerId(), credit.opId(), credit.guildId(), credit.kind().getNumber(), credit.txType(), credit.refId(),
                credit.periodKey(), credit.bundle().toByteArray(), nowMs, nowMs, nowMs);
    }

    /**
     * 后台循环补插待入账：每条独立短事务，护栏 → seq → 待入账行，复用预发的 op_id；已注销的直接清掉，冻结中或流仍满窗的延后重试。
     */
    public List<AssetOp> convertCreditOwed(int limit, long nowMs, long leaseUntilMs, LongSupplier leaseTokens) throws SQLException {
        record Key(long playerId, long opId) {
        }
        List<Key> due = read(db -> db.list("SELECT player_id, op_id FROM guild_war_credit_owed WHERE next_attempt_ms <= ? ORDER BY next_attempt_ms, created_ms, op_id LIMIT ?",
                rs -> new Key(rs.getLong(1), rs.getLong(2)), nowMs, Math.max(1, limit)));
        List<AssetOp> converted = new ArrayList<>();
        for (Key key : due) {
            AssetOp op = inTx((tx, c) -> {
                CreditFenceState fence = roleFence.classifyInTx(c, key.playerId());
                Seq seq = fence == CreditFenceState.NORMAL ? lockSeqTx(tx, key.playerId(), GUILD_CREDIT, nowMs) : null;
                OwedCredit owed = tx.one("SELECT guild_id, kind, tx_type, ref_id, period_key, payload FROM guild_war_credit_owed WHERE player_id = ? AND op_id = ? FOR UPDATE",
                        rs -> new OwedCredit(key.playerId(), key.opId(), rs.getLong(1), GuildAssetOpKind.forNumber(rs.getInt(2)), rs.getInt(3),
                                rs.getInt(4), rs.getInt(5), parseBundle(rs.getBytes(6))),
                        key.playerId(), key.opId());
                if (owed == null) {
                    return null;
                }
                if (fence == CreditFenceState.DELETED) {
                    deleteOwedTx(tx, key.playerId(), key.opId());
                    return null;
                }
                AssetOp inserted = null;
                if (seq != null && owed.kind() != null && owed.bundle() != null) {
                    inserted = insertCreditTx(tx, seq, owed.playerId(), owed.guildId(), owed.opId(), owed.kind(), owed.txType(), owed.bundle(),
                            owed.refId(), 1, owed.periodKey(), new Lease(leaseUntilMs, leaseTokens.getAsLong()), nowMs);
                }
                if (inserted == null) {
                    boolean corrupt = owed.kind() == null || owed.bundle() == null;
                    tx.update("UPDATE guild_war_credit_owed SET next_attempt_ms = ?, updated_ms = ? WHERE player_id = ? AND op_id = ?",
                            nowMs + (corrupt ? 60_000L : 5_000L), nowMs, key.playerId(), key.opId());
                    return null;
                }
                deleteOwedTx(tx, key.playerId(), key.opId());
                return inserted;
            });
            if (op != null) {
                converted.add(op);
            }
        }
        return converted;
    }

    private static void deleteOwedTx(GuildJdbc tx, long playerId, long opId) throws SQLException {
        tx.updateExactlyOne("delete owed credit", "DELETE FROM guild_war_credit_owed WHERE player_id = ? AND op_id = ?", playerId, opId);
    }

    /** 坏载荷回 null（延后重试并一直留着等人处理），不猜内容。 */
    private static AssetBundle parseBundle(byte[] payload) {
        try {
            return AssetBundle.parseFrom(payload);
        } catch (com.google.protobuf.InvalidProtocolBufferException bad) {
            log.error("[guild-war] owed credit bundle is unreadable, row kept for manual handling", bad);
            return null;
        }
    }

    /** 角色在待入账表里是否仍有挂起项（角色过户 / 注销的挂起全集校验用）。 */
    public long countOwedCredits(long playerId) throws SQLException {
        return read(db -> db.count("SELECT COUNT(*) FROM guild_war_credit_owed WHERE player_id = ?", playerId));
    }

    // ================================================================ 事务内共用步骤

    private static boolean lockGuildTx(GuildJdbc tx, long guildId) throws SQLException {
        return tx.exists("SELECT 1 FROM guild WHERE guild_id = ? FOR UPDATE", guildId);
    }

    /** 加帮会资金；帮会已解散返回 false。 */
    private static boolean addGuildFundsTx(GuildJdbc tx, long guildId, long delta) throws SQLException {
        if (!lockGuildTx(tx, guildId)) {
            return false;
        }
        tx.update("UPDATE guild SET funds = funds + ? WHERE guild_id = ?", delta, guildId);
        return true;
    }

    /** 不在本帮返回 null。 */
    private static Integer lockMemberRoleTx(GuildJdbc tx, long guildId, long playerId) throws SQLException {
        return tx.one("SELECT role FROM guild_member WHERE guild_id = ? AND player_id = ? FOR UPDATE", rs -> rs.getInt(1), guildId, playerId);
    }

    /** 前置：已锁住这一行成员。 */
    private static void addContributionTx(GuildJdbc tx, long guildId, long playerId, long delta) throws SQLException {
        if (delta > 0L) {
            tx.update("UPDATE guild_member SET contribution_balance = contribution_balance + ?, contribution_total = contribution_total + ? WHERE guild_id = ? AND player_id = ?",
                    delta, delta, guildId, playerId);
        }
    }

    private static int usedDailyCount(GuildJdbc db, long ownerId, GuildDailyCounterKind kind, int dayKey) throws SQLException {
        Integer used = db.one("SELECT used_count FROM guild_daily_counter WHERE player_id = ? AND counter_kind = ? AND ref_id = ? AND period_key = ?",
                rs -> rs.getInt(1), ownerId, kind.getNumber(), DAILY_COUNTER_REF, dayKey);
        return used == null ? 0 : used;
    }

    /** 占一次当日次数；满了返回 false。前置：写者已在 guild 行（公费发单）或 seq 行（领赏）上串行，所以首插不会撞主键。 */
    private static boolean takeDailyCountTx(GuildJdbc tx, long ownerId, GuildDailyCounterKind kind, int dayKey, int limit, long nowMs)
            throws SQLException {
        String key = " WHERE player_id = ? AND counter_kind = ? AND ref_id = ? AND period_key = ?";
        Integer used = tx.one("SELECT used_count FROM guild_daily_counter" + key + " FOR UPDATE", rs -> rs.getInt(1),
                ownerId, kind.getNumber(), DAILY_COUNTER_REF, dayKey);
        if ((used == null ? 0 : used) >= limit) {
            return false;
        }
        if (used == null) {
            tx.update("INSERT INTO guild_daily_counter (player_id, counter_kind, ref_id, period_key, used_count, updated_ms) VALUES (?, ?, ?, ?, 1, ?)",
                    ownerId, kind.getNumber(), DAILY_COUNTER_REF, dayKey, nowMs);
        } else {
            tx.update("UPDATE guild_daily_counter SET used_count = used_count + 1, updated_ms = ?" + key, nowMs, ownerId, kind.getNumber(),
                    DAILY_COUNTER_REF, dayKey);
        }
        return true;
    }

    private record Seq(int stream, long next, long epoch) {
    }

    private static Seq lockSeqTx(GuildJdbc tx, long playerId, int stream, long nowMs) throws SQLException {
        String lock = "SELECT next_seq, epoch FROM guild_player_op_seq WHERE player_id = ? AND stream = ? FOR UPDATE";
        GuildJdbc.RowMapper<Seq> mapper = rs -> new Seq(stream, rs.getLong(1), rs.getLong(2));
        Seq seq = tx.one(lock, mapper, playerId, stream);
        if (seq == null) {
            tx.update("INSERT IGNORE INTO guild_player_op_seq (player_id, stream, next_seq, epoch, updated_ms) VALUES (?, ?, 1, ?, ?)",
                    playerId, stream, Math.max(1L, nowMs), nowMs);
            seq = tx.one(lock, mapper, playerId, stream);
        }
        if (seq == null || seq.epoch() == 0L) {
            throw new IllegalStateException("guild_player_op_seq row is missing or has epoch 0 player=" + Long.toUnsignedString(playerId));
        }
        return seq;
    }

    private static AssetOp insertCreditTx(GuildJdbc tx, Seq seq, long playerId, long guildId, long opId, GuildAssetOpKind kind, int txType,
                                          AssetBundle bundle, int refId, int refCount, int periodKey, Lease lease, long nowMs) throws SQLException {
        return insertOpTx(tx, seq, playerId, guildId, opId, kind, txType, bundle, refId, refCount, periodKey, 0L, lease, nowMs);
    }

    /** 分 seq 并插 PENDING 指令行；本纪元未决已满（条数或跨度）返回 null，seq 不前进。 */
    private static AssetOp insertOpTx(GuildJdbc tx, Seq seq, long playerId, long guildId, long opId, GuildAssetOpKind kind, int txType,
                                      AssetBundle bundle, int refId, int refCount, int periodKey, long deadlineMs, Lease lease, long nowMs)
            throws SQLException {
        List<Long> pending = tx.ids("SELECT seq FROM guild_asset_op WHERE player_id = ? AND stream = ? AND stream_epoch = ? AND status = ? ORDER BY seq LIMIT ?",
                playerId, seq.stream(), seq.epoch(), GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING_VALUE, GuildLimits.ASSET_OP_MAX_PENDING + 1);
        if (pending.size() >= GuildLimits.ASSET_OP_MAX_PENDING
                || (!pending.isEmpty() && seq.next() - pending.getFirst() >= GuildLimits.ASSET_OP_MAX_SPAN)) {
            return null;
        }
        tx.updateExactlyOne("advance asset op sequence", "UPDATE guild_player_op_seq SET next_seq = next_seq + 1, updated_ms = ? WHERE player_id = ? AND stream = ?",
                nowMs, playerId, seq.stream());
        tx.update(AssetOpColumns.INSERT, AssetOpColumns.insertArgs(GuildAssetOpRow.newBuilder()
                .setOpId(opId)
                .setPlayerId(playerId)
                .setStream(seq.stream())
                .setSeq(seq.next())
                .setGuildId(guildId)
                .setKind(kind)
                .setStatus(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING)
                .setNextAttemptMs(lease.untilMs())
                .setDeadlineMs(deadlineMs)
                .setPayload(bundle.toByteString())
                .setRefId(refId)
                .setRefCount(refCount)
                .setPeriodKey(periodKey)
                .setCreatedMs(nowMs)
                .setUpdatedMs(nowMs)
                .setLeaseUntilMs(lease.untilMs())
                .setLeaseToken(lease.token())
                .setTxType(txType)
                .setStreamEpoch(seq.epoch())
                .build()));
        return new AssetOp(opId, playerId, seq.stream(), seq.next(), seq.epoch(), opId, txType, bundle, 0, deadlineMs, lease.token(), 0);
    }

    // ================================================================ 宿敌约战（一个帮同时至多一封没结束的战书；两列各查一次再合并）

    private static String feudOfGuild(String columns, String tail) {
        return "(SELECT " + columns + " FROM guild_war_feud WHERE issuer_guild_id = ? " + tail + ")"
                + " UNION ALL (SELECT " + columns + " FROM guild_war_feud WHERE target_guild_id = ? " + tail + ")";
    }

    /**
     * 本帮没结束的战书，顺手做懒收尾：过了应战期限的置过期；到点再过了结算宽限的定胜负。到点但还在宽限内的照样返回（endsAtMs 已过，
     * 由面板决定不显示约战条）：约战结束前打完、结果还在路上的对局还要计进比分。
     */
    public FeudLookup getActiveOrPendingFeud(long guildId, long nowMs) throws SQLException {
        return read(db -> {
            FeudRow row = db.one(feudOfGuild(FEUD_COLS, "AND status IN (1, 2) ORDER BY created_at_ms DESC LIMIT 1")
                    + " ORDER BY created_at_ms DESC LIMIT 1", GuildWarStore::readFeud, guildId, guildId);
            if (row == null) {
                return new FeudLookup(Optional.empty(), Optional.empty());
            }
            if (row.status() == FEUD_PENDING && row.acceptDeadlineMs() > 0L && nowMs >= row.acceptDeadlineMs()) {
                db.update("UPDATE guild_war_feud SET status = ?, updated_ms = ? WHERE feud_id = ? AND status = ?",
                        FEUD_EXPIRED, nowMs, row.feudId(), FEUD_PENDING);
                return new FeudLookup(Optional.empty(), Optional.empty());
            }
            if (row.status() == FEUD_ACTIVE && nowMs >= GuildWarRules.feudSettleAtMs(row.endsAtMs())) {
                long winner = GuildWarRules.resolveFeudWinner(row.issuerGuildId(), row.targetGuildId(), row.issuerWins(), row.targetWins(),
                        row.issuerMerit(), row.targetMerit());
                // 带着读到的比分收官：期间又有一局计了分就改不动，留给下一次读重算胜负。
                int finished = db.update("UPDATE guild_war_feud SET status = ?, winner_guild_id = ?, updated_ms = ? WHERE feud_id = ? AND status = ? AND issuer_wins = ? AND target_wins = ? AND issuer_merit = ? AND target_merit = ?",
                        FEUD_FINISHED, winner, nowMs, row.feudId(), FEUD_ACTIVE, row.issuerWins(), row.targetWins(), row.issuerMerit(), row.targetMerit());
                if (finished == 0) {
                    return new FeudLookup(Optional.empty(), Optional.empty());
                }
                return new FeudLookup(Optional.empty(), Optional.of(new FeudRow(row.feudId(), row.zoneId(), row.issuerGuildId(),
                        row.issuerGuildName(), row.targetGuildId(), row.targetGuildName(), FEUD_FINISHED, row.issuerWins(), row.targetWins(),
                        row.issuerMerit(), row.targetMerit(), row.createdAtMs(), row.acceptDeadlineMs(), row.startedAtMs(), row.endsAtMs(),
                        winner, nowMs)));
            }
            return new FeudLookup(Optional.of(row), Optional.empty());
        });
    }

    public Optional<FeudRow> getFeud(long feudId) throws SQLException {
        return Optional.ofNullable(read(db -> db.one("SELECT " + FEUD_COLS + " FROM guild_war_feud WHERE feud_id = ?", GuildWarStore::readFeud, feudId)));
    }

    public Optional<FeudRow> getLastFinishedFeud(long guildId) throws SQLException {
        return Optional.ofNullable(read(db -> db.one(feudOfGuild(FEUD_COLS, "AND status = 3 ORDER BY created_at_ms DESC LIMIT 1")
                + " ORDER BY created_at_ms DESC LIMIT 1", GuildWarStore::readFeud, guildId, guildId)));
    }

    /** 本帮下战书的冷却截止（0 = 没在冷却）：窗口内发过、且没被拒绝 / 没过期的战书才算。 */
    public long feudCooldownEndsAt(long issuerGuildId, int cooldownSec, long nowMs) throws SQLException {
        return read(db -> feudCooldown(db, issuerGuildId, cooldownSec, nowMs));
    }

    private static long feudCooldown(GuildJdbc db, long issuerGuildId, int cooldownSec, long nowMs) throws SQLException {
        long windowMs = cooldownSec * 1000L;
        Long last = db.one("SELECT created_at_ms FROM guild_war_feud WHERE issuer_guild_id = ? AND status IN (1, 2, 3) AND created_at_ms > ? ORDER BY created_at_ms DESC LIMIT 1",
                rs -> rs.getLong(1), issuerGuildId, nowMs - windowMs);
        return last == null ? 0L : last + windowMs;
    }

    /**
     * 下战书。「两帮都没有没结束的战书」是先查再插：锁不存在的行等于没锁，所以先按 guild_id 升序锁两方的帮会行，查重、冷却与插入都在锁内。
     * 两帮到点该收官的旧约由调用方先用 {@link #getActiveOrPendingFeud} 了结并播报，这里只管查重。
     */
    public FeudRow issueFeud(FeudRow rec, int cooldownSec, long nowMs) throws SQLException {
        return inTx((tx, c) -> {
            boolean issuerFirst = Long.compareUnsigned(rec.issuerGuildId(), rec.targetGuildId()) <= 0;
            if (!lockGuildTx(tx, issuerFirst ? rec.issuerGuildId() : rec.targetGuildId())
                    || !lockGuildTx(tx, issuerFirst ? rec.targetGuildId() : rec.issuerGuildId())) {
                throw new WarRuleException("guild_gone");
            }
            for (long guildId : new long[] {rec.issuerGuildId(), rec.targetGuildId()}) {
                if (tx.exists(feudOfGuild("feud_id", "AND status IN (1, 2) LIMIT 1"), guildId, guildId)) {
                    throw new WarRuleException("feud_active");
                }
            }
            if (feudCooldown(tx, rec.issuerGuildId(), cooldownSec, nowMs) > nowMs) {
                throw new WarRuleException("feud_cooldown");
            }
            tx.update("INSERT INTO guild_war_feud (feud_id, zone_id, issuer_guild_id, issuer_guild_name, target_guild_id, target_guild_name, status, created_at_ms, accept_deadline_ms, updated_ms) VALUES (?,?,?,?,?,?,?,?,?,?)",
                    rec.feudId(), rec.zoneId(), rec.issuerGuildId(), rec.issuerGuildName(), rec.targetGuildId(), rec.targetGuildName(),
                    FEUD_PENDING, rec.createdAtMs(), rec.acceptDeadlineMs(), nowMs);
            return tx.one("SELECT " + FEUD_COLS + " FROM guild_war_feud WHERE feud_id = ?", GuildWarStore::readFeud, rec.feudId());
        });
    }

    /** 应战（只有收到战书的一方）或拒绝 / 撤回（两方都行）。过了应战期限按找不到答复，状态留给读路径收尾。 */
    public FeudRow respondFeud(long feudId, long responderGuildId, boolean accept, int durationSec, long nowMs) throws SQLException {
        return inTx((tx, c) -> {
            FeudRow row = tx.one("SELECT " + FEUD_COLS + " FROM guild_war_feud WHERE feud_id = ? FOR UPDATE", GuildWarStore::readFeud, feudId);
            boolean allowed = row != null && row.status() == FEUD_PENDING
                    && (row.acceptDeadlineMs() == 0L || nowMs < row.acceptDeadlineMs())
                    && (responderGuildId == row.targetGuildId() || (!accept && responderGuildId == row.issuerGuildId()));
            if (!allowed) {
                throw new WarRuleException("feud_not_found");
            }
            if (accept) {
                tx.update("UPDATE guild_war_feud SET status = ?, started_at_ms = ?, ends_at_ms = ?, updated_ms = ? WHERE feud_id = ?",
                        FEUD_ACTIVE, nowMs, nowMs + durationSec * 1000L, nowMs, feudId);
            } else {
                tx.update("UPDATE guild_war_feud SET status = ?, updated_ms = ? WHERE feud_id = ?", FEUD_DECLINED, nowMs, feudId);
            }
            return tx.one("SELECT " + FEUD_COLS + " FROM guild_war_feud WHERE feud_id = ?", GuildWarStore::readFeud, feudId);
        });
    }

    /** 两帮之间 nowMs 那一刻正在进行的约战（结算按本局结束时刻查，宽限内晚到的结果照样查得到）。 */
    public Optional<FeudRow> getActiveFeudBetween(long guild1, long guild2, long nowMs) throws SQLException {
        String side = "(SELECT " + FEUD_COLS + " FROM guild_war_feud WHERE issuer_guild_id = ? AND target_guild_id = ? AND status = 2 AND ends_at_ms > ? LIMIT 1)";
        return Optional.ofNullable(read(db -> db.one(side + " UNION ALL " + side, GuildWarStore::readFeud,
                guild1, guild2, nowMs, guild2, guild1, nowMs)));
    }

    private static void recordFeudBattleTx(GuildJdbc tx, long feudId, long attackerGuild, long defenderGuild, boolean attackerWon,
                                           boolean defenderWon, long attackerMerit, long defenderMerit, long nowMs) throws SQLException {
        FeudRow row = tx.one("SELECT " + FEUD_COLS + " FROM guild_war_feud WHERE feud_id = ? FOR UPDATE", GuildWarStore::readFeud, feudId);
        if (row == null || row.status() != FEUD_ACTIVE || nowMs >= row.endsAtMs()) {
            throw new SettleStaleException("feud already ended");
        }
        boolean issuerAttacks = row.issuerGuildId() == attackerGuild && row.targetGuildId() == defenderGuild;
        if (!issuerAttacks && !(row.issuerGuildId() == defenderGuild && row.targetGuildId() == attackerGuild)) {
            throw new IllegalStateException("feud guilds do not match the battle guilds feud=" + Long.toUnsignedString(feudId));
        }
        boolean issuerWon = issuerAttacks ? attackerWon : defenderWon;
        boolean targetWon = issuerAttacks ? defenderWon : attackerWon;
        tx.update("UPDATE guild_war_feud SET issuer_wins = issuer_wins + ?, target_wins = target_wins + ?, issuer_merit = issuer_merit + ?, target_merit = target_merit + ?, updated_ms = ? WHERE feud_id = ?",
                issuerWon ? 1 : 0, targetWon ? 1 : 0, issuerAttacks ? attackerMerit : defenderMerit, issuerAttacks ? defenderMerit : attackerMerit,
                nowMs, feudId);
    }

    // ================================================================ 挂在退帮 / 解散 / 注销事务里的收尾

    /** 退帮 / 踢人 / 注销同事务删守旗阵槽位（调用方已持本帮 guild 行锁）。 */
    public static void cleanupGarrisonTx(GuildJdbc tx, long guildId, List<Long> playerIds) throws SQLException {
        for (long playerId : playerIds) {
            deleteGarrisonTx(tx, guildId, playerId);
        }
    }

    /**
     * 解散同事务释放本帮占着的灵脉、删守旗阵、了结没打完的约战（调用方已持本帮 guild 行锁：之后普通读出的灵脉、槽位与战书就是全集）。
     * 灵脉逐行点锁、锁内复核主人仍是本帮再改：读到之后被别帮破旗夺走的那座不动。
     *
     * @return 随解散当场判给对手的那场约战的号；0 = 没有正在打的约战
     */
    public static long cleanupDisbandTx(GuildJdbc tx, long guildId, long nowMs) throws SQLException {
        List<int[]> owned = tx.list("SELECT zone_id, leyline_id FROM guild_war_leyline WHERE owner_guild_id = ? ORDER BY zone_id, leyline_id",
                rs -> new int[] {rs.getInt(1), rs.getInt(2)}, guildId);
        for (int[] key : owned) {
            Long owner = tx.one("SELECT owner_guild_id FROM guild_war_leyline WHERE zone_id = ? AND leyline_id = ? FOR UPDATE",
                    rs -> rs.getLong(1), key[0], key[1]);
            if (owner != null && owner == guildId) {
                tx.update("UPDATE guild_war_leyline SET owner_guild_id = 0, shield_until_ms = 0, updated_ms = ? WHERE zone_id = ? AND leyline_id = ?",
                        nowMs, key[0], key[1]);
            }
        }
        for (int slot : tx.list("SELECT slot_index FROM guild_war_garrison WHERE guild_id = ? ORDER BY slot_index", rs -> rs.getInt(1), guildId)) {
            tx.update("DELETE FROM guild_war_garrison WHERE guild_id = ? AND slot_index = ?", guildId, slot);
        }
        return closeFeudsOfDisbandedGuildTx(tx, guildId, nowMs);
    }

    /**
     * 没应的战书作废；正在打的当场收官判对手胜，不让对手占着「已有约战」等到点。已经到点、还在结算宽限里的不动：比分可能还有晚到的一局，
     * 由对手那边的读照常定胜负。
     */
    private static long closeFeudsOfDisbandedGuildTx(GuildJdbc tx, long guildId, long nowMs) throws SQLException {
        long forfeited = 0L;
        for (long feudId : tx.ids(feudOfGuild("feud_id", "AND status IN (1, 2)") + " ORDER BY feud_id", guildId, guildId)) {
            FeudRow feud = tx.one("SELECT " + FEUD_COLS + " FROM guild_war_feud WHERE feud_id = ? FOR UPDATE", GuildWarStore::readFeud, feudId);
            if (feud != null && feud.status() == FEUD_PENDING) {
                tx.update("UPDATE guild_war_feud SET status = ?, updated_ms = ? WHERE feud_id = ?", FEUD_EXPIRED, nowMs, feudId);
            } else if (feud != null && feud.status() == FEUD_ACTIVE && nowMs < feud.endsAtMs()) {
                tx.update("UPDATE guild_war_feud SET status = ?, ends_at_ms = ?, winner_guild_id = ?, updated_ms = ? WHERE feud_id = ?",
                        FEUD_FINISHED, nowMs, guildId == feud.issuerGuildId() ? feud.targetGuildId() : feud.issuerGuildId(), nowMs, feudId);
                forfeited = feudId;
            }
        }
        return forfeited;
    }

    // ================================================================ 行映射

    private static LeylineRow readLeyline(ResultSet rs) throws SQLException {
        return new LeylineRow(rs.getInt(1), rs.getInt(2), rs.getLong(3), rs.getInt(4), rs.getLong(5), rs.getLong(6), rs.getLong(7),
                rs.getLong(8), rs.getLong(9));
    }

    private static PlayerStateRow readPlayerState(ResultSet rs) throws SQLException {
        return new PlayerStateRow(rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getLong(4), rs.getInt(5), rs.getLong(6), rs.getInt(7),
                rs.getInt(8), rs.getLong(9), rs.getInt(10), rs.getLong(11), rs.getInt(12), rs.getInt(13), rs.getLong(14), rs.getLong(15),
                rs.getLong(16), rs.getLong(17));
    }

    private static GarrisonRow readGarrison(ResultSet rs, byte[] snapshot) throws SQLException {
        return new GarrisonRow(rs.getLong(1), rs.getInt(2), rs.getLong(3), rs.getString(4), rs.getInt(5), rs.getString(6), rs.getString(7),
                rs.getInt(8), snapshot, rs.getLong(9));
    }

    /** 区号折成最终区：能不能追、算不算销单都拿它和打的人此刻的最终区比。只在内存里用，不写回库。 */
    private BountyRow readBounty(ResultSet rs) throws SQLException {
        return new BountyRow(rs.getLong(1), mergedZones.get().resolveFinalZone(rs.getInt(2)), rs.getLong(3), rs.getLong(4), rs.getLong(5), rs.getLong(6), rs.getInt(7),
                rs.getLong(8), rs.getLong(9), rs.getInt(10), rs.getInt(11), rs.getInt(12), rs.getLong(13), rs.getLong(14), rs.getLong(15),
                rs.getLong(16), rs.getLong(17), rs.getLong(18), rs.getLong(19));
    }

    private static BattleRow readBattle(ResultSet rs) throws SQLException {
        return new BattleRow(rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getInt(4), rs.getLong(5), rs.getLong(6), rs.getLong(7),
                rs.getInt(8), rs.getInt(9), rs.getInt(10), rs.getInt(11), rs.getInt(12), rs.getInt(13), rs.getLong(14), rs.getLong(15),
                rs.getLong(16), rs.getInt(17), rs.getLong(18), rs.getLong(19), rs.getLong(20), rs.getLong(21), rs.getLong(22), rs.getLong(23),
                rs.getLong(24), rs.getLong(25), rs.getBytes(26), rs.getLong(27));
    }

    private static FeudRow readFeud(ResultSet rs) throws SQLException {
        return new FeudRow(rs.getLong(1), rs.getInt(2), rs.getLong(3), rs.getString(4), rs.getLong(5), rs.getString(6), rs.getInt(7),
                rs.getInt(8), rs.getInt(9), rs.getLong(10), rs.getLong(11), rs.getLong(12), rs.getLong(13), rs.getLong(14), rs.getLong(15),
                rs.getLong(16), rs.getLong(17));
    }
}
