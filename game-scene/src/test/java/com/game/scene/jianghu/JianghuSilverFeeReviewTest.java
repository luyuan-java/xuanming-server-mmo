package com.game.scene.jianghu;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.proto.SettlementDisposition;
import com.game.battle.engine.BattleConstants;
import com.game.proto.BattleSettlementData;
import com.game.proto.CancelBattlePrepareRequest;
import com.game.proto.JianghuDuelPrepareFee;
import com.game.proto.PrepareBattleRequest;
import com.game.proto.PrepareBattleResponse;
import com.game.proto.eBattleOutcome;
import com.game.proto.match.JianghuWritTier;
import com.game.scene.audit.AssetAudit.Reason;
import com.game.scene.battle.BattleFixture;
import com.game.scene.battle.BattleFreeze;
import com.game.scene.battle.PlayerBattleService.BattleTerminalVerdict;
import com.game.scene.player.BagType;
import com.game.scene.player.Wallet;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.WorldTestAccess;
import com.game.table.CommonErrorTip;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 普通战书预扣的银两按 SQL 终局收尾（基线 {@code battle_freeze_hold_test.cpp} 的 {@code BattleSilverFeeReviewTest}）：冻结已经不在、复核时刻已过，
 * ABORT / 没有可裁决原件才退，其余留着；同一局只问一次；只退一次；玩家不可改时不动；入不了账标记留着下一拍再退。
 */
class JianghuSilverFeeReviewTest {

    private static final long PLAYER = 1001;
    private static final long BATTLE = 7001;
    private static final long START_SILVER = 2_000;
    private static final long FEE = 500;
    /** 正式物品表：可叠加、battle_usable。 */
    private static final int POTION = 10;
    private static final int FEATURE_UNAVAILABLE = CommonErrorTip.common_error.kFeatureUnavailable_VALUE;
    private static final long REAPER_TICK_MS = 30_000;

    private final BattleFixture f = new BattleFixture();
    private final ScenePlayer player = f.enter(11, PLAYER);
    /** 发出去还没回答的终局查询，按次序。 */
    private final Deque<CompletableFuture<BattleTerminalVerdict>> queries = new ArrayDeque<>();

    @BeforeEach
    void setUp() {
        player.wallet().add(Wallet.GOLD, START_SILVER);
        f.battle.withBattleTerminalReviewer(battleId -> {
            var query = new CompletableFuture<BattleTerminalVerdict>();
            queries.add(query);
            return query;
        });
    }

    private PrepareBattleRequest silverDuel(long battleId) {
        return f.prepareRequest(PLAYER, battleId).toBuilder()
                .setMatchMode(BattleConstants.MATCH_MODE_JIANGHU_DUEL)
                .setJianghuDuelFee(JianghuDuelPrepareFee.newBuilder().setDuelInviteId(battleId + 1)
                        .setWritTier(JianghuWritTier.JIANGHU_WRIT_TIER_SILVER_VALUE).setSilverCost(FEE))
                .build();
    }

    private PrepareBattleResponse prepare(PrepareBattleRequest request) {
        var reply = f.battle.prepare(request);
        f.drain();
        return BattleFixture.done(reply);
    }

    /** 备战成功并预扣，随后备战到期：冻结没了，待退标记还在（取消没送到在线实例也是这个样子）。时钟停在复核时刻。 */
    private void chargedAndPrepareExpired() {
        long reviewAfterMs = BattleFreeze.fightingReleaseAtMs(f.deadline());
        assertThat(BattleFixture.tipOf(prepare(silverDuel(BATTLE)))).isZero();
        assertThat(f.gold(player)).isEqualTo(START_SILVER - FEE);
        assertThat(player.jianghu().getPendingSilverFeeReviewAfterMs()).as("复核时刻 = FIGHTING 冻结的到期时刻").isEqualTo(reviewAfterMs);
        f.advance(BattleFixture.PREPARE_MILLIS + 1);
        f.reap();
        assertThat(player.inBattle()).isFalse();
        assertThat(queries).as("复核时刻之前不问").isEmpty();
        f.advance(reviewAfterMs - f.clock.epochMillis());
    }

    private void nextTick() {
        f.advance(REAPER_TICK_MS);
        f.reap();
    }

    private void answer(BattleTerminalVerdict verdict) {
        assertThat(queries).as("恰有一条在途查询").hasSize(1);
        queries.poll().complete(verdict);
        f.drain();
    }

    private void cancel() {
        f.battle.cancel(CancelBattlePrepareRequest.newBuilder().setPlayerId(PLAYER).setBattleId(BATTLE)
                .setSkipJianghuSilverRefund(true).build());
        f.drain();
    }

    private boolean feePending() {
        return player.jianghu().getPendingSilverFeeBattleId() == BATTLE;
    }

    private double feeConsumed() {
        return f.count("game.scene.battle.duel.fee.consumed");
    }

    @Test
    void 预留与待退银两同一局只问一次_只有ABORT才退且只退一次() {
        chargedAndPrepareExpired();
        assertThat(f.bags.addItems(player, BagType.INVENTORY, Map.of(POTION, 5L), Reason.GM_GRANT, 0, "").ok()).isTrue();
        assertThat(player.battleReservations().reserve(BATTLE, f.clock.epochMillis(), Map.of(POTION, 2L),
                player.bags().bag(BagType.INVENTORY))).isTrue();

        f.reap();
        assertThat(queries).as("复核时刻当刻也不问").isEmpty();

        for (BattleTerminalVerdict verdict : List.of(BattleTerminalVerdict.COMPLETE, BattleTerminalVerdict.PENDING)) {
            nextTick();
            answer(verdict);
            assertThat(feePending()).as("%s 不退", verdict).isTrue();
            assertThat(player.battleReservations().has(BATTLE)).as("%s 不放预留", verdict).isTrue();
            assertThat(f.gold(player)).isEqualTo(START_SILVER - FEE);
        }
        nextTick();
        queries.poll().completeExceptionally(new IllegalStateException("terminal query failed"));
        f.drain();
        assertThat(feePending()).as("没问到不是结论").isTrue();

        nextTick();
        answer(BattleTerminalVerdict.ABORTED);
        assertThat(player.battleReservations().has(BATTLE)).isFalse();
        assertThat(feePending()).isFalse();
        assertThat(f.gold(player)).isEqualTo(START_SILVER);

        cancel();
        nextTick();
        assertThat(queries).as("收尾之后不再问").isEmpty();
        assertThat(f.gold(player)).as("迟到的取消不再退").isEqualTo(START_SILVER);
        assertThat(feeConsumed()).as("正常退费不计缺陷").isZero();
    }

    @Test
    void 这一局的冻结还在时归冻结那条路_冻结没了才复核_没有原件也退() {
        assertThat(BattleFixture.tipOf(prepare(silverDuel(BATTLE)))).isZero();
        f.confirm(PLAYER, BATTLE, f.deadline());
        f.drain();
        player.setJianghu(player.jianghu().toBuilder().setPendingSilverFeeReviewAfterMs(1).build());

        nextTick();
        assertThat(queries).isEmpty();

        BattleFixture.setFreeze(player, null);
        nextTick();
        answer(BattleTerminalVerdict.NOT_FOUND);
        assertThat(feePending()).isFalse();
        assertThat(f.gold(player)).isEqualTo(START_SILVER);
    }

    @Test
    void FIGHTING到期终局ABORT_冻结与待退银两一个回答里收尾() {
        long deadline = f.deadline();
        assertThat(BattleFixture.tipOf(prepare(silverDuel(BATTLE)))).isZero();
        f.confirm(PLAYER, BATTLE, deadline);
        f.drain();
        f.advance(BattleFreeze.fightingReleaseAtMs(deadline) - f.clock.epochMillis() + 1);
        f.reap();
        answer(BattleTerminalVerdict.ABORTED);
        assertThat(player.inBattle()).isFalse();
        assertThat(feePending()).isFalse();
        assertThat(f.gold(player)).isEqualTo(START_SILVER);

        nextTick();
        assertThat(queries).isEmpty();
    }

    @Test
    void 交出中不查也不动_入账失败保留标记下一拍再退() {
        chargedAndPrepareExpired();
        WorldTestAccess.startFreezing(player);
        nextTick();
        assertThat(queries).as("不可改的玩家不复核").isEmpty();

        WorldTestAccess.clearSwitch(player);
        nextTick();
        WorldTestAccess.startFreezing(player);
        answer(BattleTerminalVerdict.ABORTED);
        assertThat(feePending()).as("回答到了但正在交出：不动存档").isTrue();
        assertThat(f.jianghu.refundPendingSilverFee(player, BATTLE, "test")).isFalse();
        assertThat(f.gold(player)).isEqualTo(START_SILVER - FEE);
        WorldTestAccess.clearSwitch(player);

        long room = Long.MAX_VALUE - 100 - f.gold(player);
        player.wallet().add(Wallet.GOLD, room);
        nextTick();
        answer(BattleTerminalVerdict.ABORTED);
        assertThat(feePending()).as("先入账再清标记：溢出时标记留着").isTrue();
        assertThat(f.gold(player)).isEqualTo(Long.MAX_VALUE - 100);

        player.wallet().deduct(Wallet.GOLD, room);
        nextTick();
        answer(BattleTerminalVerdict.ABORTED);
        assertThat(feePending()).isFalse();
        assertThat(f.gold(player)).isEqualTo(START_SILVER);
    }

    @Test
    void 作废结算退款入不了账照常应用_标记留着由终局复核退() {
        chargedAndPrepareExpired();
        long room = Long.MAX_VALUE - f.gold(player);
        player.wallet().add(Wallet.GOLD, room);
        f.locks.putLock(PLAYER, BATTLE, BattleFixture.BATTLE_NODE, "F", f.deadline(), 0, 600);
        var reply = f.deliver(BattleSettlementData.newBuilder().setPlayerId(PLAYER).setBattleId(BATTLE)
                .setMatchMode(BattleConstants.MATCH_MODE_JIANGHU_DUEL).setOutcome(eBattleOutcome.BATTLE_OUTCOME_VOID).build());
        f.drain();
        assertThat(BattleFixture.done(reply).getSettlement()).isEqualTo(SettlementDisposition.SETTLEMENT_APPLIED);
        assertThat(feePending()).as("入不了账：标记留着").isTrue();

        player.wallet().deduct(Wallet.GOLD, room);
        nextTick();
        answer(BattleTerminalVerdict.ABORTED);
        assertThat(feePending()).isFalse();
        assertThat(f.gold(player)).isEqualTo(START_SILVER);
        assertThat(feeConsumed()).isZero();
    }

    @Test
    void 终局COMPLETE而结算早已在本实例应用过_清标记不退并计一次() {
        chargedAndPrepareExpired();
        player.battleLedger().record(BATTLE, f.clock.epochMillis());
        nextTick();
        answer(BattleTerminalVerdict.COMPLETE);
        assertThat(feePending()).isFalse();
        assertThat(f.gold(player)).as("打过的这一局不退").isEqualTo(START_SILVER - FEE);
        assertThat(feeConsumed()).isEqualTo(1.0);

        nextTick();
        assertThat(queries).isEmpty();
        assertThat(feeConsumed()).isEqualTo(1.0);
    }

    @Test
    void 别局未结清拒新备战且标记不变_获取封禁不挡退费_取消忽略废弃的跳过标志() {
        chargedAndPrepareExpired();
        assertThat(BattleFixture.tipOf(prepare(silverDuel(BATTLE + 10)))).isEqualTo(FEATURE_UNAVAILABLE);
        assertThat(player.inBattle()).isFalse();
        assertThat(feePending()).isTrue();
        assertThat(f.gold(player)).isEqualTo(START_SILVER - FEE);

        player.wallet().block(Wallet.GOLD);
        nextTick();
        answer(BattleTerminalVerdict.ABORTED);
        assertThat(f.gold(player)).as("退还不是新增收入").isEqualTo(START_SILVER);
        player.wallet().unblock(Wallet.GOLD);

        assertThat(BattleFixture.tipOf(prepare(silverDuel(BATTLE)))).isZero();
        assertThat(f.gold(player)).isEqualTo(START_SILVER - FEE);
        cancel();
        assertThat(player.inBattle()).isFalse();
        assertThat(feePending()).isFalse();
        assertThat(f.gold(player)).as("scene 是唯一退款方").isEqualTo(START_SILVER);
    }
}
