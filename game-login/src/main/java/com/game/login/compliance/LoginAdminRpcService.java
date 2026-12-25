package com.game.login.compliance;

import com.game.api.DubboGroups;
import com.game.api.LoginAdminService;
import com.game.common.RunMode;
import com.game.common.admin.DualControlValidator;
import com.game.discovery.serviceauth.AdminApprovals;
import com.game.login.dispatch.LoginWorkerPool;
import com.game.login.dispatch.Tips;
import com.game.player.store.AccountLifecycle;
import com.game.player.store.PlayerRow;
import com.game.player.store.PlayerStore;
import com.game.proto.common.base.AdminApproval;
import com.game.proto.login.AccountDeletionResponse;
import com.game.proto.login.ResetAccountRealNameRequest;
import com.game.proto.login.ResetAccountRealNameResponse;
import com.game.proto.login.ScheduleAccountDeletionRequest;
import com.game.table.LoginErrorTip;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;
import org.apache.dubbo.common.constants.CommonConstants;
import org.apache.dubbo.config.annotation.DubboService;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.RpcException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

/**
 * {@link LoginAdminService} 的 Dubbo 提供方（group = {@link DubboGroups#LOGIN}）：
 * 客服重置实名（426）、客服代办注销（427）与支付服务实名 {@code pi} 只读查询。
 *
 * <p>前两条是做完撤不回的后台命令：只收后台（{@link #ADMIN_APP}）的调用，并且要带双人复核的批准记录，发起人就是请求里的操作人
 * （对齐 Go {@code go/login/internal/server/loginadmin/admin_approval.go}）。它们没有请求号、重放收敛到同一个终态，所以不核批准号。
 */
@DubboService(group = DubboGroups.LOGIN)
public class LoginAdminRpcService implements LoginAdminService {

    private static final Logger log = LoggerFactory.getLogger(LoginAdminRpcService.class);
    static final String ALLOWED_REAL_NAME_READER_APP = "game-payment";
    static final String ADMIN_APP = "game-gm-admin";
    private static final String RESET_REAL_NAME = "reset_account_real_name";
    private static final String SCHEDULE_DELETION = "schedule_account_deletion";

    private final PlayerStore store;
    private final AccountDeletionService deletionService;
    private final AntiAddictionGate antiAddictionGate;
    private final Executor executor;
    private final boolean allowUnapproved;
    private final Counter unapprovedResets;
    private final Counter unapprovedDeletions;

    /** @param allowUnapproved 本机开发用：后台命令可以不带批准记录，每次计数告警；生产开着就拒启 */
    @Autowired
    public LoginAdminRpcService(PlayerStore store, AccountDeletionService deletionService,
                                @Autowired(required = false) AntiAddictionGate antiAddictionGate,
                                LoginWorkerPool workers, MeterRegistry meters,
                                @Value("${game.login.admin-allow-unapproved:false}") boolean allowUnapproved,
                                @Value("${game.run-mode:prod}") String runMode) {
        this(store, deletionService, antiAddictionGate, (Executor) workers, meters, allowUnapproved, RunMode.parse(runMode));
    }

    LoginAdminRpcService(PlayerStore store, AccountDeletionService deletionService, AntiAddictionGate antiAddictionGate,
                         Executor executor, MeterRegistry meters, boolean allowUnapproved, RunMode runMode) {
        DualControlValidator.assertProductionPolicy(runMode, allowUnapproved);
        this.store = store;
        this.deletionService = deletionService;
        this.antiAddictionGate = antiAddictionGate;
        this.executor = executor;
        this.allowUnapproved = allowUnapproved;
        this.unapprovedResets = AdminApprovals.unapprovedCounter(meters, "login", RESET_REAL_NAME);
        this.unapprovedDeletions = AdminApprovals.unapprovedCounter(meters, "login", SCHEDULE_DELETION);
        if (allowUnapproved) {
            log.error("[login-admin] game.login.admin-allow-unapproved is on: account commands without a dual-control "
                    + "approval record are accepted; keep it off outside local development");
        }
    }

    @Override
    public CompletableFuture<ResetAccountRealNameResponse> resetAccountRealName(ResetAccountRealNameRequest request) {
        return adminCommand(RESET_REAL_NAME, request.getOperator(), request.getApproval(), unapprovedResets,
                () -> doResetRealName(request));
    }

    @Override
    public CompletableFuture<AccountDeletionResponse> scheduleAccountDeletion(ScheduleAccountDeletionRequest request) {
        return adminCommand(SCHEDULE_DELETION, request.getOperator(), request.getApproval(), unapprovedDeletions,
                () -> doScheduleDeletion(request));
    }

    @Override
    public CompletableFuture<String> realNamePiOfPlayer(long playerId) {
        return fromApp(ALLOWED_REAL_NAME_READER_APP, "real_name_pi_of_player",
                () -> onWorkers(() -> store.findRealNamePiByPlayerId(playerId)));
    }

    private <T> CompletableFuture<T> adminCommand(String action, String operator, AdminApproval approval, Counter unapproved,
                                                  Supplier<T> task) {
        return fromApp(ADMIN_APP, action, () -> {
            try {
                AdminApprovals.requireForOperator(approval, operator, !allowUnapproved, unapproved, "login", action);
            } catch (SecurityException e) {
                log.warn("[login-admin] rejected {}: dual control approval missing or invalid", action);
                // 裸的 SecurityException 过了线只剩 UNKNOWN，后台会把「被拒绝、什么都没做」记成「结果未知」
                return CompletableFuture.failedFuture(new RpcException(RpcException.AUTHORIZATION_EXCEPTION,
                        action + " dual control approval refused"));
            }
            return onWorkers(task);
        });
    }

    /** 只放行指定应用的调用；调用方应用名缺失或为空同样拒绝。 */
    private static <T> CompletableFuture<T> fromApp(String allowedApp, String action, Supplier<CompletableFuture<T>> call) {
        String remoteApp = RpcContext.getServerAttachment().getAttachment(CommonConstants.REMOTE_APPLICATION_KEY);
        if (!allowedApp.equals(remoteApp)) {
            log.warn("[login-admin] rejected {} from unauthorized caller={}", action, remoteApp);
            return CompletableFuture.failedFuture(new RpcException(RpcException.AUTHORIZATION_EXCEPTION,
                    action + " caller not allowed"));
        }
        return call.get();
    }

    ResetAccountRealNameResponse doResetRealName(ResetAccountRealNameRequest req) {
        boolean hasPlayer = req.getPlayerId() != 0;
        boolean hasAccount = !req.getAccount().isEmpty();
        if (hasPlayer == hasAccount || !boundedText(req.getOperator(), 64) || !boundedText(req.getReason(), 256)) {
            throw new IllegalArgumentException(
                    "exactly one of player_id / account, plus operator (<=64B) and reason (<=256B), are required");
        }
        String account = req.getAccount();
        if (account.isEmpty()) {
            Optional<PlayerRow> player = store.findPlayer(req.getPlayerId());
            if (player.isEmpty()) {
                return ResetAccountRealNameResponse.newBuilder()
                        .setErrorMessage(Tips.of(LoginErrorTip.login_error.kLoginAccountNotFound_VALUE))
                        .build();
            }
            account = player.get().getAccount();
        }
        PlayerStore.ResetRealNameOutcome outcome = store.resetAccountRealName(account);
        if (!outcome.found()) {
            return ResetAccountRealNameResponse.newBuilder()
                    .setErrorMessage(Tips.of(LoginErrorTip.login_error.kLoginAccountNotFound_VALUE))
                    .build();
        }
        if (antiAddictionGate != null && antiAddictionGate.realNameService() != null) {
            antiAddictionGate.realNameService().forgetPendingQuietly(account);
        }
        log.info("[real-name] admin reset account={} had_real_name={} operator={} approval_id={} approver={} reason={}",
                AccountDeletionService.maskAccount(account), outcome.hadRealName(), req.getOperator(),
                req.getApproval().getApprovalId(), req.getApproval().getApprover(), req.getReason());
        return ResetAccountRealNameResponse.newBuilder().setHadRealName(outcome.hadRealName()).build();
    }

    AccountDeletionResponse doScheduleDeletion(ScheduleAccountDeletionRequest req) {
        if (req.getPlayerId() == 0 || !boundedText(req.getOperator(), 64) || !boundedText(req.getReason(), 256)) {
            throw new IllegalArgumentException("player_id, operator (<=64B) and reason (<=256B) are required");
        }
        Optional<PlayerRow> player = store.findPlayer(req.getPlayerId());
        if (player.isEmpty()) {
            return AccountDeletionService.tipReply(LoginErrorTip.login_error.kLoginAccountNotFound_VALUE);
        }
        String account = player.get().getAccount();
        log.info("[account-deletion] admin schedule player={} account={} operator={} approval_id={} approver={} reason={}",
                Long.toUnsignedString(req.getPlayerId()), AccountDeletionService.maskAccount(account), req.getOperator(),
                req.getApproval().getApprovalId(), req.getApproval().getApprover(), req.getReason());
        return deletionService.request(account, AccountLifecycle.SOURCE_ADMIN, false, "");
    }

    private static boolean boundedText(String s, int maxBytes) {
        return !s.isBlank() && s.getBytes(StandardCharsets.UTF_8).length <= maxBytes;
    }

    private <T> CompletableFuture<T> onWorkers(Supplier<T> task) {
        try {
            return CompletableFuture.supplyAsync(task, executor);
        } catch (RejectedExecutionException e) {
            return CompletableFuture.failedFuture(e);
        }
    }
}
