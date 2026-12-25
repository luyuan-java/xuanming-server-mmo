package com.game.mall;

import com.game.common.admin.DualControlValidator;

/** 后台双人复核的批准记录（主仓 docs/design/admin-identity-and-dual-control.md §5.4）。它在请求正文里，所以被 HMAC 签名覆盖。 */
public record AdminApproval(String approvalId, String proposer, String approver, long approvedAtMs) {
    /** 带批准记录的管理写命令：请求号与批准记录。 */
    public interface Command {
        String requestId();
        AdminApproval approval();
    }

    /**
     * 不合格一律 403。规则用全仓共用的 {@link DualControlValidator}；商城请求里没有操作人字段，对应的约束是「请求号就是批准号」：
     * 一次批准只能执行一次。
     */
    static void require(Command command) {
        AdminApproval approval = command.approval();
        if (approval == null) { throw new MallException(403, "dual-control approval record is missing"); }
        try {
            DualControlValidator.validate(approval.approvalId(), approval.proposer(), approval.approver(), approval.approvedAtMs(),
                null, command.requestId(), true);
        } catch (SecurityException refused) {
            throw new MallException(403, refused.getMessage());
        }
    }
}
