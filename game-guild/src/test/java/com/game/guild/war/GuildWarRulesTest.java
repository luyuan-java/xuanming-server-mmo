package com.game.guild.war;

import static com.game.proto.guild.GuildWarBattleKind.GUILD_WAR_BATTLE_KIND_BOUNTY_HUNT;
import static com.game.proto.guild.GuildWarBattleKind.GUILD_WAR_BATTLE_KIND_GARRISON_SIEGE;
import static com.game.proto.guild.GuildWarBattleKind.GUILD_WAR_BATTLE_KIND_LEYLINE_PVP;
import static com.game.proto.guild.GuildWarBattleKind.GUILD_WAR_BATTLE_KIND_PANEL_PVP;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.game.guild.war.GuildWarRules.BannerDelta;
import com.game.guild.war.GuildWarRules.BonusReward;
import com.game.guild.war.GuildWarRules.BountyFacts;
import com.game.guild.war.GuildWarRules.BountyResolution;
import com.game.guild.war.GuildWarRules.BountyTierSpec;
import com.game.guild.war.GuildWarRules.DividendRule;
import com.game.guild.war.GuildWarRules.GoldLeylineWindow;
import com.game.guild.war.GuildWarRules.LeylineMeta;
import com.game.guild.war.GuildWarRules.SideReward;
import com.game.guild.war.GuildWarRules.StreakAlert;
import com.game.guild.war.GuildWarStore.BattleRow;
import com.game.guild.war.GuildWarStore.BountyRow;
import com.game.guild.war.GuildWarStore.LeylineRow;
import com.game.proto.BattleSettlementData;
import com.game.proto.guild.GetGuildWarBattleResultResponse;
import com.game.proto.guild.GuildWarBattleKind;
import com.game.proto.guild.GuildWarBountyStatus;
import com.game.proto.guild.GuildWarBountyTier;
import com.game.table.ConfigTables;
import com.game.table.GuildWarRuleTable;
import com.game.table.WorldTable;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** 帮战的奖惩数值与判定，数字与权威仓 {@code go/guild/internal/war/rules_test.go} 逐项相同。 */
final class GuildWarRulesTest {

    private static final long NOW = 1_700_000_000_000L;
    private static final long HOUR_MS = 3_600_000L;

    @Test
    void 真配表过得了启动校验() {
        assertThatCode(() -> GuildWarRules.validate(GuildWarServiceTest.TABLES)).doesNotThrowAnyException();
    }

    /** 灵脉的场景号写在代码里，地图下线或改挂时配表先变；对不上就是那座灵脉没人到得了，攻不了也守不了。 */
    @Test
    void 每座灵脉的场景都还在主世界_并且和它的守卫副本是同一张图() {
        ConfigTables tables = GuildWarServiceTest.TABLES;
        List<Integer> worldScenes = tables.world().all().stream().map(WorldTable::getSceneId).toList();
        for (LeylineMeta leyline : GuildWarRules.ALL_LEYLINES) {
            assertThat(worldScenes).as("灵脉 %s", leyline).contains(leyline.sceneConfigId());
            assertThat(tables.dungeon().find(leyline.guardianBattleConfigId()).orElseThrow().getSceneId()).as("灵脉 %s 的守卫副本", leyline)
                    .isEqualTo(leyline.sceneConfigId());
        }
    }

    @Test
    void 金脉每个钟点轮一座_主城与不知道在哪都算安全区() {
        assertThat(GuildWarRules.goldLeylineForHour(NOW)).isEqualTo(new GoldLeylineWindow(2, 1_700_002_800_000L));
        assertThat(List.of(GuildWarRules.goldLeylineForHour(NOW + HOUR_MS).leylineId(), GuildWarRules.goldLeylineForHour(NOW + 2 * HOUR_MS).leylineId(),
                GuildWarRules.goldLeylineForHour(NOW + 3 * HOUR_MS).leylineId())).containsExactly(3, 1, 2);
        assertThat(GuildWarRules.isSafeZoneScene(0)).isTrue();
        assertThat(GuildWarRules.isSafeZoneScene(1)).isTrue();
        assertThat(GuildWarRules.isSafeZoneScene(5)).isFalse();
    }

    // ================================================================ 每场的基础奖励

    private static SideReward reward(GuildWarBattleKind kind, boolean won, int percent, boolean gold, boolean rival, boolean feud) {
        return GuildWarRules.computeSideReward(kind, won, percent, gold, rival, feud, null);
    }

    @Test
    void 基础奖励_真人局胜负两档_踢守旗阵只赢才有_金脉宿敌约战往上乘() {
        assertThat(reward(GUILD_WAR_BATTLE_KIND_PANEL_PVP, true, 100, false, false, false)).isEqualTo(new SideReward(80, 3_000, 400, 30));
        assertThat(reward(GUILD_WAR_BATTLE_KIND_PANEL_PVP, false, 100, false, false, false)).isEqualTo(new SideReward(35, 1_200, 150, 12));
        assertThat(reward(GUILD_WAR_BATTLE_KIND_GARRISON_SIEGE, true, 100, false, false, false)).isEqualTo(new SideReward(40, 1_500, 150, 12));
        assertThat(reward(GUILD_WAR_BATTLE_KIND_GARRISON_SIEGE, false, 100, false, false, false)).isEqualTo(SideReward.ZERO);
        assertThat(reward(GUILD_WAR_BATTLE_KIND_PANEL_PVP, true, 50, false, false, false)).isEqualTo(new SideReward(40, 1_500, 200, 15));
        assertThat(reward(GUILD_WAR_BATTLE_KIND_PANEL_PVP, true, 0, false, false, false)).isEqualTo(SideReward.ZERO);

        assertThat(reward(GUILD_WAR_BATTLE_KIND_LEYLINE_PVP, true, 100, true, true, false)).as("金脉 1.5 倍再加宿敌两成")
                .isEqualTo(new SideReward(144, 5_400, 720, 54));
        SideReward feud = new SideReward(100, 3_750, 500, 37);
        assertThat(reward(GUILD_WAR_BATTLE_KIND_PANEL_PVP, true, 100, false, false, true)).as("约战加两成半").isEqualTo(feud);
        assertThat(reward(GUILD_WAR_BATTLE_KIND_PANEL_PVP, true, 100, false, true, true)).as("约战替掉宿敌加成，不叠").isEqualTo(feud);
        assertThat(GuildWarRules.scaleReward(12, 20, 15_000, 2_000)).as("先递减再乘金脉再乘宿敌，每步向下取整").isEqualTo(3);
    }

    @Test
    void 递减_同一个对手三场后归零_约战放宽到三场全额_踢旗前六场全额() {
        assertThat(IntStream.range(0, 5).map(prior -> GuildWarRules.diminishPercent(prior, false))).containsExactly(100, 50, 20, 0, 0);
        assertThat(IntStream.range(0, 5).map(prior -> GuildWarRules.diminishPercent(prior, true))).containsExactly(100, 100, 100, 20, 0);
        assertThat(IntStream.range(0, 10).map(GuildWarRules::siegeDiminishPercent)).containsExactly(100, 100, 100, 100, 100, 100, 50, 20, 0, 0);
        assertThat(GuildWarRules.isRivalryActive(4, false)).isFalse();
        assertThat(GuildWarRules.isRivalryActive(5, false)).isTrue();
        assertThat(GuildWarRules.isRivalryActive(1, true)).as("互相挂过追杀令").isTrue();
    }

    @Test
    void 负或平要过防挂机门槛_逃跑的赢了也不给() {
        BattleSettlementData active = settlement(3, 2, true);
        assertThat(GuildWarRules.earnsBaseReward(true, false, null)).as("赢的一方不看结算原件").isTrue();
        assertThat(GuildWarRules.earnsBaseReward(true, true, active)).isFalse();
        assertThat(GuildWarRules.earnsBaseReward(false, true, active)).isFalse();
        assertThat(GuildWarRules.earnsBaseReward(false, false, active)).isTrue();
        assertThat(GuildWarRules.earnsBaseReward(false, false, null)).as("没有本人的原件判不了").isFalse();
        assertThat(GuildWarRules.earnsBaseReward(false, false, settlement(2, 2, true))).as("不足三回合").isFalse();
        assertThat(GuildWarRules.earnsBaseReward(false, false, settlement(9, 1, true))).as("手动不足两回合").isFalse();
        assertThat(GuildWarRules.earnsBaseReward(false, false, settlement(9, 9, false))).as("零有效贡献").isFalse();
    }

    private static BattleSettlementData settlement(int rounds, int manualRounds, boolean effective) {
        return BattleSettlementData.newBuilder().setTotalRounds(rounds).setManualActionRounds(manualRounds)
                .setEffectiveCombatContribution(effective).build();
    }

    // ================================================================ 额外奖励

    @Test
    void 终结连胜按三五八三档_只赢过一个人的连胜不算() {
        assertThat(GuildWarRules.streakBountyJackpot(5, 1)).isEqualTo(BonusReward.ZERO);
        assertThat(GuildWarRules.streakBountyJackpot(2, 2)).isEqualTo(BonusReward.ZERO);
        assertThat(GuildWarRules.streakBountyJackpot(4, 2)).isEqualTo(new BonusReward(100, 3_000, 200, 20));
        assertThat(GuildWarRules.streakBountyJackpot(5, 2)).isEqualTo(new BonusReward(200, 6_000, 200, 20));
        assertThat(GuildWarRules.streakBountyJackpot(20, 3)).isEqualTo(new BonusReward(350, 10_000, 200, 20));
        assertThat(GuildWarRules.streakBountyJackpot(8, 3).plus(GuildWarRules.BANNER_BREAK_BONUS)).as("一局拿到几种就相加")
                .isEqualTo(new BonusReward(470, 15_000, 1_000, 70));
    }

    @Test
    void 连胜捷报_终结报被终结的场数和赏银_达成报自己的场数不带赏银() {
        assertThat(GuildWarRules.streakAlert(5, 0, 0)).isEqualTo(new StreakAlert(5, 0));
        assertThat(GuildWarRules.streakAlert(8, 0, 0)).isEqualTo(new StreakAlert(8, 0));
        assertThat(GuildWarRules.streakAlert(6, 4, 3_000)).as("没到档").isEqualTo(StreakAlert.NONE);
        assertThat(GuildWarRules.streakAlert(1, 6, 6_000)).isEqualTo(new StreakAlert(6, 6_000));
        assertThat(GuildWarRules.streakAlert(0, 6, 6_000)).as("重复打同一个人没涨连胜，照样算终结").isEqualTo(new StreakAlert(6, 6_000));
        assertThat(GuildWarRules.streakAlert(1, 6, 0)).as("终结的那段没有悬赏").isEqualTo(StreakAlert.NONE);
        assertThat(GuildWarRules.streakAlert(5, 3, 3_000)).as("报自己的 5，不带那笔赏银").isEqualTo(new StreakAlert(5, 0));
    }

    @Test
    void 约战先比胜场再比战功_都一样就是平手() {
        assertThat(GuildWarRules.resolveFeudWinner(10, 20, 6, 4, 100, 999)).isEqualTo(10);
        assertThat(GuildWarRules.resolveFeudWinner(10, 20, 5, 5, 200, 350)).isEqualTo(20);
        assertThat(GuildWarRules.resolveFeudWinner(10, 20, 5, 5, 200, 200)).isZero();
    }

    // ================================================================ 旗势

    private static final long ATTACKER = 100;
    private static final long OWNER = 300;

    private static LeylineRow leyline(long owner, int hp, long shieldUntilMs) {
        return new LeylineRow(1, 1, owner, hp, shieldUntilMs, 0L, 0L, 0L, 0L);
    }

    private static BannerDelta impact(LeylineRow leyline, boolean attackerWon, boolean livePvp, boolean gold) {
        return GuildWarRules.applyBannerImpact(null, NOW, leyline, ATTACKER, false, false, attackerWon, livePvp, gold);
    }

    @Test
    void 旗势_真人局与踢旗两档_金脉再乘_守住了回旗不过上限_护盾期内纹丝不动() {
        LeylineRow owned = leyline(OWNER, 600, 0);
        assertThat(impact(owned, true, true, false).hpAfter()).isEqualTo(480);
        assertThat(impact(owned, true, true, true).hpAfter()).isEqualTo(420);
        assertThat(impact(owned, true, false, false).hpAfter()).isEqualTo(520);
        assertThat(impact(owned, true, false, true).hpAfter()).isEqualTo(480);
        assertThat(impact(owned, false, true, false).hpAfter()).isEqualTo(640);
        assertThat(impact(leyline(OWNER, 980, 0), false, true, false).hpAfter()).isEqualTo(1_000);
        assertThat(impact(owned, false, false, false).hpAfter()).as("踢旗没踢动不回旗").isEqualTo(600);
        assertThat(impact(leyline(0, 600, 0), false, true, false).hpAfter()).as("无主的没人回旗").isEqualTo(600);
        BannerDelta shielded = impact(leyline(OWNER, 100, NOW + 1), true, true, true);
        assertThat(shielded.hpAfter()).isEqualTo(100);
        assertThat(shielded.brokeBanner()).isFalse();
    }

    @Test
    void 打空旗势_没占别座的插旗上盾_占着别座或已解散的只打回无主_首功只给打空敌旗的() {
        BannerDelta captured = impact(leyline(OWNER, 100, 0), true, true, false);
        assertThat(captured.capturedByWinner()).isTrue();
        assertThat(List.of(captured.ownerAfter(), (long) captured.hpAfter(), captured.shieldUntilAfter())).containsExactly(ATTACKER, 600L, NOW + 900_000);
        assertThat(captured.breakBonus()).isEqualTo(GuildWarRules.BANNER_BREAK_BONUS);
        for (boolean ownsOther : List.of(true, false)) {
            BannerDelta neutral = GuildWarRules.applyBannerImpact(null, NOW, leyline(OWNER, 100, 0), ATTACKER, ownsOther, !ownsOther, true, true, false);
            assertThat(neutral.brokeBanner()).isTrue();
            assertThat(neutral.capturedByWinner()).isFalse();
            assertThat(List.of(neutral.ownerAfter(), neutral.shieldUntilAfter())).containsOnly(0L);
            assertThat(neutral.breakBonus()).isEqualTo(GuildWarRules.BANNER_BREAK_BONUS);
        }
        BannerDelta guard = impact(leyline(0, 50, 0), true, false, false);
        assertThat(guard.capturedByWinner()).isTrue();
        assertThat(guard.breakBonus()).as("无主灵脉的守卫旗不算").isEqualTo(BonusReward.ZERO);
        BannerDelta farmed = GuildWarRules.applyBannerImpact(null, NOW, leyline(0, 50, 0), ATTACKER, true, false, true, false, false);
        assertThat(farmed.ownerAfter()).isZero();
        assertThat(farmed.breakBonus()).as("不然占着别座的帮能反复刷").isEqualTo(BonusReward.ZERO);
    }

    @Test
    void 旗势的依据变了任何一项都要重算() {
        LeylineRow read = leyline(OWNER, 200, 0);
        BannerDelta delta = impact(read, true, true, false);
        assertThat(delta.basisHolds(read, false)).isTrue();
        assertThat(delta.basisHolds(leyline(OWNER, 80, 0), false)).as("另一场先扣了旗势").isFalse();
        assertThat(delta.basisHolds(leyline(500, 200, 0), false)).as("已易主").isFalse();
        assertThat(delta.basisHolds(leyline(OWNER, 200, NOW), false)).as("护盾变了").isFalse();
        assertThat(delta.basisHolds(read, true)).as("攻方同时拿下了别的灵脉").isFalse();
        assertThat(delta.basisHolds(null, false)).isFalse();
    }

    // ================================================================ 追杀令

    private static final int ZONE = 7;
    private static final long ISSUER_GUILD = 100;
    private static final long HUNTER_GUILD = 200;
    private static final long HUNTER = 2001;
    private static final long SECOND_HUNTER = 2002;
    private static final long TARGET = 3001;
    private static final GuildWarBountyTier SILVER_TIER = GuildWarBountyTier.GUILD_WAR_BOUNTY_TIER_NORMAL_SILVER;
    private static final GuildWarBountyTier PUBLIC_TIER = GuildWarBountyTier.GUILD_WAR_BOUNTY_TIER_GUILD_PUBLIC;

    private static BountyRow bounty(GuildWarBountyTier tier, long escrowSilver, long escrowFunds, int publicBoard, int counterKills, long lastHunter) {
        return new BountyRow(9, ZONE, 1001, ISSUER_GUILD, TARGET, 300, tier.getNumber(), escrowSilver, 500, publicBoard,
                GuildWarBountyStatus.GUILD_WAR_BOUNTY_STATUS_ACTIVE_VALUE, counterKills, lastHunter, 1, NOW - 1, NOW + 1_000, 0, 0, escrowFunds);
    }

    private static BountyFacts hunt(long hunter, boolean hunterWon) {
        return new BountyFacts(GUILD_WAR_BATTLE_KIND_BOUNTY_HUNT, ZONE, HUNTER_GUILD, hunter, TARGET, hunterWon, !hunterWon, 2, NOW);
    }

    @Test
    void 追杀令三档的花费与赏金() {
        assertThat(GuildWarRules.resolveBountyTier(null, SILVER_TIER)).contains(new BountyTierSpec(5_000, 500, 4_500, 0, false));
        assertThat(GuildWarRules.resolveBountyTier(null, GuildWarBountyTier.GUILD_WAR_BOUNTY_TIER_HEAVY_SILVER))
                .contains(new BountyTierSpec(15_000, 1_500, 13_500, 0, false));
        assertThat(GuildWarRules.resolveBountyTier(null, PUBLIC_TIER)).contains(new BountyTierSpec(0, 0, 6_000, 2_000, true));
        assertThat(GuildWarRules.resolveBountyTier(null, GuildWarBountyTier.GUILD_WAR_BOUNTY_TIER_UNSPECIFIED)).isEmpty();
    }

    @Test
    void 追杀成功_托管全给猎手() {
        BountyResolution hunted = GuildWarRules.resolveBounty(bounty(SILVER_TIER, 4_501, 0, 1, 1, SECOND_HUNTER), hunt(HUNTER, true));
        assertThat(hunted.status()).isEqualTo(GuildWarBountyStatus.GUILD_WAR_BOUNTY_STATUS_COMPLETED_VALUE);
        assertThat(List.of(hunted.rewardRecipientId(), hunted.payoutSilver(), hunted.issuerRefundSilver())).containsExactly(HUNTER, 4_501L, 0L);
        assertThat(hunted.bonus()).isEqualTo(GuildWarRules.BOUNTY_HUNT_BONUS);
        assertThat(hunted.outcomeTag()).isEqualTo(GuildWarRules.TAG_HUNTED);
    }

    @Test
    void 反杀两名不同的追兵才撕单_托管两半合计一两不差_公费档的赏金池不退银两() {
        BountyResolution first = GuildWarRules.resolveBounty(bounty(SILVER_TIER, 4_501, 0, 1, 0, 0), hunt(HUNTER, false));
        assertThat(first.status()).isEqualTo(GuildWarBountyStatus.GUILD_WAR_BOUNTY_STATUS_ACTIVE_VALUE);
        assertThat(first.outcomeTag()).isEqualTo(GuildWarRules.TAG_COUNTER_KILL);
        assertThat(List.of(first.rewardRecipientId(), first.rewardSilver(), first.payoutSilver())).as("不动托管，只发反杀赏金")
                .containsExactly(TARGET, 0L, 3_000L);

        BountyRow once = bounty(SILVER_TIER, 4_501, 0, 1, first.counterKills(), first.lastCounterAttackerId());
        assertThat(GuildWarRules.resolveBounty(once, hunt(HUNTER, false))).as("同一名追兵连输不叠").isEqualTo(BountyResolution.NONE);
        BountyResolution torn = GuildWarRules.resolveBounty(once, hunt(SECOND_HUNTER, false));
        assertThat(torn.status()).isEqualTo(GuildWarBountyStatus.GUILD_WAR_BOUNTY_STATUS_TORN_BY_TARGET_VALUE);
        assertThat(List.of(torn.rewardSilver(), torn.issuerRefundSilver(), torn.issuerRefundGuildFunds(), torn.payoutSilver()))
                .containsExactly(2_250L, 2_251L, 0L, 5_250L);

        BountyResolution tornPublic = GuildWarRules.resolveBounty(bounty(PUBLIC_TIER, 6_000, 2_001, 1, 1, HUNTER), hunt(SECOND_HUNTER, false));
        assertThat(List.of(tornPublic.rewardSilver(), tornPublic.issuerRefundSilver(), tornPublic.issuerRefundGuildFunds()))
                .containsExactly(3_000L, 0L, 1_001L);
    }

    @Test
    void 对不上的追杀令一概不动() {
        BountyRow open = bounty(SILVER_TIER, 4_500, 0, 1, 0, 0);
        for (BountyFacts facts : List.of(
                new BountyFacts(GUILD_WAR_BATTLE_KIND_PANEL_PVP, ZONE, HUNTER_GUILD, HUNTER, TARGET, true, false, 2, NOW),
                new BountyFacts(GUILD_WAR_BATTLE_KIND_BOUNTY_HUNT, ZONE, HUNTER_GUILD, 0, TARGET, true, false, 2, NOW),
                new BountyFacts(GUILD_WAR_BATTLE_KIND_BOUNTY_HUNT, ZONE + 1, HUNTER_GUILD, HUNTER, TARGET, true, false, 2, NOW),
                new BountyFacts(GUILD_WAR_BATTLE_KIND_BOUNTY_HUNT, ZONE, HUNTER_GUILD, HUNTER, TARGET + 1, true, false, 2, NOW),
                new BountyFacts(GUILD_WAR_BATTLE_KIND_BOUNTY_HUNT, ZONE, HUNTER_GUILD, HUNTER, TARGET, false, false, 2, NOW),
                new BountyFacts(GUILD_WAR_BATTLE_KIND_BOUNTY_HUNT, ZONE, HUNTER_GUILD, HUNTER, TARGET, true, false, 2, NOW + 1_000))) {
            assertThat(GuildWarRules.resolveBounty(open, facts)).as("%s", facts).isEqualTo(BountyResolution.NONE);
        }
        BountyRow ownGuildOnly = bounty(SILVER_TIER, 4_500, 0, 0, 0, 0);
        assertThat(GuildWarRules.resolveBounty(ownGuildOnly, hunt(HUNTER, true))).as("没挂江湖榜，别帮接不了").isEqualTo(BountyResolution.NONE);
        assertThat(GuildWarRules.bountyHuntable(ownGuildOnly, ZONE, ISSUER_GUILD, NOW)).isTrue();
        assertThat(GuildWarRules.resolveBounty(null, hunt(HUNTER, true))).isEqualTo(BountyResolution.NONE);
    }

    @Test
    void 到期退发布者付出去的那一份() {
        BountyRow silver = bounty(SILVER_TIER, 4_501, 0, 1, 0, 0);
        assertThat(List.of(GuildWarRules.bountyExpiryRefundSilver(silver), GuildWarRules.bountyExpiryRefundFunds(silver))).containsExactly(4_501L, 0L);
        BountyRow funds = bounty(PUBLIC_TIER, 6_000, 2_000, 1, 0, 0);
        assertThat(List.of(GuildWarRules.bountyExpiryRefundSilver(funds), GuildWarRules.bountyExpiryRefundFunds(funds))).containsExactly(0L, 2_000L);
    }

    // ================================================================ 分红

    @Test
    void 分红_守满整周期才算一份_领取看本周战功与个人上限() {
        DividendRule rule = DividendRule.of(GuildWarRuleTable.getDefaultInstance());
        assertThat(rule).isEqualTo(new DividendRule(HOUR_MS, 24, 12, 15));
        assertThat(DividendRule.of(GuildWarRuleTable.newBuilder().setDividendIntervalSec(1_800).setDividendPlayerWeeklyCap(6).build()))
                .as("填了的用配表，没填的用缺省").isEqualTo(new DividendRule(1_800_000, 24, 6, 15));

        assertThat(rule.fullIntervals(5 * HOUR_MS, 6 * HOUR_MS - 1)).isZero();
        assertThat(rule.fullIntervals(5 * HOUR_MS, 6 * HOUR_MS)).isEqualTo(1);
        assertThat(rule.fullIntervals(5 * HOUR_MS, 8 * HOUR_MS + HOUR_MS / 2)).isEqualTo(3);
        assertThat(rule.fullIntervals(6 * HOUR_MS, 5 * HOUR_MS)).as("晚到的结算，时钟比它还新").isZero();

        assertThat(rule.claimable(5, 2, 15)).isEqualTo(3);
        assertThat(rule.claimable(5, 0, 14)).as("个人战功没到门槛").isZero();
        assertThat(rule.claimable(5, 5, 15)).isZero();
        assertThat(rule.claimable(20, 4, 15)).as("个人上限封顶").isEqualTo(8);
        assertThat(rule.claimable(2, 6, 15)).as("换了帮，新帮产出比他领过的还少").isZero();
    }

    // ================================================================ 结算页

    private static BattleRow bannerBroken(int outcome) {
        return new BattleRow(1, 1, GUILD_WAR_BATTLE_KIND_LEYLINE_PVP.getNumber(), 2, 0, 100, 300, outcome, 5, 100, 600, 0, GuildWarRules.TAG_BANNER_BREAK,
                120, 5_000, 50, 100, 80, 3_000, 1_200, 30, 35, 1_200, 150, 12, new byte[0], NOW);
    }

    private static List<Long> shownTo(int outcome, long viewer, long viewerGuild) {
        GuildWarBattleSummary summary = new GuildWarBattleSummary("", "", List.of(), List.of(), List.of(1001L, 1002L), List.of(3001L, 3002L),
                false, false, false, List.of(3002L));
        GetGuildWarBattleResultResponse.Builder view = GuildWarService.resultView(bannerBroken(outcome), summary, viewer, viewerGuild);
        return List.of(view.getContributionGain(), view.getSilverGain(), view.getGuildFundsGain(), view.getMeritGain(),
                view.getBountyJackpotSilver(), (long) view.getBountyOutcomeTag());
    }

    @Test
    void 结算页_每个人只看到自己拿到的_横幅归胜方首人() {
        long banner = GuildWarRules.TAG_BANNER_BREAK;
        assertThat(shownTo(1, 1001, 100)).as("胜方首人").containsExactly(200L, 8_000L, 1_200L, 80L, 5_000L, banner);
        assertThat(shownTo(1, 1002, 100)).as("胜方其余参战者").containsExactly(80L, 3_000L, 1_200L, 30L, 0L, 0L);
        assertThat(shownTo(1, 3001, 300)).as("负方首人").containsExactly(35L, 1_200L, 150L, 12L, 0L, 0L);
        assertThat(shownTo(1, 3002, 300)).as("没过防挂机门槛的只看到本帮资金").containsExactly(0L, 0L, 150L, 0L, 0L, 0L);
        assertThat(shownTo(1, 1003, 100)).as("没参战的本帮成员").containsExactly(0L, 0L, 1_200L, 0L, 0L, 0L);
        assertThat(shownTo(1, 3001, 500)).as("打完换了帮，按参战名单定一方").containsExactly(35L, 1_200L, 150L, 12L, 0L, 0L);
        assertThat(shownTo(1, 9999, 500)).as("无关的人").containsOnly(0L);
        assertThat(shownTo(2, 3001, 300)).as("守方胜，横幅归守方首人").containsExactly(155L, 6_200L, 150L, 62L, 5_000L, banner);
        assertThat(shownTo(3, 1001, 100)).as("平局没有胜方首人").containsExactly(80L, 3_000L, 1_200L, 30L, 0L, 0L);
    }
}
