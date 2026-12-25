package com.game.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DeployTest {

    private final FakeCluster cluster = new FakeCluster();
    private final ByteArrayOutputStream printed = new ByteArrayOutputStream();
    private final PrintStream out = new PrintStream(printed, true, StandardCharsets.UTF_8);

    @BeforeEach
    void charts() {
        cluster.releases.add("game-platform");
        cluster.charts.put("game-platform", workload("game-friend", "game-friend", 2, "0123456789ab", null));
        cluster.charts.put("game-canary", canaryChart());
        cluster.charts.put("game-zone-1", zoneChart(2, 1, "0123456789ab"));
    }

    @AfterEach
    void close() {
        cluster.close();
    }

    static String canaryChart() {
        return workload("game-friend-canary", "game-friend", 2, "0123456789ab", null).replace("game-friend}", "game-friend, game/track: canary}");
    }

    static String zoneChart(int gates, int scenes, String tag) {
        return workload("game-gate-z1", "game-gate", gates, tag, "1") + workload("game-scene-z1", "game-scene", scenes, tag, "1");
    }

    /** 开发环境的一个服务；生产那一套由 PreflightTest 查。 */
    static String workload(String name, String module, int replicas, String tag, String zone) {
        return """
                ---
                apiVersion: apps/v1
                kind: StatefulSet
                metadata: {name: %s}
                spec:
                  replicas: %d
                  template:
                    metadata:
                      labels: {app.kubernetes.io/name: %s%s}
                    spec:
                      containers:
                        - name: main
                          image: registry.test/%s:%s
                          env: [{name: GAME_RUN_MODE, value: dev}]
                """.formatted(name, replicas, module, zone == null ? "" : ", game/zone: \"" + zone + "\"", module, tag);
    }

    private Deploy deploy(boolean dryRun) {
        Kube kube = new Kube(cluster, "test", "game", dryRun, out);
        return new Deploy(kube, cluster.waiter(), out,
                new Deploy.Settings(FakeCluster.repo(), List.of("env.yaml"), null, Preflight.Profile.DEV, "tester", Duration.ofMinutes(10)));
    }

    private Deploy deploy() {
        return deploy(false);
    }

    private String output() {
        return printed.toString(StandardCharsets.UTF_8);
    }

    @Test
    void 开新区_先登记成维护_装好并接上之后才放人() {
        deploy().zoneOpen(1, "一区", 3000L, null);

        assertThat(cluster.writes).containsExactly("POST /admin/zones", "helm upgrade game-zone-1", "POST /admin/zones/1/open");
        assertThat(cluster.zone.path("manual_status").asInt()).isZero();
        assertThat(cluster.zone.path("capacity").asInt()).isEqualTo(3000);
        assertThat(cluster.pods).hasSize(3);

        cluster.writes.clear();
        deploy().zoneOpen(1, null, null, null);
        assertThat(cluster.writes).as("已经开着就不动它").isEmpty();
        assertThat(output()).contains("already open");
    }

    @Test
    void 开区中途失败_停在维护_重跑接着做() {
        cluster.failing = "upgrade --install game-zone-1";
        assertThatThrownBy(() -> deploy().zoneOpen(1, "一区", null, null)).isInstanceOf(OpsFailure.class);
        assertThat(cluster.zone.path("manual_status").asInt()).as("玩家进不来").isEqualTo(1);

        cluster.failing = null;
        cluster.newPodsStart = false;
        assertThatThrownBy(() -> deploy().zoneOpen(1, null, null, null)).isInstanceOf(OpsFailure.class).hasMessageContaining("not every gate of zone 1 is ready");
        assertThat(cluster.zone.path("manual_status").asInt()).isEqualTo(1);

        cluster.pods.values().forEach(pod -> pod.ready = true);
        deploy().zoneOpen(1, null, null, null);
        assertThat(cluster.zone.path("manual_status").asInt()).isZero();
    }

    @Test
    void 预告开区_只写开放时刻不放人() {
        deploy().zoneOpen(1, "一区", null, Instant.ofEpochSecond(1_800_000_000));

        assertThat(cluster.writes).endsWith("PUT /admin/zones/1").doesNotContain("POST /admin/zones/1/open");
        assertThat(cluster.zone.path("manual_status").asInt()).isEqualTo(3);
        assertThat(cluster.zone.path("open_time").asLong()).isEqualTo(1_800_000_000);
        assertThat(cluster.zone.path("name").asText()).as("其余设置原样写回").isEqualTo("一区");
    }

    @Test
    void 开区的前提不满足_一条写操作都没有() {
        assertThatThrownBy(() -> deploy().zoneOpen(1, null, null, null)).isInstanceOf(OpsFailure.class).hasMessageContaining("--name")
                .extracting(e -> ((OpsFailure) e).exitCode()).isEqualTo(2);

        cluster.releases.clear();
        assertThatThrownBy(() -> deploy().zoneOpen(1, "一区", null, null)).isInstanceOf(OpsFailure.class).hasMessageContaining("platform-up first");

        cluster.releases.add("game-platform");
        cluster.charts.put("game-zone-1", zoneChart(2, 1, "latest"));
        assertThatThrownBy(() -> deploy().zoneOpen(1, "一区", null, null)).isInstanceOf(OpsFailure.class).hasMessageContaining("preflight found")
                .extracting(e -> ((OpsFailure) e).exitCode()).isEqualTo(1);
        assertThat(output()).contains("FAIL game-gate-z1: image registry.test/game-gate:latest is not pinned");
        assertThat(cluster.writes).isEmpty();
    }

    @Test
    void 区文件与区号对不上就拒绝() {
        cluster.charts.put("game-zone-2", zoneChart(2, 1, "0123456789ab"));

        assertThatThrownBy(() -> deploy().render(false, List.of(2L))).isInstanceOf(OpsFailure.class).hasMessageContaining("zones/zone-2.yaml describes zone 1");
    }

    @Test
    void 关区_先停gate后停scene_最后移出调度_重跑只补没做完的() {
        cluster.running(2, 1);
        cluster.pods.values().forEach(pod -> pod.players = 100);
        cluster.onStep = () -> { // gate 停完，玩家断开，scene 写回存档
            if (cluster.pods.values().stream().noneMatch(pod -> pod.workload.equals("game-gate"))) {
                cluster.pod("game-scene-z1-0").players = 0;
            }
        };

        deploy().zoneClose(1, null, true);

        assertThat(cluster.writes).containsExactly("POST /admin/zones/1/maintenance", "kubectl scale statefulset/game-gate-z1 --replicas=0",
                "kubectl scale statefulset/game-scene-z1 --replicas=0",
                "kubectl create job game-sql-slot-retirer-z1-<now> --from=cronjob/game-sql-slot-retirer-z1",
                "helm uninstall game-zone-1 --cascade foreground --wait --timeout 600s", "DELETE /admin/scenes/zones/1", "PUT /admin/zones/1");
        assertThat(cluster.zone.path("manual_status").asInt()).isEqualTo(2);
        assertThat(output()).doesNotContain("WARN");

        cluster.writes.clear();
        deploy().zoneClose(1, null, false);
        assertThat(cluster.writes).containsExactly("POST /admin/zones/1/maintenance", "DELETE /admin/scenes/zones/1");
    }

    @Test
    void 关区_还有写库槽位没结束就不卸载_重跑接着做() {
        cluster.running(1, 1);
        String settled = cluster.retirerLog;
        for (String unsettled : List.of(settled.replace("pending=0", "pending=1"), settled.replace("failed=0", "failed=1"), "no report, failed=0")) {
            cluster.retirerLog = unsettled;
            assertThatThrownBy(() -> deploy().zoneClose(1, null, true)).isInstanceOf(OpsFailure.class)
                    .hasMessageContaining("did not retire every writer slot of zone 1").hasMessageContaining("run zone-close again");
        }
        assertThat(cluster.releases).contains("game-zone-1");

        cluster.retirerLog = settled;
        deploy().zoneClose(1, null, true);
        assertThat(cluster.releases).doesNotContain("game-zone-1");
    }

    @Test
    void 关区_首次安装没装完也能收掉() {
        cluster.running(1, 1);
        cluster.retirerLog = null;

        deploy().zoneClose(1, null, true);

        assertThat(output()).contains("WARN game-sql-slot-retirer-z1 does not exist");
        assertThat(cluster.releases).doesNotContain("game-zone-1");
    }

    @Test
    void 试验副本_另起一份不碰稳定版和区_停干净才收账号和卸载() {
        cluster.running(2, 1);
        deploy().canaryUp();
        assertThat(cluster.writes).containsExactly("helm upgrade game-canary");
        assertThat(cluster.pods).containsKeys("game-friend-canary-0", "game-friend-canary-1", "game-gate-z1-0");

        cluster.writes.clear();
        String settled = cluster.retirerLog;
        cluster.retirerLog = settled.replace("pending=0", "pending=1");
        assertThatThrownBy(() -> deploy().canaryDown()).isInstanceOf(OpsFailure.class).hasMessageContaining("run canary-down again");
        assertThat(cluster.releases).as("定时任务还在，下一轮接着收").contains("game-canary");

        cluster.writes.clear();
        cluster.retirerLog = settled;
        deploy().canaryDown();
        assertThat(cluster.writes).containsExactly("kubectl scale statefulset/game-friend-canary --replicas=0",
                "kubectl create job game-sql-slot-retirer-canary-<now> --from=cronjob/game-sql-slot-retirer-canary",
                "helm uninstall game-canary --cascade foreground --wait --timeout 600s");
        assertThat(cluster.pods).containsOnlyKeys("game-gate-z1-0", "game-gate-z1-1", "game-scene-z1-0");

        cluster.writes.clear();
        deploy().canaryDown();
        assertThat(cluster.writes).isEmpty();
        assertThat(output()).contains("no canary services are deployed");
    }

    @Test
    void 一个试验服务都没列_或者稳定版还没装_不起试验副本() {
        cluster.charts.put("game-canary", "");
        assertThatThrownBy(() -> deploy().canaryUp()).isInstanceOf(OpsFailure.class).hasMessageContaining("list no service under canary")
                .extracting(e -> ((OpsFailure) e).exitCode()).isEqualTo(2);

        cluster.charts.put("game-canary", canaryChart());
        cluster.releases.clear();
        assertThatThrownBy(() -> deploy().canaryUp()).isInstanceOf(OpsFailure.class).hasMessageContaining("platform-up first");
        assertThat(cluster.writes).isEmpty();
    }

    @Test
    void 发布到开着的区_缩掉的先排空_其余提示逐台换() {
        cluster.running(3, 2);
        cluster.charts.put("game-platform", workload("game-friend", "game-friend", 2, "ba9876543210", null));
        cluster.charts.put("game-zone-1", zoneChart(2, 1, "ba9876543210"));

        deploy().zoneApply(1);

        assertThat(cluster.writes).containsSubsequence("POST /admin/gates/drain", "POST /admin/scenes/evacuate", "helm upgrade game-zone-1");
        assertThat(cluster.pods).containsOnlyKeys("game-gate-z1-0", "game-gate-z1-1", "game-scene-z1-0");
        assertThat(cluster.marks).isEmpty();
        assertThat(output()).containsSubsequence("next: deploy gate-roll --zone 1", "game-gate-z1-1, game-gate-z1-0",
                "next: deploy scene-roll --zone 1", "game-scene-z1-0");
    }

    @Test
    void 没部署的区不能直接发布或回滚() {
        assertThatThrownBy(() -> deploy().zoneApply(1)).isInstanceOf(OpsFailure.class).hasMessageContaining("use zone-open");
        assertThatThrownBy(() -> deploy().rollback(1L, 1)).isInstanceOf(OpsFailure.class).hasMessageContaining("use zone-open");
        assertThat(cluster.writes).isEmpty();
    }

    @Test
    void 回滚_全局直接退_区还要逐台换() {
        cluster.running(2, 1);

        deploy().rollback(null, 3);
        deploy().rollback(1L, 4);

        assertThat(cluster.writes).containsExactly("helm rollback game-platform", "helm rollback game-zone-1");
        assertThat(output()).containsSubsequence("next: deploy scene-roll --zone 1", "next: deploy gate-roll --zone 1"); // 与升级相反
    }

    @Test
    void 回滚前_旧版本要的秘密撤掉了_或者槽位加过_就不动集群() {
        cluster.running(2, 1);
        cluster.secrets.put("game-scene-z1-sql-slots", new TreeMap<>(Map.of("passwords.json", "[\"p0\",\"p1\"]")));
        cluster.charts.put("game-zone-1", zoneChart(2, 1, "0123456789ab").replace("value: dev}",
                "value: dev}, {name: OLD, valueFrom: {secretKeyRef: {name: game-secrets, key: OLD_SECRET}}}") + """
                ---
                kind: ConfigMap
                metadata: {name: game-sql-rosters-z1, labels: {game/sql-rosters: "true"}}
                data: {game-scene-z1.json: '{"workload": "game-scene-z1", "principals": ["w0@%"]}'}
                """);

        assertThatThrownBy(() -> deploy().rollback(1L, 4)).isInstanceOf(OpsFailure.class).hasMessageContaining("nothing was deployed");

        assertThat(output()).contains("FAIL game-gate-z1: secret game-secrets has no key OLD_SECRET")
                .contains("holds 2 passwords for 1 writer slots; writerSlots may only grow");
        assertThat(cluster.writes).isEmpty();

        cluster.secrets.get("game-secrets").put("OLD_SECRET", "value");
        cluster.secrets.get("game-scene-z1-sql-slots").put("passwords.json", "[\"p0\"]");
        deploy().rollback(1L, 4);
        assertThat(cluster.writes).containsExactly("helm rollback game-zone-1");
    }

    @Test
    void 只看不做时一条写操作都没有() {
        deploy(true).platformUp();
        deploy(true).canaryUp();
        cluster.releases.add("game-canary");
        deploy(true).canaryDown();
        deploy(true).zoneOpen(1, "一区", null, Instant.ofEpochSecond(1_800_000_000));
        cluster.running(3, 2);
        deploy(true).zoneApply(1);
        deploy(true).zoneClose(1, "维护", true);
        deploy(true).rollback(1L, 1);

        assertThat(cluster.writes).isEmpty();
        assertThat(output()).contains("[dry-run] helm --kube-context test --namespace game upgrade --install game-platform")
                .contains("[dry-run] helm --kube-context test --namespace game uninstall game-zone-1").doesNotContain("done:");
    }

    @Test
    void 状态里看得见没换完的和旧秘密() {
        cluster.running(2, 1);
        cluster.revision = "v2";
        cluster.pod("game-gate-z1-0").players = 7;

        deploy().status();

        assertThat(output()).contains("2 pod(s) on an old version").contains("zone 1 一区 open").contains("7 players");
        assertThat(cluster.writes).isEmpty();
    }
}
