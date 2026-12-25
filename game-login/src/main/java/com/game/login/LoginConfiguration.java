package com.game.login;

import com.game.api.ContentGuardService;
import com.game.api.DubboGroups;
import com.game.api.FriendInternalService;
import com.game.api.GuildInternalService;
import com.game.api.MailAdminService;
import com.game.api.MatchInternalService;
import com.game.api.PlayerInboxService;
import com.game.api.SceneDirectoryService;
import com.game.api.SceneHostedPlacementService;
import com.game.api.TeamInternalService;
import com.game.api.TradeInternalService;
import com.game.api.proto.SceneNodeInfo;
import com.game.api.rpc.NodeRpcClients;
import com.game.common.compliance.AntiAddictionRules;
import com.game.common.id.Snowflake;
import com.game.common.token.DubboCallAuth;
import com.game.common.token.GateTokenIssuer;
import com.game.common.token.GateTokens;
import com.game.contract.MessageIdRegistry;
import com.game.discovery.NodeDirectory;
import com.game.discovery.NodeIdLease;
import com.game.discovery.NodeTypes;
import com.game.discovery.RedisKeys;
import com.game.discovery.RedisProperties;
import com.game.discovery.drain.GateDrainMarks;
import com.game.discovery.gate.RedisGateSource;
import com.game.discovery.location.PlayerLocationDirectory;
import com.game.discovery.presence.HostedRoles;
import com.game.discovery.presence.PlayerPresenceDirectory;
import com.game.discovery.presence.PlayerPushes;
import com.game.discovery.zone.MergedZoneCache;
import com.game.login.account.AccountLogin;
import com.game.login.auth.AppleRevokerClient;
import com.game.login.auth.DevPasswordRule;
import com.game.login.auth.DouyinMinigameProvider;
import com.game.login.auth.ExternalAuthProviders;
import com.game.login.auth.IdTokenProvider;
import com.game.login.auth.IdTokenReplayGuard;
import com.game.login.auth.NeteaseProvider;
import com.game.login.auth.PassportAdminClient;
import com.game.login.auth.PassportProvider;
import com.game.login.auth.PassportSessionEnforcer;
import com.game.login.auth.PasswordAuthenticator;
import com.game.login.auth.ProductionPasswordAuthenticator;
import com.game.login.auth.PasswordFailureQuota;
import com.game.login.auth.RedisPasswordFailureQuota;
import com.game.login.auth.OAuthPolicy;
import com.game.login.auth.QqProvider;
import com.game.login.auth.WeChatMinigameProvider;
import com.game.login.auth.WeChatProvider;
import com.game.login.auth.LoginAuthenticator;
import com.game.login.character.CharacterRules;
import com.game.login.character.PlayerIdGenerator;
import com.game.login.character.TableCharacterRules;
import com.game.login.compliance.AccountDeletionService;
import com.game.login.compliance.AntiAddictionGate;
import com.game.login.compliance.ComplianceProperties;
import com.game.login.compliance.CraftProxyStallPurge;
import com.game.login.compliance.NppaClient;
import com.game.login.compliance.NppaLedger;
import com.game.login.compliance.NppaQuota;
import com.game.login.compliance.NppaRedisKeys;
import com.game.login.compliance.NppaReporter;
import com.game.login.compliance.RealNameService;
import com.game.player.store.RoleDeletionPrecheck;
import com.game.login.dispatch.ClientMessageDispatcher;
import com.game.login.dispatch.ClientMessageHandler;
import com.game.login.dispatch.InFlightKeys;
import com.game.login.dispatch.LoginWorkerPool;
import com.game.login.handler.CreatePlayerHandler;
import com.game.login.handler.DisconnectHandler;
import com.game.login.handler.EnterGameHandler;
import com.game.login.handler.GateMigrationHandler;
import com.game.login.handler.LeaveGameHandler;
import com.game.login.handler.LoginHandler;
import com.game.login.handler.RefreshTokenHandler;
import com.game.login.hosted.HostedHomingReconciler;
import com.game.login.metrics.LoginMetrics;
import com.game.login.ownership.OwnerTakeovers;
import com.game.login.ownership.RedisOwnerTakeovers;
import com.game.login.session.LoginDevices;
import com.game.login.session.RedisLoginDevices;
import com.game.login.token.LoginTokens;
import com.game.login.token.RedisLoginTokens;
import com.game.player.store.PlayerStore;
import com.game.proto.content_guard.CheckTextRequest;
import com.game.proto.content_guard.TextScene;
import com.game.proto.rolefence.PurgeRemovedRoleRequest;
import com.game.proto.rolefence.RoleFenceState;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.apache.dubbo.config.annotation.DubboReference;
import org.redisson.api.RedissonClient;
import org.redisson.config.ConstantDelay;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.LivenessState;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * game-login 的装配。所有依赖显式经构造参数传入业务类；这里是唯一读配置、碰全局单例（配表）与外部系统的地方。
 */
@Configuration(proxyBeanMethods = false)
public class LoginConfiguration {

    private static final Logger log = LoggerFactory.getLogger(LoginConfiguration.class);

    /**
     * player_id 雪花 worker 的租约作用域。故意<b>不按 zone 分</b>：player 表是全服一张、player_id 全服唯一，
     * 若按 zone 各占 [0, 1023]，两个 zone 的 login 会拿到同一个 worker、发出逐位相同的号。
     * zone 号从 1 开始，0 在这里表示「全服」。
     */
    static final int PLAYER_ID_LEASE_SCOPE = 0;
    static final int WORKER_MIN = 0;
    static final int WORKER_MAX = Snowflake.MAX_WORKER;
    static final Duration LEASE_TTL = Duration.ofSeconds(15);
    static final Duration WORKER_DRAIN_TIMEOUT = Duration.ofSeconds(15);
    static final String GATE_TOKEN_SECRET_ENV = "GAME_GATE_TOKEN_SECRET";
    static final Duration IN_FLIGHT_TTL = Duration.ofSeconds(15);

    /**
     * Dubbo 调用本身 3s 超时、不重试（重试会把总耗时拖过客户端预算）；scene-manager 不在时不影响 login 启动。
     * 进游戏用到两个方法：分配场景 {@code assign}、登录期重定向签票 {@code redirectToZone}（批次 5.4 的 GO-5）。
     */
    @DubboReference(check = false, url = "${game.dubbo.scene-manager-url:}", timeout = 3000, retries = 0,
            parameters = {org.apache.dubbo.remoting.Constants.HEARTBEAT_KEY, com.game.api.rpc.DubboReconnectParameters.HEARTBEAT_MS,
                    org.apache.dubbo.remoting.Constants.LEAST_RECONNECT_DURATION_KEY, com.game.api.rpc.DubboReconnectParameters.LEAST_RECONNECT_MS})
    private SceneDirectoryService sceneDirectory;

    @DubboReference(group = DubboGroups.GUILD, check = false, url = "${game.dubbo.guild-url:}", timeout = 3000, retries = 0,
            parameters = {org.apache.dubbo.remoting.Constants.HEARTBEAT_KEY, com.game.api.rpc.DubboReconnectParameters.HEARTBEAT_MS,
                    org.apache.dubbo.remoting.Constants.LEAST_RECONNECT_DURATION_KEY, com.game.api.rpc.DubboReconnectParameters.LEAST_RECONNECT_MS})
    private GuildInternalService guildInternal;

    @DubboReference(group = DubboGroups.MATCH, check = false, url = "${game.dubbo.match-url:}", timeout = 3000, retries = 0,
            parameters = {org.apache.dubbo.remoting.Constants.HEARTBEAT_KEY, com.game.api.rpc.DubboReconnectParameters.HEARTBEAT_MS,
                    org.apache.dubbo.remoting.Constants.LEAST_RECONNECT_DURATION_KEY, com.game.api.rpc.DubboReconnectParameters.LEAST_RECONNECT_MS})
    private MatchInternalService matchInternal;

    @DubboReference(group = DubboGroups.TRADE, check = false, url = "${game.dubbo.trade-url:}", timeout = 3000, retries = 0,
            parameters = {org.apache.dubbo.remoting.Constants.HEARTBEAT_KEY, com.game.api.rpc.DubboReconnectParameters.HEARTBEAT_MS,
                    org.apache.dubbo.remoting.Constants.LEAST_RECONNECT_DURATION_KEY, com.game.api.rpc.DubboReconnectParameters.LEAST_RECONNECT_MS})
    private TradeInternalService tradeInternal;

    @DubboReference(group = DubboGroups.INBOX, check = false, url = "${game.dubbo.inbox-url:}", timeout = 3000, retries = 0,
            parameters = {org.apache.dubbo.remoting.Constants.HEARTBEAT_KEY, com.game.api.rpc.DubboReconnectParameters.HEARTBEAT_MS,
                    org.apache.dubbo.remoting.Constants.LEAST_RECONNECT_DURATION_KEY, com.game.api.rpc.DubboReconnectParameters.LEAST_RECONNECT_MS})
    private PlayerInboxService playerInbox;

    @DubboReference(group = DubboGroups.FRIEND, check = false, url = "${game.dubbo.friend-url:}", timeout = 3000, retries = 0,
            parameters = {org.apache.dubbo.remoting.Constants.HEARTBEAT_KEY, com.game.api.rpc.DubboReconnectParameters.HEARTBEAT_MS,
                    org.apache.dubbo.remoting.Constants.LEAST_RECONNECT_DURATION_KEY, com.game.api.rpc.DubboReconnectParameters.LEAST_RECONNECT_MS})
    private FriendInternalService friendInternal;

    @DubboReference(group = DubboGroups.MAIL, check = false, url = "${game.dubbo.mail-url:}", timeout = 3000, retries = 0,
            parameters = {org.apache.dubbo.remoting.Constants.HEARTBEAT_KEY, com.game.api.rpc.DubboReconnectParameters.HEARTBEAT_MS,
                    org.apache.dubbo.remoting.Constants.LEAST_RECONNECT_DURATION_KEY, com.game.api.rpc.DubboReconnectParameters.LEAST_RECONNECT_MS})
    private MailAdminService mailAdmin;

    @DubboReference(group = DubboGroups.TEAM, check = false, url = "${game.dubbo.team-url:}", timeout = 3000, retries = 0,
            parameters = {org.apache.dubbo.remoting.Constants.HEARTBEAT_KEY, com.game.api.rpc.DubboReconnectParameters.HEARTBEAT_MS,
                    org.apache.dubbo.remoting.Constants.LEAST_RECONNECT_DURATION_KEY, com.game.api.rpc.DubboReconnectParameters.LEAST_RECONNECT_MS})
    private TeamInternalService teamInternal;

    @Bean
    public MessageIdRegistry messageIdRegistry() {
        return MessageIdRegistry.loadFromClasspath();
    }

    /** login 指标，注册到 actuator 提供的注册表（Prometheus 导出，见 architecture.md §11）。 */
    @Bean
    public LoginMetrics loginMetrics(MeterRegistry meterRegistry) {
        return new LoginMetrics(meterRegistry);
    }

    /** 同步加载全部配置表并自检；失败即启动失败，Dubbo 不会暴露服务。 */
    @Bean
    public CharacterRules characterRules(@Value("${game.table-dir:config-data/tables}") String tableDir) {
        TableCharacterRules rules = TableCharacterRules.load(Path.of(tableDir));
        log.info("配置表已加载 dir={} 默认职业={} 名字规则={}",
                Path.of(tableDir).toAbsolutePath(), rules.defaultClassId(), rules.roleNameRules());
        return rules;
    }

    /** access / refresh 令牌（Redis；全服共用、不分 zone）。 */
    @Bean
    public LoginTokens loginTokens(RedissonClient redis, RedisKeys redisKeys, LoginProperties props) {
        if (props.refreshReuseGrace().isZero() && props.refreshReuseRevoke()) {
            // 合法但危险：同一刷新请求重复一次（客户端重发、Redisson 对超时的重发）就会吊销刚签出的那一对
            log.error("game.login.refresh-reuse-grace=0 且 refresh-reuse-revoke=true：同一刷新请求重复一次就会吊销整次登录的令牌家族");
        }
        return new RedisLoginTokens(redis, redisKeys, Clock.systemUTC(), props.accessTokenTtl(), props.refreshTokenTtl(),
                props.refreshReuseGrace(), props.refreshReuseRevoke(), new SecureRandom());
    }

    /** 每账号设备数上限（Redis）。 */
    @Bean
    public LoginDevices loginDevices(RedissonClient redis, RedisKeys redisKeys, LoginProperties props) {
        return new RedisLoginDevices(redis, redisKeys, Clock.systemUTC(), props.deviceSessionTtl(),
                props.maxDevicesPerAccount());
    }

    @Bean
    public PasswordFailureQuota passwordFailureQuota(RedissonClient redis, RedisKeys keys,
                                                     LoginAuthProperties auth, MeterRegistry meters) {
        var settings = auth.password();
        return new RedisPasswordFailureQuota(redis, keys, new RedisPasswordFailureQuota.Policy(
                settings.failureLimit(), settings.failureWindow(), settings.failureLock()), meters);
    }

    @Bean
    public LoginAuthenticator loginAuthenticator(LoginProperties props, LoginAuthProperties auth, LoginTokens loginTokens,
                                                 PlayerStore store, ExternalAuthProviders externalAuth,
                                                 PasswordFailureQuota passwordFailureQuota,
                                                 @Value("${GAME_LOGIN_DEV_PASSWORD:}") String devPassword) {
        PasswordAuthenticator password = passwordAuthenticator(props, auth.password(), store, devPassword, passwordFailureQuota);
        LoginAuthenticator authenticator = new LoginAuthenticator(password, loginTokens, externalAuth.asMap());
        log.info("登录认证：口令={} 外部认证={}", password == null ? "关闭" : password.getClass().getSimpleName(),
                authenticator.externalTypes());
        return authenticator;
    }

    /**
     * 口令认证二选一（同 mmorpg InitAuthProviders）：开发共享密钥（{@code game.login.mode=dev}）与生产 Argon2id
     * （{@code game.login.auth.password.enabled}）互斥，同时打开拒绝启动；都没开 = 口令登录一律失败（fail-closed）。
     */
    static PasswordAuthenticator passwordAuthenticator(LoginProperties props, LoginAuthProperties.PasswordAuth production,
                                                       PlayerStore store, String devPassword, PasswordFailureQuota quota) {
        if (props.devMode() && production.enabled()) {
            throw new IllegalStateException("game.login.mode=dev（开发口令）与 game.login.auth.password.enabled（生产口令）不能同时打开");
        }
        if (production.enabled()) {
            log.info("生产口令认证已启用（account.password_hash 的 Argon2id，只读） KDF 并发={} 等槽={}",
                    production.kdfConcurrency(), production.kdfWait());
            return new ProductionPasswordAuthenticator(store::findAccountPassword, production.kdfConcurrency(),
                    production.kdfWait(), quota);
        }
        if (!props.devMode()) {
            log.info("game.login.mode=prod 且没开生产口令认证：口令登录一律失败");
            return null;
        }
        if (devPassword == null || devPassword.isEmpty()) {
            throw new IllegalStateException("game.login.mode=dev 需要环境变量 GAME_LOGIN_DEV_PASSWORD（开发口令），拒绝启动");
        }
        log.warn("开发口令认证已启用（game.login.mode=dev），账号前缀白名单={}；生产环境必须设为 prod",
                props.devAccountPrefixes());
        return new DevPasswordRule(devPassword, props.devAccountPrefixes());
    }

    /** 显式允许回落 openid 的配置每次启动都告警一次：多应用下会把同一玩家分裂成多个账号，且无法事后合并。 */
    private static void warnOpenIdFallback(String authType, boolean requireUnionId) {
        if (!requireUnionId) {
            log.warn("SECURITY WARNING: {} 认证 require-union-id=false，拿不到 unionid 时按 openid 建账号；"
                    + "以后接入开放平台 / unionid 会把同一玩家分裂成两个账号", authType);
        }
    }

    /**
     * 按配置注册的外部认证（Sa-Token / 微信 App / 微信小游戏 / 抖音小游戏 / QQ / Apple / Google / 官方通行证 / 网易）；
     * 秘密只从环境变量读，缺了或违反门禁直接拒绝启动。
     */
    @Bean(destroyMethod = "close")
    public ExternalAuthProviders externalAuthProviders(LoginAuthProperties auth, RedisProperties redisProps,
                                                       LoginProperties props, RedissonClient redis, RedisKeys redisKeys) {
        return buildExternalAuthProviders(auth, redisProps, props, redis, redisKeys, System::getenv);
    }

    static ExternalAuthProviders buildExternalAuthProviders(LoginAuthProperties auth, RedisProperties redisProps,
                                                            LoginProperties props, RedissonClient redis,
                                                            RedisKeys redisKeys,
                                                            java.util.function.UnaryOperator<String> env) {
        ExternalAuthProviders providers = new ExternalAuthProviders();
        boolean allowHttpEndpoint = LoginProperties.MODE_DEV.equals(props.mode());
        IdTokenReplayGuard replayGuard = redis == null ? null : IdTokenReplayGuard.redis(redis);
        if (auth.wechat() != null && auth.wechatMinigame() != null
                && java.util.Objects.equals(auth.wechat().appId(), auth.wechatMinigame().appId())) {
            throw new IllegalStateException("微信 App 与微信小游戏不得配置相同的 app-id，拒绝启动");
        }
        if (auth.wechat() != null) {
            String secret = env.apply(LoginAuthProperties.WECHAT_SECRET_ENV);
            if (secret == null || secret.isBlank()) {
                throw new IllegalStateException("配置了微信认证但缺少环境变量 " + LoginAuthProperties.WECHAT_SECRET_ENV + "，拒绝启动");
            }
            boolean requireUnionId = auth.wechat().requireUnionId();
            providers.add("wechat", new WeChatProvider(auth.wechat().appId(), secret, auth.wechat().endpoint(),
                    new OAuthPolicy(requireUnionId, true, allowHttpEndpoint)));
            warnOpenIdFallback("wechat", requireUnionId);
            log.info("外部认证已注册：wechat（endpoint={} require-union-id={}）",
                    auth.wechat().endpoint() == null ? "生产" : auth.wechat().endpoint(), requireUnionId);
        }
        if (auth.wechatMinigame() != null) {
            String secret = env.apply(LoginAuthProperties.WECHAT_MINIGAME_SECRET_ENV);
            if (secret == null || secret.isBlank()) {
                throw new IllegalStateException("配置了微信小游戏认证但缺少环境变量 "
                        + LoginAuthProperties.WECHAT_MINIGAME_SECRET_ENV + "，拒绝启动");
            }
            boolean requireUnionId = auth.wechatMinigame().requireUnionId();
            providers.add(WeChatMinigameProvider.AUTH_TYPE, new WeChatMinigameProvider(
                    auth.wechatMinigame().appId(), secret, auth.wechatMinigame().endpoint(),
                    new OAuthPolicy(requireUnionId, true, allowHttpEndpoint)));
            warnOpenIdFallback(WeChatMinigameProvider.AUTH_TYPE, requireUnionId);
            log.info("外部认证已注册：wechat_minigame（require-union-id={}）", requireUnionId);
        }
        if (auth.douyinMinigame() != null) {
            String secret = env.apply(LoginAuthProperties.DOUYIN_MINIGAME_SECRET_ENV);
            if (secret == null || secret.isBlank()) {
                throw new IllegalStateException("配置了抖音小游戏认证但缺少环境变量 "
                        + LoginAuthProperties.DOUYIN_MINIGAME_SECRET_ENV + "，拒绝启动");
            }
            boolean requireUnionId = auth.douyinMinigame().requireUnionId();
            providers.add(DouyinMinigameProvider.AUTH_TYPE, new DouyinMinigameProvider(
                    auth.douyinMinigame().appId(), secret, auth.douyinMinigame().endpoint(),
                    new OAuthPolicy(requireUnionId, true, allowHttpEndpoint)));
            warnOpenIdFallback(DouyinMinigameProvider.AUTH_TYPE, requireUnionId);
            log.info("外部认证已注册：douyin_minigame（require-union-id={}）", requireUnionId);
        }
        if (auth.qq() != null) {
            boolean requireUnionId = auth.qq().requireUnionId();
            providers.add("qq", new QqProvider(auth.qq().appId(), auth.qq().endpoint(),
                    new OAuthPolicy(requireUnionId, auth.qq().requestUnionId(), allowHttpEndpoint)));
            warnOpenIdFallback("qq", requireUnionId);
            log.info("外部认证已注册：qq（endpoint={} request-union-id={} require-union-id={}）",
                    auth.qq().endpoint() == null ? "生产" : auth.qq().endpoint(), auth.qq().requestUnionId(), requireUnionId);
        }
        if (auth.apple() != null) {
            providers.add(IdTokenProvider.APPLE_AUTH_TYPE, IdTokenProvider.apple(
                    auth.apple().clientId(), auth.apple().endpoint(), allowHttpEndpoint, replayGuard, redisKeys));
            log.info("外部认证已注册：apple");
        }
        if (auth.google() != null) {
            providers.add(IdTokenProvider.GOOGLE_AUTH_TYPE, IdTokenProvider.google(
                    auth.google().clientId(), auth.google().endpoint(), allowHttpEndpoint, replayGuard, redisKeys));
            log.info("外部认证已注册：google");
        }
        if (auth.passport() != null) {
            validatePassportAdminGate(auth.passport(), props.devMode(), env);
            providers.add(PassportProvider.AUTH_TYPE, new PassportProvider(
                    auth.passport().issuer(), auth.passport().clientId(), auth.passport().endpoint(),
                    allowHttpEndpoint, replayGuard, redisKeys));
            log.info("外部认证已注册：passport");
        }
        if (auth.netease() != null && auth.netease().enabled()) {
            providers.add("netease", new NeteaseProvider());
            log.info("外部认证已注册：netease（占位，恒失败）");
        }
        if (auth.satoken() != null) {
            org.redisson.config.Config config = new org.redisson.config.Config();
            var server = config.useSingleServer().setAddress(auth.satoken().redisAddress())
                    .setDatabase(auth.satoken().database())
                    .setConnectTimeout(redisProps.connectTimeoutMs())
                    .setTimeout(redisProps.timeoutMs())
                    .setRetryAttempts(redisProps.retryAttempts())
                    .setRetryDelay(new ConstantDelay(Duration.ofMillis(redisProps.retryDelayMs())))
                    // 只有 login 工作线程在上面同步读一个键：同时在途的命令不会多过线程数，也不订阅
                    .setConnectionPoolSize(props.workerThreads())
                    .setConnectionMinimumIdleSize(1)
                    .setSubscriptionConnectionPoolSize(1);
            String redisPassword = env.apply(LoginAuthProperties.SATOKEN_REDIS_PASSWORD_ENV);
            if (redisPassword != null && !redisPassword.isEmpty()) {
                server.setPassword(redisPassword);
            }
            RedissonClient satokenRedis = org.redisson.Redisson.create(config);
            try {
                providers.satoken(satokenRedis, auth.satoken().tokenName(), auth.satoken().loginType());
            } catch (RuntimeException e) {
                satokenRedis.shutdown();
                throw e;
            }
            log.info("外部认证已注册：satoken（db={} token-name={} login-type={}）", auth.satoken().database(),
                    auth.satoken().tokenName(), auth.satoken().loginType());
        }
        return providers;
    }

    /** 生产模式下配置了 passport 就必须配置独立管理凭据（AdminClientId != ClientId 且环境变量密钥非空）。 */
    static void validatePassportAdminGate(LoginAuthProperties.Passport passport, boolean devMode,
                                          java.util.function.UnaryOperator<String> env) {
        boolean hasAdminId = passport.adminClientId() != null && !passport.adminClientId().isBlank();
        String secret = env.apply(passport.adminClientSecretEnv());
        boolean hasSecret = secret != null && !secret.isBlank();
        if (hasAdminId && passport.adminClientId().equals(passport.clientId())) {
            throw new IllegalStateException("官方通行证 admin-client-id 不能与客户端公开应用的 client-id 相同，拒绝启动");
        }
        if (!devMode && (!hasAdminId || !hasSecret)) {
            throw new IllegalStateException("生产模式启用官方通行证必须配置 admin-client-id 与环境变量 "
                    + passport.adminClientSecretEnv() + "，拒绝启动");
        }
        if (hasAdminId != hasSecret) {
            throw new IllegalStateException("官方通行证 admin-client-id 与环境变量 "
                    + passport.adminClientSecretEnv() + " 必须成对配置，拒绝启动");
        }
    }

    static AppleRevokerClient buildAppleRevoker(LoginAuthProperties auth, LoginProperties props,
                                                java.util.function.UnaryOperator<String> env) {
        if (auth.apple() == null || !auth.apple().revokeConfigured()) {
            return null;
        }
        String pem = env.apply(auth.apple().privateKeyEnv());
        if (pem == null || pem.isBlank()) {
            throw new IllegalStateException("配置了 Apple 授权撤销但缺少环境变量 " + auth.apple().privateKeyEnv() + "，拒绝启动");
        }
        boolean allowHttp = LoginProperties.MODE_DEV.equals(props.mode());
        return new AppleRevokerClient(auth.apple().clientId(), auth.apple().teamId(),
                auth.apple().keyId(), pem, auth.apple().endpoint(), allowHttp);
    }

    static PassportAdminClient buildPassportAdmin(LoginAuthProperties auth, LoginProperties props,
                                                  java.util.function.UnaryOperator<String> env) {
        if (auth.passport() == null || auth.passport().adminClientId() == null || auth.passport().adminClientId().isBlank()) {
            return null;
        }
        String secret = env.apply(auth.passport().adminClientSecretEnv());
        if (secret == null || secret.isBlank()) {
            return null;
        }
        boolean allowHttp = LoginProperties.MODE_DEV.equals(props.mode());
        return new PassportAdminClient(auth.passport().issuer(), auth.passport().endpoint(),
                auth.passport().adminClientId(), secret, allowHttp);
    }

    @Bean(destroyMethod = "close")
    public LoginWorkerPool loginWorkerPool(LoginProperties props) {
        return new LoginWorkerPool(props.workerThreads(), props.workerQueueCapacity(), WORKER_DRAIN_TIMEOUT);
    }

    @Bean(destroyMethod = "shutdownNow")
    public ScheduledExecutorService loginLeaseScheduler() {
        return Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("login-lease").daemon(true).factory());
    }

    /**
     * 雪花 worker 租约。租约无效（Redis 中断、续期滞后超过 2/3 TTL，或已丢失）期间 {@link PlayerIdGenerator} 拒绝发号，
     * 建角回 2060（登录 / 进游戏不受影响）；Redis 恢复后续上原号，自动恢复。号被别的实例占走才算丢失，存活探针随即失败，由 K8s 换一个进程重新占号。
     */
    @Bean(destroyMethod = "close")
    public NodeIdLease playerIdLease(RedissonClient redis, RedisKeys redisKeys, ScheduledExecutorService loginLeaseScheduler,
                                     ApplicationEventPublisher events) {
        return NodeIdLease.acquireRecoverable(redis, redisKeys, loginLeaseScheduler, NodeTypes.LOGIN, PLAYER_ID_LEASE_SCOPE,
                WORKER_MIN, WORKER_MAX, UUID.randomUUID().toString(), LEASE_TTL, () -> {
                    log.error("player_id worker taken by another instance: CreatePlayer fails until this process is restarted");
                    AvailabilityChangeEvent.publish(events, this, LivenessState.BROKEN);
                });
    }

    @Bean
    public PlayerIdGenerator playerIdGenerator(NodeIdLease playerIdLease) {
        log.info("player_id 雪花 worker={}", playerIdLease.nodeId());
        return new PlayerIdGenerator(new Snowflake(playerIdLease.nodeId()), playerIdLease::isValid);
    }

    /** 登录主流程（TCP 48 与 HTTP 登录共用，同一份跨实例账号在途闸门，挂载可选防沉迷门禁与通行证核对）。 */
    @Bean
    public AccountLogin accountLogin(LoginAuthenticator authenticator, PlayerStore store, LoginTokens loginTokens,
                                     LoginDevices loginDevices, RedissonClient redis, RedisKeys redisKeys,
                                     ObjectProvider<AntiAddictionGate> antiAddictionGate,
                                     ObjectProvider<PassportSessionEnforcer> passportEnforcer,
                                     MergedZoneCache mergedZones) {
        return new AccountLogin(authenticator, store, loginTokens, loginDevices,
                InFlightKeys.distributed(redis, account -> redisKeys.loginInFlight("account", account), IN_FLIGHT_TTL),
                antiAddictionGate.getIfAvailable(), true, mergedZones::current)
                .withPassportEnforcer(passportEnforcer.getIfAvailable());
    }

    @Bean
    public PlayerPushes loginPlayerPushes(RedissonClient redis, RedisKeys redisKeys,
                                          PlayerPresenceDirectory presenceDirectory) {
        return new PlayerPushes(redis, redisKeys, presenceDirectory);
    }

    @Bean(destroyMethod = "close")
    public AppleRevokerClient appleRevokerClient(LoginAuthProperties auth, LoginProperties props) {
        return buildAppleRevoker(auth, props, System::getenv);
    }

    @Bean(destroyMethod = "close")
    public PassportAdminClient passportAdminClient(LoginAuthProperties auth, LoginProperties props) {
        return buildPassportAdmin(auth, props, System::getenv);
    }

    @Bean(destroyMethod = "close")
    public PassportSessionEnforcer passportSessionEnforcer(ObjectProvider<PassportAdminClient> passportAdmin,
                                                           LoginTokens loginTokens, PlayerStore store,
                                                           PlayerPushes playerPushes, OwnerTakeovers ownerTakeovers,
                                                           MeterRegistry meterRegistry) {
        PassportAdminClient admin = passportAdmin.getIfAvailable();
        if (admin == null) {
            return null;
        }
        return new PassportSessionEnforcer(admin, loginTokens, (account, tipId) -> {
            List<com.game.player.store.PlayerRow> roles = store.listPlayers(account);
            if (roles == null || roles.isEmpty()) {
                return;
            }
            for (var role : roles) {
                try {
                    playerPushes.kick(role.getPlayerId(), tipId)
                            .toCompletableFuture()
                            .orTimeout(2, java.util.concurrent.TimeUnit.SECONDS)
                            .join();
                } catch (RuntimeException e) {
                    log.debug("[passport] kick gate player={} err={}",
                            Long.toUnsignedString(role.getPlayerId()), e.getClass().getSimpleName());
                }
                if (ownerTakeovers != null && role.getOwnerEpoch() > 0) {
                    ownerTakeovers.request(role.getPlayerId(), role.getOwnerEpoch());
                }
            }
        }, meterRegistry);
    }

    /** 账号注销服务与后台执行器（每 30s 按租约认领到期账号并经角色栅栏删除、清理跨域数据与通行证用户）。 */
    @Bean
    public AccountDeletionService accountDeletionService(PlayerStore store, LoginTokens loginTokens,
                                                         OwnerTakeovers ownerTakeovers,
                                                         PlayerPushes playerPushes,
                                                         ObjectProvider<AppleRevokerClient> appleRevoker,
                                                         ObjectProvider<PassportAdminClient> passportAdmin,
                                                         ComplianceProperties compliance,
                                                         javax.sql.DataSource source,
                                                         RedissonClient redis, RedisKeys redisKeys,
                                                         MeterRegistry meterRegistry) {
        var del = compliance.getDeletion();
        List<java.util.function.LongPredicate> cleanups = new java.util.ArrayList<>();
        if (guildInternal != null) {
            cleanups.add(pid -> Boolean.TRUE.equals(guildInternal.purgeRemovedRole(pid).join()));
        }
        if (matchInternal != null) {
            cleanups.add(pid -> Boolean.TRUE.equals(matchInternal.purgeRemovedRole(pid).join()));
        }
        if (tradeInternal != null) {
            cleanups.add(pid -> Boolean.TRUE.equals(tradeInternal.purgeRemovedRole(pid).join()));
        }
        if (playerInbox != null) {
            cleanups.add(pid -> !playerInbox.purgeRemovedRole(PurgeRemovedRoleRequest.newBuilder()
                    .setState(RoleFenceState.newBuilder().setPlayerId(pid)).build()).join().getRetry());
        }
        if (friendInternal != null) {
            cleanups.add(pid -> Boolean.TRUE.equals(friendInternal.purgeRemovedRole(pid).join()));
        }
        if (mailAdmin != null) {
            cleanups.add(pid -> Boolean.TRUE.equals(mailAdmin.purgeRemovedRole(pid).join()));
        }
        if (teamInternal != null) {
            cleanups.add(pid -> Boolean.TRUE.equals(teamInternal.purgeRemovedRole(pid).join()));
        }
        cleanups.add(new CraftProxyStallPurge(source, redis, redisKeys));
        PassportAdminClient admin = passportAdmin.getIfAvailable();
        return new AccountDeletionService(store, loginTokens, ownerTakeovers, RoleDeletionPrecheck.SQL_FULL,
                del.getCoolingOff(), appleRevoker.getIfAvailable(), del.isExecutorEnabled(), meterRegistry)
                .withPlayerPushes(playerPushes)
                .withPassportUserDeleter(admin == null ? null : admin::deleteUser)
                .withRolePurgeCleanups(cleanups);
    }

    /** 显式开启 game.login.compliance.anti-addiction.enabled=true 时装配 NPPA 实名、防沉迷裁决与上下线上报。 */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "game.login.compliance.anti-addiction.enabled", havingValue = "true")
    static class AntiAddictionConfiguration {

        @Bean
        NppaRedisKeys nppaRedisKeys(RedisKeys redisKeys) {
            return new NppaRedisKeys(redisKeys);
        }

        @Bean(destroyMethod = "close")
        NppaClient nppaClient(ComplianceProperties compliance) {
            var aa = compliance.getAntiAddiction();
            String secretKey = System.getenv(ComplianceProperties.NPPA_SECRET_KEY_ENV);
            return new NppaClient(new NppaClient.Config(
                    aa.getNppaAppId(), aa.getNppaBizId(), secretKey,
                    aa.getNppaCheckUrl(), aa.getNppaQueryUrl(), aa.getNppaLoginoutUrl()));
        }

        @Bean
        NppaQuota nppaQuota(RedissonClient redis, NppaRedisKeys keys) {
            return new NppaQuota.Redis(redis, keys);
        }

        @Bean
        NppaLedger nppaLedger(RedissonClient redis, NppaRedisKeys keys, LoginProperties loginProps) {
            return new NppaLedger(redis, keys, loginProps.deviceSessionTtl());
        }

        @Bean
        NppaReporter nppaReporter(NppaLedger ledger, NppaQuota quota, NppaClient client, MeterRegistry meters) {
            return new NppaReporter(ledger, quota, client::loginout, Clock.systemUTC(), meters);
        }

        @Bean
        AntiAddictionGate antiAddictionGate(ComplianceProperties compliance, RedissonClient redis,
                                            NppaRedisKeys keys, NppaClient client, NppaQuota quota,
                                            NppaLedger ledger, PlayerStore store) {
            var aa = compliance.getAntiAddiction();
            AntiAddictionRules.Calendar calendar = AntiAddictionRules.Calendar.of(aa.getExtraPlayDays());
            RealNameService realName = new RealNameService(
                    new RealNameService.RedisStateStore(redis, keys), client.asVerifier(), store,
                    quota, aa.getDailySubmitLimit(), Clock.systemUTC());
            return new AntiAddictionGate(calendar, java.util.Set.copyOf(aa.getPlatformManagedAuthTypes()),
                    realName, ledger, Clock.systemUTC());
        }
    }

    @Bean
    public LoginHandler loginHandler(AccountLogin accountLogin) {
        return new LoginHandler(accountLogin);
    }

    @Bean
    public RefreshTokenHandler refreshTokenHandler(LoginTokens loginTokens,
                                                   ObjectProvider<PassportSessionEnforcer> passportEnforcer) {
        return new RefreshTokenHandler(loginTokens)
                .withPassportEnforcer(passportEnforcer.getIfAvailable());
    }

    /** 合服映射：角色列表、按区数角色、角色交易核对里的归属区都按它解析成最终区。 */
    @Bean(destroyMethod = "close")
    public MergedZoneCache mergedZoneCache(javax.sql.DataSource source, MeterRegistry meterRegistry) {
        return new MergedZoneCache(source, meterRegistry);
    }

    @Bean
    public com.game.login.handler.ZoneCreateRolePolicy zoneCreateRolePolicy(javax.sql.DataSource source) {
        return new com.game.login.handler.ZoneCreateRolePolicy.SqlCached(source);
    }

    /**
     * 建角。新角色的归属区取<b>会话所在的 zone</b>（gate 填的），不取本进程的 {@code game.zone-id}：
     * login 不分 zone，一个进程服务全部 zone 的 gate。
     */
    @Bean
    public CreatePlayerHandler createPlayerHandler(PlayerStore store, CharacterRules characterRules,
                                                   PlayerIdGenerator playerIds, LoginProperties props,
                                                   LoginMetrics loginMetrics, AccountLogin accountLogin,
                                                   RedissonClient redis, RedisKeys redisKeys,
                                                   ObjectProvider<CreatePlayerHandler.TextGuard> textGuard,
                                                   ObjectProvider<com.game.login.handler.ZoneCreateRolePolicy> createRolePolicy,
                                                   MergedZoneCache mergedZones) {
        SecureRandom random = new SecureRandom();
        return new CreatePlayerHandler(store, characterRules, playerIds, () -> random.nextInt(256),
                props.maxPlayersPerAccount(), loginMetrics, accountLogin::renewDevice,
                InFlightKeys.distributed(redis, account -> redisKeys.loginInFlight("create", account), IN_FLIGHT_TTL),
                resolveTextGuard(textGuard.getIfAvailable(), props),
                createRolePolicy.getIfAvailable(() -> com.game.login.handler.ZoneCreateRolePolicy.OPEN), mergedZones::current);
    }

    static CreatePlayerHandler.TextGuard resolveTextGuard(CreatePlayerHandler.TextGuard configured, LoginProperties props) {
        if (configured != null || (props != null && props.devMode())) {
            return configured;
        }
        log.warn("[login] prod 模式下未启用 game.login.content-guard-enabled，建角角色名内容审核将 fail-closed 拒收");
        return (account, displayName) -> {
            throw new IllegalStateException("content guard disabled in prod");
        };
    }

    /** 显式开启 game.login.content-guard-enabled=true 时接入内容安全 Dubbo 服务。 */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "game.login.content-guard-enabled", havingValue = "true")
    static class ContentGuardClientConfiguration {

        @org.apache.dubbo.config.annotation.DubboReference(group = DubboGroups.CONTENT_GUARD, url = "${game.dubbo.content-guard-url:}", check = false, timeout = 1500, retries = 0,
                parameters = {org.apache.dubbo.remoting.Constants.HEARTBEAT_KEY, com.game.api.rpc.DubboReconnectParameters.HEARTBEAT_MS,
                        org.apache.dubbo.remoting.Constants.LEAST_RECONNECT_DURATION_KEY, com.game.api.rpc.DubboReconnectParameters.LEAST_RECONNECT_MS})
        private ContentGuardService contentGuardService;

        @Bean
        CreatePlayerHandler.TextGuard loginRoleNameGuard() {
            return (account, displayName) -> contentGuardService.checkText(CheckTextRequest.newBuilder()
                    .setScene(TextScene.TEXT_SCENE_ROLE_NAME)
                    .setAccount(account == null ? "" : account)
                    .setText(displayName)
                    .build());
        }
    }

    /** 归属接管请求（Redis pub/sub，全部 scene 节点订阅）。 */
    @Bean
    public OwnerTakeovers ownerTakeovers(RedissonClient redis, RedisKeys redisKeys) {
        return new RedisOwnerTakeovers(redis, redisKeys);
    }

    @Bean
    public com.game.discovery.presence.PlayerPresenceDirectory playerPresenceDirectory(RedissonClient redis, RedisKeys redisKeys) {
        return new com.game.discovery.presence.PlayerPresenceDirectory(redis, redisKeys);
    }

    @Bean
    public PlayerLocationDirectory playerLocationDirectory(RedissonClient redis, RedisKeys redisKeys) {
        return new PlayerLocationDirectory(redis, redisKeys);
    }

    /**
     * 进游戏。去向按位置记录与连接握手时的票据定（批次 5.4：持票者校验、票据钉 zone、登录期重定向 GO-5）。
     * {@code game.zone-id} 只在会话没带 zone 时兜底。
     * 整条链（含登录期重定向没成时的回落）按 {@code game.login.enter-game-budget} 收紧，赶在 gate 调 login 的超时之前应答。
     */
    @Bean
    public EnterGameHandler enterGameHandler(PlayerStore store, OwnerTakeovers ownerTakeovers, RedissonClient redis,
                                             RedisKeys redisKeys, LoginWorkerPool loginWorkerPool, LoginProperties props,
                                             LoginMetrics loginMetrics, AccountLogin accountLogin,
                                             ObjectProvider<AntiAddictionGate> antiAddictionGate,
                                             @Value("${game.zone-id:1}") int zoneId) {
        Duration enterLockTtl = props.enterGameBudget().plusSeconds(10);
        if (enterLockTtl.compareTo(IN_FLIGHT_TTL) < 0) {
            enterLockTtl = IN_FLIGHT_TTL;
        }
        return new EnterGameHandler(store, sceneDirectory, ownerTakeovers, loginWorkerPool, zoneId,
                props.sceneAssignTimeout(), props.ownerClaimWait(), loginMetrics, accountLogin::renewDevice,
                new PlayerLocationDirectory(redis, redisKeys)::find, props.enterGameBudget(),
                InFlightKeys.distributed(redis, playerId -> redisKeys.loginInFlight("enter", Long.toUnsignedString(playerId)),
                        enterLockTtl))
                .withAntiAddictionGate(antiAddictionGate.getIfAvailable());
    }

    /** 直连 scene 节点的托管落点入口；引用按节点建，久不用由归位对账回收。 */
    @Bean(destroyMethod = "close")
    public NodeRpcClients<SceneHostedPlacementService> hostedPlacementClients() {
        return new NodeRpcClients<>("game-login-scene", SceneHostedPlacementService.class, DubboGroups.SCENE_HOSTED,
                HostedHomingReconciler.CALL_TIMEOUT, "login-hosted-connect");
    }

    /** 离线托管归位：把没有节点负责的托管角色放回他所在的区。 */
    @Bean
    public HostedHomingReconciler hostedHomingReconciler(RedissonClient redis, RedisKeys redisKeys, PlayerStore store,
                                                         LoginMetrics loginMetrics,
                                                         NodeRpcClients<SceneHostedPlacementService> hostedPlacementClients,
                                                         MergedZoneCache mergedZones) {
        return new HostedHomingReconciler(new HostedRoles(redis, redisKeys), store, sceneDirectory,
                new NodeDirectory<>(redis, redisKeys, NodeTypes.SCENE, SceneNodeInfo.parser()), hostedPlacementClients,
                loginMetrics, mergedZones::current, System::currentTimeMillis);
    }

    /**
     * Dubbo 调用鉴权密钥的启动检查（fail-fast，报错信息明确）。真正的签名 / 校验在 game-api 的 Dubbo 过滤器里，
     * 它们自己也从同一个环境变量读密钥、缺失即实例化失败。
     */
    @Bean
    public DubboCallAuth dubboCallAuth() {
        return DubboCallAuth.requireFromEnvValue(System.getenv(DubboCallAuth.SECRET_ENV));
    }

    /**
     * 替排空中的 gate 签迁移票。密钥与 game-gateway、game-scene-manager、game-gate 同一把、同一种取法（原值按 UTF-8，不去空白）；
     * 没配时照常启动、只是一张都不签（同 Go）：这只影响计划内换 gate，不该挡住登录。
     */
    @Bean
    public GateMigrationHandler gateMigrationHandler(RedissonClient redis, RedisKeys redisKeys, LoginMetrics loginMetrics,
                                                     Environment environment,
                                                     @Value("${game.login.gate-migration-enabled:true}") boolean enabled) {
        String secret = environment.getProperty(GATE_TOKEN_SECRET_ENV);
        boolean hasSecret = secret != null && !secret.isBlank();
        if (enabled && !hasSecret) {
            log.error("{} is not set: this login will not sign gate migration tickets, draining gates keep their players",
                    GATE_TOKEN_SECRET_ENV);
        }
        return new GateMigrationHandler(enabled, new RedisGateSource(redis, redisKeys),
                new GateDrainMarks(redis, redisKeys)::draining,
                hasSecret ? new GateTokenIssuer(GateTokens.ofUtf8(secret), Clock.systemUTC(), new SecureRandom()) : null,
                loginMetrics);
    }

    @Bean
    public LeaveGameHandler leaveGameHandler() {
        return new LeaveGameHandler();
    }

    @Bean
    public DisconnectHandler disconnectHandler() {
        return new DisconnectHandler();
    }

    @Bean
    public com.game.login.handler.RenewSessionHandler renewSessionHandler(AccountLogin accountLogin, LoginProperties props) {
        return new com.game.login.handler.RenewSessionHandler(accountLogin, props.deviceSessionTtl());
    }

    @Bean
    public ClientMessageDispatcher clientMessageDispatcher(MessageIdRegistry registry,
                                                           List<ClientMessageHandler<?>> handlers,
                                                           LoginWorkerPool loginWorkerPool, LoginMetrics loginMetrics) {
        ClientMessageDispatcher dispatcher = new ClientMessageDispatcher(registry, handlers, loginWorkerPool, loginMetrics);
        log.info("login 接管的消息号={}", dispatcher.routedMessageIds());
        return dispatcher;
    }
}
