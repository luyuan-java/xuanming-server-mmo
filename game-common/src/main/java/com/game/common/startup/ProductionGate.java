package com.game.common.startup;

import com.game.common.RunMode;
import com.game.common.token.GateSessionIdentityAuth;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

/**
 * 生产配置自检：生产模式下不安全的配置一律不让进程起来（在任何端口打开之前）。
 *
 * <p>纯函数，进程启动与 game-ops 部署前检查用同一份规则：前者喂真正的配置，后者喂渲染出来的容器环境变量 + 该服务的 application.yaml。
 * 各服务的配置类自己也有「生产模式拒启」的判断，留作最后一道；凡是从配置里看得出来的都在这里再登记一遍，不然要等 Pod 起来崩了才知道。
 * 漏登记由 game-ops 的 {@code ServiceSecretUsageTest} 查。
 */
public final class ProductionGate {

    /**
     * 一条不合格项。
     *
     * @param blocking 生产模式下是否拒启；false = 只提醒
     * @param key      环境变量名或配置键
     * @param message  原因（英文），不带取值
     */
    public record Finding(boolean blocking, String key, String message) {

        @Override
        public String toString() {
            return key + ": " + message;
        }
    }

    /** 允许暴露的 actuator 端点：其余的能读配置与堆、改日志级别或关进程。 */
    private static final Set<String> SAFE_ENDPOINTS = Set.of("health", "info", "prometheus");
    private static final Set<String> VERBOSE_LEVELS = Set.of("debug", "trace");

    /**
     * 生产必须是这个取值的开关。
     *
     * @param service 哪个服务的；空串 = 公共模块里的键，每个服务都看
     * @param wanted  生产要的取值
     * @param absent  没配时服务按什么算
     */
    private record Switch(String service, String key, boolean wanted, boolean absent, String consequence) {
    }

    private static final String UNCHECKED_TEXT = "player text would go out unchecked";
    private static final String GLOBAL_MATCH = "battles would have no shared record to settle against";
    private static final String STRONG_READS = "without TiDB strong reads the service can act on stale data";
    private static final String UNAPPROVED = "admin commands would run without a second person approving them";
    private static final String TEST_MONEY = "orders could be paid with test money";

    private static final List<Switch> SWITCHES = List.of(
            // 过审红线：会收玩家文字的服务都要过内容审核；词库与防沉迷必须开
            new Switch("chat", "game.chat.content-guard-enabled", true, false, UNCHECKED_TEXT),
            new Switch("guild", "game.guild.content-guard-enabled", true, false, UNCHECKED_TEXT),
            new Switch("login", "game.login.content-guard-enabled", true, false, UNCHECKED_TEXT),
            new Switch("match", "game.match.content-guard-enabled", true, false, UNCHECKED_TEXT),
            new Switch("scene", "game.scene.content-guard-enabled", true, false, UNCHECKED_TEXT),
            new Switch("trade", "game.trade.content-guard-enabled", true, false, UNCHECKED_TEXT),
            new Switch("content-guard", "game.content-guard.require-lexicon", true, false, "text would be checked without a word list"),
            new Switch("login", "game.login.compliance.anti-addiction.enabled", true, false, "minors would not be limited"),
            // 赛事奖励里的物品与货币只经邮件发，没有别的出路
            new Switch("match", "game.match.mail.enabled", true, false, "tournament rewards that carry items or currency could never be claimed"),
            // 生产的局都由数据库里的终局裁决，四个服务要一起开
            new Switch("battle", "game.battle.global-match.enabled", true, false, GLOBAL_MATCH),
            new Switch("match", "game.match.global.enabled", true, false, GLOBAL_MATCH),
            new Switch("scene", "game.scene.global-match.enabled", true, false, GLOBAL_MATCH),
            new Switch("guild", "GLOBAL_MATCH_ENABLED", true, true, GLOBAL_MATCH),
            new Switch("match", "game.match.global.require-ti-db", true, false, STRONG_READS),
            new Switch("friend", "game.friend.require-tidb", true, false, STRONG_READS),
            new Switch("chat", "game.chat.require-tidb", true, true, STRONG_READS),
            new Switch("guild", "game.guild.activity.require-tidb", true, true, STRONG_READS),
            new Switch("inbox", "game.inbox.require-tidb", true, true, STRONG_READS),
            new Switch("mail", "game.mail.require-tidb", true, true, STRONG_READS),
            new Switch("mall", "game.mall.require-tidb", true, true, STRONG_READS),
            new Switch("rank", "game.rank.require-tidb", true, true, STRONG_READS),
            new Switch("team", "game.team.require-tidb", true, true, STRONG_READS),
            new Switch("", "game.player-store.require-tidb", true, true, STRONG_READS),
            new Switch("", "game.sql-authority.require-tidb", true, true, STRONG_READS),
            new Switch("gm-admin", "game.gm.allow-unapproved", false, false, UNAPPROVED),
            new Switch("login", "game.login.admin-allow-unapproved", false, false, UNAPPROVED),
            new Switch("mail", "game.mail.admin-allow-unapproved", false, false, UNAPPROVED),
            new Switch("mall", "game.mall.admin-allow-unapproved", false, false, UNAPPROVED),
            new Switch("match", "game.match.manual-resolution.allow-unapproved", false, false, UNAPPROVED),
            new Switch("rank", "game.rank.admin-allow-unapproved", false, false, UNAPPROVED),
            new Switch("trade", "game.trade.manual-resolution.allow-unapproved", false, false, UNAPPROVED),
            new Switch("", "GAME_GM_ALLOW_REMOTE", false, false, "GM shutdown could be called from other machines"),
            new Switch("mall", "game.mall.mock-payment-enabled", false, false, TEST_MONEY),
            new Switch("payment", "game.payment.devpay.enabled", false, false, TEST_MONEY));

    private final String service;
    private final UnaryOperator<String> config;
    private final List<Finding> findings = new ArrayList<>();

    private ProductionGate(String service, UnaryOperator<String> config) {
        this.service = service;
        this.config = config;
    }

    /**
     * @param service   服务名，不带 game 前缀（同 {@link ServiceSecret}）
     * @param config    取最终生效的配置：配置键与环境变量名都按键取，没有就返回 null
     * @param logLevels {@code logging.level} 下的全部条目
     */
    public static List<Finding> inspect(String service, UnaryOperator<String> config, Map<String, String> logLevels) {
        ProductionGate gate = new ProductionGate(service, config);
        gate.runMode();
        gate.secrets();
        gate.accounts();
        gate.switches();
        gate.values();
        gate.exposure(logLevels);
        return List.copyOf(gate.findings);
    }

    private void runMode() {
        if (!RunMode.isRecognized(config.apply("game.run-mode"))) {
            warn("game.run-mode", "unrecognized value, treated as prod");
        }
        if ("warn".equals(config.apply(ClockCheck.MODE_ENV))) {
            warn(ClockCheck.MODE_ENV, "a wrong node clock no longer stops the process");
        }
    }

    private void secrets() {
        Map<ServiceSecret, String> visible = new EnumMap<>(ServiceSecret.class);
        for (ServiceSecret secret : ServiceSecret.values()) {
            boolean used = secret.usedBy(service);
            if (!used && secret.kind() != ServiceSecret.Kind.SHARED) {
                continue;
            }
            String key = used ? secret.configKey() : secret.name();
            String value = config.apply(key);
            if (value == null || value.isBlank()) {
                if (secret.requiredBy(service, config)) {
                    fail(key, "missing");
                }
                continue;
            }
            String weakness = used ? secret.weakness(value) : null;
            if (weakness != null) {
                fail(key, weakness);
            }
            // 本服务用不着、但环境里看得见的共享密钥也参与比较：一个值跨两个信任域，任一边泄漏两边都失守
            visible.forEach((other, otherValue) -> {
                if (otherValue.equals(value.strip()) && !bothIssued(secret, other)) {
                    fail(key, "same value as " + (other.usedBy(service) ? other.configKey() : other.name())
                            + "; every trust domain needs its own secret");
                }
            });
            visible.put(secret, value.strip());
        }
        String privateKey = visible.get(ServiceSecret.GAME_GATE_IDENTITY_PRIVATE_KEY);
        String publicKeys = visible.get(ServiceSecret.GAME_GATE_IDENTITY_PUBLIC_KEYS);
        if (privateKey != null && publicKeys != null && !isPair(privateKey, publicKeys)) {
            fail(ServiceSecret.GAME_GATE_IDENTITY_PUBLIC_KEYS.name(), "does not contain the public key of "
                    + ServiceSecret.GAME_GATE_IDENTITY_PRIVATE_KEY.name());
        }
    }

    /** 平台发的凭据可以是同一个（同一个微信应用既登录又开语音）。 */
    private static boolean bothIssued(ServiceSecret a, ServiceSecret b) {
        return a.kind() == ServiceSecret.Kind.ISSUED && b.kind() == ServiceSecret.Kind.ISSUED;
    }

    private static boolean isPair(String privateKey, String publicKeys) {
        try {
            GateSessionIdentityAuth.forSigner(privateKey, publicKeys);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void accounts() {
        if (!text("spring.datasource.url").isEmpty()) {
            String user = text("spring.datasource.username");
            if (user.isEmpty() || user.equalsIgnoreCase("root")) {
                fail("spring.datasource.username", "must be the service's own account, not empty or root");
            }
        }
        if (service.equals("login") && !text("game.login.mode").equalsIgnoreCase("prod")) {
            fail("game.login.mode", "must be prod; dev accepts the shared development password");
        }
        if (service.equals("gateway") && !on("game.gateway.rate-limit.enabled", false)) {
            warn("game.gateway.rate-limit.enabled", "login and gate assignment are not rate limited");
        }
    }

    private void switches() {
        for (Switch rule : SWITCHES) {
            if ((rule.service().isEmpty() || rule.service().equals(service)) && on(rule.key(), rule.absent()) != rule.wanted()) {
                fail(rule.key(), "must be " + rule.wanted() + "; " + rule.consequence());
            }
        }
    }

    /** 与 Spring 的布尔转换同一套写法：只认 true 的话，写成 yes 的危险开关会漏过去。 */
    private boolean on(String key, boolean absent) {
        String value = text(key).toLowerCase(Locale.ROOT);
        return value.isEmpty() ? absent : Set.of("true", "on", "yes", "1").contains(value);
    }

    /** 不是开关的生产要求。 */
    private void values() {
        switch (service) {
            case "data" -> {
                atLeast("game.audit.replication-factor", 3);
                atLeast("game.audit.min-in-sync-replicas", 2);
            }
            case "match" -> atLeast("game.match.kafka.replication-factor", 3);
            case "battle" -> {
                atLeast("game.battle.result.replication-factor", 3);
                if (text("game.battle.max-connections").equals("0")) {
                    fail("game.battle.max-connections", "must not be 0; set the number of players this node was sized for");
                }
            }
            case "gm-admin" -> {
                for (String key : List.of("game.gm.oidc.issuer", "game.gm.oidc.audience", "game.gm.oidc.jwks-url", "game.gm.oidc.role-mapping")) {
                    if (text(key).isEmpty()) {
                        fail(key, "missing; in prod operators can only sign in through the identity provider");
                    }
                }
            }
            case "mall" -> {
                for (String channel : text("game.mall.allowed-payment-channels").split(",")) {
                    if (channel.strip().equals("devpay") || channel.strip().startsWith("mock")) {
                        fail("game.mall.allowed-payment-channels", "lists a test channel; " + TEST_MONEY);
                        break;
                    }
                }
            }
            case "payment" -> payment();
            default -> { }
        }
    }

    /** 审计流水与对局结果都要三副本、至少两个同步：掉一台 broker 不丢数据，也不停写。 */
    private void atLeast(String key, int minimum) {
        String value = text(key);
        if (!value.matches("[0-9]{1,4}") || Integer.parseInt(value) < minimum) {
            fail(key, "must be at least " + minimum + "; losing one broker would lose records");
        }
    }

    private void payment() {
        for (String key : List.of("game.payment.wechat-pay.endpoint", "game.payment.alipay.gateway")) {
            if (!text(key).isEmpty()) {
                fail(key, "must be empty; it points the channel at a test gateway");
            }
        }
        if (on("game.payment.wechat-minigame.enabled", false) && text("game.payment.wechat-minigame.env").equals("1")) {
            fail("game.payment.wechat-minigame.env", "must not be 1, that is the sandbox; " + TEST_MONEY);
        }
        String minors = text("game.payment.minor-spending-gate");
        if ((minors.isEmpty() || minors.equals("none")) && Stream.of("wechat-pay", "alipay", "apple", "google")
                .anyMatch(channel -> on("game.payment." + channel + ".enabled", false))) {
            fail("game.payment.minor-spending-gate", "must be realname or overseas while an app channel is on; minors could spend without a limit");
        }
    }

    private void exposure(Map<String, String> logLevels) {
        logLevels.forEach((logger, level) -> {
            if (VERBOSE_LEVELS.contains(level.strip().toLowerCase(Locale.ROOT))) {
                fail("logging.level." + logger, "DEBUG and TRACE print request and SQL details");
            }
        });
        for (String endpoint : text("management.endpoints.web.exposure.include").split(",")) {
            String id = endpoint.strip();
            if (!id.isEmpty() && !SAFE_ENDPOINTS.contains(id)) {
                fail("management.endpoints.web.exposure.include", "exposes the " + id + " endpoint; only health, info and prometheus are allowed");
            }
        }
    }

    private String text(String key) {
        String value = config.apply(key);
        return value == null ? "" : value.strip();
    }

    private void fail(String key, String message) {
        findings.add(new Finding(true, key, message));
    }

    private void warn(String key, String message) {
        findings.add(new Finding(false, key, message));
    }
}
