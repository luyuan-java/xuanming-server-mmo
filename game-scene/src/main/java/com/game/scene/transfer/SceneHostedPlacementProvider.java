package com.game.scene.transfer;

import com.game.api.SceneHostedPlacementService;
import com.game.api.proto.HostedPlacementReply;
import com.game.api.proto.HostedPlacementRequest;
import com.game.scene.world.SceneWorld;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

/**
 * 离线托管角色的落点入口：实例围栏、有界排队，进逻辑线程后按没有会话的进场处理。
 * {@code accepted = true} 只说明进了逻辑线程；加载不成由 {@link SceneWorld} 释放这一代归属。
 */
public final class SceneHostedPlacementProvider implements SceneHostedPlacementService {

    static final int MAX_QUEUED = 1024;

    private final Supplier<SceneWorld> world;
    private final String instanceId;
    private final Executor logic;
    private final Semaphore queued = new Semaphore(MAX_QUEUED);

    public SceneHostedPlacementProvider(Supplier<SceneWorld> world, String instanceId, Executor logic) {
        this.world = Objects.requireNonNull(world, "world");
        this.instanceId = Objects.requireNonNull(instanceId, "instanceId");
        this.logic = Objects.requireNonNull(logic, "logic");
    }

    @Override
    public CompletableFuture<HostedPlacementReply> place(HostedPlacementRequest request) {
        if (request == null || !instanceId.equals(request.getTargetInstanceId()) || !request.getEnter().getHostedPlacement()
                || !queued.tryAcquire()) {
            return CompletableFuture.completedFuture(reply(false));
        }
        CompletableFuture<HostedPlacementReply> result = new CompletableFuture<>();
        try {
            logic.execute(() -> {
                queued.release();
                SceneWorld current = world.get();
                if (current == null) {
                    result.complete(reply(false));
                    return;
                }
                try {
                    current.onPlayerEnter(0L, request.getEnter());
                    result.complete(reply(true));
                } catch (RuntimeException failure) {
                    // 走到哪一步不清楚：让调用方按结局不明处理，不去释放归属
                    result.completeExceptionally(failure);
                    throw failure;
                }
            });
        } catch (RejectedExecutionException stopped) {
            queued.release();
            result.complete(reply(false));
        }
        return result;
    }

    private static HostedPlacementReply reply(boolean accepted) {
        return HostedPlacementReply.newBuilder().setAccepted(accepted).build();
    }
}
