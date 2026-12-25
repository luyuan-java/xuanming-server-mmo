package com.game.battle.room;

import static com.game.battle.room.RoomHarness.A;
import static com.game.battle.room.RoomHarness.B;
import static com.game.battle.room.RoomHarness.C;
import static com.game.battle.room.RoomHarness.D;
import static org.assertj.core.api.Assertions.assertThat;

import com.game.battle.engine.BattleConstants;
import com.game.battle.room.RoomHarness.FakeLink;
import com.game.battle.testing.FakeBattleData;
import com.game.proto.AddObserverRequest;
import com.game.proto.BaseAttributesComp;
import com.game.proto.BattleAction;
import com.game.proto.BattleActorState;
import com.game.proto.BattleAutoCommand;
import com.game.proto.BattleStateS2C;
import com.game.proto.CreateBattleRequest;
import com.game.proto.GetBattleStateRequest;
import com.game.proto.SetAutoBattleRequest;
import com.game.proto.SetAutoBattleResponse;
import com.game.proto.StopWatchBattleRequest;
import com.game.proto.StopWatchBattleResponse;
import com.game.proto.SubmitBattleActionRequest;
import com.game.proto.SubmitBattleActionResponse;
import com.game.proto.SurrenderBattleRequest;
import com.game.proto.SurrenderBattleResponse;
import com.game.proto.TurnResultS2C;
import com.game.proto.eBattleActionType;
import com.game.proto.eBattleActorType;
import com.game.proto.eBattleSkillBlockReason;
import com.game.proto.eBattleTicketRole;
import com.game.table.MatchErrorTip;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 直连上的四条客户端 RPC（基线 {@code room.cpp:672-772}、{@code :931-1020}；battle-node-spec §5.2–§5.5、§13.2）。 */
class ClientActionsTest {

    private final RoomHarness h = new RoomHarness();

    private void observe(long battleId, long observerId) {
        h.addObserver(AddObserverRequest.newBuilder().setBattleId(battleId).setObserverPlayerId(observerId)
                .setRouting(RoomHarness.observerRouting(observerId, 900)).build());
    }

    private SubmitBattleActionResponse submit(long playerId, long battleId, BattleAction action) {
        return h.service().submit(playerId, SubmitBattleActionRequest.newBuilder().setBattleId(battleId).setAction(action).build());
    }

    private BattleStateS2C state(long playerId, long battleId) {
        return h.service().getState(playerId, GetBattleStateRequest.newBuilder().setBattleId(battleId).build());
    }

    private SetAutoBattleResponse setAuto(long playerId, long battleId, boolean enabled) {
        return h.service().setAuto(playerId, SetAutoBattleRequest.newBuilder().setBattleId(battleId).setEnabled(enabled).build());
    }

    private StopWatchBattleResponse stopWatch(long playerId, long battleId) {
        return h.service().stopWatch(playerId, StopWatchBattleRequest.newBuilder().setBattleId(battleId).build());
    }

    private static BattleActorState actor(BattleStateS2C state, long actorId) {
        return state.getActorsList().stream().filter(a -> a.getActorId() == actorId).findFirst().orElseThrow();
    }

    // ---------------------------------------------------------------- 149

    @Test
    void 提交_1012_房间不存在1005_非参战者与观众1005() {
        h.create(h.pvp(6001, A, B));
        observe(6001, C);
        BattleAction attack = RoomHarness.action(eBattleActionType.BATTLE_ACTION_ATTACK, B);

        assertThat(submit(0, 6001, attack).getErrorMessage().getId()).isEqualTo(1012);
        assertThat(submit(A, 404, attack).getErrorMessage().getId()).isEqualTo(1005);
        assertThat(submit(C, 6001, attack).getErrorMessage().getId()).as("观众也不是参战者").isEqualTo(1005);
        assertThat(submit(D, 6001, attack).getErrorMessage().getId()).isEqualTo(1005);
    }

    @Test
    void 提交_引擎tip原样回_同回合此前收下的合法行动仍有效() {
        h.create(h.pvp(6002, A, B));
        BattleRoom room = h.service().room(6002);
        BattleAction none = RoomHarness.action(eBattleActionType.BATTLE_ACTION_NONE, 0);
        BattleAction unknownSkill = RoomHarness.skill(999, B);
        int expected = room.engine.validateAction(A, unknownSkill);

        assertThat(submit(A, 6002, none).getErrorMessage().getId()).isEqualTo(1005);
        assertThat(expected).isNotEqualTo(1000);
        assertThat(submit(A, 6002, unknownSkill).getErrorMessage().getId()).isEqualTo(expected);

        assertThat(submit(A, 6002, RoomHarness.action(eBattleActionType.BATTLE_ACTION_ATTACK, B)).hasErrorMessage()).isFalse();
        assertThat(submit(A, 6002, none).getErrorMessage().getId()).isEqualTo(1005);
        assertThat(state(A, 6002).getPendingActorIdsList()).as("B3：A 的合法行动仍在").containsExactly(B);
    }

    @Test
    void 提交成功时应答体为空() {
        h.create(h.pvp(6003, A, B));

        SubmitBattleActionResponse response = submit(A, 6003, RoomHarness.action(eBattleActionType.BATTLE_ACTION_DEFEND, 0));

        assertThat(response.hasErrorMessage()).isFalse();
        assertThat(response.toByteArray()).isEmpty();
    }

    @Test
    void 本人可在当前回合指挥自己的宝宝且来源只下发本人() {
        var request = h.pvp(6030, A, B);
        request.getPlayersBuilder(0).addPetsBuilder().setPetId(88).setOwnerPlayerId(A).setLevel(30)
                .setMaxHealth(1000).getBaseAttributesBuilder().setHealth(1000);
        h.create(request);
        observe(6030, C);
        var full = state(A, 6030);
        long petId = full.getActorsList().stream().filter(a -> a.getOwnerPlayerId() == A).findFirst().orElseThrow().getActorId();
        var command = SubmitBattleActionRequest.newBuilder().setBattleId(6030).setActorId(petId)
                .setAction(RoomHarness.action(eBattleActionType.BATTLE_ACTION_DEFEND, 0));
        assertThat(h.service().submit(A, command.build()).getErrorMessage().getId()).isEqualTo(1005);
        assertThat(h.service().submit(A, command.setRoundIndex(full.getRoundIndex() + 1).build()).getErrorMessage().getId()).isEqualTo(1005);
        command.setRoundIndex(full.getRoundIndex());
        assertThat(h.service().submit(B, command.build()).getErrorMessage().getId()).isEqualTo(1005);
        assertThat(h.service().submit(A, command.build()).hasErrorMessage()).isFalse();
        assertThat(actor(full, A).hasSupportEffects()).isTrue();
        assertThat(actor(state(B, 6030), A).hasSupportEffects()).isFalse();
        assertThat(state(C, 6030).getActorsList()).noneMatch(BattleActorState::hasSupportEffects);
    }

    // ---------------------------------------------------------------- 140

    @Test
    void 补拉_非成员与房间不存在回空状态() {
        h.create(h.pvp(6004, A, B));

        assertThat(state(D, 6004)).isEqualTo(BattleStateS2C.getDefaultInstance());
        assertThat(state(A, 404).toByteArray()).isEmpty();
        assertThat(state(0, 6004).getBattleId()).isZero();
    }

    @Test
    void 补拉_参战者只见本人冷却且带本人道具_观众全清() {
        h.create(h.pvp(6005, A, B));
        observe(6005, C);
        submit(A, 6005, RoomHarness.skill(FakeBattleData.SKILL_DAMAGE, B));
        submit(B, 6005, RoomHarness.skill(FakeBattleData.SKILL_DAMAGE, A));
        h.startReadyRound(6005);
        long deadline = h.service().room(6005).actionDeadlineMs;

        BattleStateS2C forA = state(A, 6005);
        BattleStateS2C forC = state(C, 6005);

        assertThat(forA.getBattleId()).isEqualTo(6005);
        assertThat(forA.getActionDeadlineMs()).isEqualTo(deadline);
        assertThat(actor(forA, A).getSkillCooldownRoundsMap()).containsKey(FakeBattleData.SKILL_DAMAGE);
        assertThat(actor(forA, B).getSkillCooldownRoundsMap()).isEmpty();
        assertThat(actor(forA, A).getSkillBlockReasonsMap()).as("禁用原因由引擎只给本人回填")
                .containsExactly(Map.entry(FakeBattleData.SKILL_DAMAGE, eBattleSkillBlockReason.BATTLE_SKILL_BLOCK_COOLDOWN));
        assertThat(actor(forA, B).getSkillBlockReasonsMap()).isEmpty();
        assertThat(forC.getActorsList()).allSatisfy(x -> assertThat(x.getSkillBlockReasonsMap()).isEmpty());
        assertThat(forA.getSelfItemsList()).hasSize(1);
        assertThat(forC.getActorsList()).allSatisfy(x -> assertThat(x.getSkillCooldownRoundsMap()).isEmpty());
        assertThat(forC.getSelfItemsList()).isEmpty();
        assertThat(forC.getActionDeadlineMs()).isEqualTo(deadline);
    }

    // ---------------------------------------------------------------- 162

    @Test
    void 自动_1012_1005_观众1005_已死1009() {
        CreateBattleRequest.Builder request = h.pvp(6006, A, B).addPlayers(RoomHarness.player(D, 0, 1_000_000, 80));
        request.getPlayersBuilder(0).setBaseAttributes(BaseAttributesComp.newBuilder().setHealth(10).setSpeed(100)).setMaxHealth(10);
        h.create(request);
        observe(6006, C);

        assertThat(setAuto(0, 6006, true).getErrorMessage().getId()).isEqualTo(1012);
        assertThat(setAuto(A, 404, true).getErrorMessage().getId()).isEqualTo(1005);
        assertThat(setAuto(C, 6006, true).getErrorMessage().getId()).as("观众不能切自动").isEqualTo(1005);

        // B 一发必杀打死 A（2V1，A 死后 D 还在，房间继续）
        submit(B, 6006, RoomHarness.skill(FakeBattleData.SKILL_NUKE, A));
        h.scheduler.advance(com.game.battle.engine.BattleConstants.ACTION_TIMEOUT_MS);
        assertThat(h.service().room(6006)).isNotNull();
        assertThat(actor(state(A, 6006), A).getIsDead()).isTrue();
        assertThat(setAuto(A, 6006, true).getErrorMessage().getId()).isEqualTo(1009);
    }

    @Test
    void 自动_应答回填本回合的窗口_指令齐了随后开打() {
        h.create(h.pve(6007, A).setBattleConfigId(RoomHarness.DUNGEON_TANK));
        FakeLink a = h.connect(6007, A, eBattleTicketRole.BATTLE_TICKET_ROLE_PARTICIPANT);

        SetAutoBattleResponse response = setAuto(A, 6007, true);

        assertThat(response.hasErrorMessage()).isFalse();
        assertThat(response.getActionWindowStartMs()).isEqualTo(RoomHarness.T0);
        assertThat(response.getActionDeadlineMs()).as("开自动不缩短收集时间").isEqualTo(RoomHarness.T0 + BattleConstants.ACTION_TIMEOUT_MS);
        assertThat(response.getAutoCommandsList()).as("还没手动下过令，没有可存的").isEmpty();
        assertThat(a.messageIds()).as("应答先于 139").isEmpty();
        h.scheduler.advance(0);
        assertThat(a.messageIds()).containsExactly(139);
        assertThat(setAuto(A, 6007, true).hasErrorMessage()).isFalse();
        h.scheduler.advance(0);
        assertThat(a.messageIds()).as("上一回合还在演，重复开启不提前开打").hasSize(1);
    }

    /** 别人看得到自动指令，就等于知道他下一手出什么。 */
    @Test
    void 自动指令存最近一次手动的_应答与补拉与139都只给本人_取消就清空() {
        h.create(h.pvp(6041, A, B));
        observe(6041, C);
        FakeLink a = h.connect(6041, A, eBattleTicketRole.BATTLE_TICKET_ROLE_PARTICIPANT);
        FakeLink b = h.connect(6041, B, eBattleTicketRole.BATTLE_TICKET_ROLE_PARTICIPANT);
        FakeLink c = h.connect(6041, C, eBattleTicketRole.BATTLE_TICKET_ROLE_OBSERVER);
        BattleAction cast = RoomHarness.skill(FakeBattleData.SKILL_DAMAGE, B);
        submit(A, 6041, cast);

        SetAutoBattleResponse reply = setAuto(A, 6041, true);

        BattleAutoCommand saved = playerCommand(cast);
        assertThat(reply.getAutoCommandsList()).containsExactly(saved);
        assertThat(state(A, 6041).getSelfAutoCommandsList()).as("重连后靠补拉找回").containsExactly(saved);
        assertThat(state(B, 6041).getSelfAutoCommandsList()).isEmpty();
        assertThat(state(C, 6041).getSelfAutoCommandsList()).isEmpty();

        submit(B, 6041, RoomHarness.action(eBattleActionType.BATTLE_ACTION_DEFEND, 0));
        h.startReadyRound(6041);
        assertThat(a.parsed(139, TurnResultS2C.parser())).singleElement()
                .satisfies(turn -> assertThat(turn.getState().getSelfAutoCommandsList()).containsExactly(saved));
        assertThat(b.parsed(139, TurnResultS2C.parser())).singleElement()
                .satisfies(turn -> assertThat(turn.getState().getSelfAutoCommandsList()).isEmpty());
        assertThat(c.parsed(158, TurnResultS2C.parser())).singleElement()
                .satisfies(turn -> assertThat(turn.getState().getSelfAutoCommandsList()).isEmpty());

        assertThat(setAuto(A, 6041, false).getAutoCommandsList()).isEmpty();
        assertThat(state(A, 6041).getSelfAutoCommandsList()).isEmpty();
    }

    @Test
    void 上一局带来的自动指令_不会的技能不存_目标不带过来_关闭时带上也不理() {
        h.create(h.pvp(6042, A, B));
        SetAutoBattleRequest.Builder request = SetAutoBattleRequest.newBuilder().setBattleId(6042)
                .addCarriedCommands(playerCommand(RoomHarness.skill(999, 777)))
                .addCarriedCommands(playerCommand(RoomHarness.skill(FakeBattleData.SKILL_NUKE, 777)));

        assertThat(h.service().setAuto(A, request.setEnabled(false).build()).getAutoCommandsList()).isEmpty();
        assertThat(h.service().setAuto(A, request.setEnabled(true).build()).getAutoCommandsList())
                .containsExactly(playerCommand(RoomHarness.skill(FakeBattleData.SKILL_NUKE, 0)));
    }

    private static BattleAutoCommand playerCommand(BattleAction action) {
        return BattleAutoCommand.newBuilder().setActorType(eBattleActorType.BATTLE_ACTOR_TYPE_PLAYER).setAction(action).build();
    }

    // ---------------------------------------------------------------- 投降

    @Test
    void 投降_解锁前回引擎tip_解锁后表决通过_应答只带表决态且对局收尾() {
        h.create(h.pvp(6040, A, B));
        BattleRoom room = h.service().room(6040);
        SurrenderBattleRequest agree = SurrenderBattleRequest.newBuilder().setBattleId(6040).setAgree(true).build();
        assertThat(h.service().surrender(A, agree).getErrorMessage().getId())
                .isEqualTo(MatchErrorTip.match_error.kMatchBattleSurrenderTooEarly_VALUE);
        for (int round = 1; round < BattleConstants.PVP_SURRENDER_UNLOCK_ROUND; round++) {
            h.service().resolveRound(room);
        }

        SurrenderBattleResponse response = h.service().surrender(A, agree);

        assertThat(response.hasErrorMessage()).as("引擎的成功码是 1000，不能当错误回给客户端").isFalse();
        assertThat(response.getVoteState().getPassed()).isTrue();
        assertThat(h.service().room(6040)).isNull();
    }

    // ---------------------------------------------------------------- 165

    @Test
    void 退出观战_房间不在与非观众都回成功_观众被移除并关闭_不推166() {
        h.create(h.pvp(6008, A, B));
        observe(6008, C);
        FakeLink c = h.connect(6008, C, eBattleTicketRole.BATTLE_TICKET_ROLE_OBSERVER);
        h.clearLog();

        assertThat(stopWatch(C, 404).hasErrorMessage()).isFalse();
        assertThat(stopWatch(A, 6008).hasErrorMessage()).isFalse();
        assertThat(stopWatch(0, 6008).getErrorMessage().getId()).isEqualTo(1012);
        assertThat(h.log).isEmpty();

        StopWatchBattleResponse response = stopWatch(C, 6008);

        assertThat(response.toByteArray()).isEmpty();
        assertThat(h.trace()).as("O8：只有 FIN，没有 166").containsExactly("close:5003:battle_closed");
        assertThat(h.service().room(6008).isObserver(C)).isFalse();
        assertThat(state(C, 6008).getBattleId()).as("已不是成员").isZero();
        assertThat(c.closedWith).isNotNull();
    }
}
