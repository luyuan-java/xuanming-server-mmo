package com.game.team.push;

import com.game.api.proto.SceneTeamRefresh;
import com.game.common.deadline.Deadline;
import com.game.discovery.location.SceneAssetLocator;
import java.time.Duration;

/** 重用 scene 持有者定位，直连同实例 RPC；提醒至多一次，重进场/显式归队会重新强读。 */
public final class DubboSceneTeamSignals implements SceneTeamSignals {
    private final SceneAssetLocator locator;
    private final SceneTeamEndpointSweeper clients;

    public DubboSceneTeamSignals(SceneAssetLocator locator, SceneTeamEndpointSweeper clients) {
        this.locator = locator;
        this.clients = clients;
    }

    @Override
    public boolean refresh(long playerId, boolean follow, Deadline deadline) {
        var resolved = deadline.await(locator.resolveAsync(playerId), "scene lookup for team refresh");
        if (resolved instanceof SceneAssetLocator.NoHolder) return false;
        if (resolved instanceof SceneAssetLocator.Failure failure) {
            throw new Deadline.DependencyException(failure.reason());
        }
        var endpoint = ((SceneAssetLocator.Found) resolved).endpoint();
        long remainingMillis = deadline.remainingMillis();
        if (remainingMillis == 0) throw new Deadline.DependencyException("no budget left for the scene team refresh");
        var request = SceneTeamRefresh.newBuilder().setPlayerId(playerId)
                .setTargetInstanceId(endpoint.instanceId()).setFollow(follow).build();
        var reply = deadline.await(clients.call(endpoint,
                Duration.ofMillis(remainingMillis), service -> service.refresh(request)), "scene team refresh");
        if (!reply.getAccepted()) throw new Deadline.DependencyException("the scene instance refused the team refresh");
        return true;
    }
}
