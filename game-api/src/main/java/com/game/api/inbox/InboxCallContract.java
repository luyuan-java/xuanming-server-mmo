package com.game.api.inbox;

/** scene与Inbox共用的正规内部签名方法域；密钥值只从进程环境注入。 */
public final class InboxCallContract {
    private InboxCallContract() {}
    public static final String FETCH = "/player_inbox.PlayerInbox/FetchItems";
    public static final String ACK = "/player_inbox.PlayerInbox/AckItems";
    /** 好友赠礼到账；回执按「方法名 + /reply」由 {@link #REPLIER} 用同一把密钥签名，调用方核过才采信。 */
    public static final String ENQUEUE_COSMETIC_GIFT_CREDIT = "/player_inbox.PlayerInbox/EnqueueCosmeticGiftCredit";
    public static final String REPLIER = "inbox";
    public static final String CALLER = "scene";
    public static final String SECRET_ENV = "MMORPG_INTERNAL_SECRET_SCENE";
}
