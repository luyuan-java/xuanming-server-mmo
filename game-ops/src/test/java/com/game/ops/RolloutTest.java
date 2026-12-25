package com.game.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class RolloutTest {

    private final FakeCluster cluster = new FakeCluster();
    private final ByteArrayOutputStream printed = new ByteArrayOutputStream();
    private final PrintStream out = new PrintStream(printed, true, StandardCharsets.UTF_8);

    @AfterEach
    void close() {
        cluster.close();
    }

    private Rollout rollout(Rollout.Role role, boolean dryRun) {
        Kube kube = new Kube(cluster, "test", "game", dryRun, out);
        return new Rollout(kube, AdminApi.open(kube, "tester", out), cluster.waiter(), out, role, 1, Rollout.Budget.DEFAULT);
    }

    private Rollout gates() {
        return rollout(Rollout.Role.GATE, false);
    }

    private String output() {
        return printed.toString(StandardCharsets.UTF_8);
    }

    @Test
    void 逐台换_先标记等人走完再删_换好一台才动下一台() {
        cluster.running(2, 1);
        cluster.revision = "v2";
        cluster.pod("game-gate-z1-0").players = 1500; // 两步才走完
        long first = cluster.pod("game-gate-z1-1").node;
        long second = cluster.pod("game-gate-z1-0").node;
        cluster.onStep = () -> assertThat(cluster.pods.values().stream().filter(pod -> pod.terminating).count()).isLessThanOrEqualTo(1);

        gates().roll(null, false);

        assertThat(cluster.writes).containsExactly(
                "POST /admin/gates/drain", "kubectl delete pod game-gate-z1-1 --wait=false", "DELETE /admin/gates/drain/1/" + first,
                "POST /admin/gates/drain", "kubectl delete pod game-gate-z1-0 --wait=false", "DELETE /admin/gates/drain/1/" + second);
        assertThat(cluster.pod("game-gate-z1-0").revision).isEqualTo("v2");
        assertThat(cluster.pod("game-gate-z1-1").revision).isEqualTo("v2");
        assertThat(cluster.pod("game-scene-z1-0").revision).as("没点名的不动").isEqualTo("v1");
        assertThat(cluster.marks).isEmpty();
        assertThat(output()).contains("WARN game-gate-z1-0 has 1500 players, the other gates have room for 0");

        cluster.writes.clear();
        gates().roll(null, false);
        assertThat(cluster.writes).as("重跑没有要换的").isEmpty();
    }

    @Test
    void 场景节点走疏散接口() {
        cluster.running(1, 2);
        cluster.revision = "v2";

        rollout(Rollout.Role.SCENE, false).roll(null, false);

        assertThat(cluster.writes).hasSize(6).startsWith("POST /admin/scenes/evacuate", "kubectl delete pod game-scene-z1-1 --wait=false");
        assertThat(cluster.pod("game-scene-z1-0").revision).isEqualTo("v2");
    }

    @Test
    void 最后一台接客的不换_除非明说() {
        cluster.running(1, 1);
        cluster.revision = "v2";

        assertThatThrownBy(() -> gates().roll(null, false)).isInstanceOf(OpsFailure.class).hasMessageContaining("--force-last");
        assertThat(cluster.pod("game-gate-z1-0").revision).isEqualTo("v1");
        assertThat(cluster.marks).isEmpty();

        gates().roll(null, true);
        assertThat(cluster.pod("game-gate-z1-0").revision).isEqualTo("v2");
    }

    @Test
    void 人走不完就停下_什么都不删_重跑接着等() {
        cluster.running(2, 1);
        cluster.revision = "v2";
        cluster.pod("game-gate-z1-1").players = 10;
        cluster.leavingPerStep = 0;
        long node = cluster.pod("game-gate-z1-1").node;

        assertThatThrownBy(() -> gates().roll(null, false)).isInstanceOf(OpsFailure.class)
                .hasMessageContaining("nothing was deleted").hasMessageContaining("deploy clear-mark --role gate --zone 1 --node " + node);
        assertThat(cluster.writes).containsExactly("POST /admin/gates/drain");
        assertThat(cluster.marks).containsKey(node);

        cluster.leavingPerStep = 10;
        gates().roll(null, false);
        assertThat(output()).contains("was already marked, continuing");
        assertThat(cluster.pod("game-gate-z1-1").revision).isEqualTo("v2");
    }

    @Test
    void 排空途中进程自己重启_撤掉标记停下() {
        cluster.running(2, 1);
        cluster.revision = "v2";
        FakeCluster.Pod pod = cluster.pod("game-gate-z1-1");
        pod.players = 10;
        cluster.leavingPerStep = 0;
        cluster.onStep = () -> pod.instance = "restarted";

        assertThatThrownBy(() -> gates().roll(null, false)).isInstanceOf(OpsFailure.class).hasMessageContaining("restarted or crashed while draining");
        assertThat(cluster.marks).isEmpty();
        assertThat(cluster.writes).noneMatch(write -> write.contains("delete pod"));
    }

    @Test
    void 上次删完就中断_重跑清掉遗留标记只换剩下的() {
        cluster.running(2, 1);
        cluster.revision = "v2";
        FakeCluster.Pod done = cluster.pod("game-gate-z1-1");
        done.revision = "v2";
        cluster.marks.put(done.node, new FakeCluster.Mark("the process that was deleted", 900));

        gates().roll(null, false);

        assertThat(cluster.writes).startsWith("DELETE /admin/gates/drain/1/" + done.node, "POST /admin/gates/drain")
                .contains("kubectl delete pod game-gate-z1-0 --wait=false").doesNotContain("kubectl delete pod game-gate-z1-1 --wait=false");
        assertThat(cluster.marks).isEmpty();
    }

    @Test
    void 没起来的直接换_上面没有人() {
        cluster.running(2, 1);
        cluster.revision = "v2";
        cluster.pod("game-gate-z1-1").ready = false;

        gates().roll(1, false);

        assertThat(cluster.writes).containsExactly("kubectl delete pod game-gate-z1-1 --wait=false");
        assertThat(cluster.pod("game-gate-z1-1").ready).isTrue();
    }

    @Test
    void 新进程起不来_停在这一台() {
        cluster.running(2, 1);
        cluster.revision = "v2";
        cluster.newPodsStart = false;

        assertThatThrownBy(() -> gates().roll(null, false)).isInstanceOf(OpsFailure.class)
                .hasMessageContaining("the new game-gate-z1-1 did not come up").hasMessageContaining("the remaining ones were left alone");
        assertThat(cluster.pod("game-gate-z1-0").revision).isEqualTo("v1");
    }

    @Test
    void 点名重启已是新修订的那台_先换修订再排空() {
        cluster.running(2, 1);

        gates().roll(1, false);

        assertThat(cluster.writes).startsWith("kubectl rollout restart statefulset/game-gate-z1", "POST /admin/gates/drain",
                "kubectl delete pod game-gate-z1-1 --wait=false");
        assertThat(cluster.pod("game-gate-z1-0").revision).as("另一台不动").isEqualTo("v1");
    }

    @Test
    void 缩容先排空多出来的_再改副本数() {
        cluster.running(3, 1);
        cluster.pod("game-gate-z1-2").players = 500;
        long node = cluster.pod("game-gate-z1-2").node;

        gates().shrinkTo(2, () -> {
            assertThat(cluster.pod("game-gate-z1-2").players).as("动副本数时人已经走完").isZero();
            cluster.replicas.put("game-gate", 2);
        });

        assertThat(cluster.pods).doesNotContainKey("game-gate-z1-2");
        assertThat(cluster.writes).containsExactly("POST /admin/gates/drain", "DELETE /admin/gates/drain/1/" + node);
        assertThatThrownBy(() -> gates().shrinkTo(0, () -> { throw new AssertionError("不该执行"); })).hasMessageContaining("zone-close");
    }

    @Test
    void 只看不做时一条写操作都没有() {
        cluster.running(2, 1);
        cluster.revision = "v2";

        rollout(Rollout.Role.GATE, true).roll(null, false);

        assertThat(cluster.writes).isEmpty();
        assertThat(output()).contains("replacing one at a time: game-gate-z1-1, game-gate-z1-0");
    }

    @Test
    void 旧的有哪些_按修订比() {
        cluster.running(2, 1);
        cluster.revision = "v2";
        cluster.pod("game-gate-z1-1").revision = "v2";

        assertThat(gates().outdated()).isEqualTo(List.of("game-gate-z1-0"));
    }
}
