package com.game.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 从命令行进来的样子：参数、退出码、输出走哪一路。 */
class OpsMainTest {

    private static final List<String> CLUSTER = List.of("--context", "test", "--namespace", "game", "--repo", FakeCluster.repo().toString());

    @TempDir
    Path work;

    private final FakeCluster cluster = new FakeCluster();
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @AfterEach
    void close() {
        cluster.close();
    }

    private int run(String stdin, String... line) {
        out.reset();
        err.reset();
        return OpsMain.run(List.of(line), cluster, cluster.waiter(), new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    private int deploy(String... line) {
        List<String> all = new ArrayList<>(List.of("deploy", line[0]));
        all.addAll(CLUSTER);
        all.addAll(List.of(line).subList(1, line.length));
        return run("", all.toArray(String[]::new));
    }

    private String errors() {
        return err.toString(StandardCharsets.UTF_8);
    }

    @Test
    void 三种退出码都走得到() {
        cluster.running(2, 1);
        cluster.revision = "v2";
        assertThat(deploy("gate-roll", "--zone", "1", "--operator", "tester")).isZero();
        assertThat(errors()).isEmpty();
        assertThat(cluster.pod("game-gate-z1-0").revision).isEqualTo("v2");

        cluster.running(1, 1);
        cluster.pods.remove("game-gate-z1-1");
        cluster.revision = "v3";
        assertThat(deploy("gate-roll", "--zone", "1", "--operator", "tester")).as("做不成").isEqualTo(1);
        assertThat(errors()).startsWith("ERROR ").contains("--force-last");

        assertThat(deploy("gate-roll", "--zone", "0", "--operator", "tester")).as("用法不对").isEqualTo(2);
        assertThat(deploy("gate-roll", "--zone", "1")).isEqualTo(2);
        assertThat(errors()).contains("missing --operator");
    }

    @Test
    void 用法不对时给出用法_一条命令都不跑() {
        assertThat(run("")).isEqualTo(2);
        assertThat(run("", "deploy", "everything")).isEqualTo(2);
        assertThat(errors()).contains("unknown command deploy everything").contains("deploy zone-open");
        assertThat(run("", "deploy", "status", "--operator", "tester")).as("集群不猜").isEqualTo(2);
        assertThat(run("", "release", "check", "--version")).isEqualTo(2);
        assertThat(errors()).contains("missing value for --version");
        assertThat(deploy("zone-close", "--zone", "1", "--operator", "tester", "--operator", "again")).isEqualTo(2);
        assertThat(deploy("zone-close", "--zone", "1", "--operator", "负责人")).as("操作人要能放进 HTTP 头").isEqualTo(2);
        assertThat(deploy("clear-mark", "--zone", "1", "--role", "battle", "--node", "1", "--operator", "tester")).isEqualTo(2);
        assertThat(errors()).contains("--role must be one of gate, scene");
        assertThat(cluster.writes).isEmpty();
    }

    @Test
    void 试验副本起得来也撤得掉() {
        cluster.releases.add("game-platform");
        cluster.charts.put("game-platform", DeployTest.workload("game-friend", "game-friend", 2, "0123456789ab", null));
        cluster.charts.put("game-canary", DeployTest.canaryChart());

        assertThat(deploy("canary-up", "--profile", "dev")).isZero();
        assertThat(cluster.releases).contains("game-canary");
        assertThat(deploy("canary-down")).isZero();
        assertThat(cluster.releases).containsExactly("game-platform");
    }

    @Test
    void 撤标记() {
        cluster.running(2, 1);
        FakeCluster.Pod pod = cluster.pod("game-gate-z1-0");
        cluster.marks.put(pod.node, new FakeCluster.Mark(pod.instance, 900));

        assertThat(deploy("clear-mark", "--zone", "1", "--role", "gate", "--node", Long.toString(pod.node), "--operator", "tester")).isZero();
        assertThat(cluster.marks).isEmpty();
    }

    @Test
    void 审计日志分批回灌_重跑不重复_解析不了的行点名并退出1() throws IOException {
        List<String> lines = new ArrayList<>();
        for (int i = 1; i <= AuditReplay.BATCH + 2; i++) {
            lines.add("tx " + i);
        }
        Path log = Files.write(work.resolve("audit.log"), lines);

        assertThat(deploy("audit-replay", "--file", log.toString(), "--operator", "tester", "--dry-run")).isZero();
        assertThat(cluster.replayed).as("只看不做").isEmpty();
        assertThat(deploy("audit-replay", "--file", log.toString(), "--operator", "tester")).isZero();
        assertThat(cluster.replayed).hasSize(AuditReplay.BATCH + 2);
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("inserted=202, lines=202, malformed=0").doesNotContain("tx 1");

        lines.set(AuditReplay.BATCH + 1, "bad line");
        Files.write(log, lines);
        assertThat(deploy("audit-replay", "--file", log.toString(), "--operator", "tester")).isEqualTo(1);
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("after line 200: line 2: ", "inserted=0");
        assertThat(errors()).contains("1 line(s) could not be parsed");

        cluster.idLease = false;
        assertThat(deploy("audit-replay", "--file", log.toString(), "--operator", "tester")).as("发不出号，稍后重跑").isEqualTo(1);
        assertThat(errors()).contains("run the same command again");
        Files.write(log, List.of());
        assertThat(deploy("audit-replay", "--file", log.toString(), "--operator", "tester")).as("空文件多半是导出写错了").isEqualTo(2);
    }

    @Test
    void 秘密从标准输入或仓库外的文件来() throws IOException {
        cluster.charts.put("game-platform", """
                kind: StatefulSet
                metadata: {name: game-login}
                spec:
                  template:
                    spec:
                      containers: [{name: main, env: [{name: NPPA_SECRET_KEY, valueFrom: {secretKeyRef: {name: game-secrets, key: NPPA_SECRET_KEY}}}]}]
                """);
        List<String> command = new ArrayList<>(List.of("deploy", "secrets"));
        command.addAll(CLUSTER);
        command.addAll(List.of("--zones", "1", "--env-file", "-"));
        cluster.charts.put("game-canary", "");
        cluster.charts.put("game-zone-1", "");
        assertThat(run("NPPA_SECRET_KEY=from-the-platform\n", command.toArray(String[]::new))).isZero();
        assertThat(cluster.secrets.get("game-secrets")).containsEntry("NPPA_SECRET_KEY", "from-the-platform");
        assertThat(out.toString(StandardCharsets.UTF_8)).doesNotContain("from-the-platform");

        Path outside = Files.writeString(work.resolve("prod.env"), "NPPA_SECRET_KEY=a-newer-one\n");
        assertThat(deploy("secrets", "--zones", "1", "--env-file", outside.toString())).isZero();
        assertThat(cluster.secrets.get("game-secrets")).containsEntry("NPPA_SECRET_KEY", "a-newer-one");

        assertThat(deploy("secrets", "--zones", "1", "--env-file", FakeCluster.repo().resolve("deploy/prod.env").toString())).isEqualTo(2);
        assertThat(errors()).contains("inside the repository checkout");
        assertThat(deploy("secrets", "--rotate-gate-identity", "add", "--env-file", "-")).isEqualTo(2);
    }

    @Test
    void 离线检查一份渲染好的清单_不需要集群() {
        String pinned = DeployTest.workload("game-gate-z1", "game-gate", 1, "0123456789ab", "1");
        assertThat(run(pinned, "deploy", "preflight", "--rendered", "-", "--profile", "dev", "--repo", FakeCluster.repo().toString())).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("preflight passed");

        assertThat(run(pinned, "deploy", "preflight", "--rendered", "-", "--repo", FakeCluster.repo().toString())).as("缺省按生产查").isEqualTo(1);
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("FAIL game-gate-z1: GAME_RUN_MODE must be prod");
    }

    @Test
    void 检出的不是发布的那个提交就不部署() throws IOException {
        Path digests = work.resolve("digests-v1.2.3.json");
        new ReleaseImages(digests, "v1.2.3", "a".repeat(40), Map.of("game-gate", "registry.test/game-gate@sha256:" + "b".repeat(64))).write();
        cluster.head = "c".repeat(40);

        assertThat(deploy("platform-up", "--images", digests.toString())).isEqualTo(1);
        assertThat(errors()).contains("check out the released commit first");

        Files.writeString(digests, "{\"images\":{\"game-gate\":\"registry.test/game-gate:latest\"}}");
        assertThat(deploy("platform-up", "--images", digests.toString())).isEqualTo(2);
        assertThat(cluster.writes).isEmpty();
    }
}
