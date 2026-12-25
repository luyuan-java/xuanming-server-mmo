package com.game.data.admin;

import com.game.common.admin.DualControlValidator;
import com.game.data.ops.OpsException;
import com.game.data.ops.OpsRequests.Approval;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

/**
 * 甲级命令的双人复核（主仓 docs/design/admin-identity-and-dual-control.md §3、§5.5；对应 Go {@code dataserviceserver.go}
 * 的 {@code admitApproval}）：回档、批量回收、取消作业、摘孤儿角色会改玩家数据或做完撤不回，请求体必须带第二个人的批准记录。
 * 核对排在口令之后、读库与幂等重放之前。没有放行开关，本机联调也照带。
 */
final class DualControl {

    private static final Logger audit = LoggerFactory.getLogger("game.audit.ops");

    private DualControl() {
    }

    /** 试跑不要求批准记录；带了就照样核，只是不要求单号等于幂等键（同 Go {@code BatchRecallItems}）。 */
    static void requireUnlessPreview(String action, boolean preview, Approval approval, String operator, String requestId) {
        if (!preview || approval != null) {
            require(action, requestId, approval, operator, preview ? null : requestId);
        }
    }

    /**
     * 不合格一律 403 {@code approval_rejected}。
     *
     * @param target    留痕用：动的是哪张单 / 哪个作业 / 哪名玩家
     * @param operator  操作人（{@link AdminAuthFilter} 保证非空），必须就是发起人
     * @param requestId 幂等键：批准单号必须就是它，一张批准单只执行一次；没有请求号的命令传 {@code null}
     */
    static void require(String action, String target, Approval approval, String operator, String requestId) {
        Approval a = approval == null ? new Approval(null, null, null, 0) : approval;
        try {
            DualControlValidator.validate(a.approvalId(), a.proposer(), a.approver(), a.approvedAtMs(), operator, requestId,
                    true);
        } catch (SecurityException e) {
            audit.warn("[DualControl] rejected action={} target={} operator={}", action, AdminAuthFilter.printable(target), operator);
            throw new OpsException(HttpStatus.FORBIDDEN, OpsException.APPROVAL_REJECTED, e.getMessage());
        }
        audit.info("[DualControl] approved action={} target={} operator={} approval_id={} approver={}", action,
                AdminAuthFilter.printable(target), operator, a.approvalId().strip(), a.approver().strip());
    }
}
