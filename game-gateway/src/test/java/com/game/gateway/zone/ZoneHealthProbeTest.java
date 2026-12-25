package com.game.gateway.zone;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.proto.GateNodeInfo;
import com.game.api.proto.SceneNodeInfo;
import com.game.gateway.store.ZoneRow;
import com.game.gateway.zone.ZoneHealthProbe.GateProblem;
import com.game.gateway.zone.ZoneHealthProbe.Health;
import com.game.gateway.zone.ZoneHealthProbe.LoadLevel;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** 健康状态（无 gate DOWN / 有 gate 无 scene DEGRADED / 都有 HEALTHY）、负载档阈值、失败保留上一份、过期变 UNKNOWN。 */
class ZoneHealthProbeTest {

    private final AtomicLong now = new AtomicLong(1_000_000);
    private final AtomicBoolean broken = new AtomicBoolean();

    private static ZoneRow zone(int id, int capacity) {
        return new ZoneRow(id, "区" + id, 0, capacity, "", null, false, id, 0, 0);
    }

    private static GateNodeInfo gate(int players) {
        return GateNodeInfo.newBuilder().setPlayerCount(players).build();
    }

    private ZoneHealthProbe probe(Map<Integer, List<GateNodeInfo>> gates, Map<Integer, List<SceneNodeInfo>> scenes) {
        return new ZoneHealthProbe(() -> {
            if (broken.get()) {
                throw new IllegalStateException("MySQL 不可达");
            }
            return List.of(zone(1, 100), zone(2, 100), zone(3, 100), zone(4, 0));
        }, z -> gates.getOrDefault(z, List.of()), z -> scenes.getOrDefault(z, List.of()), now::get,
                Duration.ofSeconds(15));
    }

    @Test
    void 健康状态与负载档() {
        ZoneHealthProbe probe = probe(Map.of(2, List.of(gate(30), gate(19)), 3, List.of(gate(80)), 4, List.of(gate(9))),
                Map.of(3, List.of(SceneNodeInfo.getDefaultInstance()), 4, List.of(SceneNodeInfo.getDefaultInstance())));
        assertThat(probe.health(1)).as("从没探测过").isEqualTo(Health.UNKNOWN);
        probe.probe();
        assertThat(probe.health(1)).isEqualTo(Health.DOWN);
        assertThat(probe.health(2)).isEqualTo(Health.DEGRADED);
        assertThat(probe.health(3)).isEqualTo(Health.HEALTHY);
        assertThat(probe.loadLevel(2)).contains(LoadLevel.SMOOTH);
        assertThat(probe.loadLevel(3)).contains(LoadLevel.FULL);
        assertThat(probe.loadLevel(4)).as("capacity ≤ 0").contains(LoadLevel.SMOOTH);
        assertThat(probe.health(99)).as("不在目录里").isEqualTo(Health.UNKNOWN);
        assertThat(ZoneHealthProbe.loadLevel(50, 100)).isEqualTo(LoadLevel.BUSY);
        assertThat(ZoneHealthProbe.loadLevel(79, 100)).isEqualTo(LoadLevel.BUSY);
        assertThat(ZoneHealthProbe.loadLevel(80, 100)).isEqualTo(LoadLevel.FULL);
    }

    @Test
    void 探测失败保留上一份_超过TTL变UNKNOWN() {
        ZoneHealthProbe probe = probe(Map.of(), Map.of());
        probe.probe();
        assertThat(probe.health(1)).isEqualTo(Health.DOWN);
        broken.set(true);
        now.addAndGet(10_000);
        probe.probe();
        assertThat(probe.health(1)).as("上一份还没过期").isEqualTo(Health.DOWN);
        now.addAndGet(5_001);
        assertThat(probe.health(1)).isEqualTo(Health.UNKNOWN);
        assertThat(probe.loadLevel(1)).isEmpty();
    }

    private static GateNodeInfo gate(int node, int players, int maxConnections, boolean draining) {
        return GateNodeInfo.newBuilder().setZoneId(1).setNodeId(node).setInstanceId("g" + node)
                .setClientHost("10.0.0." + node).setClientPort(11000 + node)
                .setPlayerCount(players).setMaxConnections(maxConnections).setDraining(draining).build();
    }

    /** 告警读的三类毛病：只数开放的区，修好就清。目录容量 100，一台上限 100 的 gate 到 90% 水位只接 90 人。 */
    @Test
    void 开放区在gate一侧的毛病各归各类() {
        Map<Integer, List<GateNodeInfo>> gates = new HashMap<>();
        ZoneHealthProbe probe = new ZoneHealthProbe(
                () -> List.of(zone(1, 100), new ZoneRow(2, "维护区", 1, 100, "", null, false, 2, 0, 0)),
                z -> gates.getOrDefault(z, List.of()), z -> List.of(), now::get, Duration.ofSeconds(15));
        assertThat(problems(probe)).as("还没探测过").containsExactly(0, 0, 0);
        probe.probe();
        assertThat(problems(probe)).as("一台都没有，维护中的区不算").containsExactly(1, 0, 0);

        gates.put(1, List.of(gate(1, 10, 100, false)));
        probe.probe();
        assertThat(problems(probe)).as("能接的 90 人少于目录容量").containsExactly(0, 0, 1);

        gates.put(1, List.of(gate(1, 90, 100, false), gate(2, 10, 100, true)));
        probe.probe();
        assertThat(problems(probe)).as("一台到水位、一台在排空").containsExactly(0, 1, 1);

        gates.put(1, List.of(gate(1, 90, 100, false), gate(2, 10, 100, false)));
        probe.probe();
        assertThat(problems(probe)).as("扩了一台").containsExactly(0, 0, 0);

        gates.put(1, List.of(gate(1, 5_000, 0, false)));
        probe.probe();
        assertThat(problems(probe)).as("没声明上限的不封顶、不算到水位").containsExactly(0, 0, 0);
    }

    private static List<Integer> problems(ZoneHealthProbe probe) {
        return List.of(probe.openZonesWith(GateProblem.NO_GATE), probe.openZonesWith(GateProblem.NONE_ELIGIBLE),
                probe.openZonesWith(GateProblem.CAPACITY_ABOVE_GATES));
    }

    @Test
    void 距上次探测成功的秒数_失败时一直涨() {
        ZoneHealthProbe probe = probe(Map.of(), Map.of());
        now.addAndGet(70_000);
        assertThat(probe.snapshotAgeSeconds()).as("从没成功过，从起来那一刻算").isEqualTo(70.0);
        probe.probe();
        assertThat(probe.snapshotAgeSeconds()).isZero();
        broken.set(true);
        now.addAndGet(61_000);
        probe.probe();
        assertThat(probe.snapshotAgeSeconds()).isEqualTo(61.0);
    }
}
