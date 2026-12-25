package com.game.match.global;

import com.game.api.MatchInternalService;
import com.game.common.RunMode;
import com.game.common.admin.DualControlValidator;
import com.game.common.deadline.Deadline;
import com.game.discovery.serviceauth.AdminApprovals;
import com.game.discovery.serviceauth.ServiceCallSignatures;
import com.game.match.admin.MatchAdminAuthFilter;
import com.game.proto.match.ListStrandedFormationsRequest;
import com.game.proto.match.ListStrandedFormationsResponse;
import com.game.proto.match.ResolveStrandedFormationRequest;
import com.game.proto.match.ResolveStrandedFormationResponse;
import com.game.proto.match.StrandedFormation;
import com.game.proto.match.StrandedFormationMode;
import com.game.proto.match.StrandedFormationVerdict;
import com.google.protobuf.Message;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 人工处置滞留成局的入口（手册 {@code docs/ops/match-stranded-formation-runbook.md}）。能不能作废、怎么作废都在 {@link StrandedCase} 与
 * {@link GlobalMatchStore#resolveStranded}，这里只做准入：调用方签名、参数、环境名、双人复核，以及审计日志。
 *
 * <ul>
 *   <li>环境名与密钥两样都配了才开；都没配是正常的关闭，只配一样或格式不对打 ERROR 并保持关闭。</li>
 *   <li>环境名由操作人按工单填、与本部署逐字核对，不从查询结果照抄：连错环境时在这里拦下。</li>
 *   <li>确定没写库的结论都在回包里；抛出来的只有三种：{@link SecurityException}（没开或签名不符）、{@link IllegalArgumentException}（参数不合法），
 *       以及作废的提交结果未知。最后一种绝不报成功，先查这一局现在怎样。</li>
 * </ul>
 */
public final class StrandedFormationOps {

    static final int PAGE_MAX = 100;
    private static final int OPERATOR_MAX_BYTES = 64;
    private static final int REASON_MAX_BYTES = 191;
    private static final int MIN_SECRET_BYTES = 32;
    /** 环境名的字符集：进审计行不会被读成别的字段。 */
    private static final Pattern ENVIRONMENT = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern CONTROL = Pattern.compile("[\\x00-\\x1F\\x7F-\\x9F]");
    private static final Logger log = LoggerFactory.getLogger(StrandedFormationOps.class);
    private static final Logger audit = LoggerFactory.getLogger(MatchAdminAuthFilter.AUDIT_LOGGER);

    private final GlobalMatchStore store;
    private final String environment;
    private final boolean allowUnapproved;
    private final String replica;
    private final Counter unapproved;
    /** null = 入口没开。 */
    private final ServiceCallSignatures signatures;

    public StrandedFormationOps(GlobalMatchStore store, String environment, String secret, boolean allowUnapproved, RunMode runMode,
            String replica, MeterRegistry meters, LongSupplier clock) {
        DualControlValidator.assertProductionPolicy(runMode, allowUnapproved);
        this.store = store;
        this.environment = environment == null ? "" : environment.strip();
        this.allowUnapproved = allowUnapproved;
        this.replica = replica;
        this.unapproved = AdminApprovals.unapprovedCounter(meters, "match", "resolve_stranded_formation");
        String key = secret == null ? "" : secret.strip();
        boolean valid = ENVIRONMENT.matcher(this.environment).matches() && key.getBytes(StandardCharsets.UTF_8).length >= MIN_SECRET_BYTES;
        this.signatures = valid ? new ServiceCallSignatures(Map.of(MatchInternalService.STRANDED_CALLER, key), clock) : null;
        if (!valid && !(this.environment.isEmpty() && key.isEmpty())) {
            log.error("[match] manual resolution stays closed: it needs {} of at least {} bytes and an environment name of 1 to 64 letters, digits or . _ -",
                    MatchInternalService.STRANDED_SECRET_ENV, MIN_SECRET_BYTES);
        }
    }

    public ListStrandedFormationsResponse list(ListStrandedFormationsRequest request, Deadline deadline) {
        authorize(MatchInternalService.LIST_STRANDED_METHOD, request);
        if (request.getLimit() < 1 || request.getLimit() > PAGE_MAX) {
            throw new IllegalArgumentException("limit must be in 1.." + PAGE_MAX);
        }
        ListStrandedFormationsResponse.Builder reply = ListStrandedFormationsResponse.newBuilder().setTarget(environment);
        try {
            GlobalMatchStore.StrandedPage page = store.strandedFormations(request.getAfterBattleId(), request.getLimit(), deadline);
            return reply.addAllFormations(page.rows()).setNextBattleId(page.nextBattle()).setNowMs(page.nowMs()).build();
        } catch (Deadline.DependencyException unread) {
            log.error("[match] listing the stranded formations failed", unread);
            return reply.setRetry(true).build();
        }
    }

    public ResolveStrandedFormationResponse resolve(ResolveStrandedFormationRequest request, Deadline deadline) {
        authorize(MatchInternalService.RESOLVE_STRANDED_METHOD, request);
        if (request.getBattleId() == 0) {
            throw new IllegalArgumentException("missing battle_id");
        }
        return switch (request.getMode()) {
            case STRANDED_FORMATION_MODE_SHOW -> show(request, deadline);
            case STRANDED_FORMATION_MODE_DRY_RUN, STRANDED_FORMATION_MODE_ABORT -> abort(request, deadline);
            default -> throw new IllegalArgumentException("mode must be SHOW, DRY_RUN or ABORT");
        };
    }

    private ResolveStrandedFormationResponse show(ResolveStrandedFormationRequest request, Deadline deadline) {
        String refusal = admitApproval(request);
        if (!refusal.isEmpty()) {
            return stamped(refused(refusal)).build();
        }
        try {
            return stamped(store.strandedFormation(request.getBattleId(), deadline)).build();
        } catch (Deadline.DependencyException unread) {
            log.error("[match] reading a stranded formation failed battle={}", Long.toUnsignedString(request.getBattleId()), unread);
            return stamped(ResolveStrandedFormationResponse.newBuilder()
                    .setVerdict(StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_RETRY).build()).build();
        }
    }

    private ResolveStrandedFormationResponse abort(ResolveStrandedFormationRequest request, Deadline deadline) {
        if (request.getExpectDigest().isEmpty()) {
            throw new IllegalArgumentException("missing expect_digest: show the battle first");
        }
        requireText("operator_name", request.getOperatorName(), OPERATOR_MAX_BYTES);
        requireText("reason", request.getReason(), REASON_MAX_BYTES);
        String refusal = request.getExpectTarget().equals(environment) ? admitApproval(request) : "target_mismatch";
        ResolveStrandedFormationResponse.Builder reply =
                stamped(refusal.isEmpty() ? store.resolveStranded(request, replica, deadline) : refused(refusal));
        return reply.setAuditLine(audited(request, reply)).build();
    }

    private void authorize(String method, Message request) {
        if (signatures == null) {
            throw new SecurityException("manual resolution of stranded formations is not enabled on this deployment");
        }
        signatures.verify(method, request);
    }

    /** 双人复核的批准记录；回非空串就是带内拒绝的原因。作废必带，查询与演练不要求，带了就必须合格。 */
    private String admitApproval(ResolveStrandedFormationRequest request) {
        if (!request.hasApproval()) {
            if (request.getMode() != StrandedFormationMode.STRANDED_FORMATION_MODE_ABORT) {
                return "";
            }
            if (!allowUnapproved) {
                return "dual_control_approval_required";
            }
        }
        try {
            AdminApprovals.requireForOperator(request.getApproval(), request.getOperatorName(), request.hasApproval(), unapproved,
                    "match", "resolve_stranded_formation");
            return "";
        } catch (SecurityException invalid) {
            return "dual_control_approval_invalid: " + invalid.getMessage();
        }
    }

    private static void requireText(String field, String value, int maxBytes) {
        if (value.isBlank() || value.getBytes(StandardCharsets.UTF_8).length > maxBytes || CONTROL.matcher(value).find()) {
            throw new IllegalArgumentException(field + " must be 1 to " + maxBytes + " bytes without control characters");
        }
    }

    private static ResolveStrandedFormationResponse refused(String refusal) {
        return ResolveStrandedFormationResponse.newBuilder()
                .setVerdict(StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_REFUSED).setRefusal(refusal).build();
    }

    private ResolveStrandedFormationResponse.Builder stamped(ResolveStrandedFormationResponse answer) {
        return answer.toBuilder().setTarget(environment).setReplica(replica);
    }

    /** 审计行同时写日志、放进回包贴工单。请求里来的文本一律加引号、去掉控制字符，写不出伪造的字段或另起一行。 */
    private static String audited(ResolveStrandedFormationRequest request, ResolveStrandedFormationResponse.Builder reply) {
        StrandedFormation before = reply.getFormation();
        boolean executed = request.getMode() == StrandedFormationMode.STRANDED_FORMATION_MODE_ABORT
                && reply.getVerdict() == StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_ELIGIBLE;
        String line = "[FormationManual] operator=" + quoted(request.getOperatorName()) + " battle_id=" + Long.toUnsignedString(request.getBattleId())
                + " mode=" + request.getMode() + " verdict=" + reply.getVerdict() + " refusal=" + quoted(reply.getRefusal())
                + " class=" + before.getFormationClass() + " failed_check=" + before.getFailedCheck() + " state_before=" + before.getState()
                + " digest_before=" + before.getDigest() + " effective_deadline_ms=" + Long.toUnsignedString(before.getEffectiveDeadlineMs())
                + " now_ms=" + reply.getNowMs() + " target=" + reply.getTarget() + " replica=" + reply.getReplica()
                + " approval_id=" + quoted(request.getApproval().getApprovalId()) + " approver=" + quoted(request.getApproval().getApprover())
                + " reason=" + quoted(request.getReason()) + " executed=" + executed;
        if (executed) {
            audit.error("{}", line);
        } else {
            audit.info("{}", line);
        }
        return line;
    }

    private static String quoted(String text) {
        return '"' + CONTROL.matcher(text).replaceAll("?").replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }
}
