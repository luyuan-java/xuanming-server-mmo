package com.game.match.team;

import com.game.api.DubboGroups;
import com.game.api.MatchTeamService;
import com.game.api.match.MatchBudgets;
import com.game.api.match.MatchRpcAttachments;
import com.game.api.proto.TeamGatherReply;
import com.game.api.proto.TeamGatherRequest;
import com.game.api.proto.TeamMatchCheckReply;
import com.game.api.proto.TeamMatchCheckRequest;
import com.game.api.proto.TeamMatchCheckResult;
import com.game.api.proto.TeamTicketsReply;
import com.game.api.proto.TeamTicketsRequest;
import com.game.api.proto.TeamTicketsStatus;
import com.game.api.proto.TeamMatchIntentQuery;
import com.game.common.deadline.Deadline;
import com.game.common.team.TeamPolicyContract;
import com.game.match.MatchProperties;
import com.game.match.dispatch.MatchWorkers;
import com.game.match.global.DirectIntentKinds;
import com.game.match.global.GlobalMatchService;
import com.game.match.global.GlobalMatchStore;
import com.game.match.id.MatchIds;
import com.game.match.metrics.MatchMetrics;
import com.game.match.metrics.MatchMetrics.TeamCallResult;
import com.game.match.metrics.MatchMetrics.TeamMethod;
import com.game.match.precheck.MemberPrecheck;
import com.game.match.precheck.OfflineHostedRules;
import com.game.match.ranked.PlayModeCatalog;
import com.game.match.ranked.RankedTables;
import com.game.match.support.MatchModes;
import com.game.proto.team.StartTeamMatchRequest;
import com.game.proto.team.TeamMatchIntent;
import com.google.protobuf.InvalidProtocolBufferException;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Function;
import java.util.function.Supplier;
import org.apache.dubbo.config.annotation.DubboService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link MatchTeamService} 的 Dubbo 提供方：整队开战的 match 一侧（match-spec §7.5）。game-team 持有开战锁与编排，这里做四件事：
 * <ul>
 *   <li>{@link #checkTeamMatch}：开放白名单与人数（未开放 / 超员 / 档位不开放）→ 逐成员预检（{@link MemberPrecheck}，首个失败即返回）→ 发号租约。
 *       判定先后不变：人数先于成员、成员按名单顺序；租约放在最后，只拦「本来会放行」的请求（不让必败的开战先加锁，§9.8），不改变其它拒绝的可见结果。</li>
 *   <li>{@link #createTeamTickets}：按落库的开战原件一次事务占住全员并成局（人数不满的整队入队）。同一原件重放结果相同。</li>
 *   <li>{@link #runTeamGather}：把这一局推进到开打或作废；future 在推进结束时完成，不占工作线程。只为早点有结果——没人调它，恢复扫描照样推进。</li>
 *   <li>{@link #queryTeamMatchIntent}：查一次开战请求落库的意图。</li>
 * </ul>
 *
 * <p><b>{@code EXPIRED} 的口径</b>：「这次没有确认建成」。请求到达时预算已过期、过载（工作池满 / 排队超预算）、参数不合法时什么都没写；
 * 依赖出错时可能已经写了。两种都不是哪名成员的问题，调用方不回滚、凭原请求号接着问（回 4030）。
 *
 * <p><b>读战斗锁出错</b>在这里映射成 {@code MEMBER_IN_BATTLE}（同基线 {@code tsvc.go:429-435}「按战斗中处理」）；活动入口映射成 INTERNAL，别抄混。
 *
 * <p><b>线程</b>：前两个方法在 Dubbo 线程上取截止（{@code game-budget-ms} 附件必须在这条线程上同步读）并投到 {@code match-worker}；
 * 工作池拒收或轮到执行时预算已用完，按各方法的过载口径回，不让调用悬着。{@code runTeamGather} 在 Dubbo 线程上直接交给匹配服务（不阻塞）。
 * 业务结论全部在应答消息里。线程安全，无可变状态。
 */
@DubboService(group = DubboGroups.MATCH)
public class MatchTeamServiceImpl implements MatchTeamService {

    private static final Logger log = LoggerFactory.getLogger(MatchTeamServiceImpl.class);

    private final MatchWorkers workers;
    private final MatchProperties props;
    private final PlayModeCatalog playModes;
    private final MemberPrecheck precheck;
    private final GlobalMatchService global;
    private final MatchIds ids;
    private final MatchMetrics metrics;
    private final long budgetMs;
    private RankedTables rankedTables;
    @org.springframework.beans.factory.annotation.Autowired
    public void configureRankedTables(org.springframework.beans.factory.ObjectProvider<RankedTables> provider) { this.rankedTables = provider.getIfAvailable(); }

    public MatchTeamServiceImpl(MatchWorkers workers, MatchProperties props, PlayModeCatalog playModes, MemberPrecheck precheck,
                                GlobalMatchService global, MatchIds ids, MatchMetrics metrics) {
        this.workers = Objects.requireNonNull(workers, "workers");
        this.props = Objects.requireNonNull(props, "props");
        this.playModes = Objects.requireNonNull(playModes, "playModes");
        this.precheck = Objects.requireNonNull(precheck, "precheck");
        this.global = Objects.requireNonNull(global, "global");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.budgetMs = props.requestBudget().toMillis();
    }

    // ================================================================ Dubbo 入口

    @Override
    public CompletableFuture<TeamMatchCheckReply> checkTeamMatch(TeamMatchCheckRequest request) {
        Deadline d = MatchRpcAttachments.deadlineFromCall(budgetMs);
        return onWorker(d, () -> check(request, d),
                why -> {
                    log.warn("[match] checkTeamMatch {}，回 INTERNAL", why);
                    metrics.teamCall(TeamMethod.CHECK_TEAM_MATCH, TeamCallResult.OVERLOADED);
                    return checked(TeamMatchCheckResult.TEAM_MATCH_CHECK_INTERNAL, 0);
                },
                error -> {
                    log.error("[match] checkTeamMatch 处理失败，回 INTERNAL", error);
                    metrics.teamCall(TeamMethod.CHECK_TEAM_MATCH, TeamCallResult.INTERNAL);
                    return checked(TeamMatchCheckResult.TEAM_MATCH_CHECK_INTERNAL, 0);
                });
    }

    @Override
    public CompletableFuture<TeamTicketsReply> createTeamTickets(TeamTicketsRequest request) {
        Deadline d = MatchRpcAttachments.deadlineFromCall(budgetMs);
        if (d.expired()) {
            // 调用方发出时就没有预算了：不进工作池、不写任何东西
            log.warn("[match] createTeamTickets arrived with no budget left, nothing written team={}", Long.toUnsignedString(request.getTeamId()));
            metrics.teamCall(TeamMethod.CREATE_TEAM_TICKETS, TeamCallResult.EXPIRED);
            return CompletableFuture.completedFuture(notConfirmed());
        }
        return onWorker(d, () -> create(request, d),
                why -> {
                    log.warn("[match] createTeamTickets {}, nothing written team={}", why, Long.toUnsignedString(request.getTeamId()));
                    metrics.teamCall(TeamMethod.CREATE_TEAM_TICKETS, TeamCallResult.OVERLOADED);
                    return notConfirmed();
                },
                error -> {
                    // 可能已经写了：调用方凭原请求号接着问，不回滚
                    log.error("[match] createTeamTickets not confirmed team={}", Long.toUnsignedString(request.getTeamId()), error);
                    metrics.teamCall(TeamMethod.CREATE_TEAM_TICKETS, TeamCallResult.ERROR);
                    return notConfirmed();
                });
    }

    @Override
    public CompletableFuture<TeamMatchIntent> queryTeamMatchIntent(TeamMatchIntentQuery request) {
        Deadline d = MatchRpcAttachments.deadlineFromCall(budgetMs);
        return onWorker(d, () -> intent(request),
                why -> {
                    throw new Deadline.DependencyException("queryTeamMatchIntent " + why);
                },
                error -> {
                    throw new Deadline.DependencyException("queryTeamMatchIntent failed", error);
                });
    }

    @Override
    public CompletableFuture<TeamGatherReply> runTeamGather(TeamGatherRequest request) {
        String team = Long.toUnsignedString(request.getTeamId());
        // 回调在推进成局的线程上：只计数、组应答，不阻塞
        return global.runTeam(request.getBattleConfigId(), request.getRosterList(), request.getTicketIdsMap()).thenApply(result -> {
            metrics.teamCall(TeamMethod.RUN_TEAM_GATHER, result.ok() ? TeamCallResult.GATHER_OK : TeamCallResult.GATHER_FAILED);
            log.info("[match] runTeamGather finished team={} ok={} outcome={} battle={}", team, result.ok(), result.outcome().label(),
                    Long.toUnsignedString(result.battleId()));
            return TeamGatherReply.newBuilder().setOk(result.ok()).setOutcome(result.outcome().label())
                    .setBattleId(result.ok() ? result.battleId() : 0).build();
        });
    }

    // ================================================================ 业务（在工作线程上；包内可见供测试直接调）

    /** 开放白名单与人数 → 逐成员预检 → 发号租约。 */
    TeamMatchCheckReply check(TeamMatchCheckRequest request, Deadline d) {
        int mode = request.getMatchMode() == 0 ? MatchModes.PVE_TEAM : request.getMatchMode();
        int configId = request.getBattleConfigId();
        List<Long> roster = request.getRosterList();
        int limit = mode == MatchModes.PVE_TEAM || TeamPolicyContract.isSidedMode(mode) ? playModes.maxTeamSize(mode, configId) : 0;
        if (limit == 0) {
            return counted(TeamCallResult.DUNGEON_NOT_OPEN, checked(TeamMatchCheckResult.TEAM_MATCH_CHECK_DUNGEON_NOT_OPEN, 0));
        }
        int size = request.getTargetTeamSize() == 0 ? roster.size() : request.getTargetTeamSize();
        if (Integer.compareUnsigned(size, roster.size()) < 0 || Integer.compareUnsigned(size, limit) > 0) {
            return counted(TeamCallResult.SIZE_EXCEEDED, checked(TeamMatchCheckResult.TEAM_MATCH_CHECK_SIZE_EXCEEDED, 0));
        }
        String invalid = invalidRoster(roster);
        if (invalid != null) {
            log.error("[match] checkTeamMatch 名单不合法：{} roster={}", invalid, roster);
            return counted(TeamCallResult.INTERNAL, checked(TeamMatchCheckResult.TEAM_MATCH_CHECK_INTERNAL, 0));
        }
        if (!playModes.isAllowedTeamSize(mode, configId, size)) {
            return counted(TeamCallResult.DUNGEON_NOT_OPEN, checked(TeamMatchCheckResult.TEAM_MATCH_CHECK_DUNGEON_NOT_OPEN, 0));
        }

        int bossTrialKind = rankedTables == null ? 0 : rankedTables.bossTrialKind(configId);
        boolean allowHosted = OfflineHostedRules.allowed(mode, bossTrialKind, props.offlineHostedPvp());
        MemberPrecheck.Result result = precheck.check(roster, d, roster.getFirst(), allowHosted);
        if (!result.passed()) {
            return switch (result.reason()) {
                case OFFLINE -> counted(TeamCallResult.MEMBER_OFFLINE,
                        checked(TeamMatchCheckResult.TEAM_MATCH_CHECK_MEMBER_OFFLINE, result.offender()));
                // 读锁出错按「已在战斗」（基线整队入口的口径）
                case IN_BATTLE, LOCK_READ_FAILED -> counted(TeamCallResult.MEMBER_IN_BATTLE,
                        checked(TeamMatchCheckResult.TEAM_MATCH_CHECK_MEMBER_IN_BATTLE, result.offender()));
                case NO_LOCATION, TICKET_IN_FLIGHT -> counted(TeamCallResult.MEMBER_NOT_READY,
                        checked(TeamMatchCheckResult.TEAM_MATCH_CHECK_MEMBER_NOT_READY, result.offender()));
                case PRESENCE_READ_FAILED, LOCATION_READ_FAILED, TICKET_READ_FAILED, DEADLINE_EXPIRED, OK ->
                        counted(TeamCallResult.INTERNAL, checked(TeamMatchCheckResult.TEAM_MATCH_CHECK_INTERNAL, 0));
            };
        }

        if (!ids.leaseValid()) {
            log.error("[match] checkTeamMatch：发号租约无效（已丢失={}），不放行整队开战", ids.leaseLost());
            return counted(TeamCallResult.INTERNAL, checked(TeamMatchCheckResult.TEAM_MATCH_CHECK_INTERNAL, 0));
        }

        TeamMatchCheckReply.Builder reply = TeamMatchCheckReply.newBuilder()
                .setResult(TeamMatchCheckResult.TEAM_MATCH_CHECK_OK)
                .setLockTtlSeconds(MatchBudgets.teamMatchLockSeconds(roster.size()));
        result.zones().forEach(reply::putZones);
        return counted(TeamCallResult.OK, reply.build());
    }

    /** 按落库的开战原件占住全员并成局，或整队入队；每个事务都受调用方这一跳的截止约束（team 过了它就回客户端）。 */
    TeamTicketsReply create(TeamTicketsRequest request, Deadline d) {
        StartTeamMatchRequest original;
        try {
            original = StartTeamMatchRequest.parseFrom(request.getClientRequest());
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("the original start request does not parse", e);
        }
        if (request.getInitiatorPlayerId() == 0 || request.getRequestId().isEmpty() || !original.getRequestId().equals(request.getRequestId())
                || original.getExpectedTeamId() != request.getTeamId() || original.getBattleConfigId() != request.getBattleConfigId()) {
            throw new IllegalArgumentException("the tickets request does not match its original start request");
        }
        var formation = global.reserveTeam(request, d);
        if (formation.getState() == 5) {
            log.info("[match] createTeamTickets: the original launch is already void team={}", Long.toUnsignedString(request.getTeamId()));
            metrics.teamCall(TeamMethod.CREATE_TEAM_TICKETS, TeamCallResult.EXPIRED);
            return notConfirmed();
        }
        metrics.teamCall(TeamMethod.CREATE_TEAM_TICKETS, TeamCallResult.CREATED);
        return TeamTicketsReply.newBuilder().setStatus(formation.getBattleId() == 0 && formation.getState() == 2
                ? TeamTicketsStatus.TEAM_TICKETS_QUEUED : TeamTicketsStatus.TEAM_TICKETS_CREATED).build();
    }

    /** 排队单位 → 直接开局的意图 → 成局行，先找到哪个按哪个答。 */
    private TeamMatchIntent intent(TeamMatchIntentQuery request) {
        GlobalMatchStore store = global.store();
        var key = GlobalMatchStore.directUuidKey(DirectIntentKinds.PLAYER_LAUNCH, request.getPlayerId(), request.getRequestId()).toBuilder()
                .setOwnerAccount(request.getOwnerAccount()).setOwnerRevision(request.getOwnerRevision()).build();
        TeamMatchIntent unit = store.teamIntent(key, request.getClientRequest());
        if (unit != null) {
            return unit;
        }
        TeamMatchIntent.Builder reply = TeamMatchIntent.newBuilder().setRequestId(request.getRequestId());
        var original = store.direct(key);
        if (original == null) {
            return reply.build();
        }
        if (!request.getClientRequest().isEmpty() && !original.getPayload().equals(request.getClientRequest())) {
            throw new IllegalArgumentException("the same request id was used with different parameters");
        }
        if (original.getBattleId() == 0) {
            return reply.setState(original.getCancelled() ? 5 : original.getAdmissionPrepared() ? 1 : 0).build();
        }
        var formation = store.formation(original.getBattleId());
        return reply.setBattleId(formation.getBattleId()).setState(formation.getState()).build();
    }

    // ================================================================ 内部

    /**
     * 把一段阻塞的工作投到工作池；future 一定会完成（两个兜底自己抛出时异常完成）。
     *
     * @param overloaded 工作池拒收、或轮到执行时预算已用完（入参是原因，进日志）
     * @param failed     工作里抛了未分类的异常（bug）
     */
    private <R> CompletableFuture<R> onWorker(Deadline d, Supplier<R> work, Function<String, R> overloaded, Function<RuntimeException, R> failed) {
        CompletableFuture<R> reply = new CompletableFuture<>();
        try {
            workers.execute(() -> {
                try {
                    reply.complete(d.expired() ? overloaded.apply("waited past its budget in the worker queue") : work.get());
                } catch (RuntimeException e) {
                    complete(reply, () -> failed.apply(e));
                } catch (Error e) {
                    reply.completeExceptionally(e);
                    throw e;
                }
            });
        } catch (RejectedExecutionException e) {
            complete(reply, () -> overloaded.apply("rejected, the worker queue is full"));
        }
        return reply;
    }

    private static <R> void complete(CompletableFuture<R> reply, Supplier<R> fallback) {
        try {
            reply.complete(fallback.get());
        } catch (RuntimeException e) {
            reply.completeExceptionally(e);
        }
    }

    private TeamMatchCheckReply counted(TeamCallResult result, TeamMatchCheckReply reply) {
        metrics.teamCall(TeamMethod.CHECK_TEAM_MATCH, result);
        return reply;
    }

    private static TeamMatchCheckReply checked(TeamMatchCheckResult result, long offender) {
        return TeamMatchCheckReply.newBuilder().setResult(result).setOffender(offender).build();
    }

    /** 没有确认建成（见类注释「EXPIRED 的口径」）。 */
    private static TeamTicketsReply notConfirmed() {
        return TeamTicketsReply.newBuilder().setStatus(TeamTicketsStatus.TEAM_TICKETS_EXPIRED).build();
    }

    /** 名单必须 1..5 人、不含 0、不重复；合法返回 null，否则是写进日志的原因。 */
    private static String invalidRoster(List<Long> roster) {
        if (roster.isEmpty() || roster.size() > MatchBudgets.MAX_TEAM_SIZE) {
            return "人数越界";
        }
        Set<Long> seen = new HashSet<>();
        for (long playerId : roster) {
            if (playerId == 0) {
                return "名单含 0";
            }
            if (!seen.add(playerId)) {
                return "名单重复";
            }
        }
        return null;
    }
}
