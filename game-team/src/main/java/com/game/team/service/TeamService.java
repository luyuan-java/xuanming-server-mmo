package com.game.team.service;

import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.common.deadline.Deadline.DependencyException;
import com.game.common.player.HomeZones;
import com.game.proto.TipInfoMessage;
import com.game.proto.match.MatchMode;
import com.game.proto.team.ApplyJoinTeamRequest;
import com.game.proto.team.ConfirmRankedPresetRequest;
import com.game.proto.team.CreateTeamRequest;
import com.game.proto.team.DisbandTeamRequest;
import com.game.proto.team.GetMyTeamRequest;
import com.game.proto.team.HandleApplicationRequest;
import com.game.proto.team.InviteToTeamRequest;
import com.game.proto.team.KickMemberRequest;
import com.game.proto.team.LeaveTeamRequest;
import com.game.proto.team.ListMyInvitesRequest;
import com.game.proto.team.ListMyInvitesResponse;
import com.game.proto.team.RecallTeamMembersRequest;
import com.game.proto.team.RequestTeamVoiceTokenRequest;
import com.game.proto.team.RequestTeamVoiceTokenResponse;
import com.game.proto.team.RespondInviteRequest;
import com.game.proto.team.SetTeamFormationRequest;
import com.game.proto.team.StartTeamMatchRequest;
import com.game.proto.team.TeamChangeReason;
import com.game.proto.team.TeamIncomingInviteView;
import com.game.proto.team.TeamMemberView;
import com.game.proto.team.TeamResponse;
import com.game.proto.team.TeamView;
import com.game.proto.team.TeamVoicePlatform;
import com.game.proto.team.TransferLeaderRequest;
import com.game.table.CommonErrorTip;
import com.game.team.voice.TeamVoiceIssuer;
import com.game.team.match.TeamBattlePort;
import com.game.team.metrics.TeamMetrics;
import com.game.team.metrics.TeamMetrics.HealKind;
import com.game.team.metrics.TeamMetrics.MatchOutcome;
import com.game.team.presence.DisplayLoader;
import com.game.team.presence.SessionReads;
import com.game.team.proto.TeamInviteRecord;
import com.game.team.proto.TeamRecord;
import com.game.team.push.TeamPushes;
import com.game.team.rules.Op;
import com.game.team.rules.RuleConfig;
import com.game.team.rules.TeamRankedRules;
import com.game.team.rules.TeamRules;
import com.game.team.rules.TeamTips;
import com.game.team.store.Bind;
import com.game.team.store.CommitResult;
import com.game.team.store.EndMatchResult;
import com.game.team.store.EndMatchStop;
import com.game.team.store.FreeRead;
import com.game.team.store.InviteIndexEntry;
import com.game.team.store.InviteList;
import com.game.team.store.LockRelease;
import com.game.team.store.MutateResult;
import com.game.team.store.Outcome;
import com.game.team.store.PinnedResult;
import com.game.team.store.Snapshot;
import com.game.team.store.TeamStore;
import com.game.team.view.MemberDisplay;
import com.game.team.view.TeamViews;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 组队 RPC 编排（基线 go/match/internal/team/service.go，team-spec §3、§5.4）。
 *
 * <p>每个方法：前置校验与外部查询（只做一次）→ {@link TeamStore#mutate}（读 → 纯函数规则 → CAS 提交 → 重试 / 修复）
 * → 结局映射成 tip → 回包视图 → 异步推送（{@link TeamPushes}）。
 *
 * <p>契约：
 * <ul>
 *   <li>调用者身份由派发层从会话取得并保证非 0；请求体里没有自己的 player_id；</li>
 *   <li>方法从不抛业务异常：故障以 in-band 4030 表达，业务拒绝以对应 tip 表达（基线 service.go:26-28）；tip 的 parameters
 *       只放十进制 player_id，绝不放文字（team-spec §0.3）；</li>
 *   <li>{@code deadline} 是请求预算（缺省 3500 ms），本次请求的全部 Redis / MySQL 等待都受它约束；推送用独立预算；</li>
 *   <li>回包视图与推送视图一律同源构建（{@link TeamViews}），失败回包的视图取调用者自己的一次自由读；
 *       只有服务端自己读失败时才不带视图（客户端靠「有没有视图」区分「服务端读失败」与「你不在队」）；</li>
 *   <li>线程：所有 RPC 方法都阻塞（Redis 等待、MySQL、调 game-match 的前三个方法），只在 {@code team-worker} 工作线程上调用（AGENTS.md §3）；
 *       整队开战加锁之后的收尾（清锁、退票，最坏阻塞锁时长 + 3.2 s，见 TeamStore.endMatchDeadlineMs）一律投到有界执行器 {@code team-match-end}，不占工作线程、不受请求预算约束；
 *       本类无可变状态，线程安全。</li>
 * </ul>
 */
public final class TeamService {

    private static final Logger log = LoggerFactory.getLogger(TeamService.class);

    /** StartTeamMatch 整轮重来的上限（service.go:68），同时受请求预算约束。 */
    static final int MATCH_START_ROUNDS = 3;

    /**
     * 建票结果不明时后台退票（{@code releaseTeamTickets}）的独立预算（毫秒）：不继承已经用完的请求预算，一跳、不重试；
     * 没调通只记日志，票据按 matched TTL 过期。
     */
    static final long RELEASE_TICKETS_BUDGET_MS = 3_000;

    /** ListMyInvites 的排序：expire_at_ms 升序、同值按 team_id 升序（service.go:293-298，无符号）。 */
    private static final Comparator<TeamIncomingInviteView> INVITE_ORDER = (a, b) -> {
        int byExpire = Long.compareUnsigned(a.getExpireAtMs(), b.getExpireAtMs());
        return byExpire != 0 ? byExpire : Long.compareUnsigned(a.getTeamId(), b.getTeamId());
    };

    private final TeamStore store;
    private final SessionReads sessions;
    private final DisplayLoader display;
    private final HomeZones homeZones;
    private final LongSupplier teamIds;
    private final TeamBattlePort battle;
    private final Executor matchEnd;
    private final TeamPushes pushes;
    private final TeamMetrics metrics;
    private final RuleConfig cfg;
    private final BooleanSupplier stopping;
    private final TeamRankedRules rankedRules;
    private final TeamVoiceIssuer voiceIssuer;

    /**
     * @param sessions  规则用的会话四态与邀请目标的严格在线判定（{@code TeamSessions}）
     * @param display   视图展示缓存（{@code TeamDisplay}）
     * @param homeZones home zone 查询（game-common 的 {@code PlayerHomeZones}：缺项或 0 → 4019，抛异常 → 4030）
     * @param teamIds   team_id 发号（{@code TeamIds::nextId}；抛异常或返回 0 → CreateTeam 回 4030 + 空视图）
     * @param battle    整队开战的票据域端口（生产为 {@code MatchTeamBattle}：调 game-match）
     * @param matchEnd  整队开战加锁之后的收尾执行器（{@code team-match-end}，有界；任务会阻塞，最坏锁时长 + 3.2 s；拒收时抛
     *                  {@link RejectedExecutionException}，本类记 ERROR 后放弃这次收尾，开战锁靠自然过期）
     * @param cfg       规则配置（{@code game.team.allow-cross-zone}）
     * @param stopping  本进程是否已经开始停机（生产为 {@code TeamShutdown::stopping}）：之后异常完成的 gather 不再清锁、不推送
     */
    public TeamService(TeamStore store, SessionReads sessions, DisplayLoader display, HomeZones homeZones,
                       LongSupplier teamIds, TeamBattlePort battle, Executor matchEnd, TeamPushes pushes, TeamMetrics metrics,
                       RuleConfig cfg, BooleanSupplier stopping) {
        this(store, sessions, display, homeZones, teamIds, battle, matchEnd, pushes, metrics, cfg, stopping,
                TeamRankedRules.defaults(), TeamVoiceIssuer.DISABLED);
    }

    public TeamService(TeamStore store, SessionReads sessions, DisplayLoader display, HomeZones homeZones,
                       LongSupplier teamIds, TeamBattlePort battle, Executor matchEnd, TeamPushes pushes, TeamMetrics metrics,
                       RuleConfig cfg, BooleanSupplier stopping, TeamRankedRules rankedRules) {
        this(store, sessions, display, homeZones, teamIds, battle, matchEnd, pushes, metrics, cfg, stopping,
                rankedRules, TeamVoiceIssuer.DISABLED);
    }

    public TeamService(TeamStore store, SessionReads sessions, DisplayLoader display, HomeZones homeZones,
                       LongSupplier teamIds, TeamBattlePort battle, Executor matchEnd, TeamPushes pushes, TeamMetrics metrics,
                       RuleConfig cfg, BooleanSupplier stopping, TeamRankedRules rankedRules, TeamVoiceIssuer voiceIssuer) {
        this.store = store;
        this.sessions = sessions;
        this.display = display;
        this.homeZones = homeZones;
        this.teamIds = teamIds;
        this.battle = battle;
        this.matchEnd = matchEnd;
        this.pushes = pushes;
        this.metrics = metrics;
        this.cfg = cfg == null ? RuleConfig.DEFAULT : cfg;
        this.stopping = Objects.requireNonNull(stopping, "stopping");
        this.rankedRules = rankedRules == null ? TeamRankedRules.defaults() : rankedRules;
        this.voiceIssuer = voiceIssuer == null ? TeamVoiceIssuer.DISABLED : voiceIssuer;
    }

    // ================================================================ RPC

    /** 每次RPC创建不可变的原身份视图；不使用ThreadLocal，也不从当前SQL归属补原会话。 */
    private TeamService forActor(SessionContext original,String method,com.google.protobuf.Message request) {
        return new TeamService(store.forActor(original,method,request),sessions,display,homeZones,teamIds,battle,matchEnd,pushes,metrics,cfg,stopping,rankedRules,voiceIssuer);
    }
    @FunctionalInterface private interface OriginalCall { TeamResponse apply(TeamService service); }
    private TeamResponse originalCall(SessionContext original,String method,com.google.protobuf.Message request,Deadline deadline,OriginalCall call) {
        try {
            var bound=forActor(original,method,request);
            if(!store.sqlAuthority())return call.apply(bound);
            var previous=bound.store.replayResponse(deadline);if(previous!=null)return previous;
            var mutation=bound.store.replay(deadline);
            TeamResponse result;
            if(mutation!=null){
                int code=switch(mutation.outcome()){
                    case COMMITTED,UNCHANGED->TeamTips.OK;
                    case NOT_BOUND,RECORD_MISSING->method.equals(TeamMethods.LEAVE_TEAM)?TeamTips.OK:TeamTips.NO_TEAM;
                    case REJECTED->mutation.code();
                };
                result=mutation.commit()!=null?bound.commitResponse(original.getPlayerId(),mutation.commit(),deadline)
                        :bound.snapshotResponse(original.getPlayerId(),code,mutation.param(),mutation.snapshot(),deadline);
            }else result=call.apply(bound);
            // 请求已超时/依赖未知时不把故障永久封为业务结局，重试从同事务变更回执或launch恢复。
            if(!deadline.expired()&&result.getErrorMessage().getId()!=TeamTips.INTERNAL)bound.store.completeResponse(result,deadline);
            return result;
        }catch(IllegalArgumentException invalid){return TeamResponse.newBuilder().setErrorMessage(tipOf(com.game.table.CommonErrorTip.common_error.kInvalidParameter_VALUE,0)).build();}
        catch(SecurityException|DependencyException unavailable){return TeamResponse.newBuilder().setErrorMessage(tipOf(TeamTips.INTERNAL,0)).build();}
    }
    public TeamResponse createTeam(SessionContext a,CreateTeamRequest q,Deadline d){return originalCall(a,TeamMethods.CREATE_TEAM,q,d,s->s.createTeam(a.getPlayerId(),q,d));}
    public TeamResponse applyJoinTeam(SessionContext a,ApplyJoinTeamRequest q,Deadline d){return originalCall(a,TeamMethods.APPLY_JOIN_TEAM,q,d,s->s.applyJoinTeam(a.getPlayerId(),q,d));}
    public TeamResponse handleApplication(SessionContext a,HandleApplicationRequest q,Deadline d){return originalCall(a,TeamMethods.HANDLE_APPLICATION,q,d,s->s.handleApplication(a.getPlayerId(),q,d));}
    public TeamResponse inviteToTeam(SessionContext a,InviteToTeamRequest q,Deadline d){return originalCall(a,TeamMethods.INVITE_TO_TEAM,q,d,s->s.inviteToTeam(a.getPlayerId(),q,d));}
    public TeamResponse respondInvite(SessionContext a,RespondInviteRequest q,Deadline d){return originalCall(a,TeamMethods.RESPOND_INVITE,q,d,s->s.respondInvite(a.getPlayerId(),q,d));}
    public TeamResponse leaveTeam(SessionContext a,LeaveTeamRequest q,Deadline d){return originalCall(a,TeamMethods.LEAVE_TEAM,q,d,s->s.leaveTeam(a.getPlayerId(),q,d));}
    public TeamResponse kickMember(SessionContext a,KickMemberRequest q,Deadline d){return originalCall(a,TeamMethods.KICK_MEMBER,q,d,s->s.kickMember(a.getPlayerId(),q,d));}
    public TeamResponse transferLeader(SessionContext a,TransferLeaderRequest q,Deadline d){return originalCall(a,TeamMethods.TRANSFER_LEADER,q,d,s->s.transferLeader(a.getPlayerId(),q,d));}
    public TeamResponse disbandTeam(SessionContext a,DisbandTeamRequest q,Deadline d){return originalCall(a,TeamMethods.DISBAND_TEAM,q,d,s->s.disbandTeam(a.getPlayerId(),q,d));}
    public TeamResponse confirmRankedPreset(SessionContext a,ConfirmRankedPresetRequest q,Deadline d){return originalCall(a,TeamMethods.CONFIRM_RANKED_PRESET,q,d,s->s.confirmRankedPreset(a.getPlayerId(),q,d));}
    public TeamResponse setTeamFormation(SessionContext a,SetTeamFormationRequest q,Deadline d){return originalCall(a,TeamMethods.SET_TEAM_FORMATION,q,d,s->s.setTeamFormation(a.getPlayerId(),q,d));}
    public TeamResponse recallTeamMembers(SessionContext a,RecallTeamMembersRequest q,Deadline d){return originalCall(a,TeamMethods.RECALL_TEAM_MEMBERS,q,d,s->s.recallTeamMembers(a.getPlayerId(),q,d));}
    public ListMyInvitesResponse listMyInvites(SessionContext a,ListMyInvitesRequest q,Deadline d){
        try{return forActor(a,TeamMethods.LIST_MY_INVITES,q).listMyInvites(a.getPlayerId(),q,d);}
        catch(SecurityException|DependencyException invalid){return ListMyInvitesResponse.newBuilder().setErrorMessage(tipOf(TeamTips.INTERNAL,0)).build();}
    }
    public RequestTeamVoiceTokenResponse requestTeamVoiceToken(SessionContext a,RequestTeamVoiceTokenRequest q,Deadline d){
        try{return forActor(a,TeamMethods.REQUEST_TEAM_VOICE_TOKEN,q).requestTeamVoiceToken(a.getPlayerId(),q,d);}
        catch(SecurityException|DependencyException invalid){return RequestTeamVoiceTokenResponse.newBuilder().setErrorMessage(tipOf(TeamTips.INTERNAL,0)).build();}
    }

    /** CreateTeam（214，service.go:113-134）：已在队回 4003 + 当前视图（重放语义：客户端把 4003 且 leader 是自己当成功）。 */
    public TeamResponse createTeam(long caller, CreateTeamRequest request, Deadline deadline) {
        SelfRead self = readSelf(TeamMethods.CREATE_TEAM, caller, deadline);
        if (self.failure() != null) {
            return self.failure();
        }
        if (self.snapshot().playerTeamId() != 0) {
            return snapshotResponse(caller, TeamTips.MEMBER_IN_TEAM, 0, self.snapshot(), deadline);
        }
        Zone zone = homeZoneOf(caller, deadline);
        if (zone.code() != 0) {
            return snapshotResponse(caller, zone.code(), 0, self.snapshot(), deadline);
        }
        long teamId;
        try {
            teamId = newTeamId();
        } catch (RuntimeException e) {
            log.error("[team] CreateTeam 发号失败 player={}: {}", u(caller), e.toString());
            return snapshotResponse(caller, TeamTips.INTERNAL, 0, self.snapshot(), deadline);
        }
        return runMutate(caller, Bind.create(caller, teamId), Op.create(caller, teamId, zone.zone()),
                MutateSpec.of(TeamMethods.CREATE_TEAM), deadline).response();
    }

    /**
     * GetMyTeam（207，service.go:136-163）：自由读 + 过期清理 / 惰性转让；没变化但记录 TTL 不足 12 h 时续期；
     * {@code notify_online} 且回包视图里有队伍时把当前视图推给其他在线队员（错误回包上也会触发，照搬基线，§8.1 第 12 条）。
     */
    public TeamResponse getMyTeam(long caller, GetMyTeamRequest request, Deadline deadline) {
        return getMyTeam(caller,null,request,deadline);
    }
    public TeamResponse getMyTeam(SessionContext caller,GetMyTeamRequest request,Deadline deadline) {
        try{return forActor(caller,TeamMethods.GET_MY_TEAM,request).getMyTeam(caller.getPlayerId(),caller,request,deadline);}
        catch(SecurityException|DependencyException invalid){return TeamResponse.newBuilder().setErrorMessage(tipOf(TeamTips.INTERNAL,0)).build();}
    }
    private TeamResponse getMyTeam(long caller,SessionContext original,GetMyTeamRequest request,Deadline deadline) {
        var response=readMyTeam(caller,request,deadline);
        if(battle.durableIntents()&&!request.getMatchRequestId().isEmpty()){
            try{return response.toBuilder().setMatchIntent(battle.queryIntent(original,request.getMatchRequestId(),com.google.protobuf.ByteString.EMPTY,deadline)).build();}
            catch(RuntimeException e){return respond(caller,TeamTips.INTERNAL,0,deadline);}
        }
        return response;
    }
    private TeamResponse readMyTeam(long caller, GetMyTeamRequest request, Deadline deadline) {
        SelfRead self = readSelf(TeamMethods.GET_MY_TEAM, caller, deadline);
        if (self.failure() != null) {
            return self.failure();
        }
        if (self.snapshot().record() == null) {
            return snapshotResponse(caller, TeamTips.OK, 0, self.snapshot(), deadline);
        }
        // 读操作：两次读之间索引变了（未绑定 / 记录缺失）不是错误，回调用者当时的视图
        Mutated m = runMutate(caller, Bind.caller(caller, self.snapshot().teamId()), Op.refresh(caller),
                new MutateSpec(TeamMethods.GET_MY_TEAM, true, false), deadline);
        MutateResult res = m.result();
        if (res != null && res.outcome() == Outcome.UNCHANGED && TeamStore.needsTouch(res.snapshot())) {
            try {
                store.touch(res.snapshot(), deadline);
            } catch (DependencyException e) {
                log.error("[team] 续期失败 team={}: {}", u(res.snapshot().teamId()), e.toString());
            }
        }
        TeamResponse resp = m.response();
        if (request.getRegroup() && resp.hasTeam()) {
            pushes.publishRegroup(caller, resp.getTeam());
        }
        if (request.getNotifyOnline() && resp.hasTeam() && resp.getTeam().getTeamId() != 0) {
            List<Long> members = new ArrayList<>(resp.getTeam().getMembersCount());
            for (TeamMemberView member : resp.getTeam().getMembersList()) {
                members.add(member.getPlayerId());
            }
            pushes.publishOnline(caller, resp.getTeam().getTeamId(), members);
        }
        return resp;
    }

    /** ApplyJoinTeam（206，service.go:165-193）：申请加入目标玩家所在的队伍。目标无队回 4013（文案对申请人有误导，照搬基线，§8.1 第 16 条）。 */
    public TeamResponse applyJoinTeam(long caller, ApplyJoinTeamRequest request, Deadline deadline) {
        long target = request.getTargetPlayerId();
        if (target == 0 || target == caller) {
            return respond(caller, TeamTips.PLAYER_ID, 0, deadline);
        }
        // 先对调用者自由读：顺手自愈孤儿索引，否则规则会因 callerTeamId ≠ 0 误回 4003
        SelfRead self = readSelf(TeamMethods.APPLY_JOIN_TEAM, caller, deadline);
        if (self.failure() != null) {
            return self.failure();
        }
        if (self.snapshot().playerTeamId() != 0) {
            return snapshotResponse(caller, TeamTips.MEMBER_IN_TEAM, 0, self.snapshot(), deadline);
        }
        FreeRead other = readFree(TeamMethods.APPLY_JOIN_TEAM, target, deadline);
        if (!other.ok()) {
            return snapshotResponse(caller, readFailureCode(other), 0, self.snapshot(), deadline);
        }
        if (other.snapshot().playerTeamId() == 0) {
            return snapshotResponse(caller, TeamTips.NO_TEAM, 0, self.snapshot(), deadline);
        }
        Zone zone = homeZoneOf(caller, deadline);
        if (zone.code() != 0) {
            return snapshotResponse(caller, zone.code(), 0, self.snapshot(), deadline);
        }
        return runMutate(caller, Bind.target(caller, other.snapshot().playerTeamId()), Op.apply(caller, zone.zone()),
                MutateSpec.of(TeamMethods.APPLY_JOIN_TEAM), deadline).response();
    }

    /** HandleApplication（208，service.go:195-201）：队长同意 / 拒绝申请。服务层没有前置检查，applicant_id=0 也直接进规则。 */
    public TeamResponse handleApplication(long caller, HandleApplicationRequest request, Deadline deadline) {
        return runMutate(caller, Bind.caller(caller, request.getExpectedTeamId()),
                Op.handleApplication(caller, request.getApplicantId(), request.getApprove()),
                MutateSpec.of(TeamMethods.HANDLE_APPLICATION), deadline).response();
    }

    /**
     * InviteToTeam（201，service.go:203-231）：队长邀请在线且无队的玩家。前置检查都在绑定之前，所以调用者不在队时也可能先拿到
     * 4017 / 4003 / 4019 / 4030 而不是 4013（§8.1 第 14 条）。
     */
    public TeamResponse inviteToTeam(long caller, InviteToTeamRequest request, Deadline deadline) {
        long target = request.getTargetPlayerId();
        if (target == 0 || target == caller) {
            return respond(caller, TeamTips.PLAYER_ID, 0, deadline);
        }
        boolean online;
        try {
            online = sessions.isOnline(target, deadline);
        } catch (RuntimeException e) {
            log.error("[team] InviteToTeam 读目标会话失败 target={}: {}", u(target), e.toString());
            return respond(caller, TeamTips.INTERNAL, 0, deadline);
        }
        if (!online) {
            return respond(caller, TeamTips.TARGET_OFFLINE, 0, deadline);
        }
        FreeRead other = readFree(TeamMethods.INVITE_TO_TEAM, target, deadline);
        if (!other.ok()) {
            return respond(caller, readFailureCode(other), 0, deadline);
        }
        if (other.snapshot().playerTeamId() != 0) {
            return respond(caller, TeamTips.MEMBER_IN_TEAM, target, deadline);
        }
        Zone zone = homeZoneOf(target, deadline);
        if (zone.code() != 0) {
            return respond(caller, zone.code(), 0, deadline);
        }
        return runMutate(caller, Bind.caller(caller, request.getExpectedTeamId()), Op.invite(caller, target, zone.zone()),
                MutateSpec.of(TeamMethods.INVITE_TO_TEAM), deadline).response();
    }

    /** RespondInvite（204，service.go:233-251）：被邀请人接受 / 拒绝；team_id 本身即绑定的队伍。 */
    public TeamResponse respondInvite(long caller, RespondInviteRequest request, Deadline deadline) {
        long teamId = request.getTeamId();
        if (teamId == 0) {
            return respond(caller, TeamTips.NO_TEAM, 0, deadline);
        }
        if (request.getAccept()) {
            SelfRead self = readSelf(TeamMethods.RESPOND_INVITE, caller, deadline);
            if (self.failure() != null) {
                return self.failure();
            }
            long mine = self.snapshot().playerTeamId();
            if (mine != 0 && mine != teamId) {
                return snapshotResponse(caller, TeamTips.MEMBER_IN_TEAM, 0, self.snapshot(), deadline);
            }
        }
        return runMutate(caller, Bind.target(caller, teamId), Op.respondInvite(caller, request.getAccept()),
                new MutateSpec(TeamMethods.RESPOND_INVITE, false, true), deadline).response();
    }

    /**
     * ListMyInvites（205，service.go:253-300）：列出收到的未过期邀请；反查索引里已失效的项按 score CAS 删除（S_INVITE_PRUNE，
     * 不会误删队长刚重邀写入的新项）。这个读 RPC 会写；任一队伍读失败整体回 4030（§8.1 第 15 条）。不过滤「我已在别的队」「对方队已满」。
     */
    public ListMyInvitesResponse listMyInvites(long caller, ListMyInvitesRequest request, Deadline deadline) {
        InviteList list;
        try {
            list = store.listInvites(caller, deadline);
        } catch (DependencyException e) {
            log.error("[team] ListMyInvites 读反查索引失败 player={}: {}", u(caller), e.toString());
            return ListMyInvitesResponse.newBuilder().setErrorMessage(tipOf(TeamTips.INTERNAL, 0)).build();
        }
        record LiveInvite(TeamRecord record, long nowMs) {
        }
        List<LiveInvite> live = new ArrayList<>(list.entries().size());
        List<Long> roster = new ArrayList<>();
        for (InviteIndexEntry entry : list.entries()) {
            Snapshot snap;
            try {
                snap = store.read(caller, entry.teamId(), deadline);
            } catch (DependencyException e) {
                log.error("[team] ListMyInvites 读队伍失败 player={} team={}: {}", u(caller), u(entry.teamId()), e.toString());
                return ListMyInvitesResponse.newBuilder().setErrorMessage(tipOf(TeamTips.INTERNAL, 0)).build();
            }
            TeamInviteRecord inv = TeamRules.findInvite(TeamRules.pruneExpired(snap.record(), snap.nowMs()), caller);
            if (inv != null) {
                live.add(new LiveInvite(snap.record(), snap.nowMs()));
                roster.add(inv.getInviterId());
                continue;
            }
            // 记录已不存在，或记录里已没有给我的未过期邀请：只在 score 未变时删
            try {
                store.pruneInvite(caller, entry.teamId(), entry.score(), deadline);
            } catch (DependencyException e) {
                log.error("[team] ListMyInvites 清理失效索引失败 player={} team={}: {}", u(caller), u(entry.teamId()),
                        e.toString());
            }
        }
        Map<Long, MemberDisplay> dc = display.load(roster, deadline);
        List<TeamIncomingInviteView> invites = new ArrayList<>(live.size());
        for (LiveInvite l : live) {
            TeamIncomingInviteView view = TeamViews.incomingInviteView(l.record(), caller, l.nowMs(), dc);
            if (view != null) {
                invites.add(view);
            }
        }
        invites.sort(INVITE_ORDER);
        return ListMyInvitesResponse.newBuilder().addAllInvites(invites).setServerTimeMs(list.nowMs()).build();
    }

    /** LeaveTeam（210，service.go:302-307）：expected 队伍里已经没有我 → 成功、不写，带当前视图。 */
    public TeamResponse leaveTeam(long caller, LeaveTeamRequest request, Deadline deadline) {
        return runMutate(caller, Bind.caller(caller, request.getExpectedTeamId()), Op.leave(caller),
                new MutateSpec(TeamMethods.LEAVE_TEAM, true, false), deadline).response();
    }

    /** KickMember（202，service.go:309-314）：队长踢人；服务层不检查 target。 */
    public TeamResponse kickMember(long caller, KickMemberRequest request, Deadline deadline) {
        return runMutate(caller, Bind.caller(caller, request.getExpectedTeamId()),
                Op.kick(caller, request.getTargetPlayerId()), MutateSpec.of(TeamMethods.KICK_MEMBER), deadline).response();
    }

    /** TransferLeader（212，service.go:316-321）：队长转让。 */
    public TeamResponse transferLeader(long caller, TransferLeaderRequest request, Deadline deadline) {
        return runMutate(caller, Bind.caller(caller, request.getExpectedTeamId()),
                Op.transferLeader(caller, request.getTargetPlayerId()), MutateSpec.of(TeamMethods.TRANSFER_LEADER),
                deadline).response();
    }

    /** DisbandTeam（209，service.go:323-328）：队长解散；当前队伍 ≠ expected → 4013 + 当前视图。 */
    public TeamResponse disbandTeam(long caller, DisbandTeamRequest request, Deadline deadline) {
        return runMutate(caller, Bind.caller(caller, request.getExpectedTeamId()), Op.disband(caller),
                MutateSpec.of(TeamMethods.DISBAND_TEAM), deadline).response();
    }

    /** ConfirmRankedPreset（452）：队员确认本人在本队排位中的人物与宝宝预设，预设或规则版本非法直接回 4034 + 自由读视图。 */
    public TeamResponse confirmRankedPreset(long caller, ConfirmRankedPresetRequest request, Deadline deadline) {
        if (!rankedRules.isValidSelection(request.getCharacterPresetId(), request.getPetPresetId(), request.getRuleVersion())) {
            return respond(caller, TeamTips.RANKED_PRESET_INVALID, 0, deadline);
        }
        return runMutate(caller, Bind.caller(caller, request.getExpectedTeamId()),
                Op.confirmRankedPreset(caller, request.getCharacterPresetId(), request.getPetPresetId(), request.getRuleVersion()),
                MutateSpec.of(TeamMethods.CONFIRM_RANKED_PRESET), deadline).response();
    }

    /** SetTeamFormation（524）：队长切换跑图跟随阵型样式（长蛇/雁行/五行），广播 FORMATION_CHANGED 并刷新全员场景跟随队形。 */
    public TeamResponse setTeamFormation(long caller, SetTeamFormationRequest request, Deadline deadline) {
        int style = request.getFormationValue();
        if (!TeamRules.isValidFollowFormation(style)) {
            return respond(caller, com.game.table.CommonErrorTip.common_error.kInvalidParameter_VALUE, 0, deadline);
        }
        return runMutate(caller, Bind.caller(caller, request.getExpectedTeamId()),
                Op.setFormation(caller, style),
                MutateSpec.of(TeamMethods.SET_TEAM_FORMATION), deadline).response();
    }

    /** RecallTeamMembers（525）：队长一键召集全队归队（15 秒团队级 SQL 时钟冷却），向在线非队长队员推 LEADER_RECALL。 */
    public TeamResponse recallTeamMembers(long caller, RecallTeamMembersRequest request, Deadline deadline) {
        return runMutate(caller, Bind.caller(caller, request.getExpectedTeamId()),
                Op.recallMembers(caller),
                MutateSpec.of(TeamMethods.RECALL_TEAM_MEMBERS), deadline).response();
    }

    /** RequestTeamVoiceToken（604）：校验调用者在队状态后按端分流签发实时语音短期凭证（默认关闭 fail-closed）。 */
    public RequestTeamVoiceTokenResponse requestTeamVoiceToken(long caller, RequestTeamVoiceTokenRequest request, Deadline deadline) {
        if (caller == 0) {
            return RequestTeamVoiceTokenResponse.newBuilder().setErrorMessage(tipOf(TeamTips.PLAYER_ID, 0)).build();
        }
        if (request == null || request.getPlatform() == TeamVoicePlatform.TEAM_VOICE_PLATFORM_UNSPECIFIED) {
            return RequestTeamVoiceTokenResponse.newBuilder()
                    .setErrorMessage(tipOf(CommonErrorTip.common_error.kInvalidParameter_VALUE, 0)).build();
        }
        long expectedTeamId = request.getExpectedTeamId();
        if (expectedTeamId == 0) {
            return RequestTeamVoiceTokenResponse.newBuilder().setErrorMessage(tipOf(TeamTips.NO_TEAM, 0)).build();
        }
        if (!voiceIssuer.isSupported()) {
            return RequestTeamVoiceTokenResponse.newBuilder()
                    .setErrorMessage(tipOf(CommonErrorTip.common_error.kFeatureUnavailable_VALUE, 0)).build();
        }
        FreeRead read = readFree(TeamMethods.REQUEST_TEAM_VOICE_TOKEN, caller, deadline);
        if (!read.ok()) {
            return RequestTeamVoiceTokenResponse.newBuilder().setErrorMessage(tipOf(TeamTips.INTERNAL, 0)).build();
        }
        Snapshot snap = read.snapshot();
        if (snap == null || snap.playerTeamId() == 0 || snap.playerTeamId() != expectedTeamId
                || snap.record() == null || TeamRules.findMember(snap.record(), caller) == null) {
            return RequestTeamVoiceTokenResponse.newBuilder().setErrorMessage(tipOf(TeamTips.NO_TEAM, 0)).build();
        }
        Map<Long, MemberDisplay> dc = display.load(List.of(caller), deadline);
        MemberDisplay selfDisplay = dc == null ? null : dc.get(caller);
        String name = selfDisplay != null ? selfDisplay.name() : "";
        return voiceIssuer.issue(
                request.getPlatform(),
                caller,
                snap.playerTeamId(),
                snap.playerEpoch(),
                name,
                request.getMinigameLoginCode());
    }

    /**
     * StartTeamMatch（211，service.go:330-412；team-spec §5.1；跨进程后的流程见 match-spec §7.6）。整队开战：不补位、即时开战、不进队列。
     * 第 1–4 步算一轮；开战锁提交返回冲突 / 修复时<b>整轮重来</b>（重新读记录、重排名单、重新预检），最多 3 轮且不超出请求预算，
     * 耗尽回 4029 + 自由读。
     * <ol>
     *   <li>{@code mutate(Bind.caller, Refresh)}：存储故障 → 4030 + 自由读；惰性转让 / 过期清理有提交 → 照常推送并整轮重来（占一轮）；
     *       未绑定 / 记录缺失 → 4013 + 同源视图；拒绝 → code + 自由读；</li>
     *   <li>非队长 → 4018、锁有效 → 4023，都带同源视图（重复开战时是 STARTING，客户端视为进行中）；</li>
     *   <li>{@code checkTeamMatch}（game-match：副本人数 → 按名单逐人预检）：非通过 → 4027 / 4028 / 4024[pid] / 4025[pid] / 4026[pid]；
     *       game-match 调不通、超出请求预算、应答不可信 → 4030。<b>一律带本轮 S_READ 的同源视图</b>（基线 service.go:375-378）；</li>
     *   <li>开战锁钉版本提交（{@code 截止 = 本轮 S_READ 的 nowMs + 锁时长}，ver 钉死在第 1 步）：<b>报错或未提交都可能已落锁</b>
     *       （回复丢失 / Redisson 重发同一段 EVAL）——报错 → 后台按 token 清锁、回 4030；未提交 → 重来之前按 token 同步确认一轮；</li>
     *   <li>按<b>锁内名单</b>建票（每人一个 UUID 的 ticket id）：失败 → 回 4026[pid]，后台清锁并给全员推带同一 tip 的 MATCH_FAILED；
     *       结果不明（传输失败等，基线没有这个故障面）→ 回 4030，后台先退票再清锁、推不带 tip 的 MATCH_FAILED；</li>
     *   <li>回包 = 加锁那次提交构建的视图（STARTING）；除发起人外的队员收 MATCH_STARTED；</li>
     *   <li>gather 是一次长挂的异步调用，结束时在 {@code team-match-end} 执行器上清锁并给全员（含发起人）推 MATCH_ENDED / MATCH_FAILED
     *       （不带 tip：gather 失败拿不到具体原因）。传输失败（结果不明）同样推 MATCH_FAILED，但<b>不退票</b>——gather 可能仍在跑。</li>
     * </ol>
     * 每次 211 记一次 {@code game_team_matches_total}（同步拒绝按 tip 定性；已受理的在 gather 收尾时记）。本进程在第 6 步之后退出时
     * 锁靠自然过期（同基线：进程退出不等 EndMatch）——<b>优雅停机也一样</b>：停机开始之后才异常完成的 gather（多半是自己的 Dubbo 引用
     * 被销毁造成的）只计 {@code gather_unknown}，不清锁、不推 MATCH_FAILED，见 {@code TeamShutdown}。
     */
    public TeamResponse startTeamMatch(long caller, StartTeamMatchRequest request, Deadline deadline) {
        return startTeamMatch(caller,null,request,deadline);
    }
    public TeamResponse startTeamMatch(SessionContext caller,StartTeamMatchRequest request,Deadline deadline) {
        // Start在Match落终局前不封完整response；每次用同launch补拉真实状态。
        try{return forActor(caller,TeamMethods.START_TEAM_MATCH,request).startTeamMatch(caller.getPlayerId(),caller,request,deadline);}
        catch(IllegalArgumentException invalid){return TeamResponse.newBuilder().setErrorMessage(tipOf(com.game.table.CommonErrorTip.common_error.kInvalidParameter_VALUE,0)).build();}
        catch(SecurityException|DependencyException invalid){return TeamResponse.newBuilder().setErrorMessage(tipOf(TeamTips.INTERNAL,0)).build();}
    }
    private TeamResponse startTeamMatch(long caller,SessionContext original,StartTeamMatchRequest request,Deadline deadline) {
        if(store.sqlAuthority()){
            var originalLaunch=store.resumeLaunch(deadline);
            if(originalLaunch!=null){
                var intent=battle.queryIntent(original,request.getRequestId(),request.toByteString(),deadline);
                if(intent.getState()==4||intent.getState()==5){
                    var release=store.releaseMatchLockOnce(originalLaunch.teamId(),originalLaunch.decision().record().getMatchLockToken(),sessions,deadline);
                    if(release.pinned()!=null&&release.pinned().commit()!=null){pushes.publish(0,List.of(release.pinned().commit()));return commitResponse(caller,release.pinned().commit(),deadline).toBuilder().setMatchIntent(intent).build();}
                    if(release.stop()==EndMatchStop.RECORD_MISSING||release.stop()==EndMatchStop.TOKEN_MISMATCH)return respond(caller,TeamTips.OK,0,deadline).toBuilder().setMatchIntent(intent).build();
                    return respond(caller,TeamTips.INTERNAL,0,deadline);
                }
                var submission=store.launchSubmission(deadline);
                return launchMatch(caller,original,request.getBattleConfigId(),originalLaunch,originalLaunch.decision().record().getMatchLockToken(),TeamBattlePort.Check.passed(submission.getZonesMap(),submission.getLockTtlSeconds()),deadline,request);
            }
        }
        if(battle.durableIntents()){
            try{
                var requestUuid=UUID.fromString(request.getRequestId());
                if((requestUuid.getMostSignificantBits()==0&&requestUuid.getLeastSignificantBits()==0)||!requestUuid.toString().equals(request.getRequestId()))return respond(caller,com.game.table.CommonErrorTip.common_error.kInvalidParameter_VALUE,0,deadline);
                var previous=battle.queryIntent(original,request.getRequestId(),request.toByteString(),deadline);
                if(previous.getState()==6)return respond(caller,com.game.table.CommonErrorTip.common_error.kInvalidParameter_VALUE,0,deadline).toBuilder().setMatchIntent(previous).build();
                if(previous.getBattleId()!=0||previous.getState()==2||previous.getState()==5)return respond(caller,TeamTips.OK,0,deadline).toBuilder().setMatchIntent(previous).build();
            }catch(IllegalArgumentException invalid){return respond(caller,com.game.table.CommonErrorTip.common_error.kInvalidParameter_VALUE,0,deadline);}
            catch(RuntimeException unavailable){return respond(caller,TeamTips.INTERNAL,0,deadline);}
        }
        int configId = request.getBattleConfigId();
        Bind bind = Bind.caller(caller, request.getExpectedTeamId());
        for (int round = 0; round < MATCH_START_ROUNDS && !deadline.expired(); round++) {
            MutateResult res;
            try {
                res = store.mutate(bind, Op.refresh(caller), sessions, cfg, deadline);
            } catch (DependencyException e) {
                log.error("[team] StartTeamMatch 存储故障 player={} team={}: {}", u(caller), u(bind.teamId()), e.toString());
                return matchReject(caller, TeamTips.INTERNAL, 0, null, deadline);
            }
            mutateEffects(caller, TeamMethods.START_TEAM_MATCH, res);
            switch (res.outcome()) {
                case COMMITTED -> {
                    continue; // 惰性转让 / 过期清理已落盘：整轮重来
                }
                case NOT_BOUND, RECORD_MISSING -> {
                    return matchReject(caller, TeamTips.NO_TEAM, 0, freshSnapshot(res), deadline);
                }
                case REJECTED -> {
                    return matchReject(caller, res.code(), res.param(), null, deadline);
                }
                case UNCHANGED -> {
                    // 记录、ver、nowMs 与调用者索引出自这一次 S_READ（记录必然存在）
                }
            }
            Snapshot snap = res.snapshot();
            TeamRecord rec = snap.record();
            int code = TeamRules.checkMatchStart(rec, caller, snap.nowMs());
            if (code != TeamTips.OK) {
                return matchReject(caller, code, 0, snap, deadline);
            }
            if (request.getMatchMode() == MatchMode.MATCH_MODE_PVP_TEAM) {
                // 正式人宠会武(PVP_TEAM)走本人真实养成，仅校验规则版本（对齐 Go sql_launch.go:261-262 返回 kMatchRankedRuleVersionMismatch）。
                int reqVer = request.getRankedRuleVersion();
                if (reqVer != 0 && reqVer != rankedRules.ruleVersion()) {
                    return matchReject(caller, com.game.table.MatchErrorTip.match_error.kMatchRankedRuleVersionMismatch_VALUE,
                            0, snap, deadline);
                }
            }
            List<Long> roster = TeamRules.matchRoster(rec);
            int targetTeamSize = request.getTargetTeamSize();
            if (targetTeamSize != 0
                    && (Integer.compareUnsigned(targetTeamSize, roster.size()) < 0
                            || Integer.compareUnsigned(targetTeamSize, com.game.team.rules.TeamLimits.CAPACITY) > 0)) {
                return matchReject(caller, TeamTips.SIZE_EXCEEDED, 0, snap, deadline);
            }
            if (com.game.common.team.TeamPolicyContract.isDisallowedPvpPartySize(
                    request.getMatchModeValue(), roster.size(), targetTeamSize)) {
                return matchReject(caller, TeamTips.PVP_PARTY_SIZE_NOT_ALLOWED, 0, snap, deadline);
            }
            int vowMask = request.getTrialVowMask();
            if (vowMask != 0) {
                boolean pveMode = request.getMatchMode() == MatchMode.MATCH_MODE_UNSPECIFIED
                        || request.getMatchMode() == MatchMode.MATCH_MODE_PVE_TEAM;
                boolean fullPartyDirect = targetTeamSize == 0 || targetTeamSize == roster.size();
                if (!TeamRankedRules.isValidTrialVowMask(vowMask)
                        || !pveMode
                        || !fullPartyDirect
                        || !rankedRules.supportsTrialVows(configId)) {
                    return matchReject(caller, TeamTips.DUNGEON_NOT_OPEN, 0, snap, deadline);
                }
            }
            TeamBattlePort.Check check = battle.checkTeamMatch(configId, roster, targetTeamSize, deadline);
            if (!check.ok()) {
                return matchReject(caller, check.code(), check.param(), snap, deadline);
            }

            String token = UUID.randomUUID().toString();
            // 锁时长只取这一次：加锁用它，之后每条清锁路径的 EndMatch 截止也由它推出（TeamStore.endMatchDeadlineMs）
            int lockTtlSeconds = check.lockTtlSeconds();
            long expireAtMs = snap.nowMs() + lockTtlSeconds * 1000L;
            PinnedResult lock;
            try {
                lock = store.commitMatchLock(snap, caller, token, roster, expireAtMs, sessions, deadline, check.zones(), lockTtlSeconds, cfg);
            } catch (DependencyException e) {
                log.error("[team] StartTeamMatch 开战锁提交故障 player={} team={}: {}", u(caller), u(snap.teamId()), e.toString());
                // 结果未知：EVAL 可能已在 Redis 执行、只是回复超时 / 断连。按 token 后台清锁（锁没写入时只读不写不推），
                // 否则锁白挂到自然过期，期间全队的名单操作都回 4023
                releaseLockInBackground(snap.teamId(), token, lockTtlSeconds);
                return matchReject(caller, TeamTips.INTERNAL, 0, null, deadline);
            }
            pushes.publish(caller, pinnedCommits(lock.repairs(), lock.commit()));
            if (lock.code() != TeamTips.OK) {
                return matchReject(caller, lock.code(), lock.param(), null, deadline);
            }
            if (lock.commit() == null) {
                // 预检期间名单或记录变了：整轮重来。绝不在新名单上加锁、却按旧名单建票
                metrics.commitRetry(TeamMethods.START_TEAM_MATCH);
                // 「未提交」不等于没写入：同一段 EVAL 被重发、第一次已落锁时第二次回 {0}。重来之前按 token 确认一次，
                // 否则下一轮会被自己的锁挡成 4023
                settleUnconfirmedLock(snap.teamId(), token, lockTtlSeconds, deadline);
                continue;
            }
            return launchMatch(caller, original,configId, lock.commit(), token, check, deadline,request);
        }
        return matchReject(caller, TeamTips.STATE_CHANGED, 0, null, deadline);
    }

    // ================================================================ 整队开战：加锁之后（service.go:465-595）

    /**
     * 开战锁已落盘之后（service.go:465-495）。建票与 gather 只用锁内名单（与锁同一次提交落盘）。
     *
     * @param lock  加锁的那次提交
     * @param token 开战锁令牌（清锁凭它确认）
     * @param check 本轮预检的结论（每人的 zone 与锁时长）
     */
    private TeamResponse launchMatch(long caller,SessionContext original,int configId, CommitResult lock, String token, TeamBattlePort.Check check,
                                    Deadline deadline,StartTeamMatchRequest request) {
        long teamId = lock.teamId();
        int lockTtlSeconds = check.lockTtlSeconds(); // 与加锁同一个值：gather 的调用级超时与清锁截止都由它推出
        List<Long> roster = List.copyOf(lock.decision().record().getMatchLockRosterList());
        // 每人一个 UUID（match-spec §0.5）：建票回包丢失时凭它退票；JoinQueue 的 16001 会把票号回给客户端，所以不能用锁令牌
        Map<Long, String> ticketIds = new LinkedHashMap<>();
        for (long pid : roster) {
            ticketIds.put(pid, store.sqlAuthority()?TeamStore.ticketId(request.getRequestId(),pid):UUID.randomUUID().toString());
        }
        TeamBattlePort.Tickets tickets = battle.durableIntents()?battle.createDurableTickets(configId,teamId,roster,check.zones(),ticketIds,original,request,store.sqlAuthority()?store.launchOriginal(deadline):com.google.protobuf.ByteString.EMPTY,deadline):battle.createTeamTickets(configId, teamId, roster, check.zones(), ticketIds, deadline);
        if(tickets instanceof TeamBattlePort.Tickets.Queued){
            var response=commitResponse(caller,lock,deadline);
            try{response=response.toBuilder().setMatchIntent(battle.queryIntent(original,request.getRequestId(),request.toByteString(),deadline)).build();}
            catch(RuntimeException unknown){log.debug("整队单位已持久排队，原意图查询下次恢复");}
            pushes.publishMatchView(teamId,roster,TeamChangeReason.TEAM_CHANGE_REASON_MATCH_QUEUED,null);return response;
        }
        if(battle.durableIntents()&&!(tickets instanceof TeamBattlePort.Tickets.Created))return respond(caller,TeamTips.INTERNAL,0,deadline);
        if (tickets instanceof TeamBattlePort.Tickets.Failed failed) {
            metrics.match(MatchOutcome.TICKET_FAILED);
            log.info("[team] 整队开战建票失败，释放开战锁 team={} player={}", u(teamId), u(failed.playerId()));
            // 补偿不继承请求预算：后台清锁，结果推全员（含发起人）。回包里的视图可能仍是 STARTING，客户端按 (epoch, version) 排序，
            // 随后到达的 MATCH_FAILED 视图版本更新。推给队员的 MATCH_FAILED 带同一个原因
            TipInfoMessage tip = tipOf(TeamTips.MEMBER_NOT_READY, failed.playerId());
            inBackground("建票失败后清锁", teamId, () -> finishMatch(teamId, token, lockTtlSeconds, false, roster, tip));
            return respond(caller, TeamTips.MEMBER_NOT_READY, failed.playerId(), deadline);
        }
        if (tickets instanceof TeamBattlePort.Tickets.Unknown unknown) {
            metrics.match(MatchOutcome.INTERNAL);
            log.error("[team] 整队开战建票结果不明，退票并释放开战锁 team={}: {}", u(teamId), unknown.why());
            // 迟到的建票可能已经执行：先按本次的票号退票，再清锁。gather 还没发出，所以可以退（match-spec §7.5）
            inBackground("建票结果不明后的退票与清锁", teamId, () -> {
                battle.releaseTeamTickets(ticketIds, Deadline.after(RELEASE_TICKETS_BUDGET_MS));
                finishMatch(teamId, token, lockTtlSeconds, false, roster, null);
            });
            return respond(caller, TeamTips.INTERNAL, 0, deadline);
        }
        TeamResponse resp = commitResponse(caller, lock, deadline);
        if(battle.durableIntents())try{var intent=battle.queryIntent(original,request.getRequestId(),request.toByteString(),deadline);
            if(intent.getBattleId()!=0)resp=resp.toBuilder().setMatchIntent(intent).build();}
        catch(RuntimeException pending){log.debug("原队伍开局已受理，客户端按原请求补拉意图");}
        log.info("[team] 整队开战已受理 team={} config={} roster={}", u(teamId), Integer.toUnsignedString(configId), us(roster));
        CompletionStage<TeamBattlePort.Gather> gather;
        try {
            gather = battle.runTeamGather(configId, teamId, roster, ticketIds, lockTtlSeconds);
        } catch (RuntimeException e) {
            gather = CompletableFuture.failedFuture(e);
        }
        // 回调在 Dubbo 的线程上触发（stage 已完成时就在本线程上）：只定性、计数与投递，清锁（阻塞、最坏锁时长 + 3.2 s）在 team-match-end 上。
        // 计数放在投递之前：执行器已满放弃收尾时，这次 211 仍然恰好计一次
        gather.whenComplete((result, error) -> {
            boolean durable = battle.durableIntents();
            // 非持久端口的结局已由回调给定，收尾执行器拒绝也必须恰好计一次；持久端口仍先异步核验权威意图。
            if (!durable) {
                metrics.match(error != null || result == null ? MatchOutcome.GATHER_UNKNOWN
                        : result.ok() ? MatchOutcome.SUCCESS : MatchOutcome.GATHER_FAILED);
            }
            inBackground("gather结局核验", teamId, () -> {
                final boolean ok;
                if(durable){
                    try{var finalIntent=battle.queryIntent(original,request.getRequestId(),request.toByteString(),Deadline.after(3000));
                        if(finalIntent.getState()!=4&&finalIntent.getState()!=5){log.info("原队伍成局仍在恢复，保留业务开战锁和原意图");return;}
                        ok=finalIntent.getState()==4;
                    }catch(RuntimeException pending){log.warn("队伍原成局结局未知，不提前推送开战失败");return;}
                }else ok=error==null&&result!=null&&result.ok();
                if (error != null || result == null) {
                    // game-match 中途退出、网络分区或调用超时：结果不明。不退票——gather 可能仍在跑，票据由它收尾或按 matched TTL 自愈
                    if (durable) metrics.match(MatchOutcome.GATHER_UNKNOWN);
                    if (stopping.getAsBoolean()) {
                        // 本进程正在停机：这次「结果不明」多半是自己的 Dubbo 引用被销毁造成的，game-match 那边的 gather 照常在跑。
                        // 此刻清锁并推 MATCH_FAILED，成员会先收到「开战失败」、随后又被 177 / 143 拉进战斗；所以什么都不做，
                        // 锁靠自然过期——与进程崩溃时一致（match-spec §7.5）。正常到达的结果（下面两个分支）在停机中照常收尾
                        log.warn("[team] 停机中整队 gather 结果不明：不清锁、不推送（锁靠自然过期，game-match 照样把 gather 跑完）team={}: {}",
                                u(teamId), String.valueOf(error));
                        return;
                    }
                    log.error("[team] 整队 gather 结果不明（按失败收尾，不退票）team={}: {}", u(teamId), String.valueOf(error));
                } else if (ok) {
                    if (durable) metrics.match(MatchOutcome.SUCCESS);
                    log.info("[team] 整队开战成功 team={} battle={}", u(teamId), u(result.battleId()));
                } else {
                    if (durable) metrics.match(MatchOutcome.GATHER_FAILED);
                    log.info("[team] 整队 gather 失败 team={} outcome={}", u(teamId), result.outcome());
                }
                // gather 失败拿不到要告诉玩家的具体原因：tip 留空
                finishMatch(teamId, token, lockTtlSeconds, ok, roster, null);
            });
        });
        return resp;
    }

    /**
     * 清开战锁并推结果（service.go:497-523），在 {@code team-match-end} 上执行，不受任何请求预算约束（阻塞，最坏锁时长 + 3.2 s）。
     * 清锁提交成功 → 按提交推全员（含发起人）MATCH_ENDED / MATCH_FAILED；没有提交（锁已被清 / 重新加锁 / 自然过期 / 截止）→
     * 仍尽力给当前队员推一次当前视图与结果原因，保证客户端不停在 STARTING。
     *
     * @param lockTtlSeconds 加锁时用的锁时长（秒），EndMatch 的截止由它推出（{@link TeamStore#endMatchDeadlineMs}）
     * @param tip            结果推送的原因（{@code TeamSnapshotS2C.tip}，可为 null）；只随结果推送下发，不进存储
     */
    void finishMatch(long teamId, String token, int lockTtlSeconds, boolean ok, List<Long> roster, TipInfoMessage tip) {
        EndMatchResult res = store.endMatch(teamId, token, ok, lockTtlSeconds, sessions);
        pushes.publish(0, pinnedCommits(res.repairs(), res.commit() == null ? null : res.commit().withPushTip(tip)));
        if(store.sqlAuthority()&&res.stop()!=EndMatchStop.RELEASED){
            log.info("[team] 原开局尚未提交可证明终局，继续保留名单和恢复待办");return;
        }
        switch (res.stop()) {
            case RELEASED -> {
                return;
            }
            case INTERRUPTED -> {
                log.warn("[team] EndMatch 被停机打断（锁靠自然过期）team={} conflicts={}", u(teamId), res.conflicts());
                return; // 进程正在退出：推送池随后关闭，不再推
            }
            case DEADLINE -> log.error("[team] EndMatch 截止仍未清锁（靠锁自然过期）team={} conflicts={} last_err={}", u(teamId),
                    res.conflicts(), String.valueOf(res.lastError()));
            default -> log.info("[team] EndMatch 未写入 team={} stop={} conflicts={}", u(teamId), res.stop(), res.conflicts());
        }
        pushes.publishMatchView(teamId, roster, ok ? TeamChangeReason.TEAM_CHANGE_REASON_MATCH_ENDED
                : TeamChangeReason.TEAM_CHANGE_REASON_MATCH_FAILED, tip);
    }

    /**
     * 开战锁提交结果未知时的后台补偿（service.go:525-542）：按 token 清锁（EndMatch，ok = false）。与 {@link #finishMatch} 不同，
     * <b>没有清锁提交就不推送</b>——锁可能根本没写入，给全队推 MATCH_FAILED 等于凭空多出一场从没开始过的开战。锁没写入时 EndMatch
     * 读到 token 不符即停止，不写。
     *
     * @param lockTtlSeconds 这次加锁（可能已落盘）用的锁时长（秒）
     */
    private void releaseLockInBackground(long teamId, String token, int lockTtlSeconds) {
        inBackground("结果未知的开战锁按 token 清除", teamId, () -> {
            EndMatchResult res = store.endMatch(teamId, token, false, lockTtlSeconds, sessions);
            if (res.commit() != null) {
                log.info("[team] 结果未知的开战锁已按 token 清除 team={}", u(teamId));
            }
            pushes.publish(0, pinnedCommits(res.repairs(), res.commit()));
            if (res.stop() == EndMatchStop.DEADLINE) {
                log.error("[team] 开战锁补偿截止仍未清锁（靠锁自然过期）team={} conflicts={} last_err={}", u(teamId), res.conflicts(),
                        String.valueOf(res.lastError()));
            }
        });
    }

    /**
     * 开战锁提交没拿到「已提交」时，用请求预算按 token 同步确认一轮（service.go:544-566）：锁不在 / token 不符 / 已过期 → 只读不写
     * （常见情形：预检期间真有别的提交）；锁在（同一段 EVAL 被重发、第一次已落锁）→ 钉版本清掉并推送。同步确认不了（故障或清锁冲突）
     * 就交给后台补偿。
     *
     * @param lockTtlSeconds 这次加锁（可能已落盘）用的锁时长（秒），转后台补偿时交给 EndMatch
     */
    private void settleUnconfirmedLock(long teamId, String token, int lockTtlSeconds, Deadline deadline) {
        LockRelease release;
        try {
            release = store.releaseMatchLockOnce(teamId, token, sessions, deadline);
        } catch (DependencyException e) {
            log.error("[team] 确认未提交的开战锁失败，转后台清锁 team={}: {}", u(teamId), e.toString());
            releaseLockInBackground(teamId, token, lockTtlSeconds);
            return;
        }
        if (release.stop() != null) {
            return;
        }
        PinnedResult pinned = release.pinned();
        if (pinned.commit() != null) {
            log.info("[team] 开战锁 EVAL 被重发且已落锁，已按 token 清除 team={}", u(teamId));
        }
        pushes.publish(0, pinnedCommits(pinned.repairs(), pinned.commit()));
        if (pinned.commit() == null) {
            releaseLockInBackground(teamId, token, lockTtlSeconds);
        }
    }

    /** 钉版本提交的待推送列表（按落盘顺序：修复在前、主提交在后；service.go:667-675），并为每个修复记一次自愈指标。 */
    private List<CommitResult> pinnedCommits(List<CommitResult> repairs, CommitResult commit) {
        List<CommitResult> commits = new ArrayList<>(repairs.size() + 1);
        for (CommitResult repair : repairs) {
            metrics.heal(HealKind.INDEX_MISMATCH);
            commits.add(repair);
        }
        if (commit != null) {
            commits.add(commit);
        }
        return commits;
    }

    /**
     * 把开战的后台收尾投到 {@code team-match-end}（基线 asyncFn）。执行器已满时放弃并记 ERROR：开战锁靠自然过期（最长 101 s），
     * 期间客户端停在 STARTING、靠拉取自愈。
     */
    private void inBackground(String what, long teamId, Runnable task) {
        try {
            matchEnd.execute(() -> {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    log.error("[team] {}出错（开战锁靠自然过期）team={}", what, u(teamId), e);
                }
            });
        } catch (RejectedExecutionException e) {
            log.error("[team] team-match-end 执行器已满，放弃{}（开战锁靠自然过期）team={}", what, u(teamId));
        }
    }

    // ================================================================ 结果映射（service.go:604-764）

    /**
     * @param method               RPC 名，用作日志与 {@code game_team_commit_retries_total{op}}
     * @param unboundIsSuccess     未绑定 / 记录缺失回成功（LeaveTeam 的幂等语义、GetMyTeam 的读语义）
     * @param pruneInviteOnMissing 记录缺失时顺手删调用者自己的邀请反查项（RespondInvite）
     */
    private record MutateSpec(String method, boolean unboundIsSuccess, boolean pruneInviteOnMissing) {

        static MutateSpec of(String method) {
            return new MutateSpec(method, false, false);
        }
    }

    /** @param result 仅在存储故障时为 null */
    private record Mutated(TeamResponse response, MutateResult result) {
    }

    /** @param failure 自由读失败时现成的失败回包（不带视图）；否则为 null */
    private record SelfRead(Snapshot snapshot, TeamResponse failure) {
    }

    /** @param code 0 = 查到了 */
    private record Zone(int zone, int code) {
    }

    /**
     * 执行一次名册写并映射结局（service.go:615-648，team-spec §3.1）：
     * <ul>
     *   <li>存储故障 → 4030 + 自由读，不派发副作用（同基线：前几轮已落盘的修复不推送，§8.1 第 8 条）；</li>
     *   <li>COMMITTED → 0 + 提交视图；</li>
     *   <li>NOT_BOUND / RECORD_MISSING → 4013（unboundIsSuccess 时 0）+ 同源快照；RespondInvite 记录缺失时先删自己的反查项；</li>
     *   <li>UNCHANGED → 0 + 同源快照；</li>
     *   <li>REJECTED：规则拒绝（{@code decision.code ≠ 0}）的判定就基于最后一次 S_READ，视图可同源复用；Lua 拒绝（{-1} / {-3}）、
     *       冲突耗尽、预算过期、建队撞号时那次读已不代表现状，改用自由读。</li>
     * </ul>
     * 副作用先于回包派发：修复提交无论最终结局如何都已落盘，必须照常推送。
     */
    private Mutated runMutate(long caller, Bind bind, Op op, MutateSpec spec, Deadline deadline) {
        MutateResult res;
        try {
            res = store.mutate(bind, op, sessions, cfg, deadline);
        } catch (DependencyException e) {
            log.error("[team] {} 存储故障 player={} team={}: {}", spec.method(), u(caller), u(bind.teamId()), e.toString());
            return new Mutated(respond(caller, TeamTips.INTERNAL, 0, deadline), null);
        }
        mutateEffects(caller, spec.method(), res);
        TeamResponse response = switch (res.outcome()) {
            case COMMITTED -> commitResponse(caller, res.commit(), deadline);
            case NOT_BOUND, RECORD_MISSING -> {
                if (res.outcome() == Outcome.RECORD_MISSING && spec.pruneInviteOnMissing()) {
                    pruneOwnInvite(caller, bind.teamId(), deadline);
                }
                int code = spec.unboundIsSuccess() ? TeamTips.OK : TeamTips.NO_TEAM;
                yield snapshotResponse(caller, code, 0, freshSnapshot(res), deadline);
            }
            case UNCHANGED -> snapshotResponse(caller, TeamTips.OK, 0, freshSnapshot(res), deadline);
            case REJECTED -> snapshotResponse(caller, res.code(), res.param(),
                    res.decision().code() != TeamTips.OK ? freshSnapshot(res) : null, deadline);
        };
        return new Mutated(response, res);
    }

    /**
     * 记一次 mutate 的冲突 / 自愈指标，并派发已落盘提交的推送（修复提交在前、主提交在后；service.go:650-675）。
     * 孤儿索引自愈也给调用者发仅刷新信号，及时清除场景队友优先提示。
     */
    private void mutateEffects(long caller, String method, MutateResult res) {
        for (int i = 0; i < res.conflicts(); i++) {
            metrics.commitRetry(method);
        }
        List<CommitResult> commits = new ArrayList<>(res.repairs().size() + 1);
        for (CommitResult repair : res.repairs()) {
            metrics.heal(HealKind.INDEX_MISMATCH);
            commits.add(repair);
        }
        if (res.healedOrphan()) {
            metrics.heal(HealKind.ORPHAN_INDEX);
        }
        if (res.outcome() == Outcome.COMMITTED) {
            commits.add(res.commit());
        }
        pushes.publish(caller, commits, res.healedOrphan() ? List.of(caller) : List.of());
        revokeVoiceAfterCommits(commits);
    }

    /** 离队/被踢/解散提交落盘后异步撤回 LiveKit 语音权限（投到收尾池，绝不阻塞主请求或放大失败）。 */
    private void revokeVoiceAfterCommits(List<CommitResult> commits) {
        if (!voiceIssuer.canRevokeLiveKit() || commits.isEmpty()) {
            return;
        }
        for (CommitResult c : commits) {
            if (c == null || c.teamId() == 0 || c.decision() == null) {
                continue;
            }
            if (c.decision().record() == null) {
                long teamId = c.teamId();
                inBackground("livekit_delete_room", teamId, () -> voiceIssuer.deleteLiveKitRoom(teamId));
            } else if (!c.decision().left().isEmpty()) {
                long teamId = c.teamId();
                List<Long> left = List.copyOf(c.decision().left());
                inBackground("livekit_remove_participant", teamId, () -> {
                    for (long pid : left) {
                        voiceIssuer.revokeLiveKitParticipant(teamId, pid);
                    }
                });
            }
        }
    }

    /**
     * 最后一轮 S_READ 仍能代表调用者当前状态时返回它；本次 mutate 自己落过修复提交或自愈过孤儿索引时返回 null
     * （那次读已过时，调用方改用自由读；service.go:677-684）。
     */
    private static Snapshot freshSnapshot(MutateResult res) {
        if (!res.repairs().isEmpty() || res.healedOrphan()) {
            return null;
        }
        return res.snapshot();
    }

    /** 提交成功的回包：调用者在 J/K/L 里时用同一次提交构建视图，否则自由读（service.go:686-697）。 */
    private TeamResponse commitResponse(long caller, CommitResult c, Deadline deadline) {
        if (!TeamViews.commitViewable(c, caller)) {
            return respond(caller, TeamTips.OK, 0, deadline);
        }
        Map<Long, MemberDisplay> dc = c.indexes().get(caller).teamId() != 0
                ? display.load(TeamViews.rosterIds(c.decision().record()), deadline) : TeamViews.noDisplay();
        TeamView view = withVoiceSupport(store.projectMatchView(TeamViews.viewFromCommit(c, caller, dc).orElseThrow(),deadline));
        return TeamResponse.newBuilder().setTeam(view).build();
    }

    /** tip + 由 snap 同源构建的调用者视图；snap 为 null 或不可同源构建时改用自由读（service.go:699-708）。 */
    private TeamResponse snapshotResponse(long caller, int code, long param, Snapshot snap, Deadline deadline) {
        Optional<TeamView> view = snapshotView(snap, deadline);
        return response(code, param, view.isPresent() ? view.get() : freeView(caller, deadline));
    }

    /** tip + 调用者自由读视图（失败回包的视图只取调用者自己的一次 S_READ；service.go:710-713）。 */
    private TeamResponse respond(long caller, int code, long param, Deadline deadline) {
        return response(code, param, freeView(caller, deadline));
    }

    /** 调用者自由读视图；读失败返回 null（回包不带视图，客户端 3 s 后重拉自愈；service.go:715-723）。 */
    private TeamView freeView(long caller, Deadline deadline) {
        FreeRead read = readFree("view", caller, deadline);
        if (!read.ok()) {
            return null;
        }
        return snapshotView(read.snapshot(), deadline).orElse(null);
    }

    /** 展示缓存只在视图里有队伍时加载（service.go:725-734）。 */
    private Optional<TeamView> snapshotView(Snapshot snap, Deadline deadline) {
        if (!TeamViews.snapshotViewable(snap)) {
            return Optional.empty();
        }
        Map<Long, MemberDisplay> dc = snap.playerTeamId() != 0
                ? display.load(TeamViews.rosterIds(snap.record()), deadline) : TeamViews.noDisplay();
        return TeamViews.viewFromSnapshot(snap, dc).map(view->withVoiceSupport(store.projectMatchView(view,deadline)));
    }

    private TeamView withVoiceSupport(TeamView view) {
        if (view == null || !voiceIssuer.isSupported()) {
            return view;
        }
        return view.toBuilder().setVoiceSupported(true).build();
    }

    /** 调用者自由读；失败时带现成的失败回包（4029 / 4030，不带视图；service.go:736-743）。 */
    private SelfRead readSelf(String method, long caller, Deadline deadline) {
        FreeRead read = readFree(method, caller, deadline);
        if (!read.ok()) {
            return new SelfRead(null, response(readFailureCode(read), 0, null));
        }
        return new SelfRead(read.snapshot(), null);
    }

    /** {@link TeamStore#readFree} 加上自愈指标、仅刷新场景信号与故障日志。 */
    private FreeRead readFree(String method, long playerId, Deadline deadline) {
        FreeRead read = store.readFree(playerId, deadline);
        if (read.healed()) {
            metrics.heal(HealKind.ORPHAN_INDEX);
            pushes.publish(0, List.of(), List.of(playerId));
        }
        switch (read.status()) {
            case OK -> {
            }
            case UNSTABLE -> log.warn("[team] {} 自由读不稳定（索引持续变化）player={}", method, u(playerId));
            case FAILED -> log.error("[team] {} 自由读失败 player={}: {}", method, u(playerId), String.valueOf(read.error()));
        }
        return read;
    }

    /** 自由读失败的 tip：索引持续变化是「状态已变化」，其余是内部故障（service.go:758-764）。 */
    private static int readFailureCode(FreeRead read) {
        return read.status() == FreeRead.Status.UNSTABLE ? TeamTips.STATE_CHANGED : TeamTips.INTERNAL;
    }

    /** 查单个玩家 home zone（service.go:766-783）：查询失败 → 4030；没有或为 0 → 4019。 */
    private Zone homeZoneOf(long playerId, Deadline deadline) {
        Map<Long, Integer> zones;
        try {
            zones = homeZones.homeZones(List.of(playerId), deadline);
        } catch (RuntimeException e) {
            log.error("[team] 查询 home zone 失败 player={}: {}", u(playerId), e.toString());
            return new Zone(0, TeamTips.INTERNAL);
        }
        Integer zone = zones == null ? null : zones.get(playerId);
        if (zone == null || zone == 0) {
            log.info("[team] 玩家没有 home zone player={}", u(playerId));
            return new Zone(0, TeamTips.HOME_ZONE_UNKNOWN);
        }
        return new Zone(zone, TeamTips.OK);
    }

    /** service.go:785-797：发号器出错或返回 0 都是故障，不许用 0 顶替。 */
    private long newTeamId() {
        long id = teamIds.getAsLong();
        if (id == 0) {
            throw new IllegalStateException("team_id 发号器返回 0");
        }
        return id;
    }

    /** 删调用者反查索引里 teamId 的项（按 ListInvites 看到的 score CAS）；失败只记日志（service.go:799-814）。 */
    private void pruneOwnInvite(long caller, long teamId, Deadline deadline) {
        InviteList list;
        try {
            list = store.listInvites(caller, deadline);
        } catch (DependencyException e) {
            log.error("[team] 清理邀请反查项时读索引失败 player={} team={}: {}", u(caller), u(teamId), e.toString());
            return;
        }
        for (InviteIndexEntry entry : list.entries()) {
            if (entry.teamId() != teamId) {
                continue;
            }
            try {
                store.pruneInvite(caller, teamId, entry.score(), deadline);
            } catch (DependencyException e) {
                log.error("[team] 清理邀请反查项失败 player={} team={}: {}", u(caller), u(teamId), e.toString());
            }
        }
    }

    /** StartTeamMatch 的同步失败出口：记 {@code game_team_matches_total}，再回 tip + 视图（snap 可同源构建时复用，否则自由读）。 */
    private TeamResponse matchReject(long caller, int code, long param, Snapshot snap, Deadline deadline) {
        metrics.match(TeamMetrics.rejectOutcome(code));
        return snapshotResponse(caller, code, param, snap, deadline);
    }

    private static TeamResponse response(int code, long param, TeamView view) {
        TeamResponse.Builder b = TeamResponse.newBuilder();
        TipInfoMessage tip = tipOf(code, param);
        if (tip != null) {
            b.setErrorMessage(tip);
        }
        if (view != null) {
            b.setTeam(view);
        }
        return b.build();
    }

    /**
     * 组装 error_message（service.go:816-826）：成功为 null（成功时不设 error_message）；param ≠ 0 时放进 parameters[0]，
     * 只放十进制 player_id（无符号），绝不放文字。
     */
    static TipInfoMessage tipOf(int code, long param) {
        if (code == TeamTips.OK) {
            return null;
        }
        TipInfoMessage.Builder tip = TipInfoMessage.newBuilder().setId(code);
        if (param != 0) {
            tip.addParameters(Long.toUnsignedString(param));
        }
        return tip.build();
    }

    private static String u(long id) {
        return Long.toUnsignedString(id);
    }

    private static List<String> us(List<Long> ids) {
        return ids.stream().map(Long::toUnsignedString).toList();
    }
}
