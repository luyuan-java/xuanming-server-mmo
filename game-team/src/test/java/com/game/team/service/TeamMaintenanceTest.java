package com.game.team.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.game.common.deadline.Deadline.DependencyException;
import com.game.common.workshard.LoopLiveness;
import com.game.common.workshard.WorkShard;
import com.game.team.metrics.TeamMetrics;
import com.game.team.store.TeamReceiptPurge;
import com.game.team.store.TeamStore;
import com.game.team.store.TeamStore.IdleTeam;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 组队后台清扫的轮次：翻页、失败不挡后面的、按片分工。 */
class TeamMaintenanceTest {

    private final TeamStore store = mock(TeamStore.class);
    private final TeamService service = mock(TeamService.class);
    private final TeamReceiptPurge receipts = mock(TeamReceiptPurge.class);
    private final WorkShard.Membership shards = new WorkShard.Membership();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final TeamMaintenance maintenance = new TeamMaintenance(store, service, receipts, shards, new TeamMetrics(registry, false),
            new LoopLiveness("team", "idle_disband"), new LoopLiveness("team", "receipt_purge"));

    @AfterEach
    void 关闭() {
        maintenance.close();
    }

    @Test
    void 一支解散失败不挡后面的_下一轮从这一页之后接着扫_扫到末尾再从头来() {
        IdleTeam stuck = new IdleTeam(10, 1);
        IdleTeam next = new IdleTeam(20, 2);
        when(store.idleTeams(eq(IdleTeam.START), any(), anyInt(), any())).thenReturn(List.of(stuck, next));
        when(store.idleTeams(eq(next), any(), anyInt(), any())).thenReturn(List.of());
        when(service.disbandIdleTeam(eq(stuck), any())).thenThrow(new DependencyException("lock wait timeout"));

        maintenance.disbandIdleTeams();
        maintenance.disbandIdleTeams();
        maintenance.disbandIdleTeams();

        verify(service, times(2)).disbandIdleTeam(eq(next), any());
        var scans = inOrder(store);
        scans.verify(store).idleTeams(eq(IdleTeam.START), any(), anyInt(), any());
        scans.verify(store).idleTeams(eq(next), any(), anyInt(), any());
        scans.verify(store).idleTeams(eq(IdleTeam.START), any(), anyInt(), any());
        assertThat(failures("idle_disband")).isEqualTo(2);
    }

    @Test
    void 回执一直删到删不满一批_这一类失败不挡下一类() throws SQLException {
        when(receipts.purgeActions(any(), any())).thenReturn(true, true, false);
        when(receipts.purgeLaunches(any(), any())).thenThrow(new SQLException("deadlock"));

        maintenance.purgeReceipts();
        verify(receipts, times(3)).purgeActions(any(), any());
        assertThat(failures("launch_purge")).isEqualTo(1);

        when(receipts.purgeActions(any(), any())).thenThrow(new SQLException("deadlock"));
        maintenance.purgeReceipts();
        verify(receipts, times(2)).purgeLaunches(any(), any());
        assertThat(failures("action_purge")).isEqualTo(1);
    }

    @Test
    void 不在成员表里的副本什么都不做() {
        shards.setSelf("team-canary");
        shards.updateMembers(List.of("team-a"));

        maintenance.disbandIdleTeams();
        maintenance.purgeReceipts();

        verifyNoInteractions(store, service, receipts);
    }

    private double failures(String task) {
        return registry.get("game.team.maintenance.failures").tag("task", task).counter().count();
    }
}
