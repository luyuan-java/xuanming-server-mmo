package com.game.guild.service;

import static com.game.guild.service.GuildServiceFixture.ZONE;
import static com.game.guild.service.GuildServiceFixture.d;
import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.proto.AssetStream;
import com.game.guild.asset.AssetOp;
import com.game.guild.asset.AssetOpProcessor;
import com.game.guild.asset.AssetOpStatus;
import com.game.guild.asset.DeliveryOrigin;
import com.game.guild.rules.GuildReject;
import com.game.guild.rules.GuildTips;
import com.game.guild.store.EconomyStore.EmblemEquipped;
import com.game.guild.store.EconomyStore.OpState;
import com.game.guild.store.EconomyStore.Reserved;
import com.game.guild.store.GuildData;
import com.game.guild.store.TxOutcome;
import com.game.guild.store.pb.GuildAssetOpStatus;
import com.game.proto.SyncDomain;
import com.game.proto.TransactionType;
import com.game.proto.common.base.CurrencyType;
import com.game.proto.guild.EquipGuildEmblemRequest;
import com.game.proto.guild.EquipGuildEmblemResponse;
import com.game.proto.guild.GuildAssetOrderStatus;
import com.game.proto.guild.UnlockGuildEmblemRequest;
import com.game.proto.guild.UnlockGuildEmblemResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** B3 帮会定制帮徽解锁与切换：仅帮主个人真实灵石买断，不动帮会资金。 */
class GuildEmblemServiceTest {

    private static final long GUILD_ID = 500;
    private static final long LEADER = 1001;
    private static final long MEMBER = 1002;

    private final GuildServiceFixture f = new GuildServiceFixture();
    private final List<AssetOp> delivered = new ArrayList<>();
    private GuildEconomyService economy;

    @BeforeEach
    void setUp() {
        f.zones.put(LEADER, ZONE);
        f.zones.put(MEMBER, ZONE);
        f.names.put(LEADER, "帮主");
        f.names.put(MEMBER, "帮众");
        f.store.put(guildWith(0, 0L, 9999L));
        AssetOpProcessor channel = (op, origin, budget) -> {
            delivered.add(op);
            f.economyStore.opStates.put(op.opId(), new OpState(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_APPLIED, 0, 0));
            return CompletableFuture.completedFuture(new AssetOpProcessor.Processed(null, false, AssetOpStatus.APPLIED));
        };
        economy = f.economy(channel, Runnable::run);
    }

    @AfterEach
    void tearDown() {
        f.close();
    }

    private static GuildData guildWith(int emblemSkinId, long unlockedBits, long funds) {
        return new GuildData(GUILD_ID, "留灯帮", LEADER, 3, "", 1000, 30, ZONE, 0, funds,
                List.of(new GuildData.Member(LEADER, 3, 1000, 1000, 100, 100),
                        new GuildData.Member(MEMBER, 0, 1000, 1000, 0, 0)),
                emblemSkinId, unlockedBits);
    }

    @Test
    void 仅帮主可解锁与切换帮徽_报价校验与真实灵石扣费不碰帮会资金() {
        // 1. 非法帮徽 ID -> 14076
        UnlockGuildEmblemResponse invalid = economy.unlockGuildEmblem(LEADER,
                UnlockGuildEmblemRequest.newBuilder().setClientRequestId(101).setEmblemId(7).build(), d()).join();
        assertThat(invalid.getErrorMessage().getId()).isEqualTo(GuildTips.EMBLEM_INVALID);

        // 2. 报价防呆（emblem 4 价格 300 真实灵石，传入 180 -> 14079）
        UnlockGuildEmblemResponse priceMismatch = economy.unlockGuildEmblem(LEADER,
                UnlockGuildEmblemRequest.newBuilder().setClientRequestId(102).setEmblemId(4)
                        .setExpectedPriceDiamond(180).build(), d()).join();
        assertThat(priceMismatch.getErrorMessage().getId()).isEqualTo(GuildTips.EMBLEM_PRICE_CHANGED);
        assertThat(priceMismatch.getCostDiamond()).as("回现价，客户端据此重新确认").isEqualTo(300L);
        UnlockGuildEmblemResponse noPrice = economy.unlockGuildEmblem(LEADER,
                UnlockGuildEmblemRequest.newBuilder().setClientRequestId(105).setEmblemId(4).build(), d()).join();
        assertThat(noPrice.getErrorMessage().getId()).as("没带报价也不放行").isEqualTo(GuildTips.EMBLEM_PRICE_CHANGED);

        // 3. 普通成员发起 -> NOT_LEADER (14005)
        UnlockGuildEmblemResponse nonLeader = economy.unlockGuildEmblem(MEMBER,
                UnlockGuildEmblemRequest.newBuilder().setClientRequestId(103).setEmblemId(1)
                        .setExpectedPriceDiamond(180).build(), d()).join();
        assertThat(nonLeader.getErrorMessage().getId()).isEqualTo(GuildTips.NOT_LEADER);

        // 4. 帮主解锁 emblem 4（300 真实灵石）走 ASSET_STREAM_GUILD_DEBIT + TX_GUILD_EMBLEM_UNLOCK
        f.economyStore.emblemUnlock = in -> {
            assertThat(in.costDiamond()).isEqualTo(300L);
            return TxOutcome.ok(new Reserved(1L, 100L));
        };
        UnlockGuildEmblemResponse ok = economy.unlockGuildEmblem(LEADER,
                UnlockGuildEmblemRequest.newBuilder().setClientRequestId(104).setEmblemId(4)
                        .setExpectedPriceDiamond(300).build(), d()).join();
        assertThat(ok.hasErrorMessage()).isFalse();
        assertThat(ok.getStatus()).isEqualTo(GuildAssetOrderStatus.GUILD_ASSET_ORDER_STATUS_APPLIED);
        assertThat(ok.getCostDiamond()).isEqualTo(300L);
        assertThat(delivered).hasSize(1);
        AssetOp op = delivered.getFirst();
        assertThat(op.stream()).isEqualTo(AssetStream.ASSET_STREAM_GUILD_DEBIT_VALUE);
        assertThat(op.txType()).isEqualTo(TransactionType.TX_GUILD_EMBLEM_UNLOCK_VALUE);
        assertThat(op.bundle().getCurrenciesCount()).isEqualTo(1);
        assertThat(op.bundle().getCurrencies(0).getCurrencyType()).isEqualTo(CurrencyType.CURRENCY_TYPE_DIAMOND_VALUE);
        assertThat(op.bundle().getCurrencies(0).getAmount()).isEqualTo(300L);

        // 5. 切换未解锁帮徽 -> 14078；切换已解锁 / 默认 0 -> 成功并推送
        f.economyStore.emblemEquip = (gid, eid) -> eid == 4 || eid == 0
                ? TxOutcome.ok(new EmblemEquipped(gid, LEADER, eid, List.of(LEADER, MEMBER)))
                : TxOutcome.reject(GuildReject.EMBLEM_NOT_UNLOCKED);
        EquipGuildEmblemResponse notOwned = economy.equipGuildEmblem(LEADER,
                EquipGuildEmblemRequest.newBuilder().setEmblemId(2).build(), d());
        assertThat(notOwned.getErrorMessage().getId()).isEqualTo(GuildTips.EMBLEM_NOT_UNLOCKED);

        f.store.put(guildWith(4, 1L << 3, 9999L));
        EquipGuildEmblemResponse equipped = economy.equipGuildEmblem(LEADER,
                EquipGuildEmblemRequest.newBuilder().setEmblemId(4).build(), d());
        assertThat(equipped.hasErrorMessage()).isFalse();
        assertThat(equipped.getGuild().getEmblemSkinId()).isEqualTo(4);
        assertThat(equipped.getGuild().getUnlockedEmblemBits()).isEqualTo(1L << 3);
        assertThat(equipped.getGuild().getFunds()).isEqualTo(9999L);
        assertThat(f.onlyPush().recipients()).as("切换推全帮，除操作者").containsExactly(MEMBER);
        assertThat(f.digests).as("摘要含操作者").containsExactly(new GuildServiceFixture.Digest(List.of(LEADER, MEMBER),
                List.of(SyncDomain.SYNC_DOMAIN_GUILD)));
    }

    private UnlockGuildEmblemResponse unlock(long requestId, int emblemId, long price) {
        return economy.unlockGuildEmblem(LEADER, UnlockGuildEmblemRequest.newBuilder().setClientRequestId(requestId)
                .setEmblemId(emblemId).setExpectedPriceDiamond(price).build(), d()).join();
    }

    /** 解锁位从 0 起：徽记 k 占第 k-1 位（与客户端、基线同一口径），差一位就会把别的徽记当成已解锁。 */
    @Test
    void 解锁位按徽记编号减一判() {
        f.store.put(guildWith(1, 1L, 0L)); // 只解锁了 1 号
        f.economyStore.emblemUnlock = in -> TxOutcome.ok(new Reserved(1L, 100L));
        UnlockGuildEmblemResponse owned = unlock(201, 1, 180);
        assertThat(owned.getErrorMessage().getId()).isEqualTo(GuildTips.EMBLEM_ALREADY_UNLOCKED);
        assertThat(owned.getGuild().getUnlockedEmblemBits()).isEqualTo(1L);
        assertThat(delivered).isEmpty();

        assertThat(unlock(202, 2, 180).hasErrorMessage()).isFalse();
        assertThat(delivered).hasSize(1);
    }

    @Test
    void 同一枚徽记已有一笔在途_不扣第二笔() {
        f.economyStore.emblemUnlock = in -> TxOutcome.reject(GuildReject.EMBLEM_UNLOCK_PENDING);
        UnlockGuildEmblemResponse pending = unlock(301, 4, 300);
        assertThat(pending.getErrorMessage().getId()).isEqualTo(GuildTips.ASSET_PENDING);
        assertThat(pending.getEmblemId()).isEqualTo(4);
        assertThat(pending.getCostDiamond()).isEqualTo(300L);
        assertThat(pending.getOpId()).isZero();
        assertThat(delivered).isEmpty();
    }

    @Test
    void 预留时才发现已不是帮主_回只有帮主可管理() {
        f.economyStore.emblemUnlock = in -> TxOutcome.reject(GuildReject.RANK_TOO_LOW);
        assertThat(unlock(401, 1, 180).getErrorMessage().getId()).isEqualTo(GuildTips.NOT_LEADER);
        f.economyStore.emblemEquip = (gid, eid) -> TxOutcome.reject(GuildReject.RANK_TOO_LOW);
        assertThat(economy.equipGuildEmblem(MEMBER, EquipGuildEmblemRequest.newBuilder().setEmblemId(0).build(), d())
                .getErrorMessage().getId()).isEqualTo(GuildTips.NOT_LEADER);
    }

    /** 扣到账但帮会已不在：回包照实说扣到了，并带上没解锁的原因。 */
    @Test
    void 扣到账却没解锁_首次回包带原因() {
        f.economyStore.emblemUnlock = in -> TxOutcome.ok(new Reserved(1L, 100L));
        AssetOpProcessor channel = (op, origin, budget) -> {
            f.economyStore.opStates.put(op.opId(), new OpState(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_APPLIED, 0,
                    GuildTips.GUILD_NOT_FOUND));
            return CompletableFuture.completedFuture(new AssetOpProcessor.Processed(null, false, AssetOpStatus.APPLIED));
        };
        economy = f.economy(channel, Runnable::run);
        UnlockGuildEmblemResponse resp = unlock(501, 1, 180);
        assertThat(resp.getStatus()).isEqualTo(GuildAssetOrderStatus.GUILD_ASSET_ORDER_STATUS_APPLIED);
        assertThat(resp.getReasonTipId()).isEqualTo(GuildTips.GUILD_NOT_FOUND);
        assertThat(resp.hasErrorMessage()).isFalse();
    }
}
