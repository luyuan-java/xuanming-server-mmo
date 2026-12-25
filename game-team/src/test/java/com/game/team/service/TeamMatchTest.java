package com.game.team.service;

import static com.game.team.match.FakeMatchTeamService.broken;
import static com.game.team.match.FakeMatchTeamService.done;
import static com.game.team.match.FakeMatchTeamService.gathered;
import static com.game.team.match.FakeMatchTeamService.rejected;
import static com.game.team.service.TeamServiceFixture.CONFIG;
import static com.game.team.service.TeamServiceFixture.LOCK_SECONDS;
import static com.game.team.service.TeamServiceFixture.ZONE;
import static com.game.team.service.TeamServiceFixture.actor;
import static com.game.team.service.TeamServiceFixture.byReason;
import static com.game.team.service.TeamServiceFixture.startRequest;
import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.proto.TeamGatherReply;
import com.game.api.proto.TeamGatherRequest;
import com.game.api.proto.TeamMatchCheckReply;
import com.game.api.proto.TeamMatchCheckRequest;
import com.game.api.proto.TeamMatchCheckResult;
import com.game.api.proto.TeamTicketsRequest;
import com.game.common.deadline.Deadline;
import com.game.proto.team.StartTeamMatchRequest;
import com.game.proto.team.TeamChangeReason;
import com.game.proto.team.TeamMatchState;
import com.game.proto.team.TeamResponse;
import com.game.proto.team.TeamSnapshotS2C;
import com.game.team.match.FakeMatchTeamService.Call;
import com.game.team.match.MatchTeamBattle;
import com.game.team.proto.TeamRecord;
import com.game.team.rules.SessionState;
import com.game.team.rules.TeamRules;
import com.game.team.rules.TeamTips;
import com.game.team.service.TeamServiceFixture.Pushed;
import com.game.team.store.EndMatchResult;
import com.game.team.store.EndMatchStop;
import com.game.team.store.TeamStore;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 整队开战（StartTeamMatch，211）从预检到清锁的服务层用例（match-spec §7.6；基线 {@code go/match/internal/team/team_battle_test.go}）。
 * 同一请求号的重放、排队与过户见 {@link TeamDurableIntentTest}；开战锁的纯规则见 {@code TeamMatchLockRulesTest}。
 */
class TeamMatchTest {

    private TeamServiceFixture fx;

    @BeforeEach
    void fresh() {
        fx = new TeamServiceFixture();
    }

    private static void requireTip(TeamResponse resp, int code, long param) {
        assertThat(resp.getErrorMessage().getId()).as("resp=%s", resp).isEqualTo(code);
        assertThat(resp.getErrorMessage().getParametersList()).as("parameters 只放十进制 player_id")
                .isEqualTo(param == 0 ? List.of() : List.of(Long.toString(param)));
    }

    private static void requireOk(TeamResponse resp) {
        assertThat(resp.hasErrorMessage()).as("resp=%s", resp).isFalse();
    }

    // ================================================================ 加锁之前的拒绝

    private record Rejection(String name, int caller, BiConsumer<TeamServiceFixture, long[]> setup, int code, int param,
                             int checks, String outcome) {
    }

    @Test
    void 加锁之前就拒绝_回包带调用者当前视图_不写不建票不推送() {
        List<Rejection> cases = List.of(
                new Rejection("非队长", 2, (f, t) -> {
                }, TeamTips.NOT_LEADER, 0, 0, "rejected"),
                new Rejection("副本未开放组队", 1, (f, t) -> f.match.sizes.clear(), TeamTips.DUNGEON_NOT_OPEN, 0, 1, "rejected"),
                new Rejection("人数超过副本上限", 1, (f, t) -> f.match.open(CONFIG, 2), TeamTips.SIZE_EXCEEDED, 0, 1, "rejected"),
                new Rejection("队员离线", 1, (f, t) -> f.match.offline.add(t[3]), TeamTips.MEMBER_OFFLINE, 3, 1, "rejected"),
                new Rejection("队员在战斗中", 1, (f, t) -> f.match.inBattle.add(t[2]), TeamTips.MEMBER_IN_BATTLE, 2, 1, "rejected"),
                new Rejection("队员没有位置或已有在途票据", 1, (f, t) -> f.match.notReady.add(t[3]), TeamTips.MEMBER_NOT_READY, 3, 1,
                        "rejected"),
                new Rejection("game-match 回内部故障", 1, (f, t) -> f.match.checkReply =
                        r -> done(rejected(TeamMatchCheckResult.TEAM_MATCH_CHECK_INTERNAL, 0)), TeamTips.INTERNAL, 0, 1, "internal"),
                new Rejection("game-match 调不通", 1, (f, t) -> f.match.checkReply = r -> broken("connection refused"),
                        TeamTips.INTERNAL, 0, 1, "internal"),
                new Rejection("应答全默认值绝不读成通过", 1, (f, t) -> f.match.checkReply =
                        r -> done(TeamMatchCheckReply.getDefaultInstance()), TeamTips.INTERNAL, 0, 1, "internal"),
                new Rejection("通过但开战锁时长超过契约上限", 1, (f, t) -> f.match.lockTtlSeconds = MatchTeamBattle.MAX_LOCK_TTL_SECONDS + 1,
                        TeamTips.INTERNAL, 0, 1, "internal"));
        for (Rejection c : cases) {
            fresh();
            long[] t = fx.team(3);
            long tid = t[0];
            long caller = t[c.caller()];
            c.setup().accept(fx, t);
            List<String> before = fx.rows();

            TeamResponse resp = fx.start(caller, tid);

            requireTip(resp, c.code(), c.param() == 0 ? 0 : t[c.param()]);
            assertThat(resp.getTeam().getTeamId()).as(c.name()).isEqualTo(tid);
            assertThat(resp.getTeam().getMatchState()).as(c.name()).isEqualTo(TeamMatchState.TEAM_MATCH_STATE_IDLE);
            assertThat(resp.getTeam().getVersion()).as(c.name()).isEqualTo(fx.versionOf(tid));
            assertThat(resp.getTeam().getMembershipEpoch()).as(c.name()).isEqualTo(fx.epochOf(caller));
            assertThat(fx.rows()).as("%s：什么都没写", c.name()).isEqualTo(before);
            assertThat(fx.match.checks).as(c.name()).hasSize(c.checks());
            assertThat(fx.match.tickets).as(c.name()).isEmpty();
            assertThat(fx.match.gathers).as(c.name()).isEmpty();
            assertThat(fx.takePushes()).as(c.name()).isEmpty();
            assertThat(fx.matches(c.outcome())).as("%s：outcome=%s", c.name(), c.outcome()).isEqualTo(1);
            assertThat(fx.matchesTotal()).as(c.name()).isEqualTo(1);
        }
    }

    @Test
    void 期望的队伍号不对_回4013与当前视图() {
        long[] t = fx.team(2);

        TeamResponse resp = fx.start(t[1], t[0] + 1);

        requireTip(resp, TeamTips.NO_TEAM, 0);
        assertThat(resp.getTeam().getTeamId()).isEqualTo(t[0]);
        assertThat(fx.match.checks).isEmpty();
        assertThat(fx.matches("rejected")).isEqualTo(1);
    }

    @Test
    void 预检超出请求预算_回4030不带视图_不写() {
        long[] t = fx.team(2);
        fx.match.checkReply = r -> new CompletableFuture<>(); // game-match 一直不应答
        List<String> before = fx.rows();
        // 预算给 1.5 s：等的是「到截止才放弃」，太短的话慢机器上预检之前的几步就可能把它用完
        Deadline budget = Deadline.after(1500);

        TeamResponse resp = fx.service.startTeamMatch(actor(t[1]), startRequest(t[0]).build(), budget);

        assertThat(budget.expired()).as("等到了请求截止才放弃").isTrue();
        requireTip(resp, TeamTips.INTERNAL, 0);
        assertThat(resp.hasTeam()).as("预算用完，读不了库").isFalse();
        Call<?> call = fx.match.checks.get(0);
        assertThat(call.budget()).as("这一跳的超时随调用带给 game-match 作预算").isBetween(1L, 1500L);
        assertThat(call.timeoutMs()).as("每跳超时 = min(3 s, 剩余预算)").isEqualTo(call.budget());
        assertThat(fx.rows()).isEqualTo(before);
        assertThat(fx.matches("internal")).isEqualTo(1);
    }

    @Test
    void 惰性转让有提交时整轮重来_新队长照常往下走() {
        long[] t = fx.team(3);
        fx.match.sizes.clear();
        long ver = fx.versionOf(t[0]);
        fx.states.put(t[1], SessionState.ABSENT); // 队长登出：第一轮先转让给 t[2]，第二轮 t[2] 就是队长

        TeamResponse resp = fx.start(t[2], t[0]);

        requireTip(resp, TeamTips.DUNGEON_NOT_OPEN, 0);
        assertThat(resp.getTeam().getLeaderId()).isEqualTo(t[2]);
        assertThat(fx.versionOf(t[0])).isEqualTo(ver + 1);
        assertThat(byReason(fx.takePushes(), TeamChangeReason.TEAM_CHANGE_REASON_LEADER_OFFLINE_TRANSFERRED).keySet())
                .containsExactlyInAnyOrder(t[1], t[3]);
    }

    @Test
    void 每轮刷新都有提交_三轮用尽回4029() {
        long[] t = fx.team(3);
        long ver = fx.versionOf(t[0]);
        // 每轮的会话里当前队长都「刚登出」：每轮都惰性转让一次
        AtomicInteger rounds = new AtomicInteger();
        List<Long> leaders = List.of(t[1], t[2], t[1]);
        fx.sessionOverride = members -> {
            long absent = leaders.get(Math.min(rounds.getAndIncrement(), 2));
            return Map.of(t[1], absent == t[1] ? SessionState.ABSENT : SessionState.ONLINE,
                    t[2], absent == t[2] ? SessionState.ABSENT : SessionState.ONLINE, t[3], SessionState.ONLINE);
        };

        TeamResponse resp = fx.start(t[2], t[0]);

        requireTip(resp, TeamTips.STATE_CHANGED, 0);
        assertThat(resp.getTeam().getTeamId()).isEqualTo(t[0]);
        assertThat(rounds).hasValue(TeamService.MATCH_START_ROUNDS);
        assertThat(fx.versionOf(t[0])).isEqualTo(ver + 3);
        assertThat(fx.matches("rejected")).isEqualTo(1);
        assertThat(fx.match.checks).isEmpty();
    }

    // ================================================================ 受理：名单、票号、锁字段、预算；终局落库后清锁并推结果

    @Test
    void 开战受理_名单队长在前再按入队序_票号由请求号推出_匹配落终局后清锁并推全员() {
        for (boolean built : new boolean[] {true, false}) {
            fresh();
            long[] t = fx.team(3);
            long tid = t[0];
            // 队长转给第二个入队的 t[2]：名单应为 [t2, t1, t3]
            requireOk(fx.transfer(t[1], t[2], tid));
            fx.takePushes();
            long ver0 = fx.versionOf(tid);
            List<Long> roster = List.of(t[2], t[1], t[3]);
            AtomicReference<TeamRecord> duringGather = new AtomicReference<>();
            fx.match.gatherReply = r -> {
                duringGather.set(fx.record(tid));
                fx.terminal(built ? 4 : 5);
                return done(gathered(built, 7001));
            };
            StartTeamMatchRequest request = startRequest(tid).build();
            long before = fx.nowMs();

            TeamResponse resp = fx.start(t[2], request);

            long after = fx.nowMs();
            requireOk(resp);
            assertThat(resp.getTeam().getMatchState()).as("回包 = 加锁提交的视图").isEqualTo(TeamMatchState.TEAM_MATCH_STATE_STARTING);
            assertThat(resp.getTeam().getVersion()).isEqualTo(ver0 + 1);

            assertThat(fx.match.checks).hasSize(1);
            Call<TeamMatchCheckRequest> check = fx.match.checks.get(0);
            assertThat(check.request().getRosterList()).as("队长在前再按 join_seq").isEqualTo(roster);
            assertThat(check.request().getBattleConfigId()).isEqualTo(CONFIG);
            assertThat(check.budget()).as("带给 game-match 的预算 = 这一跳的超时，不是整请求的剩余预算")
                    .isBetween(1L, MatchTeamBattle.HOP_TIMEOUT_MS);
            assertThat(check.timeoutMs()).isEqualTo(check.budget());

            assertThat(fx.match.tickets).hasSize(1);
            Call<TeamTicketsRequest> tickets = fx.match.tickets.get(0);
            assertThat(tickets.request().getRosterList()).isEqualTo(roster);
            assertThat(tickets.request().getTeamId()).isEqualTo(tid);
            assertThat(tickets.request().getBattleConfigId()).isEqualTo(CONFIG);
            assertThat(tickets.request().getZonesMap()).isEqualTo(Map.of(t[1], ZONE, t[2], ZONE, t[3], ZONE));
            Map<Long, String> ticketIds = tickets.request().getTicketIdsMap();
            assertThat(ticketIds).isEqualTo(Map.of(t[1], TeamStore.ticketId(request.getRequestId(), t[1]),
                    t[2], TeamStore.ticketId(request.getRequestId(), t[2]), t[3], TeamStore.ticketId(request.getRequestId(), t[3])));
            assertThat(tickets.request().getClientRequest()).isEqualTo(request.toByteString());
            assertThat(tickets.request().getLaunchOriginal()).isNotEmpty();
            assertThat(tickets.timeoutMs()).as("game-match 的截止不晚于本端这一跳放弃的时刻").isEqualTo(tickets.budget());

            assertThat(fx.match.gathers).hasSize(1);
            Call<TeamGatherRequest> gather = fx.match.gathers.get(0);
            assertThat(gather.request().getRosterList()).isEqualTo(roster);
            assertThat(gather.request().getTicketIdsMap()).as("gather 用建票的那一批票号").isEqualTo(ticketIds);
            assertThat(gather.request().getTeamId()).isEqualTo(tid);
            assertThat(gather.request().getBattleConfigId()).isEqualTo(CONFIG);
            assertThat(gather.timeoutMs()).as("长挂调用的超时 = 开战锁时长").isEqualTo(LOCK_SECONDS * 1000L);
            assertThat(gather.budgetMs()).as("gather 不受请求预算约束").isNull();

            TeamRecord locked = duringGather.get();
            assertThat(locked.getMatchLockToken()).isNotEmpty();
            assertThat(locked.getMatchLockRosterList()).isEqualTo(roster);
            assertThat(TeamRules.memberIds(locked)).containsExactlyInAnyOrderElementsOf(roster);
            assertThat(locked.getMatchLockExpireAtMs() - LOCK_SECONDS * 1000L).as("锁截止 = 本轮读到的库时钟 + 时长")
                    .isBetween(before, after);

            TeamRecord end = fx.record(tid);
            assertThat(end.getMatchLockToken()).isEmpty();
            assertThat(end.getMatchLockRosterList()).isEmpty();
            assertThat(end.getMatchLockExpireAtMs()).isZero();
            assertThat(end.getLaunchRequestId()).isEmpty();
            assertThat(fx.versionOf(tid)).as("加锁一次 + 清锁一次").isEqualTo(ver0 + 2);

            List<Pushed> pushes = fx.takePushes();
            Map<Long, TeamSnapshotS2C> started = byReason(pushes, TeamChangeReason.TEAM_CHANGE_REASON_MATCH_STARTED);
            assertThat(started.keySet()).as("发起人看回包，其余队员收 MATCH_STARTED").containsExactlyInAnyOrder(t[1], t[3]);
            for (TeamSnapshotS2C s : started.values()) {
                assertThat(s.getTeam().getMatchState()).isEqualTo(TeamMatchState.TEAM_MATCH_STATE_STARTING);
                assertThat(s.getTeam().getVersion()).isEqualTo(ver0 + 1);
                assertThat(s.getActorId()).isEqualTo(t[2]);
            }
            Map<Long, TeamSnapshotS2C> ended = byReason(pushes, built ? TeamChangeReason.TEAM_CHANGE_REASON_MATCH_ENDED
                    : TeamChangeReason.TEAM_CHANGE_REASON_MATCH_FAILED);
            assertThat(ended.keySet()).as("结果推全员（含发起人）").containsExactlyInAnyOrderElementsOf(roster);
            for (TeamSnapshotS2C s : ended.values()) {
                assertThat(s.getTeam().getMatchState()).isEqualTo(TeamMatchState.TEAM_MATCH_STATE_IDLE);
                assertThat(s.getTeam().getVersion()).isEqualTo(ver0 + 2);
                assertThat(s.hasTip()).isFalse();
                assertThat(s.getActorId()).isZero();
            }
            assertThat(pushes).hasSize(started.size() + ended.size());
            assertThat(fx.matches(built ? "success" : "gather_failed")).isEqualTo(1);
            assertThat(fx.matchesTotal()).isEqualTo(1);
        }
    }

    @Test
    void gather还没结束时211已经回了STARTING_结果到达后才清锁() {
        long[] t = fx.team(2);
        long tid = t[0];
        CompletableFuture<TeamGatherReply> pending = new CompletableFuture<>();
        fx.match.gatherReply = r -> pending;
        long ver0 = fx.versionOf(tid);

        TeamResponse resp = fx.start(t[1], tid);

        requireOk(resp);
        assertThat(resp.getTeam().getMatchState()).isEqualTo(TeamMatchState.TEAM_MATCH_STATE_STARTING);
        assertThat(fx.record(tid).getMatchLockToken()).as("gather 在途：锁还在").isNotEmpty();
        assertThat(byReason(fx.takePushes(), TeamChangeReason.TEAM_CHANGE_REASON_MATCH_STARTED).keySet()).containsExactly(t[2]);
        assertThat(fx.matchesTotal()).as("清锁时才计").isZero();
        TeamResponse again = fx.start(t[1], tid);
        requireTip(again, TeamTips.IN_MATCH, 0);
        assertThat(again.getTeam().getMatchState()).as("重复开战视为进行中").isEqualTo(TeamMatchState.TEAM_MATCH_STATE_STARTING);

        fx.terminal(4);
        pending.complete(gathered(true, 7002));

        assertThat(fx.record(tid).getMatchLockToken()).isEmpty();
        assertThat(fx.versionOf(tid)).isEqualTo(ver0 + 2);
        assertThat(byReason(fx.takePushes(), TeamChangeReason.TEAM_CHANGE_REASON_MATCH_ENDED).keySet())
                .containsExactlyInAnyOrder(t[1], t[2]);
        assertThat(fx.matches("success")).isEqualTo(1);
    }

    @Test
    void gather异常完成_只看匹配落库的终局_没有终局就把锁留给后台恢复() {
        for (boolean settled : new boolean[] {true, false}) {
            fresh();
            long[] t = fx.team(2);
            fx.match.gatherReply = r -> {
                if (settled) {
                    fx.terminal(4);
                }
                return broken("game-match went away");
            };

            requireOk(fx.start(t[1], t[0]));

            assertThat(fx.record(t[0]).getMatchLockToken().isEmpty()).as("settled=%s", settled).isEqualTo(settled);
            List<Pushed> pushes = fx.takePushes();
            assertThat(byReason(pushes, TeamChangeReason.TEAM_CHANGE_REASON_MATCH_ENDED)).hasSize(settled ? 2 : 0);
            assertThat(byReason(pushes, TeamChangeReason.TEAM_CHANGE_REASON_MATCH_FAILED)).isEmpty();
            assertThat(fx.matchesTotal()).isEqualTo(settled ? 1 : 0);
        }
    }

    @Test
    void 收尾执行器已满_211照常回包_锁留给后台恢复() {
        long[] t = fx.team(2);
        fx.rejectBackground = true;
        fx.gatherEnds(4);

        TeamResponse resp = fx.start(t[1], t[0]);

        requireOk(resp);
        assertThat(resp.getTeam().getMatchState()).isEqualTo(TeamMatchState.TEAM_MATCH_STATE_STARTING);
        assertThat(fx.record(t[0]).getMatchLockToken()).isNotEmpty();
        assertThat(byReason(fx.takePushes(), TeamChangeReason.TEAM_CHANGE_REASON_MATCH_ENDED)).isEmpty();
        assertThat(fx.matchesTotal()).isZero();
    }

    @Test
    void 开战锁提交失败_回4030不推不建票_同一请求号重试照常开战() {
        long[] t = fx.team(2);
        List<String> before = fx.rows();
        fx.match.afterCheckPassed = r -> fx.beforeConnect = () -> {
            fx.beforeConnect = () -> {
            };
            throw new SQLException("connection refused");
        };
        StartTeamMatchRequest request = startRequest(t[0]).build();

        requireTip(fx.start(t[1], request), TeamTips.INTERNAL, 0);

        assertThat(fx.rows()).isEqualTo(before);
        assertThat(fx.takePushes()).isEmpty();
        assertThat(fx.match.tickets).isEmpty();
        assertThat(fx.matches("internal")).isEqualTo(1);

        fx.match.afterCheckPassed = r -> {
        };
        fx.gatherEnds(4);
        requireOk(fx.start(t[1], request));
        assertThat(fx.record(t[0]).getMatchLockToken()).isEmpty();
        assertThat(fx.matches("success")).isEqualTo(1);
    }

    // ================================================================ 并发

    @Test
    void 并发两次开战_只有一次拿到锁_另一次回4023带STARTING视图() {
        long[] t = fx.team(2);
        long tid = t[0];
        AtomicBoolean fired = new AtomicBoolean();
        AtomicReference<TeamResponse> inner = new AtomicReference<>();
        // 第二个请求在第一个预检之后、加锁之前完成加锁
        fx.match.afterCheckPassed = r -> {
            if (fired.compareAndSet(false, true)) {
                inner.set(fx.start(t[1], tid));
            }
        };

        TeamResponse outer = fx.start(t[1], tid);

        requireOk(inner.get());
        requireTip(outer, TeamTips.IN_MATCH, 0);
        assertThat(outer.getTeam().getMatchState()).isEqualTo(TeamMatchState.TEAM_MATCH_STATE_STARTING);
        assertThat(outer.getTeam().getVersion()).isEqualTo(inner.get().getTeam().getVersion());
        assertThat(fx.match.tickets).as("只有一次拿到锁并建票").hasSize(1);
        assertThat(fx.match.gathers).hasSize(1);
        assertThat(fx.commitRetries(TeamMethods.START_TEAM_MATCH)).as("旧快照上的加锁被版本挡住，记一次重试").isEqualTo(1);
        assertThat(fx.record(tid).getMatchLockToken()).isNotEmpty();
    }

    @Test
    void 迟到的开战请求不给玩家的新队伍开战_回4013与新队视图() {
        long[] t = fx.team(2);
        long oldTeam = t[0];
        AtomicBoolean fired = new AtomicBoolean();
        AtomicReference<Long> newTeam = new AtomicReference<>();
        fx.afterRead = () -> {
            // 旧请求停在预读之后：玩家离开旧队并新建一队
            if (fired.compareAndSet(false, true)) {
                requireOk(fx.leave(t[1], oldTeam));
                newTeam.set(fx.create(t[1]));
            }
        };

        TeamResponse resp = fx.start(t[1], oldTeam);

        requireTip(resp, TeamTips.NO_TEAM, 0);
        assertThat(resp.getTeam().getTeamId()).as("回调用者当前的视图").isEqualTo(newTeam.get());
        assertThat(fx.versionOf(newTeam.get())).as("新队只有建队那一次提交").isEqualTo(1);
        assertThat(fx.record(oldTeam).getMatchLockToken()).isEmpty();
        assertThat(fx.match.checks).isEmpty();
    }

    @Test
    void 预检与加锁之间队员离队_整轮重来重新预检_不给已离队者建票() {
        long[] t = fx.team(3);
        long tid = t[0];
        AtomicBoolean fired = new AtomicBoolean();
        fx.match.afterCheckPassed = r -> {
            if (fired.compareAndSet(false, true)) {
                requireOk(fx.leave(t[3], tid));
            }
        };

        requireOk(fx.start(t[1], tid));

        assertThat(fx.match.checkedRosters()).containsExactly(List.of(t[1], t[2], t[3]), List.of(t[1], t[2]));
        assertThat(fx.match.tickets).hasSize(1);
        assertThat(fx.match.tickets.get(0).request().getRosterList()).containsExactly(t[1], t[2]);
        TeamRecord locked = fx.record(tid);
        assertThat(locked.getMatchLockRosterList()).containsExactly(t[1], t[2]);
        assertThat(TeamRules.memberIds(locked)).containsExactlyInAnyOrder(t[1], t[2]);
        assertThat(fx.commitRetries(TeamMethods.START_TEAM_MATCH)).isEqualTo(1);
    }

    @Test
    void 预检与加锁之间被邀请人自己接受邀请_整轮重来_新加入者也经过预检() {
        long[] t = fx.team(2);
        long tid = t[0];
        long invitee = fx.player();
        requireOk(fx.invite(t[1], invitee, tid));
        AtomicBoolean fired = new AtomicBoolean();
        fx.match.afterCheckPassed = r -> {
            if (fired.compareAndSet(false, true)) {
                requireOk(fx.respond(invitee, tid, true));
            }
        };

        requireOk(fx.start(t[1], tid));

        assertThat(fx.match.checkedRosters()).containsExactly(List.of(t[1], t[2]), List.of(t[1], t[2], invitee));
        assertThat(fx.match.tickets).hasSize(1);
        assertThat(fx.match.tickets.get(0).request().getRosterList()).containsExactly(t[1], t[2], invitee);
        assertThat(fx.record(tid).getMatchLockRosterList()).containsExactly(t[1], t[2], invitee);
    }

    // ================================================================ 清锁循环（TeamStore.endMatch）

    @Test
    void 清锁的停止分支都不写_立即返回() {
        long[] t = fx.team(2);
        StartTeamMatchRequest request = startRequest(t[0]).build();
        requireOk(fx.start(t[1], request));
        TeamStore bound = fx.store.forActor(actor(t[1]), TeamMethods.START_TEAM_MATCH, request);
        String token = fx.record(t[0]).getMatchLockToken();
        List<String> before = fx.rows();

        assertThat(bound.endMatch(t[0] + 1, token, LOCK_SECONDS).stop()).isEqualTo(EndMatchStop.RECORD_MISSING);
        assertThat(bound.endMatch(t[0], "another-token", LOCK_SECONDS).stop()).isEqualTo(EndMatchStop.TOKEN_MISMATCH);
        assertThat(bound.endMatch(t[0], token, LOCK_SECONDS).stop()).as("匹配还没有终局").isEqualTo(EndMatchStop.DEADLINE);

        assertThat(fx.rows()).isEqualTo(before);
        assertThat(TeamStore.endMatchDeadlineMs(LOCK_SECONDS)).isEqualTo(86_200);
    }

    @Test
    void 清锁退避时被中断_停止并保留线程的中断标志_锁留给后台恢复() {
        long[] t = fx.team(2);
        StartTeamMatchRequest request = startRequest(t[0]).build();
        requireOk(fx.start(t[1], request));
        String token = fx.record(t[0]).getMatchLockToken();
        fx.beforeConnect = () -> {
            throw new SQLException("connection refused");
        };

        Thread.currentThread().interrupt();
        EndMatchResult end = fx.store.forActor(actor(t[1]), TeamMethods.START_TEAM_MATCH, request).endMatch(t[0], token, LOCK_SECONDS);

        assertThat(Thread.interrupted()).as("中断标志还在（顺便清掉，不影响别的用例）").isTrue();
        assertThat(end.stop()).isEqualTo(EndMatchStop.INTERRUPTED);
        assertThat(end.lastError()).isNotNull();
        assertThat(fx.record(t[0]).getMatchLockToken()).isEqualTo(token);
    }

    @Test
    void 清锁碰上连不上库与版本冲突_退避后重来直到清掉_锁期间的申请保留() {
        long[] t = fx.team(2);
        StartTeamMatchRequest request = startRequest(t[0]).build();
        requireOk(fx.start(t[1], request));
        fx.terminal(4);
        long outsider = fx.player();
        AtomicInteger connects = new AtomicInteger();
        fx.beforeConnect = () -> {
            int n = connects.incrementAndGet();
            if (n == 1) {
                throw new SQLException("connection refused"); // 第一轮的读
            }
            if (n == 3) {
                requireOk(fx.apply(outsider, t[1])); // 第二轮读完、开事务之前：队外玩家申请让版本 +1
            }
        };

        EndMatchResult end = fx.store.forActor(actor(t[1]), TeamMethods.START_TEAM_MATCH, request)
                .endMatch(t[0], fx.record(t[0]).getMatchLockToken(), LOCK_SECONDS);

        assertThat(end.stop()).isEqualTo(EndMatchStop.RELEASED);
        assertThat(end.lastError()).isNotNull();
        assertThat(end.conflicts()).isEqualTo(1);
        TeamRecord rec = fx.record(t[0]);
        assertThat(rec.getMatchLockToken()).isEmpty();
        assertThat(rec.getApplicationsList()).extracting(a -> a.getPlayerId()).containsExactly(outsider);
    }
}
