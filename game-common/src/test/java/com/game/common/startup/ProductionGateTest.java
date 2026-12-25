package com.game.common.startup;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.startup.ProductionGate.Finding;
import com.game.common.token.GateSessionIdentityAuth;
import java.security.KeyPair;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** 生产自检：一份齐全的配置放行，每一种不安全的改动都点名是哪一项，且任何提示都不带取值。 */
class ProductionGateTest {

    private static final KeyPair KEYS = GateSessionIdentityAuth.generateKeyPair();

    /** 各服务都放得进去的一份合格生产配置：每个密钥互不相同，开关全按生产要求。 */
    private static Map<String, String> good() {
        Map<String, String> config = new HashMap<>();
        for (ServiceSecret secret : ServiceSecret.values()) {
            config.put(secret.name(), "unit-test-value-of-" + secret.name().toLowerCase() + "-0123456789");
        }
        config.put("GAME_GATE_IDENTITY_PRIVATE_KEY", GateSessionIdentityAuth.encodePrivateKeyBase64(KEYS.getPrivate()));
        config.put("GAME_GATE_IDENTITY_PUBLIC_KEYS", GateSessionIdentityAuth.encodePublicKeyBase64(KEYS.getPublic()));
        config.put("game.run-mode", "prod");
        config.put("spring.datasource.url", "jdbc:mysql://tidb:4000/game");
        config.put("spring.datasource.username", "game_slot_7");
        config.put("spring.datasource.password", "unit-test-database-password");
        config.put("game.redis.password", "unit-test-redis-password");
        config.put("game.login.mode", "prod");
        config.put("game.login.compliance.anti-addiction.enabled", "true");
        config.put("game.content-guard.require-lexicon", "true");
        config.put("game.gateway.rate-limit.enabled", "true");
        config.put("game.match.spectate.relay-enabled", "true");
        config.put("game.match.mail.enabled", "true");
        config.put("game.team.voice.enabled", "true");
        config.put("management.endpoints.web.exposure.include", "health,prometheus");
        for (String service : List.of("chat", "guild", "login", "match", "scene", "trade")) {
            config.put("game." + service + ".content-guard-enabled", "true");
        }
        for (String key : List.of("game.battle.global-match.enabled", "game.match.global.enabled", "game.match.global.require-ti-db",
                "game.scene.global-match.enabled", "game.friend.require-tidb")) {
            config.put(key, "true");
        }
        for (String key : List.of("game.audit.replication-factor", "game.battle.result.replication-factor", "game.match.kafka.replication-factor")) {
            config.put(key, "3");
        }
        config.put("game.audit.min-in-sync-replicas", "2");
        config.put("game.gm.oidc.issuer", "https://sso.example.com");
        config.put("game.gm.oidc.audience", "game-gm-admin");
        config.put("game.gm.oidc.jwks-url", "https://sso.example.com/jwks.json");
        config.put("game.gm.oidc.role-mapping", "{\"ops\":\"gm_operator\"}");
        return config;
    }

    static TreeSet<String> services() {
        TreeSet<String> services = new TreeSet<>();
        for (ServiceSecret secret : ServiceSecret.values()) {
            services.addAll(secret.services());
        }
        return services;
    }

    private static List<Finding> inspect(String service, Map<String, String> config) {
        return ProductionGate.inspect(service, config::get, Map.of("root", "INFO"));
    }

    private static List<String> refused(String service, Map<String, String> config) {
        return inspect(service, config).stream().filter(Finding::blocking).map(Finding::key).toList();
    }

    @ParameterizedTest
    @MethodSource("services")
    void 配置齐全时每个服务都放行(String service) {
        assertThat(inspect(service, good())).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("services")
    void 每个必须的秘密缺了都点名(String service) {
        for (ServiceSecret secret : ServiceSecret.values()) {
            Map<String, String> config = good();
            if (!secret.requiredBy(service, config::get)) {
                continue;
            }
            config.put(secret.configKey(), "  ");
            assertThat(refused(service, config)).as(service + " " + secret).contains(secret.configKey());
        }
    }

    @ParameterizedTest
    @CsvSource({
            "chat, game.chat.content-guard-enabled", "guild, game.guild.content-guard-enabled", "login, game.login.content-guard-enabled",
            "match, game.match.content-guard-enabled", "scene, game.scene.content-guard-enabled", "trade, game.trade.content-guard-enabled",
            "login, game.login.compliance.anti-addiction.enabled", "content-guard, game.content-guard.require-lexicon",
            "battle, game.battle.global-match.enabled", "match, game.match.global.enabled", "scene, game.scene.global-match.enabled",
            "match, game.match.global.require-ti-db", "friend, game.friend.require-tidb", "match, game.match.mail.enabled"})
    void 必须开着的开关_没写或写成false都拒启(String service, String key) {
        Map<String, String> off = good();
        off.put(key, "false");
        Map<String, String> absent = good();
        absent.remove(key);

        assertThat(refused(service, off)).containsExactly(key);
        assertThat(refused(service, absent)).containsExactly(key);
    }

    /** 这些没写时按安全的一边算，只拦明着写错的。 */
    @ParameterizedTest
    @CsvSource({
            "guild, GLOBAL_MATCH_ENABLED, false", "guild, game.guild.activity.require-tidb, false", "chat, game.chat.require-tidb, false",
            "inbox, game.inbox.require-tidb, false", "mail, game.mail.require-tidb, false", "mall, game.mall.require-tidb, no",
            "rank, game.rank.require-tidb, false", "team, game.team.require-tidb, 0", "scene, game.player-store.require-tidb, false",
            "trade, game.sql-authority.require-tidb, false",
            "gm-admin, game.gm.allow-unapproved, true", "login, game.login.admin-allow-unapproved, true", "mail, game.mail.admin-allow-unapproved, yes",
            "mall, game.mall.admin-allow-unapproved, true", "rank, game.rank.admin-allow-unapproved, on",
            "trade, game.trade.manual-resolution.allow-unapproved, 1", "match, game.match.manual-resolution.allow-unapproved, true",
            "mall, game.mall.mock-payment-enabled, true", "mall, game.mall.allowed-payment-channels, 'wechat_pay, mock_wechat'",
            "mall, game.mall.allowed-payment-channels, devpay", "payment, game.payment.devpay.enabled, true",
            "payment, game.payment.wechat-pay.endpoint, http://127.0.0.1:9000", "payment, game.payment.alipay.gateway, http://127.0.0.1:9000",
            "battle, game.battle.max-connections, 0"})
    void 降级_免批准与测试支付_写了就拒启(String service, String key, String value) {
        Map<String, String> config = good();
        config.put(key, value);

        assertThat(refused(service, config)).containsExactly(key);
    }

    @ParameterizedTest
    @CsvSource({
            "data, game.audit.replication-factor, 2", "data, game.audit.min-in-sync-replicas, 1", "battle, game.battle.result.replication-factor, 1",
            "match, game.match.kafka.replication-factor, three", "gm-admin, game.gm.oidc.issuer, ''", "gm-admin, game.gm.oidc.audience, ''",
            "gm-admin, game.gm.oidc.jwks-url, ''", "gm-admin, game.gm.oidc.role-mapping, ''"})
    void 副本数不够_后台登录没配齐_没写也拒启(String service, String key, String value) {
        Map<String, String> wrong = good();
        wrong.put(key, value);
        Map<String, String> absent = good();
        absent.remove(key);

        assertThat(refused(service, wrong)).containsExactly(key);
        assertThat(refused(service, absent)).containsExactly(key);
    }

    @Test
    void 开了应用内支付却不限制未成年人_拒_小游戏沙箱也拒() {
        Map<String, String> config = good();
        config.put("game.payment.minor-spending-gate", "none");
        config.put("game.payment.wechat-minigame.env", "1");
        assertThat(inspect("payment", config)).as("渠道都没开").isEmpty();

        config.put("game.payment.apple.enabled", "true");
        config.put("game.payment.wechat-minigame.enabled", "true");
        assertThat(refused("payment", config)).containsExactlyInAnyOrder("game.payment.minor-spending-gate", "game.payment.wechat-minigame.env");
        config.put("game.payment.minor-spending-gate", "realname");
        config.put("game.payment.wechat-minigame.env", "0");
        assertThat(inspect("payment", config)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"changeme", "short-secret", "0000000000000000000000000000000000000000", "${GAME_GATE_TOKEN_SECRET:}",
            " unit-test-value-with-leading-space-0123456789"})
    void 太短_样例_重复字符_占位符_带空白的密钥都拒(String value) {
        Map<String, String> config = good();
        config.put("GAME_BATTLE_TOKEN_SECRET", value);

        assertThat(refused("battle", config)).containsExactly("GAME_BATTLE_TOKEN_SECRET");
    }

    @Test
    void 长度按字节算_32字节放行_31字节拒() {
        assertThat(ServiceSecret.GAME_BATTLE_TOKEN_SECRET.weakness("a".repeat(30) + "b")).contains("31 bytes");
        assertThat(ServiceSecret.GAME_BATTLE_TOKEN_SECRET.weakness("a".repeat(31) + "b")).isNull();
        assertThat(ServiceSecret.GAME_BATTLE_TOKEN_SECRET.weakness("玄冥战斗票据密钥测试用")).as("11 个汉字 = 33 字节").isNull();
    }

    @Test
    void 两个信任域用同一个密钥_拒_即使另一个不归本服务用() {
        Map<String, String> config = good();
        config.put("GAME_BATTLE_TOKEN_SECRET", config.get("GAME_GATE_TOKEN_SECRET"));

        assertThat(inspect("battle", config)).singleElement().satisfies(finding -> {
            assertThat(finding.blocking()).isTrue();
            assertThat(finding.message()).contains("same value as GAME_GATE_TOKEN_SECRET");
        });
        config.remove("GAME_GATE_TOKEN_SECRET");
        assertThat(inspect("battle", config)).as("进程看不见的密钥没法比，由部署前检查比").isEmpty();
    }

    @Test
    void 平台发的凭据可以是同一个_一个微信应用既登录又开语音() {
        Map<String, String> config = good();
        config.put("TEAM_VOICE_WECHAT_APP_SECRET", "issued-by-platform");
        config.put("TEAM_VOICE_LIVEKIT_API_SECRET", "issued-by-platform");

        assertThat(inspect("team", config)).isEmpty();
    }

    @Test
    void 会话身份公钥里没有本gate私钥对应的那把_拒() {
        Map<String, String> config = good();
        config.put("GAME_GATE_IDENTITY_PUBLIC_KEYS",
                GateSessionIdentityAuth.encodePublicKeyBase64(GateSessionIdentityAuth.generateKeyPair().getPublic()));

        assertThat(refused("gate", config)).containsExactly("GAME_GATE_IDENTITY_PUBLIC_KEYS");
        config.put("GAME_GATE_IDENTITY_PUBLIC_KEYS", "not-a-key");
        assertThat(refused("chat", config)).containsExactly("GAME_GATE_IDENTITY_PUBLIC_KEYS");
    }

    @ParameterizedTest
    @CsvSource({
            "guild, spring.datasource.username, root", "guild, spring.datasource.username, ''", "login, game.login.mode, dev",
            "gate, GAME_GM_ALLOW_REMOTE, true", "gate, GAME_GM_ALLOW_REMOTE, yes", "gateway, management.endpoints.web.exposure.include, *",
            "chat, management.endpoints.web.exposure.include, 'health,env'"})
    void root账号_开发口令_远程GM_危险端点都拒(String service, String key, String value) {
        Map<String, String> config = good();
        config.put(key, value);

        assertThat(refused(service, config)).containsExactly(key);
    }

    @Test
    void 没有数据库的服务不查库账号() {
        Map<String, String> config = good();
        config.remove("spring.datasource.url");
        config.remove("spring.datasource.username");

        assertThat(inspect("gate", config)).isEmpty();
    }

    @Test
    void 任何logger开到DEBUG都拒() {
        assertThat(ProductionGate.inspect("mail", good()::get, Map.of("com.game", "debug", "root", "INFO")))
                .extracting(Finding::key).containsExactly("logging.level.com.game");
    }

    @Test
    void 只该提醒的不拦() {
        Map<String, String> config = good();
        config.put("game.run-mode", "develop");
        config.put(ClockCheck.MODE_ENV, "warn");
        config.put("game.gateway.rate-limit.enabled", "false");

        assertThat(inspect("gateway", config)).extracting(Finding::blocking).containsExactly(false, false, false);
    }

    @ParameterizedTest
    @MethodSource("services")
    void 提示里不带任何取值(String service) {
        Map<String, String> config = good();
        config.replaceAll((key, value) -> key.startsWith("GAME_") || key.startsWith("M") ? "leak-canary" : value);
        config.put("spring.datasource.password", "leak-canary");
        config.put("game.redis.password", "leak-canary");

        assertThat(inspect(service, config).toString()).doesNotContain("leak-canary");
    }
}
