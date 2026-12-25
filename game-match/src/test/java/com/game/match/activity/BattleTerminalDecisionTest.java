package com.game.match.activity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.game.api.MatchInternalService;
import com.game.discovery.serviceauth.ServiceCallSignatures;
import com.game.match.MatchProperties;
import com.game.match.global.GlobalMatchStore;
import com.game.match.global.GlobalMatchStore.TerminalState;
import com.game.proto.match.BattleOutcomeDecision;
import com.game.proto.match.GetBattleTerminalDecisionRequest;
import java.util.Map;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;

/**
 * 场景查一局 SQL 终局的入口：只认场景密钥签的请求，回包由 match 用同一把密钥签并绑定原摘要；读不成按带内 {@code retry} 回，
 * 不能让场景当成「没有终局」。SQL 判据本身在 {@link GlobalMatchStore#terminalState}。
 */
class BattleTerminalDecisionTest {

    private static final String SECRET = "scene-terminal-fixture-secret-0000000001";
    private static final String METHOD = MatchInternalService.TERMINAL_DECISION_METHOD;

    private final GlobalMatchStore store = mock(GlobalMatchStore.class);

    private MatchInternalServiceImpl provider(GlobalMatchStore outcomes, String secret) {
        return new MatchInternalServiceImpl(mock(ActivityBattleService.class), Runnable::run,
                new MatchProperties(null, null, null, null, null, null, null, null, null, null, null, null), outcomes, secret);
    }

    private static GetBattleTerminalDecisionRequest signed(long battleId) {
        return ServiceCallSignatures.sign(METHOD, GetBattleTerminalDecisionRequest.newBuilder().setBattleId(battleId).build(),
                "scene", SECRET, System.currentTimeMillis());
    }

    @Test
    void 终局与还会不会有终局原样带回_回包签match且绑定原摘要() {
        when(store.terminalState(eq(901L), any())).thenReturn(new TerminalState(BattleOutcomeDecision.BATTLE_OUTCOME_DECISION_ABORT_VALUE, true));
        when(store.terminalState(eq(902L), any())).thenReturn(new TerminalState(0, true));
        var request = signed(901);
        var aborted = provider(store, SECRET).getBattleTerminalDecision(request).join();
        assertThat(aborted.getDecision()).isEqualTo(BattleOutcomeDecision.BATTLE_OUTCOME_DECISION_ABORT);
        assertThat(aborted.getRetry()).isFalse();
        assertThat(aborted.getRequestDigest()).isEqualTo(ServiceCallSignatures.digest(request));
        var verifier = new ServiceCallSignatures(Map.of("match", SECRET), System::currentTimeMillis);
        assertThat(verifier.verify(METHOD + "/reply", aborted)).isEqualTo("match");
        assertThatThrownBy(() -> verifier.verify(METHOD + "/reply", aborted.toBuilder().setTerminalExpected(false).build()))
                .isInstanceOf(SecurityException.class);

        var pending = provider(store, SECRET).getBattleTerminalDecision(signed(902)).join();
        assertThat(pending.getDecision()).isEqualTo(BattleOutcomeDecision.BATTLE_OUTCOME_DECISION_UNKNOWN);
        assertThat(pending.getTerminalExpected()).isTrue();
    }

    @Test
    void 读不成按带内retry回_不说成没有终局() {
        when(store.terminalState(eq(901L), any())).thenThrow(new IllegalStateException("fixture: database is unavailable"));
        var reply = provider(store, SECRET).getBattleTerminalDecision(signed(901)).join();
        assertThat(reply.getRetry()).isTrue();
        assertThat(reply.getTerminalExpected()).isFalse();
        assertThat(new ServiceCallSignatures(Map.of("match", SECRET), System::currentTimeMillis).verify(METHOD + "/reply", reply))
                .isEqualTo("match");
    }

    @Test
    void 没配密钥_没有权威库_签名不符或缺局号_都异常完成且不读库() {
        for (var attempt : java.util.List.of(
                provider(store, null).getBattleTerminalDecision(signed(901)),
                provider(null, SECRET).getBattleTerminalDecision(signed(901)),
                provider(store, SECRET).getBattleTerminalDecision(signed(901).toBuilder().setBattleId(902).build()),
                provider(store, SECRET).getBattleTerminalDecision(GetBattleTerminalDecisionRequest.newBuilder().setBattleId(901).build()),
                provider(store, SECRET).getBattleTerminalDecision(signed(0)))) {
            assertThatThrownBy(attempt::join).isInstanceOf(CompletionException.class);
        }
        verifyNoInteractions(store);
    }
}
