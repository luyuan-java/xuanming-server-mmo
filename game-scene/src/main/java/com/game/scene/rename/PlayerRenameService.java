package com.game.scene.rename;

import static com.game.scene.world.SceneMessageIds.tip;

import com.game.contract.MessageIdRegistry;
import com.game.player.store.PlayerStore;
import com.game.player.store.PlayerStore.RenameOutcome;
import com.game.player.store.state.PlayerRenameOpState;
import com.game.player.store.state.PlayerRenameState;
import com.game.player.store.state.PlayerState;
import com.game.proto.PlayerRenamedNotify;
import com.game.proto.RenamePlayerRequest;
import com.game.proto.RenamePlayerResponse;
import com.game.proto.content_guard.CheckTextResponse;
import com.game.proto.content_guard.TextScene;
import com.game.proto.content_guard.TextVerdict;
import com.game.scene.audit.AssetAudit;
import com.game.scene.bag.BagService;
import com.game.scene.player.BagType;
import com.game.scene.player.SceneTextGuard;
import com.game.scene.world.SceneClock;
import com.game.scene.world.SceneMessageIds;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.SceneWorld;
import com.game.scene.world.SwitchPhase;
import com.game.table.CommonErrorTip;
import com.game.table.LoginErrorTip;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 角色改名服务（{@code SceneClientPlayerCommon.RenamePlayer} 428 / {@code NotifyPlayerRenamed} 429），流程同权威仓 {@code player_rename.cpp}：
 * <ol>
 *   <li>逻辑线程预检，通过就回「已受理」，名字送内容安全。这一段什么都没占，人走了就当没提过；</li>
 *   <li>过审后整套复核，占住改名卡、把这次改名记进存档（{@code PlayerState.rename}），立即存盘；</li>
 *   <li>{@link #tick} 看到这条记录已经落库，才发带 {@code owner_epoch} 围栏的原子改名；</li>
 *   <li>成功：扣卡、改内存里的名字、清记录。明确失败：放开占用、清记录。没有结局：记录留着，退避后用同一条重发。</li>
 * </ol>
 * 从第 2 步起，下线、换节点、进程没了都由下一次进场从存档里接着做，卡不会丢，也不会名字改了卡没扣。
 * 除送检外全部在场景逻辑线程上。
 */
public final class PlayerRenameService {

    private static final Logger log = LoggerFactory.getLogger(PlayerRenameService.class);

    static final int OK = 0;
    static final int SERVICE_UNAVAILABLE = CommonErrorTip.common_error.kServiceUnavailable_VALUE;
    static final int ROLE_NAME_INVALID = LoginErrorTip.login_error.kRoleNameInvalid_VALUE;
    static final int ROLE_NAME_TAKEN = LoginErrorTip.login_error.kRoleNameTaken_VALUE;
    static final int ROLE_NAME_SENSITIVE = LoginErrorTip.login_error.kRoleNameSensitive_VALUE;
    static final int ROLE_NAME_CHECK_UNAVAILABLE = LoginErrorTip.login_error.kRoleNameCheckUnavailable_VALUE;
    static final int ROLE_RENAME_COOLDOWN = LoginErrorTip.login_error.kRoleRenameCooldown_VALUE;
    static final int ROLE_RENAME_NO_CARD = LoginErrorTip.login_error.kRoleRenameNoCard_VALUE;
    static final int ROLE_RENAME_IN_PROGRESS = LoginErrorTip.login_error.kRoleRenameInProgress_VALUE;
    static final int ROLE_RENAME_FROZEN = LoginErrorTip.login_error.kRoleRenameFrozen_VALUE;
    static final int ROLE_RENAME_SAME_NAME = LoginErrorTip.login_error.kRoleRenameSameName_VALUE;

    /** 没有结局时的重发间隔：1、2、4、8、16 秒，之后每 30 秒一次（C++ {@code RetryDelayMs}）。 */
    private static final long RETRY_BASE_MS = 1_000L;
    private static final long RETRY_CAP_MS = 30_000L;

    /** 一名玩家在本节点上的运行态；不落盘，人走了就清。 */
    private static final class Progress {
        boolean checkingContent;
        boolean storeInFlight;
        int retryAttempts;
        long nextRetryAtMs;
    }

    private final PlayerRenameTables tables;
    private final BagService bags;
    private final SceneClock clock;
    private final int notifyPlayerRenamedId;
    private final SceneTextGuard textGuard;
    private final Executor ioExecutor;
    private final Executor logicExecutor;
    private final Map<Long, Progress> progressByPlayer = new HashMap<>();

    public PlayerRenameService(PlayerRenameTables tables, BagService bags, SceneClock clock,
                               MessageIdRegistry registry) {
        this(tables, bags, clock, registry, null, null, null);
    }

    public PlayerRenameService(PlayerRenameTables tables, BagService bags, SceneClock clock,
                               MessageIdRegistry registry, SceneTextGuard textGuard,
                               Executor ioExecutor, Executor logicExecutor) {
        this.tables = Objects.requireNonNull(tables, "tables");
        this.bags = Objects.requireNonNull(bags, "bags");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.notifyPlayerRenamedId = registry.requireId(PlayerRenameFeature.SERVICE, "NotifyPlayerRenamed");
        this.textGuard = textGuard;
        this.ioExecutor = ioExecutor;
        this.logicExecutor = logicExecutor;
    }

    /** 入口：应答只表示「已受理」或「当场拒绝」，结局走 429。 */
    public RenamePlayerResponse requestRename(SceneWorld world, ScenePlayer player, RenamePlayerRequest request) {
        String name = tables.normalizeAndValidate(request.getName());
        int err = precheck(player, name);
        if (err != OK) {
            return reply(err);
        }
        if (textGuard == null || ioExecutor == null || logicExecutor == null) {
            stage(world, player, name);
            return reply(OK);
        }
        long playerId = player.playerId();
        Progress progress = progressByPlayer.computeIfAbsent(playerId, id -> new Progress());
        if (progress.checkingContent) {
            return reply(ROLE_RENAME_IN_PROGRESS);
        }
        progress.checkingContent = true;
        long ownerEpoch = player.ownerEpoch();
        try {
            ioExecutor.execute(() -> {
                TextVerdict verdict = checkContent(playerId, name);
                try {
                    logicExecutor.execute(() -> onContentChecked(world, playerId, ownerEpoch, name, verdict));
                } catch (RejectedExecutionException stopped) {
                    log.debug("Role rename callback dropped because scene logic loop stopped player={}",
                            Long.toUnsignedString(playerId));
                }
            });
        } catch (RejectedExecutionException full) {
            progress.checkingContent = false;
            log.warn("Role rename content guard executor full player={}", Long.toUnsignedString(playerId));
            return reply(ROLE_NAME_CHECK_UNAVAILABLE);
        }
        return reply(OK);
    }

    /**
     * 每秒驱动：把已落库的在途改名发出去，没有结局的到点重发；进场带来的在途改名也从这里接着做。
     * 记录还没落库就先催存盘——先改名后落库的话，中间崩一次就是名字改了、卡没扣。
     */
    public void tick(SceneWorld world) {
        progressByPlayer.keySet().removeIf(id -> world.playerById(id) == null);
        long nowMs = clock.epochMillis();
        for (ScenePlayer player : world.playersSnapshot()) {
            if (!player.rename().hasOp() || !mutable(player)) {
                continue;
            }
            if (ownerChanged(player)) {
                // 角色带着在途改名过了户。冻结期间改名一律被库里的交易锁拒掉，所以它没有生效过（或早已生效、只差扣卡），作废即可
                log.info("Role rename dropped after ownership change player={} seq={}",
                        Long.toUnsignedString(player.playerId()), player.rename().getSeq());
                clearOp(world, player);
                continue;
            }
            if (!opPersisted(player)) {
                world.requestKeyProgressSave(player);
                continue;
            }
            Progress progress = progressByPlayer.computeIfAbsent(player.playerId(), id -> new Progress());
            if (progress.storeInFlight || nowMs < progress.nextRetryAtMs) {
                continue;
            }
            progress.storeInFlight = true;
            long playerId = player.playerId();
            long seq = player.rename().getSeq();
            PlayerRenameTables.Rule rule = tables.rule();
            world.repository().renamePlayer(playerId, player.ownerEpoch(), player.rename().getOp().getName(),
                    rule.cooldownMs(), rule.oldNameHoldMs(), outcome -> onStoreDone(world, playerId, seq, outcome));
        }
    }

    /** 送检线程上调用。抛异常、没应答、没给结论都算「没有结论」，不放行。 */
    private TextVerdict checkContent(long playerId, String name) {
        try {
            CheckTextResponse response = textGuard.check(TextScene.TEXT_SCENE_ROLE_NAME, playerId, name);
            return response == null ? TextVerdict.TEXT_VERDICT_UNSPECIFIED : response.getVerdict();
        } catch (RuntimeException e) {
            log.warn("Role rename content guard failed player={}: {}", Long.toUnsignedString(playerId), e.getMessage());
            return TextVerdict.TEXT_VERDICT_UNSPECIFIED;
        }
    }

    private void onContentChecked(SceneWorld world, long playerId, long ownerEpoch, String name, TextVerdict verdict) {
        Progress progress = progressByPlayer.get(playerId);
        if (progress != null) {
            progress.checkingContent = false;
        }
        ScenePlayer player = world.playerById(playerId);
        if (player == null || player.ownerEpoch() != ownerEpoch) {
            return;
        }
        if (verdict != TextVerdict.TEXT_VERDICT_PASS) {
            pushFailure(world, player, verdict == TextVerdict.TEXT_VERDICT_UNSPECIFIED
                    ? ROLE_NAME_CHECK_UNAVAILABLE : ROLE_NAME_SENSITIVE, 0L);
            return;
        }
        // 送检期间状态可能变了（交出冻结、卡被用掉、已经改过名），整套重核
        int err = precheck(player, name);
        if (err != OK) {
            pushFailure(world, player, err, 0L);
            return;
        }
        stage(world, player, name);
    }

    /** 占住改名卡、把这次改名记进存档，两者同一次存盘；改名等它落库之后由 {@link #tick} 发出。 */
    private void stage(SceneWorld world, ScenePlayer player, String name) {
        PlayerRenameTables.Rule rule = tables.rule();
        PlayerRenameState staged = player.rename().toBuilder()
                .setSeq(player.rename().getSeq() + 1)
                .setOp(PlayerRenameOpState.newBuilder()
                        .setName(name)
                        .setCardItemId(rule.renameItemId())
                        .setCardCount(rule.renameItemCount())
                        .setOwnerRevision(ownerRevision(player)))
                .build();
        player.setRename(staged);
        world.requestKeyProgressSave(player);
        log.info("Role rename staged player={} seq={}", Long.toUnsignedString(player.playerId()), staged.getSeq());
    }

    private void onStoreDone(SceneWorld world, long playerId, long seq, RenameOutcome outcome) {
        Progress progress = progressByPlayer.get(playerId);
        if (progress != null) {
            progress.storeInFlight = false;
        }
        ScenePlayer player = world.playerById(playerId);
        if (player == null || !player.rename().hasOp() || player.rename().getSeq() != seq) {
            return;
        }
        // 落结局要改存档；此刻正在交出就一个字都不动，记录和占用留给稍后或下一任持有者
        if (!mutable(player)) {
            retryLater(player, outcome);
            return;
        }
        switch (outcome.status()) {
            // 受理时已比过不同名，库里却已经是这个名字：上一次其实提交了，只是没收到结局
            case OK, SAME_NAME -> complete(world, player, outcome);
            case NAME_TAKEN -> reject(world, player, ROLE_NAME_TAKEN, 0L);
            case COOLDOWN -> reject(world, player, ROLE_RENAME_COOLDOWN, outcome.nextAllowedMs());
            case FROZEN -> reject(world, player, ROLE_RENAME_FROZEN, 0L);
            case NOT_FOUND -> reject(world, player, SERVICE_UNAVAILABLE, 0L);
            // 归属已换（FENCED）的由新持有者进场后接着做，这里只是别每秒都去问
            case TIMED_OUT, FENCED -> retryLater(player, outcome);
        }
    }

    private void complete(SceneWorld world, ScenePlayer player, RenameOutcome outcome) {
        PlayerRenameState staged = player.rename();
        PlayerRenameOpState op = staged.getOp();
        player.setRename(staged.toBuilder().clearOp().build());
        BagService.PreparedTransfer debit = bags.prepareSelfConsume(player, Map.of(op.getCardItemId(), op.getCardCount()));
        if (debit.tip() != 0) {
            // 库里已经改了名、卡却没扣成：不能就这样了结（等于白改一次）。占用挡着别的入口，正常走不到这里；走到了就留着重试，要人看
            player.setRename(staged);
            log.error("metric=player_rename_card_not_consumed player={} seq={} item={} tip={}, the role is already renamed;"
                            + " the rename stays pending and is retried", Long.toUnsignedString(player.playerId()), staged.getSeq(),
                    op.getCardItemId(), debit.tip());
            retryLater(player, outcome);
            return;
        }
        debit.commit(AssetAudit.Reason.ROLE_RENAME, staged.getSeq());
        player.applyRename(outcome.name(), outcome.renamedMs());
        progressByPlayer.remove(player.playerId());
        world.requestKeyProgressSave(player);
        log.info("Role rename completed player={} seq={}", Long.toUnsignedString(player.playerId()), staged.getSeq());
        push(world, player, PlayerRenamedNotify.newBuilder()
                .setErrorMessage(tip(OK))
                .setName(outcome.name())
                .setNextRenameTime(outcome.nextAllowedMs() / 1_000L));
    }

    private void reject(SceneWorld world, ScenePlayer player, int tipId, long nextAllowedMs) {
        log.info("Role rename rejected player={} seq={} tip={}", Long.toUnsignedString(player.playerId()),
                player.rename().getSeq(), tipId);
        clearOp(world, player);
        pushFailure(world, player, tipId, nextAllowedMs);
    }

    /** 这次改名不再做：放开改名卡、清掉记录（流水号留着）。 */
    private void clearOp(SceneWorld world, ScenePlayer player) {
        player.setRename(player.rename().toBuilder().clearOp().build());
        progressByPlayer.remove(player.playerId());
        world.requestKeyProgressSave(player);
    }

    private void retryLater(ScenePlayer player, RenameOutcome outcome) {
        Progress progress = progressByPlayer.computeIfAbsent(player.playerId(), id -> new Progress());
        progress.retryAttempts++;
        progress.nextRetryAtMs = clock.epochMillis()
                + Math.min(RETRY_CAP_MS, RETRY_BASE_MS << Math.min(5, progress.retryAttempts - 1));
        log.warn("Role rename not settled, will retry player={} seq={} status={} attempts={}",
                Long.toUnsignedString(player.playerId()), player.rename().getSeq(), outcome.status(), progress.retryAttempts);
    }

    /** 预检与过审后的复核用同一套，次序同 C++ {@code PrecheckRename}。{@code name} 为 null = 名字不合规。 */
    private int precheck(ScenePlayer player, String name) {
        if (player.frozen()) {
            return ROLE_RENAME_FROZEN;
        }
        if (player.rename().hasOp()) {
            return ROLE_RENAME_IN_PROGRESS;
        }
        if (name == null) {
            return ROLE_NAME_INVALID;
        }
        if (!player.name().isEmpty() && PlayerStore.nameKey(name).equals(PlayerStore.nameKey(player.name()))) {
            return ROLE_RENAME_SAME_NAME;
        }
        PlayerRenameTables.Rule rule = tables.rule();
        if (rule.cooldownMs() > 0 && player.renamedMs() > 0 && clock.epochMillis() < player.renamedMs() + rule.cooldownMs()) {
            return ROLE_RENAME_COOLDOWN;
        }
        long available = player.bags().bag(BagType.INVENTORY).plainQuantity(rule.renameItemId())
                - player.battleReservations().totalReserved(rule.renameItemId());
        return available < rule.renameItemCount() ? ROLE_RENAME_NO_CARD : OK;
    }

    private static boolean mutable(ScenePlayer player) {
        return !player.frozen() && player.switchPhase() == SwitchPhase.NONE;
    }

    /** 角色归属修订号（官方过户才变）；没有准入凭证时为 0 = 不知道，不做归属判断。 */
    private static long ownerRevision(ScenePlayer player) {
        return player.admission() == null ? 0L : player.admission().getOwnerRevision();
    }

    private static boolean ownerChanged(ScenePlayer player) {
        long current = ownerRevision(player);
        long recorded = player.rename().getOp().getOwnerRevision();
        return current != 0L && recorded != 0L && recorded != current;
    }

    private static boolean opPersisted(ScenePlayer player) {
        PlayerState persisted = player.persistedState();
        return persisted != null && persisted.getRename().hasOp()
                && persisted.getRename().getSeq() == player.rename().getSeq();
    }

    private static RenamePlayerResponse reply(int tipId) {
        return RenamePlayerResponse.newBuilder().setErrorMessage(tip(tipId)).build();
    }

    private void pushFailure(SceneWorld world, ScenePlayer player, int tipId, long nextAllowedMs) {
        push(world, player, PlayerRenamedNotify.newBuilder()
                .setErrorMessage(tip(tipId))
                .setNextRenameTime(nextAllowedMs / 1_000L));
    }

    private void push(SceneWorld world, ScenePlayer player, PlayerRenamedNotify.Builder notify) {
        world.sendTo(player, SceneMessageIds.push(notifyPlayerRenamedId, notify.build()));
    }
}
