package com.game.rank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.api.RankAdminService;
import com.game.discovery.serviceauth.AdminApprovals;
import com.game.discovery.serviceauth.ServiceCallSignatures;
import com.game.proto.common.base.AdminApproval;
import com.game.proto.rank.*;
import com.game.table.CommonErrorTip;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.CompletionException;
import org.apache.dubbo.rpc.RpcException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 内部写接口的入口：谁能调、后台的摘榜要双人复核、每次写按最终结局计数。 */
class RankDualControlTest {

    private static final Map<String, String> SECRETS =
            Map.of("admin", "0123456789abcdef0123456789abcdef", "match", "fedcba9876543210fedcba9876543210");

    private final RankH2 db = new RankH2();
    private final long now = db.clock.get();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private long board;

    @BeforeEach
    void board() throws SQLException {
        board = db.open(false);
        db.submit(board, 0, 1, RankSubmitMode.RANK_SUBMIT_SET, RankH2.score(42, 30, 1), RankH2.score(43, 20, 2));
    }

    @AfterEach
    void close() throws SQLException {
        db.close();
    }

    private RankProvider provider(boolean allowUnapproved, String runMode) {
        return new RankProvider(db.store, new ServiceCallSignatures(SECRETS, db.clock::get), meters, allowUnapproved, runMode);
    }

    private RemoveRankEntryRequest removal(String method, String caller, long entity, long request, AdminApproval approval) {
        var removal = RankH2.removal(board, entity, request).toBuilder();
        if (approval != null)
            removal.setApproval(approval);
        return ServiceCallSignatures.sign(method, removal.build(), caller, SECRETS.get(caller), now);
    }

    private AdminApproval approval(String id, String proposer, String approver) {
        return AdminApproval.newBuilder().setApprovalId(id).setProposer(proposer).setApprover(approver).setApprovedAtMs(now).build();
    }

    private double writes(String operation, String outcome) {
        return meters.get("game.rank.write").tag("operation", operation).tag("outcome", outcome).counter().count();
    }

    private double unapproved(String action) {
        return meters.get(AdminApprovals.UNAPPROVED_METRIC).tag("service", "rank").tag("action", action).counter().count();
    }

    @Test
    void 后台摘榜必须带双人复核且批准号就是请求号_match自动摘不用带() throws Exception {
        try (var provider = provider(false, "prod")) {
            String method = RankAdminService.REMOVE_METHOD;
            for (var refused : new AdminApproval[] {null, approval("20001", "alice", "alice"), approval("20099", "alice", "bob")}) {
                assertThat(provider.removeRankEntry(removal(method, "admin", 42, 20001, refused)).join().getErrorMessage().getId())
                        .isEqualTo(CommonErrorTip.common_error.kInvalidParameter_VALUE);
            }
            assertThat(db.count("SELECT COUNT(*) FROM rank_mutation")).as("不合格的请求不碰库").isZero();
            assertThat(writes("remove", "rejected")).as("也不算写接口的一次调用").isZero();

            var approved = removal(method, "admin", 42, 20001, approval("20001", "alice", "bob"));
            assertThat(provider.removeRankEntry(approved).join().getErrorMessage().getId()).isZero();
            assertThat(provider.removeRankEntry(approved).join().getErrorMessage().getId()).as("一次批准只执行一次，再调是重放").isZero();
            assertThat(provider.removeRankEntry(removal(method, "match", 43, 20002, null)).join().getErrorMessage().getId()).isZero();
            assertThat(db.count("SELECT COUNT(*) FROM rank_score")).isZero();

            // 批准过也只能摘单条：整代隐藏只认开榜方
            assertThat(provider.deleteRankGeneration(removal(RankAdminService.DELETE_METHOD, "admin", 0, 20003, approval("20003", "alice", "bob")))
                    .join().getErrorMessage().getId()).isEqualTo(RankStore.INVALID);
            assertThat(writes("remove", "ok")).isEqualTo(2);
            assertThat(writes("remove", "replay")).isEqualTo(1);
            assertThat(writes("delete", "rejected")).isEqualTo(1);
            assertThat(unapproved("remove_entry")).isZero();
        }
    }

    @Test
    void 应急开关放行的每次都计数_生产开着就拒启() throws Exception {
        try (var provider = provider(true, "dev")) {
            assertThat(provider.removeRankEntry(removal(RankAdminService.REMOVE_METHOD, "admin", 42, 20001, null)).join().getErrorMessage().getId())
                    .isZero();
            assertThat(unapproved("remove_entry")).isEqualTo(1);
            assertThat(unapproved("delete_generation")).isZero();
        }
        assertThatThrownBy(() -> provider(true, "prod")).isInstanceOf(RuntimeException.class);
    }

    @Test
    void 签名不对按鉴权错误结束_写接口的结局逐类计数() throws Exception {
        try (var provider = provider(false, "prod")) {
            var batch = RankH2.batch(board, 0, 2, RankSubmitMode.RANK_SUBMIT_SET, RankH2.score(44, 1, 3));
            assertThatThrownBy(() -> provider.submitRankScores(batch).join()).isInstanceOf(CompletionException.class)
                    .hasCauseInstanceOf(RpcException.class)
                    .satisfies(refused -> assertThat(((RpcException) refused.getCause()).getCode()).isEqualTo(RpcException.AUTHORIZATION_EXCEPTION));

            var signed = ServiceCallSignatures.sign(RankAdminService.SUBMIT_METHOD, batch, "match", SECRETS.get("match"), now);
            assertThat(provider.submitRankScores(signed).join().getCommittedCursor()).isEqualTo(2);
            assertThat(provider.submitRankScores(signed).join().getDuplicated()).isTrue();
            var gap = ServiceCallSignatures.sign(RankAdminService.SUBMIT_METHOD, batch.toBuilder().setSourceCursor(9).build(), "match",
                    SECRETS.get("match"), now);
            assertThat(provider.submitRankScores(gap).join().getErrorMessage().getId()).isEqualTo(RankStore.CURSOR);
            db.update("DROP TABLE rank_input_receipt");
            var broken = ServiceCallSignatures.sign(RankAdminService.SUBMIT_METHOD, batch.toBuilder().setSourceCursor(3).build(), "match",
                    SECRETS.get("match"), now);
            assertThat(provider.submitRankScores(broken).join().getErrorMessage().getId())
                    .isEqualTo(CommonErrorTip.common_error.kServiceUnavailable_VALUE);
            for (String outcome : new String[] {"ok", "replay", "rejected", "error"}) assertThat(writes("submit", outcome)).as(outcome).isEqualTo(1);
        }
    }
}
