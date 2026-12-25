package com.game.gm;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.game.api.DubboGroups;
import com.game.api.LoginAdminService;
import com.game.api.MailAdminService;
import com.game.api.MatchInternalService;
import com.game.api.RankAdminService;
import com.game.api.SceneGmCommandService;
import com.game.api.proto.SceneNodeInfo;
import com.game.api.rpc.NodeRpcClients;
import com.game.common.player.PlayerHomeZones;
import com.game.common.player.PlayerProfiles;
import com.game.common.token.GmPlayerCommandAuth;
import com.game.discovery.NodeDirectory;
import com.game.discovery.NodeTypes;
import com.game.discovery.RedisKeys;
import com.game.discovery.location.PlayerLocationDirectory;
import com.game.discovery.presence.PlayerPresenceDirectory;
import com.game.pbmysql.SchemaMigration;
import com.game.pbmysql.SchemaScript;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.spring.ReferenceBean;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/** {@code game-gm-admin} 核心业务装配（不强依赖 Dubbo 启动，测试可注入替身 {@link GmGamePort}）。 */
@Configuration(proxyBeanMethods = false)
public class GmAdminConfiguration {

    /** GM 账本两张表：发布步骤 {@code --migrate} 与启动核对用同一份。 */
    static final SchemaScript TABLES = new SchemaScript("/db/gm-schema.sql");

    /** 与 game-mail {@code MailConfiguration.signatures()} 角色 {@code admin} 统一的标准环境变量名。 */
    public static final String CANONICAL_MAIL_ADMIN_SECRET_ENV = "MAIL_PRODUCER_SECRET_ADMIN";
    /** 兼容历史部署的旧变量名；当 {@link #CANONICAL_MAIL_ADMIN_SECRET_ENV} 未设置时回退读取。 */
    public static final String MAIL_ADMIN_SECRET_ENV = "MMORPG_MAIL_ADMIN_SECRET";
    /** 以下四个与对应下游用同一个值；没配就是那条运维通道关着。 */
    static final String MALL_ADMIN_SECRET_ENV = "GAME_MALL_ADMIN_SECRET";
    static final String INBOX_ADMIN_TOKEN_ENV = "GAME_INBOX_ADMIN_TOKEN";
    static final String TRADE_MANUAL_SECRET_ENV = "GAME_TRADE_MANUAL_SECRET";
    static final String RANK_ADMIN_SECRET_ENV = "RANK_PRODUCER_SECRET_ADMIN";
    private static final Duration JWKS_TIMEOUT = Duration.ofSeconds(5);

    @Bean
    public GmHttp gmHttp(GmAdminProperties properties) {
        return new GmHttp(properties);
    }

    @Bean
    @ConditionalOnMissingBean
    public GmAdminAuth gmAdminAuth(
            GmAdminProperties properties, ObjectMapper mapper, GmHttp http,
            @org.springframework.beans.factory.annotation.Value("${game.run-mode:prod}") String runModeRaw) {
        // 生产模式禁用静态口令表，仅认外部 OIDC 身份提供方 JWT
        boolean allowStatic = com.game.common.RunMode.parse(runModeRaw) != com.game.common.RunMode.PROD;
        boolean oidcConfigured = !properties.oidc().issuer().isEmpty();
        if (!allowStatic && !oidcConfigured) {
            throw new IllegalStateException("game.gm.oidc.* is required in production: local operator tokens are refused there, "
                    + "so nobody could log in");
        }
        return new GmAdminAuth(properties.operators(), oidcConfigured ? oidcVerifier(properties.oidc(), mapper, http) : null, allowStatic);
    }

    private static OidcJwtVerifier oidcVerifier(GmAdminProperties.Oidc oidc, ObjectMapper mapper, GmHttp http) {
        // 验签公钥只收 HTTPS（或本机回环），不受内网明文开关影响
        HttpRequest jwks = HttpRequest.newBuilder(URI.create(GmHttp.base("oidc.jwks-url", oidc.jwksUrl(), false))).GET().build();
        OidcKeySource keys = new OidcKeySource(mapper, () -> {
            GmHttp.Reply reply = http.send(jwks, JWKS_TIMEOUT);
            if (reply.status() != 200) {
                throw new IOException("JWKS endpoint answered HTTP " + reply.status());
            }
            return reply.body();
        }, System::nanoTime);
        return new OidcJwtVerifier(mapper, oidc.issuer(), oidc.audience(), keys::find,
                groupPermissions(mapper, oidc.roleMapping()), Clock.systemUTC());
    }

    /** 分组 → 标准角色的映射展开成分组 → 权限。写错角色名就拒启，不然那一组人登录之后什么都做不了。 */
    static Map<String, Set<String>> groupPermissions(ObjectMapper mapper, String roleMapping) {
        Map<String, Set<String>> result = new HashMap<>();
        try {
            if (mapper.readTree(roleMapping) instanceof ObjectNode mapping) {
                mapping.fields().forEachRemaining(entry -> {
                    Set<String> permissions = GmAdminAuth.ROLES.get(entry.getValue().asText());
                    if (permissions == null) {
                        throw new IllegalArgumentException("game.gm.oidc.role-mapping has an unknown role for group " + entry.getKey());
                    }
                    result.put(entry.getKey(), permissions);
                });
            }
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("game.gm.oidc.role-mapping is not valid JSON", e);
        }
        if (result.isEmpty()) {
            throw new IllegalArgumentException("game.gm.oidc.role-mapping must map at least one group, for example {\"ops-team\":\"gm_operator\"}");
        }
        return result;
    }

    @Bean
    GmOpsDownstream gmOpsDownstream(ObjectMapper mapper, GmHttp http, GmAdminProperties properties,
                                    ObjectProvider<LoginAdminService> loginAdmin, ObjectProvider<RankAdminService> rankAdmin,
                                    ObjectProvider<MatchInternalService> matchInternal) {
        // 商城与交易按密钥原文签名，两边都不去空白；收件箱口令要放进请求头
        return new GmOpsDownstream(mapper, http, properties, new GmOpsDownstream.Secrets(
                rawEnv(MALL_ADMIN_SECRET_ENV), env(INBOX_ADMIN_TOKEN_ENV), rawEnv(TRADE_MANUAL_SECRET_ENV), env(RANK_ADMIN_SECRET_ENV),
                env(MatchInternalService.STRANDED_SECRET_ENV)),
                loginAdmin.getIfAvailable(), rankAdmin.getIfAvailable(), matchInternal.getIfAvailable());
    }

    @Bean
    @ConditionalOnMissingBean
    public GmCommandJournal gmCommandJournal(
            JdbcTemplate jdbc, ObjectMapper mapper,
            PlatformTransactionManager txManager,
            @org.springframework.beans.factory.annotation.Value("${game.run-mode:prod}") String runModeRaw,
            @org.springframework.beans.factory.annotation.Value("${game.gm.allow-unapproved:false}") boolean allowUnapproved) {
        com.game.common.RunMode mode = com.game.common.RunMode.parse(runModeRaw);
        com.game.common.admin.DualControlValidator.assertProductionPolicy(mode, allowUnapproved);
        SchemaMigration.verify("game-gm-admin", jdbc.getDataSource(), List.of(), TABLES);
        boolean requireDualControl = mode == com.game.common.RunMode.PROD || !allowUnapproved;
        return new GmCommandJournal(jdbc, mapper, txManager).withDualControlRequired(requireDualControl);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(name = "game.gm.redis-enabled", havingValue = "true", matchIfMissing = true)
    public PlayerPresenceDirectory gmPlayerPresenceDirectory(ObjectProvider<RedissonClient> redisProvider,
                                                             ObjectProvider<RedisKeys> keysProvider) {
        RedissonClient redis = redisProvider.getIfAvailable();
        RedisKeys keys = keysProvider.getIfAvailable();
        return (redis != null && keys != null) ? new PlayerPresenceDirectory(redis, keys) : null;
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(name = "game.gm.redis-enabled", havingValue = "true", matchIfMissing = true)
    public PlayerLocationDirectory gmPlayerLocationDirectory(ObjectProvider<RedissonClient> redisProvider,
                                                             ObjectProvider<RedisKeys> keysProvider) {
        RedissonClient redis = redisProvider.getIfAvailable();
        RedisKeys keys = keysProvider.getIfAvailable();
        return (redis != null && keys != null) ? new PlayerLocationDirectory(redis, keys) : null;
    }

    /** 发邮件。 */
    @Bean
    @ConditionalOnProperty(name = "game.gm.mail-enabled", havingValue = "true")
    @DubboReference(group = DubboGroups.MAIL, url = "${game.dubbo.mail-url:}", check = false, timeout = 5000, retries = 0,
            parameters = {org.apache.dubbo.remoting.Constants.HEARTBEAT_KEY, com.game.api.rpc.DubboReconnectParameters.HEARTBEAT_MS,
                    org.apache.dubbo.remoting.Constants.LEAST_RECONNECT_DURATION_KEY, com.game.api.rpc.DubboReconnectParameters.LEAST_RECONNECT_MS})
    public ReferenceBean<MailAdminService> mailAdminService() {
        return new ReferenceBean<>();
    }

    /** 审核战斗剧本，处置滞留成局。 */
    @Bean
    @ConditionalOnProperty(name = "game.gm.match-ops-enabled", havingValue = "true")
    @DubboReference(group = DubboGroups.MATCH, url = "${game.dubbo.match-url:}", check = false, timeout = 5000, retries = 0,
            parameters = {org.apache.dubbo.remoting.Constants.HEARTBEAT_KEY, com.game.api.rpc.DubboReconnectParameters.HEARTBEAT_MS,
                    org.apache.dubbo.remoting.Constants.LEAST_RECONNECT_DURATION_KEY, com.game.api.rpc.DubboReconnectParameters.LEAST_RECONNECT_MS})
    public ReferenceBean<MatchInternalService> matchInternalService() {
        return new ReferenceBean<>();
    }

    /** 客服代办注销、重置实名。 */
    @Bean
    @ConditionalOnProperty(name = "game.gm.ops.account-enabled", havingValue = "true")
    @DubboReference(group = DubboGroups.LOGIN, url = "${game.dubbo.login-url:}", check = false, timeout = 5000, retries = 0,
            parameters = {org.apache.dubbo.remoting.Constants.HEARTBEAT_KEY, com.game.api.rpc.DubboReconnectParameters.HEARTBEAT_MS,
                    org.apache.dubbo.remoting.Constants.LEAST_RECONNECT_DURATION_KEY, com.game.api.rpc.DubboReconnectParameters.LEAST_RECONNECT_MS})
    public ReferenceBean<LoginAdminService> loginAdminService() {
        return new ReferenceBean<>();
    }

    /** 删一条榜单成绩。 */
    @Bean
    @ConditionalOnProperty(name = "game.gm.ops.rank-enabled", havingValue = "true")
    @DubboReference(group = DubboGroups.RANK, url = "${game.dubbo.rank-url:}", check = false, timeout = 5000, retries = 0,
            parameters = {org.apache.dubbo.remoting.Constants.HEARTBEAT_KEY, com.game.api.rpc.DubboReconnectParameters.HEARTBEAT_MS,
                    org.apache.dubbo.remoting.Constants.LEAST_RECONNECT_DURATION_KEY, com.game.api.rpc.DubboReconnectParameters.LEAST_RECONNECT_MS})
    public ReferenceBean<RankAdminService> rankAdminService() {
        return new ReferenceBean<>();
    }

    @Bean
    @ConditionalOnProperty(name = "game.gm.player-commands-enabled", havingValue = "true")
    public NodeDirectory<SceneNodeInfo> gmSceneDirectory(RedissonClient redis, RedisKeys keys) {
        return new NodeDirectory<>(redis, keys, NodeTypes.SCENE, SceneNodeInfo.parser());
    }

    /** 在线玩家命令直连玩家所在的场景节点。 */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "game.gm.player-commands-enabled", havingValue = "true")
    public NodeRpcClients<SceneGmCommandService> gmSceneClients(GmAdminProperties properties) {
        return new NodeRpcClients<>("gm-admin-scene", SceneGmCommandService.class, DubboGroups.SCENE_GM,
                Duration.ofMillis(properties.callBudgetMs()), "gm-scene-connect");
    }

    @Bean
    @ConditionalOnMissingBean
    public GmGamePort gmGamePort(ObjectMapper mapper,
                                 GmAdminProperties properties,
                                 ObjectProvider<DataSource> dataSource,
                                 ObjectProvider<PlayerPresenceDirectory> presence,
                                 ObjectProvider<PlayerLocationDirectory> locations,
                                 ObjectProvider<MailAdminService> mailAdmin,
                                 ObjectProvider<MatchInternalService> matchInternal,
                                 ObjectProvider<NodeDirectory<SceneNodeInfo>> scenes,
                                 ObjectProvider<NodeRpcClients<SceneGmCommandService>> sceneClients) {
        DataSource ds = dataSource.getIfAvailable();
        PlayerProfiles profiles = ds == null ? null : new PlayerProfiles(maxWait -> ds.getConnection(), 3);
        PlayerHomeZones homeZones = ds == null ? null : new PlayerHomeZones(ds, Duration.ofMillis(1500));
        String mailSecret = Boolean.TRUE.equals(properties.mailEnabled())
                ? resolveMailAdminSecret(System::getenv) : "";
        String matchOpsSecret = Boolean.TRUE.equals(properties.matchOpsEnabled()) ? env(MatchInternalService.OPS_SECRET_ENV) : "";
        String playerCmdSecret = Boolean.TRUE.equals(properties.playerCommandsEnabled()) ? env(GmPlayerCommandAuth.SECRET_ENV) : "";
        NodeRpcClients<SceneGmCommandService> clients = sceneClients.getIfAvailable();
        return new DubboGmGamePort(
                mapper, profiles, homeZones,
                presence.getIfAvailable(), locations.getIfAvailable(),
                mailAdmin.getIfAvailable(), mailSecret,
                matchInternal.getIfAvailable(), matchOpsSecret,
                scenes.getIfAvailable(),
                clients == null ? null : (scene, timeout, signed) -> clients.call(scene, timeout, service -> service.execute(signed)), playerCmdSecret,
                properties.callBudgetMs());
    }

    static String resolveMailAdminSecret(java.util.function.Function<String, String> lookup) {
        String canonical = lookup.apply(CANONICAL_MAIL_ADMIN_SECRET_ENV);
        if (canonical != null && !canonical.isBlank()) {
            return canonical.strip();
        }
        String legacy = lookup.apply(MAIL_ADMIN_SECRET_ENV);
        return legacy == null ? "" : legacy.strip();
    }

    private static String env(String name) {
        return rawEnv(name).strip();
    }

    private static String rawEnv(String name) {
        String v = System.getenv(name);
        return v == null ? "" : v;
    }
}
