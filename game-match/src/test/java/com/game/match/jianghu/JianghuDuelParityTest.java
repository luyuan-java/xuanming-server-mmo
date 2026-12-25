package com.game.match.jianghu;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.proto.SessionContext;
import com.game.match.dispatch.MatchMethods;
import com.game.match.jianghu.JianghuDuelService.ResultOutcome;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.game.proto.JianghuDuelBattleContext;
import com.game.proto.chat.PublishSystemWorldNoticeRequest;
import com.game.proto.chat.SystemWorldNoticeTemplate;
import com.game.proto.eBattleOutcome;
import com.game.proto.match.ConfirmJianghuDuelMemberRequest;
import com.game.proto.match.CreateJianghuDuelInviteRequest;
import com.game.proto.match.DismissJianghuGrudgeRequest;
import com.game.proto.match.JianghuDuelInviteS2C;
import com.game.proto.match.JianghuDuelInviteState;
import com.game.proto.match.JianghuDuelInviteView;
import com.game.proto.match.JianghuDuelStatusS2C;
import com.game.proto.match.JianghuWritTier;
import com.game.proto.match.MatchMode;
import com.game.proto.match.RespondJianghuDuelInviteRequest;
import com.game.table.JianghuErrorTip;
import com.google.protobuf.MessageLite;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** 江湖恩怨与天墉生死状一期 Java 双版对账单测：1V1/3V3 双阶段确认、冷却、拉黑、宿敌连胜/终结播报、一笔勾销重现与 VOID 单次退银两。 */
class JianghuDuelParityTest {

    private static SessionContext session(long playerId) {
        return SessionContext.newBuilder().setPlayerId(playerId).setAccount("acc_" + playerId).setOwnerRevision(1L).build();
    }

    @Test
    void fullFlow_1v1_3v3_StreakNotices_DismissAndVoidSingleRefund() throws Exception {
        AtomicLong clock = new AtomicLong(1_730_000_000_000L);
        AtomicLong ids = new AtomicLong(100L);
        List<PublishSystemWorldNoticeRequest> notices = new ArrayList<>();
        Map<Long, List<Long>> teams = Map.of(
                1001L, List.of(1001L, 1002L, 1003L),
                2001L, List.of(2001L, 2002L, 2003L));
        boolean[] blocked = {false};

        JianghuDuelService svc = new JianghuDuelService(
                () -> null,
                new JianghuDuelService.Ports() {
                    @Override
                    public JianghuDuelService.SocialRelationCheck checkSocialRelations(List<Long> sideA, List<Long> sideB) {
                        return new JianghuDuelService.SocialRelationCheck(blocked[0], false);
                    }

                    @Override
                    public long launchBattle(JianghuDuelInviteView invite, JianghuDuelBattleContext duelContext) {
                        return 88000L + invite.getDuelInviteId();
                    }

                    @Override
                    public void publishWorldNotice(PublishSystemWorldNoticeRequest request) {
                        notices.add(request);
                    }
                },
                JianghuDuelStore.inMemory(teams), clock::get,
                ids::incrementAndGet);

        // 1. 拉黑直接拒绝
        blocked[0] = true;
        var blockedResp = svc.createInvite(session(1001L), CreateJianghuDuelInviteRequest.newBuilder()
                .setTargetPlayerId(2001L).setWritTier(JianghuWritTier.JIANGHU_WRIT_TIER_SILVER).build());
        assertThat(blockedResp.getErrorMessage().getId())
                .isEqualTo(JianghuErrorTip.jianghu_error.kJianghuBlockedByPeer_VALUE);
        blocked[0] = false;

        // 2. 3V3 两阶段确认，目标队 2002 拒绝 -> ABORTED（0 开局）
        var invResp = svc.createInvite(session(1001L), CreateJianghuDuelInviteRequest.newBuilder()
                .setTargetPlayerId(2001L).setWritTier(JianghuWritTier.JIANGHU_WRIT_TIER_GOLD_ITEM).build());
        assertThat(invResp.getErrorMessage().getId()).isZero();
        assertThat(invResp.getInvite().getState())
                .isEqualTo(JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_AWAITING_CHALLENGER_TEAM);
        long invId = invResp.getInvite().getDuelInviteId();

        // 同目标 5 分钟冷却拦截
        var cdResp = svc.createInvite(session(1001L), CreateJianghuDuelInviteRequest.newBuilder()
                .setTargetPlayerId(2001L).setWritTier(JianghuWritTier.JIANGHU_WRIT_TIER_SILVER).build());
        assertThat(cdResp.getErrorMessage().getId())
                .isEqualTo(JianghuErrorTip.jianghu_error.kJianghuSameTargetCooldown_VALUE);

        svc.confirmMember(session(1002L), ConfirmJianghuDuelMemberRequest.newBuilder().setDuelInviteId(invId).setAgree(true).build());
        var afterSideA = svc.confirmMember(session(1003L), ConfirmJianghuDuelMemberRequest.newBuilder().setDuelInviteId(invId).setAgree(true).build());
        assertThat(afterSideA.getInvite().getState())
                .isEqualTo(JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_PENDING_TARGET);

        var afterTargetCap = svc.respondInvite(session(2001L), RespondJianghuDuelInviteRequest.newBuilder().setDuelInviteId(invId).setAccept(true).build());
        assertThat(afterTargetCap.getInvite().getState())
                .isEqualTo(JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_AWAITING_TARGET_TEAM);

        var afterDecline = svc.confirmMember(session(2002L), ConfirmJianghuDuelMemberRequest.newBuilder().setDuelInviteId(invId).setAgree(false).build());
        assertThat(afterDecline.getInvite().getState())
                .isEqualTo(JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_ABORTED);

        // 3. 3 连胜触发高光播报 -> 一笔勾销 -> 第 4 场对手翻盘自动重现并触发终结连胜播报
        for (long b = 1; b <= 3; b++) {
            assertThat(svc.applyBattleResult(makeResult(b, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 6))).isEqualTo(ResultOutcome.APPLIED);
        }
        assertThat(notices).anyMatch(n ->
                n.getTemplateId() == SystemWorldNoticeTemplate.SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_STREAK_MILESTONE
                        && n.getStreakCount() == 3);

        var dismiss = svc.dismissGrudge(session(1001L), DismissJianghuGrudgeRequest.newBuilder().setPeerPlayerId(2001L).build());
        assertThat(dismiss.getErrorMessage().getId()).isZero();
        assertThat(svc.listGrudges(session(1001L)).getGrudgesList()).isEmpty();
        assertThat(svc.listGrudges(session(2001L)).getGrudgesList()).hasSize(1);

        assertThat(svc.applyBattleResult(makeResult(4L, eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN, 9))).isEqualTo(ResultOutcome.APPLIED);
        var revived = svc.listGrudges(session(1001L)).getGrudgesList();
        assertThat(revived).hasSize(1);
        assertThat(revived.get(0).getWins()).isEqualTo(3);
        assertThat(revived.get(0).getLosses()).isEqualTo(1);
        assertThat(notices).anyMatch(n ->
                n.getTemplateId() == SystemWorldNoticeTemplate.SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_STREAK_BROKEN
                        && n.getStreakCount() == 3);

        // 4. VOID 异常局严格禁止 match 侧再发退款邮件（单通道防双退银两：仅由 scene JianghuService 退还）
        BattleResultEvent voidEv = makeResult(99L, eBattleOutcome.BATTLE_OUTCOME_VOID, 0);
        assertThat(svc.applyBattleResult(voidEv)).isEqualTo(ResultOutcome.IGNORED);
        assertThat(java.util.Arrays.stream(JianghuDuelService.Ports.class.getDeclaredMethods())
                .map(java.lang.reflect.Method::getName)).doesNotContain("sendSilverRefundMail");

        // 5. 未知 writ_tier 不得抛 NPE
        BattleResultEvent unknownTier = makeResult(100L, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 4).toBuilder()
                .setJianghuDuelContext(makeResult(100L, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 4)
                        .getJianghuDuelContext().toBuilder().setWritTier(999).build())
                .build();
        assertThat(svc.applyBattleResult(unknownTier)).isEqualTo(ResultOutcome.APPLIED);
    }

    @Test
    void hardening_NonLeader_ZeroId_LaunchFailureAndTargetBusyOnConfirm() {
        AtomicLong clock = new AtomicLong(1_730_000_000_000L);
        AtomicLong nextId = new AtomicLong(0L);
        long[] nextBattleId = {0L};
        Map<Long, List<Long>> teams = Map.of(
                1001L, List.of(1001L, 1002L),
                1002L, List.of(1001L, 1002L),
                3001L, List.of(3001L, 3002L),
                2001L, List.of(2001L, 2002L));

        JianghuDuelService svc = new JianghuDuelService(
                () -> null,
                new JianghuDuelService.Ports() {
                    @Override
                    public long launchBattle(JianghuDuelInviteView invite, JianghuDuelBattleContext duelContext) {
                        return nextBattleId[0];
                    }
                },
                JianghuDuelStore.inMemory(teams), clock::get,
                nextId::get);

        // 1. 非队长 1002 发起组队约战被拒
        var nonLeader = svc.createInvite(session(1002L), CreateJianghuDuelInviteRequest.newBuilder()
                .setTargetPlayerId(2001L).setWritTier(JianghuWritTier.JIANGHU_WRIT_TIER_SILVER).build());
        assertThat(nonLeader.getErrorMessage().getId())
                .isEqualTo(JianghuErrorTip.jianghu_error.kJianghuNotInviteParticipant_VALUE);

        // 2. 发号器返回 0 拒绝落入 invites[0]
        var zeroId = svc.createInvite(session(1001L), CreateJianghuDuelInviteRequest.newBuilder()
                .setTargetPlayerId(2001L).setWritTier(JianghuWritTier.JIANGHU_WRIT_TIER_SILVER).build());
        assertThat(zeroId.getErrorMessage().getId())
                .isEqualTo(JianghuErrorTip.jianghu_error.kJianghuServiceBusy_VALUE);

        // 3. 两个挑战队先后对同一目标队建单：A 队先全员确认进入 PENDING_TARGET 后，B 队再全员确认必须被 targetBusy 拦阻
        nextId.set(501L);
        var invA = svc.createInvite(session(1001L), CreateJianghuDuelInviteRequest.newBuilder()
                .setTargetPlayerId(2001L).setWritTier(JianghuWritTier.JIANGHU_WRIT_TIER_SILVER).build());
        nextId.set(502L);
        var invB = svc.createInvite(session(3001L), CreateJianghuDuelInviteRequest.newBuilder()
                .setTargetPlayerId(2001L).setWritTier(JianghuWritTier.JIANGHU_WRIT_TIER_SILVER).build());
        assertThat(invA.getErrorMessage().getId()).isZero();
        assertThat(invB.getErrorMessage().getId()).isZero();

        var aReady = svc.confirmMember(session(1002L),
                ConfirmJianghuDuelMemberRequest.newBuilder().setDuelInviteId(501L).setAgree(true).build());
        assertThat(aReady.getInvite().getState())
                .isEqualTo(JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_PENDING_TARGET);

        var bBlocked = svc.confirmMember(session(3002L),
                ConfirmJianghuDuelMemberRequest.newBuilder().setDuelInviteId(502L).setAgree(true).build());
        assertThat(bBlocked.getErrorMessage().getId())
                .isEqualTo(JianghuErrorTip.jianghu_error.kJianghuInvitePendingOrExpired_VALUE);
        assertThat(bBlocked.getInvite().getState())
                .isEqualTo(JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_ABORTED);

        // 4. launchBattle 返回 0：不得标 MATCHED，必须置 ABORTED 并回繁忙错误码
        svc.respondInvite(session(2001L),
                RespondJianghuDuelInviteRequest.newBuilder().setDuelInviteId(501L).setAccept(true).build());
        nextBattleId[0] = 0L;
        var failedLaunch = svc.confirmMember(session(2002L),
                ConfirmJianghuDuelMemberRequest.newBuilder().setDuelInviteId(501L).setAgree(true).build());
        assertThat(failedLaunch.getErrorMessage().getId())
                .isEqualTo(JianghuErrorTip.jianghu_error.kJianghuServiceBusy_VALUE);
        assertThat(failedLaunch.getInvite().getState())
                .isEqualTo(JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_ABORTED);
        assertThat(failedLaunch.getInvite().getBattleId()).isZero();
    }

    @Test
    void 发单人尚有未结清待退银两时前置返回40014() {
        JianghuDuelService.Ports pendingPorts = new JianghuDuelService.Ports() {
            @Override
            public JianghuDuelService.EligibilityCheck checkSceneEligibility(
                    List<Long> sideA, List<Long> sideB, long payerId, JianghuWritTier tier) {
                return new JianghuDuelService.EligibilityCheck(false, false, true, true);
            }
        };
        JianghuDuelService svc = new JianghuDuelService(() -> null, pendingPorts, () -> 1_730_000_000_000L, () -> 901L);
        var resp = svc.createInvite(session(1001L), CreateJianghuDuelInviteRequest.newBuilder()
                .setTargetPlayerId(2001L).setWritTier(JianghuWritTier.JIANGHU_WRIT_TIER_SILVER).build());
        assertThat(resp.getErrorMessage().getId())
                .isEqualTo(JianghuErrorTip.jianghu_error.kJianghuDuelSilverFeePending_VALUE);
    }

    @Test
    void 江湖生死状分队前后半拆阵营_开局计划携带上下文且RatingStore分流结算不碰Elo() throws Exception {
        // 1. TeamAssignment 必须把 MATCH_MODE_JIANGHU_DUEL 前半置 0、后半置 1
        assertThat(com.game.match.gather.TeamAssignment.assign(
                MatchMode.MATCH_MODE_JIANGHU_DUEL, 777L, List.of(1001L, 1002L, 2001L, 2002L), Map.of()))
                .containsExactly(0, 0, 1, 1);

        // 2. GatherPlan.jianghuDuel 携带 JianghuDuelBattleContext
        JianghuDuelBattleContext ctx = JianghuDuelBattleContext.newBuilder()
                .setDuelInviteId(777L).setChallengerCaptainId(1001L).setTargetCaptainId(2001L).setTeamSize(1).build();
        com.game.match.gather.GatherPlan plan = com.game.match.gather.GatherPlan.jianghuDuel(
                0, List.of(1001L, 2001L), 8888L, ctx);
        assertThat(plan.mode()).isEqualTo(MatchMode.MATCH_MODE_JIANGHU_DUEL);
        assertThat(plan.presetBattleId()).isEqualTo(8888L);
        assertThat(plan.jianghuDuelContext()).isEqualTo(ctx);

        // 3. RatingStore 将 MATCH_MODE_JIANGHU_DUEL 分流至 JianghuDuelService，且幂等去重、不触碰 Elo 表
        try (com.game.match.rating.RatingTestDatabase db = com.game.match.rating.RatingTestDatabase.h2()) {
            JianghuDuelService duelService = new JianghuDuelService(
                    () -> null, new JianghuDuelService.Ports() { }, () -> 1_730_000_000_000L, () -> 1L);
            com.game.match.rating.RatingStore ratingStore = new com.game.match.rating.RatingStore(
                    com.game.match.rating.RatingStore.connections(db.dataSource),
                    cfg -> 0,
                    new com.game.match.metrics.MatchMetrics(
                            new io.micrometer.core.instrument.simple.SimpleMeterRegistry(),
                            new com.game.match.metrics.MetricLabels(id -> true)),
                    () -> 1_730_000_000_000L)
                    .withJianghuDuelService(duelService);
            BattleResultEvent ev = makeResult(9001L, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 6).toBuilder()
                    .addTeams(com.game.proto.contracts.kafka.BattleResultTeam.newBuilder().setTeamIndex(0).addPlayerIds(1001L))
                    .addTeams(com.game.proto.contracts.kafka.BattleResultTeam.newBuilder().setTeamIndex(1).addPlayerIds(2001L))
                    .build();
            assertThat(ratingStore.apply(ev).outcome()).isEqualTo(com.game.match.rating.RatingStore.Outcome.APPLIED);
            assertThat(ratingStore.apply(ev).outcome()).isEqualTo(com.game.match.rating.RatingStore.Outcome.DUPLICATE);
            var grudges = duelService.listGrudges(session(1001L));
            assertThat(grudges.getGrudgesCount()).isEqualTo(1);
            assertThat(grudges.getGrudges(0).getWins()).isEqualTo(1);
        }
    }

    /** 记下推送的端口替身：{@code "玩家:invite"} 或 {@code "玩家:原因码"}。 */
    private static class Recorder implements JianghuDuelService.Ports {
        final List<String> pushes = new ArrayList<>();
        final List<PublishSystemWorldNoticeRequest> notices = new ArrayList<>();
        boolean friendDown;

        @Override
        public JianghuDuelService.SocialRelationCheck checkSocialRelations(List<Long> sideA, List<Long> sideB) {
            if (friendDown) {
                throw new IllegalStateException("friend service is down");
            }
            return new JianghuDuelService.SocialRelationCheck(false, false);
        }

        @Override
        public long launchBattle(JianghuDuelInviteView invite, JianghuDuelBattleContext duelContext) {
            assertThat(duelContext.getChallengerCaptainOwnerRevision()).isEqualTo(1L);
            assertThat(duelContext.getTargetCaptainOwnerRevision()).isEqualTo(1L);
            return 88001L;
        }

        @Override
        public void push(long playerId, String method, MessageLite body) {
            boolean invite = method.equals(MatchMethods.NOTIFY_JIANGHU_DUEL_INVITE);
            assertThat(invite ? ((JianghuDuelInviteS2C) body).hasInvite() : ((JianghuDuelStatusS2C) body).hasInvite()).isTrue();
            pushes.add(playerId + ":" + (invite ? "invite" : ((JianghuDuelStatusS2C) body).getReasonCode()));
        }

        @Override
        public void publishWorldNotice(PublishSystemWorldNoticeRequest request) {
            notices.add(request);
        }

        List<String> drain() {
            List<String> out = List.copyOf(pushes);
            pushes.clear();
            return out;
        }
    }

    private static Map<Long, List<Long>> twoTeams() {
        return new HashMap<>(Map.of(1001L, List.of(1001L, 1002L), 2001L, List.of(2001L, 2002L)));
    }

    private static CreateJianghuDuelInviteRequest silverTo(long targetId) {
        return CreateJianghuDuelInviteRequest.newBuilder().setTargetPlayerId(targetId).setWritTier(JianghuWritTier.JIANGHU_WRIT_TIER_SILVER).build();
    }

    private static ConfirmJianghuDuelMemberRequest agree(long inviteId) {
        return ConfirmJianghuDuelMemberRequest.newBuilder().setDuelInviteId(inviteId).setAgree(true).build();
    }

    private static RespondJianghuDuelInviteRequest accept(long inviteId) {
        return RespondJianghuDuelInviteRequest.newBuilder().setDuelInviteId(inviteId).setAccept(true).build();
    }

    @Test
    void 每一步都推给该知道的人_好友服不可用时不开战且战书保持原样() {
        Recorder ports = new Recorder();
        JianghuDuelService svc = new JianghuDuelService(() -> null, ports, JianghuDuelStore.inMemory(twoTeams()), () -> 1_730_000_000_000L, () -> 601L);

        assertThat(svc.createInvite(session(1001L), silverTo(2001L)).hasErrorMessage()).isFalse();
        assertThat(ports.drain()).containsExactly("1002:invite");
        svc.confirmMember(session(1002L), agree(601L));
        assertThat(ports.drain()).containsExactly("2001:invite", "1001:sent_to_target", "1002:sent_to_target");
        // 不是目标队长的人先看身份再看状态，回包带着战书现状
        var stranger = svc.respondInvite(session(1002L), accept(601L));
        assertThat(stranger.getErrorMessage().getId()).isEqualTo(JianghuErrorTip.jianghu_error.kJianghuNotInviteParticipant_VALUE);
        assertThat(stranger.getInvite().getDuelInviteId()).isEqualTo(601L);
        svc.respondInvite(session(2001L), accept(601L));
        assertThat(ports.drain()).containsExactly("2002:invite", "1001:awaiting_target_team", "1002:awaiting_target_team");

        ports.friendDown = true;
        var busy = svc.confirmMember(session(2002L), agree(601L));
        assertThat(busy.getErrorMessage().getId()).isEqualTo(JianghuErrorTip.jianghu_error.kJianghuServiceBusy_VALUE);
        assertThat(ports.drain()).isEmpty();
        ports.friendDown = false;
        var matched = svc.confirmMember(session(2002L), agree(601L));
        assertThat(matched.getInvite().getState()).isEqualTo(JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_MATCHED);
        assertThat(ports.drain()).containsExactly("1001:matched", "1002:matched", "2001:matched", "2002:matched");
    }

    @Test
    void 等待期间队伍换了人整张战书作废() {
        Map<Long, List<Long>> teams = twoTeams();
        Recorder ports = new Recorder();
        AtomicLong ids = new AtomicLong(700L);
        AtomicLong clock = new AtomicLong(1_730_000_000_000L);
        JianghuDuelService svc = new JianghuDuelService(() -> null, ports, JianghuDuelStore.inMemory(teams), clock::get, ids::incrementAndGet);

        svc.createInvite(session(1001L), silverTo(2001L));
        teams.put(1001L, List.of(1001L, 1003L));
        var changed = svc.confirmMember(session(1002L), agree(701L));
        assertThat(changed.getErrorMessage().getId()).isEqualTo(JianghuErrorTip.jianghu_error.kJianghuTeamChangedAborted_VALUE);
        assertThat(changed.getInvite().getState()).isEqualTo(JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_ABORTED);
        assertThat(ports.drain()).containsExactly("1002:invite", "1001:team_changed", "1002:team_changed", "2001:team_changed", "2002:team_changed");

        // 目标方应战时对方已经换了队长
        clock.addAndGet(301_000L);
        svc.createInvite(session(1001L), silverTo(2001L));
        svc.confirmMember(session(1003L), agree(702L));
        teams.put(1001L, List.of(1003L, 1001L));
        assertThat(svc.respondInvite(session(2001L), accept(702L)).getErrorMessage().getId())
                .isEqualTo(JianghuErrorTip.jianghu_error.kJianghuTeamChangedAborted_VALUE);
    }

    @Test
    void 没取到名字不播公告也不冲掉恩怨录里已知的名字_没冻结归属不入账() throws Exception {
        Recorder ports = new Recorder();
        JianghuDuelService svc = new JianghuDuelService(() -> null, ports, () -> 1_730_000_000_000L, () -> 1L);
        assertThat(svc.applyBattleResult(makeResult(1L, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 6))).isEqualTo(ResultOutcome.APPLIED);
        assertThat(ports.notices).hasSize(1);

        BattleResultEvent second = makeResult(2L, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 6);
        BattleResultEvent nameless = second.toBuilder().setJianghuDuelContext(
                second.getJianghuDuelContext().toBuilder().setTargetCaptainName("")).build();
        assertThat(svc.applyBattleResult(nameless)).isEqualTo(ResultOutcome.APPLIED);
        svc.publishDuelStarted(2L, nameless.getJianghuDuelContext());
        assertThat(ports.notices).hasSize(1);
        assertThat(svc.listGrudges(session(1001L)).getGrudges(0).getPeerName()).isEqualTo("墨渊");

        BattleResultEvent third = makeResult(3L, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 6);
        assertThat(svc.applyBattleResult(third.toBuilder().setJianghuDuelContext(
                third.getJianghuDuelContext().toBuilder().clearTargetCaptainOwnerRevision()).build())).isEqualTo(ResultOutcome.IGNORED);
        assertThat(svc.listGrudges(session(1001L)).getGrudges(0).getWins()).isEqualTo(2);
    }

    private static BattleResultEvent makeResult(long battleId, eBattleOutcome outcome, int rounds) {
        return BattleResultEvent.newBuilder()
                .setBattleId(battleId)
                .setMatchMode(MatchMode.MATCH_MODE_JIANGHU_DUEL_VALUE)
                .setOutcome(outcome)
                .setTotalRounds(rounds)
                .setFinishedAtMs(1_730_000_000_000L + battleId)
                .setJianghuDuelContext(JianghuDuelBattleContext.newBuilder()
                        .setDuelInviteId(500L + battleId)
                        .setWritTier(JianghuWritTier.JIANGHU_WRIT_TIER_SILVER_VALUE)
                        .setChallengerCaptainId(1001L)
                        .setChallengerCaptainName("清风")
                        .setChallengerCaptainOwnerRevision(1L)
                        .setTargetCaptainId(2001L)
                        .setTargetCaptainName("墨渊")
                        .setTargetCaptainOwnerRevision(1L)
                        .setTeamSize(1)
                        .build())
                .build();
    }
}
