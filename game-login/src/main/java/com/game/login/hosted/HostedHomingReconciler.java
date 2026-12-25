package com.game.login.hosted;

import com.game.api.SceneDirectoryService;
import com.game.api.SceneHostedPlacementService;
import com.game.api.proto.AssignSceneRequest;
import com.game.api.proto.AssignSceneResponse;
import com.game.api.proto.HostedPlacementRequest;
import com.game.api.proto.PlayerEnter;
import com.game.api.proto.SceneNodeInfo;
import com.game.api.rpc.NodeRpcClients;
import com.game.common.release.ReleaseTrack;
import com.game.common.zone.MergedZoneResolver;
import com.game.discovery.NodeDirectory;
import com.game.discovery.presence.HostedRoles;
import com.game.discovery.presence.HostedRoles.Homing;
import com.game.login.character.CharacterAppearances;
import com.game.login.metrics.LoginMetrics;
import com.game.login.metrics.LoginMetrics.HostedHoming;
import com.game.player.store.PlayerRow;
import com.game.player.store.PlayerStore;
import com.game.player.store.PlayerStore.ClaimResult;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * 离线托管归位（主仓 {@code docs/design/player-connection-lost-hold.md} §4.5）：开了挂机月卡的角色断线后由 scene 节点托管，
 * 节点崩溃、排空改派没成、落点没建出来都会让他掉出世界。这里按期望状态对账——归位信息还在、却没有节点在续心跳，就替他在所在区要一个落点。
 *
 * <p>与主仓的两处不同，结果一样：
 * <ul>
 *   <li>主仓由会话服务给断线会话续租时顺带对账；Java 不保存断线会话，由每个 login 副本定时取到点的角色，节拍同为一名角色 300 秒一次
 *       （{@link HostedRoles#CHECK_INTERVAL}）；</li>
 *   <li>主仓靠 {@code keep_held} 探测来不打扰仍持有角色的节点；Java 直接夺权，持有者的归属租约还活着就夺不到。</li>
 * </ul>
 *
 * <p>归位信息记着写它时的归属代。库里已经不是这一代，说明玩家之后又登录过（可能已经正常退出），这条作废，不能把他放回去。
 *
 * <p>落点请求没有回音时不释放夺到的归属：目标节点可能已经在用。没用上的话租约 30 秒后到期，下一轮再来。
 */
public final class HostedHomingReconciler implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(HostedHomingReconciler.class);

    /** 单次远程调用与夺权事务各自的上限。 */
    public static final Duration CALL_TIMEOUT = Duration.ofSeconds(3);
    /** 月卡剩下不到这么多就不归位了：scene 会提前结束托管，角色刚落地就要退出（主仓 {@code hostedResumeMinPassRemaining}）。 */
    static final Duration MIN_PASS_REMAINING = Duration.ofSeconds(60);
    static final int BATCH = 512;
    private static final Duration TICK = Duration.ofSeconds(5);

    private final HostedRoles hostedRoles;
    private final PlayerStore store;
    private final SceneDirectoryService scenes;
    private final NodeDirectory<SceneNodeInfo> nodes;
    private final NodeRpcClients<SceneHostedPlacementService> clients;
    private final LoginMetrics metrics;
    private final Supplier<MergedZoneResolver> mergedZones;
    private final LongSupplier clockMs;
    private volatile ScheduledExecutorService scheduler;

    public HostedHomingReconciler(HostedRoles hostedRoles, PlayerStore store, SceneDirectoryService scenes,
                                  NodeDirectory<SceneNodeInfo> nodes,
                                  NodeRpcClients<SceneHostedPlacementService> clients, LoginMetrics metrics,
                                  Supplier<MergedZoneResolver> mergedZones, LongSupplier clockMs) {
        this.hostedRoles = Objects.requireNonNull(hostedRoles, "hostedRoles");
        this.store = Objects.requireNonNull(store, "store");
        this.scenes = Objects.requireNonNull(scenes, "scenes");
        this.nodes = Objects.requireNonNull(nodes, "nodes");
        this.clients = Objects.requireNonNull(clients, "clients");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.mergedZones = Objects.requireNonNull(mergedZones, "mergedZones");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
    }

    /**
     * 取走到点该查的，逐名归位；一批取满就接着取。
     *
     * <p>shortcut: 每个副本一条线程逐名处理，一名约几十毫秒，一个周期几千名；一个节点托管的人数到了这个量级再改成并行。
     */
    void runOnce() {
        HostedRoles.Batch batch;
        do {
            batch = hostedRoles.takeLost(clockMs.getAsLong(), BATCH);
            for (HostedRoles.Lost lost : batch.lost()) {
                if (Thread.currentThread().isInterrupted()) {
                    return;
                }
                metrics.hostedHoming(bringBack(lost.playerId(), lost.homing()));
            }
        } while (batch.checked() == BATCH);
        clients.evictIdle(NodeRpcClients.DEFAULT_IDLE_TIMEOUT);
    }

    private HostedHoming bringBack(long playerId, Homing homing) {
        try {
            HostedHoming result = tryBringBack(playerId, homing);
            log.info("hosted homing player_id={} zone={} owner_epoch={} result={}", Long.toUnsignedString(playerId),
                    Integer.toUnsignedString(homing.zoneId()), homing.ownerEpoch(), result);
            return result;
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("hosted homing failed, will retry next round player_id={} zone={}", Long.toUnsignedString(playerId),
                    Integer.toUnsignedString(homing.zoneId()), e);
            return HostedHoming.ERROR;
        }
    }

    private HostedHoming tryBringBack(long playerId, Homing homing) throws Exception {
        Optional<PlayerRow> found = store.findPlayer(playerId);
        if (found.isEmpty() || !stillWanted(found.get(), homing)) {
            return outdated(playerId);
        }
        PlayerRow row = found.get();
        // 他所在的区可能已经并进别的区、场景节点都撤了
        int zoneId = mergedZones.get().resolveFinalZone(homing.zoneId());
        // 存档里的坐标属于存档里的地图，所以要这张图；它没有公开频道（副本）时由 scene-manager 回落默认主世界
        AssignSceneResponse target = await(scenes.assign(AssignSceneRequest.newBuilder().setZoneId(zoneId)
                .setPlayerId(playerId).setPreferredSceneConfigId(row.getSceneConfigId()).build()));
        if (target.getTipId() != 0) {
            return HostedHoming.NO_SCENE;
        }
        Optional<SceneNodeInfo> node = await(nodes.findAsync(zoneId, target.getSceneNodeId()));
        if (node.isEmpty() || node.get().getRpcPort() == 0) {
            return HostedHoming.NO_SCENE;
        }
        return switch (store.claimOwnership(playerId, row.getAccount(), homing.ownerRevision(), CALL_TIMEOUT)) {
            case ClaimResult.Claimed(long epoch) ->
                    placeClaimed(node.get(), playerId, row.getAccount(), homing, target.getSceneId(), epoch);
            case ClaimResult.Held held -> HostedHoming.HELD;
            case ClaimResult.NotFound gone -> outdated(playerId);
            case ClaimResult.TimedOut late -> HostedHoming.ERROR;
        };
    }

    private HostedHoming placeClaimed(SceneNodeInfo node, long playerId, String account, Homing homing, long sceneId, long epoch)
            throws Exception {
        if (epoch != homing.ownerEpoch() + 1) {
            // 读角色与夺权之间他登录过又退出了
            store.releaseOwnership(playerId, epoch);
            return outdated(playerId);
        }
        // 归位信息跟着推到新的一代：目标节点接手之后、写出自己的那份之前就没了的话，下一轮还认得他
        hostedRoles.writeHomingAsync(playerId, homing.withOwnerEpoch(epoch), clockMs.getAsLong()).whenComplete((done, e) -> {
            if (e != null) {
                log.warn("hosted homing record not advanced player_id={} owner_epoch={}: {}",
                        Long.toUnsignedString(playerId), epoch, e.toString());
            }
        });
        HostedPlacementRequest request = HostedPlacementRequest.newBuilder()
                .setTargetInstanceId(node.getInstanceId())
                .setEnter(PlayerEnter.newBuilder()
                        .setSessionId(homing.sessionId())
                        .setPlayerId(playerId)
                        .setSceneId(sceneId)
                        .setOwnerEpoch(epoch)
                        .setAccount(account)
                        .setOwnerRevision(homing.ownerRevision())
                        .setLoginGeneration(homing.loginGeneration())
                        .setMinorPlayDeadlineMs(homing.minorPlayDeadlineMs())
                        .setHostedPlacement(true))
                .build();
        boolean accepted = await(clients.call(
                new NodeRpcClients.Target(node.getRpcHost(), node.getRpcPort(), node.getInstanceId()), CALL_TIMEOUT,
                service -> service.place(request))).getAccepted();
        if (!accepted) {
            store.releaseOwnership(playerId, epoch);
            return HostedHoming.NO_SCENE;
        }
        return HostedHoming.PLACED;
    }

    private boolean stillWanted(PlayerRow row, Homing homing) {
        long now = clockMs.getAsLong();
        return row.getOwnerEpoch() == homing.ownerEpoch()
                && row.getOwnerRevision() == homing.ownerRevision()
                && row.getTradeListingId() == 0
                && !CharacterAppearances.isRemoved(row.getAppearanceId())
                && homing.passExpiresAtSec() * 1000 - now >= MIN_PASS_REMAINING.toMillis()
                && (homing.minorPlayDeadlineMs() == 0 || now < homing.minorPlayDeadlineMs())
                && store.readAccountLifecycle(row.getAccount(), false).filter(a -> a.deletingOrPending()).isEmpty();
    }

    private HostedHoming outdated(long playerId) {
        hostedRoles.forget(playerId);
        return HostedHoming.OUTDATED;
    }

    private static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(CALL_TIMEOUT.toMillis() + 500, TimeUnit.MILLISECONDS);
    }

    @Override
    public void start() {
        start(ReleaseTrack.fromEnv());
    }

    /** 归位对账是全服的后台工作，金丝雀副本不做。 */
    synchronized void start(ReleaseTrack track) {
        if (scheduler != null || !track.runsGlobalBackgroundWork()) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("login-hosted-homing").daemon(true).factory());
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                runOnce();
            } catch (Throwable t) {
                // 抛出去会让定时任务不再执行
                log.error("hosted homing round failed", t);
            }
        }, TICK.toMillis(), TICK.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** 停在半路也不要紧：夺到没用上的归属 30 秒后到期，下一轮由别的副本再来。 */
    @Override
    public synchronized void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }

    @Override
    public boolean isRunning() {
        return scheduler != null;
    }
}
