package com.game.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.common.token.GateSessionIdentityAuth;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class SecretsTest {

    private static final String PRIVATE = "GAME_GATE_IDENTITY_PRIVATE_KEY";
    private static final String PUBLIC = "GAME_GATE_IDENTITY_PUBLIC_KEYS";
    /** 一个平台发的凭据：不会自己生成，缺了只能由人给。 */
    private static final String ISSUED = "PAYMENT_APPLE_ROOT_CERTIFICATES";

    private final FakeCluster cluster = new FakeCluster();
    private final ByteArrayOutputStream printed = new ByteArrayOutputStream();
    private final PrintStream out = new PrintStream(printed, true, StandardCharsets.UTF_8);

    @AfterEach
    void close() {
        cluster.close();
    }

    private Secrets secrets(boolean dryRun) {
        return new Secrets(new Kube(cluster, "test", "game", dryRun, out), out);
    }

    /** 除了 chart 里不带问号的键，没有哪个服务另外必须要什么。 */
    private void apply(Manifests manifests, Map<String, String> supplied) {
        secrets(false).apply(manifests, Set.of(), supplied);
    }

    private static Manifests chart(String... keys) {
        StringBuilder env = new StringBuilder();
        for (String key : keys) {
            String name = key.replace("?", "");
            env.append("            - {name: ").append(name).append(", valueFrom: {secretKeyRef: {name: game-secrets, key: ").append(name)
                    .append(key.endsWith("?") ? ", optional: true" : "").append("}}}\n");
        }
        return Manifests.parse(List.of("""
                kind: StatefulSet
                metadata: {name: game-gate-z1}
                spec:
                  template:
                    spec:
                      containers:
                        - name: main
                          env:
                """ + env));
    }

    static String roster(String workload, int slots) {
        List<String> principals = IntStream.range(0, slots).mapToObj(slot -> "\"game_x_" + slot + "@%\"").toList();
        return """
                ---
                kind: ConfigMap
                metadata: {name: game-sql-rosters, labels: {game/sql-rosters: "true"}}
                data:
                  %s.json: '{"workload":"%s","principals":%s}'
                """.formatted(workload, workload, principals);
    }

    private Map<String, String> stored() {
        return cluster.secrets.get("game-secrets");
    }

    @Test
    void 缺的共享密钥现场生成_重跑不换() {
        cluster.secrets.clear();
        Manifests chart = chart("GAME_DUBBO_SECRET", "GAME_NODE_LINK_SECRET", PRIVATE, PUBLIC);

        apply(chart, Map.of());

        Map<String, String> first = Map.copyOf(stored());
        assertThat(first).containsOnlyKeys("GAME_DUBBO_SECRET", "GAME_NODE_LINK_SECRET", PRIVATE, PUBLIC);
        assertThat(first.get("GAME_DUBBO_SECRET")).hasSizeGreaterThanOrEqualTo(32).isNotEqualTo(first.get("GAME_NODE_LINK_SECRET"));
        GateSessionIdentityAuth.forSigner(first.get(PRIVATE), first.get(PUBLIC)); // 不是一对会抛

        apply(chart, Map.of());
        assertThat(stored()).isEqualTo(first);
        assertThat(cluster.writes).as("没有变化就不写").hasSize(1);
    }

    @Test
    void 可以不配的入口_没有服务必须要就不生成() {
        cluster.secrets.clear();

        secrets(false).apply(chart("GAME_DUBBO_SECRET", "MAIL_PRODUCER_SECRET_BATTLE?", "GAME_GM_ADMIN_SECRET?"), Set.of("MAIL_PRODUCER_SECRET_BATTLE"), Map.of());

        assertThat(stored()).as("生成了就等于把管理入口打开").containsOnlyKeys("GAME_DUBBO_SECRET", "MAIL_PRODUCER_SECRET_BATTLE");
        assertThat(printed.toString(StandardCharsets.UTF_8)).contains("not set (optional): GAME_GM_ADMIN_SECRET");
        assertThatThrownBy(() -> apply(chart("GAME_GATEWAY_PASSPORT_WEBHOOK_SECRET?"), Map.of("GAME_GATEWAY_PASSPORT_WEBHOOK_SECRET", "too-short")))
                .as("写进去的话 gateway 起不来").hasMessageContaining("GAME_GATEWAY_PASSPORT_WEBHOOK_SECRET: only 9 bytes");
        assertThatThrownBy(() -> secrets(false).apply(chart(ISSUED + "?"), Set.of(ISSUED), Map.of())).as("开了渠道却没给它的密钥")
                .hasMessageContaining(ISSUED + " is not set; put it in the env file");
    }

    @Test
    void 写成空值就撤掉_手工放进去的也撤得掉_重跑不会长回来() {
        Manifests chart = chart("GAME_DUBBO_SECRET", "GAME_GM_ADMIN_SECRET?", "GAME_INBOX_ADMIN_TOKEN?");
        stored().putAll(Map.of("GAME_GM_ADMIN_SECRET", "put-there-by-hand-with-kubectl-0123456789", "GAME_RETIRED_SECRET", "left over"));
        apply(chart, Map.of("GAME_INBOX_ADMIN_TOKEN", "an-entry-that-was-open-for-a-while-0123456789"));
        assertThat(stored()).containsKeys("GAME_GM_ADMIN_SECRET", "GAME_INBOX_ADMIN_TOKEN", "GAME_RETIRED_SECRET");
        stored().put("GAME_GM_ADMIN_SECRET", "changed-by-hand-with-kubectl-0123456789");

        apply(chart, Map.of("GAME_GM_ADMIN_SECRET", "", "GAME_INBOX_ADMIN_TOKEN", " ", "GAME_RETIRED_SECRET", "", "GAME_GM_ADMN_SECRET", ""));

        assertThat(stored()).containsOnlyKeys("GAME_ADMIN_TOKEN", "GAME_DUBBO_SECRET");
        assertThat(printed.toString(StandardCharsets.UTF_8)).contains("blank in the env file: GAME_GM_ADMIN_SECRET, GAME_INBOX_ADMIN_TOKEN, GAME_RETIRED_SECRET")
                .contains("not used by any workload, not stored: GAME_GM_ADMN_SECRET");
        apply(chart, Map.of());
        assertThat(stored()).containsOnlyKeys("GAME_ADMIN_TOKEN", "GAME_DUBBO_SECRET");
    }

    @Test
    void 必须有的键写成空值不让撤() {
        Manifests chart = chart("GAME_DUBBO_SECRET", "GAME_MALL_GATEWAY_SECRET?");
        Set<String> required = Set.of("GAME_MALL_GATEWAY_SECRET");
        secrets(false).apply(chart, required, Map.of());
        Map<String, String> before = Map.copyOf(stored());

        assertThatThrownBy(() -> secrets(false).apply(chart, required, Map.of("GAME_DUBBO_SECRET", "", "GAME_MALL_GATEWAY_SECRET", "")))
                .hasMessageContaining("GAME_DUBBO_SECRET: missing").hasMessageContaining("GAME_MALL_GATEWAY_SECRET: missing");
        assertThat(stored()).isEqualTo(before);
    }

    @Test
    void 给的值盖住旧值_没点到的旧键留着_没人用的不存() {
        stored().put("GAME_REDIS_PASSWORD", "old-redis-password");
        stored().put("GAME_RETIRED_SECRET", "left over");

        apply(chart("GAME_REDIS_PASSWORD", ISSUED), Map.of("GAME_REDIS_PASSWORD", "new-redis-password", ISSUED, "-----BEGIN\nx",
                "NOBODY_READS_THIS", "value-that-stays-local"));

        assertThat(stored()).containsEntry("GAME_REDIS_PASSWORD", "new-redis-password").containsEntry(ISSUED, "-----BEGIN\nx")
                .containsEntry("GAME_RETIRED_SECRET", "left over").doesNotContainKey("NOBODY_READS_THIS");
        assertThat(printed.toString(StandardCharsets.UTF_8)).contains("not stored: NOBODY_READS_THIS").contains("kept but no longer used");
    }

    @Test
    void 有一个不合格就整个不写_说明里没有取值() {
        String same = "a-shared-secret-used-for-two-domains-0123456789";

        assertThatThrownBy(() -> apply(chart(ISSUED, "GAME_REDIS_PASSWORD", "GAME_DUBBO_SECRET", "GAME_NODE_LINK_SECRET"),
                Map.of("GAME_REDIS_PASSWORD", "shorty", "GAME_DUBBO_SECRET", same, "GAME_NODE_LINK_SECRET", same)))
                .isInstanceOf(OpsFailure.class)
                .hasMessageContaining(ISSUED + " is not set; put it in the env file")
                .hasMessageContaining("GAME_REDIS_PASSWORD: only 6 bytes")
                .hasMessageContaining("GAME_NODE_LINK_SECRET has the same value as GAME_DUBBO_SECRET")
                .hasMessageNotContaining("shorty").hasMessageNotContaining(same);
        assertThat(cluster.writes).isEmpty();
    }

    @Test
    void 每个写库工作负载一份槽位口令_加槽位时旧的不动_不许减() {
        cluster.secrets.clear();
        apply(Manifests.parse(List.of(roster("game-friend", 2))), Map.of());
        List<String> two = Secrets.slotPasswords(cluster.secrets.get("game-friend-sql-slots").get("passwords.json"));
        // 与 DatabaseDeployCommand 建账号时限定的字符集一致
        assertThat(two).hasSize(2).doesNotHaveDuplicates().allMatch(password -> password.matches("[A-Za-z0-9_-]{32,128}"));

        apply(Manifests.parse(List.of(roster("game-friend", 3))), Map.of());
        apply(Manifests.parse(List.of(roster("game-friend", 3))), Map.of());
        assertThat(Secrets.slotPasswords(cluster.secrets.get("game-friend-sql-slots").get("passwords.json"))).hasSize(3).startsWith(two.toArray(String[]::new));
        assertThat(cluster.writes).as("够数就不写").hasSize(2);

        assertThatThrownBy(() -> apply(Manifests.parse(List.of(roster("game-friend", 2))), Map.of()))
                .hasMessageContaining("writerSlots may only grow");
    }

    @Test
    void 输出与命令行里从不出现取值() {
        cluster.secrets.clear();

        secrets(true).apply(chart("GAME_DUBBO_SECRET", ISSUED), Set.of(), Map.of(ISSUED, "issued-by-the-platform"));
        assertThat(cluster.writes).as("只看不做").isEmpty();
        apply(chart("GAME_DUBBO_SECRET", ISSUED), Map.of(ISSUED, "issued-by-the-platform"));
        apply(chart(PRIVATE, PUBLIC), Map.of());
        secrets(false).rotateGateIdentity("add");

        String all = printed.toString(StandardCharsets.UTF_8) + cluster.writes;
        assertThat(stored()).hasSizeGreaterThan(4);
        stored().values().forEach(value -> assertThat(all).doesNotContain(value));
    }

    @Test
    void 换gate身份密钥_三步_新旧公钥并存_每步可重跑() {
        cluster.secrets.clear();
        apply(chart(PRIVATE, PUBLIC), Map.of());
        String oldPrivate = stored().get(PRIVATE);
        String oldPublic = stored().get(PUBLIC);

        assertThatThrownBy(() -> secrets(false).rotateGateIdentity("switch")).hasMessageContaining("no new key is waiting");

        secrets(false).rotateGateIdentity("add");
        secrets(false).rotateGateIdentity("add");
        assertThat(stored().get(PRIVATE)).as("gate 还用旧的签").isEqualTo(oldPrivate);
        assertThat(stored().get(PUBLIC).split(",")).hasSize(2).startsWith(oldPublic);
        assertThatThrownBy(() -> secrets(false).rotateGateIdentity("finish")).hasMessageContaining("still sign with the old key");

        secrets(false).rotateGateIdentity("switch");
        String newPrivate = stored().get(PRIVATE);
        assertThat(newPrivate).isNotEqualTo(oldPrivate);
        assertThat(stored()).doesNotContainKey(Secrets.NEXT_PRIVATE_KEY);
        GateSessionIdentityAuth.forSigner(newPrivate, stored().get(PUBLIC));

        secrets(false).rotateGateIdentity("finish");
        secrets(false).rotateGateIdentity("finish");
        assertThat(stored().get(PUBLIC)).doesNotContain(",").isNotEqualTo(oldPublic);
        GateSessionIdentityAuth.forSigner(newPrivate, stored().get(PUBLIC));
        assertThat(cluster.writes).as("生成一次 + 每步各写一次 + 换过去时删掉待用的私钥").hasSize(5);

        assertThatThrownBy(() -> secrets(false).rotateGateIdentity("again")).hasMessageContaining("add, switch or finish");
    }

    @Test
    void env文件_引号里可以跨行_写歪的报行号不回显() {
        assertThat(Secrets.parseEnvFile(List.of("# 注释", "", "A_KEY = plain=with=equals ", "PEM=\"-----BEGIN X-----", "abc", "-----END X-----\"", "B=\" kept \"")))
                .containsExactly(Map.entry("A_KEY", "plain=with=equals"), Map.entry("PEM", "-----BEGIN X-----\nabc\n-----END X-----"), Map.entry("B", " kept "));

        assertThatThrownBy(() -> Secrets.parseEnvFile(List.of("OK=1", "a leaked value"))).hasMessageContaining("line 2").hasMessageNotContaining("leaked");
        assertThatThrownBy(() -> Secrets.parseEnvFile(List.of("A=1", "A=2"))).hasMessageContaining("sets A twice");
        assertThatThrownBy(() -> Secrets.parseEnvFile(List.of("A=\"never closed", "x"))).hasMessageContaining("line 1").hasMessageContaining("never closed");
        assertThatThrownBy(() -> Secrets.parseEnvFile(List.of("A=\"one\" two"))).hasMessageContaining("after the closing quote");
    }
}
