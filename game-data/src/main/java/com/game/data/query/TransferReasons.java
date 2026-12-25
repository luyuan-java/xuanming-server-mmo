package com.game.data.query;

import com.game.audit.proto.TransactionReason;
import com.game.data.store.TransactionLogEntry;
import java.util.List;

/**
 * 转移类流水原因（data-ops-spec §3.6 第 6 项）：钱物在玩家与别的玩家、帮会、交易、邮件、商城之间过手，单方面还原会多出或少掉一份。
 * 这里列的是经资产通道与收件箱的，它们的扣减行不写接收方，只能按原因认。场景本地扣、付给别人的（代打、赠礼）与本人自用同一个原因号，
 * 靠附加信息里的 {@link com.game.audit.PaidTo} 认。新增原因必须归类，漏了由用例拦下。
 */
public final class TransferReasons {

    public static final List<Integer> ALL = List.of(
            TransactionReason.TX_TRADE_VALUE, TransactionReason.TX_MAIL_ATTACHMENT_VALUE,
            TransactionReason.TX_AUCTION_SELL_VALUE, TransactionReason.TX_AUCTION_BUY_VALUE,
            TransactionReason.TX_AUCTION_RETURN_VALUE, TransactionReason.TX_PAYMENT_REVERSAL_VALUE,
            TransactionReason.TX_GUILD_DONATE_VALUE, TransactionReason.TX_GUILD_SHOP_VALUE,
            TransactionReason.TX_GUILD_ACTIVITY_REWARD_VALUE, TransactionReason.TX_GUILD_BOUNTY_ESCROW_VALUE,
            TransactionReason.TX_GUILD_WAR_REWARD_VALUE, TransactionReason.TX_GUILD_BOUNTY_PAYOUT_VALUE,
            TransactionReason.TX_GUILD_EMBLEM_UNLOCK_VALUE, TransactionReason.TX_GUILD_BOUNTY_REFUND_VALUE,
            TransactionReason.TX_GUILD_EMBLEM_REFUND_VALUE,
            TransactionReason.TX_COSMETIC_GIFT_REFUND_VALUE, TransactionReason.TX_COSMETIC_GIFT_REVOKE_VALUE);

    private TransferReasons() {
    }

    /** 这条扣减流水是不是把东西交给了别人（而不是销毁、消耗）。 */
    public static boolean handedOver(TransactionLogEntry debit) {
        return debit.getToPlayer() != 0 && debit.getToPlayer() != debit.getFromPlayer() || ALL.contains(debit.getReason());
    }
}
