package com.game.team.service;

import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.common.deadline.Deadline.DependencyException;
import com.game.common.player.HomeZones;
import com.game.common.zone.MergedZoneResolver;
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
import com.game.proto.team.TeamMatchIntent;
import com.game.proto.team.TeamResponse;
import com.game.proto.team.TeamView;
import com.game.proto.team.TeamVoicePlatform;
import com.game.proto.team.TransferLeaderRequest;
import com.game.table.CommonErrorTip;
import com.game.team.voice.TeamVoiceIssuer;
import com.game.team.match.TeamBattlePort;
import com.game.team.metrics.TeamMetrics;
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
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 组队 RPC 编排（基线 go/match/internal/team/service.go，team-spec §3、§5.4）。
 *
 * <p>每个方法：前置校验与外部查询（只做一次）→ {@link TeamStore#mutate}（读 → 纯函数规则 → 按版本提交 → 冲突重来）
 * → 结局映射成 tip → 回包视图 → 异步推送（{@link TeamPushes}）。
 *
 * <p>契约：
 * <ul>
 *   <li>调用者身份由派发层从会话取得并保证非 0；请求体里没有自己的 player_id；</li>
 *   <li>方法从不抛业务异常：故障以 in-band 4030 表达，业务拒绝以对应 tip 表达（基线 service.go:26-28）；tip 的 parameters
 *       只放十进制 player_id，绝不放文字（team-spec §0.3）；</li>
 *   <li>{@code deadline} 是请求预算（缺省 3500 ms），本次请求的全部数据库、Redis 与跨进程等待都受它约束；推送用独立预算；</li>
 *   <li>回包视图与推送视图一律同源构建（{@link TeamViews}），失败回包的视图取调用者自己的一次自由读；
 *       只有服务端自己读失败时才不带视图（客户端靠「有没有视图」区分「服务端读失败」与「你不在队」）；</li>
 *   <li>线程：所有 RPC 方法都阻塞（读写数据库、读 Redis、调 game-match），只在 {@code team-worker} 工作线程上调用（AGENTS.md §3）；
 *       gather 结束后的收尾（查终局、清锁，最坏阻塞锁时长 + 3.2 s，见 TeamStore.endMatchDeadlineMs）一律投到有界执行器 {@code team-match-end}，不占工作线程、不受请求预算约束；
 *       本类无可变状态，线程安全。</li>
 * </ul>
 */
public final class TeamService {

    private static final Logger log = LoggerFactory.getLogger(TeamService.class);

    /** StartTeamMatch 整轮重来的上限（service.go:68），同时受请求预算约束。 */
    static final int MATCH_START_ROUNDS = 3;

    /** {@code TeamMatchIntent.state}：原件属于角色此前的归属（过户前留下的）。 */
    private static final int INTENT_FOREIGN = 6;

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
    private final TeamRankedRules rankedRules;
    private final TeamVoiceIssuer voiceIssuer;

    /**
     * @param sessions  规则用的会话四态与邀请目标的严格在线判定（{@code TeamSessions}）
     * @param display   视图展示缓存（{@code TeamDisplay}）
     * @param homeZones home zone 查询（game-common 的 {@code PlayerHomeZones}：缺项或 0 → 4019，抛异常 → 4030）
     * @param teamIds   team_id 发号（{@code TeamIds::nextId}；抛异常或返回 0 → CreateTeam 回 4030 + 空视图）
     * @param battle    整队开战的票据域端口（生产为 {@code MatchTeamBattle}：调 game-match）
     * @param matchEnd  整队开战的收尾执行器（{@code team-match-end}，有界；任务会阻塞，最坏锁时长 + 3.2 s；拒收时抛
     *                  {@link RejectedExecutionException}，本类记 ERROR 后放弃这次收尾，锁留给 {@link TeamLaunchRecovery}）
     * @param cfg       规则配置（{@code game.team.allow-cross-zone}）
     */
    public TeamService(TeamStore store, SessionReads sessions, DisplayLoader display, HomeZones homeZones,
                       LongSupplier teamIds, TeamBattlePort battle, Executor matchEnd, TeamPushes pushes, TeamMetrics metrics,
                       RuleConfig cfg, TeamRankedRules rankedRules, TeamVoiceIssuer voiceIssuer) {
        this.store = store;
        this.sessions = sessions;
        this.display = display;
        this.homeZones = homeZones;
        this.teamIds = teamIds;
        this.battle = battle;
        this.matchEnd = matchEnd;
        this.pushes = pushes;
        this.metrics = metrics;
        this.cfg = cfg;
        this.rankedRules = rankedRules;
        this.voiceIssuer = voiceIssuer;
    }

    // ================================================================ RPC

    /** 每次RPC创建不可变的原身份视图；不使用ThreadLocal，也不从当前SQL归属补原会话。 */
    private TeamService forActor(SessionContext original,String method,com.google.protobuf.Message request) {
        return new TeamService(store.forActor(original,method,request),sessions,display,homeZones,teamIds,battle,matchEnd,pushes,metrics,cfg,rankedRules,voiceIssuer);
    }
    @FunctionalInterface private interface OriginalCall { TeamResponse apply(TeamService service); }
    private TeamResponse originalCall(SessionContext original,String method,com.google.protobuf.Message request,Deadline deadline,OriginalCall call) {
        try {
            var bound=forActor(original,method,request);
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
    private TeamResponse createTeam(long caller, CreateTeamRequest request, Deadline deadline) {
        Snapshot self = readFree(TeamMethods.CREATE_TEAM, caller, deadline);
        if (self == null) {
            return response(TeamTips.INTERNAL, 0, null);
        }
        if (self.playerTeamId() != 0) {
            return snapshotResponse(caller, TeamTips.MEMBER_IN_TEAM, 0, self, deadline);
        }
        Zone zone = homeZoneOf(caller, deadline);
        if (zone.code() != 0) {
            return snapshotResponse(caller, zone.code(), 0, self, deadline);
        }
        long teamId;
        try {
            teamId = newTeamId();
        } catch (RuntimeException e) {
            log.error("[team] CreateTeam: allocating a team id failed player={}: {}", u(caller), e.toString());
            return snapshotResponse(caller, TeamTips.INTERNAL, 0, self, deadline);
        }
        return runMutate(caller, Bind.create(caller, teamId), Op.create(caller, teamId, zone.zone()),
                MutateSpec.of(TeamMethods.CREATE_TEAM), deadline).response();
    }

    /**
     * GetMyTeam（207，service.go:136-163）：自由读 + 过期清理 / 惰性转让；没变化但闲置期限不足 12 h 时续期；
     * {@code notify_online} 且回包视图里有队伍时把当前视图推给其他在线队员（错误回包上也会触发，照搬基线，§8.1 第 12 条）。
     */
    public TeamResponse getMyTeam(SessionContext caller,GetMyTeamRequest request,Deadline deadline) {
        try{return forActor(caller,TeamMethods.GET_MY_TEAM,request).getMyTeam(caller.getPlayerId(),caller,request,deadline);}
        catch(SecurityException|DependencyException invalid){return TeamResponse.newBuilder().setErrorMessage(tipOf(TeamTips.INTERNAL,0)).build();}
    }
    private TeamResponse getMyTeam(long caller,SessionContext original,GetMyTeamRequest request,Deadline deadline) {
        var response=readMyTeam(caller,request,deadline);
        if(!request.getMatchRequestId().isEmpty()){
            try{return response.toBuilder().setMatchIntent(battle.queryIntent(original,request.getMatchRequestId(),com.google.protobuf.ByteString.EMPTY,deadline)).build();}
            catch(RuntimeException e){return respond(caller,TeamTips.INTERNAL,0,deadline);}
        }
        return response;
    }
    private TeamResponse readMyTeam(long caller, GetMyTeamRequest request, Deadline deadline) {
        Snapshot self = readFree(TeamMethods.GET_MY_TEAM, caller, deadline);
        if (self == null) {
            return response(TeamTips.INTERNAL, 0, null);
        }
        if (self.record() == null) {
            return snapshotResponse(caller, TeamTips.OK, 0, self, deadline);
        }
        // 读操作：两次读之间索引变了（未绑定 / 记录缺失）不是错误，回调用者当时的视图
        Mutated m = runMutate(caller, Bind.caller(caller, self.teamId()), Op.refresh(caller),
                new MutateSpec(TeamMethods.GET_MY_TEAM, true, false), deadline);
        MutateResult res = m.result();
        if (res != null && res.outcome() == Outcome.UNCHANGED && TeamStore.needsTouch(res.snapshot())) {
            try {
                store.touch(res.snapshot(), deadline);
            } catch (DependencyException e) {
                log.error("[team] GetMyTeam: extending the idle deadline failed team={}: {}", u(res.snapshot().teamId()), e.toString());
            }
        }
        TeamResponse resp = m.response();
        if (request.getRegroup() && resp.hasTeam()) {
            pushes.publishRegroup(caller, resp.getTeam());
        }
        if (request.getNotifyOnline() && resp.hasTeam() && resp.getTeam().getTeamId() != 0) {
            pushes.publishOnline(caller, resp.getTeam().getTeamId());
        }
        return resp;
    }

    /** ApplyJoinTeam（206，service.go:165-193）：申请加入目标玩家所在的队伍。目标无队回 4013（文案对申请人有误导，照搬基线，§8.1 第 16 条）。 */
    private TeamResponse applyJoinTeam(long caller, ApplyJoinTeamRequest request, Deadline deadline) {
        long target = request.getTargetPlayerId();
        if (target == 0 || target == caller) {
            return respond(caller, TeamTips.PLAYER_ID, 0, deadline);
        }
        Snapshot self = readFree(TeamMethods.APPLY_JOIN_TEAM, caller, deadline);
        if (self == null) {
            return response(TeamTips.INTERNAL, 0, null);
        }
        if (self.playerTeamId() != 0) {
            return snapshotResponse(caller, TeamTips.MEMBER_IN_TEAM, 0, self, deadline);
        }
        Snapshot other = readFree(TeamMethods.APPLY_JOIN_TEAM, target, deadline);
        if (other == null) {
            return snapshotResponse(caller, TeamTips.INTERNAL, 0, self, deadline);
        }
        if (other.playerTeamId() == 0) {
            return snapshotResponse(caller, TeamTips.NO_TEAM, 0, self, deadline);
        }
        Zone zone = homeZoneOf(caller, deadline);
        if (zone.code() != 0) {
            return snapshotResponse(caller, zone.code(), 0, self, deadline);
        }
        return runMutate(caller, Bind.target(caller, other.playerTeamId()), Op.apply(caller, zone.zone()),
                MutateSpec.of(TeamMethods.APPLY_JOIN_TEAM), deadline).response();
    }

    /** HandleApplication（208，service.go:195-201）：队长同意 / 拒绝申请。服务层没有前置检查，applicant_id=0 也直接进规则。 */
    private TeamResponse handleApplication(long caller, HandleApplicationRequest request, Deadline deadline) {
        return runMutate(caller, Bind.caller(caller, request.getExpectedTeamId()),
                Op.handleApplication(caller, request.getApplicantId(), request.getApprove()),
                MutateSpec.of(TeamMethods.HANDLE_APPLICATION), deadline).response();
    }

    /**
     * InviteToTeam（201，service.go:203-231）：队长邀请在线且无队的玩家。前置检查都在绑定之前，所以调用者不在队时也可能先拿到
     * 4017 / 4003 / 4019 / 4030 而不是 4013（§8.1 第 14 条）。
     */
    private TeamResponse inviteToTeam(long caller, InviteToTeamRequest request, Deadline deadline) {
        long target = request.getTargetPlayerId();
        if (target == 0 || target == caller) {
            return respond(caller, TeamTips.PLAYER_ID, 0, deadline);
        }
        boolean online;
        try {
            online = sessions.isOnline(target, deadline);
        } catch (RuntimeException e) {
            log.error("[team] InviteToTeam: reading the target's session failed target={}: {}", u(target), e.toString());
            return respond(caller, TeamTips.INTERNAL, 0, deadline);
        }
        if (!online) {
            return respond(caller, TeamTips.TARGET_OFFLINE, 0, deadline);
        }
        Snapshot other = readFree(TeamMethods.INVITE_TO_TEAM, target, deadline);
        if (other == null) {
            return respond(caller, TeamTips.INTERNAL, 0, deadline);
        }
        if (other.playerTeamId() != 0) {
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
    private TeamResponse respondInvite(long caller, RespondInviteRequest request, Deadline deadline) {
        long teamId = request.getTeamId();
        if (teamId == 0) {
            return respond(caller, TeamTips.NO_TEAM, 0, deadline);
        }
        if (request.getAccept()) {
            Snapshot self = readFree(TeamMethods.RESPOND_INVITE, caller, deadline);
            if (self == null) {
                return response(TeamTips.INTERNAL, 0, null);
            }
            if (self.playerTeamId() != 0 && self.playerTeamId() != teamId) {
                return snapshotResponse(caller, TeamTips.MEMBER_IN_TEAM, 0, self, deadline);
            }
        }
        return runMutate(caller, Bind.target(caller, teamId), Op.respondInvite(caller, request.getAccept()),
                new MutateSpec(TeamMethods.RESPOND_INVITE, false, true), deadline).response();
    }

    /**
     * ListMyInvites（205，service.go:253-300）：列出收到的未过期邀请；反查表里已失效的项按到期时刻核对着删
     * （不会误删队长刚重邀写入的新项）。这个读 RPC 会写；任一队伍读失败整体回 4030（§8.1 第 15 条）。不过滤「我已在别的队」「对方队已满」。
     */
    private ListMyInvitesResponse listMyInvites(long caller, ListMyInvitesRequest request, Deadline deadline) {
        InviteList list;
        try {
            list = store.listInvites(caller, deadline);
        } catch (DependencyException e) {
            log.error("[team] ListMyInvites: reading the invite index failed player={}: {}", u(caller), e.toString());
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
                log.error("[team] ListMyInvites: reading the team failed player={} team={}: {}", u(caller), u(entry.teamId()), e.toString());
                return ListMyInvitesResponse.newBuilder().setErrorMessage(tipOf(TeamTips.INTERNAL, 0)).build();
            }
            TeamInviteRecord inv = TeamRules.findInvite(TeamRules.pruneExpired(snap.record(), snap.nowMs()), caller);
            if (inv != null) {
                live.add(new LiveInvite(snap.record(), snap.nowMs()));
                roster.add(inv.getInviterId());
                continue;
            }
            // 记录已不存在，或记录里已没有给我的未过期邀请：只在到期时刻没变时删
            try {
                store.pruneInvite(caller, entry.teamId(), entry.score(), deadline);
            } catch (DependencyException e) {
                log.error("[team] ListMyInvites: removing a stale invite index failed player={} team={}: {}", u(caller), u(entry.teamId()),
                        e.toString());
            }
        }
        Map<Long, MemberDisplay> dc = display.load(roster, deadline);
        MergedZoneResolver zones = store.mergedZones();
        List<TeamIncomingInviteView> invites = new ArrayList<>(live.size());
        for (LiveInvite l : live) {
            TeamIncomingInviteView view = TeamViews.incomingInviteView(l.record(), caller, l.nowMs(), dc, zones);
            if (view != null) {
                invites.add(view);
            }
        }
        invites.sort(INVITE_ORDER);
        return ListMyInvitesResponse.newBuilder().addAllInvites(invites).setServerTimeMs(list.nowMs()).build();
    }

    /** LeaveTeam（210，service.go:302-307）：expected 队伍里已经没有我 → 成功、不写，带当前视图。 */
    private TeamResponse leaveTeam(long caller, LeaveTeamRequest request, Deadline deadline) {
        return runMutate(caller, Bind.caller(caller, request.getExpectedTeamId()), Op.leave(caller),
                new MutateSpec(TeamMethods.LEAVE_TEAM, true, false), deadline).response();
    }

    /** KickMember（202，service.go:309-314）：队长踢人；服务层不检查 target。 */
    private TeamResponse kickMember(long caller, KickMemberRequest request, Deadline deadline) {
        return runMutate(caller, Bind.caller(caller, request.getExpectedTeamId()),
                Op.kick(caller, request.getTargetPlayerId()), MutateSpec.of(TeamMethods.KICK_MEMBER), deadline).response();
    }

    /** TransferLeader（212，service.go:316-321）：队长转让。 */
    private TeamResponse transferLeader(long caller, TransferLeaderRequest request, Deadline deadline) {
        return runMutate(caller, Bind.caller(caller, request.getExpectedTeamId()),
                Op.transferLeader(caller, request.getTargetPlayerId()), MutateSpec.of(TeamMethods.TRANSFER_LEADER),
                deadline).response();
    }

    /** DisbandTeam（209，service.go:323-328）：队长解散；当前队伍 ≠ expected → 4013 + 当前视图。 */
    private TeamResponse disbandTeam(long caller, DisbandTeamRequest request, Deadline deadline) {
        return runMutate(caller, Bind.caller(caller, request.getExpectedTeamId()), Op.disband(caller),
                MutateSpec.of(TeamMethods.DISBAND_TEAM), deadline).response();
    }

    /** ConfirmRankedPreset（452）：队员确认本人在本队排位中的人物与宝宝预设，预设或规则版本非法直接回 4034 + 自由读视图。 */
    private TeamResponse confirmRankedPreset(long caller, ConfirmRankedPresetRequest request, Deadline deadline) {
        if (!rankedRules.isValidSelection(request.getCharacterPresetId(), request.getPetPresetId(), request.getRuleVersion())) {
            return respond(caller, TeamTips.RANKED_PRESET_INVALID, 0, deadline);
        }
        return runMutate(caller, Bind.caller(caller, request.getExpectedTeamId()),
                Op.confirmRankedPreset(caller, request.getCharacterPresetId(), request.getPetPresetId(), request.getRuleVersion()),
                MutateSpec.of(TeamMethods.CONFIRM_RANKED_PRESET), deadline).response();
    }

    /** SetTeamFormation（524）：队长切换跑图跟随阵型样式（长蛇/雁行/五行），广播 FORMATION_CHANGED 并刷新全员场景跟随队形。 */
    private TeamResponse setTeamFormation(long caller, SetTeamFormationRequest request, Deadline deadline) {
        int style = request.getFormationValue();
        if (!TeamRules.isValidFollowFormation(style)) {
            return respond(caller, com.game.table.CommonErrorTip.common_error.kInvalidParameter_VALUE, 0, deadline);
        }
        return runMutate(caller, Bind.caller(caller, request.getExpectedTeamId()),
                Op.setFormation(caller, style),
                MutateSpec.of(TeamMethods.SET_TEAM_FORMATION), deadline).response();
    }

    /** RecallTeamMembers（525）：队长一键召集全队归队（15 秒团队级 SQL 时钟冷却），向在线非队长队员推 LEADER_RECALL。 */
    private TeamResponse recallTeamMembers(long caller, RecallTeamMembersRequest request, Deadline deadline) {
        return runMutate(caller, Bind.caller(caller, request.getExpectedTeamId()),
                Op.recallMembers(caller),
                MutateSpec.of(TeamMethods.RECALL_TEAM_MEMBERS), deadline).response();
    }

    /** RequestTeamVoiceToken（604）：校验调用者在队状态后按端分流签发实时语音短期凭证（默认关闭 fail-closed）。 */
    private RequestTeamVoiceTokenResponse requestTeamVoiceToken(long caller, RequestTeamVoiceTokenRequest request, Deadline deadline) {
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
        Snapshot snap = readFree(TeamMethods.REQUEST_TEAM_VOICE_TOKEN, caller, deadline);
        if (snap == null) {
            return RequestTeamVoiceTokenResponse.newBuilder().setErrorMessage(tipOf(TeamTips.INTERNAL, 0)).build();
        }
        if (snap.playerTeamId() != expectedTeamId || snap.record() == null || TeamRules.findMember(snap.record(), caller) == null) {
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
     * StartTeamMatch（211；team-spec §5.1，跨进程后的流程见 match-spec §7.6）。整队开战：人数够就直接开局，补位与 PVP 进排队池。
     *
     * <p>先按（调用者, request_id）找落库的开战原件，有就沿原件接着办（{@link #resumeStart}）。没有就走下面的流程，第 1–4 步算一轮；
     * 加锁时记录已变则<b>整轮重来</b>（重新读记录、重排名单、重新预检），最多 {@value #MATCH_START_ROUNDS} 轮且不超出请求预算，耗尽回 4029 + 自由读。
     * <ol>
     *   <li>{@code mutate(Bind.caller, Refresh)}：存储故障 → 4030；惰性转让 / 过期清理有提交 → 照常推送并整轮重来（占一轮）；
     *       未绑定 / 记录缺失 → 4013 + 同源视图；拒绝 → code + 自由读；</li>
     *   <li>非队长 → 4018、锁有效 → 4023，都带同源视图（重复开战时是 STARTING，客户端视为进行中）；</li>
     *   <li>{@code checkTeamMatch}（game-match：副本人数 → 按名单逐人预检）：非通过 → 4027 / 4028 / 4024[pid] / 4025[pid] / 4026[pid]；
     *       game-match 调不通、超出请求预算、应答不可信 → 4030。<b>一律带本轮读到的同源视图</b>；</li>
     *   <li>开战锁与开战原件同一个事务提交，版本钉死在第 1 步。报错时结果未知（可能已经提交）→ 回 4030，<b>不去清锁</b>；</li>
     *   <li>按<b>锁内名单</b>建票，票号由请求号推出、重放不变。没得到确认 → 回 4030，<b>不退票、不清锁</b>；</li>
     *   <li>回包 = 加锁那次提交构建的视图；除发起人外的队员收 MATCH_STARTED，进了排队池再给全员推一次 MATCH_QUEUED；</li>
     *   <li>gather 是一次长挂的异步调用，结束后在 {@code team-match-end} 上按匹配落库的终局清锁、给全员推结果（{@link #settleGather}）。</li>
     * </ol>
     * 第 4 步之后任何一步没有结果，锁与原件都留着：同一请求号重试，或 {@link TeamLaunchRecovery}（每秒一轮，别的副本也在做），会沿原件接着办。
     *
     * <p>指标 {@code game_team_matches_total}：同步拒绝按 tip 定性；已受理的在清锁那次提交时按结局计，一局恰好一次；建票没得到确认的不计（同基线）。
     */
    public TeamResponse startTeamMatch(SessionContext caller, StartTeamMatchRequest request, Deadline deadline) {
        // 匹配落终局之前不封存完整回包：每次沿同一个原件补拉真实状态
        try {
            return forActor(caller, TeamMethods.START_TEAM_MATCH, request).startMatch(caller, request, deadline);
        } catch (IllegalArgumentException invalid) {
            return response(CommonErrorTip.common_error.kInvalidParameter_VALUE, 0, null);
        } catch (SecurityException | DependencyException unavailable) {
            return response(TeamTips.INTERNAL, 0, null);
        }
    }

    private TeamResponse startMatch(SessionContext original, StartTeamMatchRequest request, Deadline deadline) {
        long caller = original.getPlayerId();
        CommitResult launched;
        try {
            launched = store.resumeLaunch(deadline);
        } catch (TeamStore.ForeignLaunchException foreign) {
            return foreignStart(caller, TeamMatchIntent.newBuilder().setRequestId(request.getRequestId()).setState(INTENT_FOREIGN).build(), deadline);
        }
        if (launched != null) {
            return resumeStart(original, request, launched, deadline);
        }
        TeamMatchIntent previous;
        try {
            previous = battle.queryIntent(original, request.getRequestId(), request.toByteString(), deadline);
        } catch (RuntimeException e) {
            log.error("[team] StartTeamMatch: reading the earlier match intent failed player={}: {}", u(caller), e.toString());
            return respond(caller, TeamTips.INTERNAL, 0, deadline);
        }
        if (previous.getState() == INTENT_FOREIGN) {
            return foreignStart(caller, previous, deadline);
        }
        if (previous.getBattleId() != 0 || previous.getState() == 2 || previous.getState() == 5) {
            return withIntent(respond(caller, TeamTips.OK, 0, deadline), previous);
        }
        int configId = request.getBattleConfigId();
        Bind bind = Bind.caller(caller, request.getExpectedTeamId());
        for (int round = 0; round < MATCH_START_ROUNDS && !deadline.expired(); round++) {
            MutateResult res;
            try {
                res = store.mutate(bind, Op.refresh(caller), sessions, cfg, deadline);
            } catch (DependencyException e) {
                log.error("[team] StartTeamMatch: storage failure player={} team={}: {}", u(caller), u(bind.teamId()), e.toString());
                return matchReject(caller, TeamTips.INTERNAL, 0, null, deadline);
            }
            mutateEffects(caller, TeamMethods.START_TEAM_MATCH, res);
            switch (res.outcome()) {
                case COMMITTED -> {
                    continue; // 惰性转让 / 过期清理已落盘：整轮重来
                }
                case NOT_BOUND, RECORD_MISSING -> {
                    return matchReject(caller, TeamTips.NO_TEAM, 0, res.snapshot(), deadline);
                }
                case REJECTED -> {
                    return matchReject(caller, res.code(), res.param(), null, deadline);
                }
                case UNCHANGED -> {
                    // 记录、版本、时钟与调用者索引出自这一次事务（记录必然存在）
                }
            }
            Snapshot snap = res.snapshot();
            TeamRecord rec = snap.record();
            int code = TeamRules.checkMatchStart(rec, caller, snap.nowMs());
            if (code != TeamTips.OK) {
                return matchReject(caller, code, 0, snap, deadline);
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
            if (request.getMatchMode() == MatchMode.MATCH_MODE_PVP_TEAM && request.getRankedRuleVersion() != 0
                    && request.getRankedRuleVersion() != rankedRules.ruleVersion()) {
                return matchReject(caller, TeamTips.RANKED_PRESET_INVALID, 0, snap, deadline);
            }
            TeamBattlePort.Check check = battle.checkTeamMatch(request.getMatchModeValue(), configId, roster, targetTeamSize, deadline);
            if (!check.ok()) {
                return matchReject(caller, check.code(), check.param(), snap, deadline);
            }

            // 锁时长只取这一次：写进原件，gather 的超时与清锁的截止（TeamStore.endMatchDeadlineMs）都由它推出
            int lockTtlSeconds = check.lockTtlSeconds();
            PinnedResult lock;
            try {
                lock = store.commitMatchLock(snap, caller, UUID.randomUUID().toString(), roster, snap.nowMs() + lockTtlSeconds * 1000L,
                        deadline, check.zones(), lockTtlSeconds, cfg);
            } catch (DependencyException e) {
                log.error("[team] StartTeamMatch: match lock commit failed, result unknown player={} team={}: {}", u(caller),
                        u(snap.teamId()), e.toString());
                return matchReject(caller, TeamTips.INTERNAL, 0, null, deadline);
            }
            if (lock.code() != TeamTips.OK) {
                return matchReject(caller, lock.code(), lock.param(), null, deadline);
            }
            if (lock.retry()) {
                // 预检期间名单或记录变了：整轮重来。绝不在新名单上加锁、却按旧名单建票
                metrics.commitRetry(TeamMethods.START_TEAM_MATCH);
                continue;
            }
            pushes.publish(caller, List.of(lock.commit()));
            return launchMatch(original, request, lock.commit(), check.zones(), lockTtlSeconds, deadline);
        }
        return matchReject(caller, TeamTips.STATE_CHANGED, 0, null, deadline);
    }

    /** 请求号的原件属于角色过户前的主人：现主人不能沿它提交。按确定的拒绝回并带上意图，客户端据此放下本机的原请求。 */
    private TeamResponse foreignStart(long caller, TeamMatchIntent intent, Deadline deadline) {
        return respond(caller, CommonErrorTip.common_error.kInvalidParameter_VALUE, 0, deadline).toBuilder().setMatchIntent(intent).build();
    }

    /** 回包带上开战意图。没成局就关掉的（没有战斗）回 4029，否则客户端会先显示「已受理」。 */
    private static TeamResponse withIntent(TeamResponse response, TeamMatchIntent intent) {
        TeamResponse.Builder b = response.toBuilder().setMatchIntent(intent);
        if (intent.getState() == 5 && intent.getBattleId() == 0) {
            b.setErrorMessage(tipOf(TeamTips.STATE_CHANGED, 0));
        }
        return b.build();
    }

    // ================================================================ 整队开战：加锁之后

    /**
     * 这个请求号已经加过锁。匹配还没认下这份原件就再建一次票；认下了（成局或在排队）只回现状，往下由匹配自己推进；有了终局就清锁、回结果。
     */
    private TeamResponse resumeStart(SessionContext original, StartTeamMatchRequest request, CommitResult launched, Deadline deadline) {
        long caller = original.getPlayerId();
        TeamMatchIntent intent = battle.queryIntent(original, request.getRequestId(), request.toByteString(), deadline);
        if (intent.getState() != 4 && intent.getState() != 5) {
            if (intent.getBattleId() != 0 || intent.getState() == 2) {
                return withIntent(respond(caller, TeamTips.OK, 0, deadline), intent);
            }
            var submission = store.launchSubmission(deadline);
            return launchMatch(original, request, launched, submission.getZonesMap(), submission.getLockTtlSeconds(), deadline);
        }
        LockRelease release = store.releaseMatchLockOnce(launched.teamId(), launched.decision().record().getMatchLockToken(), deadline);
        if (release.pinned() != null && release.pinned().commit() != null) {
            publishReleased(release.pinned().commit());
            return withIntent(commitResponse(caller, release.pinned().commit(), deadline), intent);
        }
        if (release.stop() == EndMatchStop.RECORD_MISSING || release.stop() == EndMatchStop.TOKEN_MISMATCH) {
            return withIntent(respond(caller, TeamTips.OK, 0, deadline), intent); // 锁早已清掉
        }
        return respond(caller, TeamTips.INTERNAL, 0, deadline);
    }

    /**
     * 按锁内名单建票：进了排队池就回排队视图，建成就挂上 gather。
     *
     * @param lock           加锁的那次提交（重放时由原件还原）
     * @param zones          每人的原始区
     * @param lockTtlSeconds 锁时长：gather 的调用级超时与清锁截止都由它推出
     */
    private TeamResponse launchMatch(SessionContext original, StartTeamMatchRequest request, CommitResult lock, Map<Long, Integer> zones,
                                     int lockTtlSeconds, Deadline deadline) {
        long caller = original.getPlayerId();
        long teamId = lock.teamId();
        int configId = request.getBattleConfigId();
        List<Long> roster = List.copyOf(lock.decision().record().getMatchLockRosterList());
        Map<Long, String> ticketIds = new LinkedHashMap<>();
        for (long pid : roster) {
            ticketIds.put(pid, TeamStore.ticketId(request.getRequestId(), pid));
        }
        TeamBattlePort.Tickets tickets = battle.createDurableTickets(configId, teamId, roster, zones, ticketIds, original, request,
                store.launchOriginal(deadline), deadline);
        if (tickets instanceof TeamBattlePort.Tickets.Unknown unknown) {
            log.warn("[team] StartTeamMatch: tickets not confirmed, the launch stays pending team={}: {}", u(teamId), unknown.why());
            return respond(caller, TeamTips.INTERNAL, 0, deadline);
        }
        boolean queued = tickets instanceof TeamBattlePort.Tickets.Queued;
        TeamResponse response = commitResponse(caller, lock, deadline);
        try {
            TeamMatchIntent intent = battle.queryIntent(original, request.getRequestId(), request.toByteString(), deadline);
            if (queued || intent.getBattleId() != 0) {
                response = withIntent(response, intent);
            }
        } catch (RuntimeException e) {
            log.debug("[team] StartTeamMatch accepted, the client reads its intent on the next query team={}", u(teamId));
        }
        if (queued) {
            pushes.publishMatchView(teamId, TeamChangeReason.TEAM_CHANGE_REASON_MATCH_QUEUED);
            return response;
        }
        log.info("[team] StartTeamMatch accepted team={} config={} roster={}", u(teamId), Integer.toUnsignedString(configId), us(roster));
        CompletionStage<TeamBattlePort.Gather> gather;
        try {
            gather = battle.runTeamGather(configId, teamId, roster, ticketIds, lockTtlSeconds);
        } catch (RuntimeException e) {
            gather = CompletableFuture.failedFuture(e);
        }
        String token = lock.decision().record().getMatchLockToken();
        // 回调在 Dubbo 的线程上触发（stage 已完成时就在本线程上），只投递：查终局与清锁会阻塞
        gather.whenComplete((result, error) -> inBackground("gather settlement", teamId,
                () -> settleGather(teamId, token, lockTtlSeconds, result, error)));
        return response;
    }

    /**
     * gather 结束后的收尾，在 {@code team-match-end} 上跑。成没成只看匹配落库的终局（{@link TeamStore#endMatch} 自己核）：gather 的回话只进日志，
     * 没有终局就不清锁、不推送，留给 {@link TeamLaunchRecovery}——本进程停机时引用被销毁、调用异常完成，也走这一条。
     */
    private void settleGather(long teamId, String token, int lockTtlSeconds, TeamBattlePort.Gather result, Throwable error) {
        if (error != null) {
            log.warn("[team] gather call failed, only the stored result counts team={}: {}", u(teamId), error.toString());
        } else {
            log.info("[team] gather finished team={} ok={} outcome={} battle={}", u(teamId), result.ok(), result.outcome(), u(result.battleId()));
        }
        EndMatchResult end = store.endMatch(teamId, token, lockTtlSeconds);
        if (end.commit() != null) {
            publishReleased(end.commit());
        } else {
            log.info("[team] match lock not cleared here team={} stop={} conflicts={} last_err={}", u(teamId), end.stop(), end.conflicts(),
                    String.valueOf(end.lastError()));
        }
    }

    /** 清锁提交推给全员（含发起人），并按结局计一次：一局只有一次清锁提交，不管是谁清的。 */
    private void publishReleased(CommitResult released) {
        metrics.match(switch (released.decision().reason()) {
            case TEAM_CHANGE_REASON_MATCH_ENDED -> MatchOutcome.SUCCESS;
            case TEAM_CHANGE_REASON_MATCH_QUEUE_CANCELED -> MatchOutcome.QUEUE_CANCELED;
            default -> MatchOutcome.GATHER_FAILED;
        });
        pushes.publish(0, List.of(released));
    }

    /** 把会阻塞的后台收尾投到 {@code team-match-end}。执行器已满时放弃并记 ERROR：开战锁留给 {@link TeamLaunchRecovery}。 */
    private void inBackground(String what, long teamId, Runnable task) {
        try {
            matchEnd.execute(() -> {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    log.error("[team] {} failed team={}", what, u(teamId), e);
                }
            });
        } catch (RejectedExecutionException e) {
            log.error("[team] team-match-end executor is full, skipped {} team={}", what, u(teamId));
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

    /** @param code 0 = 查到了 */
    private record Zone(int zone, int code) {
    }

    /**
     * 执行一次名册写并映射结局（service.go:615-648，team-spec §3.1）：
     * <ul>
     *   <li>存储故障 → 4030 + 自由读，不派发副作用；</li>
     *   <li>COMMITTED → 0 + 提交视图；</li>
     *   <li>NOT_BOUND / RECORD_MISSING → 4013（unboundIsSuccess 时 0）+ 同源快照；RespondInvite 记录缺失时先删自己的反查项；</li>
     *   <li>UNCHANGED → 0 + 同源快照；</li>
     *   <li>REJECTED：规则拒绝（{@code decision.code ≠ 0}）的判定就基于这一次读，视图可同源复用；索引拒绝（4003 / 4022）、
     *       冲突耗尽、建队撞号改用自由读。</li>
     * </ul>
     */
    private Mutated runMutate(long caller, Bind bind, Op op, MutateSpec spec, Deadline deadline) {
        MutateResult res;
        try {
            res = store.mutate(bind, op, sessions, cfg, deadline);
        } catch (DependencyException e) {
            log.error("[team] {}: storage failure player={} team={}: {}", spec.method(), u(caller), u(bind.teamId()), e.toString());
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
                yield snapshotResponse(caller, code, 0, res.snapshot(), deadline);
            }
            case UNCHANGED -> snapshotResponse(caller, TeamTips.OK, 0, res.snapshot(), deadline);
            case REJECTED -> snapshotResponse(caller, res.code(), res.param(),
                    res.decision().code() != TeamTips.OK ? res.snapshot() : null, deadline);
        };
        return new Mutated(response, res);
    }

    /** 记冲突次数；有提交就推送并收回离队者的语音权限（先于回包）。 */
    private void mutateEffects(long caller, String method, MutateResult res) {
        for (int i = 0; i < res.conflicts(); i++) {
            metrics.commitRetry(method);
        }
        if (res.commit() != null) {
            pushes.publish(caller, List.of(res.commit()));
            revokeVoiceAfterCommit(res.commit());
        }
    }

    /** 解散一支闲置到期的队伍，推给全员并收回语音（{@link TeamMaintenance} 调）；回是否解散了。依赖故障照常抛出，下一轮再试。 */
    public boolean disbandIdleTeam(TeamStore.IdleTeam idle, Deadline deadline) {
        CommitResult commit = store.expireIdle(idle, deadline);
        if (commit == null) {
            return false;
        }
        pushes.publish(0, List.of(commit));
        revokeVoiceAfterCommit(commit);
        return true;
    }

    /** 离队/被踢/解散提交落盘后异步撤回 LiveKit 语音权限（投到收尾池，绝不阻塞主请求或放大失败）。 */
    private void revokeVoiceAfterCommit(CommitResult c) {
        if (!voiceIssuer.canRevokeLiveKit()) {
            return;
        }
        long teamId = c.teamId();
        List<Long> left = c.decision().left();
        if (c.decision().record() == null) {
            inBackground("livekit_delete_room", teamId, () -> voiceIssuer.deleteLiveKitRoom(teamId));
        } else if (!left.isEmpty()) {
            inBackground("livekit_remove_participant", teamId, () -> {
                for (long pid : left) {
                    voiceIssuer.revokeLiveKitParticipant(teamId, pid);
                }
            });
        }
    }

    /** 提交成功的回包：调用者在 J/K/L 里时用同一次提交构建视图，否则自由读（service.go:686-697）。 */
    private TeamResponse commitResponse(long caller, CommitResult c, Deadline deadline) {
        if (!TeamViews.commitViewable(c, caller)) {
            return respond(caller, TeamTips.OK, 0, deadline);
        }
        Map<Long, MemberDisplay> dc = c.indexes().get(caller).teamId() != 0
                ? display.load(TeamViews.rosterIds(c.decision().record()), deadline) : TeamViews.noDisplay();
        TeamView view = withVoiceSupport(store.projectMatchView(
                TeamViews.viewFromCommit(c, caller, dc, store.mergedZones()).orElseThrow(), deadline));
        return TeamResponse.newBuilder().setTeam(view).build();
    }

    /** tip + 由 snap 同源构建的调用者视图；snap 为 null 或不可同源构建时改用自由读（service.go:699-708）。 */
    private TeamResponse snapshotResponse(long caller, int code, long param, Snapshot snap, Deadline deadline) {
        Optional<TeamView> view = snapshotView(snap, deadline);
        return response(code, param, view.isPresent() ? view.get() : freeView(caller, deadline));
    }

    /** tip + 调用者自由读视图（失败回包的视图只取调用者自己的一次读；service.go:710-713）。 */
    private TeamResponse respond(long caller, int code, long param, Deadline deadline) {
        return response(code, param, freeView(caller, deadline));
    }

    /** 调用者自由读视图；读失败返回 null（回包不带视图，客户端 3 s 后重拉自愈；service.go:715-723）。 */
    private TeamView freeView(long caller, Deadline deadline) {
        return snapshotView(readFree("view", caller, deadline), deadline).orElse(null);
    }

    /** 展示缓存只在视图里有队伍时加载（service.go:725-734）。 */
    private Optional<TeamView> snapshotView(Snapshot snap, Deadline deadline) {
        if (!TeamViews.snapshotViewable(snap)) {
            return Optional.empty();
        }
        Map<Long, MemberDisplay> dc = snap.playerTeamId() != 0
                ? display.load(TeamViews.rosterIds(snap.record()), deadline) : TeamViews.noDisplay();
        return TeamViews.viewFromSnapshot(snap, dc, store.mergedZones())
                .map(view -> withVoiceSupport(store.projectMatchView(view, deadline)));
    }

    private TeamView withVoiceSupport(TeamView view) {
        if (view == null || !voiceIssuer.isSupported()) {
            return view;
        }
        return view.toBuilder().setVoiceSupported(true).build();
    }

    /** 读一个玩家此刻的索引与队伍；读失败记日志，回 null。 */
    private Snapshot readFree(String method, long playerId, Deadline deadline) {
        try {
            return store.readFree(playerId, deadline);
        } catch (DependencyException e) {
            log.error("[team] {}: reading the team failed player={}: {}", method, u(playerId), e.toString());
            return null;
        }
    }

    /** 查单个玩家 home zone（service.go:766-783）：查询失败 → 4030；没有或为 0 → 4019。 */
    private Zone homeZoneOf(long playerId, Deadline deadline) {
        Map<Long, Integer> zones;
        try {
            zones = homeZones.homeZones(List.of(playerId), deadline);
        } catch (RuntimeException e) {
            log.error("[team] reading the home zone failed player={}: {}", u(playerId), e.toString());
            return new Zone(0, TeamTips.INTERNAL);
        }
        Integer zone = zones == null ? null : zones.get(playerId);
        if (zone == null || zone == 0) {
            log.info("[team] player has no home zone player={}", u(playerId));
            return new Zone(0, TeamTips.HOME_ZONE_UNKNOWN);
        }
        return new Zone(zone, TeamTips.OK);
    }

    /** service.go:785-797：发号器出错或返回 0 都是故障，不许用 0 顶替。 */
    private long newTeamId() {
        long id = teamIds.getAsLong();
        if (id == 0) {
            throw new IllegalStateException("team id allocator returned 0");
        }
        return id;
    }

    /** 删调用者反查表里 teamId 的项（按刚读到的到期时刻核对）；失败只记日志（service.go:799-814）。 */
    private void pruneOwnInvite(long caller, long teamId, Deadline deadline) {
        InviteList list;
        try {
            list = store.listInvites(caller, deadline);
        } catch (DependencyException e) {
            log.error("[team] removing an invite index: read failed player={} team={}: {}", u(caller), u(teamId), e.toString());
            return;
        }
        for (InviteIndexEntry entry : list.entries()) {
            if (entry.teamId() != teamId) {
                continue;
            }
            try {
                store.pruneInvite(caller, teamId, entry.score(), deadline);
            } catch (DependencyException e) {
                log.error("[team] removing an invite index failed player={} team={}: {}", u(caller), u(teamId), e.toString());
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

    static TipInfoMessage tipOf(int code, long param) {
        return TeamTips.message(code, param);
    }

    private static String u(long id) {
        return Long.toUnsignedString(id);
    }

    private static List<String> us(List<Long> ids) {
        return ids.stream().map(Long::toUnsignedString).toList();
    }
}
