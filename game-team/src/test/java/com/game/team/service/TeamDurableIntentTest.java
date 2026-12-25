package com.game.team.service;

import static com.game.team.service.TeamServiceFixture.CONFIG;
import static com.game.team.service.TeamServiceFixture.actor;
import static com.game.team.service.TeamServiceFixture.deadline;
import static com.game.team.service.TeamServiceFixture.startRequest;
import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.proto.TeamTicketsReply;
import com.game.api.proto.TeamTicketsStatus;
import com.game.proto.match.MatchMode;
import com.game.proto.team.GetMyTeamRequest;
import com.game.proto.team.StartTeamMatchRequest;
import com.game.proto.team.TeamChangeReason;
import com.game.proto.team.TeamMatchIntent;
import com.game.proto.team.TeamResponse;
import com.game.table.CommonErrorTip;
import com.game.team.match.FakeMatchTeamService;
import com.game.team.rules.TeamTips;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 整队开战按请求号落库的原件：排队、结果不明、重放、终局后的重放与角色过户（基线 {@code sql_launch.go}、{@code sql_recovery.go}）。 */
class TeamDurableIntentTest {

    private static final int INVALID_PARAMETER = CommonErrorTip.common_error.kInvalidParameter_VALUE;

    private TeamServiceFixture fx;
    private long team;
    private long leader;

    @BeforeEach
    void setUp() {
        fx = new TeamServiceFixture();
        long[] t = fx.team(2);
        team = t[0];
        leader = t[1];
    }

    /** 之后匹配对任何请求号都回这个意图。 */
    private TeamMatchIntent intent(StartTeamMatchRequest request, int state, long battleId) {
        TeamMatchIntent intent = TeamMatchIntent.newBuilder().setRequestId(request.getRequestId()).setState(state).setBattleId(battleId).build();
        fx.match.queryReply = r -> CompletableFuture.completedFuture(intent);
        return intent;
    }

    private static CompletableFuture<TeamTicketsReply> tickets(TeamTicketsStatus status) {
        return FakeMatchTeamService.done(TeamTicketsReply.newBuilder().setStatus(status).build());
    }

    @Test
    void 进了排队池_回包带意图_不挂gather_推全员已入队() {
        StartTeamMatchRequest request = startRequest(team).setTargetTeamSize(3).build();
        fx.match.ticketsReply = r -> {
            intent(request, 2, 0);
            return tickets(TeamTicketsStatus.TEAM_TICKETS_QUEUED);
        };

        TeamResponse reply = fx.start(leader, request);

        assertThat(reply.hasErrorMessage()).isFalse();
        assertThat(reply.getMatchIntent()).isEqualTo(TeamMatchIntent.newBuilder().setRequestId(request.getRequestId()).setState(2).build());
        assertThat(fx.match.gathers).isEmpty();
        assertThat(TeamServiceFixture.byReason(fx.takePushes(), TeamChangeReason.TEAM_CHANGE_REASON_MATCH_QUEUED)).hasSize(2);
    }

    @Test
    void 没有请求号的开战不受理_匹配已认下的请求不再建票() {
        TeamResponse invalid = fx.start(leader, StartTeamMatchRequest.newBuilder().setExpectedTeamId(team).setBattleConfigId(CONFIG).build());
        assertThat(invalid.getErrorMessage().getId()).isEqualTo(INVALID_PARAMETER);

        StartTeamMatchRequest request = startRequest(team).build();
        TeamMatchIntent pending = TeamMatchIntent.newBuilder().setRequestId(request.getRequestId()).setBattleId(700).setState(2).build();
        fx.match.queryReply = r -> {
            assertThat(r.getOwnerAccount()).isEqualTo(actor(leader).getAccount());
            assertThat(r.getOwnerRevision()).isEqualTo(actor(leader).getOwnerRevision());
            return CompletableFuture.completedFuture(pending);
        };
        assertThat(fx.start(leader, request).getMatchIntent()).isEqualTo(pending);

        assertThat(fx.match.tickets).isEmpty();
        assertThat(fx.match.gathers).isEmpty();
    }

    @Test
    void 建票结果不明_回4030_锁与原件留着_不退票不计数_同号重试用同一批票号建成() {
        List<CompletableFuture<TeamTicketsReply>> unclear = List.of(FakeMatchTeamService.broken("connection reset"),
                tickets(TeamTicketsStatus.TEAM_TICKETS_EXPIRED), tickets(TeamTicketsStatus.TEAM_TICKETS_FAILED),
                FakeMatchTeamService.done(TeamTicketsReply.getDefaultInstance()));
        StartTeamMatchRequest request = startRequest(team).build();
        for (CompletableFuture<TeamTicketsReply> reply : unclear) {
            fx.match.ticketsReply = r -> reply;
            TeamResponse resp = fx.start(leader, request);
            assertThat(resp.getErrorMessage().getId()).isEqualTo(TeamTips.INTERNAL);
            assertThat(resp.getTeam().getTeamId()).isEqualTo(team);
            assertThat(fx.record(team).getMatchLockToken()).isNotEmpty();
        }
        assertThat(fx.versionOf(team)).as("建队 1、申请入队 2、加锁只有一次").isEqualTo(4);
        assertThat(fx.match.gathers).isEmpty();
        assertThat(fx.matchesTotal()).isZero();

        fx.match.ticketsReply = r -> tickets(TeamTicketsStatus.TEAM_TICKETS_CREATED);
        fx.gatherEnds(4);
        assertThat(fx.start(leader, request).hasErrorMessage()).isFalse();

        assertThat(fx.match.tickets).hasSize(unclear.size() + 1);
        assertThat(fx.match.tickets).extracting(c -> c.request()).as("每次都是同一份原件").containsOnly(fx.match.tickets.get(0).request());
        assertThat(fx.match.checks).as("已经加过锁：不再预检").hasSize(1);
        assertThat(fx.record(team).getMatchLockToken()).isEmpty();
        assertThat(fx.matches("success")).isEqualTo(1);
        assertThat(fx.matchesTotal()).isEqualTo(1);
    }

    @Test
    void 已加锁的请求重放_匹配已成局或在排队_只回现状带意图_不再建票不再挂gather() {
        StartTeamMatchRequest request = startRequest(team).build();
        fx.start(leader, request);
        for (TeamMatchIntent now : List.of(intent(request, 1, 700), intent(request, 2, 0))) {
            fx.match.queryReply = r -> CompletableFuture.completedFuture(now);
            TeamResponse replay = fx.start(leader, request);
            assertThat(replay.hasErrorMessage()).isFalse();
            assertThat(replay.getMatchIntent()).isEqualTo(now);
        }
        assertThat(fx.match.tickets).hasSize(1);
        assertThat(fx.match.gathers).hasSize(1);
        assertThat(fx.record(team).getMatchLockToken()).isNotEmpty();
    }

    @Test
    void 匹配落了终局之后重放_第一次清锁并推全员计一次_再重放只回现状() {
        for (int state : new int[] {4, 5}) {
            setUp();
            StartTeamMatchRequest request = startRequest(team).build();
            fx.start(leader, request);
            fx.takePushes();
            TeamMatchIntent ended = intent(request, state, fx.terminal(state));

            TeamResponse first = fx.start(leader, request);

            assertThat(first.hasErrorMessage()).isFalse();
            assertThat(first.getMatchIntent()).isEqualTo(ended);
            assertThat(first.getTeam().getVersion()).isEqualTo(fx.versionOf(team));
            assertThat(fx.record(team).getMatchLockToken()).isEmpty();
            assertThat(TeamServiceFixture.byReason(fx.takePushes(), state == 4 ? TeamChangeReason.TEAM_CHANGE_REASON_MATCH_ENDED
                    : TeamChangeReason.TEAM_CHANGE_REASON_MATCH_FAILED)).hasSize(2);

            List<String> rows = fx.rows();
            TeamResponse again = fx.start(leader, request);
            assertThat(again.hasErrorMessage()).isFalse();
            assertThat(again.getMatchIntent()).isEqualTo(ended);
            assertThat(fx.rows()).isEqualTo(rows);
            assertThat(fx.takePushes()).isEmpty();
            assertThat(fx.matches(state == 4 ? "success" : "gather_failed")).isEqualTo(1);
            assertThat(fx.matchesTotal()).isEqualTo(1);
            assertThat(fx.match.tickets).hasSize(1);
        }
    }

    @Test
    void 没有加过锁的请求_匹配已给出结论_不再开第二局_没成局就关掉的回4029() {
        for (int state : new int[] {2, 5}) {
            StartTeamMatchRequest request = startRequest(team).build();
            TeamMatchIntent intent = intent(request, state, 0);

            TeamResponse reply = fx.start(leader, request);

            assertThat(reply.getErrorMessage().getId()).isEqualTo(state == 5 ? TeamTips.STATE_CHANGED : TeamTips.OK);
            assertThat(reply.getMatchIntent()).isEqualTo(intent);
            assertThat(fx.match.tickets).isEmpty();
        }
    }

    @Test
    void 匹配说原件属于过户前的主人_查询带回意图_开战回参数无效并带意图() {
        StartTeamMatchRequest request = startRequest(team).build();
        TeamMatchIntent foreign = intent(request, 6, 0);

        TeamResponse view = fx.get(leader, GetMyTeamRequest.newBuilder().setMatchRequestId(request.getRequestId()).build());
        assertThat(view.hasErrorMessage()).isFalse();
        assertThat(view.getMatchIntent()).isEqualTo(foreign);

        TeamResponse start = fx.start(leader, request);
        assertThat(start.getErrorMessage().getId()).isEqualTo(INVALID_PARAMETER);
        assertThat(start.getMatchIntent()).isEqualTo(foreign);
        assertThat(fx.match.tickets).isEmpty();
        assertThat(fx.record(team).getMatchLockToken()).isEmpty();
    }

    @Test
    void 本队库里的原件属于过户前的主人_现主人同号重放回参数无效并带意图_不沿它提交() {
        StartTeamMatchRequest request = startRequest(team).build();
        fx.start(leader, request);
        fx.db.update("UPDATE player SET account='new-owner',owner_revision=2 WHERE player_id=?", leader);
        List<String> rows = fx.rows();

        TeamResponse replay = fx.service.startTeamMatch(actor(leader).toBuilder().setAccount("new-owner").setOwnerRevision(2).build(),
                request, deadline());

        assertThat(replay.getErrorMessage().getId()).isEqualTo(INVALID_PARAMETER);
        assertThat(replay.getMatchIntent()).isEqualTo(TeamMatchIntent.newBuilder().setRequestId(request.getRequestId()).setState(6).build());
        assertThat(fx.match.tickets).hasSize(1);
        assertThat(fx.rows()).isEqualTo(rows);
    }

    @Test
    void 同一请求号换了内容_回参数无效_不带意图() {
        StartTeamMatchRequest request = startRequest(team).build();
        fx.start(leader, request);

        TeamResponse reused = fx.start(leader, request.toBuilder().setBattleConfigId(CONFIG + 1).build());

        assertThat(reused.getErrorMessage().getId()).isEqualTo(INVALID_PARAMETER);
        assertThat(reused.hasMatchIntent()).isFalse();
        assertThat(fx.match.tickets).hasSize(1);
    }

    @Test
    void 目标人数越界_加锁之前就拒绝() {
        for (int badTarget : new int[] {1, 99, -1}) {
            TeamResponse reply = fx.start(leader, startRequest(team).setTargetTeamSize(badTarget).build());
            assertThat(reply.getErrorMessage().getId()).isEqualTo(TeamTips.SIZE_EXCEEDED);
        }
        assertThat(fx.record(team).getMatchLockToken()).isEmpty();
        assertThat(fx.match.tickets).isEmpty();
    }

    @Test
    void 五对五不收四人队_四对四照常排队() {
        long[] four = fx.team(4);
        // 每侧 5 人的池不收 4 人队
        TeamResponse rejected = fx.start(four[1], startRequest(four[0]).setMatchMode(MatchMode.MATCH_MODE_PVP_TEAM).setTargetTeamSize(5).build());
        assertThat(rejected.getErrorMessage().getId()).isEqualTo(TeamTips.PVP_PARTY_SIZE_NOT_ALLOWED);
        assertThat(fx.match.tickets).isEmpty();
        // 不填目标人数就是按队伍人数打 4v4，与填 4 同义；满员也要排队等对手
        fx.match.ticketsReply = r -> tickets(TeamTicketsStatus.TEAM_TICKETS_QUEUED);
        TeamResponse sided = fx.start(four[1], startRequest(four[0]).setMatchMode(MatchMode.MATCH_MODE_PVP_TEAM).build());
        assertThat(sided.hasErrorMessage()).isFalse();
        assertThat(fx.match.checks.getLast().request().getMatchMode()).as("预检按模式查开放白名单").isEqualTo(MatchMode.MATCH_MODE_PVP_TEAM_VALUE);
    }
}
