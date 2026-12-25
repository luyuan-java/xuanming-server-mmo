package com.game.scene.testing;

import com.game.proto.player_inbox.CosmeticGiftCreditPayload;
import com.game.scene.appearance.CosmeticGiftRemote;
import java.util.ArrayDeque;
import java.util.concurrent.CompletableFuture;

/** 好友赠礼的两个远端出口（好友核对、投递到受赠方收件箱）的假实现：每次调用都挂起，由用例决定何时、以什么结局完成。 */
public final class FakeCosmeticGiftRemote implements CosmeticGiftRemote {

    public record Check(long senderPlayerId, long targetPlayerId, CompletableFuture<SocialVerdict> reply) {
    }

    public record Credit(long targetPlayerId, CosmeticGiftCreditPayload payload, long issuedAtMs, CompletableFuture<Delivery> reply) {
    }

    /** 还没答复的好友核对，按发起先后。 */
    public final ArrayDeque<Check> checks = new ArrayDeque<>();
    /** 还没有结局的投递，按发起先后。 */
    public final ArrayDeque<Credit> credits = new ArrayDeque<>();

    @Override
    public CompletableFuture<SocialVerdict> checkSocial(long senderPlayerId, long targetPlayerId) {
        Check check = new Check(senderPlayerId, targetPlayerId, new CompletableFuture<>());
        checks.add(check);
        return check.reply();
    }

    @Override
    public CompletableFuture<Delivery> deliverCredit(long targetPlayerId, CosmeticGiftCreditPayload credit, long issuedAtMs) {
        Credit call = new Credit(targetPlayerId, credit, issuedAtMs, new CompletableFuture<>());
        credits.add(call);
        return call.reply();
    }
}
