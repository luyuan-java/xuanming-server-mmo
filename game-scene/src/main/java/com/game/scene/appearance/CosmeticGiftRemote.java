package com.game.scene.appearance;

import com.game.proto.player_inbox.CosmeticGiftCreditPayload;
import java.util.concurrent.CompletableFuture;

/**
 * 好友赠礼要问的两个外部服务：好友服务（满 7 天好友、互不拉黑）与受赠方的收件箱（同 C++ {@code cosmetic_gift_remote}）。
 * 两个调用都不阻塞、总会正常完成；在哪个线程完成不作保证，由 {@link CosmeticGiftService} 切回逻辑线程。
 */
public interface CosmeticGiftRemote {

    /** 好友核对的答复。{@code available = false} = 没问到，另外两个字段没有意义，不能当成「不是好友」。 */
    record SocialVerdict(boolean available, boolean hasBlock, boolean friendsFor7Days) {
        static final SocialVerdict UNAVAILABLE = new SocialVerdict(false, false, false);
    }

    /** 一次入账投递的结局。 */
    enum Delivery {
        /** 对方收件箱已经记下这张礼单（首次或重复投递）。 */
        ACCEPTED,
        /** 角色已注销，这张礼单从没收过、也不会再收。 */
        REJECTED_TARGET_GONE,
        /** 签发时刻已出收件箱的受理窗口，这张礼单从没收过、也不会再收。 */
        REJECTED_ISSUE_EXPIRED,
        /** 不知道：对方可能已经收下。不退款，原样重投。 */
        UNKNOWN
    }

    CompletableFuture<SocialVerdict> checkSocial(long senderPlayerId, long targetPlayerId);

    /** 同一礼单号每次重投的内容与签发时刻必须相同，对方按礼单号判重。 */
    CompletableFuture<Delivery> deliverCredit(long targetPlayerId, CosmeticGiftCreditPayload credit, long issuedAtMs);
}
