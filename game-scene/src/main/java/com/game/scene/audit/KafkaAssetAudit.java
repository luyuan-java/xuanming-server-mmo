package com.game.scene.audit;

import com.game.audit.proto.AssetKind;
import com.game.audit.proto.TransactionLogRecord;
import com.game.audit.proto.TransactionReason;
import com.game.scene.world.SceneClock;

/**
 * 资产流水发往 Kafka（经 {@link AuditPipeline}）。在场景逻辑线程上调用：只组装不可变的草稿（时刻、zone 在这里盖上），立刻返回。
 * 货币增加 / 物品入包记获得方（to_player），货币扣减 / 物品销毁记扣减方（from_player），同 mmorpg TransactionLogSystem。
 */
public final class KafkaAssetAudit implements AssetAudit {

    private final AuditPipeline pipeline;
    private final SceneClock clock;
    private final int zoneId;
    private PlayerAuditOutboxBuffer outboxBuffer;

    public KafkaAssetAudit(AuditPipeline pipeline, SceneClock clock, int zoneId) {
        this.pipeline = pipeline;
        this.clock = clock;
        this.zoneId = zoneId;
    }

    /** 启用提交绑定审计发件箱暂存（PARITY 2026-11-06 + 2026-11-12 R13）：流水等玩家存档提交确认后再放行。 */
    public KafkaAssetAudit withOutboxBuffer(PlayerAuditOutboxBuffer outboxBuffer) {
        this.outboxBuffer = outboxBuffer;
        return this;
    }

    private void emit(TransactionLogRecord record) {
        PlayerAuditOutboxBuffer buffer = this.outboxBuffer;
        if (buffer != null) {
            buffer.stage(record);
        } else {
            pipeline.submitTransaction(record);
        }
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
        emit(record.build());
    }

    @Override
    public void itemGained(long playerId, long itemUuid, int configId, long quantity, Reason reason, long correlationId,
                           String extra) {
        emit(item(itemUuid, configId, quantity, reason, correlationId, extra)
                .setToPlayer(playerId).build());
    }

    @Override
    public void itemDestroyed(long playerId, long itemUuid, int configId, long quantity, Reason reason,
                              long correlationId, String extra) {
        emit(item(itemUuid, configId, quantity, reason, correlationId, extra)
                .setFromPlayer(playerId).build());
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
            case AFK_PASS_BUY -> TransactionReason.TX_SHOP_BUY;
            case MYSTERY_MERCHANT_BUY -> TransactionReason.TX_SHOP_BUY;
            case EQUIP_CRAFT -> TransactionReason.TX_EQUIP_ENHANCE;
            case SEASON_SEAL_CATCHUP -> TransactionReason.TX_SHOP_BUY;
            case PAYMENT_REVERSAL -> TransactionReason.TX_PAYMENT_REVERSAL;
            case TRIAL_JOURNAL_MILESTONE -> TransactionReason.TX_TRIAL_JOURNAL_MILESTONE;
            case TRIAL_ARTIFACT_REDEEM -> TransactionReason.TX_TRIAL_ARTIFACT_REDEEM;
            case EQUIP_POLISH_REFORGE -> TransactionReason.TX_EQUIP_POLISH_REFORGE;
            case SKILL_SCROLL_CRAFT -> TransactionReason.TX_SKILL_SCROLL_CRAFT;
            case CRAFT_PROXY_FEE -> TransactionReason.TX_CRAFT_PROXY_FEE;
            case SPIRIT_SHOP_BUY -> TransactionReason.TX_SPIRIT_SHOP_BUY;
            case TRAVEL_PASS_UNLOCK -> TransactionReason.TX_TRAVEL_PASS_UNLOCK;
            case TRAVEL_PASS_REWARD -> TransactionReason.TX_TRAVEL_PASS_REWARD;
            case SKILL_LOADOUT_RENT -> TransactionReason.TX_SKILL_LOADOUT_RENT;
            case JIANGHU_DUEL_FEE -> TransactionReason.TX_SHOP_BUY;
            case JIANGHU_DUEL_REFUND -> TransactionReason.TX_SYSTEM_GRANT;
            case JIANGHU_CLEAR_MARK -> TransactionReason.TX_ITEM_DESTROY;
            case APPEARANCE_SERIES_BUNDLE -> TransactionReason.TX_SHOP_BUY;
            case AFK_PASS_BONUS_GRANT -> TransactionReason.TX_SYSTEM_GRANT;
            case SOCIAL_CELEBRATION_CAST -> TransactionReason.TX_ITEM_DESTROY;
            case SOCIAL_CELEBRATION_CLAIM -> TransactionReason.TX_SYSTEM_GRANT;
            case COSMETIC_GIFT_SEND -> TransactionReason.TX_SHOP_BUY;
            case COSMETIC_GIFT_REFUND -> TransactionReason.TX_SYSTEM_GRANT;
            case COSMETIC_GIFT_REVOKE -> TransactionReason.TX_PAYMENT_REVERSAL;
            case BAG_EXPAND -> TransactionReason.TX_SHOP_BUY;
            case PET_SQUAD_SLOT_UNLOCK -> TransactionReason.TX_SHOP_BUY;
            case BUILD_BOOKMARK_EXPAND -> TransactionReason.TX_SHOP_BUY;
            case GUILD_EMBLEM_UNLOCK -> TransactionReason.TX_SHOP_BUY;
        };
    }
}
