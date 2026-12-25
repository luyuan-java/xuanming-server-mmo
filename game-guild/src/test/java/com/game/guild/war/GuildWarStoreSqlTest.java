package com.game.guild.war;

import static com.game.guild.war.GuildWarH2.DAY;
import static com.game.guild.war.GuildWarH2.GUILD_A;
import static com.game.guild.war.GuildWarH2.GUILD_B;
import static com.game.guild.war.GuildWarH2.HOUR_MS;
import static com.game.guild.war.GuildWarH2.NOW;
import static com.game.guild.war.GuildWarH2.WEEK;
import static com.game.guild.war.GuildWarH2.ZONE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;
import static org.assertj.core.api.Assertions.tuple;

import com.game.api.proto.AssetStream;
import com.game.common.deadline.Deadline;
import com.game.common.time.GameDay;
import com.game.common.zone.MergedZoneResolver;
import com.game.guild.asset.AssetOp;
import com.game.guild.asset.AssetOpStatus;
import com.game.guild.asset.DeliveryOrigin;
import com.game.guild.asset.GuildAssetStore;
import com.game.guild.asset.GuildAssetStore.OpKey;
import com.game.guild.asset.InMemoryTerminalCleanupWatermark;
import com.game.guild.asset.JdbcGuildAssetStore;
import com.game.guild.rules.GuildRoles;
import com.game.guild.store.EconomyFixtures;
import com.game.guild.store.GuildH2;
import com.game.guild.store.pb.GuildDailyCounterKind;
import com.game.guild.war.GuildWarH2.Fight;
import com.game.guild.war.GuildWarRules.DividendRule;
import com.game.guild.war.GuildWarStore.BountyHeld;
import com.game.guild.war.GuildWarStore.BountyRow;
import com.game.guild.war.GuildWarStore.DividendClaimResult;
import com.game.guild.war.GuildWarStore.ExpireBountyResult;
import com.game.guild.war.GuildWarStore.FeudLookup;
import com.game.guild.war.GuildWarStore.FeudRow;
import com.game.guild.war.GuildWarStore.GarrisonRegistration;
import com.game.guild.war.GuildWarStore.GarrisonRow;
import com.game.guild.war.GuildWarStore.LeylineRow;
import com.game.guild.war.GuildWarStore.MilestoneClaimResult;
import com.game.guild.war.GuildWarStore.PlayerStateRow;
import com.game.guild.war.GuildWarStore.PostBountyResult;
import com.game.guild.war.GuildWarStore.SettleInput;
import com.game.guild.war.GuildWarStore.SettleResult;
import com.game.guild.war.GuildWarStore.SettleStaleException;
import com.game.guild.war.GuildWarStore.WarRuleException;
import com.game.guild.war.GuildWarStore.WeeklyProgressRow;
import com.game.proto.TransactionType;
import com.game.proto.eBattleOutcome;
import com.game.proto.guild.GuildWarBountyTier;
import java.sql.SQLException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * 帮战仓储的真 SQL（H2）：结算按基准复核、约战计分与收官、解散收尾、守旗阵、追杀令、分红与里程碑。
 * 锁等待与死锁、请求会话的归属核对、并发撞主键的错误码要真库才能证明。
 */
final class GuildWarStoreSqlTest {

    private static final int DEBIT = AssetStream.ASSET_STREAM_GUILD_DEBIT_VALUE;
    private static final int CREDIT = AssetStream.ASSET_STREAM_GUILD_CREDIT_VALUE;
    private static final GuildWarBountyTier SILVER_TIER = GuildWarBountyTier.GUILD_WAR_BOUNTY_TIER_NORMAL_SILVER;
    private static final GuildWarBountyTier PUBLIC_TIER = GuildWarBountyTier.GUILD_WAR_BOUNTY_TIER_GUILD_PUBLIC;
    private static final eBattleOutcome ATTACKER_WINS = eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN;
    private static final eBattleOutcome DEFENDER_WINS = eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN;
    private static final DividendRule DIVIDEND = new DividendRule(HOUR_MS, 24, 12, 15);

    private final GuildWarH2 war = new GuildWarH2();
    private final GuildWarStore store = war.store;

    @AfterEach
    void close() throws SQLException {
        war.close();
    }

    private static void assertRefused(String code, ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(WarRuleException.class, e -> assertThat(e.code).isEqualTo(code));
    }

    private PlayerStateRow stateOf(long playerId) throws SQLException {
        return store.getOrDefaultPlayerState(playerId, ZONE, WEEK);
    }

    private BountyRow bounty(long bountyId) throws SQLException {
        return store.getBounty(bountyId).orElseThrow();
    }

    private static AssetOp opOf(SettleResult result, long playerId, int txType) {
        return result.createdOps().stream().filter(op -> op.playerId() == playerId && op.txType() == txType).findFirst().orElseThrow();
    }

    // ================================================================ 结算

    @Test
    void 一局落定_资金帮贡战功赏银宿敌首胜一次记全_重复投递什么都不再记() throws SQLException {
        Fight fight = war.fight(7001);
        fight.attackers = List.of(101L, 102L);
        SettleInput input = fight.input();

        SettleResult result = store.settleBattle(input);

        assertThat(result.settled()).isTrue();
        assertThat(result.createdOps()).extracting(AssetOp::playerId).containsExactly(101L, 102L, 201L);
        assertThat(result.grownStreaks()).containsOnly(entry(101L, 1), entry(102L, 1));
        assertThat(war.funds(GUILD_A)).isEqualTo(400);
        assertThat(war.funds(GUILD_B)).isEqualTo(150);
        assertThat(war.contribution(GUILD_A, 102)).isEqualTo(80);
        assertThat(war.contribution(GUILD_B, 201)).isEqualTo(35);
        WeeklyProgressRow progress = store.getOrDefaultWeeklyProgress(GUILD_A, WEEK);
        assertThat(progress.guildMerit()).isEqualTo(60);
        assertThat(List.of(progress.mvp1PlayerId(), progress.mvp2PlayerId())).containsExactly(101L, 102L);
        WeeklyProgressRow firstWin = store.getOrDefaultWeeklyProgress(GUILD_A, 0);
        assertThat(List.of(firstWin.firstWinPlayer1Id(), firstWin.firstWinPlayer2Id(), firstWin.firstWinAtMs())).containsExactly(101L, 102L, NOW);
        assertThat(store.getOrDefaultWeeklyProgress(GUILD_B, 0).firstWinAtMs()).as("输的一方没有首胜").isZero();
        PlayerStateRow loser = stateOf(201);
        assertThat(loser.weeklyMerit()).isEqualTo(12);
        assertThat(loser.protectUntilMs()).isEqualTo(NOW + 10_000);
        assertThat(loser.peaceReadyAtMs()).isEqualTo(NOW + 60_000);
        assertThat(war.db.number("SELECT clash_count FROM guild_war_rivalry")).isEqualTo(1);

        assertThat(store.settleBattle(input).settled()).isFalse();
        assertThat(war.funds(GUILD_A)).isEqualTo(400);
        assertThat(war.db.count("guild_asset_op")).isEqualTo(3);
        assertThat(war.db.number("SELECT clash_count FROM guild_war_rivalry")).isEqualTo(1);
    }

    @Test
    void 参战者的个人态被另一局先改了_整笔回滚_重读之后照常入账() throws SQLException {
        SettleInput stale = war.fight(7001).input();
        war.fight(7002).settle();
        long funds = war.funds(GUILD_A);

        assertThatThrownBy(() -> store.settleBattle(stale)).isInstanceOf(SettleStaleException.class);
        assertThat(war.funds(GUILD_A)).isEqualTo(funds);
        assertThat(war.db.count("guild_asset_op")).isEqualTo(2);
        assertThat(store.getBattle(7001)).isEmpty();

        assertThat(war.fight(7001).settle().settled()).isTrue();
        assertThat(war.funds(GUILD_A)).isEqualTo(funds * 2);
    }

    @Test
    void 旗势在算完之后又被别局打掉一截_重算才落库() throws SQLException {
        war.occupy(2, GUILD_B, 600);
        Fight fight = war.fight(7001);
        fight.leylineId = 2;
        SettleInput stale = fight.input();
        war.db.update("UPDATE guild_war_leyline SET banner_hp = 550 WHERE zone_id = ? AND leyline_id = 2", ZONE);

        assertThatThrownBy(() -> store.settleBattle(stale)).isInstanceOf(SettleStaleException.class);
        assertThat(war.leyline(2).bannerHp()).isEqualTo(550);
        fight.settle();
        assertThat(war.leyline(2).bannerHp()).isEqualTo(550 - GuildWarRules.DEFAULT_LEYLINE_PVP_DAMAGE);
    }

    @Test
    void 破旗易主_插旗上盾_分红从占下那一刻算起_已占别座的只能打回无主() throws SQLException {
        war.occupy(2, GUILD_B, 100);
        Fight breaking = war.fight(7001);
        breaking.leylineId = 2;
        breaking.endedMs = NOW + 5_000;
        breaking.settle();
        LeylineRow taken = war.leyline(2);
        assertThat(taken.ownerGuildId()).isEqualTo(GUILD_A);
        assertThat(taken.bannerHp()).isEqualTo(GuildWarRules.DEFAULT_LEYLINE_CAPTURE_INIT_HP);
        assertThat(taken.shieldUntilMs()).isEqualTo(NOW + 5_000 + GuildWarRules.DEFAULT_LEYLINE_SHIELD_SEC * 1000L);
        assertThat(taken.capturedAtMs()).isEqualTo(NOW + 5_000);
        assertThat(taken.lastDividendAtMs()).isEqualTo(NOW + 5_000);

        war.occupy(1, GUILD_B, 100);
        Fight second = war.fight(7002);
        second.leylineId = 1;
        second.settle();
        assertThat(war.leyline(1).ownerGuildId()).as("一个帮至多占一座").isZero();
        assertThat(war.leyline(1).shieldUntilMs()).isZero();
        assertThat(war.leyline(2).ownerGuildId()).isEqualTo(GUILD_A);
    }

    @Test
    void 算完旗势之后攻方帮解散_重算才落库_旗不插在没有的帮名下() throws SQLException {
        war.occupy(2, GUILD_B, 100);
        Fight fight = war.fight(7001);
        fight.leylineId = 2;
        SettleInput stale = fight.input();
        war.db.update("DELETE FROM guild WHERE guild_id = ?", GUILD_A);

        assertThatThrownBy(() -> store.settleBattle(stale)).isInstanceOf(SettleStaleException.class);
        fight.settle();
        assertThat(war.leyline(2).ownerGuildId()).isZero();
    }

    @Test
    void 上周打完这周才结算_战功只进上周的帮会进度_不清这周的宝箱与分红次数() throws SQLException {
        war.db.update("INSERT INTO guild_war_player_state(player_id, zone_id, week_key, weekly_merit, milestone_claimed_mask, dividend_claimed_count) VALUES (101, ?, ?, 50, 1, 2)",
                ZONE, WEEK);
        Fight late = war.fight(7001);
        late.endedMs = NOW - 7 * 24 * HOUR_MS;
        late.settle();
        PlayerStateRow state = stateOf(101);
        assertThat(List.of(state.weekKey(), state.milestoneClaimedMask(), state.dividendClaimedCount())).containsExactly(WEEK, 1, 2);
        assertThat(state.weeklyMerit()).isEqualTo(50);
        assertThat(store.getOrDefaultWeeklyProgress(GUILD_A, GameDay.weekKey(late.endedMs)).guildMerit()).isEqualTo(30);
        assertThat(store.getOrDefaultWeeklyProgress(GUILD_A, WEEK).guildMerit()).isZero();
    }

    @Test
    void 先打完的一局后结算_保护期免战冷却与分红时钟都不往回拨() throws SQLException {
        war.occupy(2, GUILD_B, 100);
        Fight later = war.fight(7001);
        later.endedMs = NOW + 60_000;
        later.settle();
        Fight earlier = war.fight(7002);
        earlier.leylineId = 2;
        earlier.endedMs = NOW - 1_000;
        earlier.settle();

        PlayerStateRow state = stateOf(101);
        assertThat(state.protectUntilMs()).isEqualTo(NOW + 70_000);
        assertThat(state.peaceReadyAtMs()).isEqualTo(NOW + 120_000);
        assertThat(war.leyline(2).ownerGuildId()).isEqualTo(GUILD_A);
        assertThat(war.leyline(2).lastDividendAtMs()).as("给原主人算过的那一段不再给新主人").isEqualTo(NOW);
    }

    @Test
    void 一个写事务只借一条连接_各表按全局锁序碰() throws SQLException {
        war.activeBounty(601, 102, 201);
        assertThat(lockedTables(() -> war.postBounty(602, SILVER_TIER, 101, 202, NOW))).containsExactly("player", "guild_member",
                "guild_player_op_seq", "guild_asset_op", "guild_war_player_state", "guild_war_bounty", "guild_war_rivalry");

        war.occupy(2, GUILD_B, 600);
        war.startFeud(8001);
        war.freeze(201);
        Fight everything = war.hunt(7001, 601, 101, 201, ATTACKER_WINS);
        everything.leylineId = 2;
        everything.feudId = 8001;
        SettleInput input = everything.input();
        assertThat(lockedTables(() -> store.settleBattle(input))).containsExactly("player", "guild", "guild_member", "guild_player_op_seq",
                "guild_asset_op", "guild_daily_counter", "guild_war_leyline", "guild_war_weekly_progress", "guild_war_player_state",
                "guild_war_bounty", "guild_war_battle", "guild_war_rivalry", "guild_war_feud", "guild_war_credit_owed");
    }

    /** 这一步加锁或写过的表，按头一次碰到的先后；它必须只用一条连接（事务里再借一条，池子满时会等死自己）。 */
    private Set<String> lockedTables(ThrowingCallable step) {
        war.db.statements.clear();
        assertThatCode(step).doesNotThrowAnyException();
        assertThat(Collections.frequency(war.db.statements, GuildH2.BORROWED)).isEqualTo(1);
        Pattern table = Pattern.compile("(?:FROM|INTO|UPDATE) (\\w+)");
        return war.db.statements.stream().filter(sql -> !sql.startsWith("SELECT") || sql.endsWith("FOR UPDATE")).map(table::matcher)
                .filter(Matcher::find).map(found -> found.group(1)).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    // ================================================================ 约战

    @Test
    void 约战计分_到点前打完的晚到也算_过了宽限才收官且只收一次_之后不再按约战结() throws SQLException {
        long endsAt = war.startFeud(8001);
        Fight during = war.fight(7001);
        during.feudId = 8001;
        during.settle();

        FeudLookup grace = store.getActiveOrPendingFeud(GUILD_A, endsAt + 1);
        assertThat(grace.activeOrPending()).as("宽限内还没收官").isPresent();
        assertThat(grace.justFinished()).isEmpty();
        Fight late = war.fight(7002);
        late.endedMs = endsAt - 1;
        late.feudId = store.getActiveFeudBetween(GUILD_B, GUILD_A, late.endedMs).orElseThrow().feudId();
        late.settle();

        long settleAt = GuildWarRules.feudSettleAtMs(endsAt);
        FeudRow finished = store.getActiveOrPendingFeud(GUILD_B, settleAt).justFinished().orElseThrow();
        assertThat(finished.issuerWins()).isEqualTo(2);
        assertThat(finished.targetWins()).isZero();
        assertThat(finished.issuerMerit()).isEqualTo(60);
        assertThat(finished.winnerGuildId()).isEqualTo(GUILD_A);
        assertThat(store.getActiveOrPendingFeud(GUILD_A, settleAt).justFinished()).as("收官只有一次读到").isEmpty();
        assertThat(store.getLastFinishedFeud(GUILD_A)).map(FeudRow::winnerGuildId).contains(GUILD_A);

        Fight tooLate = war.fight(7003);
        tooLate.endedMs = endsAt - 1;
        tooLate.feudId = 8001;
        assertThatThrownBy(tooLate::settle).isInstanceOf(SettleStaleException.class);
    }

    @Test
    void 没人应的战书过期作废_不占冷却_只有收书的一方能应() throws SQLException {
        war.issueFeud(8001, GUILD_A, GUILD_B, NOW);
        assertRefused("feud_active", () -> war.issueFeud(8002, GUILD_B, GUILD_A, NOW + 1));
        assertRefused("feud_not_found", () -> store.respondFeud(8001, GUILD_A, true, 7_200, NOW + 1));
        assertRefused("feud_not_found", () -> store.respondFeud(8001, GUILD_B, true, 7_200, NOW + 900_000));
        assertThat(store.getActiveOrPendingFeud(GUILD_B, NOW + 900_000).activeOrPending()).isEmpty();
        assertThat(store.feudCooldownEndsAt(GUILD_A, 86_400, NOW + 900_000)).isZero();
        assertThat(war.issueFeud(8003, GUILD_A, GUILD_B, NOW + 900_001).feudId()).isEqualTo(8003);
        store.respondFeud(8003, GUILD_B, true, 7_200, NOW + 900_002);
        assertThat(store.feudCooldownEndsAt(GUILD_A, 86_400, NOW + 900_003)).isEqualTo(NOW + 900_001 + 86_400_000L);
    }

    @Test
    void 两帮同时互下战书_只成一封() throws Exception {
        CyclicBarrier together = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> ours = pool.submit(() -> issueTogether(together, 8001, GUILD_A, GUILD_B));
            Future<String> theirs = pool.submit(() -> issueTogether(together, 8002, GUILD_B, GUILD_A));
            assertThat(List.of(ours.get(30, TimeUnit.SECONDS), theirs.get(30, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("issued", "feud_active");
        } finally {
            pool.shutdownNow();
        }
        assertThat(war.db.count("guild_war_feud")).isEqualTo(1);
    }

    private String issueTogether(CyclicBarrier together, long feudId, long issuer, long target) throws Exception {
        together.await(10, TimeUnit.SECONDS);
        try {
            war.issueFeud(feudId, issuer, target, NOW);
            return "issued";
        } catch (WarRuleException e) {
            return e.code;
        }
    }

    // ================================================================ 解散与离帮

    @Test
    void 解散_放掉占着的灵脉与守旗阵_正打的约战当场判给对手() throws SQLException {
        war.occupy(1, GUILD_B, 700);
        war.occupy(2, GUILD_A, 600);
        register(101, NOW);
        war.startFeud(8001);

        long forfeited = war.inTx(tx -> GuildWarStore.cleanupDisbandTx(tx, GUILD_A, NOW + 1_000));

        assertThat(forfeited).isEqualTo(8001);
        assertThat(war.leyline(2).ownerGuildId()).isZero();
        assertThat(war.leyline(1).ownerGuildId()).as("别帮的灵脉不动").isEqualTo(GUILD_B);
        assertThat(store.listGarrisonSlots(GUILD_A)).isEmpty();
        FeudRow feud = store.getFeud(8001).orElseThrow();
        assertThat(List.of(feud.winnerGuildId(), feud.endsAtMs())).containsExactly(GUILD_B, NOW + 1_000);
        assertThat(store.getActiveOrPendingFeud(GUILD_B, NOW + 1_001).activeOrPending()).as("对手马上能再约").isEmpty();
    }

    @Test
    void 解散时没应的战书作废_到点还在宽限里的约战不动_留给晚到的那一局() throws SQLException {
        war.issueFeud(8001, GUILD_B, GUILD_A, NOW);
        assertThat(war.<Long>inTx(tx -> GuildWarStore.cleanupDisbandTx(tx, GUILD_A, NOW + 1))).isZero();
        assertThat(store.getActiveOrPendingFeud(GUILD_B, NOW + 2).activeOrPending()).isEmpty();

        long endsAt = war.startFeud(8002);
        assertThat(war.<Long>inTx(tx -> GuildWarStore.cleanupDisbandTx(tx, GUILD_A, endsAt + 1))).isZero();
        assertThat(store.getActiveFeudBetween(GUILD_A, GUILD_B, endsAt - 1)).isPresent();
    }

    // ================================================================ 守旗阵

    private GarrisonRegistration register(long playerId, long nowMs) throws SQLException {
        return register(playerId, nowMs, 5);
    }

    private GarrisonRegistration register(long playerId, long nowMs, int maxSlots) throws SQLException {
        return store.registerGarrison(ZONE, WEEK, new GarrisonRow(GUILD_A, 0, playerId, "p" + playerId, 30, "look", "pet", 7,
                new byte[] {1, 2, 3}, nowMs), nowMs, maxSlots, 60);
    }

    private static List<Long> playersOf(List<GarrisonRow> slots) {
        return slots.stream().map(GarrisonRow::playerId).toList();
    }

    @Test
    void 守旗阵_空位从小到大占_刷新不换位_冷却跟着人走_满了与外人都不收() throws SQLException {
        assertThat(register(101, NOW).nextRefreshMs()).isEqualTo(NOW + 60_000);
        assertThat(playersOf(register(102, NOW).slots())).containsExactly(101L, 102L);
        assertRefused("garrison_cooldown", () -> register(101, NOW + 59_999));
        assertThat(playersOf(register(101, NOW + 60_000).slots())).as("刷新留在原来的槽位").containsExactly(101L, 102L);
        assertThat(store.listGarrison(GUILD_A).get(0).snapshotPayload()).containsExactly(1, 2, 3);
        war.db.member(GUILD_A, 103, GuildRoles.MEMBER, 0, NOW);
        assertRefused("garrison_full", () -> register(103, NOW, 2));
        assertRefused("not_member", () -> register(201, NOW));

        assertThat(playersOf(store.withdrawGarrison(GUILD_A, 101, 101))).containsExactly(102L);
        assertRefused("garrison_cooldown", () -> register(101, NOW + 60_001));
        assertThat(store.listGarrisonSlots(GUILD_A)).as("冷却不过，占到的槽位一起回滚").hasSize(1);
        assertThat(register(103, NOW).slots()).as("腾出来的小号先补上").extracting(GarrisonRow::slotIndex, GarrisonRow::playerId)
                .containsExactly(tuple(1, 103L), tuple(2, 102L));
    }

    @Test
    void 置顶与撤下别人要长老_置顶只在占着的槽位里轮换_踢人同事务腾出槽位() throws SQLException {
        war.db.member(GUILD_A, 103, GuildRoles.MEMBER, 0, NOW);
        register(101, NOW);
        register(102, NOW);
        register(103, NOW);
        assertRefused("rank_too_low", () -> store.promoteGarrison(GUILD_A, 102, 102));
        assertRefused("rank_too_low", () -> store.withdrawGarrison(GUILD_A, 102, 103));
        assertRefused("target_not_member", () -> store.promoteGarrison(GUILD_A, 101, 201));

        assertThat(playersOf(store.promoteGarrison(GUILD_A, 101, 103))).containsExactly(103L, 101L, 102L);
        war.inTx(tx -> {
            GuildWarStore.cleanupGarrisonTx(tx, GUILD_A, List.of(101L));
            return null;
        });
        assertThat(store.listGarrisonSlots(GUILD_A)).extracting(GarrisonRow::slotIndex).containsExactly(1, 3);
    }

    // ================================================================ 追杀令

    @Test
    void 银两档_先记扣款中_同一目标不能再挂_发不出指令时一行都不留() throws Exception {
        PostBountyResult posted = war.postBounty(601, SILVER_TIER, 101, 201, NOW);
        assertThat(posted.bounty().status()).isEqualTo(1);
        assertThat(posted.escrowOp().stream()).isEqualTo(DEBIT);
        assertThat(war.silverOfOp(posted.escrowOp().opId())).isEqualTo(5_000);
        assertThat(war.db.op(posted.escrowOp().opId()).getDeadlineMs()).isEqualTo(NOW + 60_000);
        assertThat(store.listRivals(GUILD_A, WEEK)).as("挂了追杀令就是宿敌").containsExactly(GUILD_B);
        assertRefused("bounty_active", () -> war.postBounty(602, SILVER_TIER, 102, 201, NOW + 1));

        war.fillWindow(102, DEBIT);
        assertRefused("asset_pending", () -> war.postBounty(603, SILVER_TIER, 102, 202, NOW));
        assertThat(store.getBounty(603)).isEmpty();
    }

    @Test
    void 扣款有了结论_扣到账才生效_没扣成或只扣到一部分都作废并让出名额() throws SQLException {
        GuildAssetStore assets = new JdbcGuildAssetStore(war.db.backgroundTx(), GuildAssetStore.Listener.NONE,
                new InMemoryTerminalCleanupWatermark(), false);
        long bountyId = 601;
        for (AssetOpStatus failed : List.of(AssetOpStatus.REJECTED, AssetOpStatus.ABORTED, AssetOpStatus.APPLIED_PARTIAL)) {
            AssetOp escrow = war.postBounty(bountyId, SILVER_TIER, 101, 201, NOW).escrowOp();
            assets.finalizeOp(new OpKey(escrow.opId(), 101), failed, EconomyFixtures.rejected(), NOW + 5, DeliveryOrigin.LOOP, Deadline.after(20_000));
            assertThat(List.of(bounty(bountyId).status(), (int) (bounty(bountyId).resolvedAtMs() - NOW))).as("%s", failed).containsExactly(6, 5);
            bountyId++;
        }
        AssetOp escrow = war.postBounty(bountyId, SILVER_TIER, 101, 201, NOW).escrowOp();
        assets.finalizeOp(new OpKey(escrow.opId(), 101), AssetOpStatus.APPLIED, EconomyFixtures.applied(), NOW + 5, DeliveryOrigin.LOOP, Deadline.after(20_000));
        assertThat(bounty(bountyId).status()).isEqualTo(2);
        assertThat(store.activeBountiesByTargets(List.of(201L), NOW)).containsOnlyKeys(201L);
    }

    @Test
    void 自己另一个号上挂不了单_冻结中的发不了_替帮里发要长老() {
        war.db.update("UPDATE player SET account = 'one-owner' WHERE player_id IN (101, 201)");
        assertRefused("bounty_same_account", () -> war.postBounty(601, SILVER_TIER, 101, 201, NOW));
        assertRefused("rank_too_low", () -> war.postBounty(602, SILVER_TIER, 102, 202, true, NOW));
        war.freeze(202);
        assertRefused("write_conflict", () -> war.postBounty(603, SILVER_TIER, 101, 202, NOW));
        assertThat(war.db.count("guild_war_bounty")).isZero();
        assertThat(war.db.count("guild_asset_op")).isZero();
    }

    @Test
    void 公费档_扣帮会资金占当日次数_要长老_次数满了资金不动() throws SQLException {
        war.setFunds(GUILD_A, 10_000);
        assertRefused("rank_too_low", () -> war.postBounty(601, PUBLIC_TIER, 102, 201, NOW));
        assertThat(war.postBounty(601, PUBLIC_TIER, 101, 201, NOW).escrowOp()).isNull();
        assertThat(bounty(601).status()).as("没有扣款要等，当场生效").isEqualTo(2);
        war.postBounty(602, PUBLIC_TIER, 101, 202, NOW);
        assertThat(store.publicBountiesToday(GUILD_A, DAY)).isEqualTo(2);
        war.db.member(GUILD_B, 203, GuildRoles.MEMBER, 0, NOW);
        assertRefused("bounty_limit", () -> war.postBounty(603, PUBLIC_TIER, 101, 203, NOW));
        assertThat(war.funds(GUILD_A)).isEqualTo(6_000);
        war.setFunds(GUILD_A, 1_999);
        assertRefused("funds_insufficient", () -> war.postBounty(604, PUBLIC_TIER, 101, 203, NOW));
    }

    @Test
    void 追杀成功_托管全给猎手_目标进免挂期() throws Exception {
        war.activeBounty(601, 102, 201);
        SettleResult hunted = war.hunt(7001, 601, 101, 201, ATTACKER_WINS).settle();
        AssetOp payout = opOf(hunted, 101, TransactionType.TX_GUILD_BOUNTY_PAYOUT_VALUE);
        assertThat(war.silverOfOp(payout.opId())).isEqualTo(GuildWarH2.ESCROW_SILVER);
        assertThat(bounty(601).status()).isEqualTo(3);
        assertThat(bounty(601).winnerPlayerId()).isEqualTo(101);
        assertThat(store.bountyPayoutsToday(101, DAY)).isEqualTo(1);
        assertThat(war.contribution(GUILD_A, 101)).as("参战 80 + 追杀 100").isEqualTo(180);
        assertThat(stateOf(201).bountyImmunityUntilMs()).isEqualTo(NOW + 1_800_000);
        assertRefused("bounty_active", () -> war.postBounty(602, SILVER_TIER, 102, 201, NOW + 1_799_999));
        assertThat(war.postBounty(603, SILVER_TIER, 102, 201, NOW + 1_800_000).bounty().status()).isEqualTo(1);
    }

    @Test
    void 反杀同一名追兵只算一次_第二名追兵撕单_托管对半分() throws Exception {
        war.activeBounty(601, 102, 201);
        SettleResult first = war.hunt(7001, 601, 101, 201, DEFENDER_WINS).settle();
        assertThat(first.bounty().counterKills()).isEqualTo(1);
        assertThat(war.silverOfOp(opOf(first, 201, TransactionType.TX_GUILD_BOUNTY_PAYOUT_VALUE).opId())).as("反杀赏银").isEqualTo(3_000);
        assertThat(war.hunt(7002, 601, 101, 201, DEFENDER_WINS).settle().bounty().touch()).isFalse();
        assertThat(bounty(601).status()).isEqualTo(2);

        SettleResult torn = war.hunt(7003, 601, 102, 201, DEFENDER_WINS).settle();
        assertThat(bounty(601).status()).isEqualTo(4);
        assertThat(war.silverOfOp(opOf(torn, 201, TransactionType.TX_GUILD_BOUNTY_PAYOUT_VALUE).opId())).as("托管一半 + 反杀赏银").isEqualTo(5_250);
        assertThat(war.silverOfOp(opOf(torn, 102, TransactionType.TX_GUILD_BOUNTY_REFUND_VALUE).opId())).as("另一半退发布者").isEqualTo(2_250);
        assertThat(store.getBattle(7003).orElseThrow().jackpotSilver()).isEqualTo(5_250);
    }

    @Test
    void 公费档撕单_赏金池一半给目标_实付资金一半退发单帮() throws Exception {
        war.setFunds(GUILD_A, 2_000);
        war.postBounty(601, PUBLIC_TIER, 101, 201, NOW);
        war.db.update("UPDATE guild_war_bounty SET counter_kills = 1, last_counter_attacker_id = 102 WHERE bounty_id = 601");
        SettleResult torn = war.hunt(7001, 601, 101, 201, DEFENDER_WINS).settle();
        assertThat(war.silverOfOp(opOf(torn, 201, TransactionType.TX_GUILD_BOUNTY_PAYOUT_VALUE).opId())).isEqualTo(6_000);
        assertThat(war.funds(GUILD_A)).as("退回 1000 + 本局输方资金 150").isEqualTo(1_150);
        assertThat(torn.bountyIssuerGuildId()).isEqualTo(GUILD_A);
    }

    @Test
    void 当日领赏次数用满_追杀令原样留着_这一局照常结() throws SQLException {
        war.activeBounty(601, 102, 201);
        war.db.update("INSERT INTO guild_daily_counter(player_id, counter_kind, ref_id, period_key, used_count, updated_ms) VALUES (101, ?, 1, ?, 5, ?)",
                GuildDailyCounterKind.GUILD_DAILY_COUNTER_KIND_WAR_BOUNTY_PAYOUT_VALUE, DAY, NOW);
        SettleResult result = war.hunt(7001, 601, 101, 201, ATTACKER_WINS).settle();
        assertThat(result.settled()).isTrue();
        assertThat(result.held()).isEqualTo(BountyHeld.DAILY_LIMIT);
        assertThat(result.heldPlayerId()).isEqualTo(101);
        assertThat(bounty(601).status()).isEqualTo(2);
        assertThat(war.contribution(GUILD_A, 101)).as("只有参战那一份").isEqualTo(80);
    }

    @Test
    void 到期_银两退发布者本人_公费退发单帮_两个副本只有一个退得成() throws Exception {
        war.activeBounty(601, 102, 201);
        war.setFunds(GUILD_A, 2_000);
        war.postBounty(602, PUBLIC_TIER, 101, 202, NOW);
        long expiredAt = NOW + 86_400_000L;
        List<BountyRow> due = store.listDueBounties(expiredAt, null, 1);
        assertThat(due).extracting(BountyRow::bountyId).containsExactly(601L);
        assertThat(store.listDueBounties(expiredAt, due.get(0), 10)).as("从上一页最后一张接着翻").extracting(BountyRow::bountyId).containsExactly(602L);

        ExpireBountyResult silver = store.expireBounty(due.get(0), 880_001, GuildWarH2::silver, GuildWarH2.lease(expiredAt), expiredAt);
        assertThat(silver.refundOp().txType()).as("退的是本金，不是奖励").isEqualTo(TransactionType.TX_GUILD_BOUNTY_REFUND_VALUE);
        assertThat(silver.refundOp().playerId()).isEqualTo(102);
        assertThat(war.silverOfOp(880_001)).isEqualTo(GuildWarH2.ESCROW_SILVER);
        assertThat(bounty(601).status()).isEqualTo(5);
        assertThat(store.expireBounty(due.get(0), 880_002, GuildWarH2::silver, GuildWarH2.lease(expiredAt), expiredAt).expired()).isFalse();
        assertThat(war.db.op(880_002)).isNull();

        assertThat(store.expireBounty(bounty(602), 0, GuildWarH2::silver, GuildWarH2.lease(expiredAt), expiredAt).refundOp()).isNull();
        assertThat(war.funds(GUILD_A)).isEqualTo(2_000);
    }

    // ================================================================ 分红与里程碑

    @Test
    void 分红_守满几个周期出几份_几个副本撞上只算一次_满了上限时钟照走() throws SQLException {
        war.occupy(2, GUILD_A, 600);
        assertThat(accrue(GUILD_A, NOW + HOUR_MS - 1)).isZero();
        assertThat(accrue(GUILD_A, NOW + 3 * HOUR_MS + 5)).isEqualTo(3);
        assertThat(war.funds(GUILD_A)).isEqualTo(3 * GuildWarRules.DEFAULT_DIVIDEND_GUILD_FUNDS);
        assertThat(war.leyline(2).lastDividendAtMs()).as("零头留给下一份").isEqualTo(NOW + 3 * HOUR_MS);
        assertThat(accrue(GUILD_A, NOW + 3 * HOUR_MS + 5)).isZero();
        assertThat(accrue(GUILD_B, NOW + 30 * HOUR_MS)).as("已经不是他的").isZero();

        assertThat(accrue(GUILD_A, NOW + 40 * HOUR_MS)).isEqualTo(DIVIDEND.guildWeeklyCap() - 3);
        assertThat(war.leyline(2).lastDividendAtMs()).as("超出上限的不攒到下周").isEqualTo(NOW + 40 * HOUR_MS);
        assertThat(store.listDueDividendLeylines(NOW + 40 * HOUR_MS - 1, 10)).isEmpty();
        assertThat(store.listDueDividendLeylines(NOW + 40 * HOUR_MS, 10)).extracting(LeylineRow::leylineId).containsExactly(2);
        assertThat(store.accrueLeylineDividend(ZONE, 2, GUILD_A, WEEK + 1, DIVIDEND, NOW + 41 * HOUR_MS)).as("新一周头一个小时").isEqualTo(1);
    }

    @Test
    void 灵脉行只补缺的那几座_已有的行一个字不改() throws SQLException {
        war.occupy(1, GUILD_B, 260);
        LeylineRow kept = war.leyline(1);
        war.db.update("DELETE FROM guild_war_leyline WHERE leyline_id = 2");
        List<LeylineRow> rows = store.ensureZoneLeylines(ZONE, NOW + 1_000);
        assertThat(rows).extracting(LeylineRow::leylineId).containsExactly(1, 2, 3);
        assertThat(rows.get(0)).isEqualTo(kept);
        assertThat(rows.get(1).updatedMs()).isEqualTo(NOW + 1_000);
    }

    private int accrue(long guildId, long nowMs) throws SQLException {
        return store.accrueLeylineDividend(ZONE, 2, guildId, WEEK, DIVIDEND, nowMs);
    }

    private DividendClaimResult claimDividend(long playerId) throws SQLException {
        return store.claimDividend(playerId, GUILD_A, ZONE, WEEK, DIVIDEND, 1_500, 40, war.nextOpId(), GuildWarH2::silver, GuildWarH2.lease(NOW), NOW);
    }

    @Test
    void 领分红_要够个人战功_一次领完_按个人上限封顶() throws Exception {
        war.occupy(2, GUILD_A, 600);
        accrue(GUILD_A, NOW + 20 * HOUR_MS);
        assertRefused("milestone_locked", () -> claimDividend(101));
        war.weeklyMerit(101, 15);
        DividendClaimResult claimed = claimDividend(101);
        assertThat(List.of(claimed.shares(), claimed.producedThisWeek(), claimed.claimedThisWeek())).containsExactly(12, 20, 12);
        assertThat(war.silverOfOp(claimed.assetOp().opId())).isEqualTo(18_000);
        assertThat(war.contribution(GUILD_A, 101)).isEqualTo(480);
        assertRefused("dividend_empty", () -> claimDividend(101));

        war.weeklyMerit(102, 15);
        war.fillWindow(102, CREDIT);
        assertRefused("asset_pending", () -> claimDividend(102));
        assertThat(stateOf(102).dividendClaimedCount()).as("发不出银两就不算领过").isZero();
        assertRefused("not_member", () -> claimDividend(201));
    }

    private MilestoneClaimResult claimMilestone(long playerId) throws SQLException {
        return store.claimMilestone(playerId, GUILD_A, ZONE, WEEK, 1, 200, 15, 80, war.nextOpId(), GuildWarH2.silver(5_000), GuildWarH2.lease(NOW), NOW);
    }

    @Test
    void 领战功宝箱_帮会与个人都够才给_一周一次() throws SQLException {
        war.weeklyMerit(101, 15);
        war.weeklyMerit(102, 14);
        assertRefused("milestone_locked", () -> claimMilestone(101));
        war.db.update("INSERT INTO guild_war_weekly_progress(guild_id, week_key, guild_merit) VALUES (?, ?, 200)", GUILD_A, WEEK);
        assertRefused("milestone_locked", () -> claimMilestone(102));
        MilestoneClaimResult claimed = claimMilestone(101);
        assertThat(claimed.mask()).isEqualTo(1);
        assertThat(claimed.assetOp().txType()).isEqualTo(TransactionType.TX_GUILD_WAR_REWARD_VALUE);
        assertThat(war.contribution(GUILD_A, 101)).isEqualTo(80);
        assertRefused("milestone_claimed", () -> claimMilestone(101));
        assertThat(war.db.count("guild_asset_op")).isEqualTo(1);
    }

    // ================================================================ 战意、警报与合区

    @Test
    void 转和平要过脱战冷却_在主城不用等_转和平就不再挂牌迎战() throws SQLException {
        war.fight(7001).settle();
        assertRefused("peace_cooldown", () -> store.updateStance(101, ZONE, WEEK, true, true, false, NOW + 59_999, 60));
        PlayerStateRow open = store.updateStance(101, ZONE, WEEK, false, true, false, NOW + 1, 60);
        assertThat(open.openChallenge()).isEqualTo(1);
        PlayerStateRow peace = store.updateStance(101, ZONE, WEEK, true, true, true, NOW + 2, 60);
        assertThat(List.of(peace.peaceMode(), peace.openChallenge())).containsExactly(1, 0);
        PlayerStateRow back = store.updateStance(101, ZONE, WEEK, false, false, false, NOW + 3, 60);
        assertThat(back.peaceReadyAtMs()).as("转回战意重新计冷却").isEqualTo(NOW + 3 + 60_000);
    }

    @Test
    void 围攻警报_同一座灵脉一分钟一次_只报给此刻的主人() throws SQLException {
        war.occupy(2, GUILD_A, 600);
        assertThat(store.claimSiegeAlert(ZONE, 2, GUILD_B, NOW)).isEmpty();
        assertThat(store.claimSiegeAlert(ZONE, 2, GUILD_A, NOW)).hasValue(600);
        assertThat(store.claimSiegeAlert(ZONE, 2, GUILD_A, NOW + 59_999)).isEmpty();
        assertThat(store.claimSiegeAlert(ZONE, 2, GUILD_A, NOW + 60_000)).hasValue(600);
    }

    @Test
    void 追踪冷却_到点才能再追() throws SQLException {
        assertThat(store.markTrackCooldown(101, ZONE, WEEK, NOW, 15)).isEqualTo(NOW + 15_000);
        assertRefused("track_cooldown", () -> store.markTrackCooldown(101, ZONE, WEEK, NOW + 14_999, 15));
        assertThat(store.markTrackCooldown(101, ZONE, WEEK, NOW + 15_000, 15)).isEqualTo(NOW + 30_000);
    }

    @Test
    void 合区之后_并进来的区挂牌的人与追杀令都列得出_追杀令的区折成最终区() throws SQLException {
        store.withMergedZones(() -> MergedZoneResolver.of(Map.of(2, ZONE)));
        war.db.update("INSERT INTO guild_war_player_state(player_id, zone_id, open_challenge, updated_ms) VALUES (101, 1, 1, 5), (201, 2, 1, 9), (202, 3, 1, 9)");
        assertThat(store.listOpenChallengePlayers(ZONE, 10)).extracting(PlayerStateRow::playerId).containsExactly(201L, 101L);
        war.activeBounty(601, 101, 202);
        war.db.update("UPDATE guild_war_bounty SET zone_id = 2 WHERE bounty_id = 601");
        List<BountyRow> listed = store.listActiveBounties(ZONE, GUILD_B, NOW);
        assertThat(listed).extracting(BountyRow::bountyId).containsExactly(601L);
        assertThat(listed.get(0).zoneId()).isEqualTo(ZONE);
    }
}
