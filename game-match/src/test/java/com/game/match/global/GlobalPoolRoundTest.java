package com.game.match.global;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.game.api.proto.BattleNodeInfo;
import com.game.common.player.TeamQueueAuthority;
import com.game.discovery.NodeDirectory;
import com.game.match.MatchProperties;
import com.game.match.global.pb.GlobalFormationRow;
import com.game.match.global.pb.GlobalMember;
import com.game.match.global.pb.GlobalQueueUnitRow;
import com.game.match.global.pb.GlobalTicketRow;
import com.game.match.id.MatchIds;
import com.game.match.metrics.MatchMetrics;
import com.game.match.metrics.MatchMetrics.MatcherRound;
import com.game.match.metrics.MetricLabels;
import com.game.match.ranked.PlayModeCatalog;
import com.game.match.support.MatchModes;
import com.game.match.testing.FakePlayerStatus;
import com.game.match.testing.PlayModes;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.LongStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 一轮撮合：先看哪些队列有人，再按段读一页、成批切组、并发提交。存储换成替身；真库上的分页与提交点复核在 {@code GlobalMatchStoreIntegrationTest}。 */
@SuppressWarnings("unchecked")
class GlobalPoolRoundTest {

    private static final PlayModeCatalog.Pool PARTIES = new PlayModeCatalog.Pool(MatchModes.PVE_TEAM, 1, 5);
    private static final long NOW = 2_000;

    private final GlobalMatchStore store = mock(GlobalMatchStore.class);
    private final MatchIds ids = mock(MatchIds.class);
    private final NodeDirectory<BattleNodeInfo> directory = mock(NodeDirectory.class);
    private final FakePlayerStatus players = new FakePlayerStatus();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final ConcurrentLinkedQueue<GlobalFormationRow> claimed = new ConcurrentLinkedQueue<>();

    @BeforeEach
    void open() {
        var battles = new AtomicLong(1_000);
        when(ids.leaseValid()).thenReturn(true);
        when(ids.nextBattleId()).thenAnswer(call -> OptionalLong.of(battles.incrementAndGet()));
        when(directory.list(anyInt())).thenReturn(List.of(GlobalRegionPolicyTest.node(1)));
        when(store.now()).thenReturn(NOW);
        when(store.occupiedPools(any())).thenReturn(Optional.of(Set.of(PARTIES)));
        when(store.claim(anyList(), any(), eq(false))).thenAnswer(call -> {
            claimed.add(call.getArgument(1));
            return call.getArgument(1);
        });
    }

    private GlobalMatchService service(int gatherSlots) {
        var config = new GlobalMatchProperties(true, false, 30, 180, 120, GlobalRegionPolicyTest.CONFIG.probeSecret(), null, null, null, gatherSlots, null, null);
        return new GlobalMatchService(store, config, new MatchProperties(null, null, null, null, null, null, null, null, null, null, null, null),
                directory, ids, null, null, null, players, null, null)
                .withPlayModes(PlayModes.defaults()).withMetrics(new MatchMetrics(meters, new MetricLabels(id -> id == 1)));
    }

    /** 五人档的一个排队单位；成员都在线。 */
    private GlobalQueueUnitRow unit(long firstPlayer, int size) {
        String id = "unit-" + firstPlayer;
        List<GlobalTicketRow> tickets = LongStream.range(firstPlayer, firstPlayer + size).mapToObj(player -> {
            players.online(player, 1, 1);
            return GlobalRegionPolicyTest.ticket(player, 5, 1_000 + player, Map.of(1, 20)).toBuilder().setMode(MatchModes.PVE_TEAM).setZoneId(1).setQueueUnitId(id).build();
        }).toList();
        return GlobalQueueUnitRow.newBuilder().setUnitId(id).setState(1).setMode(MatchModes.PVE_TEAM).setConfigId(1).setTargetSize(5).setMemberCount(size)
                .setEnqueuedMs(tickets.getFirst().getEnqueuedMs()).setExpiresMs(500_000).addAllOriginalTickets(tickets).build();
    }

    private void queued(PoolSegmentPlanner.Role role, List<GlobalQueueUnitRow> page) {
        when(store.slice(argThat(segment -> segment != null && segment.role() == role), any(), any(), anyInt(), any())).thenReturn(page);
    }

    private double claims(String outcome) {
        return meters.find("game.match.pool.claims").tag("outcome", outcome).counters().stream().mapToDouble(Counter::count).sum();
    }

    @Test
    void 一页二百张五人档单排票一轮成四十局_谁也不进两局() {
        queued(PoolSegmentPlanner.Role.REGION, LongStream.rangeClosed(1, 200).mapToObj(player -> unit(player, 1)).toList());
        try (var service = service(256)) {
            assertThat(service.round()).isEqualTo(MatcherRound.OK);
        }
        assertThat(claimed).hasSize(40).allMatch(formation -> formation.getRegion() == 1 && formation.getRequeueOnFailure());
        assertThat(claimed.stream().map(GlobalFormationRow::getBattleId).toList()).doesNotHaveDuplicates();
        assertThat(claimed.stream().flatMap(formation -> formation.getMembersList().stream()).map(GlobalMember::getPlayerId).toList())
                .hasSize(200).doesNotHaveDuplicates();
        assertThat(claims("committed")).isEqualTo(40);
    }

    @Test
    void 备战名额用完就留到下一轮_不提交推不动的局() throws Exception {
        var gathering = new CountDownLatch(1);
        when(store.acquireWork(org.mockito.ArgumentMatchers.anyLong())).thenAnswer(call -> {
            gathering.await();
            throw new IllegalStateException("stopped");
        });
        queued(PoolSegmentPlanner.Role.REGION, LongStream.rangeClosed(1, 25).mapToObj(player -> unit(player, 1)).toList());
        try (var service = service(2)) {
            service.round();
            assertThat(claimed).hasSize(2);
            assertThat(claims("no_slot")).isEqualTo(3);
            gathering.countDown();
        }
    }

    @Test
    void 没人排队时不读候选_发号租约不可确认时连预查都不做() {
        when(store.occupiedPools(any())).thenReturn(Optional.of(Set.of()));
        try (var service = service(256)) {
            assertThat(service.round()).isEqualTo(MatcherRound.OK);
            verify(store).occupiedPools(any());
            when(ids.leaseValid()).thenReturn(false);
            assertThat(service.round()).isEqualTo(MatcherRound.PAUSED_NO_LEASE);
            verify(store).occupiedPools(any());
            verify(store, never()).slice(any(), any(), any(), anyInt(), any());
        }
    }

    @Test
    void 入口已关而人还排着的队列只终止过期的_不再成局() {
        var closed = new PlayModeCatalog.Pool(MatchModes.PVE_TEAM, 99, 5);
        when(store.occupiedPools(any())).thenReturn(Optional.of(Set.of(closed)));
        var expired = unit(11, 5).toBuilder().setExpiresMs(NOW).build();
        queued(PoolSegmentPlanner.Role.POOL, List.of(unit(1, 5), expired));
        when(store.closeDeadUnits(any(), any())).thenReturn(1);
        try (var service = service(256)) {
            service.round();
        }
        verify(store).closeDeadUnits(eq(List.of(expired.getUnitId())), any());
        verify(store, never()).slice(argThat(segment -> segment != null && !segment.pool().equals(closed)), any(), any(), anyInt(), any());
        assertThat(claimed).isEmpty();
        assertThat(meters.find("game.match.pool.expired").counters().stream().mapToDouble(Counter::count).sum()).isEqualTo(1);
    }

    @Test
    void 有人登出就让他那一单退出并记下是谁_断线重连中的只跳过这一轮() {
        queued(PoolSegmentPlanner.Role.REGION, List.of(unit(1, 3), unit(11, 2)));
        players.disconnected(2);
        try (var service = service(256)) {
            service.round();
            verify(store, never()).cancelUnit(any(), any(), anyInt(), org.mockito.ArgumentMatchers.anyLong());
            players.loggedOut(12).online(2, 1, 1);
            service.round();
            verify(store).cancelUnit(null, "unit-11", TeamQueueAuthority.END_MEMBER_OFFLINE, 12);
        }
        assertThat(claimed).isEmpty();
        assertThat(claims("party_gone")).isEqualTo(2);
    }

    @Test
    void 整页一局都凑不出来就翻页_凑出来了回到队首() {
        List<GlobalQueueUnitRow> stuck = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            stuck.add(unit(1 + i * 10L, 4));
        }
        queued(PoolSegmentPlanner.Role.REGION, stuck);
        var config = new GlobalMatchProperties(true, false, 30, 180, 120, GlobalRegionPolicyTest.CONFIG.probeSecret(), null, null, 2, null, null, null);
        try (var service = new GlobalMatchService(store, config, new MatchProperties(null, null, null, null, null, null, null, null, null, null, null, null),
                directory, ids, null, null, null, players, null, null).withPlayModes(PlayModes.defaults())) {
            service.round();
            queued(PoolSegmentPlanner.Role.REGION, List.of(unit(21, 4), unit(31, 1)));
            service.round();
            verify(store).slice(argThat(segment -> segment != null && segment.role() == PoolSegmentPlanner.Role.REGION), any(), eq(stuck.getLast()), eq(2), any());
            assertThat(claimed).hasSize(1);
            service.round();
        }
        verify(store, org.mockito.Mockito.times(2)).slice(argThat(segment -> segment != null && segment.role() == PoolSegmentPlanner.Role.REGION),
                any(), org.mockito.ArgumentMatchers.isNull(), eq(2), any());
    }
}
