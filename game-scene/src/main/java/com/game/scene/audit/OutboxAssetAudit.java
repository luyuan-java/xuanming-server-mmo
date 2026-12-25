package com.game.scene.audit;

import com.game.audit.proto.AssetKind;
import com.game.audit.proto.TransactionLogRecord;
import com.game.audit.proto.TransactionReason;
import com.game.scene.world.SceneClock;

/**
 * 资产流水的生产实现：组好记录（时刻、zone 在这里盖上）排进审计队列，随这名玩家的下一笔存档提交。
 * 货币增加 / 物品入包记获得方（to_player），货币扣减 / 物品销毁记扣减方（from_player），同 mmorpg TransactionLogSystem。
 */
public final class OutboxAssetAudit implements AssetAudit {

    private final PlayerAuditOutboxBuffer buffer;
    private final SceneClock clock;
    private final int zoneId;

    public OutboxAssetAudit(PlayerAuditOutboxBuffer buffer, SceneClock clock, int zoneId) {
        this.buffer = buffer;
        this.clock = clock;
        this.zoneId = zoneId;
    }

    @Override
    public void currencyChanged(long playerId, int currencyType, long delta, long before, long after, Reason reason,
                                long correlationId, String extra) {
        TransactionLogRecord.Builder record = TransactionLogRecord.newBuilder()
                .setCorrelationId(correlationId)
                .setExtra(boundedExtra(extra))
                .setTimeMs(clock.epochMillis())
                .setReason(reasonOf(reason))
                .setKind(AssetKind.ASSET_CURRENCY)
                .setCurrencyType(currencyType)
                .setCurrencyDelta(delta)
                .setBalanceBefore(before)
                .setBalanceAfter(after)
                .setZoneId(zoneId);
        if (delta >= 0) {
            record.setToPlayer(playerId);
        } else {
            record.setFromPlayer(playerId);
        }
        buffer.stage(record);
    }

    @Override
    public void itemGained(long playerId, long itemUuid, int configId, long quantity, Reason reason, long correlationId,
                           String extra) {
        buffer.stage(item(itemUuid, configId, quantity, reason, correlationId, extra).setToPlayer(playerId));
    }

    @Override
    public void itemDestroyed(long playerId, long itemUuid, int configId, long quantity, Reason reason,
                              long correlationId, String extra) {
        buffer.stage(item(itemUuid, configId, quantity, reason, correlationId, extra).setFromPlayer(playerId));
    }

    private TransactionLogRecord.Builder item(long itemUuid, int configId, long quantity, Reason reason,
                                              long correlationId, String extra) {
        return TransactionLogRecord.newBuilder()
                .setTimeMs(clock.epochMillis())
                .setReason(reasonOf(reason))
                .setKind(AssetKind.ASSET_ITEM)
                .setItemUuid(itemUuid)
                .setItemConfigId(configId)
                // 数量是 uint32（基线同）：一批的量本来就不超过 2^32−1
                .setItemQuantity((int) Math.min(quantity, 0xFFFF_FFFFL))
                .setCorrelationId(correlationId)
                .setExtra(boundedExtra(extra))
                .setZoneId(zoneId);
    }

    /** extra 超过列宽时整段换成截断标记（截半个 JSON 没有意义）。 */
    static String boundedExtra(String extra) {
        if (extra == null) {
            return "";
        }
        return extra.length() > MAX_EXTRA ? EXTRA_TRUNCATED : extra;
    }

    /** 新增 Reason 不加映射编译不过（穷举 switch），流水原因不会悄悄变成未指定。 */
    static TransactionReason reasonOf(Reason reason) {
        return switch (reason) {
            case GM_GRANT -> TransactionReason.TX_GM_GRANT;
            case GM_DEDUCT -> TransactionReason.TX_GM_DEDUCT;
            case ATTRIBUTE_RESET -> TransactionReason.TX_ATTRIBUTE_RESET;
            case ATTRIBUTE_SCHEME_CREATE -> TransactionReason.TX_ATTRIBUTE_SCHEME_CREATE;
            case SKILL_UPGRADE -> TransactionReason.TX_SKILL_UPGRADE;
            case PET_RESET -> TransactionReason.TX_PET_RESET;
            case PET_RENAME -> TransactionReason.TX_PET_RENAME;
            case PET_BUY -> TransactionReason.TX_SHOP_BUY;
            case DEFERRED_CLAWBACK -> TransactionReason.TX_DEFERRED_CLAWBACK;
            case GUILD_DONATE -> TransactionReason.TX_GUILD_DONATE;
            case GUILD_SHOP -> TransactionReason.TX_GUILD_SHOP;
            case GUILD_ACTIVITY_REWARD -> TransactionReason.TX_GUILD_ACTIVITY_REWARD;
            case GUILD_BOUNTY_ESCROW -> TransactionReason.TX_GUILD_BOUNTY_ESCROW;
            case GUILD_WAR_REWARD -> TransactionReason.TX_GUILD_WAR_REWARD;
            case GUILD_BOUNTY_PAYOUT -> TransactionReason.TX_GUILD_BOUNTY_PAYOUT;
            case AUCTION_SELL -> TransactionReason.TX_AUCTION_SELL;
            case AUCTION_BUY -> TransactionReason.TX_AUCTION_BUY;
            case AUCTION_RETURN -> TransactionReason.TX_AUCTION_RETURN;
            case TRADE -> TransactionReason.TX_TRADE;
            case MAIL_ATTACHMENT -> TransactionReason.TX_MAIL_ATTACHMENT;
            case QUEST_REWARD -> TransactionReason.TX_QUEST_REWARD;
            case SYSTEM_GRANT -> TransactionReason.TX_SYSTEM_GRANT;
            case ITEM_DESTROY -> TransactionReason.TX_ITEM_DESTROY;
            case BATTLE_REWARD -> TransactionReason.TX_BATTLE_REWARD;
            case ITEM_AWARD -> TransactionReason.TX_ITEM_AWARD;
            case EQUIP_ENHANCE -> TransactionReason.TX_EQUIP_ENHANCE;
            case EQUIP_INLAY -> TransactionReason.TX_EQUIP_INLAY;
            case EQUIP_GEM_REMOVE -> TransactionReason.TX_EQUIP_GEM_REMOVE;
            case AFK_PASS_BUY -> TransactionReason.TX_AFK_PASS_BUY;
            case MYSTERY_MERCHANT_BUY -> TransactionReason.TX_SHOP_BUY;
            case SEASON_SEAL_CATCHUP -> TransactionReason.TX_SEASON_SEAL_CATCHUP;
            case PAYMENT_REVERSAL -> TransactionReason.TX_PAYMENT_REVERSAL;
            case ROLE_RENAME -> TransactionReason.TX_ROLE_RENAME;
            case APPEARANCE_SWITCH -> TransactionReason.TX_APPEARANCE_SWITCH;
            case TRIAL_JOURNAL_MILESTONE -> TransactionReason.TX_TRIAL_JOURNAL_MILESTONE;
            case TRIAL_ARTIFACT_REDEEM -> TransactionReason.TX_TRIAL_ARTIFACT_REDEEM;
            case EQUIP_POLISH_REFORGE -> TransactionReason.TX_EQUIP_POLISH_REFORGE;
            case SKILL_SCROLL_CRAFT -> TransactionReason.TX_SKILL_SCROLL_CRAFT;
            case CRAFT_PROXY_FEE -> TransactionReason.TX_CRAFT_PROXY_FEE;
            case SPIRIT_SHOP_BUY -> TransactionReason.TX_SPIRIT_SHOP_BUY;
            case TRAVEL_PASS_UNLOCK -> TransactionReason.TX_TRAVEL_PASS_UNLOCK;
            case TRAVEL_PASS_REWARD -> TransactionReason.TX_TRAVEL_PASS_REWARD;
            case SKILL_LOADOUT_RENT -> TransactionReason.TX_SKILL_LOADOUT_RENT;
            case JIANGHU_DUEL_FEE -> TransactionReason.TX_JIANGHU_DUEL_FEE;
            case JIANGHU_DUEL_REFUND -> TransactionReason.TX_JIANGHU_DUEL_REFUND;
            case JIANGHU_CLEAR_MARK -> TransactionReason.TX_JIANGHU_CLEAR_DEFEAT_MARK;
            case APPEARANCE_SERIES_BUNDLE -> TransactionReason.TX_APPEARANCE_SERIES_BUNDLE;
            case AFK_PASS_BONUS_GRANT -> TransactionReason.TX_AFK_PASS_BONUS_GRANT;
            case SOCIAL_CELEBRATION_CAST -> TransactionReason.TX_SOCIAL_CELEBRATION_CAST;
            case COSMETIC_GIFT_SEND -> TransactionReason.TX_COSMETIC_GIFT_SEND;
            case COSMETIC_GIFT_REFUND -> TransactionReason.TX_COSMETIC_GIFT_REFUND;
            case COSMETIC_GIFT_REVOKE -> TransactionReason.TX_COSMETIC_GIFT_REVOKE;
            case BAG_EXPAND -> TransactionReason.TX_BAG_EXPAND;
            case PET_SQUAD_SLOT_UNLOCK -> TransactionReason.TX_PET_SQUAD_SLOT_UNLOCK;
            case BUILD_BOOKMARK_EXPAND -> TransactionReason.TX_BUILD_BOOKMARK_EXPAND;
            case GUILD_EMBLEM_UNLOCK -> TransactionReason.TX_GUILD_EMBLEM_UNLOCK;
            case GUILD_BOUNTY_REFUND -> TransactionReason.TX_GUILD_BOUNTY_REFUND;
            case GUILD_EMBLEM_REFUND -> TransactionReason.TX_GUILD_EMBLEM_REFUND;
        };
    }
}
