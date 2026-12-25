package com.game.data.query;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.audit.proto.TransactionReason;
import com.game.data.store.TransactionLogEntry;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 每个流水原因都得归类：漏掉一个转移类的，存档差异就会说「没转移、可恢复」，照着补就补出两份。 */
class TransferReasonsTest {

    /**
     * 本人的收支：奖励、消费、制作、运维改动。代打费（27 / 38 / 39 / 40）与赠礼（56）有时付给别的玩家，那几条靠附加信息里的收款玩家认，
     * 不能按原因号一概算转移。
     */
    private static final List<TransactionReason> OWN = List.of(
            TransactionReason.TX_REASON_UNSPECIFIED, TransactionReason.TX_QUEST_REWARD, TransactionReason.TX_SYSTEM_GRANT,
            TransactionReason.TX_GM_GRANT, TransactionReason.TX_GM_DEDUCT, TransactionReason.TX_SHOP_BUY,
            TransactionReason.TX_ITEM_DESTROY, TransactionReason.TX_ATTRIBUTE_RESET,
            TransactionReason.TX_ATTRIBUTE_SCHEME_CREATE, TransactionReason.TX_PET_RESET, TransactionReason.TX_PET_RENAME,
            TransactionReason.TX_BATTLE_REWARD, TransactionReason.TX_SKILL_UPGRADE, TransactionReason.TX_ITEM_AWARD,
            TransactionReason.TX_DEFERRED_CLAWBACK, TransactionReason.TX_EQUIP_ENHANCE, TransactionReason.TX_EQUIP_INLAY,
            TransactionReason.TX_EQUIP_GEM_REMOVE, TransactionReason.TX_AFK_PASS_BUY, TransactionReason.TX_ROLE_RENAME,
            TransactionReason.TX_APPEARANCE_SWITCH, TransactionReason.TX_SEASON_SEAL_CATCHUP,
            TransactionReason.TX_TRIAL_JOURNAL_MILESTONE, TransactionReason.TX_TRIAL_ARTIFACT_REDEEM,
            TransactionReason.TX_EQUIP_POLISH_REFORGE, TransactionReason.TX_SKILL_SCROLL_CRAFT,
            TransactionReason.TX_CRAFT_PROXY_FEE, TransactionReason.TX_SPIRIT_SHOP_BUY,
            TransactionReason.TX_TRAVEL_PASS_UNLOCK, TransactionReason.TX_TRAVEL_PASS_REWARD,
            TransactionReason.TX_SKILL_LOADOUT_RENT, TransactionReason.TX_JIANGHU_DUEL_FEE,
            TransactionReason.TX_JIANGHU_DUEL_REFUND, TransactionReason.TX_JIANGHU_CLEAR_DEFEAT_MARK,
            TransactionReason.TX_APPEARANCE_SERIES_BUNDLE, TransactionReason.TX_AFK_PASS_BONUS_GRANT,
            TransactionReason.TX_SOCIAL_CELEBRATION_CAST, TransactionReason.TX_COSMETIC_GIFT_SEND,
            TransactionReason.TX_BAG_EXPAND, TransactionReason.TX_PET_SQUAD_SLOT_UNLOCK,
            TransactionReason.TX_BUILD_BOOKMARK_EXPAND, TransactionReason.TX_ROLLBACK_RESTORE,
            TransactionReason.TX_CLAWBACK, TransactionReason.TX_BATCH_RECALL);

    @Test
    void 每个原因恰好归到一类() {
        List<Integer> classified = new ArrayList<>(TransferReasons.ALL);
        OWN.forEach(r -> classified.add(r.getNumber()));

        assertThat(classified).as("新增的原因先想清楚钱物有没有到别人手里，再放进 TransferReasons.ALL 或这里的 OWN")
                .containsExactlyInAnyOrderElementsOf(Arrays.stream(TransactionReason.values())
                        .filter(r -> r != TransactionReason.UNRECOGNIZED).map(TransactionReason::getNumber).toList());
    }

    @Test
    void 扣减是不是交给了别人_看接收方或原因() {
        assertThat(TransferReasons.handedOver(debit(8, TransactionReason.TX_REASON_UNSPECIFIED))).as("写明了接收方").isTrue();
        assertThat(TransferReasons.handedOver(debit(0, TransactionReason.TX_AUCTION_SELL))).as("上架托管").isTrue();
        assertThat(TransferReasons.handedOver(debit(0, TransactionReason.TX_ITEM_DESTROY))).isFalse();
        assertThat(TransferReasons.handedOver(debit(7, TransactionReason.TX_ITEM_DESTROY))).as("自己到自己").isFalse();
    }

    private static TransactionLogEntry debit(long to, TransactionReason reason) {
        TransactionLogEntry e = new TransactionLogEntry();
        e.setFromPlayer(7);
        e.setToPlayer(to);
        e.setReason(reason.getNumber());
        return e;
    }
}
