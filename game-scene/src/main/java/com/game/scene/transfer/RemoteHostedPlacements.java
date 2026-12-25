package com.game.scene.transfer;

import com.game.api.SceneHostedPlacementService;
import com.game.api.proto.HostedPlacementRequest;
import com.game.api.proto.PlayerEnter;
import com.game.api.proto.SceneNodeInfo;
import com.game.api.rpc.NodeRpcClients;
import com.game.discovery.presence.HostedRoles;
import com.game.scene.world.HostedPlacements;
import com.game.scene.world.SceneClock;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 离线托管角色的在场心跳与归位信息写 Redis（{@link HostedRoles}），搬去别的节点走目标 scene 的 Dubbo 入口
 * （{@link SceneHostedPlacementProvider}），地址来自节点目录，不重试：没成的由 login 的归位对账接着管。
 */
public final class RemoteHostedPlacements implements HostedPlacements, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(RemoteHostedPlacements.class);

    public static final Duration CALL_TIMEOUT = Duration.ofSeconds(3);

    private final HostedRoles roles;
    private final String instanceId;
    private final IntFunction<CompletableFuture<Optional<SceneNodeInfo>>> nodes;
    private final NodeRpcClients<SceneHostedPlacementService> clients;
    private final Executor logic;
    private final SceneClock clock;

    /**
     * @param instanceId 本进程的实例 id，写进在场心跳供排障
     * @param nodes      节点号 → 本 zone 节点目录里的条目；读失败时异常完成
     * @param clients    本对象负责关闭
     * @param logic      场景逻辑线程的执行器
     */
    public RemoteHostedPlacements(HostedRoles roles, String instanceId,
                                  IntFunction<CompletableFuture<Optional<SceneNodeInfo>>> nodes,
                                  NodeRpcClients<SceneHostedPlacementService> clients, Executor logic, SceneClock clock) {
        this.roles = Objects.requireNonNull(roles, "roles");
        this.instanceId = Objects.requireNonNull(instanceId, "instanceId");
        this.nodes = Objects.requireNonNull(nodes, "nodes");
        this.clients = Objects.requireNonNull(clients, "clients");
        this.logic = Objects.requireNonNull(logic, "logic");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public void renewPresence(long playerId) {
        watch(roles.renewPresenceAsync(playerId, instanceId), "presence", playerId);
    }

    @Override
    public void writeHoming(long playerId, HostedRoles.Homing homing) {
        watch(roles.writeHomingAsync(playerId, homing, clock.epochMillis()), "homing", playerId);
    }

    @Override
    public void end(long playerId) {
        watch(roles.endAsync(playerId), "end", playerId);
    }

    @Override
    public void recheckSoon(long playerId) {
        watch(roles.recheckSoonAsync(playerId, clock.epochMillis()), "recheck", playerId);
    }

    @Override
    public void place(int targetNodeId, PlayerEnter enter, Consumer<PlaceResult> onResult) {
        nodes.apply(targetNodeId).whenComplete((found, readFailure) -> {
            SceneNodeInfo node = found == null ? null : found.orElse(null);
            if (node == null || node.getRpcPort() == 0) {
                log.warn("Hosted placement not sent, target node has no usable directory entry player_id={} node={}: {}",
                        Long.toUnsignedString(enter.getPlayerId()), targetNodeId,
                        readFailure == null ? "absent" : readFailure.toString());
                answer(onResult, PlaceResult.NOT_TAKEN);
                return;
            }
            HostedPlacementRequest request = HostedPlacementRequest.newBuilder()
                    .setTargetInstanceId(node.getInstanceId()).setEnter(enter).build();
            clients.call(new NodeRpcClients.Target(node.getRpcHost(), node.getRpcPort(), node.getInstanceId()), CALL_TIMEOUT,
                    service -> service.place(request)).whenComplete((reply, failure) -> {
                        if (failure != null) {
                            log.warn("Hosted placement got no reply player_id={} node={}: {}",
                                    Long.toUnsignedString(enter.getPlayerId()), targetNodeId, failure.toString());
                        }
                        answer(onResult, failure != null ? PlaceResult.UNKNOWN
                                : reply.getAccepted() ? PlaceResult.ACCEPTED : PlaceResult.NOT_TAKEN);
                    });
        });
    }

    private void answer(Consumer<PlaceResult> onResult, PlaceResult result) {
        try {
            logic.execute(() -> onResult.accept(result));
        } catch (RejectedExecutionException stopped) {
            log.debug("Logic thread stopped, hosted placement result dropped: {}", result);
        }
    }

    /** 回收久不用的直连引用。会销毁引用，不在逻辑线程上调。 */
    public void evictIdleClients() {
        clients.evictIdle(NodeRpcClients.DEFAULT_IDLE_TIMEOUT);
    }

    @Override
    public void close() {
        clients.close();
    }

    private static void watch(CompletionStage<?> write, String what, long playerId) {
        write.whenComplete((done, failure) -> {
            if (failure != null) {
                log.warn("Hosted role record not written what={} player_id={}: {}", what, Long.toUnsignedString(playerId),
                        failure.toString());
            }
        });
    }
}
