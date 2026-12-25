package com.game.scene.battle;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.proto.SettlementDisposition;
import com.game.discovery.battle.BattleRedis;
import com.game.scene.audit.AssetAudit.Reason;
import com.game.scene.battle.BattleFreeze.Phase;
import com.game.scene.battle.BattleSettlementService.Result;
import com.game.scene.battle.PlayerBattleService.BattleTerminalVerdict;
import com.game.scene.player.BagType;
import com.game.scene.testing.FakeBattleLocks.Op;
import com.game.scene.world.PlayerRepository.ProgressResult;
import com.game.scene.world.ScenePlayer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * FIGHTING 冻结到期与道具预留按 SQL 终局收尾（基线 {@code battle_freeze_hold_test.cpp}）：不会再有结算才解冻 / 释放；结算可能还会来（含没问到）就
 * 一拍一拍地续，冻结最多续到上限，预留没有上限；同一局同时只有一条查询在途，迟迟不回按没问到处理。没接终局复核时的旧规则见 {@link BattleReaperTest}。
 */
class BattleFreezeHoldTest {

    private static final long PLAYER = 1001;
    private static final long X = 7;
    private static final long GOLD = 100;
    private static final int POTION = 10;
    /** 冻结到期时刻、续冻上限相对进战斗时刻的偏移。 */
    private static final long EXPIRY = BattleFixture.BATTLE_MILLIS + BattleFixture.OUTCOME_WINDOW_MILLIS;
    private static final long CAP = EXPIRY + BattleFreeze.MAX_FIGHTING_EXTEND_MS;
    private static final long TICK = BattleRedis.REAPER_INTERVAL.toMillis();

    private final BattleFixture f = new BattleFixture();
    /** 问过的局，按次序；{@link #queries} 是还没回答的那几条。 */
    private final List<Long> asked = new ArrayList<>();
    private final Deque<CompletableFuture<BattleTerminalVerdict>> queries = new ArrayDeque<>();
    private boolean matchReachable = true;

    @BeforeEach
    void setUp() {
        f.battle.withBattleTerminalReviewer(battleId -> {
            if (!matchReachable) {
                throw new IllegalStateException("match unreachable");
            }
            var query = new CompletableFuture<BattleTerminalVerdict>();
            asked.add(battleId);
            queries.add(query);
            return query;
        });
    }

    /** 带着 5 瓶药进战斗，清掉记录。 */
    private ScenePlayer fightingPlayer() {
        ScenePlayer player = f.enter(11, PLAYER);
        assertThat(f.bags.addItems(player, BagType.INVENTORY, Map.of(POTION, 5L), Reason.GM_GRANT, 0, "").ok()).isTrue();
        f.fighting(PLAYER, X);
        assertThat(player.battleReservations().has(X)).isTrue();
        f.locks.clearCalls();
        f.sink.clear();
        return player;
    }

    private void advanceAndReap(long millis) {
        f.advance(millis);
        f.reap();
    }

    private void answer(BattleTerminalVerdict verdict) {
        queries.remove().complete(verdict);
        f.drain();
    }

    private double events(String event) {
        return f.count("game.scene.battle.freeze.events", "event", event);
    }

    private double expired() {
        return f.count("game.scene.battle.freeze.expired", "phase", "fighting");
    }

    @Test
    void 终局已提交而结算没到_续冻并把锁续到上限_回答前不重复问_下一拍再问() {
        ScenePlayer player = fightingPlayer();
        advanceAndReap(EXPIRY);
        assertThat(asked).as("到期那一刻还不算过期").isEmpty();
        advanceAndReap(1);
        assertThat(asked).containsExactly(X);
        assertThat(player.inBattle()).as("回答之前不动").isTrue();
        advanceAndReap(1);
        assertThat(asked).as("同一局至多一条在途").containsExactly(X);

        answer(BattleTerminalVerdict.COMPLETE);
        assertThat(player.inBattle()).isTrue();
        assertThat(events("held_complete")).isEqualTo(1);
        assertThat(f.locks.ops()).as("不删锁").containsExactly(Op.HOLD);
        assertThat(f.locks.last(Op.HOLD).longArg("hold"))
                .isEqualTo((CAP - EXPIRY - 2) / 1000 + BattleRedis.LOCK_EXTRA_TTL_SEC);
        assertThat(f.locks.lockTtlSec(PLAYER)).as("锁活过续冻上限").isGreaterThan((CAP - EXPIRY - 2) / 1000);

        advanceAndReap(TICK);
        assertThat(asked).containsExactly(X, X);
    }

    @Test
    void 越过续冻上限_不再问也不等在途的回答_只解冻_道具预留留给复核() {
        ScenePlayer player = fightingPlayer();
        advanceAndReap(CAP);
        assertThat(asked).as("上限那一刻还照常问").containsExactly(X);
        assertThat(player.inBattle()).isTrue();

        advanceAndReap(1);
        assertThat(player.inBattle()).isFalse();
        assertThat(events("cap_reached")).isEqualTo(1);
        assertThat(expired()).isEqualTo(1);
        assertThat(f.locks.ops()).containsExactly(Op.DELETE_IF_MATCH);
        assertThat(player.battleReservations().has(X)).as("结算仍可能晚到，到了从预留里扣").isTrue();
        assertThat(asked).as("同一拍就由预留复核接手").containsExactly(X, X);

        queries.remove();
        answer(BattleTerminalVerdict.COMPLETE);
        assertThat(player.battleReservations().has(X)).isTrue();
        advanceAndReap(TICK);
        answer(BattleTerminalVerdict.ABORTED);
        assertThat(player.battleReservations().isEmpty()).isTrue();
        assertThat(expired()).as("冻结早就没了，不重复解").isEqualTo(1);
    }

    @Test
    void 没问到就续冻_发不出去与回答失败都算_同样受上限约束() {
        ScenePlayer player = fightingPlayer();
        matchReachable = false;
        advanceAndReap(EXPIRY + 1);
        assertThat(player.inBattle()).isTrue();
        assertThat(events("held_unknown")).isEqualTo(1);
        assertThat(f.count("game.scene.battle.terminal.query.unknown")).as("没发出去不算查不到").isZero();
        assertThat(f.locks.ops()).containsExactly(Op.HOLD);

        matchReachable = true;
        advanceAndReap(TICK);
        queries.remove().completeExceptionally(new IllegalStateException("bad reply signature"));
        f.drain();
        assertThat(player.inBattle()).isTrue();
        assertThat(events("held_unknown")).isEqualTo(2);
        assertThat(f.count("game.scene.battle.terminal.query.unknown")).isEqualTo(1);

        matchReachable = false;
        advanceAndReap(CAP - EXPIRY);
        assertThat(player.inBattle()).isFalse();
        assertThat(events("cap_reached")).isEqualTo(1);
        assertThat(f.locks.count(Op.DELETE_IF_MATCH)).isEqualTo(1);
    }

    /** ABORT 与没有可裁决原件的旧局都不会再有结算：到期那一拍就放，道具预留在同一个回答里一起收尾。 */
    @ParameterizedTest
    @EnumSource(value = BattleTerminalVerdict.class, names = {"ABORTED", "NOT_FOUND"})
    void 不会再有结算_到期就解冻并释放道具预留(BattleTerminalVerdict verdict) {
        ScenePlayer player = fightingPlayer();
        advanceAndReap(EXPIRY + 1);
        answer(verdict);
        assertThat(player.inBattle()).isFalse();
        assertThat(player.battleReservations().isEmpty()).isTrue();
        assertThat(f.locks.ops()).containsExactly(Op.DELETE_IF_MATCH);
        assertThat(expired()).isEqualTo(1);
        assertThat(events("held_complete") + events("held_pending") + events("held_unknown") + events("cap_reached")).isZero();
    }

    @Test
    void 有原件而终局还没落定_续冻_落定为ABORT才放() {
        ScenePlayer player = fightingPlayer();
        advanceAndReap(EXPIRY + 1);
        answer(BattleTerminalVerdict.PENDING);
        assertThat(player.inBattle()).isTrue();
        assertThat(events("held_pending")).isEqualTo(1);
        assertThat(f.locks.ops()).containsExactly(Op.HOLD);

        advanceAndReap(TICK);
        answer(BattleTerminalVerdict.ABORTED);
        assertThat(player.inBattle()).isFalse();
        assertThat(f.locks.count(Op.DELETE_IF_MATCH)).isEqualTo(1);
    }

    @Test
    void 结算已在本实例应用过_到期直接解冻_不必问() {
        ScenePlayer player = f.enter(11, PLAYER);
        assertThat(f.settlements.apply(f.world, player, BattleFixture.settlement(PLAYER, X, GOLD).build())).isEqualTo(Result.APPLIED);
        BattleFixture.setFreeze(player, new BattleFreeze(X, BattleFixture.BATTLE_NODE, Phase.FIGHTING, f.deadline(), 0, true));
        advanceAndReap(EXPIRY + 1);
        assertThat(player.inBattle()).isFalse();
        assertThat(asked).isEmpty();
        assertThat(f.gold(player)).isEqualTo(GOLD);
    }

    @Test
    void 查询在途时结算到了并进了下一局_迟到的回答不动下一局() {
        ScenePlayer player = fightingPlayer();
        advanceAndReap(EXPIRY + 1);
        var settled = f.deliver(BattleFixture.settlement(PLAYER, X, GOLD).build());
        f.drain();
        assertThat(BattleFixture.done(settled).getSettlement()).isEqualTo(SettlementDisposition.SETTLEMENT_APPLIED);
        f.completeSaves(ProgressResult.SAVED);
        f.fighting(PLAYER, X + 1);
        f.locks.clearCalls();

        answer(BattleTerminalVerdict.ABORTED);
        assertThat(BattleFixture.freeze(player).battleId()).isEqualTo(X + 1);
        assertThat(player.battleReservations().has(X + 1)).isTrue();
        assertThat(f.locks.calls()).isEmpty();
        assertThat(f.gold(player)).isEqualTo(GOLD);
    }

    /** 每拍 30 s、单次期限 6 s：在途超过 36 s 就是回答丢了，摘掉登记按没问到处理，下一拍重新问；真的迟到的回答照样算数。墙钟跳变不算。 */
    @Test
    void 查询迟迟不回_按没问到续冻_下一拍重新问_迟到的回答照样算数() {
        ScenePlayer player = fightingPlayer();
        advanceAndReap(EXPIRY + 1);
        f.clock.setEpochMillis(f.clock.epochMillis() + 60_000);
        f.reap();
        advanceAndReap(TICK);
        assertThat(events("query_lost")).as("只过了 30 s，墙钟往前跳不算").isZero();
        assertThat(asked).hasSize(1);

        advanceAndReap(TICK);
        assertThat(events("query_lost")).isEqualTo(1);
        assertThat(events("held_unknown")).isEqualTo(1);
        assertThat(player.inBattle()).isTrue();
        assertThat(asked).as("判丢的那一拍不问").hasSize(1);
        advanceAndReap(TICK);
        assertThat(asked).hasSize(2);

        answer(BattleTerminalVerdict.ABORTED);
        assertThat(player.inBattle()).isFalse();
        answer(BattleTerminalVerdict.COMPLETE);
        assertThat(player.inBattle()).isFalse();
        assertThat(expired()).isEqualTo(1);
    }

    @Test
    void 没有冻结的道具预留_只有不会再有结算才释放_没有上限_超过上限每十分钟告警一次() {
        ScenePlayer player = f.enter(11, PLAYER);
        assertThat(f.bags.addItems(player, BagType.INVENTORY, Map.of(POTION, 5L), Reason.GM_GRANT, 0, "").ok()).isTrue();
        assertThat(player.battleReservations().reserve(X, f.clock.epochMillis(), Map.of(POTION, 2L),
                player.bags().bag(BagType.INVENTORY))).isTrue();
        for (BattleTerminalVerdict verdict : List.of(BattleTerminalVerdict.COMPLETE, BattleTerminalVerdict.PENDING)) {
            advanceAndReap(TICK);
            answer(verdict);
            assertThat(player.battleReservations().has(X)).as("%s", verdict).isTrue();
        }
        assertThat(events("item_hold_overdue")).isZero();

        advanceAndReap(BattleFreeze.MAX_FIGHTING_EXTEND_MS - 2 * TICK + 1);
        assertThat(events("item_hold_overdue")).isEqualTo(1);
        answer(BattleTerminalVerdict.COMPLETE);
        advanceAndReap(TICK);
        assertThat(events("item_hold_overdue")).as("同一个十分钟里不重复报").isEqualTo(1);
        answer(BattleTerminalVerdict.COMPLETE);
        assertThat(player.battleReservations().has(X)).isTrue();

        advanceAndReap(600_000 - TICK);
        assertThat(events("item_hold_overdue")).isEqualTo(2);
        answer(BattleTerminalVerdict.NOT_FOUND);
        assertThat(player.battleReservations().isEmpty()).isTrue();
        assertThat(player.bags().bag(BagType.INVENTORY).total(POTION)).as("释放只是放开，不动数量").isEqualTo(5);
        assertThat(player.inBattle()).isFalse();
    }

    @Test
    void 取消备战当场释放这一局的道具预留() {
        ScenePlayer player = f.enter(11, PLAYER);
        assertThat(f.bags.addItems(player, BagType.INVENTORY, Map.of(POTION, 5L), Reason.GM_GRANT, 0, "").ok()).isTrue();
        f.prepared(PLAYER, X);
        assertThat(player.battleReservations().totalReserved(POTION)).isEqualTo(5);
        f.cancel(PLAYER, X);
        f.drain();
        assertThat(player.battleReservations().isEmpty()).isTrue();
        assertThat(asked).isEmpty();
    }
}
