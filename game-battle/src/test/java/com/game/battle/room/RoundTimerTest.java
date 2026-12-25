package com.game.battle.room;

import static com.game.battle.room.RoomHarness.A;
import static com.game.battle.room.RoomHarness.B;
import static com.game.battle.room.RoomHarness.C;
import static com.game.battle.room.RoomHarness.D;
import static com.game.battle.room.RoomHarness.MONSTER;
import static org.assertj.core.api.Assertions.assertThat;

import com.game.battle.engine.BattleConstants;
import com.game.battle.room.RoomHarness.FakeLink;
import com.game.battle.testing.FakeBattleData;
import com.game.proto.AddObserverRequest;
import com.game.proto.BaseAttributesComp;
import com.game.proto.BattleActorState;
import com.game.proto.BattleEndS2C;
import com.game.proto.BattlePetSnapshot;
import com.game.proto.BattleSettlementData;
import com.game.proto.BattleStateS2C;
import com.game.proto.CreateBattleRequest;
import com.game.proto.SetAutoBattleRequest;
import com.game.proto.SetAutoBattleResponse;
import com.game.proto.SpectateEndS2C;
import com.game.proto.SubmitBattleActionRequest;
import com.game.proto.SubmitBattleActionResponse;
import com.game.proto.TurnResultS2C;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.game.proto.eBattleActionType;
import com.game.proto.eBattleEventType;
import com.game.proto.eBattleOutcome;
import com.game.proto.eBattleTicketRole;
import com.game.proto.eSpectateEndReason;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 回合的三个阶段（收集指令 / 本回合战斗 / 回合结束）、开打时机与正常收尾（battle-node-spec §4.4、§4.6、§13.2）。 */
class RoundTimerTest {

    private static final int TURN = 139;
    private static final int END = 150;
    private static final int SPECTATE_STATE = 161;
    private static final int SPECTATE_TURN = 158;
    private static final int SPECTATE_END = 166;

    private final RoomHarness h = new RoomHarness();

    private void addObserver(long battleId, long observerId) {
        assertThat(h.addObserver(AddObserverRequest.newBuilder()
                .setBattleId(battleId)
                .setObserverPlayerId(observerId)
                .setRouting(RoomHarness.observerRouting(observerId, 900))
                .setObserverName("观众")
                .build()).hasErrorMessage()).isFalse();
    }

    private SubmitBattleActionResponse submit(long battleId, long playerId, com.game.proto.BattleAction action) {
        return h.service().submit(playerId, SubmitBattleActionRequest.newBuilder().setBattleId(battleId).setAction(action).build());
    }

    private SetAutoBattleResponse setAuto(long battleId, long playerId, boolean enabled) {
        SetAutoBattleResponse reply = h.service().setAuto(
                playerId, SetAutoBattleRequest.newBuilder().setBattleId(battleId).setEnabled(enabled).build());
        assertThat(reply.hasErrorMessage()).isFalse();
        return reply;
    }

    private double rounds(String trigger) {
        return h.counter("game.battle.rounds", "trigger", trigger);
    }

    private static TurnResultS2C lastTurn(FakeLink link) {
        return link.parsed(TURN, TurnResultS2C.parser()).getLast();
    }

    /** 刚结算的回合出手 {@code acts} 次：战斗阶段每次 1.5 秒，接 3 秒回合结束，再收 25 秒指令。 */
    private void assertRoundTimes(BattleStateS2C state, int acts) {
        long roundEndStart = h.now() + acts * 1_500L;
        assertThat(state.getServerTimeMs()).isEqualTo(h.now());
        assertThat(state.getRoundEndStartMs()).isEqualTo(roundEndStart);
        assertThat(state.getActionWindowStartMs()).isEqualTo(roundEndStart + 3_000);
        assertThat(state.getActionDeadlineMs()).isEqualTo(roundEndStart + 3_000 + 25_000);
    }

    private static BattleActorState actor(TurnResultS2C result, long actorId) {
        return result.getState().getActorsList().stream().filter(a -> a.getActorId() == actorId).findFirst().orElseThrow();
    }

    @Test
    void 首领试炼的手动窗口收紧到18秒() {
        h.data.addDungeon(90).setTimeLimit(3600).setBossTrialKind(BattleConstants.BOSS_TRIAL_KIND_BREAK_REJUV);
        h.data.setDungeonMonsters(90, 71);
        h.create(h.pve(9020, A).setBattleConfigId(90));

        BattleRoom room = h.service().room(9020);
        assertThat(room.actionDeadlineMs - room.actionWindowStartMs).isEqualTo(18_000);
    }

    @Test
    void 窗口25秒到期结算_每个参战者一条裁剪过的139_观众一条158_三个时刻按出手次数排() {
        assertThat(BattleConstants.ACTION_TIMEOUT_MS).as("同 C++ kActionTimeoutMs").isEqualTo(25_000);
        h.create(h.pvp(2001, A, B));
        addObserver(2001, C);
        FakeLink a = h.connect(2001, A, eBattleTicketRole.BATTLE_TICKET_ROLE_PARTICIPANT);
        FakeLink b = h.connect(2001, B, eBattleTicketRole.BATTLE_TICKET_ROLE_PARTICIPANT);
        FakeLink c = h.connect(2001, C, eBattleTicketRole.BATTLE_TICKET_ROLE_OBSERVER);
        // A 放带冷却的技能，B 不提交：窗口到期才结算
        assertThat(submit(2001, A, RoomHarness.skill(FakeBattleData.SKILL_DAMAGE, B)).hasErrorMessage()).isFalse();
        h.clearLog();

        h.scheduler.advance(BattleConstants.ACTION_TIMEOUT_MS - 1);
        assertThat(h.trace()).as("窗口没到：只有每 10 秒一次的确认补发").containsOnly("confirm:5001", "confirm:5002");
        h.clearLog();
        h.scheduler.advance(1);

        assertThat(h.trace()).containsExactly("frame:5001:139", "frame:5002:139", "frame:5003:158");
        TurnResultS2C forA = lastTurn(a);
        TurnResultS2C forB = lastTurn(b);
        TurnResultS2C forC = c.parsed(SPECTATE_TURN, TurnResultS2C.parser()).get(0);
        assertThat(forA.getRoundIndex()).isEqualTo(1);
        assertThat(forA.getState().getRoundIndex()).isEqualTo(2);
        assertRoundTimes(forA.getState(), 2);
        assertRoundTimes(forC.getState(), 2);
        assertThat(forA.getActionOrderList()).isNotEmpty().isEqualTo(forB.getActionOrderList()).isEqualTo(forC.getActionOrderList());
        assertThat(actor(forA, A).getSkillCooldownRoundsMap()).as("本人的冷却保留").containsKey(FakeBattleData.SKILL_DAMAGE);
        assertThat(actor(forB, A).getSkillCooldownRoundsMap()).as("对手的冷却被清掉").isEmpty();
        assertThat(forC.getState().getActorsList()).allSatisfy(x -> assertThat(x.getSkillCooldownRoundsMap()).isEmpty());
        assertThat(forA.getState().getSelfItemsList()).hasSize(1);
        assertThat(forC.getState().getSelfItemsList()).isEmpty();
        assertThat(forA.getEventsList()).isEqualTo(forC.getEventsList());
        assertThat(rounds("timeout")).isEqualTo(1);
        assertThat(rounds("all_ready")).isZero();
    }

    @Test
    void 指令齐了立刻开打_应答先于139_旧窗口原到期时刻不再结算一次() {
        h.create(h.pvp(2002, A, B));
        FakeLink a = h.connect(2002, A, eBattleTicketRole.BATTLE_TICKET_ROLE_PARTICIPANT);
        h.scheduler.advance(1000);

        submit(2002, A, RoomHarness.action(eBattleActionType.BATTLE_ACTION_ATTACK, B));
        h.scheduler.advance(0);
        assertThat(a.messageIds()).as("只有一人提交，不结算").isEmpty();
        submit(2002, B, RoomHarness.action(eBattleActionType.BATTLE_ACTION_ATTACK, A));
        assertThat(a.messageIds()).as("不在提交的调用栈里结算：应答先发出去").isEmpty();
        h.scheduler.advance(0);

        assertThat(a.messageIds()).containsExactly(TURN);
        TurnResultS2C first = lastTurn(a);
        assertRoundTimes(first.getState(), 2);
        h.scheduler.advanceTo(RoomHarness.T0 + BattleConstants.ACTION_TIMEOUT_MS);
        assertThat(a.messageIds()).as("旧窗口已取消").hasSize(1);
        h.scheduler.advanceTo(first.getState().getActionDeadlineMs() - 1);
        assertThat(a.messageIds()).as("没人提交就等满 25 秒").hasSize(1);
        h.scheduler.advance(1);
        assertThat(a.parsed(TURN, TurnResultS2C.parser())).extracting(TurnResultS2C::getRoundIndex).containsExactly(1, 2);
        assertThat(rounds("all_ready")).isEqualTo(1);
        assertThat(rounds("timeout")).isEqualTo(1);
    }

    @Test
    void 全员自动立刻开打_之后每回合打完停3秒就续打_不等25秒() {
        h.create(h.pvp(2003, A, B));
        FakeLink a = h.connect(2003, A, eBattleTicketRole.BATTLE_TICKET_ROLE_PARTICIPANT);
        h.scheduler.advance(500);

        setAuto(2003, A, true);
        h.scheduler.advance(0);
        assertThat(a.messageIds()).as("B 还是手动").isEmpty();
        SetAutoBattleResponse reply = setAuto(2003, B, true);
        assertThat(reply.getActionWindowStartMs()).as("应答带的是本回合的窗口").isEqualTo(RoomHarness.T0);
        assertThat(reply.getActionDeadlineMs()).isEqualTo(RoomHarness.T0 + BattleConstants.ACTION_TIMEOUT_MS);
        h.scheduler.advance(0);

        assertThat(a.messageIds()).containsExactly(TURN);
        BattleStateS2C first = lastTurn(a).getState();
        assertRoundTimes(first, 2);
        h.scheduler.advanceTo(first.getActionWindowStartMs() - 1);
        assertThat(a.messageIds()).as("回合结束的 3 秒还没过").hasSize(1);
        h.scheduler.advance(1);
        assertThat(a.messageIds()).hasSize(2);
        assertThat(rounds("all_ready")).isEqualTo(2);
        assertThat(rounds("timeout")).isZero();
    }

    @Test
    void 反复开关自动不改三个时刻_动画没播完不开打_收集阶段里点自动才立刻开打() {
        h.create(h.pvp(2004, A, B));
        FakeLink a = h.connect(2004, A, eBattleTicketRole.BATTLE_TICKET_ROLE_PARTICIPANT);
        setAuto(2004, A, true);
        setAuto(2004, B, true);
        h.scheduler.advance(0);
        BattleRoom room = h.service().room(2004);
        long roundEndStart = room.roundEndStartMs;
        long windowStart = room.actionWindowStartMs;
        long deadline = room.actionDeadlineMs;
        assertThat(windowStart).isGreaterThan(h.now());

        h.scheduler.advance(500);
        for (boolean enabled : new boolean[]{true, false, true, false}) {
            SetAutoBattleResponse reply = setAuto(2004, A, enabled);
            h.scheduler.advance(0);
            assertThat(reply.getActionWindowStartMs()).isEqualTo(windowStart);
            assertThat(reply.getActionDeadlineMs()).isEqualTo(deadline);
            assertThat(a.messageIds()).as("上一回合还在演").hasSize(1);
        }

        h.scheduler.advanceTo(windowStart + 10_000);
        assertThat(a.messageIds()).as("A 改回手动又没下令：收集阶段里等他").hasSize(1);
        assertThat(room.roundEndStartMs).isEqualTo(roundEndStart);
        assertThat(room.actionWindowStartMs).isEqualTo(windowStart);
        assertThat(room.actionDeadlineMs).as("反复开关拖不了时间").isEqualTo(deadline);

        setAuto(2004, A, true);
        h.scheduler.advance(0);
        assertThat(a.messageIds()).as("已在收集阶段且指令齐了：立刻开打").hasSize(2);
    }

    @Test
    void 上一回合还在演就下的令照收_等收集阶段开始才开打_自动的人也能只改这一回合() {
        h.create(h.pvp(2005, A, B));
        FakeLink a = h.connect(2005, A, eBattleTicketRole.BATTLE_TICKET_ROLE_PARTICIPANT);
        setAuto(2005, A, true);
        setAuto(2005, B, true);
        h.scheduler.advance(0);
        BattleStateS2C first = lastTurn(a).getState();
        h.scheduler.advance(100);

        assertThat(submit(2005, A, RoomHarness.action(eBattleActionType.BATTLE_ACTION_DEFEND, 0)).hasErrorMessage()).isFalse();
        h.scheduler.advanceTo(first.getActionWindowStartMs() - 1);
        assertThat(a.messageIds()).as("提前下的令不切断别人正在看的动画").hasSize(1);
        h.scheduler.advance(1);

        assertThat(a.messageIds()).hasSize(2);
        assertThat(lastTurn(a).getEventsList())
                .filteredOn(e -> e.getEventType() == eBattleEventType.BATTLE_EVENT_DEFEND).singleElement()
                .satisfies(e -> assertThat(e.getSourceId()).isEqualTo(A));
    }

    @Test
    void 开局没人要下令时先停3秒再开打_有人要下令就直接收集() {
        CreateBattleRequest.Builder hosted = h.pvp(2010, A, B);
        hosted.getPlayersBuilder(0).setOfflineHosted(true);
        hosted.getPlayersBuilder(1).setOfflineHosted(true);
        h.create(hosted);
        BattleRoom room = h.service().room(2010);
        assertThat(room.actionWindowStartMs).isEqualTo(RoomHarness.T0 + 3_000);

        h.scheduler.advance(2_999);
        assertThat(room.engine.currentRoundIndex()).isEqualTo(1);
        h.scheduler.advance(1);
        assertThat(room.engine.currentRoundIndex()).isEqualTo(2);

        CreateBattleRequest.Builder half = h.pvp(2011, A, B);
        half.getPlayersBuilder(0).setOfflineHosted(true);
        h.create(half);
        assertThat(h.service().room(2011).actionWindowStartMs).isEqualTo(h.now());
    }

    @Test
    void 十五个单位各出一手_战斗阶段22秒半_再停3秒续打() {
        h.data.setDungeonMonsters(RoomHarness.DUNGEON_TANK, 71, 71, 71, 71, 71, 71, 71, 71, 71, 71);
        long[] players = {A, B, C, D, D + 1};
        h.create(h.pveTeam(2099, players).setBattleConfigId(RoomHarness.DUNGEON_TANK));
        FakeLink a = h.connect(2099, A, eBattleTicketRole.BATTLE_TICKET_ROLE_PARTICIPANT);
        for (long player : players) {
            setAuto(2099, player, true);
        }
        h.scheduler.advance(0);

        TurnResultS2C turn = lastTurn(a);
        assertThat(turn.getActionOrderCount()).isEqualTo(15);
        assertRoundTimes(turn.getState(), 15);
        h.scheduler.advance(22_500 + 3_000 - 1);
        assertThat(a.messageIds()).hasSize(1);
        h.scheduler.advance(1);
        assertThat(a.messageIds()).hasSize(2);
    }

    @Test
    void 只剩宝宝时没人要下令_打完停3秒就续打() {
        // 最多 20 个 25 秒的手动回合，比缺省的 300 秒期限长
        CreateBattleRequest.Builder request = h.pve(2006, A).setBattleConfigId(RoomHarness.DUNGEON_BRUTE)
                .setDeadlineMs(h.now() + 3_600_000);
        request.getPlayersBuilder(0).setBaseAttributes(BaseAttributesComp.newBuilder().setHealth(1).setSpeed(100)).setMaxHealth(1)
                .addPets(BattlePetSnapshot.newBuilder()
                        .setPetId(700001)
                        .setOwnerPlayerId(A)
                        .setLevel(10)
                        .setMaxHealth(1_000_000)
                        .setBaseAttributes(BaseAttributesComp.newBuilder().setHealth(1_000_000).setSpeed(50)));
        h.create(request);
        BattleRoom room = h.service().room(2006);

        for (int round = 0; round < 20 && !dead(room, A); round++) {
            h.scheduler.advanceTo(room.actionDeadlineMs - 1);
            assertThat(room.engine.currentRoundIndex()).as("A 还活着且手动：等满 25 秒").isEqualTo(round + 1);
            h.scheduler.advance(1);
        }

        assertThat(dead(room, A)).as("A 应当已被怪物打死").isTrue();
        assertThat(h.service().room(2006)).as("宝宝还在打，房间没结束").isSameAs(room);
        assertThat(room.actionWindowStartMs - room.roundEndStartMs).isEqualTo(3_000);
        int nextRound = room.engine.currentRoundIndex();
        h.scheduler.advanceTo(room.actionWindowStartMs - 1);
        assertThat(room.engine.currentRoundIndex()).isEqualTo(nextRound);
        h.scheduler.advance(1);
        assertThat(room.engine.currentRoundIndex()).as("没有存活的手动玩家 = 指令已经齐了").isEqualTo(nextRound + 1);
    }

    private static boolean dead(BattleRoom room, long playerId) {
        return room.engine.buildStateSnapshot().getActorsList().stream()
                .anyMatch(actor -> actor.getActorId() == playerId && actor.getIsDead());
    }

    @Test
    void 结束回合_139不带时刻_然后150与结算逐人交替_观众166_关闭_结果事件_之后再无回调() {
        h.create(h.pveTeam(2007, A, D).setBattleConfigId(0));
        addObserver(2007, C);
        FakeLink a = h.connect(2007, A, eBattleTicketRole.BATTLE_TICKET_ROLE_PARTICIPANT);
        FakeLink d = h.connect(2007, D, eBattleTicketRole.BATTLE_TICKET_ROLE_PARTICIPANT);
        FakeLink c = h.connect(2007, C, eBattleTicketRole.BATTLE_TICKET_ROLE_OBSERVER);
        assertThat(c.messageIds()).containsExactly(SPECTATE_STATE);
        // 两只兜底怪各吃一发必杀
        submit(2007, A, RoomHarness.skill(FakeBattleData.SKILL_NUKE, MONSTER));
        h.clearLog();

        SubmitBattleActionResponse response = submit(2007, D, RoomHarness.skill(FakeBattleData.SKILL_NUKE, MONSTER + 1));

        assertThat(response.hasErrorMessage()).isFalse();
        assertThat(response.getSerializedSize()).as("成功时应答体 0 字节").isZero();
        assertThat(h.log).as("应答先于最后一帧 139 与收尾").isEmpty();
        h.scheduler.advance(0);
        assertThat(h.trace()).containsExactly(
                "frame:5001:139", "frame:5004:139", "frame:5003:158",
                "frame:5001:150", "settlement:5001", "frame:5004:150", "settlement:5004",
                "frame:5003:166", "close:5003:battle_closed",
                "close:5001:battle_closed", "close:5004:battle_closed",
                "result");

        TurnResultS2C last = lastTurn(a);
        assertThat(last.getState().getRoundEndStartMs()).as("播完直接结算，没有回合结束与下一次收集").isZero();
        assertThat(last.getState().getActionWindowStartMs()).isZero();
        assertThat(last.getState().getActionDeadlineMs()).isZero();
        assertThat(last.getState().getServerTimeMs()).isZero();
        assertThat(last.getState().getOutcome()).isEqualTo(eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN);
        assertThat(last.getActionOrderList()).isNotEmpty();
        BattleEndS2C end = a.parsed(END, BattleEndS2C.parser()).get(0);
        assertThat(end.getBattleId()).isEqualTo(2007);
        assertThat(end.getOutcome()).isEqualTo(eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN);
        assertThat(end.getSettlement().getPlayerId()).isEqualTo(A);
        assertThat(end.getSettlement().getBattleId()).isEqualTo(2007);
        List<BattleSettlementData> settlements = h.settlementsOut();
        assertThat(settlements.get(0)).isEqualTo(end.getSettlement());
        assertThat(settlements.get(1).getPlayerId()).isEqualTo(D);
        SpectateEndS2C spectateEnd = c.parsed(SPECTATE_END, SpectateEndS2C.parser()).get(0);
        assertThat(spectateEnd.getReason()).isEqualTo(eSpectateEndReason.SPECTATE_END_BATTLE_FINISHED);
        assertThat(spectateEnd.getOutcome()).isEqualTo(eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN);
        BattleResultEvent result = h.resultsOut().get(0);
        assertThat(result.getOutcome()).isEqualTo(eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN);
        assertThat(result.getTeamsList()).singleElement().satisfies(team -> assertThat(team.getPlayerIdsList()).containsExactly(A, D));
        assertThat(result.getTotalRounds()).isEqualTo(1);
        assertThat(result.getFinishedAtMs()).isEqualTo(h.now());

        assertThat(h.service().roomCount()).as("onRemoved 恰好一次").isZero();
        assertThat(h.counter("game.battle.room.ends", "reason", "finished")).isEqualTo(1);
        assertThat(h.scheduler.scheduledCount()).as("三个计时器都已取消").isZero();
        h.clearLog();
        h.scheduler.advance(600_000);
        assertThat(h.log).isEmpty();
    }

    @Test
    void 观众版回合帧每回合只构造一次_同一帧写给全部观众() {
        h.create(h.pvp(2008, A, B));
        addObserver(2008, C);
        addObserver(2008, D);
        FakeLink c = h.connect(2008, C, eBattleTicketRole.BATTLE_TICKET_ROLE_OBSERVER);
        FakeLink d = h.connect(2008, D, eBattleTicketRole.BATTLE_TICKET_ROLE_OBSERVER);

        h.scheduler.advance(BattleConstants.ACTION_TIMEOUT_MS);

        assertThat(c.frames.get(c.frames.size() - 1)).as("§11 N15").isSameAs(d.frames.get(d.frames.size() - 1));
        assertThat(c.frames.get(c.frames.size() - 1).getMessageId()).isEqualTo(SPECTATE_TURN);
    }
}
