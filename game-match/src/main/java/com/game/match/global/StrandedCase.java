package com.game.match.global;

import com.game.discovery.serviceauth.ServiceCallSignatures;
import com.game.match.completion.pb.BattleCompletionRow;
import com.game.match.global.pb.GlobalFormationRow;
import com.game.match.global.pb.GlobalManualResolutionRow;
import com.game.match.global.pb.GlobalTicketRow;
import com.game.proto.CreateBattleRequest;
import com.game.proto.match.ResolveStrandedFormationResponse;
import com.game.proto.match.StrandedFormation;
import com.game.proto.match.StrandedFormationClass;
import com.game.proto.match.StrandedFormationTicket;
import com.game.proto.match.StrandedFormationVerdict;
import java.util.Collection;

/**
 * 一局过了截止却一直没有终局的成局：这一刻归哪一类、差在哪一项、能不能人工作废。
 * 只看传进来的行与库时刻，锁外展示与锁内执行读同一个函数，两处不会各说各话。
 *
 * <p>为什么 {@code refusal} 为空就足以证明这一局不会再有合法终局：
 * <ul>
 *   <li>它过不了 {@link FormationOriginal}，而 COMPLETE 与各条自动作废读的是同一份核对，对它一律不写库，抢不到一起；</li>
 *   <li>库时刻已过三个截止里最晚的一个再加终局宽限：房间到点强制结束，准入期限之后执行端也不再接这份建房请求；</li>
 *   <li>没有副本还拿着它的工作租约。</li>
 * </ul>
 *
 * @param failedCheck         第一项不通过的原件核对，{@code AUTO} 时为空
 * @param effectiveDeadlineMs 成局截止、原件截止、原件准入期限里最晚的一个
 * @param resolved            已有这一局自己的终局决定
 * @param refusal             不可处置的原因码，空 = 可以人工作废
 */
record StrandedCase(GlobalFormationRow formation, BattleCompletionRow fence, CreateBattleRequest original,
        StrandedFormationClass kind, String failedCheck, long effectiveDeadlineMs, boolean resolved, String refusal) {

    static StrandedCase assess(GlobalFormationRow f, BattleCompletionRow fence, long nowMs) {
        CreateBattleRequest original = FormationOriginal.decode(f);
        String shape = FormationOriginal.fenceProblem(f, fence);
        String check = shape.isEmpty() ? FormationOriginal.createProblem(f, original) : shape;
        StrandedFormationClass kind = check.isEmpty() ? StrandedFormationClass.STRANDED_FORMATION_CLASS_AUTO
                : shape.isEmpty() ? StrandedFormationClass.STRANDED_FORMATION_CLASS_ORIGINAL_MISMATCH
                : StrandedFormationClass.STRANDED_FORMATION_CLASS_SHAPE_INVALID;
        long deadline = f.getDeadlineMs();
        if (original != null) {
            deadline = latest(deadline, latest(original.getDeadlineMs(), original.getAdmitBeforeMs()));
        }
        boolean resolved = settled(fence) && (fence.getTerminalDecision() == 1 || fence.getTerminalDecision() == 2)
                && fence.getPlacementOperationId().equals(f.getOperationId()) && fence.getTargetInstanceId().equals(f.getInstanceId());
        return new StrandedCase(f, fence, original, kind, check, deadline, resolved,
                resolved ? "resolved" : refusal(f, fence, kind, deadline, nowMs));
    }

    /** 先判截止、再判租约：开打成功的局排期就排在截止加宽限，截止没到时该答截止未到，不能让值班去等一个并不存在的持租副本。 */
    private static String refusal(GlobalFormationRow f, BattleCompletionRow fence, StrandedFormationClass kind, long deadlineMs, long nowMs) {
        if (settled(fence)) {
            return "has_terminal_row";
        }
        if (f.getState() == 1) {
            return "not_started";
        }
        if (f.getState() == 5) {
            return "state_released";
        }
        if (f.getState() < 1 || f.getState() > 5) {
            return "state_invalid";
        }
        if (f.getCreateRequest().isEmpty()) {
            return "create_missing";
        }
        if (kind == StrandedFormationClass.STRANDED_FORMATION_CLASS_AUTO) {
            return "auto_recoverable";
        }
        if (deadlineMs == 0) {
            return "deadline_missing";
        }
        if (!DeadlineAbort.due(deadlineMs, nowMs)) {
            return "deadline_not_due";
        }
        return leased(f, nowMs) ? "work_lease_active" : "";
    }

    /**
     * 是否还可能有副本拿着工作租约。过了截止就不再发租约（{@code GlobalMatchStore.acquireWork}），所以最晚一张到「截止 + 一个租期」为止；
     * 那以后 retry_ms 仍在将来，是到期恢复把对不上原件的局推后再看，不是有人在推进它。
     */
    private static boolean leased(GlobalFormationRow f, long nowMs) {
        return f.getRetryMs() > nowMs && (f.getDeadlineMs() == 0 || nowMs - f.getDeadlineMs() < GlobalMatchStore.WORK_LEASE_MS);
    }

    /** 围栏行上已经写过东西：有终局决定，或归档了结果原件。建房前就插好的空围栏行不算。 */
    private static boolean settled(BattleCompletionRow fence) {
        return fence != null && (fence.getTerminalDecision() != 0 || !fence.getOriginal().isEmpty());
    }

    private static long latest(long a, long b) {
        return Long.compareUnsigned(a, b) >= 0 ? a : b;
    }

    /**
     * 成局行（不算排期）与围栏行的确定性序列化摘要。能力证据在围栏行上，两行一起比才看得出迟到的采用回执。
     * 排期不算进去：到期恢复每分钟把对不上原件的局推后一次，算进去的话核对完再等人复核，执行时总是「已变化」；有没有租约由判据另外看。
     */
    String digest() {
        return ServiceCallSignatures.digest(before(formation.toBuilder().clearRetryMs().build()).build());
    }

    private GlobalManualResolutionRow.Builder before(GlobalFormationRow f) {
        GlobalManualResolutionRow.Builder row = GlobalManualResolutionRow.newBuilder().setFormationBefore(f);
        return fence == null ? row : row.setFenceBefore(fence);
    }

    /** 审计行，操作人与批准人由调用方补上。 */
    GlobalManualResolutionRow.Builder audit(Collection<GlobalTicketRow> tickets, long nowMs) {
        return before(formation).setBattleId(formation.getBattleId()).setFormationClass(kind.getNumber()).setFailedCheck(failedCheck)
                .setResolvedMs(nowMs).setDigestBefore(digest()).addAllTicketsBefore(tickets).setEffectiveDeadlineMs(effectiveDeadlineMs);
    }

    /** 带内结论：已有终局、拒绝（带原因码）或可处置。 */
    ResolveStrandedFormationResponse.Builder answer(Collection<GlobalTicketRow> tickets, long nowMs) {
        ResolveStrandedFormationResponse.Builder answer = ResolveStrandedFormationResponse.newBuilder().setNowMs(nowMs).setFormation(view(tickets));
        if (resolved) {
            return answer.setVerdict(StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_RESOLVED);
        }
        return refusal.isEmpty() ? answer.setVerdict(StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_ELIGIBLE)
                : answer.setVerdict(StrandedFormationVerdict.STRANDED_FORMATION_VERDICT_REFUSED).setRefusal(refusal);
    }

    /** @param tickets 全员当前的票；列表页不读票，传空 */
    private StrandedFormation view(Collection<GlobalTicketRow> tickets) {
        StrandedFormation.Builder view = StrandedFormation.newBuilder().setBattleId(formation.getBattleId()).setState(formation.getState())
                .setOperationId(formation.getOperationId()).setTargetInstanceId(formation.getInstanceId())
                .setMatchMode(formation.getMode()).setConfigId(formation.getConfigId()).setMemberCount(formation.getMembersCount())
                .setActivity(!formation.getActivityContext().isEmpty()).setCreatedMs(formation.getCreatedMs())
                .setDeadlineMs(formation.getDeadlineMs()).setRetryAtMs(formation.getRetryMs())
                .setCreateRequestBytes(formation.getCreateRequest().size()).setFormationClass(kind).setFailedCheck(failedCheck)
                .setEffectiveDeadlineMs(effectiveDeadlineMs).setHasTerminalRow(settled(fence)).setDigest(digest()).setRefusal(refusal);
        if (fence != null) {
            view.setPreflightInstanceId(fence.getPreflightInstanceId()).setOutcomeProtocolVersion(fence.getOutcomeProtocolVersion())
                    .setPreflightSupportedVersion(fence.getPreflightSupportedVersion())
                    .setAdoptedOutcomeProtocolVersion(fence.getAdoptedOutcomeProtocolVersion())
                    .setAdoptedOutcomeObserved(fence.getAdoptedOutcomeObserved())
                    .setTerminalDecisionValue(fence.getTerminalDecision()).setTerminalSourceKind(fence.getSourceKind());
        }
        if (original != null) {
            view.setCreateDecodable(true).setCreateCreatedAtMs(original.getCreatedAtMs()).setCreateDeadlineMs(original.getDeadlineMs())
                    .setCreateAdmitBeforeMs(original.getAdmitBeforeMs()).setCreatePlayerCount(original.getPlayersCount());
        }
        for (GlobalTicketRow ticket : tickets) {
            view.addTickets(StrandedFormationTicket.newBuilder().setPlayerId(ticket.getPlayerId()).setState(ticket.getState())
                    .setFormationId(ticket.getFormationId()).setOwnerRevision(ticket.getOwnerRevision()));
        }
        return view.build();
    }
}
