package com.game.guild.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.common.deadline.Deadline;
import com.game.guild.asset.AssetOpStatus;
import com.game.guild.asset.DeliveryOrigin;
import com.game.guild.asset.GuildAssetStore;
import com.game.guild.asset.GuildAssetStore.FinalizeResult;
import com.game.guild.asset.GuildAssetStore.OpKey;
import com.game.guild.asset.GuildAssetStore.Orphan;
import com.game.guild.asset.InMemoryTerminalCleanupWatermark;
import com.game.guild.asset.JdbcGuildAssetStore;
import com.game.guild.rules.GuildLimits;
import com.game.guild.rules.GuildTips;
import com.game.guild.store.EmblemRefundOwedStore.Conversion;
import com.game.guild.store.EmblemRefundOwedStore.Owed;
import com.game.guild.store.pb.GuildAssetOpKind;
import com.game.guild.store.pb.GuildAssetOpRow;
import com.game.guild.store.pb.GuildAssetOpStatus;
import com.game.guild.war.GuildWarStore.RoleFence;
import com.game.proto.TransactionType;
import com.google.protobuf.ByteString;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * 帮徽买断扣到账却没处置的退款（基线 guild_emblem_refund_flow_test.go、emblem_refund_owed_test.go）：欠款与终结同一次提交；一笔买断至多转成一条
 * 退款指令，金额是原扣款包的字节；收不了的人不能挡住后面的人。
 */
class EmblemRefundOwedStoreTest {

    private static final long NOW = GuildH2.NOW;
    private static final long PLAYER = 42;
    private static final long PURCHASE = 9_001;
    private static final ByteString PRICE = EconomyFixtures.donatePayload(180);

    private final GuildH2 db = new GuildH2();
    private final EmblemRefundOwedStore owedStore = new EmblemRefundOwedStore(db.backgroundTx(), RoleFence.PLAYER_TABLE);
    private final GuildAssetStore assets = new JdbcGuildAssetStore(db.backgroundTx(), GuildAssetStore.Listener.NONE,
            new InMemoryTerminalCleanupWatermark(), false);
    private final AtomicLong refundOpIds = new AtomicLong(50_000);

    @AfterEach
    void close() throws SQLException {
        db.close();
    }

    private void owe(long playerId, long purchaseOpId, long createdMs) {
        db.update(EmblemRefundOwedStore.INSERT, playerId, purchaseOpId, 77L, 2, PRICE.toByteArray(), createdMs);
    }

    private Conversion convert(long refundOpId) {
        return owedStore.convert(new Owed(PLAYER, PURCHASE, 77, 2, PRICE.toByteArray(), NOW), refundOpId, NOW + 1);
    }

    private int convertDue() {
        return owedStore.convertDue(refundOpIds::incrementAndGet, () -> NOW + 1, Deadline.after(20_000));
    }

    private FinalizeResult finalizePurchase(int emblemId) {
        db.op(GuildAssetOpRow.newBuilder().setOpId(PURCHASE).setPlayerId(PLAYER).setStream(EconomyFixtures.DEBIT).setSeq(1).setGuildId(77)
                .setKind(GuildAssetOpKind.GUILD_ASSET_OP_KIND_EMBLEM_UNLOCK).setStatus(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING)
                .setPayload(PRICE).setRefId(emblemId).setRefCount(1).setTxType(TransactionType.TX_GUILD_EMBLEM_UNLOCK_VALUE)
                .setStreamEpoch(NOW).setCreatedMs(NOW).setUpdatedMs(NOW).build());
        return assets.finalizeOp(new OpKey(PURCHASE, PLAYER), AssetOpStatus.APPLIED, EconomyFixtures.applied(), NOW, DeliveryOrigin.SYNC,
                Deadline.after(5_000));
    }

    @Test
    void 扣到账时帮会已解散_同一次提交记欠款并写明原因_再转成一条原额退款() {
        db.player(PLAYER);
        FinalizeResult result = finalizePurchase(2);
        assertThat(result.counterparty().orphan()).isEqualTo(Orphan.EMBLEM_GUILD_GONE);
        assertThat(result.op().refundQueued()).isTrue();
        assertThat(db.op(PURCHASE).getStatus()).isEqualTo(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_APPLIED);
        assertThat(db.op(PURCHASE).getReasonTipId()).as("重放同一个请求也要说真话").isEqualTo(GuildTips.GUILD_NOT_FOUND);
        assertThat(db.count("guild_emblem_refund_owed")).isEqualTo(1);

        assertThat(convertDue()).isEqualTo(1);
        GuildAssetOpRow refund = db.op(refundOpIds.get());
        assertThat(refund.getKind()).isEqualTo(GuildAssetOpKind.GUILD_ASSET_OP_KIND_EMBLEM_REFUND);
        assertThat(refund.getStatus()).isEqualTo(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING);
        assertThat(refund.getStream()).isEqualTo(EconomyFixtures.CREDIT);
        assertThat(refund.getTxType()).isEqualTo(TransactionType.TX_GUILD_EMBLEM_REFUND_VALUE);
        assertThat(refund.getPayload()).isEqualTo(PRICE);
        assertThat(refund.getRefId()).isEqualTo(2);
        assertThat(refund.getDeadlineMs()).as("退自己的钱不设截止").isZero();
        assertThat(db.count("guild_emblem_refund_owed")).isZero();
        assertThat(convertDue()).as("转走就没有第二笔").isZero();
        assertThat(db.count("guild_asset_op")).isEqualTo(2);
    }

    @Test
    void 徽记编号无效同样退款_帮会还在时正常解锁不记欠款() {
        db.guild(77, 1, PLAYER);
        assertThat(finalizePurchase(GuildLimits.MAX_GUILD_EMBLEM_ID + 1).counterparty().orphan()).isEqualTo(Orphan.EMBLEM_UNKNOWN);
        assertThat(db.op(PURCHASE).getReasonTipId()).isEqualTo(GuildTips.EMBLEM_INVALID);
        assertThat(db.count("guild_emblem_refund_owed")).isEqualTo(1);
        assertThat(db.number("SELECT unlocked_emblem_bits FROM guild WHERE guild_id = 77")).isZero();

        db.update("DELETE FROM guild_emblem_refund_owed");
        db.update("DELETE FROM guild_asset_op");
        assertThat(finalizePurchase(2).counterparty().orphan()).isNull();
        assertThat(db.number("SELECT unlocked_emblem_bits FROM guild WHERE guild_id = 77")).as("2 号徽记是第 1 位").isEqualTo(2);
        assertThat(db.number("SELECT emblem_skin_id FROM guild WHERE guild_id = 77")).isEqualTo(2);
        assertThat(db.count("guild_emblem_refund_owed")).isZero();
    }

    @Test
    void 寄售中等着_别的副本转走了不重复_角色已删才放弃() {
        owe(PLAYER, PURCHASE, NOW);
        db.player(PLAYER);
        db.update("UPDATE player SET trade_listing_id = 5 WHERE player_id = ?", PLAYER);
        assertThat(convert(60_001)).isEqualTo(Conversion.FROZEN);
        assertThat(db.count("guild_emblem_refund_owed")).isEqualTo(1);

        db.update("UPDATE player SET trade_listing_id = 0 WHERE player_id = ?", PLAYER);
        assertThat(convert(60_002)).isEqualTo(Conversion.CONVERTED);
        assertThat(convert(60_003)).isEqualTo(Conversion.GONE);
        assertThat(db.count("guild_asset_op")).isEqualTo(1);

        owe(PLAYER, PURCHASE, NOW);
        db.update("DELETE FROM player WHERE player_id = ?", PLAYER);
        assertThat(convert(60_004)).isEqualTo(Conversion.ABANDONED);
        assertThat(db.count("guild_emblem_refund_owed")).isZero();
        assertThat(db.count("guild_asset_op")).isEqualTo(1);
    }

    @Test
    void 一个人的未决指令满了_别人的照样转() {
        db.player(PLAYER);
        db.player(43);
        int owedToPlayer = GuildLimits.ASSET_OP_MAX_PENDING + EmblemRefundOwedStore.PAGE_SIZE;
        for (int i = 0; i < owedToPlayer; i++) {
            owe(PLAYER, 100 + i, NOW);
        }
        owe(43, 1, NOW + 1);
        assertThat(convertDue()).isEqualTo(GuildLimits.ASSET_OP_MAX_PENDING + 1);
        assertThat(db.number("SELECT COUNT(*) FROM guild_emblem_refund_owed WHERE player_id = ?", PLAYER))
                .isEqualTo(owedToPlayer - GuildLimits.ASSET_OP_MAX_PENDING);
        assertThat(db.number("SELECT COUNT(*) FROM guild_asset_op WHERE player_id = 43")).isEqualTo(1);
        assertThat(convertDue()).isZero();
    }

    @Test
    void 发不出退款指令号时整轮停下_行都留着() {
        db.player(PLAYER);
        owe(PLAYER, PURCHASE, NOW);
        assertThatThrownBy(() -> owedStore.convertDue(() -> 0L, () -> NOW, Deadline.after(5_000)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(db.count("guild_emblem_refund_owed")).isEqualTo(1);
    }
}
