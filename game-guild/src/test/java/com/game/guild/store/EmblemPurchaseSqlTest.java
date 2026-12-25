package com.game.guild.store;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.deadline.Deadline;
import com.game.guild.asset.AssetOpStatus;
import com.game.guild.asset.DeliveryOrigin;
import com.game.guild.asset.GuildAssetStore;
import com.game.guild.asset.GuildAssetStore.OpKey;
import com.game.guild.asset.InMemoryTerminalCleanupWatermark;
import com.game.guild.asset.JdbcGuildAssetStore;
import com.game.guild.rules.GuildReject;
import com.game.guild.rules.GuildRoles;
import com.game.guild.store.EconomyStore.EmblemUnlockReserve;
import com.game.guild.store.EconomyStore.Reserved;
import com.game.guild.store.pb.GuildAssetOpKind;
import com.game.guild.store.pb.GuildAssetOpRow;
import com.game.guild.store.pb.GuildAssetOpStatus;
import com.game.proto.TransactionType;
import java.sql.SQLException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 徽记买断收的是帮主本人的真实灵石：同一枚徽记只许有一笔在途，解散时在途的提前到点。扣到账却没处置的退款见 {@link EmblemRefundOwedStoreTest}。 */
class EmblemPurchaseSqlTest {

    private static final long NOW = GuildH2.NOW;
    private static final long GUILD = 77;
    private static final long LEADER = 42;
    private static final long MEMBER = 43;
    private static final long DEADLINE_MS = NOW + 600_000;

    private final GuildH2 db = new GuildH2();
    private final JdbcEconomyStore economy = new JdbcEconomyStore(db.tx());
    private final GuildAssetStore assets = new JdbcGuildAssetStore(db.backgroundTx(), GuildAssetStore.Listener.NONE,
            new InMemoryTerminalCleanupWatermark(), false);

    @BeforeEach
    void guildOfTwo() {
        db.guild(GUILD, 1, LEADER);
        db.member(GUILD, MEMBER, GuildRoles.MEMBER, 0, NOW);
    }

    @AfterEach
    void close() throws SQLException {
        db.close();
    }

    /** 每次都换一个幂等键：防重复扣款靠的不是它。 */
    private TxOutcome<Reserved> buy(long opId, int emblemId) {
        return economy.reserveEmblemUnlock(new EmblemUnlockReserve(opId, LEADER, GUILD, emblemId, 180, DEADLINE_MS, NOW + 10_000, 1, NOW,
                EconomyFixtures.donatePayload(180), opId), Deadline.after(20_000));
    }

    private void pending(long opId, long playerId, long guildId, GuildAssetOpKind kind) {
        db.op(GuildAssetOpRow.newBuilder().setOpId(opId).setPlayerId(playerId).setStream(EconomyFixtures.DEBIT).setSeq(opId).setGuildId(guildId)
                .setKind(kind).setStatus(GuildAssetOpStatus.GUILD_ASSET_OP_STATUS_PENDING).setPayload(EconomyFixtures.donatePayload(180))
                .setRefId(2).setRefCount(1).setTxType(TransactionType.TX_GUILD_EMBLEM_UNLOCK_VALUE).setNextAttemptMs(NOW + 60_000)
                .setDeadlineMs(DEADLINE_MS).setStreamEpoch(NOW).setCreatedMs(NOW).setUpdatedMs(NOW).build());
    }

    @Test
    void 上一笔没有结论之前不收第二笔_没扣成可以再买_到账之后就是已拥有() {
        assertThat(buy(1, 2).isOk()).isTrue();
        assertThat(buy(2, 2).rejection()).isEqualTo(GuildReject.EMBLEM_UNLOCK_PENDING);
        assertThat(buy(3, 3).isOk()).as("另一枚不受影响").isTrue();

        assets.finalizeOp(new OpKey(1, LEADER), AssetOpStatus.REJECTED, EconomyFixtures.rejected(), NOW, DeliveryOrigin.LOOP, Deadline.after(20_000));
        assertThat(buy(4, 2).isOk()).isTrue();
        assets.finalizeOp(new OpKey(4, LEADER), AssetOpStatus.APPLIED, EconomyFixtures.applied(), NOW, DeliveryOrigin.LOOP, Deadline.after(20_000));
        assertThat(buy(5, 2).rejection()).isEqualTo(GuildReject.EMBLEM_ALREADY_UNLOCKED);
        assertThat(db.count("guild_asset_op")).as("被拒的两次一行都不留").isEqualTo(3);
    }

    @Test
    void 解散时在途的买断与成员的捐献一起提前到点_下单人已经退帮也找得到_别帮的不动() {
        pending(11, MEMBER, GUILD, GuildAssetOpKind.GUILD_ASSET_OP_KIND_DONATE);
        pending(12, 99, GUILD, GuildAssetOpKind.GUILD_ASSET_OP_KIND_EMBLEM_UNLOCK); // 前任帮主下的单，人已不在帮里
        pending(13, MEMBER, 78, GuildAssetOpKind.GUILD_ASSET_OP_KIND_DONATE);

        assertThat(new JdbcGuildStore(db.tx(), EconomyTxHooks.INSTANCE).disbandGuild(GUILD, LEADER, NOW + 1, Deadline.after(20_000)).isOk()).isTrue();

        for (long opId : new long[] {11, 12}) {
            assertThat(db.op(opId).getDeadlineMs()).as("op %d", opId).isEqualTo(NOW + 1);
            assertThat(db.op(opId).getNextAttemptMs()).as("op %d", opId).isEqualTo(NOW + 1);
        }
        assertThat(db.op(13).getDeadlineMs()).isEqualTo(DEADLINE_MS);
        assertThat(buy(14, 2).rejection()).isEqualTo(GuildReject.GUILD_GONE);
    }
}
