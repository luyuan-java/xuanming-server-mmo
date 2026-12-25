package com.game.match.global;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.game.api.BattleNodeService;
import com.game.api.proto.SessionContext;
import com.game.api.rpc.NodeRpcClients;
import com.game.common.deadline.Deadline;
import com.game.discovery.proto.PlayerPresence;
import com.game.match.global.pb.GlobalFormationRow;
import com.game.match.port.NodeCalls;
import com.game.match.spectate.SqlSpectateStore;
import com.game.match.testing.FakePlayerStatus;
import com.game.proto.BattleAssignedS2C;
import com.game.proto.BattleCreationState;
import com.game.proto.IssueBattleTicketResponse;
import com.game.proto.QueryBattleCreationResponse;
import com.game.proto.RequestBattleTicketResponse;
import com.game.proto.TipInfoMessage;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/** 全局匹配下的补签 179：两跳合用一份预算，房间在不在以原执行端的回答为准。 */
class GlobalReissueTest {
    private static final long BATTLE = 81, PLAYER = 7;
    private static final SessionContext SESSION = SessionContext.newBuilder().setPlayerId(PLAYER).setSessionId(11).setAccount("acc-7")
            .setOwnerRevision(1).setGateInstanceId("gate-a").build();

    private final GlobalMatchStore store = mock(GlobalMatchStore.class);
    private final BattleNodeService battle = mock(BattleNodeService.class);
    private final List<Duration> timeouts = new ArrayList<>();

    private GlobalMatchService service() {
        var players = new FakePlayerStatus().presence(PLAYER, PlayerPresence.newBuilder().setPlayerId(PLAYER).setSessionId(11).setGateInstanceId("gate-a").build());
        var watches = mock(GlobalWatchAuthority.class);
        when(watches.reissue(any(), anyLong(), any())).thenReturn("");
        var spectators = mock(SqlSpectateStore.class);
        when(spectators.authority()).thenReturn(watches);
        NodeCalls<BattleNodeService> calls = new NodeCalls<>() {
            @Override
            public <R> CompletableFuture<R> call(NodeRpcClients.Target target, Duration timeout, Function<BattleNodeService, CompletableFuture<R>> invocation) {
                timeouts.add(timeout);
                return invocation.apply(battle);
            }
        };
        return new GlobalMatchService(store, GlobalRegionPolicyTest.CONFIG, null, null, null, null, null, calls, players, null, null).withSpectators(spectators);
    }

    /** @param formation 成局的状态 @param creation 战斗节点对「房间在不在」的回答 */
    private void battleAnswers(int formation, BattleCreationState creation) {
        when(store.formation(BATTLE)).thenReturn(GlobalFormationRow.newBuilder().setBattleId(BATTLE).setState(formation).setHost("battle").setPort(21200)
                .setInstanceId("battle-a").setOperationId("op").build());
        when(battle.queryBattleCreation(any())).thenReturn(CompletableFuture.completedFuture(
                QueryBattleCreationResponse.newBuilder().setState(creation).setTargetInstanceId("battle-a").build()));
    }

    private int tip(Deadline deadline) {
        try (var service = service()) {
            RequestBattleTicketResponse response = service.reissue(SESSION, BATTLE, deadline);
            assertThat(response.hasAssignment()).as("拒签不带落点").isFalse();
            return response.getErrorMessage().getId();
        }
    }

    @Test
    void 房间还在_由它签票_裁决原样带回() {
        battleAnswers(4, BattleCreationState.BATTLE_CREATION_PRESENT);
        var assigned = BattleAssignedS2C.newBuilder().setBattleId(BATTLE).build();
        when(battle.issueBattleTicket(any())).thenReturn(CompletableFuture.completedFuture(IssueBattleTicketResponse.newBuilder().setAssignment(assigned).build()));
        try (var service = service()) {
            RequestBattleTicketResponse response = service.reissue(SESSION, BATTLE, Deadline.after(4_000));
            assertThat(response.getAssignment()).isEqualTo(assigned);
            assertThat(response.hasErrorMessage()).isFalse();
        }
        assertThat(timeouts).as("查房与签票合用一份 3 秒").hasSize(2).allMatch(timeout -> timeout.toMillis() <= 3_000);

        when(battle.issueBattleTicket(any())).thenReturn(CompletableFuture.completedFuture(
                IssueBattleTicketResponse.newBuilder().setErrorMessage(TipInfoMessage.newBuilder().setId(1005)).build()));
        assertThat(tip(Deadline.after(4_000))).isEqualTo(1005);
    }

    @Test
    void 房间没了回战斗已结束_还在建或说不清回稍后再试() {
        battleAnswers(4, BattleCreationState.BATTLE_CREATION_ABSENT);
        assertThat(tip(Deadline.after(4_000))).isEqualTo(1005);
        battleAnswers(3, BattleCreationState.BATTLE_CREATION_ABSENT);
        assertThat(tip(Deadline.after(4_000))).as("建房途中").isEqualTo(16004);
        battleAnswers(4, BattleCreationState.BATTLE_CREATION_UNKNOWN);
        assertThat(tip(Deadline.after(4_000))).isEqualTo(16004);
    }

    @Test
    void 战斗节点不应答时只等剩下的预算_预算见底就不拨号() {
        battleAnswers(4, BattleCreationState.BATTLE_CREATION_PRESENT);
        when(battle.queryBattleCreation(any())).thenReturn(new CompletableFuture<>());
        long started = System.nanoTime();
        assertThat(tip(Deadline.after(1_000))).isEqualTo(1003);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).as("不再等满 3 秒").isLessThan(Duration.ofMillis(2_500));

        timeouts.clear();
        assertThat(tip(Deadline.after(150))).isEqualTo(16004);
        assertThat(timeouts).isEmpty();
    }
}
