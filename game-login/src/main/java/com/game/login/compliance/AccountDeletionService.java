package com.game.login.compliance;

import com.game.common.release.ReleaseTrack;
import com.game.common.workshard.LoopLiveness;
import com.game.discovery.presence.PlayerPushes;
import com.game.discovery.workshard.LoopLivenessMeters;
import com.game.login.auth.PassportProvider;
import com.game.login.dispatch.Tips;
import com.game.login.ownership.OwnerTakeovers;
import com.game.login.token.LoginTokens;
import com.game.player.store.AccountLifecycle;
import com.game.player.store.PlayerRow;
import com.game.player.store.PlayerStore;
import com.game.player.store.PlayerStore.AccountDeletionOutcome;
import com.game.player.store.PlayerStore.AccountDeletionStatus;
import com.game.player.store.PlayerStore.DeletionBacklog;
import com.game.player.store.PlayerStore.DeletionBlocker;
import com.game.player.store.PlayerStore.FinishDeletionOutcome;
import com.game.player.store.PlayerStore.RoleRemovalStatus;
import com.game.player.store.RoleDeletionPrecheck;
import com.game.proto.login.AccountDeletionBlocker;
import com.game.proto.login.AccountDeletionResponse;
import com.game.table.LoginErrorTip;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * 账号注销编排服务与后台执行器（对齐 Go {@code go/login/internal/logic/pkg/accountdeletion}）：
 * <ul>
 *   <li>{@link #request}：可选 Apple 授权码换票 → 目录预检与进入冷静期 → 撤销 Apple 授权、吊销全量令牌家族、踢掉在线角色；</li>
 *   <li>{@link #cancel}：冷静期内撤销回正常态，执行中回 2040（{@code kLoginAccountDeletionInProgress}）；</li>
 *   <li>{@link #runExecutorOnce}：每 30s 按租约认领到期账号 → 吊销令牌 → 逐角踢线并经角色栅栏删除 → 按库里的待清名单
 *       （{@code account_role_removal}）让各服务把这名角色的数据清完 → 写入匿名回执并删账号行。</li>
 * </ul>
 */
public final class AccountDeletionService implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(AccountDeletionService.class);
    static final int CLAIM_BATCH = 8;
    static final Duration EXECUTION_LEASE = Duration.ofMinutes(2);
    static final Duration EXECUTOR_INTERVAL = Duration.ofSeconds(30);
    /** 一个账号一轮最多花在分批清理上的时间：一批 {@link #CLAIM_BATCH} 个账号都用满，也赶在执行租约之内。没清完的下一轮接着清。 */
    static final Duration PURGE_BUDGET = Duration.ofSeconds(10);
    private static final long PURGE_BATCH_PAUSE_MS = 100;
    /** 冷静期满这么久还没删完算逾期（同 Go {@code store.DeletionOverdueAfter}）。 */
    static final Duration OVERDUE_AFTER = Duration.ofHours(24);

    /** Sign in with Apple 授权撤销适配（未配置时为 null，注销仍照常推进）。 */
    public interface AppleRevoker {
        String exchangeCode(String authorizationCode) throws InvalidAppleCodeException;
        void revoke(String token);

        final class InvalidAppleCodeException extends Exception {
            public InvalidAppleCodeException(String message) {
                super(message);
            }
        }
    }

    public record RoundResult(int claimed, int finished, int waiting, int failed) {
    }

    private final PlayerStore store;
    private final LoginTokens tokens;
    private final OwnerTakeovers takeovers;
    private final RoleDeletionPrecheck precheck;
    private final Duration coolingOff;
    private final AppleRevoker appleRevoker;
    private final boolean executorEnabled;
    private final MeterRegistry meters;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile ScheduledExecutorService scheduler;
    private final LoopLiveness liveness = new LoopLiveness("login", "account_deletion");
    private volatile DeletionBacklog backlog = new DeletionBacklog(0, 0);
    private volatile PlayerPushes pushes;
    private volatile java.util.function.Consumer<String> passportUserDeleter;
    private volatile List<java.util.function.LongPredicate> rolePurgeCleanups = List.of();

    public AccountDeletionService withPlayerPushes(PlayerPushes pushes) {
        this.pushes = pushes;
        return this;
    }

    /** 注入官方通行证删用户回调（角色全删完之后、删游戏账号行之前执行；失败即阻断 finish 待下轮重试）。 */
    public AccountDeletionService withPassportUserDeleter(java.util.function.Consumer<String> deleter) {
        this.passportUserDeleter = deleter;
        return this;
    }

    /**
     * 注入跨服务删角收尾清理（如 guild 帮主自动让位 / 解散、match 删剧本与待摘评级榜）。每次调用清一批：{@code true} 是这名角色在那边
     * 已经没有剩，{@code false} 是这一批提交了、还有剩，接着调；清不下去抛异常。任何一家没清完都不收尾，下一轮接着清。
     */
    public AccountDeletionService withRolePurgeCleanups(List<java.util.function.LongPredicate> cleanups) {
        this.rolePurgeCleanups = cleanups == null ? List.of() : List.copyOf(cleanups);
        return this;
    }

    public AccountDeletionService(PlayerStore store, LoginTokens tokens, OwnerTakeovers takeovers,
                                  RoleDeletionPrecheck precheck, Duration coolingOff,
                                  AppleRevoker appleRevoker, boolean executorEnabled, MeterRegistry meters) {
        this.store = Objects.requireNonNull(store, "store");
        this.tokens = Objects.requireNonNull(tokens, "tokens");
        this.takeovers = takeovers;
        this.precheck = precheck == null ? RoleDeletionPrecheck.SQL_FULL : precheck;
        this.coolingOff = coolingOff == null ? Duration.ofDays(7) : coolingOff;
        this.appleRevoker = appleRevoker;
        this.executorEnabled = executorEnabled;
        this.meters = meters;
    }

    /** 申请注销（本人 {@code SOURCE_USER} 或运维代办 {@code SOURCE_ADMIN}）。 */
    public AccountDeletionResponse request(String account, int source, boolean isApple, String authorizationCode) {
        String appleToken = null;
        if (isApple && appleRevoker != null) {
            try {
                appleToken = appleRevoker.exchangeCode(authorizationCode);
            } catch (AppleRevoker.InvalidAppleCodeException e) {
                countRequest("reauth");
                return tipReply(LoginErrorTip.login_error.kLoginAccountDeletionReauthRequired_VALUE);
            } catch (RuntimeException e) {
                log.error("[account-deletion] apple code exchange failed: {}", e.getClass().getSimpleName());
                countRequest("error");
                return tipReply(LoginErrorTip.login_error.kLoginAuthProviderUnavailable_VALUE);
            }
        }
        AccountDeletionOutcome outcome;
        try {
            outcome = store.requestAccountDeletion(account, source, coolingOff, precheck);
        } catch (RuntimeException e) {
            log.error("[account-deletion] request failed account={} err={}", maskAccount(account), e.toString());
            countRequest("error");
            return tipReply(LoginErrorTip.login_error.kLoginAccountDeletionBusy_VALUE);
        }
        AccountDeletionResponse reply = toProtoReply(outcome);
        countRequest(outcomeLabel(outcome.status()));
        if (outcome.status() != AccountDeletionStatus.OK
                || outcome.lifecycle() == null
                || outcome.lifecycle().deletionState() == AccountLifecycle.DELETION_NONE) {
            return reply;
        }
        if (appleToken != null) {
            try {
                appleRevoker.revoke(appleToken);
            } catch (RuntimeException e) {
                log.error("[account-deletion] apple revoke failed after schedule account={} err={}",
                        maskAccount(account), e.getClass().getSimpleName());
            }
        }
        signOutQuietly(account, LoginErrorTip.login_error.kLoginAccountDeletionPending_VALUE);
        log.info("[account-deletion] scheduled account={} source={} execute_after_ms={}",
                maskAccount(account), source, outcome.lifecycle().deletionExecuteAfterMs());
        return reply;
    }

    /** 冷静期内撤销注销。 */
    public AccountDeletionResponse cancel(String account) {
        AccountDeletionOutcome outcome;
        try {
            outcome = store.cancelAccountDeletion(account);
        } catch (RuntimeException e) {
            log.error("[account-deletion] cancel failed account={} err={}", maskAccount(account), e.toString());
            return tipReply(LoginErrorTip.login_error.kLoginAccountDeletionBusy_VALUE);
        }
        if (outcome.status() == AccountDeletionStatus.OK) {
            log.info("[account-deletion] cancelled or idle account={}", maskAccount(account));
        }
        return toProtoReply(outcome);
    }

    /** 后台执行器单轮推进（同步方法，供定时线程与测试直接调用）。 */
    public RoundResult runExecutorOnce() {
        List<String> claimed = store.claimDueAccountDeletions(CLAIM_BATCH, EXECUTION_LEASE);
        int finished = 0;
        int waiting = 0;
        int failed = 0;
        for (String account : claimed) {
            if (Thread.currentThread().isInterrupted()) {
                break; // 停机：剩下的等租约过期由别的副本认领
            }
            StepResult step;
            try {
                step = executeOne(account);
            } catch (RuntimeException e) {
                log.error("[account-deletion] executor step failed account={} err={}", maskAccount(account), e.toString());
                step = StepResult.FAILED; // 一个账号出错不拖累同一批里的其他账号
            }
            switch (step) {
                case FINISHED -> { finished++; countExecutor("finished"); }
                case WAITING -> { waiting++; countExecutor("waiting"); }
                case FAILED -> { failed++; countExecutor("error"); }
            }
        }
        // 运维摘掉的孤儿角色也在待清名单里，账号却没在注销，上面按账号认领轮不到
        long purgeDeadline = System.nanoTime() + PURGE_BUDGET.toNanos();
        for (long removed : store.listRemovalsOutsideDeletion(CLAIM_BATCH)) {
            settleRemoval(removed, purgeDeadline);
        }
        return new RoundResult(claimed.size(), finished, waiting, failed);
    }

    private enum StepResult { FINISHED, WAITING, FAILED }

    private StepResult executeOne(String account) {
        String masked = maskAccount(account);
        try {
            tokens.revokeAll(account);
        } catch (RuntimeException e) {
            log.error("[account-deletion] executor revoke tokens failed account={} err={}", masked, e.getClass().getSimpleName());
        }
        var opt = store.readAccountLifecycle(account, false);
        if (opt.isEmpty()) {
            return StepResult.FINISHED;
        }
        if (opt.get().deletionState() != AccountLifecycle.DELETION_DELETING) {
            log.error("[account-deletion] claimed account not in DELETING account={} state={}",
                    masked, opt.get().deletionState());
            return StepResult.FAILED;
        }
        List<PlayerRow> roles = store.listPlayers(account);
        boolean pending = false;
        for (PlayerRow role : roles) {
            kickRole(role, LoginErrorTip.login_error.kLoginAccountDeletionInProgress_VALUE);
            RoleRemovalStatus status = store.removeRoleForDeletion(account, role.getPlayerId(), precheck);
            if (status == RoleRemovalStatus.BUSY || status == RoleRemovalStatus.BLOCKED) {
                log.info("[account-deletion] role not ready for removal player={} status={}",
                        Long.toUnsignedString(role.getPlayerId()), status);
                pending = true;
            }
        }
        long purgeDeadline = System.nanoTime() + PURGE_BUDGET.toNanos();
        for (long removed : store.listUnsettledRemovals(account)) {
            pending |= !settleRemoval(removed, purgeDeadline);
        }
        if (pending) {
            return StepResult.WAITING;
        }
        java.util.function.Consumer<String> deleter = passportUserDeleter;
        var passportSub = PassportProvider.subjectOf(account);
        if (deleter != null && passportSub.isPresent()) {
            try {
                deleter.accept(passportSub.get());
            } catch (RuntimeException e) {
                log.error("[account-deletion] passport delete-user failed account={} err={}",
                        masked, e.getClass().getSimpleName());
                return StepResult.FAILED;
            }
        }
        try {
            FinishDeletionOutcome fin = store.finishAccountDeletion(account);
            if (!fin.done()) {
                log.info("[account-deletion] waiting for {} remaining roles account={}", fin.remainingRoles(), masked);
                return StepResult.WAITING;
            }
            log.info("[account-deletion] account deleted account={}", masked);
            return StepResult.FINISHED;
        } catch (RuntimeException e) {
            log.error("[account-deletion] finish failed account={} err={}", masked, e.toString());
            return StepResult.FAILED;
        }
    }

    private void signOutQuietly(String account, int reasonTipId) {
        try {
            tokens.revokeAll(account);
        } catch (RuntimeException e) {
            log.error("[account-deletion] revoke tokens failed account={} err={}",
                    maskAccount(account), e.getClass().getSimpleName());
        }
        try {
            for (PlayerRow role : store.listPlayers(account)) {
                kickRole(role, reasonTipId);
            }
        } catch (RuntimeException e) {
            log.info("[account-deletion] list roles for kick failed account={} err={}",
                    maskAccount(account), e.toString());
        }
    }

    /** 先向 gate 下发带原因的踢线（推 34 号并通知 scene 立即退场），再对仍持权的角色发归属接管（直接结束挂机月卡离线托管与断线保留）。 */
    private void kickRole(PlayerRow role, int reasonTipId) {
        PlayerPushes gatePushes = pushes;
        if (gatePushes != null && reasonTipId > 0) {
            try {
                gatePushes.kick(role.getPlayerId(), reasonTipId)
                        .toCompletableFuture()
                        .orTimeout(2, TimeUnit.SECONDS)
                        .join();
            } catch (RuntimeException e) {
                log.debug("[account-deletion] gate kick push failed player={} tip={} err={}",
                        Long.toUnsignedString(role.getPlayerId()), reasonTipId, e.getClass().getSimpleName());
            }
        }
        if (takeovers != null && role.getOwnerEpoch() > 0) {
            takeovers.request(role.getPlayerId(), role.getOwnerEpoch());
        }
    }

    /** 清一名已删角色在各服务的数据；全部清完才从待清名单里去掉，返回是否已去掉。 */
    private boolean settleRemoval(long playerId, long deadlineNanos) {
        boolean clean = true;
        for (java.util.function.LongPredicate cleanup : rolePurgeCleanups) {
            clean &= purgeAll(cleanup, playerId, deadlineNanos); // 一家没清完不耽误其他家
        }
        if (clean) {
            store.settleRemoval(playerId);
        }
        return clean;
    }

    /** 让一个参与者一批接一批清到没有剩；至少调一次，到点、出错或停机就留给下一轮。 */
    private static boolean purgeAll(java.util.function.LongPredicate cleanup, long playerId, long deadlineNanos) {
        try {
            while (!cleanup.test(playerId)) {
                if (System.nanoTime() - deadlineNanos >= 0) {
                    log.info("[account-deletion] role data left for the next round player={}", Long.toUnsignedString(playerId));
                    return false;
                }
                Thread.sleep(PURGE_BATCH_PAUSE_MS);
            }
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (RuntimeException e) {
            log.warn("[account-deletion] participant purge failed player={} err={}",
                    Long.toUnsignedString(playerId), e.toString());
            return false;
        }
    }

    static AccountDeletionResponse toProtoReply(AccountDeletionOutcome outcome) {
        AccountDeletionResponse.Builder b = AccountDeletionResponse.newBuilder();
        if (outcome.lifecycle() != null) {
            b.setState(outcome.lifecycle().deletionState());
            b.setExecuteAfter(outcome.lifecycle().deletionExecuteAfterMs() / 1000L);
        }
        switch (outcome.status()) {
            case OK -> {}
            case NOT_FOUND -> b.setErrorMessage(Tips.of(LoginErrorTip.login_error.kLoginAccountNotFound_VALUE));
            case BLOCKED -> {
                b.setErrorMessage(Tips.of(LoginErrorTip.login_error.kLoginAccountDeletionBlocked_VALUE));
                for (DeletionBlocker blk : outcome.blockers()) {
                    b.addBlockers(AccountDeletionBlocker.newBuilder()
                            .setPlayerId(blk.playerId())
                            .setReason(blk.reason())
                            .build());
                }
            }
            case TOO_LATE -> b.setErrorMessage(Tips.of(LoginErrorTip.login_error.kLoginAccountDeletionInProgress_VALUE));
            case RETRY -> b.setErrorMessage(Tips.of(LoginErrorTip.login_error.kLoginAccountDeletionBusy_VALUE));
        }
        return b.build();
    }

    public static AccountDeletionResponse tipReply(int tipId) {
        return AccountDeletionResponse.newBuilder().setErrorMessage(Tips.of(tipId)).build();
    }

    /** 脱敏账号日志（仅保留前 4 后 2 字符）。 */
    public static String maskAccount(String account) {
        if (account == null || account.length() <= 8) {
            return "***";
        }
        return account.substring(0, 4) + "***" + account.substring(account.length() - 2);
    }

    private static String outcomeLabel(AccountDeletionStatus status) {
        return switch (status) {
            case OK -> "ok";
            case BLOCKED -> "blocked";
            case NOT_FOUND -> "not_found";
            case TOO_LATE, RETRY -> "error";
        };
    }

    private void countRequest(String outcome) {
        if (meters != null) {
            meters.counter("game.login.account.deletion.request", "outcome", outcome).increment();
        }
    }

    private void countExecutor(String result) {
        if (meters != null) {
            meters.counter("game.login.account.deletion.executor", "result", result).increment();
        }
    }

    @Override
    public void start() {
        start(ReleaseTrack.fromEnv());
    }

    /** 金丝雀副本不做全服的后台工作：不认领到期账号，也不登记积压与停摆读数。 */
    void start(ReleaseTrack track) {
        if (!executorEnabled || !track.runsGlobalBackgroundWork() || !running.compareAndSet(false, true)) {
            return;
        }
        if (meters != null) {
            registerMeters();
        }
        ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("login-account-deletion").daemon(true).factory());
        scheduler = exec;
        exec.scheduleWithFixedDelay(this::tick, EXECUTOR_INTERVAL.toSeconds(), EXECUTOR_INTERVAL.toSeconds(), TimeUnit.SECONDS);
    }

    /** 只有跑执行器的进程才有这两个读数；各副本数的是同一个库，告警取 max。没数成时停在上次的值，由循环停摆告警（GameLoopStalled）看出来。 */
    private void registerMeters() {
        LoopLivenessMeters.bind(meters, liveness);
        Gauge.builder("game.login.account.deletion.overdue", this, s -> s.backlog.overdueAccounts())
                .description("Accounts whose cooling-off period ended more than 24h ago and that are still not deleted")
                .register(meters);
        Gauge.builder("game.login.account.deletion.oldest.removal.age", this, s -> s.backlog.oldestRemovalAgeMs() / 1000.0)
                .description("Age of the oldest removed role whose data is not purged from every service yet; 0 when there is none")
                .baseUnit("seconds").register(meters);
    }

    /** 一拍：推进一轮，再数一次积压。哪一步失败都不算跑完；异常不往外抛，抛出去定时任务就停了。 */
    void tick() {
        try {
            RoundResult r = runExecutorOnce();
            if (r.claimed() > 0) {
                log.info("[account-deletion] executor round claimed={} finished={} waiting={} failed={}",
                        r.claimed(), r.finished(), r.waiting(), r.failed());
            }
            backlog = store.readDeletionBacklog(OVERDUE_AFTER);
            liveness.markCompleted();
        } catch (Throwable t) {
            log.error("[account-deletion] executor tick failed: {}", t.toString());
        }
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        ScheduledExecutorService exec = scheduler;
        if (exec != null) {
            exec.shutdownNow();
        }
        liveness.close();
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }
}
