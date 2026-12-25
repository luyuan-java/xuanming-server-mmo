package com.game.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.common.startup.ProductionGate.Finding;
import com.game.common.startup.ServiceSecret;
import com.game.ops.Preflight.Profile;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BinaryOperator;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** 用仓库里真实的 application.yaml 查：哪个服务的缺省配置上不了生产，这里就会红。 */
class PreflightTest {

    private static final String TAG = "v1.2.3-0123456789ab";
    private static final String SITE = "registry.test/";

    /** 生产 values 必须给的开关与地址；对不认识它的服务没有作用。 */
    private static Map<String, String> production() {
        Map<String, String> environment = new TreeMap<>(Map.of(
                "GAME_RUN_MODE", "prod",
                "GAME_LOGIN_MODE", "prod",
                "GAME_LOGIN_COMPLIANCE_ANTI_ADDICTION_ENABLED", "true",
                "GAME_CONTENT_GUARD_REQUIRE_LEXICON", "true",
                "GAME_KAFKA_BOOTSTRAP_SERVERS", "k0:9092,k1:9092,k2:9092",
                "KAFKA_TOPIC_REPLICATION_FACTOR", "3",
                "GLOBAL_MATCH_ENABLED", "true",
                "GAME_MATCH_MAIL_ENABLED", "true",
                "GAME_GATEWAY_RATE_LIMIT_ENABLED", "true"));
        // 去掉短横的写法：chart 与样例 values 里就是这么写的
        environment.putAll(Map.of(
                "GAME_AUDIT_REPLICATIONFACTOR", "3",
                "GAME_AUDIT_MININSYNCREPLICAS", "2",
                "GAME_FRIEND_REQUIRETIDB", "true",
                "GAME_GM_OIDC_ISSUER", "https://sso.example.com",
                "GAME_GM_OIDC_AUDIENCE", "game-gm-admin",
                "GAME_GM_OIDC_JWKSURL", "https://sso.example.com/jwks.json",
                "GAME_GM_OIDC_ROLEMAPPING", "ops-as-gm_operator"));
        for (String service : List.of("CHAT", "GUILD", "LOGIN", "MATCH", "SCENE", "TRADE")) {
            environment.put("GAME_" + service + "_CONTENT_GUARD_ENABLED", "true");
        }
        return environment;
    }

    /** 一个服务的工作负载，注入清单里它用得到的全部秘密（库口令在 Pod 启动时分配）。 */
    private static String workload(String module, String image, Map<String, String> environment, String... withoutSecrets) {
        String service = module.substring("game-".length());
        StringBuilder env = new StringBuilder();
        environment.forEach((name, value) -> env.append("            - {name: ").append(name).append(", value: \"").append(value).append("\"}\n"));
        for (ServiceSecret secret : ServiceSecret.values()) {
            if (secret.usedBy(service) && !secret.configKey().equals("spring.datasource.password") && !List.of(withoutSecrets).contains(secret.name())) {
                env.append("            - {name: ").append(secret).append(", valueFrom: {secretKeyRef: {name: game-secrets, key: ").append(secret)
                        .append(", optional: ").append(secret.optionalFor(service)).append("}}}\n");
            }
        }
        return """
                ---
                kind: StatefulSet
                metadata: {name: %s}
                spec:
                  template:
                    metadata: {labels: {app.kubernetes.io/name: %s, game/sql-writer: "true"}}
                    spec:
                      containers:
                        - name: main
                          image: %s
                          env:
                """.formatted(module, module, image) + env;
    }

    private static String workload(String module, Map<String, String> environment, String... withoutSecrets) {
        return workload(module, SITE + module + ":" + TAG, environment, withoutSecrets);
    }

    private static List<Finding> inspect(Profile profile, Map<String, String> pinned, String... charts) {
        Manifests manifests = Manifests.parse(List.of(charts));
        return Preflight.inspect(FakeCluster.repo(), profile, manifests, pinned, Preflight.sampleSecrets(manifests));
    }

    private static String failures(List<Finding> findings) {
        return findings.stream().filter(Finding::blocking).map(Finding::toString).collect(Collectors.joining("\n"));
    }

    private static Map<String, String> with(String name, String value) {
        Map<String, String> environment = production();
        environment.put(name, value);
        return environment;
    }

    @Test
    void 全部服务按生产配置都能过() {
        List<String> services = new Release(null, FakeCluster.repo(), System.out).services();
        assertThat(services).hasSize(20).contains("game-login", "game-gate").doesNotContain("game-robot", "game-ops");

        String[] charts = services.stream().map(module -> workload(module, production())).toArray(String[]::new);

        assertThat(failures(inspect(Profile.PROD, Map.of(), charts))).isEmpty();
    }

    @Test
    void 不安全的取值一条条点名() {
        assertThat(failures(inspect(Profile.PROD, Map.of(), workload("game-gate", with("GAME_RUN_MODE", "dev"))))).contains("GAME_RUN_MODE must be prod");
        assertThat(failures(inspect(Profile.PROD, Map.of(), workload("game-login", with("GAME_LOGIN_COMPLIANCE_ANTI_ADDICTION_ENABLED", "false")))))
                .contains("game-login game.login.compliance.anti-addiction.enabled");
        assertThat(failures(inspect(Profile.PROD, Map.of(), workload("game-gate", production(), "GAME_NODE_LINK_SECRET"))))
                .contains("game-gate GAME_NODE_LINK_SECRET: missing");
        assertThat(failures(inspect(Profile.PROD, Map.of(), workload("game-data", with("GAME_KAFKA_BOOTSTRAP_SERVERS", "k0:9092")))))
                .contains("game.audit.bootstrap-servers lists 1 brokers, needs 3");
        assertThat(inspect(Profile.PROD, Map.of(), workload("game-data", with("GAME_DATA_TXLOG_RETENTION", "0"))))
                .anyMatch(finding -> !finding.blocking() && finding.message().contains("grows forever"));
    }

    @Test
    void 服务自己在生产会拒启的_部署前就点名() {
        assertThat(failures(inspect(Profile.PROD, Map.of(), workload("game-gm-admin", with("GAME_GM_OIDC_JWKSURL", "")))))
                .contains("game-gm-admin game.gm.oidc.jwks-url: missing");
        assertThat(failures(inspect(Profile.STAGING, Map.of(), workload("game-battle", with("GLOBAL_MATCH_ENABLED", "false")),
                workload("game-data", with("GAME_AUDIT_REPLICATIONFACTOR", "1"))))).as("预发也是生产模式，照样起不来")
                .contains("game-battle game.battle.global-match.enabled: must be true").contains("game-data game.audit.replication-factor: must be at least 3");
        assertThat(inspect(Profile.STAGING, Map.of(), workload("game-data", with("GAME_KAFKA_BOOTSTRAP_SERVERS", "k0:9092"))))
                .as("只写了一个引导地址起得来，提醒").anyMatch(finding -> !finding.blocking() && finding.message().contains("bootstrap-servers lists 1"));
    }

    @Test
    void 开发环境只提醒_但渲染成生产模式的照样拦() {
        assertThat(failures(inspect(Profile.DEV, Map.of(), workload("game-gate", with("GAME_RUN_MODE", "dev"), "GAME_NODE_LINK_SECRET")))).isEmpty();
        assertThat(failures(inspect(Profile.DEV, Map.of(), workload("game-gate", production(), "GAME_NODE_LINK_SECRET")))).contains("GAME_NODE_LINK_SECRET");
    }

    @Test
    void 必须有的秘密_按各服务的配置判断() {
        Set<String> required = Preflight.requiredSecrets(FakeCluster.repo(), Manifests.parse(List.of(
                workload("game-login", production()), workload("game-scene", production()), workload("game-team", production()))));

        assertThat(required).as("本工具自己要用的 + 防沉迷开着 + scene 的 yaml 里写了 mail 的地址")
                .contains("GAME_ADMIN_TOKEN", "NPPA_SECRET_KEY", "MAIL_PRODUCER_SECRET_BATTLE")
                .doesNotContain("GAME_GM_ADMIN_SECRET", "GAME_WECHAT_APP_SECRET", "TEAM_VOICE_ROOM_SALT");
        assertThat(Preflight.requiredSecrets(FakeCluster.repo(), Manifests.parse(List.of(workload("game-team", with("TEAM_VOICE_ENABLED", "true"))))))
                .contains("TEAM_VOICE_ROOM_SALT");
    }

    @Test
    void 两边要同值的秘密_一边没接就拦() {
        // mail 不接这把也能起，但 rank 发的奖励邮件会全被它拒
        assertThat(failures(inspect(Profile.PROD, Map.of(), workload("game-rank", production()),
                workload("game-mail", production(), "MAIL_PRODUCER_SECRET_RANK")))).contains("game-mail: MAIL_PRODUCER_SECRET_RANK is not passed in");
        assertThat(failures(inspect(Profile.PROD, Map.of(), workload("game-gate", production()), workload("game-scene", with("GAME_NAMESPACE", "other")),
                workload("game-login", with("GAME_NAMESPACE", "game"))))).contains("GAME_NAMESPACE: differs between services: game, other");
    }

    @Test
    void Secret里没有的键_和整个注入的写法都拦() {
        Manifests manifests = Manifests.parse(List.of(workload("game-gate", production())));
        BinaryOperator<String> sample = Preflight.sampleSecrets(manifests);
        assertThat(failures(Preflight.inspect(FakeCluster.repo(), Profile.PROD, manifests, Map.of(),
                (secret, key) -> key.equals("GAME_DUBBO_SECRET") ? null : sample.apply(secret, key)))).contains("game-gate: secret game-secrets has no key GAME_DUBBO_SECRET, the pod would not start");

        String whole = workload("game-gate", production()) + "          envFrom: [{secretRef: {name: game-secrets}}]\n";
        assertThat(failures(inspect(Profile.PROD, Map.of(), whole))).contains("takes a whole Secret through envFrom");
    }

    @Test
    void 槽位口令的个数要和名册一致() {
        Manifests manifests = Manifests.parse(List.of(workload("game-friend", production()), SecretsTest.roster("game-friend", 3)));
        BinaryOperator<String> sample = Preflight.sampleSecrets(manifests);
        assertThat(failures(Preflight.inspect(FakeCluster.repo(), Profile.PROD, manifests, Map.of(), sample))).isEmpty();
        assertThat(failures(Preflight.inspect(FakeCluster.repo(), Profile.PROD, manifests, Map.of(),
                (secret, key) -> secret.endsWith("-sql-slots") ? "[\"only-one\"]" : sample.apply(secret, key))))
                .contains("game-friend: secret game-friend-sql-slots holds 1 passwords for 3 writer slots");
    }

    @Test
    void 镜像必须写死_有发布清单时必须正好是清单上的() {
        assertThat(failures(inspect(Profile.PROD, Map.of(), workload("game-gate", SITE + "game-gate:latest", production())))).contains("is not pinned");
        assertThat(failures(inspect(Profile.PROD, Map.of(), workload("game-gate", production()),
                workload("game-login", SITE + "game-login:v1.2.4-0123456789ab", production())))).contains("more than one version is being deployed");

        String released = SITE + "game-gate@sha256:" + "a".repeat(64);
        assertThat(failures(inspect(Profile.PROD, Map.of("game-gate", released), workload("game-gate", released, production())))).isEmpty();
        assertThat(failures(inspect(Profile.PROD, Map.of("game-gate", released), workload("game-gate", production())))).contains("the release has " + released);
        assertThat(failures(inspect(Profile.PROD, Map.of("game-login", released), workload("game-gate", released, production()))))
                .contains("image game-gate is not part of the release");
    }

    @Test
    void 入口在反向代理后面却没配可信代理() {
        String ingress = "---\nkind: Ingress\nmetadata: {name: gateway}\n";
        assertThat(failures(inspect(Profile.PROD, Map.of(), workload("game-gateway", production()), ingress))).contains("trusted-proxies is empty");
        assertThat(failures(inspect(Profile.PROD, Map.of(), workload("game-gateway", with("GAME_GATEWAY_RATELIMIT_TRUSTEDPROXIES", "10.0.0.0/8")), ingress)))
                .isEmpty();
    }

    @Test
    void 端口撞车和没有服务的清单() {
        String services = """
                ---
                kind: Service
                spec: {ports: [{port: 1, nodePort: 30001}, {port: 2, nodePort: 30001}, {port: 3, nodePort: 80}]}
                """;
        assertThat(failures(inspect(Profile.PROD, Map.of(), workload("game-gate", production()), services)))
                .contains("nodePort 30001: used by more than one Service").contains("nodePort 80: outside 30000-32767");

        assertThatThrownBy(() -> inspect(Profile.PROD, Map.of(), services)).isInstanceOf(OpsFailure.class).hasMessageContaining("no game service");
    }
}
