package com.game.guild.war;

import com.game.api.proto.AssetBundle;
import com.game.common.deadline.Deadline;
import com.game.common.time.GameDay;
import com.game.guild.rules.GuildLimits;
import com.game.guild.rules.GuildRoles;
import com.game.guild.store.GuildH2;
import com.game.guild.store.GuildJdbc;
import com.game.guild.store.pb.GuildAssetOpKind;
import com.game.guild.store.pb.GuildAssetOpRow;
import com.game.guild.store.pb.GuildAssetOpStatus;
import com.game.guild.war.GuildWarRules.BannerDelta;
import com.game.guild.war.GuildWarRules.BountyFacts;
import com.game.guild.war.GuildWarRules.SideReward;
import com.game.guild.war.GuildWarStore.BattleRow;
import com.game.guild.war.GuildWarStore.BountyDraft;
import com.game.guild.war.GuildWarStore.BountyTransfer;
import com.game.guild.war.GuildWarStore.FeudRow;
import com.game.guild.war.GuildWarStore.Lease;
import com.game.guild.war.GuildWarStore.LeylineRow;
import com.game.guild.war.GuildWarStore.PlayerCredit;
import com.game.guild.war.GuildWarStore.PlayerStance;
import com.game.guild.war.GuildWarStore.PlayerStateBasis;
import com.game.guild.war.GuildWarStore.PostBountyResult;
import com.game.guild.war.GuildWarStore.SettleInput;
import com.game.guild.war.GuildWarStore.SettleResult;
import com.game.guild.war.GuildWarStore.SettleRules;
import com.game.guild.war.GuildWarStore.SideTotals;
import com.game.proto.TransactionType;
import com.game.proto.eBattleOutcome;
import com.game.proto.guild.GuildWarBattleKind;
import com.game.proto.guild.GuildWarBountyTier;
import com.google.protobuf.InvalidProtocolBufferException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 帮战用例的库与造数：真仓储跑在 {@link GuildH2} 上。开头就有同在 1 区的两个帮：{@link #GUILD_A}（帮主 101、成员 102）与
 * {@link #GUILD_B}（帮主 201、成员 202），资金都是 0。
 */
final class GuildWarH2 implements AutoCloseable {

    static final long NOW = GuildH2.NOW;
    static final long HOUR_MS = 3_600_000L;
    static final int ZONE = 1;
    static final long GUILD_A = 1001L;
    static final long GUILD_B = 1002L;
    static final int WEEK = GameDay.weekKey(NOW);
    static final int DAY = GameDay.dayKey(NOW);
    static final long ESCROW_SILVER = 4_500L;

    final GuildH2 db = new GuildH2();
    final GuildWarStore store = new GuildWarStore(db.source).withRoleFence(GuildWarStore.RoleFence.PLAYER_TABLE);
    private long lastOpId = 900_000L;

    GuildWarH2() {
        db.guild(GUILD_A, ZONE, 101);
        db.member(GUILD_A, 102, GuildRoles.MEMBER, 0, NOW);
        db.guild(GUILD_B, ZONE, 201);
        db.member(GUILD_B, 202, GuildRoles.MEMBER, 0, NOW);
    }

    @Override
    public void close() throws SQLException {
        db.close();
    }

    long nextOpId() {
        return ++lastOpId;
    }

    static AssetBundle silver(long amount) {
        return GuildWarService.buildRewardBundle(amount, 0, 0, 0, 0);
    }

    static Lease lease(long nowMs) {
        return new Lease(nowMs + 10_000L, 7L);
    }

    @FunctionalInterface
    interface TxWork<T> {
        T run(GuildJdbc tx) throws SQLException;
    }

    /** 仿照退帮、解散的事务去调挂在里面的帮战收尾。 */
    <T> T inTx(TxWork<T> work) throws SQLException {
        try (Connection c = db.source.getConnection()) {
            c.setAutoCommit(false);
            T result = work.run(new GuildJdbc(c, Deadline.after(10_000), 5));
            c.commit();
            return result;
        }
    }

    // ================================================================ 造数

    void setFunds(long guildId, long funds) {
        db.update("UPDATE guild SET funds = ? WHERE guild_id = ?", funds, guildId);
    }

    /** 过户挂牌中：入账要先记着。 */
    void freeze(long playerId) {
        db.update("UPDATE player SET trade_listing_id = 9 WHERE player_id = ?", playerId);
    }

    void deleteRole(long playerId) {
        db.update("DELETE FROM player WHERE player_id = ?", playerId);
    }

    /** 某帮从 NOW 起占着一座灵脉。 */
    void occupy(int leylineId, long guildId, int bannerHp) throws SQLException {
        store.ensureZoneLeylines(ZONE, NOW);
        db.update("UPDATE guild_war_leyline SET owner_guild_id = ?, banner_hp = ?, captured_at_ms = ?, last_dividend_at_ms = ? WHERE zone_id = ? AND leyline_id = ?",
                guildId, bannerHp, NOW, NOW, ZONE, leylineId);
    }

    /** 一行还没人写过的个人态，本周战功为 merit。 */
    void weeklyMerit(long playerId, long merit) {
        db.update("INSERT INTO guild_war_player_state(player_id, zone_id, week_key, weekly_merit) VALUES (?, ?, ?, ?)", playerId, ZONE, WEEK, merit);
    }

    /** 某人这条流的未决指令堆到上限：再来一条就插不进去。 */
    void fillWindow(long playerId, int stream) {
        db.update("INSERT INTO guild_player_op_seq(player_id, stream, next_seq, epoch, updated_ms) VALUES (?, ?, ?, ?, ?)",
                playerId, stream, GuildLimits.ASSET_OP_MAX_PENDING + 1, NOW, NOW);
        for (int seq = 1; seq <= GuildLimits.ASSET_OP_MAX_PENDING; seq++) {
            db.op(GuildAssetOpRow.newBuilder().setOpId(nextOpId()).setPlayerId(playerId).setStream(stream).setSeq(seq).setGuildId(GUILD_A)
                    .setKind(GuildAssetOpKind.GUILD_ASSET_OP_KIND_WAR_REWARD).setStatus(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING)
                    .setPayload(silver(1).toByteString()).setTxType(TransactionType.TX_GUILD_WAR_REWARD_VALUE)
                    .setStreamEpoch(NOW).setCreatedMs(NOW).setUpdatedMs(NOW).build());
        }
    }

    void clearWindow(long playerId) {
        db.update("DELETE FROM guild_asset_op WHERE player_id = ?", playerId);
    }

    /** 发一张全区可接的追杀令；发布人是受害者本人，不看职位。 */
    PostBountyResult postBounty(long bountyId, GuildWarBountyTier tier, long issuerId, long targetId, long nowMs) throws SQLException {
        return postBounty(bountyId, tier, issuerId, targetId, false, nowMs);
    }

    PostBountyResult postBounty(long bountyId, GuildWarBountyTier tier, long issuerId, long targetId, boolean needOfficer, long nowMs)
            throws SQLException {
        var spec = GuildWarRules.resolveBountyTier(null, tier).orElseThrow();
        return store.postBounty(new BountyDraft(bountyId, ZONE, issuerId, GUILD_A, targetId, GUILD_B, tier, spec, true, needOfficer),
                GameDay.weekKey(nowMs), GameDay.dayKey(nowMs), 2, 86_400, nowMs, nextOpId(), silver(spec.costSilver()), lease(nowMs));
    }

    /** 一张扣款已到账、正在追杀中的银两追杀令。 */
    void activeBounty(long bountyId, long issuerId, long targetId) throws SQLException {
        postBounty(bountyId, GuildWarBountyTier.GUILD_WAR_BOUNTY_TIER_NORMAL_SILVER, issuerId, targetId, NOW);
        db.update("UPDATE guild_war_bounty SET status = 2 WHERE bounty_id = ?", bountyId);
    }

    FeudRow issueFeud(long feudId, long issuerGuildId, long targetGuildId, long nowMs) throws SQLException {
        return store.issueFeud(new FeudRow(feudId, ZONE, issuerGuildId, "guild-" + issuerGuildId, targetGuildId, "guild-" + targetGuildId, 1,
                0, 0, 0L, 0L, nowMs, nowMs + 900_000L, 0L, 0L, 0L, nowMs), GuildWarRules.DEFAULT_FEUD_COOLDOWN_SEC, nowMs);
    }

    /** GUILD_A 约战 GUILD_B，当场应战；返回到点时刻。 */
    long startFeud(long feudId) throws SQLException {
        issueFeud(feudId, GUILD_A, GUILD_B, NOW);
        return store.respondFeud(feudId, GUILD_B, true, GuildWarRules.DEFAULT_FEUD_DURATION_SEC, NOW).endsAtMs();
    }

    // ================================================================ 查看

    long funds(long guildId) {
        return db.number("SELECT funds FROM guild WHERE guild_id = ?", guildId);
    }

    long contribution(long guildId, long playerId) {
        return db.number("SELECT contribution_balance FROM guild_member WHERE guild_id = ? AND player_id = ?", guildId, playerId);
    }

    LeylineRow leyline(int leylineId) throws SQLException {
        return store.ensureZoneLeylines(ZONE, NOW).stream().filter(row -> row.leylineId() == leylineId).findFirst().orElseThrow();
    }

    static long silverOf(AssetBundle bundle) {
        return bundle.getCurrenciesCount() == 0 ? 0 : bundle.getCurrencies(0).getAmount();
    }

    /** 一条指令里装的银两。 */
    long silverOfOp(long opId) throws InvalidProtocolBufferException {
        return silverOf(AssetBundle.parseFrom(db.op(opId).getPayload()));
    }

    // ================================================================ 对局

    Fight fight(long battleId) {
        return new Fight(battleId);
    }

    /** hunter 去追 target 的一局，挂着这张追杀令。 */
    Fight hunt(long battleId, long bountyId, long hunter, long target, eBattleOutcome outcome) {
        Fight fight = new Fight(battleId);
        fight.kind = GuildWarBattleKind.GUILD_WAR_BATTLE_KIND_BOUNTY_HUNT;
        fight.bountyId = bountyId;
        fight.attackers = List.of(hunter);
        fight.defenders = List.of(target);
        fight.outcome = outcome;
        return fight;
    }

    /** 一局的结算入参，像服务层那样现读现算。默认 101 打 201、攻方赢、奖励全额、不动灵脉、没有追杀令。 */
    final class Fight {
        private static final SideReward WIN = new SideReward(80, 3_000, 400, 30);
        private static final SideReward LOSS = new SideReward(35, 1_200, 150, 12);

        private final long battleId;
        GuildWarBattleKind kind = GuildWarBattleKind.GUILD_WAR_BATTLE_KIND_PANEL_PVP;
        long endedMs = NOW;
        List<Long> attackers = List.of(101L);
        List<Long> defenders = List.of(201L);
        eBattleOutcome outcome = eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN;
        int leylineId;
        long bountyId;
        long feudId;

        private Fight(long battleId) {
            this.battleId = battleId;
        }

        SettleResult settle() throws SQLException {
            return store.settleBattle(input());
        }

        SettleInput input() throws SQLException {
            boolean attackerWon = outcome == eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN;
            boolean defenderWon = outcome == eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN;
            SideReward attacker = attackerWon ? WIN : LOSS;
            SideReward defender = defenderWon ? WIN : LOSS;
            List<Long> everyone = new ArrayList<>(attackers);
            everyone.addAll(defenders);
            Map<Long, PlayerStance> stances = store.playerStances(everyone);
            List<PlayerStateBasis> bases = everyone.stream()
                    .map(id -> PlayerStateBasis.of(id, stances.getOrDefault(id, PlayerStance.DEFAULT))).toList();
            List<PlayerCredit> credits = new ArrayList<>();
            attackers.forEach(id -> credits.add(credit(id, GUILD_A, 0, attackerWon, attacker, defenders.get(0))));
            defenders.forEach(id -> credits.add(credit(id, GUILD_B, 1, defenderWon, defender, attackers.get(0))));
            BannerDelta banner = leylineId == 0 ? null : banner(attackerWon);
            GuildWarBattleSummary summary = new GuildWarBattleSummary("guild-" + GUILD_A, "guild-" + GUILD_B,
                    attackers.stream().map(id -> "p" + id).toList(), defenders.stream().map(id -> "p" + id).toList(), attackers, defenders,
                    false, false, feudId != 0, List.of());
            BattleRow row = new BattleRow(battleId, ZONE, kind.getNumber(), leylineId, bountyId, GUILD_A, GUILD_B, outcome.getNumber(), 5,
                    banner == null ? 0 : banner.hpBefore(), banner == null ? 0 : banner.hpAfter(), 0, 0, 0L, 0L, 0L, 100,
                    attacker.contribution(), attacker.silver(), attacker.guildFunds(), attacker.merit(),
                    defender.contribution(), defender.silver(), defender.guildFunds(), defender.merit(), summary.encode(), endedMs);
            BountyTransfer bounty = bountyId == 0 ? null : new BountyTransfer(new BountyFacts(kind, ZONE, GUILD_A, attackers.get(0),
                    defenders.get(0), attackerWon, defenderWon, 2, endedMs), nextOpId(), nextOpId(), GuildWarH2::silver);
            return new SettleInput(row, GameDay.weekKey(endedMs), GameDay.dayKey(endedMs), endedMs, new SettleRules(10, 60, 1_800, 5),
                    new SideTotals(attacker.guildFunds(), attacker.merit() * attackers.size()),
                    new SideTotals(defender.guildFunds(), defender.merit() * defenders.size()), banner, bases, feudId, credits, bounty,
                    lease(endedMs));
        }

        private BannerDelta banner(boolean attackerWon) throws SQLException {
            List<LeylineRow> leylines = store.ensureZoneLeylines(ZONE, endedMs);
            LeylineRow target = leylines.stream().filter(row -> row.leylineId() == leylineId).findFirst().orElseThrow();
            return GuildWarRules.applyBannerImpact(null, endedMs, target, GUILD_A, GuildWarRules.attackerOwnsOther(leylines, leylineId, GUILD_A),
                    !store.guildExists(GUILD_A), attackerWon, true, false);
        }

        private PlayerCredit credit(long playerId, long guildId, int teamIndex, boolean won, SideReward reward, long opponent) {
            return new PlayerCredit(playerId, guildId, teamIndex, won, outcome == eBattleOutcome.BATTLE_OUTCOME_DRAW, reward.contribution(),
                    reward.merit(), nextOpId(), silver(reward.silver()), opponent, false, false);
        }
    }
}
