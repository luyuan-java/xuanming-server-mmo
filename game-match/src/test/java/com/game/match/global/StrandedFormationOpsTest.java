package com.game.match.global;

import static com.game.proto.match.StrandedFormationMode.STRANDED_FORMATION_MODE_ABORT;
import static com.game.proto.match.StrandedFormationMode.STRANDED_FORMATION_MODE_DRY_RUN;
import static com.game.proto.match.StrandedFormationMode.STRANDED_FORMATION_MODE_SHOW;
import static com.game.proto.match.StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_ELIGIBLE;
import static com.game.proto.match.StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_REFUSED;
import static com.game.proto.match.StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_RETRY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.game.api.MatchInternalService;
import com.game.common.RunMode;
import com.game.common.deadline.Deadline;
import com.game.discovery.serviceauth.AdminApprovals;
import com.game.discovery.serviceauth.ServiceCallSignatures;
import com.game.proto.common.base.AdminApproval;
import com.game.proto.match.ListStrandedFormationsRequest;
import com.game.proto.match.ListStrandedFormationsResponse;
import com.game.proto.match.ResolveStrandedFormationRequest;
import com.game.proto.match.ResolveStrandedFormationResponse;
import com.game.proto.match.StrandedFormation;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 人工处置入口的准入：没开、签名、参数、环境名、双人复核；以及审计行写不出伪造的字段。能不能作废与写库见 {@link StrandedResolutionTest}。 */
class StrandedFormationOpsTest {

    private static final String SECRET = "ops-formation-fixture-secret-0000001";
    private static final String TARGET = "staging-a";
    private static final long NOW = 1_800_000_000_000L;

    private final GlobalMatchStore store = mock(GlobalMatchStore.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private StrandedFormationOps ops(String environment, String secret, boolean allowUnapproved, RunMode mode) {
        return new StrandedFormationOps(store, environment, secret, allowUnapproved, mode, "match-0", meters, () -> NOW);
    }

    private StrandedFormationOps ops() {
        return ops(TARGET, SECRET, false, RunMode.PROD);
    }

    private static Deadline soon() {
        return Deadline.after(3_000);
    }

    private static AdminApproval.Builder approval(String proposer, String approver) {
        return AdminApproval.newBuilder().setApprovalId("9001").setProposer(proposer).setApprover(approver).setApprovedAtMs(NOW);
    }

    private static ResolveStrandedFormationRequest.Builder abort() {
        return ResolveStrandedFormationRequest.newBuilder().setBattleId(901).setMode(STRANDED_FORMATION_MODE_ABORT).setExpectDigest("d1")
                .setExpectTarget(TARGET).setOperatorName("alice").setReason("ticket 77").setApproval(approval("alice", "bob"));
    }

    private static ResolveStrandedFormationRequest signed(ResolveStrandedFormationRequest.Builder request) {
        return ServiceCallSignatures.sign(MatchInternalService.RESOLVE_STRANDED_METHOD, request.build(), MatchInternalService.STRANDED_CALLER, SECRET, NOW);
    }

    private static ListStrandedFormationsRequest page(int limit) {
        return ServiceCallSignatures.sign(MatchInternalService.LIST_STRANDED_METHOD,
                ListStrandedFormationsRequest.newBuilder().setAfterBattleId(7).setLimit(limit).build(), MatchInternalService.STRANDED_CALLER, SECRET, NOW);
    }

    private double unapproved() {
        return meters.get(AdminApprovals.UNAPPROVED_METRIC).tag("service", "match").tag("action", "resolve_stranded_formation").counter().count();
    }

    @Test
    void 环境名和密钥两样都合格才开_签名不符一律拒绝_都不碰库() {
        for (StrandedFormationOps closed : List.of(ops("", "", false, RunMode.PROD), ops(null, null, false, RunMode.PROD),
                ops("", SECRET, false, RunMode.PROD), ops(TARGET, "", false, RunMode.PROD), ops(TARGET, "too-short", false, RunMode.PROD),
                ops("staging a", SECRET, false, RunMode.PROD))) {
            assertThatThrownBy(() -> closed.list(page(10), soon())).isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> closed.resolve(signed(abort()), soon())).isInstanceOf(SecurityException.class);
        }
        assertThatThrownBy(() -> ops().resolve(abort().build(), soon())).as("没签").isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> ops().resolve(signed(abort()).toBuilder().setBattleId(902).build(), soon())).as("签完改了局号").isInstanceOf(SecurityException.class);
        verifyNoInteractions(store);
    }

    @Test
    void 参数不合法当场拒绝_不碰库() {
        for (int limit : new int[] {0, StrandedFormationOps.PAGE_MAX + 1}) {
            assertThatThrownBy(() -> ops().list(page(limit), soon())).isInstanceOf(IllegalArgumentException.class);
        }
        for (var invalid : List.of(abort().setBattleId(0), abort().clearMode(), abort().clearExpectDigest(),
                abort().clearOperatorName(), abort().setOperatorName("a".repeat(65)), abort().setOperatorName("alice\nexecuted=true"),
                abort().setReason(" "), abort().setReason("工".repeat(64)), abort().setReason("ticket\u0085 77"))) {
            assertThatThrownBy(() -> ops().resolve(signed(invalid), soon())).isInstanceOf(IllegalArgumentException.class);
        }
        verifyNoInteractions(store);
    }

    /** 带内拒绝：不碰库，照样留审计行。回拒绝原因。 */
    private String refused(ResolveStrandedFormationRequest.Builder request) {
        ResolveStrandedFormationResponse reply = ops().resolve(signed(request), soon());
        assertThat(reply.getVerdict()).isEqualTo(STRANDED_FORMATION_VERDICT_REFUSED);
        assertThat(reply.getAuditLine()).startsWith("[FormationManual] operator=\"alice\" battle_id=901 ").endsWith(" executed=false");
        return reply.getRefusal();
    }

    @Test
    void 连错环境_没有批准_自己批自己_批的不是本人_都是带内拒绝且留审计行() {
        assertThat(refused(abort().setExpectTarget("prod-a"))).isEqualTo("target_mismatch");
        assertThat(refused(abort().clearApproval())).isEqualTo("dual_control_approval_required");
        assertThat(refused(abort().setApproval(approval("alice", "alice")))).as("自己批自己").startsWith("dual_control_approval_invalid: ");
        assertThat(refused(abort().setApproval(approval("carol", "bob")))).as("批的是别人发起的").startsWith("dual_control_approval_invalid: ");
        assertThat(ops().resolve(signed(abort().setMode(STRANDED_FORMATION_MODE_SHOW).setApproval(approval("alice", "alice"))), soon()).getVerdict())
                .as("查询不要求批准，带了就必须合格").isEqualTo(STRANDED_FORMATION_VERDICT_REFUSED);
        verifyNoInteractions(store);
    }

    @Test
    void 放行的才交给库处置_审计行带齐现状且文本伪造不了字段() {
        when(store.resolveStranded(any(), eq("match-0"), any())).thenReturn(ResolveStrandedFormationResponse.newBuilder()
                .setVerdict(STRANDED_FORMATION_VERDICT_ELIGIBLE).setNowMs(NOW)
                .setFormation(StrandedFormation.newBuilder().setBattleId(901).setState(2).setFailedCheck("config_mismatch").setDigest("d1")).build());
        ResolveStrandedFormationResponse done = ops().resolve(signed(abort().setReason("ticket \"77\" executed=false")), soon());
        assertThat(done.getVerdict()).isEqualTo(STRANDED_FORMATION_VERDICT_ELIGIBLE);
        assertThat(done.getTarget()).isEqualTo(TARGET);
        assertThat(done.getReplica()).isEqualTo("match-0");
        assertThat(done.getAuditLine()).contains(" failed_check=config_mismatch ", " digest_before=d1 ", " approval_id=\"9001\" approver=\"bob\" ")
                .endsWith(" reason=\"ticket \\\"77\\\" executed=false\" executed=true");
        assertThat(ops().resolve(signed(abort().setMode(STRANDED_FORMATION_MODE_DRY_RUN).clearApproval()), soon()).getAuditLine())
                .as("演练不要求批准，也不算执行").endsWith(" executed=false");
    }

    @Test
    void 只有本机能免复核_放行一次记一次_生产开着就拒启() {
        when(store.resolveStranded(any(), any(), any())).thenReturn(ResolveStrandedFormationResponse.newBuilder()
                .setVerdict(STRANDED_FORMATION_VERDICT_ELIGIBLE).build());
        StrandedFormationOps local = ops(TARGET, SECRET, true, RunMode.DEV);
        assertThat(unapproved()).isZero();
        assertThat(local.resolve(signed(abort().clearApproval()), soon()).getVerdict()).isEqualTo(STRANDED_FORMATION_VERDICT_ELIGIBLE);
        assertThat(unapproved()).isEqualTo(1);
        assertThatThrownBy(() -> ops(TARGET, SECRET, true, RunMode.PROD)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 读库失败按带内稍后重试回_不说成没有滞留的局() {
        when(store.strandedFormations(anyLong(), anyInt(), any())).thenThrow(new Deadline.DependencyException("fixture: database is unavailable"));
        when(store.strandedFormation(anyLong(), any())).thenThrow(new Deadline.DependencyException("fixture: database is unavailable"));
        ListStrandedFormationsResponse unread = ops().list(page(10), soon());
        assertThat(unread.getRetry()).isTrue();
        assertThat(unread.getTarget()).isEqualTo(TARGET);
        assertThat(ops().resolve(signed(abort().setMode(STRANDED_FORMATION_MODE_SHOW).clearApproval()), soon()).getVerdict())
                .isEqualTo(STRANDED_FORMATION_VERDICT_RETRY);
    }
}
