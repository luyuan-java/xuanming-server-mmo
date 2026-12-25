package com.game.scene.inbox;

import com.game.api.inbox.InboxCallContract;
import com.game.common.player.SceneAdmissionAuthority;
import com.game.discovery.serviceauth.ServiceCallSignatures;
import com.game.proto.player_inbox.AckPlayerInboxRequest;
import com.game.proto.player_inbox.CosmeticGiftCreditInboxRequest;
import com.game.proto.player_inbox.CosmeticGiftCreditInboxResponse;
import com.game.proto.player_inbox.FetchPlayerInboxRequest;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;

/** 对已登记原准入的完整请求签名；隔离密钥与时间，运输层不能用空原件发请求。 */
final class InboxCallSigner {
    private final String secret;
    private final LongSupplier clock;
    /** 核收件箱签回来的回执：同一把密钥，签名方必须是 {@link InboxCallContract#REPLIER}。 */
    private final ServiceCallSignatures replies;

    InboxCallSigner(String secret, LongSupplier clock) {
        // 复用唯一签名器的配置校验，不记录或改写原密钥。
        new ServiceCallSignatures(Map.of(InboxCallContract.CALLER, Objects.requireNonNull(secret, "scene内部密钥未配置")), clock);
        this.secret = secret;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.replies = new ServiceCallSignatures(Map.of(InboxCallContract.REPLIER, secret), clock);
    }

    FetchPlayerInboxRequest sign(FetchPlayerInboxRequest request) {
        SceneAdmissionAuthority.original(request.getAdmission());
        if (request.getPlayerId() != request.getAdmission().getPlayerId()
                || request.getOwnerEpoch() != request.getAdmission().getOwnerEpoch())
            throw new SecurityException("拉取请求与原准入不匹配");
        return ServiceCallSignatures.sign(InboxCallContract.FETCH, request, InboxCallContract.CALLER, secret, clock.getAsLong());
    }

    AckPlayerInboxRequest sign(AckPlayerInboxRequest request) {
        SceneAdmissionAuthority.original(request.getAdmission());
        if (request.getPlayerId() != request.getAdmission().getPlayerId()
                || request.getOwnerEpoch() != request.getAdmission().getOwnerEpoch())
            throw new SecurityException("确认请求与原准入不匹配");
        return ServiceCallSignatures.sign(InboxCallContract.ACK, request, InboxCallContract.CALLER, secret, clock.getAsLong());
    }

    CosmeticGiftCreditInboxRequest sign(CosmeticGiftCreditInboxRequest request) {
        return ServiceCallSignatures.sign(InboxCallContract.ENQUEUE_COSMETIC_GIFT_CREDIT, request, InboxCallContract.CALLER, secret,
                clock.getAsLong());
    }

    /**
     * 核一张赠礼入账回执：答的是这次请求，并且确实是收件箱签的。核不过抛 {@link SecurityException}，消息是固定的告警原因——
     * 「对方确定收不到」要退真实灵石，没核过的回执一律不作数。
     */
    CosmeticGiftCreditInboxResponse verified(CosmeticGiftCreditInboxRequest request, CosmeticGiftCreditInboxResponse reply) {
        if (!reply.getRequestDigest().equals(ServiceCallSignatures.digest(request))) {
            throw new SecurityException("receipt_digest_mismatch");
        }
        try {
            replies.verify(InboxCallContract.ENQUEUE_COSMETIC_GIFT_CREDIT + "/reply", reply);
        } catch (SecurityException forged) {
            throw new SecurityException("receipt_not_verified", forged);
        }
        return reply;
    }
}
