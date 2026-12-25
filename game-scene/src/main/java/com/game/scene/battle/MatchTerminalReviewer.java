package com.game.scene.battle;

import com.game.api.MatchInternalService;
import com.game.api.inbox.InboxCallContract;
import com.game.discovery.serviceauth.ServiceCallSignatures;
import com.game.proto.match.GetBattleTerminalDecisionRequest;
import com.game.proto.match.GetBattleTerminalDecisionResponse;
import com.game.scene.battle.PlayerBattleService.BattleTerminalReviewer;
import com.game.scene.battle.PlayerBattleService.BattleTerminalVerdict;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * 向 match 只读查一局的 SQL 终局（{@code MatchInternal.GetBattleTerminalDecision}）。请求用场景密钥签；回包必须由 match 用同一把密钥签、
 * 并绑定这一次请求的摘要。核不过、match 没读成、不认识的取值一律异常完成：调用方按「没问到」续冻，不能当成「不会再有结算」。
 */
public final class MatchTerminalReviewer implements BattleTerminalReviewer {

    private static final String METHOD = MatchInternalService.TERMINAL_DECISION_METHOD;
    private static final String REPLIER = "match";

    private final Function<GetBattleTerminalDecisionRequest, CompletableFuture<GetBattleTerminalDecisionResponse>> call;
    private final String secret;
    private final LongSupplier clockMs;
    private final ServiceCallSignatures replies;

    /**
     * @param call   发一次调用（不阻塞、不重试，单次期限 {@link PlayerBattleService#TERMINAL_QUERY_TIMEOUT}）
     * @param secret 场景密钥，缺失或不足 32 字节直接抛出（拒启）
     */
    public MatchTerminalReviewer(Function<GetBattleTerminalDecisionRequest, CompletableFuture<GetBattleTerminalDecisionResponse>> call,
                                 String secret, LongSupplier clockMs) {
        this.call = Objects.requireNonNull(call, "call");
        this.secret = Objects.requireNonNull(secret, InboxCallContract.SECRET_ENV + " is not set");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.replies = new ServiceCallSignatures(Map.of(REPLIER, secret), clockMs);
    }

    @Override
    public CompletableFuture<BattleTerminalVerdict> queryTerminalVerdict(long battleId) {
        GetBattleTerminalDecisionRequest request = ServiceCallSignatures.sign(METHOD,
                GetBattleTerminalDecisionRequest.newBuilder().setBattleId(battleId).build(),
                InboxCallContract.CALLER, secret, clockMs.getAsLong());
        return call.apply(request).thenApply(reply -> verdict(request, reply));
    }

    private BattleTerminalVerdict verdict(GetBattleTerminalDecisionRequest request, GetBattleTerminalDecisionResponse reply) {
        if (!REPLIER.equals(replies.verify(METHOD + "/reply", reply))
                || !ServiceCallSignatures.digest(request).equals(reply.getRequestDigest())) {
            throw new SecurityException("battle terminal reply does not belong to this request");
        }
        if (reply.getRetry()) {
            throw new IllegalStateException("match could not read the battle terminal");
        }
        return switch (reply.getDecision()) {
            case BATTLE_OUTCOME_DECISION_COMPLETE -> BattleTerminalVerdict.COMPLETE;
            case BATTLE_OUTCOME_DECISION_ABORT -> BattleTerminalVerdict.ABORTED;
            case BATTLE_OUTCOME_DECISION_UNKNOWN ->
                    reply.getTerminalExpected() ? BattleTerminalVerdict.PENDING : BattleTerminalVerdict.NOT_FOUND;
            case UNRECOGNIZED -> throw new IllegalStateException("unrecognized battle terminal decision " + reply.getDecisionValue());
        };
    }
}
