package com.game.guild.service;

import com.game.common.deadline.Deadline;
import com.game.guild.asset.AssetOpStatus;
import com.game.guild.asset.DeliveryOrigin;
import com.game.guild.asset.GuildAssetStore;
import com.game.guild.cache.GuildCache;
import com.game.guild.cache.GuildCacheInvalidator;
import com.game.guild.cache.InvalidationOp;
import com.game.guild.cache.pb.GuildMemberSnapshot;
import com.game.guild.cache.pb.GuildSnapshot;
import com.game.guild.metrics.GuildMetrics;
import com.game.guild.push.GuildPushes;
import com.game.guild.store.Invalidation;
import com.game.guild.store.pb.GuildAssetOpKind;
import com.game.proto.SyncDomain;
import com.game.proto.guild.GuildChangeKind;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 资产账本 Store 提交之后的副作用（{@link GuildAssetStore.Listener} 的服务进程实现；基线 GuildAssetStore 提交后的 invalidateAfterCommit /
 * orphan 计数 / 清理计数与 {@code OnFinalized = guildLogic.OnAssetFinalized}，guild.go:355-357、economy_logic.go）：
 * <ul>
 *   <li>终结改过资金 / 帮贡 → 失效 guild(G) 与 p 的映射（op = asset_finalize；先同步失效一次，失败的键交后台有界重试，永不抛）；</li>
 *   <li>orphan / 清理 → 指标；</li>
 *   <li>本次终结 → 先给本人递增落地摘要（同步投递也要：回包同样可能在断线时丢），再按<b>种类与结局</b>推一条给本人（{@link #changeOf}）。
 *       同步投递里终结的不推，结局就在他手上的回包里；人工终结不提示（基线 OnFinalized 为 nil）；</li>
 *   <li>帮徽买断到账是唯一要告诉全帮的一种（{@link #emblemUnlocked}）：改的是帮会的字段，每个人的 GuildInfo 都跟着变。</li>
 * </ul>
 * 回调发生在 Store 的调用线程上（循环 worker、落库执行器、清理线程），必须便宜、不抛（Store 仍会兜住异常只记日志）。
 * 必须在循环与 Dubbo 暴露之前装好（构造即绑定，无可变字段）。线程安全。
 */
public final class EconomyAssetEffects implements GuildAssetStore.Listener {

    private static final Logger log = LoggerFactory.getLogger(EconomyAssetEffects.class);

    /**
     * 提交后同步失效的预算（后台 worker / 落库线程上，没有请求预算可继承）。取得短：同步投递的回读排在它之后，基线这一步也只剩 settle 的余量；
     * 失败的键交后台有界重试（100 / 400 / 1600 ms），不影响终结。
     */
    static final long INVALIDATE_BUDGET_MS = 300L;
    /** 帮徽到账后读一次本帮成员的预算。 */
    static final long MEMBERS_READ_BUDGET_MS = 500L;

    private final GuildCacheInvalidator invalidator;
    private final GuildCache cache;
    private final GuildPushes pushes;
    private final GuildMetrics metrics;

    public EconomyAssetEffects(GuildCacheInvalidator invalidator, GuildCache cache, GuildPushes pushes, GuildMetrics metrics) {
        this.invalidator = Objects.requireNonNull(invalidator, "invalidator");
        this.cache = Objects.requireNonNull(cache, "cache");
        this.pushes = Objects.requireNonNull(pushes, "pushes");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
    }

    @Override
    public void invalidate(Invalidation invalidation) {
        if (invalidation.isEmpty()) {
            return;
        }
        InvalidationOp op;
        try {
            op = InvalidationOp.ofLabel(invalidation.op().label());
        } catch (IllegalArgumentException e) {
            log.error("[GuildAsset] invalidation op {} is not registered, counted as asset_finalize", invalidation.op().label(), e);
            op = InvalidationOp.ASSET_FINALIZE;
        }
        invalidator.afterCommit(op, invalidation.guildId(), invalidation.playerIds(), Deadline.after(INVALIDATE_BUDGET_MS));
    }

    @Override
    public void orphan(GuildAssetStore.Orphan orphan) {
        metrics.assetOrphan(orphan);
    }

    @Override
    public void cleanupDeleted(GuildAssetStore.CleanupTable table, long n) {
        metrics.assetCleanupDeleted(table, n);
    }

    @Override
    public void finalized(GuildAssetStore.FinalizedOp op) {
        if (op.origin() == DeliveryOrigin.MANUAL) {
            return;
        }
        pushes.bumpDigest(List.of(op.playerId()), changedDomains(op.kind()));
        if (op.kind() == GuildAssetOpKind.GUILD_ASSET_OP_KIND_EMBLEM_UNLOCK && op.status() == AssetOpStatus.APPLIED
                && !op.refundQueued()) {
            emblemUnlocked(op);
            return;
        }
        if (op.origin() == DeliveryOrigin.SYNC) {
            return;
        }
        GuildChangeKind change = changeOf(op);
        if (change != null) {
            pushes.notifyPlayer(change, op.guildId(), 0, op.playerId(), op.playerId());
        }
    }

    /**
     * 这一笔的结局该推哪一类给本人；null = 不推。捐献、兑换、活动奖励不细分结局：客户端重拉的那一页会列出它。帮战入账没有这样的页，
     * 只说「发放完成」玩家不知道这笔没到，所以没全部到账单有一类。
     */
    private static GuildChangeKind changeOf(GuildAssetStore.FinalizedOp op) {
        boolean applied = op.status() == AssetOpStatus.APPLIED;
        return switch (op.kind()) {
            case GUILD_ASSET_OP_KIND_DONATE -> GuildChangeKind.GUILD_CHANGE_KIND_FUNDS_CHANGED;
            case GUILD_ASSET_OP_KIND_SHOP, GUILD_ASSET_OP_KIND_ACTIVITY_REWARD -> GuildChangeKind.GUILD_CHANGE_KIND_DELIVERY_DONE;
            case GUILD_ASSET_OP_KIND_WAR_REWARD, GUILD_ASSET_OP_KIND_BOUNTY_PAYOUT ->
                    applied ? GuildChangeKind.GUILD_CHANGE_KIND_DELIVERY_DONE
                            : GuildChangeKind.GUILD_CHANGE_KIND_WAR_CREDIT_NOT_DELIVERED;
            case GUILD_ASSET_OP_KIND_BOUNTY_ESCROW -> applied ? GuildChangeKind.GUILD_CHANGE_KIND_WAR_BOUNTY_ACTIVATED
                    : GuildChangeKind.GUILD_CHANGE_KIND_WAR_BOUNTY_ESCROW_FAILED;
            // 退款没送到时背包没变，只剩人工补偿（Store 已记 ERROR）：推「到账」是假话
            case GUILD_ASSET_OP_KIND_EMBLEM_REFUND -> applied || op.status() == AssetOpStatus.APPLIED_PARTIAL
                    ? GuildChangeKind.GUILD_CHANGE_KIND_DELIVERY_DONE : null;
            // 扣到账却没解锁（refundQueued）说「退回中」，没扣成说「没扣」；部分扣款两句都不成立，转人工，不推
            case GUILD_ASSET_OP_KIND_EMBLEM_UNLOCK -> {
                if (applied) {
                    yield GuildChangeKind.GUILD_CHANGE_KIND_EMBLEM_UNLOCK_REFUNDING;
                }
                yield op.status() == AssetOpStatus.APPLIED_PARTIAL ? null
                        : GuildChangeKind.GUILD_CHANGE_KIND_EMBLEM_UNLOCK_NOT_CHARGED;
            }
            // 推一个猜出来的类型，客户端会去拉错的页面
            default -> {
                log.error("[GuildEconomy] finalized op of unknown kind={} op_id={} guild={}, no push", op.kind(),
                        Long.toUnsignedString(op.opId()), Long.toUnsignedString(op.guildId()));
                yield null;
            }
        };
    }

    /**
     * 本人哪些域的拉取结果会变（基线 assetFinalizedSyncDomains）。不按结局细分：多拉一次无害，漏拉才有害。GUILD_CREDIT 流上的入账类都带活动域：
     * 活动页的「最近被拒」读的是这条流上最近几条被拒行，任何一条终结都可能把较早的一条挤出去。
     */
    private static SyncDomain[] changedDomains(GuildAssetOpKind kind) {
        return switch (kind) {
            case GUILD_ASSET_OP_KIND_DONATE -> new SyncDomain[] {SyncDomain.SYNC_DOMAIN_GUILD_ECONOMY, SyncDomain.SYNC_DOMAIN_GUILD};
            case GUILD_ASSET_OP_KIND_ACTIVITY_REWARD, GUILD_ASSET_OP_KIND_WAR_REWARD, GUILD_ASSET_OP_KIND_BOUNTY_PAYOUT,
                    GUILD_ASSET_OP_KIND_EMBLEM_REFUND -> new SyncDomain[] {SyncDomain.SYNC_DOMAIN_GUILD_ACTIVITY};
            // 变的是追杀令自己的状态，它只在帮战总览里，总览不挂摘要
            case GUILD_ASSET_OP_KIND_BOUNTY_ESCROW -> new SyncDomain[0];
            case GUILD_ASSET_OP_KIND_EMBLEM_UNLOCK -> new SyncDomain[] {SyncDomain.SYNC_DOMAIN_GUILD};
            // 兑换三个域都变；未知种类当成都变了
            default -> new SyncDomain[] {SyncDomain.SYNC_DOMAIN_GUILD_ECONOMY, SyncDomain.SYNC_DOMAIN_GUILD_ACTIVITY,
                    SyncDomain.SYNC_DOMAIN_GUILD};
        };
    }

    /**
     * 买断到账、徽记已置上：把「帮徽变了」告诉全帮。挂在终结之后而不是写在 RPC 里：后台补到账的那一笔不经过那个 RPC。
     * 收件人取终结之后的成员（后台补到账时期间可能有人进出）；读失败只记日志，成员下次打开帮会界面时的拉取兜底。
     */
    private void emblemUnlocked(GuildAssetStore.FinalizedOp op) {
        Optional<GuildSnapshot> guild;
        try {
            guild = cache.guild(op.guildId(), Deadline.after(MEMBERS_READ_BUDGET_MS));
        } catch (RuntimeException e) {
            log.error("[GuildEmblem] reload guild for emblem change fan-out failed op_id={} guild_id={}: {}",
                    Long.toUnsignedString(op.opId()), Long.toUnsignedString(op.guildId()), e.toString());
            return;
        }
        if (guild.isEmpty()) {
            return; // 徽记置上之后、重读之前帮会解散了：没有人可以告知
        }
        List<Long> members = guild.get().getMembersList().stream().map(GuildMemberSnapshot::getPlayerId).toList();
        pushes.bumpDigest(members, SyncDomain.SYNC_DOMAIN_GUILD);
        if (op.origin() == DeliveryOrigin.SYNC) {
            pushes.emblemChanged(op.guildId(), op.playerId(), 0, members.stream().filter(p -> p != op.playerId()).toList());
        } else {
            // 后台终结的没有操作者，下单人也在等结局：全帮都推，target 填下单人
            pushes.emblemChanged(op.guildId(), 0, op.playerId(), members);
        }
    }
}
