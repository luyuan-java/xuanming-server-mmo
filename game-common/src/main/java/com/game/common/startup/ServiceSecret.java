package com.game.common.startup;

import com.game.common.token.GateSessionIdentityAuth;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * 各服务读的秘密清单：哪个环境变量、归哪些服务、什么条件下必须有。常量名就是环境变量名，也是 K8s Secret 里的键名。
 *
 * <p>只登记这一处：进程自检 {@link ProductionGate} 与 game-ops 的秘密生成、注入、部署前检查都读它。
 * 新增秘密没登记时 game-ops 的 {@code ServiceSecretUsageTest} 失败。
 *
 * <p>每个常量后面的字符串是「服务[?条件]」（服务名不带 game 前缀）：
 * {@code gate} = 一直要；{@code match?a.b.c} = 配置键 a.b.c 有值且不是 false 才要（{@code a.b.c=x} = 等于 x 才要）；
 * {@code mail?} = 可以不配，不配就是那个入口关着；没有别的服务必须要它时，game-ops 也不替它生成。
 */
public enum ServiceSecret {

    // ---- 本项目自己生成的共享密钥，签发方与验证方同一个值
    GAME_DUBBO_SECRET(Kind.SHARED, "battle", "chat", "content-guard", "friend", "gate", "gateway", "gm-admin", "guild", "inbox", "login",
            "mail", "match", "payment", "rank", "scene-manager", "scene", "team", "trade", "data?game.data.ops.enabled"),
    GAME_GATE_TOKEN_SECRET(Kind.SHARED, "gate", "gateway", "scene-manager", "login?game.login.gate-migration-enabled"),
    GAME_NODE_LINK_SECRET(Kind.SHARED, "gate", "scene"),
    GAME_BATTLE_TOKEN_SECRET(Kind.SHARED, "battle"),
    GAME_SPECTATE_TOKEN_SECRET(Kind.SHARED, "gate", "match?game.match.spectate.relay-enabled"),
    GAME_ASSET_OP_SECRET_GUILD(Kind.SHARED, "scene", "guild?game.guild.asset-op.enabled"),
    GAME_ASSET_OP_SECRET_MAIL(Kind.SHARED, "scene", "mail"),
    GAME_ASSET_OP_SECRET_TRADE(Kind.SHARED, "scene?", "trade?game.trade.commerce.enabled"),
    MMORPG_INTERNAL_SECRET_SCENE(Kind.SHARED, "inbox", "scene", "match"),
    MMORPG_PLAYER_INBOX_SECRET_MATCH(Kind.SHARED, "inbox?", "match"),
    MMORPG_MATCH_INTERNAL_SECRET_GUILD(Kind.SHARED, "match", "guild"),
    MMORPG_MATCH_OUTCOME_SECRET_BATTLE(Kind.SHARED, "match", "battle"),
    MATCH_PROBE_SECRET(Kind.SHARED, "match", "battle"),
    MAIL_PRODUCER_SECRET_ADMIN(Kind.SHARED, "mail?", "gm-admin?game.gm.mail-enabled"),
    MAIL_PRODUCER_SECRET_BATTLE(Kind.SHARED, "mail?", "scene?game.dubbo.mail-url"),
    MAIL_PRODUCER_SECRET_GUILD(Kind.SHARED, "mail?"),
    MAIL_PRODUCER_SECRET_MATCH(Kind.SHARED, "mail?", "match?game.match.mail.enabled"),
    MAIL_PRODUCER_SECRET_RANK(Kind.SHARED, "mail?", "rank"),
    MAIL_PRODUCER_SECRET_TRADE(Kind.SHARED, "mail?"),
    RANK_PRODUCER_SECRET_ADMIN(Kind.SHARED, "rank?", "gm-admin?game.gm.ops.rank-enabled"),
    RANK_PRODUCER_SECRET_BATTLE(Kind.SHARED, "rank?"),
    RANK_PRODUCER_SECRET_GUILD(Kind.SHARED, "rank?"),
    RANK_PRODUCER_SECRET_MATCH(Kind.SHARED, "rank?", "match"),
    GAME_MALL_GATEWAY_SECRET(Kind.SHARED, "mall", "trade?game.trade.mall.enabled"),
    GAME_MALL_DELIVERY_SECRET(Kind.SHARED, "mall?", "trade?game.trade.mall.enabled"),
    GAME_MALL_PAYMENT_SECRET(Kind.SHARED, "mall", "payment"),
    GAME_MALL_ADMIN_SECRET(Kind.SHARED, "mall?", "gm-admin?"),
    GAME_PLAYER_TRADE_SECRET(Kind.SHARED, "trade?game.trade.rmb.enabled", "login?game.login.role-trade.enabled"),
    // 语音开着却没有盐，房间名就猜得出来；同 mmorpg，拒启
    TEAM_VOICE_ROOM_SALT(Kind.SHARED, "team?game.team.voice.enabled"),
    // ---- 管理入口：不配 = 入口关着
    GAME_ADMIN_TOKEN(Kind.SHARED, "data?", "battle?", "match?", "scene?", "trade?", "gm-admin"),
    GAME_GM_ADMIN_SECRET(Kind.SHARED, "gate?", "scene?"),
    GAME_INBOX_ADMIN_TOKEN(Kind.SHARED, "inbox?", "gm-admin?"),
    GAME_GATEWAY_ADMIN_API_KEY(Kind.SHARED, "gateway?"),
    GAME_GATEWAY_ADMIN_MACHINE_KEY(Kind.SHARED, "gateway?"),
    // 通行证后台的回调里要填同一个值
    GAME_GATEWAY_PASSPORT_WEBHOOK_SECRET(Kind.SHARED, "gateway?"),
    GAME_TRADE_MANUAL_SECRET(Kind.SHARED, "trade?game.trade.manual-resolution.enabled", "gm-admin?"),
    MMORPG_MATCH_OPS_SECRET(Kind.SHARED, "match?", "gm-admin?game.gm.match-ops-enabled"),
    MMORPG_MATCH_MANUAL_RESOLUTION_SECRET(Kind.SHARED, "match?game.match.manual-resolution.environment", "gm-admin?"),
    MMORPG_GM_PLAYER_COMMAND_SECRET(Kind.SHARED, "scene?", "gm-admin?game.gm.player-commands-enabled"),
    // ---- gate 会话身份：私钥只给 gate，公钥给每个收客户端消息的服务；公钥没配时那个服务不验身份，所以生产必须有
    GAME_GATE_IDENTITY_PRIVATE_KEY(Kind.GATE_IDENTITY, "gate"),
    GAME_GATE_IDENTITY_PUBLIC_KEYS(Kind.GATE_IDENTITY, "gate", "chat", "friend", "guild", "login", "mail", "match", "payment", "rank", "team",
            "trade"),
    // ---- 数据库与 Redis 口令
    GAME_MYSQL_PASSWORD(Kind.PASSWORD, "chat", "gm-admin", "inbox", "mail", "mall", "payment", "rank", "scene", "team"),
    MMORPG_SQL_PASSWORD(Kind.PASSWORD, "data", "friend", "gateway", "guild", "login", "match", "trade"),
    GAME_REDIS_PASSWORD(Kind.PASSWORD, "battle", "chat", "content-guard", "data", "friend", "gate", "gateway", "gm-admin", "guild", "inbox", "login", "mail",
            "match", "rank", "scene-manager", "scene", "team", "trade"),
    GAME_DATA_CONSISTENCY_PASSWORD(Kind.PASSWORD, "data?game.data.consistency.jdbc-url"),
    GAME_LOGIN_DEV_PASSWORD(Kind.PASSWORD, "login?game.login.mode=dev"),
    // ---- 平台发的，长度与内容由对方定
    GAME_SATOKEN_REDIS_PASSWORD(Kind.ISSUED, "login?"),
    GAME_WECHAT_APP_SECRET(Kind.ISSUED, "login?game.login.auth.wechat.app-id", "content-guard?game.content-guard.platform.wechat-app-id"),
    GAME_WECHAT_MINIGAME_APP_SECRET(Kind.ISSUED, "login?game.login.auth.wechat-minigame.app-id"),
    GAME_DOUYIN_MINIGAME_APP_SECRET(Kind.ISSUED, "login?game.login.auth.douyin-minigame.app-id"),
    GAME_DOUYIN_APP_SECRET(Kind.ISSUED, "content-guard?game.content-guard.platform.douyin-app-id"),
    GAME_APPLE_PRIVATE_KEY_PEM(Kind.ISSUED, "login?game.login.auth.apple.key-id"),
    GAME_PASSPORT_ADMIN_CLIENT_SECRET(Kind.ISSUED, "login?game.login.auth.passport.admin-client-id"),
    NPPA_SECRET_KEY(Kind.ISSUED, "login?game.login.compliance.anti-addiction.enabled"),
    PAYMENT_DEVPAY_SECRET(Kind.ISSUED, "payment?game.payment.devpay.enabled"),
    PAYMENT_WECHATPAY_PRIVATE_KEY(Kind.ISSUED, "payment?game.payment.wechat-pay.enabled"),
    PAYMENT_WECHATPAY_APIV3_KEY(Kind.ISSUED, "payment?game.payment.wechat-pay.enabled"),
    PAYMENT_WECHATPAY_PUBLIC_KEY(Kind.ISSUED, "payment?game.payment.wechat-pay.enabled"),
    PAYMENT_ALIPAY_PRIVATE_KEY(Kind.ISSUED, "payment?game.payment.alipay.enabled"),
    PAYMENT_ALIPAY_PUBLIC_KEY(Kind.ISSUED, "payment?game.payment.alipay.enabled"),
    PAYMENT_WECHAT_MINIGAME_APP_SECRET(Kind.ISSUED, "payment?game.payment.wechat-minigame.enabled"),
    PAYMENT_WECHAT_MINIGAME_APP_KEY(Kind.ISSUED, "payment?game.payment.wechat-minigame.enabled"),
    PAYMENT_WECHAT_MINIGAME_PUSH_TOKEN(Kind.ISSUED, "payment?game.payment.wechat-minigame.enabled"),
    PAYMENT_WECHAT_MINIGAME_ENCODING_AES_KEY(Kind.ISSUED, "payment?"),
    PAYMENT_DOUYIN_PUSH_TOKEN(Kind.ISSUED, "payment?game.payment.douyin-minigame.enabled"),
    PAYMENT_APPLE_PRIVATE_KEY(Kind.ISSUED, "payment?game.payment.apple.enabled"),
    PAYMENT_APPLE_ROOT_CERTIFICATES(Kind.ISSUED, "payment?game.payment.apple.enabled"),
    PAYMENT_GOOGLE_PRIVATE_KEY(Kind.ISSUED, "payment?game.payment.google.enabled"),
    TEAM_VOICE_LIVEKIT_API_KEY(Kind.ISSUED, "team?"),
    TEAM_VOICE_LIVEKIT_API_SECRET(Kind.ISSUED, "team?"),
    TEAM_VOICE_WECHAT_APP_SECRET(Kind.ISSUED, "team?"),
    TEAM_VOICE_DOUYIN_RTC_APP_KEY(Kind.ISSUED, "team?"),
    MMORPG_PVE_LLM_API_KEY(Kind.ISSUED, "battle?");

    public enum Kind {
        /** 自己生成的随机值：每个信任域一个，互不相同。 */
        SHARED(32),
        PASSWORD(12),
        /** Ed25519 会话身份密钥对。 */
        GATE_IDENTITY(0),
        ISSUED(0);

        private final int minBytes;

        Kind(int minBytes) {
            this.minBytes = minBytes;
        }
    }

    /** 没换掉的样例值（同 mmorpg {@code tools/scripts/lib/release_common.ps1}）。 */
    private static final Set<String> PLACEHOLDERS = Set.of(
            "change-me-in-production-use-a-strong-random-key", "change-me-in-production", "change-me", "changeme",
            "placeholder", "todo", "secret", "password", "root", "123456", "apppass123");

    private final Kind kind;
    /** 服务 → 条件；null = 一直要，空串 = 可以不配。 */
    private final Map<String, String> uses = new LinkedHashMap<>();

    ServiceSecret(Kind kind, String... uses) {
        this.kind = kind;
        for (String use : uses) {
            int mark = use.indexOf('?');
            this.uses.put(mark < 0 ? use : use.substring(0, mark), mark < 0 ? null : use.substring(mark + 1));
        }
    }

    public Kind kind() {
        return kind;
    }

    public Set<String> services() {
        return uses.keySet();
    }

    public boolean usedBy(String service) {
        return uses.containsKey(service);
    }

    /** 这个服务可以不配它，不配就是那个入口关着。 */
    public boolean optionalFor(String service) {
        return "".equals(uses.get(service));
    }

    /** 在这份配置下，这个服务是不是必须有它。 */
    public boolean requiredBy(String service, UnaryOperator<String> config) {
        if (!usedBy(service)) {
            return false;
        }
        String condition = uses.get(service);
        if (condition == null) {
            return true;
        }
        if (condition.isEmpty()) {
            return false;
        }
        int eq = condition.indexOf('=');
        String value = config.apply(eq < 0 ? condition : condition.substring(0, eq));
        String actual = value == null ? "" : value.strip();
        return eq < 0 ? !actual.isEmpty() && !actual.equalsIgnoreCase("false") : actual.equalsIgnoreCase(condition.substring(eq + 1));
    }

    /** 进程里实际生效的配置键：库与 Redis 口令经 Spring 配置键注入（部署可以改用别的变量名），其余直接读同名环境变量。 */
    public String configKey() {
        return switch (this) {
            case GAME_MYSQL_PASSWORD, MMORPG_SQL_PASSWORD -> "spring.datasource.password";
            case GAME_REDIS_PASSWORD -> "game.redis.password";
            default -> name();
        };
    }

    /** 这个取值不能用的原因（英文，不带取值）；可以用返回 null。 */
    public String weakness(String value) {
        String trimmed = value == null ? "" : value.strip();
        if (trimmed.isEmpty()) {
            return "missing";
        }
        if (PLACEHOLDERS.contains(trimmed.toLowerCase(Locale.ROOT))) {
            return "still a sample value";
        }
        // 经 Spring 读到的值会再解析一遍占位符与表达式
        if (trimmed.contains("${") || trimmed.contains("#{")) {
            return "contains a Spring placeholder or expression";
        }
        if (kind == Kind.SHARED && trimmed.length() != value.length()) {
            return "has leading or trailing whitespace, which some readers trim and others keep";
        }
        int bytes = trimmed.getBytes(StandardCharsets.UTF_8).length;
        if (bytes < kind.minBytes) {
            return "only " + bytes + " bytes, needs at least " + kind.minBytes;
        }
        if (kind.minBytes > 0 && trimmed.chars().distinct().count() == 1) {
            return "one character repeated";
        }
        return kind == Kind.GATE_IDENTITY ? keyProblem(trimmed) : null;
    }

    private String keyProblem(String key) {
        try {
            if (this == GAME_GATE_IDENTITY_PRIVATE_KEY) {
                GateSessionIdentityAuth.forSigner(key, null);
            } else {
                GateSessionIdentityAuth.forVerifier(key);
            }
            return null;
        } catch (RuntimeException e) {
            return "not a valid Ed25519 key"; // 原异常可能带着密钥片段，不往外传
        }
    }
}
