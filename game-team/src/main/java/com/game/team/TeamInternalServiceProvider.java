package com.game.team;

import com.game.api.DubboGroups;
import com.game.api.TeamInternalService;
import com.game.api.proto.ReadPlayerTeamsRequest;
import com.game.api.proto.ReadPlayerTeamsResponse;
import com.game.common.deadline.Deadline;
import com.game.team.dispatch.TeamWorkerPool;
import com.game.team.store.PlayerTeamsReader;
import com.game.team.store.TeamRolePurge;
import java.sql.SQLException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import javax.sql.DataSource;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.beans.factory.annotation.Qualifier;

/** {@link TeamInternalService} 的 Dubbo 提供方：账号注销删角后的组队收尾清理，与给帮战查队伍。 */
@DubboService(group = DubboGroups.TEAM)
public class TeamInternalServiceProvider implements TeamInternalService {

    /** 一批的期限，短于调用方 3 s 的超时。 */
    private static final long BATCH_BUDGET_MS = 2_500;
    /** 查队伍的期限，短于调用方 1.5 s 的超时。 */
    private static final long READ_BUDGET_MS = 1_200;

    private final TeamRolePurge rolePurge;
    private final PlayerTeamsReader playerTeams;
    private final TeamWorkerPool workers;

    public TeamInternalServiceProvider(DataSource source, @Qualifier("teamWorkerPool") TeamWorkerPool workers) {
        this.rolePurge = new TeamRolePurge(source);
        this.playerTeams = new PlayerTeamsReader(source);
        this.workers = workers;
    }

    @Override
    public CompletableFuture<Boolean> purgeRemovedRole(long playerId) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return rolePurge.purge(playerId, Deadline.after(BATCH_BUDGET_MS));
            } catch (SQLException e) {
                throw new CompletionException(e);
            }
        }, workers);
    }

    @Override
    public CompletableFuture<ReadPlayerTeamsResponse> readPlayerTeams(ReadPlayerTeamsRequest request) {
        Deadline budget = Deadline.after(READ_BUDGET_MS);
        return CompletableFuture.supplyAsync(() -> {
            try {
                return ReadPlayerTeamsResponse.newBuilder().putAllTeams(playerTeams.read(request.getPlayerIdsList(), budget)).build();
            } catch (SQLException e) {
                throw new CompletionException(e);
            }
        }, workers);
    }
}
