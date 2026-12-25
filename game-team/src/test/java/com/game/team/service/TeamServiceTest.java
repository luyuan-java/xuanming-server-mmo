package com.game.team.service;

import static com.game.team.service.TeamServiceFixture.actor;
import static com.game.team.service.TeamServiceFixture.deadline;
import static com.game.team.service.TeamServiceFixture.requestId;
import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.proto.ClientReply;
import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.proto.TipInfoMessage;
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
import com.game.proto.team.TeamEventS2C;
import com.game.proto.team.TeamEventType;
import com.game.proto.team.TeamIncomingInviteView;
import com.game.proto.team.TeamInviteS2C;
import com.game.proto.team.TeamMemberView;
import com.game.proto.team.TeamResponse;
import com.game.proto.team.TeamSnapshotS2C;
import com.game.proto.team.TeamView;
import com.game.proto.team.TeamVoicePlatform;
import com.game.proto.team.TransferLeaderRequest;
import com.game.table.CommonErrorTip;
import com.game.team.rules.SessionState;
import com.game.team.rules.TeamLimits;
import com.game.team.rules.TeamRules;
import com.game.team.rules.TeamTips;
import com.game.team.service.TeamServiceFixture.Pushed;
import com.game.team.service.TeamServiceFixture.SceneSignal;
import com.game.team.store.TeamStore;
import com.game.team.voice.TeamVoiceIssuer;
import com.google.protobuf.Message;
import java.sql.SQLException;
import java.time.Clock;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 组队各 RPC 的服务层用例（基线 {@code go/match/internal/team/service_test.go}；检查次序与回包视图来源见 team-spec §3）。整队开战见
 * {@link TeamMatchTest}。
 */
class TeamServiceTest {

    private static final GetMyTeamRequest NOTIFY_ONLINE = GetMyTeamRequest.newBuilder().setNotifyOnline(true).build();

    private TeamServiceFixture fx;

    @BeforeEach
    void setUp() {
        fx = new TeamServiceFixture();
    }

    private static void requireCode(int want, TeamResponse resp) {
        assertThat(resp.getErrorMessage().getId()).as("resp=%s", resp).isEqualTo(want);
    }

    private static void requireParam(long want, TeamResponse resp) {
        assertThat(resp.getErrorMessage().getParametersList()).containsExactly(Long.toString(want));
    }

    private static TeamSnapshotS2C requireSnapshot(Pushed p, long to, TeamChangeReason reason) {
        assertThat(p.playerId()).isEqualTo(to);
        TeamSnapshotS2C s = p.snapshot();
        assertThat(s.getReason()).isEqualTo(reason);
        return s;
    }

    private static TeamEventS2C requireEvent(Pushed p, long to, TeamEventType type) {
        assertThat(p.playerId()).isEqualTo(to);
        TeamEventS2C e = p.event();
        assertThat(e.getType()).isEqualTo(type);
        return e;
    }

    private Pushed onlyPush() {
        List<Pushed> pushes = fx.takePushes();
        assertThat(pushes).hasSize(1);
        return pushes.get(0);
    }

    // ================================================================ home zone fail-closed

    @Test
    void 建队查不到home_zone回4019_查询故障回4030_都不写() {
        long p1 = fx.player();
        fx.zones.remove(p1);
        TeamResponse resp = fx.createTeam(p1);
        requireCode(TeamTips.HOME_ZONE_UNKNOWN, resp);
        assertThat(resp.getTeam().getTeamId()).as("空视图").isZero();
        assertThat(resp.getTeam().getCapacity()).isEqualTo(TeamLimits.CAPACITY);

        fx.zones.put(p1, TeamServiceFixture.ZONE);
        fx.zoneError = new IllegalStateException("mysql down");
        resp = fx.createTeam(p1);
        requireCode(TeamTips.INTERNAL, resp);
        assertThat(resp.getTeam().getTeamId()).isZero();

        assertThat(fx.rows()).isEmpty();
        assertThat(fx.takePushes()).isEmpty();
    }

    @Test
    void 申请与邀请查不到home_zone都回4019_记录不变() {
        long p1 = fx.player(), p2 = fx.player(), p3 = fx.player();
        long tid = fx.create(p1);

        fx.zones.remove(p2);
        TeamResponse applied = fx.apply(p2, p1);
        requireCode(TeamTips.HOME_ZONE_UNKNOWN, applied);
        assertThat(applied.getTeam().getTeamId()).as("申请人自己的视图（无队）").isZero();

        fx.zones.remove(p3);
        TeamResponse invited = fx.invite(p1, p3, tid);
        requireCode(TeamTips.HOME_ZONE_UNKNOWN, invited);
        assertThat(invited.getTeam().getTeamId()).as("自由读：队长自己的视图").isEqualTo(tid);

        assertThat(fx.record(tid).getApplicationsList()).isEmpty();
        assertThat(fx.record(tid).getInvitesList()).isEmpty();
    }

    // ================================================================ 缺会话 fail-closed

    @Test
    void 缺会话的每个方法_两种情形都回in_band4001无视图_无写无推送_推送占位是空操作() throws Exception {
        long[] t = fx.team(2);
        long tid = t[0];
        List<String> before = fx.rows();

        Map<String, Message> bodies = new LinkedHashMap<>();
        bodies.put(TeamMethods.CREATE_TEAM, CreateTeamRequest.getDefaultInstance());
        bodies.put(TeamMethods.GET_MY_TEAM, NOTIFY_ONLINE);
        bodies.put(TeamMethods.APPLY_JOIN_TEAM, ApplyJoinTeamRequest.newBuilder().setTargetPlayerId(t[1]).build());
        bodies.put(TeamMethods.HANDLE_APPLICATION, HandleApplicationRequest.newBuilder().setApplicantId(t[2]).setApprove(true)
                .setExpectedTeamId(tid).build());
        bodies.put(TeamMethods.INVITE_TO_TEAM, InviteToTeamRequest.newBuilder().setTargetPlayerId(t[2]).setExpectedTeamId(tid).build());
        bodies.put(TeamMethods.RESPOND_INVITE, RespondInviteRequest.newBuilder().setTeamId(tid).setAccept(true).build());
        bodies.put(TeamMethods.LIST_MY_INVITES, ListMyInvitesRequest.getDefaultInstance());
        bodies.put(TeamMethods.LEAVE_TEAM, LeaveTeamRequest.newBuilder().setExpectedTeamId(tid).build());
        bodies.put(TeamMethods.KICK_MEMBER, KickMemberRequest.newBuilder().setTargetPlayerId(t[2]).setExpectedTeamId(tid).build());
        bodies.put(TeamMethods.TRANSFER_LEADER, TransferLeaderRequest.newBuilder().setTargetPlayerId(t[2]).setExpectedTeamId(tid).build());
        bodies.put(TeamMethods.DISBAND_TEAM, DisbandTeamRequest.newBuilder().setExpectedTeamId(tid).build());
        bodies.put(TeamMethods.START_TEAM_MATCH, StartTeamMatchRequest.newBuilder().setBattleConfigId(1).setExpectedTeamId(tid).build());
        bodies.put(TeamMethods.CONFIRM_RANKED_PRESET, ConfirmRankedPresetRequest.newBuilder().setExpectedTeamId(tid)
                .setCharacterPresetId(101).setPetPresetId(201).setRuleVersion(1).build());
        bodies.put(TeamMethods.SET_TEAM_FORMATION, SetTeamFormationRequest.newBuilder().setExpectedTeamId(tid).build());
        bodies.put(TeamMethods.RECALL_TEAM_MEMBERS, RecallTeamMembersRequest.newBuilder().setExpectedTeamId(tid).build());
        bodies.put(TeamMethods.REQUEST_TEAM_VOICE_TOKEN, RequestTeamVoiceTokenRequest.getDefaultInstance());
        assertThat(bodies.keySet()).containsExactlyElementsOf(TeamMethods.REQUESTS);

        Map<String, SessionContext> sessions = new LinkedHashMap<>();
        sessions.put("无 session", null);
        sessions.put("player_id=0", SessionContext.newBuilder().setGateNodeId(1).setSessionId(3).build());
        for (Map.Entry<String, SessionContext> s : sessions.entrySet()) {
            for (Map.Entry<String, Message> m : bodies.entrySet()) {
                int id = TeamServiceFixture.REGISTRY.requireId(TeamMethods.SERVICE, m.getKey());
                ClientReply reply = fx.dispatch(id, s.getValue(), m.getValue().toByteString());
                assertThat(reply.getTipId()).as("%s/%s", s.getKey(), m.getKey()).isZero();
                if (m.getKey().equals(TeamMethods.LIST_MY_INVITES)) {
                    ListMyInvitesResponse r = ListMyInvitesResponse.parseFrom(reply.getBody());
                    assertThat(r.getErrorMessage().getId()).isEqualTo(TeamTips.PLAYER_ID);
                    assertThat(r.getInvitesList()).isEmpty();
                } else if (m.getKey().equals(TeamMethods.REQUEST_TEAM_VOICE_TOKEN)) {
                    RequestTeamVoiceTokenResponse r = RequestTeamVoiceTokenResponse.parseFrom(reply.getBody());
                    assertThat(r.getErrorMessage().getId()).isEqualTo(TeamTips.PLAYER_ID);
                    assertThat(r.getTeamId()).isZero();
                    assertThat(r.getCredentialsCase()).isEqualTo(RequestTeamVoiceTokenResponse.CredentialsCase.CREDENTIALS_NOT_SET);
                } else {
                    TeamResponse r = TeamResponse.parseFrom(reply.getBody());
                    assertThat(r.getErrorMessage().getId()).as("%s/%s", s.getKey(), m.getKey()).isEqualTo(TeamTips.PLAYER_ID);
                    assertThat(r.hasTeam()).as("%s/%s：没有身份不回任何视图", s.getKey(), m.getKey()).isFalse();
                }
            }
        }
        for (String method : TeamMethods.REQUESTS) {
            assertThat(fx.meters.get("game.team.requests").tag("method", method).tag("result", "unauthenticated").timer().count())
                    .isEqualTo(2);
        }

        SessionContext me = actor(t[1]);
        for (String method : TeamMethods.PUSHES) {
            int id = TeamServiceFixture.REGISTRY.requireId(TeamMethods.SERVICE, method);
            Message body = switch (method) {
                case TeamMethods.NOTIFY_TEAM_SNAPSHOT -> TeamSnapshotS2C.newBuilder().setTeam(TeamView.newBuilder().setTeamId(tid)).build();
                case TeamMethods.NOTIFY_TEAM_INVITE -> TeamInviteS2C.newBuilder().setInvite(TeamIncomingInviteView.newBuilder()
                        .setTeamId(tid)).build();
                default -> TeamEventS2C.newBuilder().setTeamId(tid).build();
            };
            assertThat(fx.dispatch(id, me, body.toByteString())).isEqualTo(ClientReply.getDefaultInstance());
        }

        assertThat(fx.rows()).isEqualTo(before);
        assertThat(fx.takePushes()).isEmpty();
    }

    // ================================================================ 推送收件人、reason、队长可见性、各人 epoch

    @Test
    void 推送收件人矩阵() {
        long p1 = fx.player(), p2 = fx.player(), p3 = fx.player(), p4 = fx.player();

        // 建队：回包即视图，不推送
        long tid = fx.create(p1);
        assertThat(fx.takePushes()).isEmpty();

        // 申请：只推队长 APPLICATION_CHANGED，队长视图带申请
        requireCode(0, fx.apply(p2, p1));
        TeamSnapshotS2C snap = requireSnapshot(onlyPush(), p1, TeamChangeReason.TEAM_CHANGE_REASON_APPLICATION_CHANGED);
        assertThat(snap.getActorId()).isEqualTo(p2);
        assertThat(snap.getTeam().getApplicationsList()).extracting(a -> a.getPlayer().getPlayerId()).containsExactly(p2);
        requireCode(0, fx.apply(p3, p1));
        fx.takePushes();

        // 同意 p2：新人收 MEMBER_JOINED（队长是调用者，看回包）；非队长看不到申请列表，只看到计数；各人 epoch 取自同一次提交
        TeamResponse resp = fx.handle(p1, p2, true, tid);
        requireCode(0, resp);
        assertThat(resp.getTeam().getApplicationsList()).as("队长回包带剩余申请").hasSize(1);
        assertThat(resp.getTeam().getMembershipEpoch()).isEqualTo(fx.epochOf(p1));
        assertThat(resp.getTeam().getVersion()).isEqualTo(fx.versionOf(tid));
        snap = requireSnapshot(onlyPush(), p2, TeamChangeReason.TEAM_CHANGE_REASON_MEMBER_JOINED);
        assertThat(snap.getActorId()).isEqualTo(p2);
        assertThat(snap.getTeam().getTeamId()).isEqualTo(tid);
        assertThat(snap.getTeam().getApplicationsList()).as("申请只下发给队长").isEmpty();
        assertThat(snap.getTeam().getPendingInvitesList()).isEmpty();
        assertThat(snap.getTeam().getApplicationCount()).isEqualTo(1);
        assertThat(snap.getTeam().getMembershipEpoch()).isEqualTo(fx.epochOf(p2));
        assertThat(snap.getTeam().getVersion()).isEqualTo(fx.versionOf(tid));
        assertThat(snap.getTeam().getMembersList()).hasSize(2);

        // 拒绝 p3：申请人不在队里、收不到视图，只收 APPLICATION_REJECTED（actor = 队长）
        requireCode(0, fx.handle(p1, p3, false, tid));
        TeamEventS2C ev = requireEvent(onlyPush(), p3, TeamEventType.TEAM_EVENT_TYPE_APPLICATION_REJECTED);
        assertThat(ev.getTeamId()).isEqualTo(tid);
        assertThat(ev.getActorId()).isEqualTo(p1);

        // 邀请 p4：被邀请人收 NotifyTeamInvite；队长回包带已发出的邀请
        long before = fx.nowMs();
        resp = fx.invite(p1, p4, tid);
        long after = fx.nowMs();
        requireCode(0, resp);
        assertThat(resp.getTeam().getPendingInvitesList()).hasSize(1);
        Pushed push = onlyPush();
        assertThat(push.playerId()).isEqualTo(p4);
        TeamInviteS2C inv = push.invite();
        assertThat(inv.getInvite().getTeamId()).isEqualTo(tid);
        assertThat(inv.getInvite().getInviter().getPlayerId()).isEqualTo(p1);
        assertThat(inv.getInvite().getLeaderId()).isEqualTo(p1);
        assertThat(inv.getInvite().getMemberCount()).isEqualTo(2);
        assertThat(inv.getServerTimeMs()).isBetween(before, after);
        assertThat(inv.getInvite().getExpireAtMs()).isEqualTo(inv.getServerTimeMs() + TeamLimits.INVITE_TTL_MS);

        // 踢 p2：被踢者收 team_id=0 的空视图 MEMBER_KICKED，epoch 为提交后的新值
        requireCode(0, fx.kick(p1, p2, tid));
        snap = requireSnapshot(onlyPush(), p2, TeamChangeReason.TEAM_CHANGE_REASON_MEMBER_KICKED);
        assertThat(snap.getTeam().getTeamId()).isZero();
        assertThat(snap.getTeam().getVersion()).isZero();
        assertThat(snap.getTeam().getMembershipEpoch()).isEqualTo(fx.epochOf(p2));
        assertThat(fx.teamOf(p2)).isZero();

        // 解散：未过期邀请的被邀请人收 INVITE_REVOKED（actor = 调用者）；回包是带新 epoch 的空视图
        resp = fx.disband(p1, tid);
        requireCode(0, resp);
        assertThat(resp.getTeam().getTeamId()).isZero();
        assertThat(resp.getTeam().getMembershipEpoch()).isEqualTo(fx.epochOf(p1));
        ev = requireEvent(onlyPush(), p4, TeamEventType.TEAM_EVENT_TYPE_INVITE_REVOKED);
        assertThat(ev.getTeamId()).isEqualTo(tid);
        assertThat(ev.getActorId()).isEqualTo(p1);
        assertThat(fx.record(tid)).isNull();
    }

    // ================================================================ 版本冲突、迟到的请求、预算

    @Test
    void 冲突累计三次回4029_不写入_失败回包带自由读视图() {
        long[] t = fx.team(2);
        AtomicInteger rounds = new AtomicInteger();
        // 每轮读完都有别的实例抢先提交
        fx.afterRead = () -> {
            rounds.incrementAndGet();
            fx.db.update("UPDATE team_authority SET version=version+1 WHERE team_id=?", t[0]);
        };

        TeamResponse resp = fx.kick(t[1], t[2], t[0]);

        requireCode(TeamTips.STATE_CHANGED, resp);
        assertThat(resp.getTeam().getTeamId()).as("失败回包带调用者自由读视图").isEqualTo(t[0]);
        assertThat(rounds).hasValue(TeamStore.COMMIT_RETRIES);
        assertThat(fx.commitRetries(TeamMethods.KICK_MEMBER)).isEqualTo(TeamStore.COMMIT_RETRIES);
        assertThat(TeamRules.memberIds(fx.record(t[0]))).containsExactly(t[1], t[2]);
        assertThat(fx.teamOf(t[2])).isEqualTo(t[0]);
        assertThat(fx.takePushes()).isEmpty();
    }

    @Test
    void 迟到的离队不伤新队伍_回新队视图() {
        long[] a = fx.team(2);
        long p2 = a[2], p3 = fx.player();
        long teamB = fx.create(p3);
        AtomicBoolean fired = new AtomicBoolean();
        AtomicReference<List<String>> settled = new AtomicReference<>();
        fx.afterRead = () -> {
            // 旧的离队请求停在预读之后；期间玩家经别的实例离开 A、接受 B 的邀请
            if (fired.compareAndSet(false, true)) {
                requireCode(0, fx.leave(p2, a[0]));
                requireCode(0, fx.invite(p3, p2, teamB));
                requireCode(0, fx.respond(p2, teamB, true));
                settled.set(fx.rows());
            }
        };

        TeamResponse resp = fx.leave(p2, a[0]);

        requireCode(0, resp);
        assertThat(resp.getTeam().getTeamId()).as("回调用者当前（B）的视图").isEqualTo(teamB);
        assertThat(fx.rows()).isEqualTo(settled.get());
        assertThat(TeamRules.memberIds(fx.record(teamB))).containsExactly(p3, p2);
    }

    @Test
    void 迟到的解散不伤新队伍_回4013与新队视图() {
        long p1 = fx.player();
        long teamA = fx.create(p1);
        AtomicBoolean fired = new AtomicBoolean();
        AtomicReference<Long> teamB = new AtomicReference<>();
        AtomicReference<List<String>> settled = new AtomicReference<>();
        fx.afterRead = () -> {
            if (fired.compareAndSet(false, true)) {
                requireCode(0, fx.disband(p1, teamA));
                teamB.set(fx.create(p1));
                settled.set(fx.rows());
            }
        };

        TeamResponse resp = fx.disband(p1, teamA);

        requireCode(TeamTips.NO_TEAM, resp);
        assertThat(resp.getTeam().getTeamId()).as("4013 + 调用者当前（B）的视图").isEqualTo(teamB.get());
        assertThat(fx.rows()).isEqualTo(settled.get());
    }

    @Test
    void 读完之后预算耗尽_不提交_回4030不带视图() {
        long[] t = fx.team(2);
        List<String> before = fx.rows();
        Deadline budget = Deadline.after(500);
        // gate 已超时回错，处理仍在跑（迟到执行）
        fx.afterRead = () -> {
            while (!budget.expired()) {
                LockSupport.parkNanos(1_000_000);
            }
        };

        TeamResponse resp = fx.kick(t[1], t[2], t[0], budget);

        requireCode(TeamTips.INTERNAL, resp);
        assertThat(resp.hasTeam()).isFalse();
        assertThat(fx.rows()).isEqualTo(before);
        assertThat(fx.takePushes()).isEmpty();
    }

    @Test
    void 同一请求号重放_回原回包_不再写也不再推_换了内容不受理() {
        long[] t = fx.team(3);
        KickMemberRequest request = KickMemberRequest.newBuilder().setTargetPlayerId(t[3]).setExpectedTeamId(t[0])
                .setRequestId(requestId()).build();
        TeamResponse first = fx.service.kickMember(actor(t[1]), request, deadline());
        requireCode(0, first);
        assertThat(fx.takePushes()).isNotEmpty();
        List<String> after = fx.rows();

        assertThat(fx.service.kickMember(actor(t[1]), request, deadline())).isEqualTo(first);
        TeamResponse other = fx.service.kickMember(actor(t[1]), request.toBuilder().setTargetPlayerId(t[2]).build(), deadline());

        requireCode(TeamTips.INTERNAL, other);
        assertThat(fx.rows()).isEqualTo(after);
        assertThat(fx.takePushes()).isEmpty();
    }

    // ================================================================ 查队伍

    @Test
    void 在线态刷新只推在线的其他队员() {
        long[] t = fx.team(4);
        fx.states.put(t[4], SessionState.ABSENT); // 已下线；不是队长，不触发转让

        TeamResponse resp = fx.get(t[1], NOTIFY_ONLINE);

        requireCode(0, resp);
        List<Pushed> pushes = fx.takePushes();
        assertThat(pushes).extracting(Pushed::playerId).containsExactlyInAnyOrder(t[2], t[3]);
        for (Pushed p : pushes) {
            TeamSnapshotS2C snap = requireSnapshot(p, p.playerId(), TeamChangeReason.TEAM_CHANGE_REASON_MEMBER_ONLINE);
            assertThat(snap.getActorId()).isEqualTo(t[1]);
            assertThat(snap.getTeam().getMembershipEpoch()).as("epoch 取自同一次读").isEqualTo(fx.epochOf(p.playerId()));
            assertThat(snap.getTeam().getVersion()).as("在线态刷新不改 version").isEqualTo(resp.getTeam().getVersion());
            Map<Long, Boolean> online = new HashMap<>();
            for (TeamMemberView m : snap.getTeam().getMembersList()) {
                online.put(m.getPlayerId(), m.getIsOnline());
            }
            assertThat(online).isEqualTo(Map.of(t[1], true, t[2], true, t[3], true, t[4], false));
        }
    }

    @Test
    void 在线态刷新在错误回包上也触发_只要回包视图里有队伍() {
        long[] t = fx.team(2);
        fx.afterRead = () -> fx.db.update("UPDATE team_authority SET version=version+1 WHERE team_id=?", t[0]);

        TeamResponse resp = fx.get(t[1], NOTIFY_ONLINE);

        requireCode(TeamTips.STATE_CHANGED, resp);
        assertThat(resp.getTeam().getTeamId()).as("4029 + 自由读视图").isEqualTo(t[0]);
        requireSnapshot(onlyPush(), t[2], TeamChangeReason.TEAM_CHANGE_REASON_MEMBER_ONLINE);
    }

    @Test
    void 查队伍仅显式regroup触发归队_普通查询与队长查询保持不动() {
        long[] t = fx.team(2);
        GetMyTeamRequest regroup = GetMyTeamRequest.newBuilder().setRegroup(true).build();

        assertThat(fx.get(t[2], GetMyTeamRequest.getDefaultInstance()).getTeam().getTeamId()).isEqualTo(t[0]);
        assertThat(fx.sceneSignals).isEmpty();
        assertThat(fx.get(t[2], regroup).getTeam().getTeamId()).isEqualTo(t[0]);
        assertThat(fx.sceneSignals).containsExactly(new SceneSignal(t[2], true));
        fx.sceneSignals.clear();
        fx.get(t[1], regroup);
        assertThat(fx.sceneSignals).isEmpty();
    }

    @Test
    void 查队伍_闲置期限不足12小时时续期_不涨版本() {
        long p1 = fx.player();
        long tid = fx.create(p1);
        fx.db.update("UPDATE team_authority SET idle_expires_ms=? WHERE team_id=?", fx.nowMs() + 100_000, tid);

        TeamResponse resp = fx.get(p1, GetMyTeamRequest.getDefaultInstance());

        requireCode(0, resp);
        assertThat(resp.getTeam().getVersion()).isEqualTo(1);
        assertThat(fx.versionOf(tid)).isEqualTo(1);
        assertThat(fx.store.read(0, tid, deadline()).recordTtlSeconds()).isGreaterThan(TeamStore.TOUCH_THRESHOLD_SECONDS);
    }

    // ================================================================ 列邀请

    @Test
    void 列邀请按截止再按队伍号排序_任一次读失败整体回4030() {
        long p1 = fx.player(), p2 = fx.player(), p5 = fx.player();
        long t1 = fx.create(p1);
        long t2 = fx.create(p2);
        requireCode(0, fx.invite(p2, p5, t2));
        long invitedAt = fx.nowMs();
        while (fx.nowMs() == invitedAt) {
            LockSupport.parkNanos(10_000_000); // 内存库的时钟只到秒
        }
        requireCode(0, fx.invite(p1, p5, t1));

        ListMyInvitesResponse listed = fx.listInvites(p5);
        assertThat(listed.hasErrorMessage()).isFalse();
        assertThat(listed.getInvitesList()).extracting(TeamIncomingInviteView::getTeamId).containsExactly(t2, t1);
        TeamIncomingInviteView first = listed.getInvites(0);
        assertThat(first.getInviter().getPlayerId()).isEqualTo(p2);
        assertThat(first.getInviter().getIsLeader()).isTrue();
        assertThat(first.getMemberCount()).isEqualTo(1);
        assertThat(first.getExpireAtMs()).isEqualTo(fx.record(t2).getInvites(0).getExpireAtMs());
        assertThat(listed.getServerTimeMs()).isGreaterThan(invitedAt);

        // 第 1 次连接读邀请索引，之后每支队伍一次：索引读失败、第二支队伍读失败，都不带部分结果
        for (int failing : new int[] {1, 3}) {
            AtomicInteger connects = new AtomicInteger();
            fx.beforeConnect = () -> {
                if (connects.incrementAndGet() == failing) {
                    throw new SQLException("connection refused");
                }
            };
            assertThat(fx.listInvites(p5)).as("第 %s 次连接失败", failing).isEqualTo(ListMyInvitesResponse.newBuilder()
                    .setErrorMessage(TipInfoMessage.newBuilder().setId(TeamTips.INTERNAL)).build());
            assertThat(connects).hasValue(failing);
        }
    }

    // ================================================================ 各 RPC 的检查次序与回包视图来源

    @Test
    void 建队_已在队回4003带自己当队长的视图_发号失败回4030空视图() {
        long p1 = fx.player(), p2 = fx.player();
        long tid = fx.create(p1);
        TeamResponse again = fx.createTeam(p1);
        requireCode(TeamTips.MEMBER_IN_TEAM, again);
        assertThat(again.getErrorMessage().getParametersList()).isEmpty();
        assertThat(again.getTeam().getTeamId()).isEqualTo(tid);
        assertThat(again.getTeam().getLeaderId()).as("客户端把 4003 且 leader 是自己当成功").isEqualTo(p1);

        fx.idError = new IllegalStateException("lease lost");
        TeamResponse noId = fx.createTeam(p2);
        requireCode(TeamTips.INTERNAL, noId);
        assertThat(noId.getTeam().getTeamId()).isZero();
        assertThat(fx.teamOf(p2)).isZero();
    }

    @Test
    void 申请_目标为0或自己4001带视图_自己在队4003_目标无队4013_成功回申请人自己的视图() {
        long p1 = fx.player(), p2 = fx.player(), p3 = fx.player();
        TeamResponse zero = fx.apply(p2, 0);
        requireCode(TeamTips.PLAYER_ID, zero);
        assertThat(zero.hasTeam()).as("目标为 0 的 4001 带视图（与缺身份的 4001 不同）").isTrue();
        requireCode(TeamTips.PLAYER_ID, fx.apply(p2, p2));

        TeamResponse noTeam = fx.apply(p2, p3);
        requireCode(TeamTips.NO_TEAM, noTeam);
        assertThat(noTeam.getTeam().getTeamId()).isZero();

        long tid = fx.create(p1);
        TeamResponse applied = fx.apply(p2, p1);
        requireCode(0, applied);
        assertThat(applied.getTeam().getTeamId()).as("申请人还没入队：自由读自己的视图").isZero();
        assertThat(fx.record(tid).getApplicationsList()).extracting(a -> a.getPlayerId()).containsExactly(p2);

        long own = fx.create(p3);
        TeamResponse inTeam = fx.apply(p3, p1);
        requireCode(TeamTips.MEMBER_IN_TEAM, inTeam);
        assertThat(inTeam.getErrorMessage().getParametersList()).isEmpty();
        assertThat(inTeam.getTeam().getTeamId()).isEqualTo(own);
    }

    @Test
    void 同意申请时申请人已入别队_回4003带申请人_自由读视图() {
        long p1 = fx.player(), p2 = fx.player();
        long tid = fx.create(p1);
        requireCode(0, fx.apply(p2, p1));
        long other = fx.create(p2);
        fx.takePushes();

        TeamResponse resp = fx.handle(p1, p2, true, tid);

        requireCode(TeamTips.MEMBER_IN_TEAM, resp);
        requireParam(p2, resp);
        assertThat(resp.getTeam().getTeamId()).isEqualTo(tid);
        assertThat(fx.teamOf(p2)).isEqualTo(other);
        assertThat(fx.takePushes()).isEmpty();
    }

    @Test
    void 邀请_前置检查早于绑定_离线4017_读会话故障4030_目标在队4003带目标() {
        long p1 = fx.player(), p2 = fx.player(), p3 = fx.player(), p4 = fx.player();
        long tid = fx.create(p1);

        fx.states.put(p2, SessionState.PRESENT);
        TeamResponse offline = fx.invite(p1, p2, tid);
        requireCode(TeamTips.TARGET_OFFLINE, offline);
        assertThat(offline.getTeam().getTeamId()).isEqualTo(tid);
        requireCode(TeamTips.TARGET_OFFLINE, fx.invite(p4, p2, 0)); // 调用者不在队时也先拿到 4017，而不是 4013

        fx.onlineCheckError = new Deadline.DependencyException("presence entry corrupted");
        requireCode(TeamTips.INTERNAL, fx.invite(p1, p3, tid));
        fx.onlineCheckError = null;

        fx.create(p3);
        TeamResponse inTeam = fx.invite(p1, p3, tid);
        requireCode(TeamTips.MEMBER_IN_TEAM, inTeam);
        requireParam(p3, inTeam);

        requireCode(TeamTips.PLAYER_ID, fx.invite(p1, p1, tid));
        TeamResponse unbound = fx.invite(p1, p4, tid + 1);
        requireCode(TeamTips.NO_TEAM, unbound);
        assertThat(unbound.getTeam().getTeamId()).isEqualTo(tid);
    }

    @Test
    void 被邀请人的待处理邀请到上限_回邀请超限带被邀请人_不写() {
        long invitee = fx.player();
        for (int i = 0; i < TeamLimits.MAX_PENDING_INVITES_PER_INVITEE; i++) {
            long leader = fx.player();
            requireCode(0, fx.invite(leader, invitee, fx.create(leader)));
        }
        long leader = fx.player();
        long tid = fx.create(leader);
        fx.takePushes();

        TeamResponse resp = fx.invite(leader, invitee, tid);

        requireCode(TeamTips.INVITE_LIMIT, resp);
        requireParam(invitee, resp);
        assertThat(fx.record(tid).getInvitesList()).isEmpty();
        assertThat(fx.takePushes()).isEmpty();
    }

    @Test
    void 应邀_team_id为0回4013带视图_接受成功回提交视图_队伍已解散回4013空视图() {
        long p1 = fx.player(), p5 = fx.player();
        TeamResponse zero = fx.respond(p5, 0, true);
        requireCode(TeamTips.NO_TEAM, zero);
        assertThat(zero.hasTeam()).isTrue();

        long tid = fx.create(p1);
        requireCode(0, fx.invite(p1, p5, tid));
        fx.takePushes();
        TeamResponse accepted = fx.respond(p5, tid, true);
        requireCode(0, accepted);
        assertThat(accepted.getTeam().getTeamId()).isEqualTo(tid);
        assertThat(accepted.getTeam().getMembershipEpoch()).isEqualTo(fx.epochOf(p5));
        requireSnapshot(onlyPush(), p1, TeamChangeReason.TEAM_CHANGE_REASON_MEMBER_JOINED);

        long p6 = fx.player(), p7 = fx.player();
        long gone = fx.create(p7);
        requireCode(0, fx.invite(p7, p6, gone));
        requireCode(0, fx.disband(p7, gone));
        TeamResponse missing = fx.respond(p6, gone, true);
        requireCode(TeamTips.NO_TEAM, missing);
        assertThat(missing.getTeam().getTeamId()).isZero();
        assertThat(fx.listInvites(p6).getInvitesList()).isEmpty();
    }

    @Test
    void 离队_踢人_转让的重放与拒绝语义() {
        long[] t = fx.team(3);
        long tid = t[0], p1 = t[1], p2 = t[2], p3 = t[3];

        // 用旧的 expected 离队：成功、不写，带当前视图
        List<String> before = fx.rows();
        TeamResponse stale = fx.leave(p2, tid + 1);
        requireCode(0, stale);
        assertThat(stale.getTeam().getTeamId()).isEqualTo(tid);
        assertThat(fx.rows()).isEqualTo(before);

        requireCode(TeamTips.KICK_SELF, fx.kick(p1, p1, tid));
        requireCode(TeamTips.KICK_NOT_LEADER, fx.kick(p2, p3, tid));
        TeamResponse self = fx.transfer(p1, p1, tid);
        requireCode(TeamTips.APPOINT_SELF, self);
        assertThat(self.getTeam().getTeamId()).as("规则拒绝：同源快照视图").isEqualTo(tid);

        // 转让给不在线的成员：4024 带成员（转让目标要求 ONLINE，PRESENT 也不行）
        fx.states.put(p3, SessionState.PRESENT);
        TeamResponse offline = fx.transfer(p1, p3, tid);
        requireCode(TeamTips.MEMBER_OFFLINE, offline);
        requireParam(p3, offline);
        fx.states.put(p3, SessionState.ONLINE);

        requireCode(0, fx.kick(p1, p3, tid));
        TeamResponse replay = fx.kick(p1, p3, tid);
        requireCode(TeamTips.MEMBER_NOT_IN_TEAM, replay);
        requireParam(p3, replay);
        TeamResponse kickZero = fx.kick(p1, 0, tid);
        requireCode(TeamTips.MEMBER_NOT_IN_TEAM, kickZero);
        assertThat(kickZero.getErrorMessage().getParametersList()).isEmpty();

        // 转让：除调用者外全员收 LEADER_TRANSFERRED
        fx.takePushes();
        TeamResponse transferred = fx.transfer(p1, p2, tid);
        requireCode(0, transferred);
        assertThat(transferred.getTeam().getLeaderId()).isEqualTo(p2);
        assertThat(requireSnapshot(onlyPush(), p2, TeamChangeReason.TEAM_CHANGE_REASON_LEADER_TRANSFERRED).getActorId()).isEqualTo(p2);

        // 最后一人离队即解散：回空视图（新 epoch），没有快照收件人
        requireCode(0, fx.leave(p1, tid));
        fx.takePushes();
        TeamResponse last = fx.leave(p2, tid);
        requireCode(0, last);
        assertThat(last.getTeam().getTeamId()).isZero();
        assertThat(last.getTeam().getMembershipEpoch()).isEqualTo(fx.epochOf(p2));
        assertThat(fx.record(tid)).isNull();
        assertThat(fx.takePushes()).isEmpty();
    }

    // ================================================================ 组队语音

    @Test
    void 语音凭证请求没有请求号也受理_没配置回功能未开放_配置后按所在队伍签发() {
        long p1 = fx.player();
        long tid = fx.create(p1);
        RequestTeamVoiceTokenRequest.Builder request = RequestTeamVoiceTokenRequest.newBuilder()
                .setPlatform(TeamVoicePlatform.TEAM_VOICE_PLATFORM_LIVEKIT);
        assertThat(fx.service.requestTeamVoiceToken(actor(p1), request.setExpectedTeamId(tid).build(), deadline())
                .getErrorMessage().getId()).isEqualTo(CommonErrorTip.common_error.kFeatureUnavailable_VALUE);

        fx = new TeamServiceFixture(new TeamVoiceIssuer(new TeamVoiceIssuer.Config(true, 600L, "tv", "salt-0123456789abcdef",
                "wss://voice.example.com", "LK_KEY", "LK_SECRET_0123456789", "", "", "", ""), null, Clock.systemUTC()));
        long p2 = fx.player();
        long mine = fx.create(p2);
        assertThat(fx.get(p2, GetMyTeamRequest.getDefaultInstance()).getTeam().getVoiceSupported()).isTrue();
        RequestTeamVoiceTokenResponse token = fx.service.requestTeamVoiceToken(actor(p2),
                request.setExpectedTeamId(mine).build(), deadline());
        assertThat(token.hasErrorMessage()).isFalse();
        assertThat(token.getTeamId()).isEqualTo(mine);
        assertThat(token.getMembershipEpoch()).isEqualTo(fx.epochOf(p2));
        assertThat(token.getLivekit().getAccessToken()).isNotEmpty();
        assertThat(fx.service.requestTeamVoiceToken(actor(p2), request.setExpectedTeamId(mine + 1).build(), deadline())
                .getErrorMessage().getId()).isEqualTo(TeamTips.NO_TEAM);
    }
}
