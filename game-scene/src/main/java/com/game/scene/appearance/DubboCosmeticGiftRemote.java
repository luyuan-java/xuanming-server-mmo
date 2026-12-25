package com.game.scene.appearance;

import com.game.proto.friend.BatchCheckSocialRelationsRequest;
import com.game.proto.friend.BatchCheckSocialRelationsResponse;
import com.game.proto.player_inbox.CosmeticGiftCreditInboxRequest;
import com.game.proto.player_inbox.CosmeticGiftCreditInboxResponse;
import com.game.proto.player_inbox.CosmeticGiftCreditPayload;
import com.game.table.PlayerInboxErrorTip;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 生产用的 {@link CosmeticGiftRemote}：好友服务与收件箱服务的 Dubbo 调用，回包在这里翻成结局。 */
public final class DubboCosmeticGiftRemote implements CosmeticGiftRemote {

    private static final Logger log = LoggerFactory.getLogger(DubboCosmeticGiftRemote.class);

    static final long MIN_FRIEND_DURATION_MS = Duration.ofDays(7).toMillis();

    /** 好友服务的关系核对（{@code FriendInternalService.batchCheckSocialRelations}）。 */
    @FunctionalInterface
    public interface FriendRelations {
        CompletableFuture<BatchCheckSocialRelationsResponse> check(BatchCheckSocialRelationsRequest request);
    }

    private final FriendRelations friends;
    private final Function<CosmeticGiftCreditInboxRequest, CompletableFuture<CosmeticGiftCreditInboxResponse>> inbox;

    /**
     * @param friends null = 没配好友服务地址：一律「没问到」，礼送不出去、也不扣钱
     * @param inbox   已核过回执的入账调用，核不过按 {@link SecurityException} 异常完成
     */
    public DubboCosmeticGiftRemote(FriendRelations friends,
                                   Function<CosmeticGiftCreditInboxRequest, CompletableFuture<CosmeticGiftCreditInboxResponse>> inbox) {
        this.friends = friends;
        this.inbox = Objects.requireNonNull(inbox, "inbox");
    }

    @Override
    public CompletableFuture<SocialVerdict> checkSocial(long senderPlayerId, long targetPlayerId) {
        if (friends == null) {
            log.warn("[CosmeticGift] metric=cosmetic_gift_social_check_not_sent sender_id={} target_id={} (friend service address is not configured)",
                    Long.toUnsignedString(senderPlayerId), Long.toUnsignedString(targetPlayerId));
            return CompletableFuture.completedFuture(SocialVerdict.UNAVAILABLE);
        }
        return friends.check(BatchCheckSocialRelationsRequest.newBuilder()
                .addSideAPlayerIds(senderPlayerId)
                .addSideBPlayerIds(targetPlayerId)
                .setMinFriendDurationMs(MIN_FRIEND_DURATION_MS)
                .build()).handle((reply, failure) -> {
            if (failure != null || reply == null || reply.getErrorMessage().getId() != 0) {
                log.warn("[CosmeticGift] metric=cosmetic_gift_social_check_unavailable sender_id={} target_id={} tip={} err={}",
                        Long.toUnsignedString(senderPlayerId), Long.toUnsignedString(targetPlayerId),
                        reply == null ? 0 : reply.getErrorMessage().getId(), failure == null ? "" : failure.toString());
                return SocialVerdict.UNAVAILABLE;
            }
            return new SocialVerdict(true, reply.getHasAnyBlock(), reply.getAllAreFriends());
        });
    }

    @Override
    public CompletableFuture<Delivery> deliverCredit(long targetPlayerId, CosmeticGiftCreditPayload credit, long issuedAtMs) {
        return inbox.apply(CosmeticGiftCreditInboxRequest.newBuilder()
                .setRecipientPlayerId(targetPlayerId)
                .setIssuedAtMs(issuedAtMs)
                .setCreditPayload(credit.toByteString())
                .build()).handle((reply, failure) -> outcomeOf(targetPlayerId, credit.getGiftId(), reply, failure));
    }

    /** 回包 → 结局。只有核过签名的「角色已注销」「签发已过期」两种答复能证明对方没收过，其余一律当结局未知。 */
    static Delivery outcomeOf(long targetPlayerId, long giftId, CosmeticGiftCreditInboxResponse reply, Throwable failure) {
        Throwable cause = failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
        if (cause instanceof SecurityException) {
            return alarmed(cause.getMessage(), targetPlayerId, giftId, 0);
        }
        if (cause != null || reply == null) {
            log.info("[CosmeticGift] credit call got no reply target_id={} gift_id={} err={}", Long.toUnsignedString(targetPlayerId),
                    Long.toUnsignedString(giftId), cause == null ? "" : cause.toString());
            return Delivery.UNKNOWN;
        }
        int tip = reply.getErrorMessage().getId();
        return switch (tip) {
            case 0 -> Delivery.ACCEPTED;
            case PlayerInboxErrorTip.player_inbox_error.kPlayerInboxRoleRemoved_VALUE -> Delivery.REJECTED_TARGET_GONE;
            case PlayerInboxErrorTip.player_inbox_error.kPlayerInboxIssuedOutOfWindow_VALUE -> Delivery.REJECTED_ISSUE_EXPIRED;
            // 收件箱满了会随对方上线领取自己消失
            case PlayerInboxErrorTip.player_inbox_error.kPlayerInboxFull_VALUE -> Delivery.UNKNOWN;
            default -> alarmed("unexpected_tip", targetPlayerId, giftId, tip);
        };
    }

    /** 这种回包正常情况下不会出现：按结局未知处理，同时报 ERROR 让人来看。 */
    private static Delivery alarmed(String reason, long targetPlayerId, long giftId, int tip) {
        log.error("[CosmeticGift] metric=cosmetic_gift_credit_reply_alarm reason={} target_id={} gift_id={} tip={} "
                        + "(treated as outcome unknown; nothing is refunded)", reason, Long.toUnsignedString(targetPlayerId),
                Long.toUnsignedString(giftId), tip);
        return Delivery.UNKNOWN;
    }
}
