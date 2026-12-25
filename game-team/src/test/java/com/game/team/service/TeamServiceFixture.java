package com.game.team.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.proto.ClientCall;
import com.game.api.proto.ClientReply;
import com.game.api.proto.SessionContext;
import com.game.api.proto.TeamTicketsRequest;
import com.game.common.deadline.Deadline;
import com.game.contract.MessageIdRegistry;
import com.game.discovery.presence.PlayerPushes;
import com.game.proto.MessageContent;
import com.game.proto.team.ApplyJoinTeamRequest;
import com.game.proto.team.CreateTeamRequest;
import com.game.proto.team.DisbandTeamRequest;
import com.game.proto.team.GetMyTeamRequest;
import com.game.proto.team.HandleApplicationRequest;
import com.game.proto.team.InviteToTeamRequest;
import com.game.proto.team.KickMemberRequest;
import com.game.proto.team.LeaveTeamRequest;
import com.game.proto.team.ListMyInvitesRequest;
import com.game.proto.team.ListMyInvitesResponse;
import com.game.proto.team.RespondInviteRequest;
import com.game.proto.team.StartTeamMatchRequest;
import com.game.proto.team.TeamChangeReason;
import com.game.proto.team.TeamEventS2C;
import com.game.proto.team.TeamInviteS2C;
import com.game.proto.team.TeamResponse;
import com.game.proto.team.TeamSnapshotS2C;
import com.game.proto.team.TransferLeaderRequest;
import com.game.team.dispatch.TeamDispatcher;
import com.game.team.match.FakeMatchTeamService;
import com.game.team.match.MatchTeamBattle;
import com.game.team.metrics.TeamMetrics;
import com.game.team.presence.SessionReads;
import com.game.team.proto.TeamRecord;
import com.game.team.push.TeamPushes;
import com.game.team.rules.RuleConfig;
import com.game.team.rules.SessionState;
import com.game.team.rules.TeamRankedRules;
import com.game.team.store.TeamStore;
import com.game.team.store.TeamTestDb;
import com.game.team.store.TeamTestDb.TestDb;
import com.game.team.view.MemberDisplay;
import com.game.team.voice.TeamVoiceIssuer;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * 服务层用例的夹具：存储是真的 SQL 权威（内存库 {@link TeamTestDb}），game-match 是 {@link FakeMatchTeamService}（经真的 {@link MatchTeamBattle}
 * 适配），会话、展示资料、home zone、发号与推送是可编程的替身。
 *
 * <ul>
 *   <li>推送与 {@code team-match-end} 执行器是同步的：RPC 返回时推送和收尾都已做完，断言是确定的；</li>
 *   <li>并发时序插在两处都不持锁的地方：{@link #afterRead}（名册写预读之后、进事务之前）与替身匹配的 {@code afterCheckPassed}（预检与加锁之间）；</li>
 *   <li>开战锁只凭匹配落库的终局清：替身的 gather 缺省不落终局，{@link #gatherEnds} / {@link #terminal} 把它写进库。</li>
 * </ul>
 */
final class TeamServiceFixture {

    static final int ZONE = 1;
    /** 替身 game-match 开放的副本（5 人）。 */
    static final int CONFIG = 1;
    /** 替身 game-match 回的开战锁时长（秒）。 */
    static final int LOCK_SECONDS = 83;
    static final MessageIdRegistry REGISTRY = MessageIdRegistry.loadFromClasspath();
    static final int SNAPSHOT = REGISTRY.requireId(TeamMethods.SERVICE, TeamMethods.NOTIFY_TEAM_SNAPSHOT);
    static final int INVITE = REGISTRY.requireId(TeamMethods.SERVICE, TeamMethods.NOTIFY_TEAM_INVITE);
    static final int EVENT = REGISTRY.requireId(TeamMethods.SERVICE, TeamMethods.NOTIFY_TEAM_EVENT);

    /** 一条记录下来的推送（消息体已按消息号解析）。 */
    record Pushed(long playerId, int messageId, Message message) {

        TeamSnapshotS2C snapshot() {
            assertThat(messageId).isEqualTo(SNAPSHOT);
            return (TeamSnapshotS2C) message;
        }

        TeamEventS2C event() {
            assertThat(messageId).isEqualTo(EVENT);
            return (TeamEventS2C) message;
        }

        TeamInviteS2C invite() {
            assertThat(messageId).isEqualTo(INVITE);
            return (TeamInviteS2C) message;
        }
    }

    record SceneSignal(long playerId, boolean follow) {
    }

    @FunctionalInterface
    interface ConnectHook {
        void run() throws SQLException;
    }

    final TestDb db;
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final TeamMetrics metrics = new TeamMetrics(meters, false);
    final FakeMatchTeamService match = new FakeMatchTeamService().open(CONFIG, 5);
    final TeamStore store;
    /** 断言用的读：不经过 {@link #beforeConnect}。 */
    private final TeamStore observer;
    final TeamService service;
    final TeamDispatcher dispatcher;

    /** 业务代码每次取连接之前；抛出来就是连不上库。 */
    volatile ConnectHook beforeConnect = () -> {
    };
    /** 名册写每一轮预读之后、进事务之前。 */
    volatile Runnable afterRead = () -> {
    };
    /** 会话四态（没登记的 ABSENT）；{@link #sessionOverride} 非 null 时整体接管。 */
    final Map<Long, SessionState> states = new ConcurrentHashMap<>();
    volatile Function<Collection<Long>, Map<Long, SessionState>> sessionOverride;
    volatile RuntimeException onlineCheckError;
    /** home zone 预读（缺项 = 4019）；{@link #zoneError} 非 null 时查询失败（4030）。 */
    final Map<Long, Integer> zones = new ConcurrentHashMap<>();
    volatile RuntimeException zoneError;
    volatile RuntimeException idError;
    /** true = {@code team-match-end} 执行器已满。 */
    volatile boolean rejectBackground;

    final List<SceneSignal> sceneSignals = Collections.synchronizedList(new ArrayList<>());
    private final List<Pushed> pushes = Collections.synchronizedList(new ArrayList<>());
    private final AtomicLong nextPlayer = new AtomicLong(1_000);
    private final AtomicLong nextTeam = new AtomicLong(5_000);
    private final AtomicLong nextBattle = new AtomicLong(9_000);

    TeamServiceFixture() {
        this(TeamVoiceIssuer.DISABLED);
    }

    TeamServiceFixture(TeamVoiceIssuer voice) {
        try {
            db = TeamTestDb.createDb(0);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        store = new TeamStore(new DelegatingDataSource(db.normal()) {
            @Override
            public Connection getConnection() throws SQLException {
                beforeConnect.run();
                return super.getConnection();
            }
        }, RuleConfig.DEFAULT::zones);
        observer = new TeamStore(db.normal(), RuleConfig.DEFAULT::zones);
        SessionReads sessions = new SessionReads() {
            @Override
            public Map<Long, SessionState> load(Collection<Long> members, Deadline deadline) {
                afterRead.run();
                Function<Collection<Long>, Map<Long, SessionState>> override = sessionOverride;
                if (override != null) {
                    return override.apply(members);
                }
                Map<Long, SessionState> out = new LinkedHashMap<>();
                for (long pid : members) {
                    out.put(pid, states.getOrDefault(pid, SessionState.ABSENT));
                }
                return out;
            }

            @Override
            public boolean isOnline(long playerId, Deadline deadline) {
                throwIfSet(onlineCheckError);
                return states.get(playerId) == SessionState.ONLINE;
            }
        };
        TeamPushes teamPushes = new TeamPushes(store, this::display, this::push, Runnable::run, metrics, Duration.ofSeconds(10),
                new TeamPushes.MessageIds(SNAPSHOT, INVITE, EVENT),
                (pid, follow, deadline) -> sceneSignals.add(new SceneSignal(pid, follow)));
        match.lockTtlSeconds = LOCK_SECONDS;
        match.zone = ZONE;
        service = new TeamService(store, sessions, this::display, (ids, deadline) -> {
            throwIfSet(zoneError);
            Map<Long, Integer> out = new LinkedHashMap<>(zones);
            out.keySet().retainAll(ids);
            return out;
        }, () -> {
            throwIfSet(idError);
            return nextTeam.incrementAndGet();
        }, new MatchTeamBattle(match), this::runBackground, teamPushes, metrics, TeamTestDb.RULES, TeamRankedRules.defaults(), voice);
        dispatcher = new TeamDispatcher(REGISTRY, service, Runnable::run, metrics, 10_000);
    }

    private static void throwIfSet(RuntimeException error) {
        if (error != null) {
            throw error;
        }
    }

    private void runBackground(Runnable task) {
        if (rejectBackground) {
            throw new RejectedExecutionException("team-match-end is full");
        }
        task.run();
    }

    /** 展示缓存：在线 = 会话 ONLINE；资料是固定的假值。 */
    private Map<Long, MemberDisplay> display(Collection<Long> ids, Deadline deadline) {
        Map<Long, MemberDisplay> out = new LinkedHashMap<>();
        for (Long id : ids) {
            if (id != null && id != 0) {
                out.put(id, new MemberDisplay(states.get(id) == SessionState.ONLINE, false, 10, 2, "p" + id, "", 1));
            }
        }
        return out;
    }

    private CompletionStage<PlayerPushes.Outcome> push(long playerId, MessageContent content) {
        int id = content.getMessageId();
        Message msg;
        try {
            if (id == SNAPSHOT) {
                msg = TeamSnapshotS2C.parseFrom(content.getSerializedMessage());
            } else if (id == INVITE) {
                msg = TeamInviteS2C.parseFrom(content.getSerializedMessage());
            } else if (id == EVENT) {
                msg = TeamEventS2C.parseFrom(content.getSerializedMessage());
            } else {
                throw new AssertionError("未知推送号 " + id);
            }
        } catch (InvalidProtocolBufferException e) {
            throw new AssertionError(e);
        }
        pushes.add(new Pushed(playerId, id, msg));
        return CompletableFuture.completedFuture(states.get(playerId) == SessionState.ONLINE
                ? PlayerPushes.Outcome.SENT : PlayerPushes.Outcome.OFFLINE);
    }

    // ---------------------------------------------------------------- 角色与队伍

    /** 建一个新角色：{@link #ZONE} 区、会话在线。 */
    long player() {
        long id = nextPlayer.incrementAndGet();
        try {
            TeamTestDb.seedPlayers(db.raw(), id);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
        states.put(id, SessionState.ONLINE);
        zones.put(id, ZONE);
        return id;
    }

    static SessionContext actor(long pid) {
        return TeamTestDb.actor(pid);
    }

    static String requestId() {
        return UUID.randomUUID().toString();
    }

    static Deadline deadline() {
        return Deadline.after(10_000);
    }

    /**
     * 一支 n 人的队伍：第一个人建队当队长，其余按顺序申请入队（join_seq 1..n），全员在线。建完清空推送记录。
     *
     * @return {@code [team_id, 队长, 队员…]}
     */
    long[] team(int n) {
        long[] out = new long[n + 1];
        for (int i = 1; i <= n; i++) {
            out[i] = player();
        }
        out[0] = create(out[1]);
        for (int i = 2; i <= n; i++) {
            join(out[1], out[0], out[i]);
        }
        takePushes();
        sceneSignals.clear();
        return out;
    }

    /** 建队并要求成功；返回队伍号。 */
    long create(long leader) {
        TeamResponse resp = createTeam(leader);
        assertThat(resp.hasErrorMessage()).as("create: %s", resp).isFalse();
        assertThat(resp.getTeam().getTeamId()).isNotZero();
        return resp.getTeam().getTeamId();
    }

    /** 走真实路径入队：申请 → 队长同意。 */
    void join(long leader, long tid, long pid) {
        assertThat(apply(pid, leader).hasErrorMessage()).isFalse();
        TeamResponse resp = handle(leader, pid, true, tid);
        assertThat(resp.hasErrorMessage()).as("approve: %s", resp).isFalse();
    }

    // ---------------------------------------------------------------- RPC（每次调用一个新请求号）

    TeamResponse createTeam(long caller) {
        return service.createTeam(actor(caller), CreateTeamRequest.newBuilder().setRequestId(requestId()).build(), deadline());
    }

    TeamResponse apply(long applicant, long target) {
        return service.applyJoinTeam(actor(applicant), ApplyJoinTeamRequest.newBuilder().setTargetPlayerId(target)
                .setRequestId(requestId()).build(), deadline());
    }

    TeamResponse handle(long caller, long applicant, boolean approve, long tid) {
        return service.handleApplication(actor(caller), HandleApplicationRequest.newBuilder().setApplicantId(applicant)
                .setApprove(approve).setExpectedTeamId(tid).setRequestId(requestId()).build(), deadline());
    }

    TeamResponse invite(long caller, long target, long tid) {
        return service.inviteToTeam(actor(caller), InviteToTeamRequest.newBuilder().setTargetPlayerId(target)
                .setExpectedTeamId(tid).setRequestId(requestId()).build(), deadline());
    }

    TeamResponse respond(long caller, long tid, boolean accept) {
        return service.respondInvite(actor(caller), RespondInviteRequest.newBuilder().setTeamId(tid).setAccept(accept)
                .setRequestId(requestId()).build(), deadline());
    }

    TeamResponse leave(long caller, long tid) {
        return service.leaveTeam(actor(caller), LeaveTeamRequest.newBuilder().setExpectedTeamId(tid)
                .setRequestId(requestId()).build(), deadline());
    }

    TeamResponse kick(long caller, long target, long tid) {
        return kick(caller, target, tid, deadline());
    }

    TeamResponse kick(long caller, long target, long tid, Deadline deadline) {
        return service.kickMember(actor(caller), KickMemberRequest.newBuilder().setTargetPlayerId(target)
                .setExpectedTeamId(tid).setRequestId(requestId()).build(), deadline);
    }

    TeamResponse transfer(long caller, long target, long tid) {
        return service.transferLeader(actor(caller), TransferLeaderRequest.newBuilder().setTargetPlayerId(target)
                .setExpectedTeamId(tid).setRequestId(requestId()).build(), deadline());
    }

    TeamResponse disband(long caller, long tid) {
        return service.disbandTeam(actor(caller), DisbandTeamRequest.newBuilder().setExpectedTeamId(tid)
                .setRequestId(requestId()).build(), deadline());
    }

    TeamResponse get(long caller, GetMyTeamRequest request) {
        return service.getMyTeam(actor(caller), request, deadline());
    }

    ListMyInvitesResponse listInvites(long caller) {
        return service.listMyInvites(actor(caller), ListMyInvitesRequest.getDefaultInstance(), deadline());
    }

    /** 副本 {@link #CONFIG} 的整队开战请求，带一个新请求号。 */
    static StartTeamMatchRequest.Builder startRequest(long tid) {
        return StartTeamMatchRequest.newBuilder().setBattleConfigId(CONFIG).setExpectedTeamId(tid).setRequestId(requestId());
    }

    TeamResponse start(long caller, long tid) {
        return start(caller, startRequest(tid).build());
    }

    TeamResponse start(long caller, StartTeamMatchRequest request) {
        return service.startTeamMatch(actor(caller), request, deadline());
    }

    ClientReply dispatch(int messageId, SessionContext session, ByteString body) {
        ClientCall.Builder call = ClientCall.newBuilder().setMessageId(messageId).setBody(body);
        if (session != null) {
            call.setSession(session);
        }
        return dispatcher.dispatch(call.build()).join();
    }

    // ---------------------------------------------------------------- 匹配的终局

    /** 之后每次 gather：匹配先把终局落库（4 已建房 / 5 已中止），再回话。 */
    void gatherEnds(int formationState) {
        match.gatherReply = request -> {
            terminal(formationState);
            return FakeMatchTeamService.done(FakeMatchTeamService.gathered(formationState == 4, 1));
        };
    }

    /** 匹配把最近一次建票的那一局落成终局（4 已建房 / 5 已中止）；返回战斗号。 */
    long terminal(int formationState) {
        TeamTicketsRequest t = match.tickets.getLast().request();
        long battle = nextBattle.incrementAndGet();
        TeamTestDb.endFormation(db, actor(t.getInitiatorPlayerId()), t.getRequestId(), t.getClientRequest().toByteArray(), battle,
                formationState);
        return battle;
    }

    // ---------------------------------------------------------------- 观察

    /** 队伍记录；没有或已解散为 null。 */
    TeamRecord record(long tid) {
        return observer.read(0, tid, deadline()).record();
    }

    long versionOf(long tid) {
        return observer.read(0, tid, deadline()).version();
    }

    long epochOf(long pid) {
        return observer.readFree(pid, deadline()).playerEpoch();
    }

    /** 玩家此刻所在的队伍（0 = 无队）。 */
    long teamOf(long pid) {
        return observer.readFree(pid, deadline()).playerTeamId();
    }

    /** 数据库时钟（毫秒）。 */
    long nowMs() {
        return observer.read(0, 0, deadline()).nowMs();
    }

    /** 名册、邀请、申请与开战占用的全部行，用来断言「什么都没写」。不含请求回执：每个写请求都会留一条。 */
    List<String> rows() {
        List<String> out = new ArrayList<>();
        try (Connection c = db.raw().getConnection(); Statement s = c.createStatement()) {
            for (String table : List.of("team_authority", "team_member_authority", "team_invite_authority",
                    "team_application_authority", "team_launch", "team_launch_role")) {
                try (ResultSet r = s.executeQuery("SELECT * FROM " + table + " ORDER BY 1,2")) {
                    int columns = r.getMetaData().getColumnCount();
                    while (r.next()) {
                        StringBuilder row = new StringBuilder(table);
                        for (int i = 1; i <= columns; i++) {
                            boolean binary = r.getMetaData().getColumnTypeName(i).contains("BINARY");
                            row.append('|').append(binary ? Arrays.toString(r.getBytes(i)) : r.getString(i));
                        }
                        out.add(row.toString());
                    }
                }
            }
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
        return out;
    }

    List<Pushed> takePushes() {
        synchronized (pushes) {
            List<Pushed> out = new ArrayList<>(pushes);
            pushes.clear();
            return out;
        }
    }

    /** 取出指定原因的快照推送：接收者 → 推送内容（同一原因不应重复推给同一人）。 */
    static Map<Long, TeamSnapshotS2C> byReason(List<Pushed> pushes, TeamChangeReason reason) {
        Map<Long, TeamSnapshotS2C> out = new LinkedHashMap<>();
        for (Pushed p : pushes) {
            if (p.messageId() != SNAPSHOT || p.snapshot().getReason() != reason) {
                continue;
            }
            assertThat(out.put(p.playerId(), p.snapshot())).as("原因 %s 重复推给 %s", reason, p.playerId()).isNull();
        }
        return out;
    }

    double matches(String outcome) {
        return counter("game.team.matches", "outcome", outcome);
    }

    /** 全部结局之和：一局恰好计一次。 */
    double matchesTotal() {
        return meters.find("game.team.matches").counters().stream().mapToDouble(Counter::count).sum();
    }

    double commitRetries(String method) {
        return counter("game.team.commit.retries", "op", method);
    }

    double counter(String name, String tag, String value) {
        return meters.get(name).tag(tag, value).counter().count();
    }
}
