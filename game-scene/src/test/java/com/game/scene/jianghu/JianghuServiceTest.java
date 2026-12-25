package com.game.scene.jianghu;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.proto.SceneBattleCall;
import com.game.api.proto.SceneBattleStatus;
import com.game.api.proto.SettlementDisposition;
import com.game.battle.engine.BattleConstants;
import com.game.player.store.state.PlayerState;
import com.game.proto.BattleSettlementData;
import com.game.proto.BuySpiritShopGoodsRequest;
import com.game.proto.CheckJianghuDuelEligibilityRequest;
import com.game.proto.CheckJianghuDuelEligibilityResponse;
import com.game.proto.ClearJianghuDefeatMarkRequest;
import com.game.proto.ClearJianghuDefeatMarkResponse;
import com.game.proto.JianghuClearMarkMode;
import com.game.proto.JianghuDuelBattleContext;
import com.game.proto.JianghuDuelPrepareFee;
import com.game.proto.JianghuPlayerEligibilityEntry;
import com.game.proto.PrepareBattleRequest;
import com.game.proto.PrepareBattleResponse;
import com.game.proto.SpiritShopItemEntry;
import com.game.proto.eBattleOutcome;
import com.game.proto.match.JianghuWritTier;
import com.game.scene.audit.AssetAudit.Reason;
import com.game.scene.bag.BagFeature;
import com.game.scene.battle.BattleFixture;
import com.game.scene.battle.SceneBattleProvider;
import com.game.scene.player.BagType;
import com.game.scene.player.Wallet;
import com.game.scene.world.PlayerRepository.ProgressResult;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.WorldTestAccess;
import com.game.table.CommonErrorTip;
import com.game.table.JianghuErrorTip;
import com.google.protobuf.ByteString;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 江湖恩怨与天墉生死状的 scene 侧规则（基线 {@code player_jianghu_test.cpp}）：资格查询、金帖占住与扣除、战书银两预扣与退还、战败印记与雪耻、
 * 角色过户、清风洗尘的幂等。预扣银两按 SQL 终局收尾的用例在 {@link JianghuSilverFeeReviewTest}。
 */
class JianghuServiceTest {

    private static final long PLAYER = 1001;
    private static final long RIVAL = 1002;
    private static final long STRANGER = 1003;
    private static final long BATTLE = 7001;
    private static final int GOLD_WRIT = 3415;
    private static final int CLEAR_CHARM = 3416;
    private static final JianghuWritTier SILVER = JianghuWritTier.JIANGHU_WRIT_TIER_SILVER;
    private static final JianghuWritTier GOLD = JianghuWritTier.JIANGHU_WRIT_TIER_GOLD_ITEM;
    private static final int INVALID_PARAMETER = CommonErrorTip.common_error.kInvalidParameter_VALUE;
    private static final int FEATURE_UNAVAILABLE = CommonErrorTip.common_error.kFeatureUnavailable_VALUE;
    private static final int DUEL_DISABLED = JianghuErrorTip.jianghu_error.kJianghuDuelDisabled_VALUE;
    private static final int INSUFFICIENT_FEE = JianghuErrorTip.jianghu_error.kJianghuInsufficientWritOrSilver_VALUE;
    private static final int NO_ACTIVE_MARK = JianghuErrorTip.jianghu_error.kJianghuNoActiveDefeatMark_VALUE;

    private final BattleFixture f = new BattleFixture();
    private final ScenePlayer player = f.enter(11, PLAYER);
    private final BagFeature bagView = new BagFeature(f.bags, f.currency);

    private void grant(int itemId, long count) {
        assertThat(f.bags.addItems(player, BagType.INVENTORY, Map.of(itemId, count), true, Reason.GM_GRANT, 0, "").ok()).isTrue();
    }

    private PrepareBattleRequest duel(long battleId, JianghuWritTier tier) {
        var fee = JianghuDuelPrepareFee.newBuilder().setDuelInviteId(battleId + 1).setWritTier(tier.getNumber());
        return f.prepareRequest(PLAYER, battleId).toBuilder()
                .setMatchMode(BattleConstants.MATCH_MODE_JIANGHU_DUEL)
                .setJianghuDuelFee(tier == GOLD ? fee.setItemConfigId(GOLD_WRIT) : fee.setSilverCost(500))
                .build();
    }

    private PrepareBattleResponse prepare(PrepareBattleRequest request) {
        var reply = f.battle.prepare(request);
        f.drain();
        return BattleFixture.done(reply);
    }

    private int prepareTip(long battleId, JianghuWritTier tier) {
        return BattleFixture.tipOf(prepare(duel(battleId, tier)));
    }

    private void cancel(long battleId) {
        f.cancel(PLAYER, battleId);
        f.drain();
    }

    /** 本人是 A 方（发起方）队长，对手队长是 {@link #RIVAL}。 */
    private BattleSettlementData.Builder settlement(long battleId, eBattleOutcome outcome, int rounds, JianghuWritTier tier) {
        return BattleSettlementData.newBuilder().setPlayerId(PLAYER).setBattleId(battleId)
                .setMatchMode(BattleConstants.MATCH_MODE_JIANGHU_DUEL).setOutcome(outcome).setTotalRounds(rounds)
                .setFinishedAtMs(f.clock.epochMillis())
                .setJianghuDuel(JianghuDuelBattleContext.newBuilder().setWritTier(tier.getNumber())
                        .setChallengerCaptainId(PLAYER).setChallengerCaptainName("玩家1001")
                        .setTargetCaptainId(RIVAL).setTargetCaptainName("QingFeng"));
    }

    /** 战斗中收到这份结算并应用，随后落盘（上一局没落盘不能备战下一局）。 */
    private void fightAndSettle(long battleId, BattleSettlementData settlement) {
        f.confirm(PLAYER, battleId, f.deadline());
        f.drain();
        var reply = f.deliver(settlement);
        f.drain();
        assertThat(BattleFixture.done(reply).getSettlement()).isEqualTo(SettlementDisposition.SETTLEMENT_APPLIED);
        assertThat(player.inBattle()).isFalse();
        f.completeSaves(ProgressResult.SAVED);
    }

    private CheckJianghuDuelEligibilityResponse eligibility(JianghuWritTier tier) {
        return f.jianghu.checkEligibility(f.world, CheckJianghuDuelEligibilityRequest.newBuilder()
                .addPlayerIds(PLAYER).addPlayerIds(999_999).setPayerPlayerId(PLAYER).setWritTier(tier.getNumber()).build());
    }

    private ClearJianghuDefeatMarkResponse clearMark(long requestId, JianghuClearMarkMode mode) {
        return f.jianghu.clearDefeatMark(f.world, player,
                ClearJianghuDefeatMarkRequest.newBuilder().setClientRequestId(requestId).setMode(mode).build(), bagView);
    }

    private void hangMark(long battleId) {
        assertThat(f.jianghu.applySettlement(player, settlement(battleId, eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN, 5, SILVER).build())
                .deferredReason()).isNull();
        assertThat(f.jianghu.profile(player).getHasActiveDefeatMark()).isTrue();
    }

    @Test
    void 百宝阁直购的两件江湖商品都是绑定的_恩怨页数得到() {
        player.wallet().add(Wallet.DIAMOND, 100);
        buy(305, 20, GOLD_WRIT);
        buy(306, 10, CLEAR_CHARM);
        assertThat(player.wallet().balance(Wallet.DIAMOND)).isEqualTo(70);
        var profile = f.jianghu.profile(player);
        assertThat(profile.getGoldWritItemCount()).isEqualTo(1);
        assertThat(profile.getClearCharmItemCount()).isEqualTo(1);
        assertThat(profile.getSilverWritCost()).isEqualTo(500);
        assertThat(profile.getSilverClearCost()).isEqualTo(1_000);
    }

    private void buy(int goodsId, long price, int itemId) {
        assertThat(f.spiritShop.buy(f.world, player, BuySpiritShopGoodsRequest.newBuilder().setClientRequestId(goodsId)
                .setGoodsId(goodsId).setCount(1).setExpectedCurrencyType(Wallet.DIAMOND).setExpectedUnitPrice(price)
                .addExpectedItems(SpiritShopItemEntry.newBuilder().setItemConfigId(itemId).setItemCount(1).setBound(true))
                .build(), bagView, f.clock.epochMillis()).getErrorMessage().getId()).isZero();
    }

    @Test
    void 资格查询只报在不在本节点与免战开关_付费方按档位看够不够() {
        player.wallet().add(Wallet.GOLD, 600);
        assertThat(f.jianghu.setRefuseStrangers(f.world, player, true).getProfile().getDuelRefuseStrangers()).isTrue();

        var silver = eligibility(SILVER);
        assertThat(silver.getErrorMessage().getId()).isZero();
        assertThat(silver.getPlayersList()).containsExactly(
                JianghuPlayerEligibilityEntry.newBuilder().setPlayerId(PLAYER).setOnlineOnNode(true).setDuelRefuseStrangers(true).build(),
                JianghuPlayerEligibilityEntry.newBuilder().setPlayerId(999_999).build());
        assertThat(silver.getPayerHasSufficientFee()).isTrue();
        assertThat(eligibility(GOLD).getPayerHasSufficientFee()).isFalse();
        grant(GOLD_WRIT, 1);
        assertThat(eligibility(GOLD).getPayerHasSufficientFee()).isTrue();

        var tooMany = CheckJianghuDuelEligibilityRequest.newBuilder();
        for (long id = 1; id <= JianghuService.MAX_ELIGIBILITY_PLAYERS + 1; id++) {
            tooMany.addPlayerIds(id);
        }
        assertThat(f.jianghu.checkEligibility(f.world, tooMany.build()).getErrorMessage().getId()).isEqualTo(INVALID_PARAMETER);
    }

    @Test
    void 资格查询的提供方_正常进逻辑线程_解析失败回1005_实例不符回NOT_HERE() throws Exception {
        SceneBattleProvider provider = new SceneBattleProvider(() -> f.battle, BattleFixture.SCENE_INSTANCE, f.logic, 1, Runnable::run,
                f.battleMetrics);
        ByteString request = CheckJianghuDuelEligibilityRequest.newBuilder().addPlayerIds(PLAYER).build().toByteString();

        var checked = provider.checkJianghuDuelEligibility(call(BattleFixture.SCENE_INSTANCE, request));
        assertThat(checked).isNotDone();
        f.drain();
        assertThat(CheckJianghuDuelEligibilityResponse.parseFrom(checked.join().getBody()).getPlayers(0).getOnlineOnNode()).isTrue();

        var garbage = provider.checkJianghuDuelEligibility(
                call(BattleFixture.SCENE_INSTANCE, ByteString.copyFrom(new byte[] {(byte) 0xFF, (byte) 0xFF}))).join();
        assertThat(garbage.getStatus()).isEqualTo(SceneBattleStatus.SCENE_BATTLE_HANDLED);
        assertThat(CheckJianghuDuelEligibilityResponse.parseFrom(garbage.getBody()).getErrorMessage().getId()).isEqualTo(INVALID_PARAMETER);
        assertThat(provider.checkJianghuDuelEligibility(call("scene-instance-old", request)).join().getStatus())
                .isEqualTo(SceneBattleStatus.SCENE_BATTLE_NOT_HERE);
        assertThat(f.count("game.scene.battle.rpc", "method", "duel_eligibility", "result", "handled")).isEqualTo(2);
    }

    private static SceneBattleCall call(String instance, ByteString body) {
        return SceneBattleCall.newBuilder().setTargetInstanceId(instance).setPlayerId(PLAYER).setBody(body).build();
    }

    @Test
    void 总开关关着_备战资格与洗尘都拒_免战偏好照常能改() {
        player.wallet().add(Wallet.GOLD, 2_000);
        f.jianghuRule = f.jianghuRule.toBuilder().setEnabled(0).build();
        assertThat(prepareTip(BATTLE, SILVER)).isEqualTo(DUEL_DISABLED);
        assertThat(player.inBattle()).isFalse();
        assertThat(eligibility(SILVER).getErrorMessage().getId()).isEqualTo(DUEL_DISABLED);
        assertThat(clearMark(1, JianghuClearMarkMode.JIANGHU_CLEAR_MARK_MODE_SILVER).getErrorMessage().getId()).isEqualTo(DUEL_DISABLED);
        f.jianghuRule = null;
        assertThat(prepareTip(BATTLE, SILVER)).as("表里没有这一行也按关闭处理").isEqualTo(DUEL_DISABLED);
        assertThat(f.jianghu.setRefuseStrangers(f.world, player, true).getErrorMessage().getId()).isZero();
        assertThat(f.gold(player)).isEqualTo(2_000);
    }

    @Test
    void 金帖备战只占住_取消放回_流局不扣_打完才扣一张() {
        assertThat(prepareTip(BATTLE, GOLD)).as("没有金帖").isEqualTo(INSUFFICIENT_FEE);
        grant(GOLD_WRIT, 1);

        var prepared = prepare(duel(BATTLE, GOLD));
        assertThat(BattleFixture.tipOf(prepared)).isZero();
        assertThat(prepared.getJianghuSilverFeeCharged()).isFalse();
        assertThat(player.battleReservations().totalReserved(GOLD_WRIT)).isEqualTo(1);
        assertThat(f.jianghu.profile(player).getGoldWritItemCount()).as("占住的那张不能再用").isZero();
        cancel(BATTLE);
        assertThat(f.jianghu.profile(player).getGoldWritItemCount()).isEqualTo(1);

        assertThat(prepareTip(BATTLE + 1, GOLD)).isZero();
        fightAndSettle(BATTLE + 1, settlement(BATTLE + 1, eBattleOutcome.BATTLE_OUTCOME_DRAW, 0, GOLD).build());
        assertThat(f.jianghu.profile(player).getGoldWritItemCount()).as("0 回合流局等同没打").isEqualTo(1);

        assertThat(prepareTip(BATTLE + 2, GOLD)).isZero();
        fightAndSettle(BATTLE + 2, settlement(BATTLE + 2, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 4, GOLD).build());
        assertThat(player.bags().bag(BagType.INVENTORY).total(GOLD_WRIT)).isZero();
        assertThat(player.battleReservations().isEmpty()).isTrue();
        var result = player.battleResults().findByBattleId(BATTLE + 2);
        assertThat(result.getItemsConsumedList()).singleElement().satisfies(item -> {
            assertThat(item.getItemTableId()).isEqualTo(GOLD_WRIT);
            assertThat(item.getCount()).isEqualTo(1);
        });
    }

    @Test
    void 生死状只结清战书_不发经验银两掉落与装备材料额度() {
        player.wallet().add(Wallet.GOLD, 1_000);
        assertThat(prepareTip(BATTLE, SILVER)).isZero();
        long health = player.attributes().health();
        fightAndSettle(BATTLE, settlement(BATTLE, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 6, SILVER)
                .setHealth(1).setMana(1).setGoldGain(300).setExpGain(900)
                .setManualActionRounds(6).setEffectiveCombatContribution(true).build());
        assertThat(f.gold(player)).as("预扣的 500 消耗掉，不发银两").isEqualTo(500);
        assertThat(player.jianghu().getPendingSilverFeeBattleId()).isZero();
        assertThat(player.attributes().health()).isEqualTo(health);
        var result = player.battleResults().findByBattleId(BATTLE);
        assertThat(result.getExpGain()).isZero();
        assertThat(result.getMaterialCreditUnitsAdded()).isZero();
        assertThat(result.getSeasonSealPointsAdded()).isZero();
    }

    @Test
    void 普通战书备战预扣_不够拒绝_同局不重复扣_取消退还一次() {
        player.wallet().add(Wallet.GOLD, 499);
        assertThat(prepareTip(BATTLE, SILVER)).isEqualTo(INSUFFICIENT_FEE);
        player.wallet().add(Wallet.GOLD, 701);
        assertThat(prepareTip(BATTLE, SILVER)).isZero();
        assertThat(f.gold(player)).isEqualTo(700);
        assertThat(player.jianghu().getPendingSilverFeeAmount()).isEqualTo(500);

        var again = f.jianghu.validatePrepareFee(player, BATTLE, duel(BATTLE, SILVER).getJianghuDuelFee());
        assertThat(again).isEqualTo(JianghuService.PrepareFee.NONE);
        assertThat(f.jianghu.commitPrepareSilverFee(player, BATTLE, 500, 1)).isZero();
        assertThat(f.gold(player)).isEqualTo(700);

        cancel(BATTLE);
        assertThat(f.gold(player)).isEqualTo(1_200);
        cancel(BATTLE);
        assertThat(f.gold(player)).isEqualTo(1_200);
    }

    @Test
    void 战书档位道具与价钱对不上规则表就拒绝() {
        player.wallet().add(Wallet.GOLD, 1_000);
        grant(GOLD_WRIT, 1);
        grant(CLEAR_CHARM, 1);
        for (var fee : new JianghuDuelPrepareFee.Builder[] {
                JianghuDuelPrepareFee.newBuilder().setWritTier(0).setSilverCost(500),
                JianghuDuelPrepareFee.newBuilder().setWritTier(SILVER.getNumber()).setSilverCost(1),
                JianghuDuelPrepareFee.newBuilder().setWritTier(GOLD.getNumber()).setItemConfigId(CLEAR_CHARM)}) {
            assertThat(BattleFixture.tipOf(prepare(duel(BATTLE, SILVER).toBuilder().setJianghuDuelFee(fee).build())))
                    .isEqualTo(INVALID_PARAMETER);
        }
        assertThat(player.inBattle()).isFalse();
        assertThat(f.gold(player)).isEqualTo(1_000);
    }

    @Test
    void 别局预扣的银两没结清_资格查询提前告知_金帖那一档不受影响() {
        player.wallet().add(Wallet.GOLD, 2_000);
        grant(GOLD_WRIT, 1);
        assertThat(f.jianghu.commitPrepareSilverFee(player, BATTLE, 500, Long.MAX_VALUE)).isZero();
        var before = player.jianghu();
        assertThat(eligibility(SILVER).getPayerSilverFeePending()).isTrue();
        assertThat(eligibility(SILVER).getPayerHasSufficientFee()).isFalse();
        assertThat(prepareTip(BATTLE + 1, SILVER)).isEqualTo(FEATURE_UNAVAILABLE);
        assertThat(f.jianghu.commitPrepareSilverFee(player, BATTLE + 1, 500, 1)).as("写锁期间别的局先扣了：提交时再核一次")
                .isEqualTo(FEATURE_UNAVAILABLE);
        assertThat(player.jianghu()).isEqualTo(before);
        assertThat(eligibility(GOLD).getPayerSilverFeePending()).isFalse();
        assertThat(eligibility(GOLD).getPayerHasSufficientFee()).isTrue();

        assertThat(f.jianghu.refundPendingSilverFee(player, BATTLE, "test")).isTrue();
        assertThat(eligibility(SILVER).getPayerHasSufficientFee()).isTrue();
        assertThat(prepareTip(BATTLE + 1, SILVER)).isZero();
    }

    @Test
    void 战败挂印记_赢了别人不清_重投不往后推_赢回原胜方才清() {
        long now = f.clock.epochMillis();
        BattleSettlementData loss = settlement(BATTLE, eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN, 5, GOLD).build();
        grant(GOLD_WRIT, 5);
        f.jianghu.applySettlement(player, loss);
        var profile = f.jianghu.profile(player);
        assertThat(profile.getHasActiveDefeatMark()).isTrue();
        assertThat(profile.getDefeatMarkExpiresAtMs()).isEqualTo(now + 1_800_000);
        assertThat(profile.getDefeatMarkWinnerId()).isEqualTo(RIVAL);
        assertThat(profile.getDefeatMarkWinnerName()).isEqualTo("QingFeng");
        assertThat(profile.getDefeatMarkStyleId()).as("金帖样式").isEqualTo(2);
        assertThat(profile.getDefeatMarkBattleId()).isEqualTo(BATTLE);

        f.advance(5_000);
        f.jianghu.applySettlement(player, loss);
        assertThat(f.jianghu.profile(player).getDefeatMarkExpiresAtMs()).isEqualTo(now + 1_800_000);

        var winOther = settlement(BATTLE + 1, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 5, SILVER);
        winOther.getJianghuDuelBuilder().setTargetCaptainId(STRANGER);
        f.jianghu.applySettlement(player, winOther.build());
        assertThat(f.jianghu.profile(player).getHasActiveDefeatMark()).isTrue();

        f.jianghu.applySettlement(player, settlement(BATTLE + 2, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 5, SILVER).build());
        assertThat(f.jianghu.profile(player).getHasActiveDefeatMark()).isFalse();

        hangMark(BATTLE + 3);
        f.advance(1_800_000);
        assertThat(f.jianghu.profile(player).getHasActiveDefeatMark()).as("离线照常走表，到点就没了").isFalse();
    }

    @Test
    void 两边都是同帮队伍时印记写对方帮名_赢回同一个帮就清() {
        var loss = settlement(BATTLE, eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN, 5, SILVER);
        loss.getJianghuDuelBuilder().setSideAGuildId(51).setSideAGuildName("甲帮").setSideBGuildId(52).setSideBGuildName("乙帮");
        f.jianghu.applySettlement(player, loss.build());
        var profile = f.jianghu.profile(player);
        assertThat(profile.getDefeatMarkIsGuildName()).isTrue();
        assertThat(profile.getDefeatMarkWinnerId()).isEqualTo(52);
        assertThat(profile.getDefeatMarkWinnerName()).isEqualTo("乙帮");
        assertThat(profile.getDefeatMarkStyleId()).isEqualTo(1);

        var revenge = loss.setBattleId(BATTLE + 1).setOutcome(eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN);
        revenge.getJianghuDuelBuilder().setTargetCaptainId(STRANGER);
        f.jianghu.applySettlement(player, revenge.build());
        assertThat(f.jianghu.profile(player).getHasActiveDefeatMark()).isFalse();
    }

    @Test
    void 角色过户后旧号主的印记与徽记作废_待退银两随角色走只退一次() {
        player.wallet().add(Wallet.GOLD, 1_200);
        long now = f.clock.epochMillis();
        assertThat(f.jianghu.commitPrepareSilverFee(player, BATTLE, 500, now + 60_000)).isZero();
        player.setJianghu(player.jianghu().toBuilder().setOwnerRevision(3)
                .setDefeatMarkExpiresAtMs(now + 1_800_000).setDefeatMarkWinnerId(RIVAL).setDefeatMarkBattleId(57_001)
                .setClearBadgeExpiresAtMs(now + 1_800_000).setClearBadgeStyleId(1).build());
        WorldTestAccess.bindOwnerRevision(player, 4);

        var hidden = f.jianghu.profile(player);
        assertThat(hidden.getHasActiveDefeatMark()).isFalse();
        assertThat(hidden.getHasActiveClearBadge()).isFalse();
        assertThat(clearMark(1, JianghuClearMarkMode.JIANGHU_CLEAR_MARK_MODE_SILVER).getErrorMessage().getId()).isEqualTo(NO_ACTIVE_MARK);

        f.jianghu.setRefuseStrangers(f.world, player, true);
        assertThat(player.jianghu().getOwnerRevision()).isEqualTo(4);
        assertThat(player.jianghu().getDefeatMarkExpiresAtMs()).isZero();
        assertThat(player.jianghu().getClearBadgeExpiresAtMs()).isZero();
        assertThat(player.jianghu().getPendingSilverFeeBattleId()).isEqualTo(BATTLE);
        assertThat(player.jianghu().getPendingSilverFeeReviewAfterMs()).isEqualTo(now + 60_000);

        assertThat(f.jianghu.refundPendingSilverFee(player, BATTLE, "test")).isTrue();
        assertThat(f.jianghu.refundPendingSilverFee(player, BATTLE, "test")).isFalse();
        assertThat(f.gold(player)).isEqualTo(1_200);
    }

    @Test
    void 清风洗尘_没有印记拒绝_银两与洗尘符各清一次_同键重放不再扣_换参数拒绝() {
        player.wallet().add(Wallet.GOLD, 2_500);
        grant(CLEAR_CHARM, 2);
        assertThat(clearMark(90_001, JianghuClearMarkMode.JIANGHU_CLEAR_MARK_MODE_SILVER).getErrorMessage().getId())
                .isEqualTo(NO_ACTIVE_MARK);

        hangMark(BATTLE);
        var silver = clearMark(90_002, JianghuClearMarkMode.JIANGHU_CLEAR_MARK_MODE_SILVER);
        assertThat(silver.getErrorMessage().getId()).isZero();
        assertThat(silver.getReplayed()).isFalse();
        assertThat(silver.getProfile().getHasActiveDefeatMark()).isFalse();
        assertThat(silver.getProfile().getHasActiveClearBadge()).as("徽记只随洗尘符送").isFalse();
        assertThat(f.gold(player)).isEqualTo(1_500);
        assertThat(clearMark(90_002, JianghuClearMarkMode.JIANGHU_CLEAR_MARK_MODE_SILVER).getReplayed()).isTrue();
        assertThat(f.gold(player)).isEqualTo(1_500);
        assertThat(clearMark(90_002, JianghuClearMarkMode.JIANGHU_CLEAR_MARK_MODE_ITEM_CHARM).getErrorMessage().getId())
                .isEqualTo(INVALID_PARAMETER);

        hangMark(BATTLE + 1);
        var charm = clearMark(90_003, JianghuClearMarkMode.JIANGHU_CLEAR_MARK_MODE_ITEM_CHARM);
        assertThat(charm.getErrorMessage().getId()).isZero();
        assertThat(charm.getProfile().getHasActiveDefeatMark()).isFalse();
        assertThat(charm.getProfile().getClearBadgeStyleId()).isEqualTo(1);
        assertThat(charm.getProfile().getClearBadgeExpiresAtMs()).isEqualTo(f.clock.epochMillis() + 1_800_000);
        assertThat(charm.getProfile().getClearCharmItemCount()).isEqualTo(1);
        assertThat(charm.hasBag()).isTrue();
        var replay = clearMark(90_003, JianghuClearMarkMode.JIANGHU_CLEAR_MARK_MODE_ITEM_CHARM);
        assertThat(replay.getReplayed()).isTrue();
        assertThat(replay.getProfile().getClearCharmItemCount()).isEqualTo(1);
    }

    @Test
    void 零回合流局退还预扣_作废结算退还且只退一次() {
        player.wallet().add(Wallet.GOLD, 1_000);
        assertThat(prepareTip(BATTLE, SILVER)).isZero();
        fightAndSettle(BATTLE, settlement(BATTLE, eBattleOutcome.BATTLE_OUTCOME_DRAW, 0, SILVER).build());
        assertThat(f.gold(player)).isEqualTo(1_000);
        assertThat(f.jianghu.profile(player).getHasActiveDefeatMark()).isFalse();

        assertThat(prepareTip(BATTLE + 1, SILVER)).isZero();
        assertThat(f.gold(player)).isEqualTo(500);
        fightAndSettle(BATTLE + 1, BattleSettlementData.newBuilder().setPlayerId(PLAYER).setBattleId(BATTLE + 1)
                .setMatchMode(BattleConstants.MATCH_MODE_JIANGHU_DUEL).setOutcome(eBattleOutcome.BATTLE_OUTCOME_VOID).build());
        assertThat(f.gold(player)).isEqualTo(1_000);
        assertThat(f.jianghu.refundPendingSilverFee(player, BATTLE + 1, "test")).isFalse();
        assertThat(f.gold(player)).isEqualTo(1_000);
    }

    @Test
    void 流局退款入不了账时整笔结算延后_什么都不改() {
        player.wallet().add(Wallet.GOLD, 1_000);
        assertThat(prepareTip(BATTLE, SILVER)).isZero();
        player.wallet().add(Wallet.GOLD, Long.MAX_VALUE - f.gold(player));
        var before = player.jianghu();
        var applied = f.jianghu.applySettlement(player, settlement(BATTLE, eBattleOutcome.BATTLE_OUTCOME_DRAW, 0, SILVER).build());
        assertThat(applied.deferredReason()).isNotNull();
        assertThat(player.jianghu()).isEqualTo(before);
        assertThat(f.gold(player)).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void 江湖状态随存档往返_待退银两与印记都在() {
        player.wallet().add(Wallet.GOLD, 1_000);
        hangMark(BATTLE);
        assertThat(f.jianghu.commitPrepareSilverFee(player, BATTLE + 1, 500, 123)).isZero();
        f.jianghu.setRefuseStrangers(f.world, player, true);
        PlayerState saved = BattleFixture.persistentState(player);
        assertThat(saved.getJianghu()).isEqualTo(player.jianghu());
        assertThat(f.enter(12, RIVAL, saved).jianghu()).isEqualTo(player.jianghu());
    }
}
