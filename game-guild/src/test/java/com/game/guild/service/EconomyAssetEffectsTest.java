package com.game.guild.service;

import static com.game.guild.service.GuildServiceFixture.ZONE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.game.common.GameNamespace;
import com.game.discovery.RedisKeys;
import com.game.guild.asset.AssetOpStatus;
import com.game.guild.asset.DeliveryOrigin;
import com.game.guild.asset.GuildAssetStore.CleanupTable;
import com.game.guild.asset.GuildAssetStore.FinalizedOp;
import com.game.guild.asset.GuildAssetStore.Orphan;
import com.game.guild.service.GuildServiceFixture.Digest;
import com.game.guild.store.GuildData;
import com.game.guild.store.GuildTxOp;
import com.game.guild.store.Invalidation;
import com.game.guild.store.pb.GuildAssetOpKind;
import com.game.proto.SyncDomain;
import com.game.proto.guild.GuildChangeKind;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 资产 Store 提交之后的副作用（照基线 economy_logic_test.go、guild_emblem_logic_test.go 的 OnAssetFinalized 用例；guild-economy-spec §5、E9）：
 * 同步终结不推本人、后台终结按种类与结局推、人工终结不提示、帮徽到账告诉全帮；本人的落地摘要同步与后台都递增；终结失效 guild 与映射；
 * orphan / 清理计数。
 */
class EconomyAssetEffectsTest {

    private static final RedisKeys REDIS_KEYS = new RedisKeys(GameNamespace.of("game"));
    private static final long GUILD = 500;
    private static final long PLAYER = 1001;
    private static final long OTHER = 1002;

    private final GuildServiceFixture f = new GuildServiceFixture();
    private final EconomyAssetEffects effects = new EconomyAssetEffects(f.invalidator, f.cache, f.guildPushes, f.metrics);

    @BeforeEach
    void guildExists() {
        f.store.put(new GuildData(GUILD, "留灯帮", PLAYER, 3, "", 1000, 30, ZONE, 0, 0,
                List.of(new GuildData.Member(PLAYER, 3, 1000, 1000, 0, 0), new GuildData.Member(OTHER, 0, 1000, 1000, 0, 0)),
                0, 0));
    }

    @AfterEach
    void close() {
        f.close();
    }

    private void finalized(GuildAssetOpKind kind, AssetOpStatus status, DeliveryOrigin origin) {
        effects.finalized(new FinalizedOp(9, PLAYER, GUILD, kind, status, origin, false));
    }

    private void loop(GuildAssetOpKind kind, AssetOpStatus status) {
        finalized(kind, status, DeliveryOrigin.LOOP);
    }

    @Test
    void 同步投递不推本人_人工终结不提示() {
        finalized(GuildAssetOpKind.GUILD_ASSET_OP_KIND_DONATE, AssetOpStatus.APPLIED, DeliveryOrigin.SYNC);
        finalized(GuildAssetOpKind.GUILD_ASSET_OP_KIND_BOUNTY_ESCROW, AssetOpStatus.REJECTED, DeliveryOrigin.SYNC);
        finalized(GuildAssetOpKind.GUILD_ASSET_OP_KIND_EMBLEM_UNLOCK, AssetOpStatus.REJECTED, DeliveryOrigin.SYNC);
        assertThat(f.pushes).isEmpty();
        assertThat(f.digests).as("同步投递的回包同样可能在断线时丢，摘要照样递增").containsExactly(
                new Digest(List.of(PLAYER), List.of(SyncDomain.SYNC_DOMAIN_GUILD_ECONOMY, SyncDomain.SYNC_DOMAIN_GUILD)),
                new Digest(List.of(PLAYER), List.of(SyncDomain.SYNC_DOMAIN_GUILD)));

        f.digests.clear();
        finalized(GuildAssetOpKind.GUILD_ASSET_OP_KIND_SHOP, AssetOpStatus.APPLIED, DeliveryOrigin.MANUAL);
        assertThat(f.pushes).isEmpty();
        assertThat(f.digests).isEmpty();
    }

    @Test
    void 后台终结只推本人_按种类与结局选类型() {
        loop(GuildAssetOpKind.GUILD_ASSET_OP_KIND_DONATE, AssetOpStatus.REJECTED);
        loop(GuildAssetOpKind.GUILD_ASSET_OP_KIND_SHOP, AssetOpStatus.REJECTED);
        loop(GuildAssetOpKind.GUILD_ASSET_OP_KIND_ACTIVITY_REWARD, AssetOpStatus.APPLIED);
        loop(GuildAssetOpKind.GUILD_ASSET_OP_KIND_WAR_REWARD, AssetOpStatus.APPLIED);
        loop(GuildAssetOpKind.GUILD_ASSET_OP_KIND_WAR_REWARD, AssetOpStatus.APPLIED_PARTIAL);
        loop(GuildAssetOpKind.GUILD_ASSET_OP_KIND_BOUNTY_PAYOUT, AssetOpStatus.REJECTED);
        loop(GuildAssetOpKind.GUILD_ASSET_OP_KIND_BOUNTY_ESCROW, AssetOpStatus.APPLIED);
        loop(GuildAssetOpKind.GUILD_ASSET_OP_KIND_BOUNTY_ESCROW, AssetOpStatus.APPLIED_PARTIAL);
        loop(GuildAssetOpKind.GUILD_ASSET_OP_KIND_BOUNTY_ESCROW, AssetOpStatus.ABANDONED);
        loop(GuildAssetOpKind.GUILD_ASSET_OP_KIND_EMBLEM_REFUND, AssetOpStatus.APPLIED);
        loop(GuildAssetOpKind.GUILD_ASSET_OP_KIND_EMBLEM_UNLOCK, AssetOpStatus.ABORTED);
        assertThat(f.pushes).extracting(p -> p.change().getKind()).containsExactly(
                GuildChangeKind.GUILD_CHANGE_KIND_FUNDS_CHANGED,
                GuildChangeKind.GUILD_CHANGE_KIND_DELIVERY_DONE,
                GuildChangeKind.GUILD_CHANGE_KIND_DELIVERY_DONE,
                GuildChangeKind.GUILD_CHANGE_KIND_DELIVERY_DONE,
                GuildChangeKind.GUILD_CHANGE_KIND_WAR_CREDIT_NOT_DELIVERED,
                GuildChangeKind.GUILD_CHANGE_KIND_WAR_CREDIT_NOT_DELIVERED,
                GuildChangeKind.GUILD_CHANGE_KIND_WAR_BOUNTY_ACTIVATED,
                GuildChangeKind.GUILD_CHANGE_KIND_WAR_BOUNTY_ESCROW_FAILED,
                GuildChangeKind.GUILD_CHANGE_KIND_WAR_BOUNTY_ESCROW_FAILED,
                GuildChangeKind.GUILD_CHANGE_KIND_DELIVERY_DONE,
                GuildChangeKind.GUILD_CHANGE_KIND_EMBLEM_UNLOCK_NOT_CHARGED);
        assertThat(f.pushes).allSatisfy(push -> {
            assertThat(push.recipients()).containsExactly(PLAYER);
            assertThat(push.change().getActorPlayerId()).isZero();
            assertThat(push.change().getTargetPlayerId()).isEqualTo(PLAYER);
            assertThat(push.change().getGuildId()).isEqualTo(GUILD);
        });
    }

    @Test
    void 没有一句真话可说的结局不推() {
        loop(GuildAssetOpKind.GUILD_ASSET_OP_KIND_UNSPECIFIED, AssetOpStatus.APPLIED);
        loop(GuildAssetOpKind.GUILD_ASSET_OP_KIND_EMBLEM_REFUND, AssetOpStatus.REJECTED);
        loop(GuildAssetOpKind.GUILD_ASSET_OP_KIND_EMBLEM_UNLOCK, AssetOpStatus.APPLIED_PARTIAL);
        assertThat(f.pushes).isEmpty();
    }

    @Test
    void 扣到账却没解锁_只告诉下单人正在退回() {
        FinalizedOp charged = new FinalizedOp(9, PLAYER, GUILD, GuildAssetOpKind.GUILD_ASSET_OP_KIND_EMBLEM_UNLOCK,
                AssetOpStatus.APPLIED, DeliveryOrigin.LOOP, true);
        effects.finalized(charged);
        assertThat(f.onlyPush().change().getKind()).isEqualTo(GuildChangeKind.GUILD_CHANGE_KIND_EMBLEM_UNLOCK_REFUNDING);
        assertThat(f.onlyPush().recipients()).containsExactly(PLAYER);

        f.pushes.clear();
        effects.finalized(new FinalizedOp(9, PLAYER, GUILD, GuildAssetOpKind.GUILD_ASSET_OP_KIND_EMBLEM_UNLOCK,
                AssetOpStatus.APPLIED, DeliveryOrigin.SYNC, true));
        assertThat(f.pushes).as("当场终结的，没解锁的原因在回包里").isEmpty();
    }

    @Test
    void 帮徽到账告诉全帮_当场到账不推下单人_后台到账连他一起推() {
        finalized(GuildAssetOpKind.GUILD_ASSET_OP_KIND_EMBLEM_UNLOCK, AssetOpStatus.APPLIED, DeliveryOrigin.SYNC);
        finalized(GuildAssetOpKind.GUILD_ASSET_OP_KIND_EMBLEM_UNLOCK, AssetOpStatus.APPLIED, DeliveryOrigin.LOOP);
        assertThat(f.pushes).extracting(p -> p.change().getKind(), p -> p.change().getActorPlayerId(),
                p -> p.change().getTargetPlayerId(), GuildServiceFixture.Push::recipients).containsExactly(
                tuple(GuildChangeKind.GUILD_CHANGE_KIND_EMBLEM_CHANGED, PLAYER, 0L, List.of(OTHER)),
                tuple(GuildChangeKind.GUILD_CHANGE_KIND_EMBLEM_CHANGED, 0L, PLAYER, List.of(PLAYER, OTHER)));
        assertThat(f.digests).filteredOn(d -> d.players().contains(OTHER)).as("两条路径都给全帮递增").hasSize(2)
                .allSatisfy(d -> assertThat(d.domains()).containsExactly(SyncDomain.SYNC_DOMAIN_GUILD));
    }

    @Test
    void 帮徽到账后帮会已解散_没有人可以告知() {
        effects.finalized(new FinalizedOp(9, PLAYER, 777, GuildAssetOpKind.GUILD_ASSET_OP_KIND_EMBLEM_UNLOCK,
                AssetOpStatus.APPLIED, DeliveryOrigin.LOOP, false));
        assertThat(f.pushes).isEmpty();
    }

    @Test
    void 终结改过资金帮贡_失效guild与映射() {
        effects.invalidate(Invalidation.of(GuildTxOp.ASSET_FINALIZE, 500, 1001));
        assertThat(f.journal).anyMatch(j -> j.contains(REDIS_KEYS.guildSnapshot(500)));
        assertThat(f.journal).anyMatch(j -> j.contains(REDIS_KEYS.guildOfPlayer(1001)));
    }

    @Test
    void orphan与清理计数() {
        effects.orphan(Orphan.DONATE_MEMBER_GONE);
        effects.cleanupDeleted(CleanupTable.ASSET_OP, 3);
        effects.cleanupDeleted(CleanupTable.DAILY_COUNTER, 0);
        assertThat(f.meters.get("game.guild.asset.orphans").tag("kind", "donate").tag("what", "member_gone").counter().count())
                .isEqualTo(1);
        assertThat(f.meters.get("game.guild.asset.cleanup.deleted").tag("table", "guild_asset_op").counter().count()).isEqualTo(3);
        assertThat(f.meters.get("game.guild.asset.cleanup.deleted").tag("table", "guild_daily_counter").counter().count())
                .isZero();
    }
}
