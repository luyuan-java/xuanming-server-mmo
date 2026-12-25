package com.game.match.global;

import static com.game.proto.match.StrandedFormationMode.STRANDED_FORMATION_MODE_ABORT;
import static com.game.proto.match.StrandedFormationMode.STRANDED_FORMATION_MODE_DRY_RUN;
import static com.game.proto.match.StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_CHANGED;
import static com.game.proto.match.StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_ELIGIBLE;
import static com.game.proto.match.StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_NOT_FOUND;
import static com.game.proto.match.StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_REFUSED;
import static com.game.proto.match.StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_RESOLVED;
import static com.game.proto.match.StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_RETRY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.common.deadline.Deadline;
import com.game.match.MatchProperties;
import com.game.match.completion.pb.BattleCompletionRow;
import com.game.match.global.pb.GlobalFormationRow;
import com.game.match.global.pb.GlobalManualResolutionRow;
import com.game.match.global.pb.GlobalMember;
import com.game.match.global.pb.GlobalTicketRow;
import com.game.match.rating.FaultyDataSource;
import com.game.match.rating.RatingTestDatabase;
import com.game.pbmysql.PbMysql;
import com.game.proto.BattleSettlementData;
import com.game.proto.common.base.AdminApproval;
import com.game.proto.match.CommitBattleOutcomeRequest;
import com.game.proto.match.MatchBattleCompletionSourceKind;
import com.game.proto.match.ResolveStrandedFormationRequest;
import com.game.proto.match.ResolveStrandedFormationResponse;
import com.game.proto.match.StrandedFormation;
import com.game.proto.match.StrandedFormationClass;
import com.game.proto.match.StrandedFormationMode;
import com.google.protobuf.ByteString;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 人工处置滞留成局的写库部分：演练不留痕、作废只作废一次并留审计、现状变了或原票不在就不动手、提交结果未知不报成功。 */
class StrandedResolutionTest {

    private static final String AUDIT_ROWS = "SELECT COUNT(*) FROM match_manual_resolution";

    private final PbMysql rows = GlobalMatchStore.registry();
    private VoidSettlementAndEarlyAbortTest.TestDb db;
    private GlobalMatchStore store;
    /** 早过了终局宽限和一个工作租期的截止。 */
    private long expired;

    @BeforeEach
    void open() throws Exception {
        db = VoidSettlementAndEarlyAbortTest.createDb();
        store = store(db.normal());
        expired = store.now() - 3_600_000;
    }

    private static GlobalMatchStore store(DataSource source) throws SQLException {
        return new GlobalMatchStore(source, new GlobalMatchProperties(false, 30, 180, 120, "test-global-probe-secret-0123456789"), new MatchProperties());
    }

    private static Deadline soon() {
        return Deadline.after(3_000);
    }

    /** 建房原件里的配置号和成局行对不上：自动路径认不得的一局。 */
    private GlobalFormationRow stranded(long battleId, long first, long second) throws Exception {
        return insert(StrandedCaseTest.edited(StrandedCaseTest.formation(battleId, first, second, expired), create -> create.setBattleConfigId(9)));
    }

    private GlobalFormationRow insert(GlobalFormationRow f) throws Exception {
        return insert(f, StrandedCaseTest.fence(f));
    }

    private GlobalFormationRow insert(GlobalFormationRow f, BattleCompletionRow fence) throws Exception {
        try (Connection c = db.raw().getConnection(); Statement s = c.createStatement()) {
            for (GlobalMember member : f.getMembersList()) {
                long player = member.getPlayerId();
                s.execute("INSERT INTO player(player_id,account,owner_revision) VALUES(" + player + ",'acc-" + player + "',1)");
                rows.insert(c, GlobalTicketRow.newBuilder().setPlayerId(player).setTicket(member.getTicket()).setState(f.getState() == 4 ? 3 : 2)
                        .setMode(f.getMode()).setConfigId(f.getConfigId()).setTeamSize(1).setPreferredRegion(1).setSelectedRegion(1)
                        .setFormationId(f.getBattleId()).setEnqueuedMs(f.getCreatedMs()).setExpiresMs(f.getDeadlineMs())
                        .setOwnerAccount("acc-" + player).setOwnerRevision(1).build());
            }
            rows.insert(c, f);
            if (fence != null) {
                rows.insert(c, fence);
            }
        }
        return f;
    }

    private ResolveStrandedFormationResponse show(long battleId) {
        return store.strandedFormation(battleId, soon());
    }

    /** 先看这一局的现状再处置，和后台的操作次序相同。 */
    private ResolveStrandedFormationResponse resolve(long battleId, StrandedFormationMode mode) {
        return store.resolveStranded(request(battleId, mode, show(battleId).getFormation().getDigest()), "match-0", soon());
    }

    private static ResolveStrandedFormationRequest request(long battleId, StrandedFormationMode mode, String digest) {
        return ResolveStrandedFormationRequest.newBuilder().setBattleId(battleId).setMode(mode).setExpectDigest(digest)
                .setOperatorName("alice").setReason("ticket 77: the create request names another config")
                .setApproval(AdminApproval.newBuilder().setApprovalId("9001").setProposer("alice").setApprover("bob").setApprovedAtMs(1)).build();
    }

    private void sql(String text) throws SQLException {
        try (Connection c = db.raw().getConnection(); Statement s = c.createStatement()) {
            s.executeUpdate(text);
        }
    }

    private long count(String text) throws SQLException {
        try (Connection c = db.raw().getConnection(); Statement s = c.createStatement(); var found = s.executeQuery(text)) {
            found.next();
            return found.getLong(1);
        }
    }

    /** 这一局还是原样：没有终局、没有审计行、没有作废结算，人也没放。 */
    private void untouched(GlobalFormationRow f) throws Exception {
        assertThat(store.formation(f.getBattleId()).getState()).isEqualTo(f.getState());
        assertThat(count("SELECT COUNT(*) FROM match_battle_completion WHERE terminal_decision<>0")).isZero();
        assertThat(count(AUDIT_ROWS)).isZero();
        assertThat(RatingTestDatabase.pendingPlayers(db.normal())).isEmpty();
        assertThat(count("SELECT COUNT(*) FROM match_global_ticket WHERE state=4")).isZero();
    }

    @Test
    void 演练整笔退回_作废放人并留审计_再来一次只答已有终局() throws Exception {
        GlobalFormationRow f = stranded(801, 1, 2);
        ResolveStrandedFormationResponse seen = show(801);
        assertThat(seen.getVerdict()).isEqualTo(STRANDED_FORMATION_VERDICT_ELIGIBLE);
        assertThat(seen.getFormation().getFormationClass()).isEqualTo(StrandedFormationClass.STRANDED_FORMATION_CLASS_ORIGINAL_MISMATCH);
        assertThat(seen.getFormation().getFailedCheck()).isEqualTo("config_mismatch");
        assertThat(seen.getFormation().getTicketsList()).hasSize(2).allMatch(ticket -> ticket.getState() == 2 && ticket.getFormationId() == 801);

        ResolveStrandedFormationResponse rehearsed = resolve(801, STRANDED_FORMATION_MODE_DRY_RUN);
        assertThat(rehearsed.getVerdict()).isEqualTo(STRANDED_FORMATION_VERDICT_ELIGIBLE);
        assertThat(rehearsed.getFormation()).isEqualTo(seen.getFormation());
        untouched(f);

        // 核对之后到期恢复把它推后了一分钟，不算现状变了
        sql("UPDATE match_global_formation SET retry_ms=" + (store.now() + 60_000) + " WHERE battle_id=801");
        ResolveStrandedFormationRequest abort = request(801, STRANDED_FORMATION_MODE_ABORT, seen.getFormation().getDigest());
        assertThat(store.resolveStranded(abort, "match-0", soon()).getVerdict()).isEqualTo(STRANDED_FORMATION_VERDICT_ELIGIBLE);
        assertThat(store.formation(801).getState()).isEqualTo(5);
        for (long player = 1; player <= 2; player++) {
            assertThat(store.ticket(player).getState()).as("能再排队").isEqualTo(4);
        }
        BattleCompletionRow terminal = store.terminal(801);
        assertThat(terminal.getTerminalDecision()).isEqualTo(2);
        assertThat(terminal.getSourceKind()).isEqualTo(MatchBattleCompletionSourceKind.MATCH_BATTLE_COMPLETION_SOURCE_MANUAL_ABORT_VALUE);
        var voided = RatingTestDatabase.pendingPlayers(db.normal());
        assertThat(voided).hasSize(2);
        for (var row : voided) {
            BattleSettlementData settlement = BattleSettlementData.parseFrom(row.getOriginal());
            assertThat(settlement).as("只作废，不带奖惩").isEqualTo(VoidSettlements.build(801, row.getPlayerId(),
                    (int) row.getPlayerId() - 1, settlement.getFinishedAtMs(), f.getMode(), f.getConfigId()));
        }

        GlobalManualResolutionRow audit;
        try (Connection c = db.raw().getConnection()) {
            audit = rows.findOneByPk(c, GlobalManualResolutionRow.newBuilder().setBattleId(801).build()).orElseThrow();
        }
        assertThat(audit.getOperatorName()).isEqualTo("alice");
        assertThat(audit.getReason()).isEqualTo(abort.getReason());
        assertThat(audit.getApprovalId()).isEqualTo("9001");
        assertThat(audit.getApprover()).isEqualTo("bob");
        assertThat(audit.getReplica()).isEqualTo("match-0");
        assertThat(audit.getFailedCheck()).isEqualTo("config_mismatch");
        assertThat(audit.getDigestBefore()).isEqualTo(abort.getExpectDigest());
        assertThat(audit.getEffectiveDeadlineMs()).isEqualTo(expired);
        assertThat(audit.getFormationBefore().getCreateRequest()).as("处置前的原件整份留底").isEqualTo(f.getCreateRequest());
        assertThat(audit.getFenceBefore()).isEqualTo(StrandedCaseTest.fence(f));
        assertThat(audit.getTicketsBeforeList()).extracting(GlobalTicketRow::getState).containsExactly(2, 2);

        assertThat(store.resolveStranded(abort, "match-1", soon()).getVerdict()).isEqualTo(STRANDED_FORMATION_VERDICT_RESOLVED);
        assertThat(show(801).getVerdict()).isEqualTo(STRANDED_FORMATION_VERDICT_RESOLVED);
        assertThat(count(AUDIT_ROWS)).isEqualTo(1);
        assertThat(RatingTestDatabase.pendingPlayers(db.normal())).hasSize(2);
    }

    @Test
    void 两个人同时处置同一局_只作废一次() throws Exception {
        stranded(802, 3, 4);
        ResolveStrandedFormationRequest abort = request(802, STRANDED_FORMATION_MODE_ABORT, show(802).getFormation().getDigest());
        CyclicBarrier start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> { start.await(); return store.resolveStranded(abort, "match-0", soon()).getVerdict(); });
            var second = pool.submit(() -> { start.await(); return store.resolveStranded(abort, "match-1", soon()).getVerdict(); });
            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(STRANDED_FORMATION_VERDICT_ELIGIBLE, STRANDED_FORMATION_VERDICT_RESOLVED);
        }
        assertThat(count(AUDIT_ROWS)).isEqualTo(1);
        assertThat(RatingTestDatabase.pendingPlayers(db.normal())).hasSize(2);
    }

    @Test
    void 自动路径认得的局和核对之后变了的局都不动手() throws Exception {
        GlobalFormationRow recoverable = insert(StrandedCaseTest.formation(803, 5, 6, expired));
        ResolveStrandedFormationResponse refused = resolve(803, STRANDED_FORMATION_MODE_ABORT);
        assertThat(refused.getVerdict()).isEqualTo(STRANDED_FORMATION_VERDICT_REFUSED);
        assertThat(refused.getRefusal()).isEqualTo("auto_recoverable");
        untouched(recoverable);

        // 核对之后执行端的采用回执才到
        GlobalFormationRow changed = stranded(804, 7, 8);
        ResolveStrandedFormationRequest stale = request(804, STRANDED_FORMATION_MODE_ABORT, show(804).getFormation().getDigest());
        sql("UPDATE match_battle_completion SET adopted_outcome_observed=1 WHERE battle_id=804");
        assertThat(store.resolveStranded(stale, "match-0", soon()).getVerdict()).isEqualTo(STRANDED_FORMATION_VERDICT_CHANGED);
        untouched(changed);
    }

    /** 这两类局以前谁也收不了尾：处置之后，帮会取消、场景查终局与战斗节点迟到的提交都要读得到这份作废。 */
    @Test
    void 采用了旧协议的局和没有围栏行的局_处置后各方都读得到作废() throws Exception {
        GlobalFormationRow legacy = StrandedCaseTest.formation(805, 9, 10, expired);
        insert(legacy, StrandedCaseTest.fence(legacy).toBuilder().setAdoptedOutcomeObserved(true).build());
        GlobalFormationRow unfenced = insert(StrandedCaseTest.formation(806, 11, 12, expired).toBuilder().setState(4).build(), null);
        assertThatThrownBy(() -> store.abortConfirmedDeadInstance(805)).hasRootCauseInstanceOf(SecurityException.class);
        assertThat(store.abortConfirmedDeadInstance(806)).as("自动路径不认").isZero();
        assertThat(show(805).getFormation().getFailedCheck()).isEqualTo("adopted_legacy");
        assertThat(show(806).getFormation().getFailedCheck()).isEqualTo("outcome_fence_missing");

        for (GlobalFormationRow f : List.of(legacy, unfenced)) {
            long battleId = f.getBattleId();
            assertThat(store.terminalState(battleId, soon())).isEqualTo(new GlobalMatchStore.TerminalState(0, false));
            assertThat(resolve(battleId, STRANDED_FORMATION_MODE_ABORT).getVerdict()).isEqualTo(STRANDED_FORMATION_VERDICT_ELIGIBLE);
            assertThat(store.abortConfirmedDeadInstance(battleId)).isEqualTo(2);
            assertThat(store.terminalState(battleId, soon())).isEqualTo(new GlobalMatchStore.TerminalState(2, true));
            BattleCompletionRow replayed = store.commitOutcome(CommitBattleOutcomeRequest.newBuilder().setBattleId(battleId)
                    .setPlacementOperationId(f.getOperationId()).setTargetInstanceId(f.getInstanceId())
                    .setRawResultPayload(ByteString.copyFromUtf8("late")).build());
            assertThat(replayed.getTerminalDecision()).as("执行端拿到作废才删得了房").isEqualTo(2);
            for (GlobalMember member : f.getMembersList()) {
                assertThat(store.ticket(member.getPlayerId()).getState()).isEqualTo(4);
            }
        }
    }

    @Test
    void 原票不再属于这一局就不动手_原因分得清() throws Exception {
        GlobalFormationRow f = stranded(807, 13, 14);
        String[][] cases = {
                {"UPDATE match_global_ticket SET formation_id=999 WHERE player_id=13", "tickets_not_original"},
                {"UPDATE match_global_ticket SET formation_id=807,queue_unit_id='unit-gone' WHERE player_id=13", "originals_inconsistent"},
                {"UPDATE player SET owner_revision=2 WHERE player_id=13", "tickets_not_original"},
                {"DELETE FROM match_global_ticket WHERE player_id=13", "ticket_missing"}};
        for (String[] each : cases) {
            sql(each[0]);
            for (StrandedFormationMode mode : List.of(STRANDED_FORMATION_MODE_DRY_RUN, STRANDED_FORMATION_MODE_ABORT)) {
                ResolveStrandedFormationResponse refused = resolve(807, mode);
                assertThat(refused.getVerdict()).as(each[0]).isEqualTo(STRANDED_FORMATION_VERDICT_REFUSED);
                assertThat(refused.getRefusal()).as(each[0]).isEqualTo(each[1]);
            }
            untouched(f);
        }
    }

    @Test
    void 列表按局号翻页_坏行只标出来不挡别的局_没到截止的不列() throws Exception {
        stranded(811, 21, 22);
        stranded(812, 23, 24);
        insert(StrandedCaseTest.formation(813, 25, 26, expired));
        insert(StrandedCaseTest.formation(814, 27, 28, store.now() + 600_000));
        sql("UPDATE match_global_formation SET members=X'FF' WHERE battle_id=812");
        sql("UPDATE match_global_formation SET retry_ms=" + (store.now() + 30_000) + " WHERE battle_id=811");

        GlobalMatchStore.StrandedPage page = store.strandedFormations(0, 2, soon());
        assertThat(page.rows()).extracting(StrandedFormation::getBattleId).as("刚被巡检推后的也要列").containsExactly(811L, 812L);
        assertThat(page.rows()).extracting(StrandedFormation::getRefusal).containsExactly("", "formation_unreadable");
        assertThat(page.nextBattle()).isEqualTo(812);
        GlobalMatchStore.StrandedPage rest = store.strandedFormations(page.nextBattle(), 2, soon());
        assertThat(rest.rows()).extracting(StrandedFormation::getBattleId).containsExactly(813L);
        assertThat(rest.rows()).extracting(StrandedFormation::getRefusal).containsExactly("auto_recoverable");
        assertThat(rest.nextBattle()).as("到末尾").isZero();

        for (ResolveStrandedFormationResponse unreadable : List.of(show(812), resolve(812, STRANDED_FORMATION_MODE_ABORT))) {
            assertThat(unreadable.getVerdict()).isEqualTo(STRANDED_FORMATION_VERDICT_REFUSED);
            assertThat(unreadable.getRefusal()).isEqualTo("formation_unreadable");
        }
        assertThat(show(999).getVerdict()).isEqualTo(STRANDED_FORMATION_VERDICT_NOT_FOUND);
        assertThat(resolve(999, STRANDED_FORMATION_MODE_ABORT).getVerdict()).isEqualTo(STRANDED_FORMATION_VERDICT_NOT_FOUND);
    }

    @Test
    void 提交前出错回稍后重试_提交结果未知绝不报成功() throws Exception {
        GlobalFormationRow f = stranded(821, 31, 32);
        FaultyDataSource faulty = new FaultyDataSource(db.normal());
        GlobalMatchStore flaky = store(faulty);
        ResolveStrandedFormationRequest abort = request(821, STRANDED_FORMATION_MODE_ABORT, show(821).getFormation().getDigest());

        faulty.failBefore("INSERT INTO `match_manual_resolution`", () -> new SQLException("connection reset", "08S01"));
        assertThat(flaky.resolveStranded(abort, "match-0", soon()).getVerdict()).isEqualTo(STRANDED_FORMATION_VERDICT_RETRY);
        untouched(f);

        // 两种结局调用方分不出来，都要先看现状：一次没写进去，一次写进去了
        faulty.failCommit(false, () -> new SQLException("connection reset", "08S01"));
        assertThatThrownBy(() -> flaky.resolveStranded(abort, "match-0", soon())).isInstanceOf(IllegalStateException.class).hasMessageContaining("unknown");
        untouched(f);
        faulty.failCommit(true, () -> new SQLException("connection reset", "08S01"));
        assertThatThrownBy(() -> flaky.resolveStranded(abort, "match-0", soon())).isInstanceOf(IllegalStateException.class).hasMessageContaining("unknown");
        assertThat(show(821).getVerdict()).isEqualTo(STRANDED_FORMATION_VERDICT_RESOLVED);
        assertThat(count(AUDIT_ROWS)).isEqualTo(1);
    }
}
