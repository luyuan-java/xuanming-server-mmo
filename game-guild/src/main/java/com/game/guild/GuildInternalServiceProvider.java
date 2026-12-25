package com.game.guild;

import com.game.api.CallerDeadline;
import com.game.api.DubboGroups;
import com.game.api.GuildInternalService;
import com.game.api.proto.ListAppliedAssetOpsSinceRequest;
import com.game.api.proto.ListAppliedAssetOpsSinceResponse;
import com.game.common.deadline.Deadline;
import com.game.guild.cache.GuildCacheInvalidator;
import com.game.guild.cache.InvalidationOp;
import com.game.guild.dispatch.GuildWorkerPool;
import com.game.guild.push.GuildPushes;
import com.game.guild.rank.GuildRanks;
import com.game.guild.service.GuildInternalQueries;
import com.game.guild.store.GuildStore;
import com.game.guild.store.GuildStore.DeletionOutcome;
import com.game.proto.SyncDomain;
import com.game.proto.guild.GuildChangeKind;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;

/**
 * {@link GuildInternalService} 的 Dubbo 提供方（group {@code guild}，与 {@code ClientMessageService} 同一端口；guild-economy-spec §3.6、§7.11、Q7）。
 * 承接回档资产查询与账号注销删角收尾清理（提交后再清缓存、解散摘榜并推送帮众）。
 */
@DubboService(group = DubboGroups.GUILD)
public class GuildInternalServiceProvider implements GuildInternalService {

    /** 注销收尾一批的预算：调用方 3 秒超时，要先于它给出结论。 */
    private static final long PURGE_BUDGET_MS = 2_500;

    private final GuildInternalQueries queries;
    private final GuildStore store;
    private final GuildCacheInvalidator invalidator;
    private final GuildRanks ranks;
    private final GuildPushes pushes;
    private final Executor executor;
    private final long budgetMs;

    @Autowired
    public GuildInternalServiceProvider(GuildInternalQueries queries, GuildStore store,
                                        GuildCacheInvalidator invalidator, GuildRanks ranks, GuildPushes pushes,
                                        @Qualifier("guildWorkerPool") GuildWorkerPool workers, GuildProperties props) {
        this(queries, store, invalidator, ranks, pushes, workers, props.requestBudget().toMillis());
    }

    public GuildInternalServiceProvider(GuildInternalQueries queries, GuildStore store,
                                        GuildCacheInvalidator invalidator, GuildRanks ranks, GuildPushes pushes,
                                        Executor executor, long budgetMs) {
        this.queries = queries;
        this.store = store;
        this.invalidator = invalidator;
        this.ranks = ranks;
        this.pushes = pushes;
        this.executor = executor;
        this.budgetMs = Math.min(budgetMs, PURGE_BUDGET_MS);
    }

    @Override
    public CompletableFuture<ListAppliedAssetOpsSinceResponse> listAppliedAssetOpsSince(ListAppliedAssetOpsSinceRequest request) {
        return queries.listAppliedAssetOpsSince(request);
    }

    /** 清不下去（角色还在、SQL 出错、超时、池满）一律以异常完成：回 false 会被调用方当成「有进展」一直重调。 */
    @Override
    public CompletableFuture<Boolean> purgeRemovedRole(long playerId) {
        Deadline deadline = Deadline.within(budgetMs, CallerDeadline.fromRpcContext());
        try {
            return CompletableFuture.supplyAsync(() -> {
                DeletionOutcome batch = store.purgeDeletedPlayer(playerId, System.currentTimeMillis(), deadline);
                if (batch.guildId() != 0L) {
                    finishLeaving(playerId, batch, deadline);
                }
                return !batch.more();
            }, executor);
        } catch (RejectedExecutionException full) {
            return CompletableFuture.failedFuture(full);
        }
    }

    /** 离帮那一批提交之后的动作，都不抛；丢了缓存等 TTL、榜等重建、留下的人等下一次变更。被删的人不会再登录，不在收件人里。 */
    private void finishLeaving(long playerId, DeletionOutcome left, Deadline deadline) {
        invalidator.afterCommit(InvalidationOp.ROLE_PURGE, left.guildId(), deadline, playerId);
        if (left.kind() == DeletionOutcome.Kind.DISBANDED) {
            ranks.disbandTombstone(left.guildId(), left.zoneId(), System.currentTimeMillis(), deadline);
            return;
        }
        pushes.bumpDigest(left.remainingMembers(), SyncDomain.SYNC_DOMAIN_GUILD);
        if (left.kind() == DeletionOutcome.Kind.LEADER_TRANSFERRED) {
            pushes.notify(GuildChangeKind.GUILD_CHANGE_KIND_LEADER_TRANSFERRED,
                    left.guildId(), playerId, left.newLeaderId(), left.remainingMembers());
        } else {
            pushes.notify(GuildChangeKind.GUILD_CHANGE_KIND_MEMBER_LEFT,
                    left.guildId(), playerId, playerId, left.remainingMembers());
        }
    }
}
