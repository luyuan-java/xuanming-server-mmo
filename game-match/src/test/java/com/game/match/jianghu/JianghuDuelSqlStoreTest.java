package com.game.match.jianghu;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.api.proto.SessionContext;
import com.game.match.activity.RemovedRolePurge;
import com.game.match.jianghu.JianghuDuelService.ResultOutcome;
import com.game.match.jianghu.JianghuDuelStore.TeamRoster;
import com.game.match.rating.RatingTestDatabase;
import com.game.proto.JianghuDuelBattleContext;
import com.game.proto.chat.PublishSystemWorldNoticeRequest;
import com.game.proto.chat.SystemWorldNoticeTemplate;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.game.proto.eBattleOutcome;
import com.game.proto.match.ConfirmJianghuDuelMemberRequest;
import com.game.proto.match.CreateJianghuDuelInviteRequest;
import com.game.proto.match.DismissJianghuGrudgeRequest;
import com.game.proto.match.JianghuDuelInviteState;
import com.game.proto.match.JianghuDuelInviteView;
import com.game.proto.match.JianghuWritTier;
import com.game.proto.match.MatchMode;
import com.game.proto.match.RespondJianghuDuelInviteRequest;
import com.game.proto.team.TeamMemberRecord;
import com.game.proto.team.TeamRecord;
import com.game.table.JianghuErrorTip;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/** 江湖生死状 SQL 权威持久化、防重复入账闸门（r2-jh#3）、裁剪上限与 7 天删角全表清理集成测试。 */
class JianghuDuelSqlStoreTest {

    private static SessionContext session(long playerId, long ownerRev) {
        return SessionContext.newBuilder()
                .setPlayerId(playerId)
                .setAccount("acc_" + playerId)
                .setOwnerRevision(ownerRev)
                .build();
    }

    private static BattleResultEvent battleEvent(long battleId, long capA, long capB, eBattleOutcome outcome, long finishedMs) {
        return BattleResultEvent.newBuilder()
                .setBattleId(battleId)
                .setMatchMode(MatchMode.MATCH_MODE_JIANGHU_DUEL_VALUE)
                .setOutcome(outcome)
                .setTotalRounds(5)
                .setFinishedAtMs(finishedMs)
                .setJianghuDuelContext(JianghuDuelBattleContext.newBuilder()
                        .setDuelInviteId(battleId + 10_000L)
                        .setWritTier(JianghuWritTier.JIANGHU_WRIT_TIER_SILVER_VALUE)
                        .setChallengerCaptainId(capA)
                        .setChallengerCaptainName("剑客" + capA)
                        .setChallengerCaptainOwnerRevision(1L)
                        .setTargetCaptainId(capB)
                        .setTargetCaptainName("刀客" + capB)
                        .setTargetCaptainOwnerRevision(1L)
                        .setTeamSize(1)
                        .build())
                .build();
    }

    /** 队伍由测试给定，不在表里的人就是没有队伍；真的权威表另测。 */
    private static JdbcJianghuDuelStore store(DataSource ds, Map<Long, List<Long>> teams) {
        return new JdbcJianghuDuelStore(ds, (c, playerId) -> {
            List<Long> team = teams.get(playerId);
            return team == null ? TeamRoster.solo(playerId) : new TeamRoster(team.get(0), team.get(0), team);
        });
    }

    private static long queryCount(DataSource ds, String sql, Object... args) throws Exception {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    @Test
    void 跨副本与重启后战书确认_成局返还每日次数与启动失败回滚ABORTED() throws Exception {
        try (RatingTestDatabase db = RatingTestDatabase.h2()) {
            AtomicLong clock = new AtomicLong(1_760_000_000_000L);
            AtomicLong idGen = new AtomicLong(5000L);
            Map<Long, List<Long>> teams = Map.of(
                    1001L, List.of(1001L, 1002L),
                    1002L, List.of(1001L, 1002L),
                    2001L, List.of(2001L, 2002L),
                    2002L, List.of(2001L, 2002L));
            JdbcJianghuDuelStore store = store(db.dataSource, teams);
            long[] nextBattleId = {99001L};

            JianghuDuelService.Ports ports = new JianghuDuelService.Ports() {
                @Override
                public long launchBattle(JianghuDuelInviteView invite, JianghuDuelBattleContext duelContext) {
                    return nextBattleId[0];
                }
            };

            // 副本 1 发单
            JianghuDuelService pod1 = new JianghuDuelService(() -> null, ports, store, clock::get, idGen::incrementAndGet);
            var created = pod1.createInvite(session(1001L, 1L), CreateJianghuDuelInviteRequest.newBuilder()
                    .setTargetPlayerId(2001L).setWritTier(JianghuWritTier.JIANGHU_WRIT_TIER_SILVER).build());
            assertThat(created.getErrorMessage().getId()).isZero();
            long inviteId = created.getInvite().getDuelInviteId();

            // 副本 2（模拟重启或另一 Pod）继续确认并开战
            JianghuDuelService pod2 = new JianghuDuelService(() -> null, ports, store, clock::get, idGen::incrementAndGet);
            // 队员通过 listGrudges 也能看到在途组队战书
            assertThat(pod2.listGrudges(session(1002L, 1L)).getActiveInvitesList())
                    .extracting(JianghuDuelInviteView::getDuelInviteId).containsExactly(inviteId);

            var sideAReady = pod2.confirmMember(session(1002L, 1L),
                    ConfirmJianghuDuelMemberRequest.newBuilder().setDuelInviteId(inviteId).setAgree(true).build());
            assertThat(sideAReady.getInvite().getState())
                    .isEqualTo(JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_PENDING_TARGET);

            var targetAccepted = pod2.respondInvite(session(2001L, 1L),
                    RespondJianghuDuelInviteRequest.newBuilder().setDuelInviteId(inviteId).setAccept(true).build());
            assertThat(targetAccepted.getInvite().getState())
                    .isEqualTo(JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_AWAITING_TARGET_TEAM);

            var matched = pod2.confirmMember(session(2002L, 1L),
                    ConfirmJianghuDuelMemberRequest.newBuilder().setDuelInviteId(inviteId).setAgree(true).build());
            assertThat(matched.getErrorMessage().getId()).isZero();
            assertThat(matched.getInvite().getState()).isEqualTo(JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_MATCHED);
            assertThat(matched.getInvite().getBattleId()).isEqualTo(99001L);

            // 成局后每日未成局计数已返还归零
            assertThat(queryCount(db.dataSource,
                    "SELECT daily_unmatched_count FROM match_jianghu_duel_cooldown WHERE challenger_player_id=1001 AND target_player_id=0"))
                    .isZero();

            // 冷却过期后再次发起 1v1 战书，launchBattle 返回 0 必须把已抢占的 MATCHED 回滚为 ABORTED
            clock.addAndGet(301_000L);
            JianghuDuelService soloPod = new JianghuDuelService(() -> null,
                    new JianghuDuelService.Ports() {
                        @Override
                        public long launchBattle(JianghuDuelInviteView invite, JianghuDuelBattleContext duelContext) {
                            return 0L;
                        }
                    }, store, clock::get, idGen::incrementAndGet);
            var soloInv = soloPod.createInvite(session(3001L, 1L), CreateJianghuDuelInviteRequest.newBuilder()
                    .setTargetPlayerId(4001L).setWritTier(JianghuWritTier.JIANGHU_WRIT_TIER_SILVER).build());
            long soloId = soloInv.getInvite().getDuelInviteId();
            var failed = soloPod.respondInvite(session(4001L, 1L),
                    RespondJianghuDuelInviteRequest.newBuilder().setDuelInviteId(soloId).setAccept(true).build());
            assertThat(failed.getErrorMessage().getId()).isEqualTo(JianghuErrorTip.jianghu_error.kJianghuServiceBusy_VALUE);
            assertThat(failed.getInvite().getState()).isEqualTo(JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_ABORTED);
            assertThat(queryCount(db.dataSource,
                    "SELECT state FROM match_jianghu_duel_invitation WHERE duel_invite_id=?", soloId))
                    .isEqualTo(JianghuDuelInviteState.JIANGHU_DUEL_INVITE_STATE_ABORTED_VALUE);
        }
    }

    @Test
    void 应战落库归属修订号_权威队伍行缺失时报错而不当成没有队伍() throws Exception {
        try (RatingTestDatabase db = RatingTestDatabase.h2(); Connection c = db.dataSource.getConnection(); var st = c.createStatement()) {
            JianghuDuelService svc = new JianghuDuelService(() -> null, new JianghuDuelService.Ports() {
                @Override
                public long launchBattle(JianghuDuelInviteView invite, JianghuDuelBattleContext duelContext) {
                    return 1L;
                }
            }, store(db.dataSource, Map.of()), () -> 1_760_000_000_000L, () -> 811L);
            svc.createInvite(session(1001L, 3L), CreateJianghuDuelInviteRequest.newBuilder()
                    .setTargetPlayerId(2001L).setWritTier(JianghuWritTier.JIANGHU_WRIT_TIER_SILVER).build());
            svc.respondInvite(session(2001L, 7L), RespondJianghuDuelInviteRequest.newBuilder().setDuelInviteId(811L).setAccept(true).build());
            assertThat(queryCount(db.dataSource, "SELECT target_revision FROM match_jianghu_duel_invitation WHERE duel_invite_id=811")).isEqualTo(7L);

            st.execute("CREATE TABLE team_member_authority(player_id NUMERIC(20) PRIMARY KEY,team_id NUMERIC(20))");
            st.execute("CREATE TABLE team_authority(team_id NUMERIC(20) PRIMARY KEY,tombstone BOOLEAN,record_proto BLOB)");
            st.execute("INSERT INTO team_member_authority VALUES(1001,0),(2001,50),(2002,50),(3001,60)");
            byte[] record = TeamRecord.newBuilder().setTeamId(50).setLeaderId(2002)
                    .addMembers(TeamMemberRecord.newBuilder().setPlayerId(2002)).addMembers(TeamMemberRecord.newBuilder().setPlayerId(2001)).build().toByteArray();
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO team_authority VALUES(50,FALSE,?)")) {
                ps.setBytes(1, record);
                ps.executeUpdate();
            }
            JdbcJianghuDuelStore real = new JdbcJianghuDuelStore(db.dataSource);
            assertThat(real.loadTeam(1001L)).isEqualTo(TeamRoster.solo(1001L));
            assertThat(real.loadTeam(9999L)).isEqualTo(TeamRoster.solo(9999L));
            assertThat(real.loadTeam(2001L)).isEqualTo(new TeamRoster(50L, 2002L, List.of(2001L, 2002L)));
            assertThatThrownBy(() -> real.loadTeam(3001L)).isInstanceOf(SQLException.class);
        }
    }

    @Test
    void SQL恩怨录20条战报与50宿敌裁剪_r2jh3闸门防重放双计与一笔勾销重启保留() throws Exception {
        try (RatingTestDatabase db = RatingTestDatabase.h2()) {
            JdbcJianghuDuelStore store = store(db.dataSource, Map.of());
            List<PublishSystemWorldNoticeRequest> notices = new ArrayList<>();
            JianghuDuelService.Ports ports = new JianghuDuelService.Ports() {
                @Override
                public void publishWorldNotice(PublishSystemWorldNoticeRequest request) {
                    notices.add(request);
                }
            };
            JianghuDuelService svc = new JianghuDuelService(() -> null, ports, store, () -> 1_760_000_000_000L, () -> 1L);

            // 连续打 22 场：战报只保留最近 20 条，且第 1 场被裁掉后重放仍被 match_grudge_applied 挡住不双计
            for (long i = 1; i <= 22; i++) {
                assertThat(svc.applyBattleResult(
                        battleEvent(i, 1001L, 2001L, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1_760_000_000_000L + i * 1000L)))
                        .isEqualTo(ResultOutcome.APPLIED);
            }
            int noticesBeforeReplay = notices.size();
            assertThat(svc.applyBattleResult(
                    battleEvent(1L, 1001L, 2001L, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1_760_000_001_000L)))
                    .isEqualTo(ResultOutcome.DUPLICATE);
            assertThat(notices).hasSize(noticesBeforeReplay);

            // 重启新实例读取：战绩 22 胜、日志严格裁为 20 条、最新局在前
            JianghuDuelService restarted = new JianghuDuelService(() -> null, ports, store, () -> 1_760_000_100_000L, () -> 1L);
            var list = restarted.listGrudges(session(1001L, 1L)).getGrudgesList();
            assertThat(list).hasSize(1);
            assertThat(list.get(0).getWins()).isEqualTo(22);
            assertThat(list.get(0).getWinStreak()).isEqualTo(22);
            assertThat(list.get(0).getRecentLogsCount()).isEqualTo(20);
            assertThat(list.get(0).getRecentLogs(0).getBattleId()).isEqualTo(22L);
            assertThat(notices).anyMatch(n ->
                    n.getTemplateId() == SystemWorldNoticeTemplate.SYSTEM_WORLD_NOTICE_JIANGHU_DUEL_STREAK_MILESTONE);

            // 过户换代（owner_revision=2）看不到旧恩怨；原持有者单向一笔勾销持久生效
            assertThat(restarted.listGrudges(session(1001L, 2L)).getGrudgesList()).isEmpty();
            assertThat(restarted.dismissGrudge(session(1001L, 1L),
                    DismissJianghuGrudgeRequest.newBuilder().setPeerPlayerId(2001L).build())
                    .getErrorMessage().getId()).isZero();
            assertThat(restarted.listGrudges(session(1001L, 1L)).getGrudgesList()).isEmpty();

            // 51 位不同宿敌触发 50 宿敌上限裁剪（最老宿敌被裁掉）
            for (int r = 1; r <= 51; r++) {
                long peer = 5000L + r;
                assertThat(restarted.applyBattleResult(
                        battleEvent(1000L + r, 9001L, peer, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1_760_000_000_000L + r * 100L)))
                        .isEqualTo(ResultOutcome.APPLIED);
            }
            var capped = restarted.listGrudges(session(9001L, 1L)).getGrudgesList();
            assertThat(capped).hasSize(50);
            assertThat(capped).noneMatch(e -> e.getPeerPlayerId() == 5001L);
        }
    }

    @Test
    void 删角全表清理同步删UGC残局与个人恩怨并匿名化对手镜像且保留防重放闸门() throws Exception {
        try (RatingTestDatabase db = RatingTestDatabase.h2()) {
            DataSource ds = db.dataSource;
            JdbcJianghuDuelStore store = store(ds, Map.of());
            JianghuDuelService svc = new JianghuDuelService(() -> null, new JianghuDuelService.Ports() {}, store,
                    () -> 1_760_000_000_000L, () -> 801L);

            // 1. 构造玩家 1001 的战书冷却 + 与 2001 的江湖恩怨录
            svc.createInvite(session(1001L, 1L), CreateJianghuDuelInviteRequest.newBuilder()
                    .setTargetPlayerId(2001L).setWritTier(JianghuWritTier.JIANGHU_WRIT_TIER_SILVER).build());
            assertThat(svc.applyBattleResult(
                    battleEvent(7001L, 1001L, 2001L, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1_760_000_005_000L)))
                    .isEqualTo(ResultOutcome.APPLIED);

            // 2. 构造玩家 1001 自创的万象残局 + 解题记录 + 关联录像引用（ref_count=1）
            try (Connection c = ds.getConnection(); var st = c.createStatement()) {
                st.execute("INSERT INTO match_battle_report(battle_id,created_ms,match_mode,battle_config_id,envelope,envelope_digest,ref_count) "
                        + "VALUES (77701, 1000, 1, 314, X'01', X'02', 1)");
                st.execute("INSERT INTO match_tactical_puzzle(puzzle_id,author_player_id,author_name,state,spec_revision,title,hint_text,"
                        + "tag_mask,spec_payload,verified_battle_id,author_best_rounds,attempt_count,clear_count,global_best_rounds,"
                        + "like_count,created_ms,published_ms,updated_ms) "
                        + "VALUES (901, 1001, '剑客1001', 2, 1, '绝命残局', '三步破阵', 0, X'01', 77701, 3, 1, 1, 3, 1, 1000, 1000, 1000)");
                st.execute("INSERT INTO match_tactical_puzzle_clear(puzzle_id,player_id,attempts,cleared,best_rounds,liked,first_cleared_ms,updated_ms) "
                        + "VALUES (901, 2001, 1, TRUE, 3, TRUE, 1000, 1000)");
                st.execute("INSERT INTO match_tactical_puzzle_clear(puzzle_id,player_id,attempts,cleared,best_rounds,liked,first_cleared_ms,updated_ms) "
                        + "VALUES (902, 1001, 2, TRUE, 4, FALSE, 1000, 1000)");
            }

            // 3. 执行 7 天删角收尾清理
            while (!RemovedRolePurge.batch(ds, 1001L, 1_760_000_010_000L)) {
                // 一批一批清到没有剩
            }

            // 4. 校验 UGC 残局、解题记录、关联孤儿录像、1001 个人恩怨与冷却全部清净
            assertThat(queryCount(ds, "SELECT COUNT(*) FROM match_tactical_puzzle WHERE author_player_id=1001")).isZero();
            assertThat(queryCount(ds, "SELECT COUNT(*) FROM match_tactical_puzzle_clear WHERE puzzle_id=901 OR player_id=1001")).isZero();
            assertThat(queryCount(ds, "SELECT COUNT(*) FROM match_battle_report WHERE battle_id=77701")).isZero();
            assertThat(queryCount(ds, "SELECT COUNT(*) FROM match_grudge_relation WHERE player_id=1001")).isZero();
            assertThat(queryCount(ds, "SELECT COUNT(*) FROM match_grudge_log WHERE player_id=1001")).isZero();
            assertThat(queryCount(ds, "SELECT COUNT(*) FROM match_jianghu_duel_cooldown WHERE challenger_player_id=1001")).isZero();

            // 5. 存活对手 2001 的历史战绩保留、对端昵称已去标识化为空串，且 match_grudge_applied 保留防重放双计
            var peerGrudges = svc.listGrudges(session(2001L, 1L)).getGrudgesList();
            assertThat(peerGrudges).hasSize(1);
            assertThat(peerGrudges.get(0).getLosses()).isEqualTo(1);
            assertThat(peerGrudges.get(0).getPeerName()).isEmpty();
            assertThat(queryCount(ds, "SELECT COUNT(*) FROM match_grudge_applied WHERE battle_id=7001")).isEqualTo(1L);
            assertThat(svc.applyBattleResult(
                    battleEvent(7001L, 1001L, 2001L, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1_760_000_005_000L)))
                    .isEqualTo(ResultOutcome.DUPLICATE);
        }
    }
}
