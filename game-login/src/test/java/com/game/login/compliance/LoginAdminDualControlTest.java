package com.game.login.compliance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.game.common.RunMode;
import com.game.discovery.serviceauth.AdminApprovals;
import com.game.player.store.PlayerStore;
import com.game.proto.common.base.AdminApproval;
import com.game.proto.login.ResetAccountRealNameRequest;
import com.game.proto.login.ScheduleAccountDeletionRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 账号命令（代办注销、重置实名）只收后台的调用，并且要带合格的双人复核批准记录。 */
class LoginAdminDualControlTest {

    private final PlayerStore store = mock(PlayerStore.class);
    private final AccountDeletionService deletion = mock(AccountDeletionService.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    @AfterEach
    void clearCaller() {
        RpcContext.removeServerAttachment();
    }

    @Test
    void 不是后台发来的调用_带着合格的批准也拒绝() {
        LoginAdminRpcService service = service(false);
        for (String app : new String[] {null, "", "game-payment", "game-gate"}) {
            caller(app);
            assertUnauthorized(service.scheduleAccountDeletion(deletionOf("alice", approval("alice", "bob"))));
            assertUnauthorized(service.resetAccountRealName(resetOf("alice", approval("alice", "bob"))));
        }
        assertNothingDone();
    }

    @Test
    void 缺批准_自己批自己_发起人不是操作人_都拒绝且不碰数据() {
        LoginAdminRpcService service = service(false);
        caller(LoginAdminRpcService.ADMIN_APP);
        for (AdminApproval bad : new AdminApproval[] {
                AdminApproval.getDefaultInstance(), approval("alice", "alice"), approval("carol", "bob")}) {
            assertUnauthorized(service.scheduleAccountDeletion(deletionOf("alice", bad)));
            assertUnauthorized(service.resetAccountRealName(resetOf("alice", bad)));
        }
        assertNothingDone();
        assertThat(accepted("schedule_account_deletion")).isZero();
        assertThat(accepted("reset_account_real_name")).isZero();
    }

    @Test
    void 空白操作人不能借此绕过发起人核对() {
        LoginAdminRpcService service = service(false);
        caller(LoginAdminRpcService.ADMIN_APP);
        assertInvalid(service.scheduleAccountDeletion(deletionOf("  ", approval("alice", "bob"))));
        assertInvalid(service.resetAccountRealName(resetOf("  ", approval("alice", "bob"))));
        assertNothingDone();
    }

    @Test
    void 批准合格就执行_不计入未批准读数() {
        when(store.resetAccountRealName("acct")).thenReturn(new PlayerStore.ResetRealNameOutcome(true, true));
        LoginAdminRpcService service = service(false);
        caller(LoginAdminRpcService.ADMIN_APP);
        assertThat(service.resetAccountRealName(resetOf("alice", approval("alice", "bob"))).join().getHadRealName()).isTrue();
        assertThat(accepted("reset_account_real_name")).isZero();
    }

    @Test
    void 本机放开后不带批准也收并计数_带了不合格的照样拒绝() {
        when(store.resetAccountRealName("acct")).thenReturn(new PlayerStore.ResetRealNameOutcome(true, false));
        LoginAdminRpcService service = service(true);
        caller(LoginAdminRpcService.ADMIN_APP);
        assertThat(service.resetAccountRealName(resetOf("alice", AdminApproval.getDefaultInstance())).join().hasErrorMessage()).isFalse();
        assertThat(accepted("reset_account_real_name")).isEqualTo(1.0);
        assertUnauthorized(service.resetAccountRealName(resetOf("alice", approval("carol", "bob"))));
        assertThat(accepted("reset_account_real_name")).isEqualTo(1.0);
    }

    @Test
    void 生产模式开着放行开关就拒绝启动() {
        assertThatThrownBy(() -> new LoginAdminRpcService(store, deletion, null, Runnable::run, meters, true, RunMode.PROD))
                .isInstanceOf(IllegalStateException.class);
    }

    private LoginAdminRpcService service(boolean allowUnapproved) {
        return new LoginAdminRpcService(store, deletion, null, Runnable::run, meters, allowUnapproved, RunMode.DEV);
    }

    private static void caller(String app) {
        RpcContext.removeServerAttachment();
        if (app != null) {
            RpcContext.getServerAttachment().setAttachment(CommonConstants.REMOTE_APPLICATION_KEY, app);
        }
    }

    private static ScheduleAccountDeletionRequest deletionOf(String operator, AdminApproval approval) {
        return ScheduleAccountDeletionRequest.newBuilder().setPlayerId(501).setOperator(operator).setReason("ticket-1")
                .setApproval(approval).build();
    }

    private static ResetAccountRealNameRequest resetOf(String operator, AdminApproval approval) {
        return ResetAccountRealNameRequest.newBuilder().setAccount("acct").setOperator(operator).setReason("ticket-1")
                .setApproval(approval).build();
    }

    private static AdminApproval approval(String proposer, String approver) {
        return AdminApproval.newBuilder().setApprovalId("10088").setProposer(proposer).setApprover(approver)
                .setApprovedAtMs(1_700_000_000_000L).build();
    }

    /** 只有这个错误码过了线还认得出是「拒绝」，后台才不会记成「结果未知」。 */
    private static void assertUnauthorized(CompletableFuture<?> call) {
        assertThatThrownBy(call::join).isInstanceOf(CompletionException.class).cause().isInstanceOfSatisfying(RpcException.class,
                refused -> assertThat(refused.getCode()).isEqualTo(RpcException.AUTHORIZATION_EXCEPTION));
    }

    private static void assertInvalid(CompletableFuture<?> call) {
        assertThatThrownBy(call::join).isInstanceOf(CompletionException.class).hasCauseInstanceOf(IllegalArgumentException.class);
    }

    private void assertNothingDone() {
        verify(store, never()).findPlayer(anyLong());
        verify(store, never()).resetAccountRealName(anyString());
        verify(deletion, never()).request(any(), anyInt(), org.mockito.ArgumentMatchers.anyBoolean(), any());
    }

    private double accepted(String action) {
        return meters.get(AdminApprovals.UNAPPROVED_METRIC).tag("service", "login").tag("action", action).counter().count();
    }
}
