package com.game.scene.battle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.api.MatchInternalService;
import com.game.discovery.serviceauth.ServiceCallSignatures;
import com.game.proto.match.BattleOutcomeDecision;
import com.game.proto.match.GetBattleTerminalDecisionRequest;
import com.game.proto.match.GetBattleTerminalDecisionResponse;
import com.game.scene.battle.PlayerBattleService.BattleTerminalVerdict;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/** 向 match 查终局：请求带场景签名；回包验不过、绑的不是这次请求、match 没读成，一律算「没问到」（异常完成），不能算成「不会再有结算」。 */
class MatchTerminalReviewerTest {

    private static final String SECRET = "scene-terminal-fixture-secret-0000000001";
    private static final String METHOD = MatchInternalService.TERMINAL_DECISION_METHOD;
    private static final long NOW = 1_800_000_000_000L;
    private static final long BATTLE = 901;

    /** 按请求造回包的假 match；{@code signer} 是它签名用的密钥。 */
    private static CompletableFuture<BattleTerminalVerdict> ask(
            Function<GetBattleTerminalDecisionRequest, GetBattleTerminalDecisionResponse.Builder> match, String signer) {
        return new MatchTerminalReviewer(request -> {
            assertThat(new ServiceCallSignatures(Map.of("scene", SECRET), () -> NOW).verify(METHOD, request)).isEqualTo("scene");
            assertThat(request.getBattleId()).isEqualTo(BATTLE);
            return CompletableFuture.completedFuture(
                    ServiceCallSignatures.sign(METHOD + "/reply", match.apply(request).build(), "match", signer, NOW));
        }, SECRET, () -> NOW).queryTerminalVerdict(BATTLE);
    }

    private static GetBattleTerminalDecisionResponse.Builder reply(GetBattleTerminalDecisionRequest request,
                                                                  BattleOutcomeDecision decision, boolean expected) {
        return GetBattleTerminalDecisionResponse.newBuilder().setDecision(decision).setTerminalExpected(expected)
                .setRequestDigest(ServiceCallSignatures.digest(request));
    }

    @Test
    void 四种结论对应四种取值() {
        assertThat(ask(r -> reply(r, BattleOutcomeDecision.BATTLE_OUTCOME_DECISION_COMPLETE, true), SECRET).join())
                .isEqualTo(BattleTerminalVerdict.COMPLETE);
        assertThat(ask(r -> reply(r, BattleOutcomeDecision.BATTLE_OUTCOME_DECISION_ABORT, true), SECRET).join())
                .isEqualTo(BattleTerminalVerdict.ABORTED);
        assertThat(ask(r -> reply(r, BattleOutcomeDecision.BATTLE_OUTCOME_DECISION_UNKNOWN, true), SECRET).join())
                .isEqualTo(BattleTerminalVerdict.PENDING);
        assertThat(ask(r -> reply(r, BattleOutcomeDecision.BATTLE_OUTCOME_DECISION_UNKNOWN, false), SECRET).join())
                .isEqualTo(BattleTerminalVerdict.NOT_FOUND);
    }

    @Test
    void 回包不可信或没读成_一律异常完成() {
        for (var answer : java.util.List.of(
                ask(r -> reply(r, BattleOutcomeDecision.BATTLE_OUTCOME_DECISION_ABORT, true), "another-fixture-secret-00000000000000001"),
                ask(r -> reply(r, BattleOutcomeDecision.BATTLE_OUTCOME_DECISION_ABORT, true).setRequestDigest("0".repeat(64)), SECRET),
                ask(r -> reply(r, BattleOutcomeDecision.BATTLE_OUTCOME_DECISION_UNKNOWN, false).setRetry(true), SECRET),
                ask(r -> reply(r, BattleOutcomeDecision.BATTLE_OUTCOME_DECISION_UNKNOWN, false).setDecisionValue(9), SECRET))) {
            assertThat(answer).isCompletedExceptionally();
        }
    }

    @Test
    void 场景密钥缺失或太短_构造就失败() {
        assertThatThrownBy(() -> new MatchTerminalReviewer(r -> new CompletableFuture<>(), null, () -> NOW))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new MatchTerminalReviewer(r -> new CompletableFuture<>(), "short", () -> NOW))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
