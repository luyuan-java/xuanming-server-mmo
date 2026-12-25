package com.game.gateway;

import com.game.api.AccountLoginService;
import com.game.api.proto.GateNodeInfo;
import com.game.api.proto.SceneNodeInfo;
import com.game.common.RunMode;
import com.game.common.token.GateTokenIssuer;
import com.game.common.token.GateTokens;
import com.game.discovery.NodeDirectory;
import com.game.discovery.NodeTypes;
import com.game.discovery.RedisKeys;
import com.game.discovery.drain.GateDrainMarks;
import com.game.discovery.gate.GateInflight;
import com.game.discovery.gate.GateSource;
import com.game.discovery.gate.RedisGateSource;
import com.game.gateway.drain.GateDrainMonitor;
import com.game.gateway.assign.AssignGateMetrics;
import com.game.gateway.assign.AssignGateService;
import com.game.gateway.hotfix.HotfixConfiguration;
import com.game.gateway.login.LoginHttpMetrics;
import com.game.gateway.login.LoginHttpService;
import com.game.gateway.queue.LoginQueue;
import com.game.gateway.queue.QueueCapacity;
import com.game.gateway.queue.QueueDispatcher;
import com.game.gateway.queue.QueueDispatcherRunner;
import com.game.gateway.queue.QueueSettings;
import com.game.gateway.queue.QueueTokens;
import com.game.gateway.ratelimit.ClientIpResolver;
import com.game.gateway.ratelimit.RateLimitSettings;
import com.game.gateway.ratelimit.RateLimiter;
import com.game.gateway.ratelimit.RedisRateLimitStore;
import com.game.gateway.serverlist.ServerListController;
import com.game.gateway.store.GatewayStore;
import com.game.gateway.zone.RoleCapacityGuard;
import com.game.gateway.zone.SeedZone;
import com.game.gateway.zone.ZoneDirectory;
import com.game.gateway.zone.ZoneHealthProbe;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;

/**
 * game-gateway 的装配（显式构造，不靠组件扫描）。{@link RedissonClient} 与 {@link RedisKeys}（带部署命名空间的键名，经构造器注入给
 * gate 目录、排空标记、登录排队、限流）由 game-discovery 的自动配置提供，{@link GatewayStore}（区服目录 / 公告的库表）由 game-gateway-store
 * 的自动配置提供。
 *
 * <p>启动即校验（fail-fast）：缺 {@value #TOKEN_SECRET_ENV}、播种区服配置不合法都会让进程起不来。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(GatewayProperties.class)
@Import(HotfixConfiguration.class)
public class GatewayConfiguration {

    private static final Logger log = LoggerFactory.getLogger(GatewayConfiguration.class);

    /** gate 令牌签名密钥的环境变量名；gateway 签、game-gate 验，两边必须同值。只从环境变量注入，不进仓库。 */
    public static final String TOKEN_SECRET_ENV = "GAME_GATE_TOKEN_SECRET";

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    public ZoneDirectory zoneDirectory(GatewayStore store) {
        return new ZoneDirectory(store::zones, System::nanoTime);
    }

    /**
     * 启动播种：配置里的区服库里没有才插入（同基线 schema.sql 播种默认区），已有的不动。
     * 生产不播种：区服只由 {@code game-ops deploy zone-open} 登记，播种会冒出一个没部署却显示开放的区。
     */
    @Bean
    public ApplicationRunner zoneSeeder(GatewayProperties properties, GatewayStore store, Environment environment) {
        return args -> {
            if (RunMode.parse(environment.getProperty("game.run-mode")) == RunMode.PROD) {
                return;
            }
            for (SeedZone zone : properties.seedZones()) {
                if (store.seedZone(zone.toRow())) {
                    log.info("播种区服 zone_id={} name={} status={}", zone.zoneId(), zone.name(), zone.status());
                }
            }
        };
    }

    @Bean
    public GateSource gateSource(RedissonClient redis, RedisKeys redisKeys) {
        return new RedisGateSource(redis, redisKeys);
    }

    @Bean
    public ZoneHealthProbe zoneHealthProbe(ZoneDirectory zones, GateSource gates, RedissonClient redis, RedisKeys redisKeys,
                                           Clock clock) {
        NodeDirectory<SceneNodeInfo> scenes = new NodeDirectory<>(redis, redisKeys, NodeTypes.SCENE, SceneNodeInfo.parser());
        return new ZoneHealthProbe(zones::zones, gates::listGates, scenes::list, clock::millis,
                ZoneHealthProbe.STATUS_TTL);
    }

    /** 健康探测的调度线程（每 5 s 一轮，同基线 zone-probe.interval-ms）。 */
    @Bean(destroyMethod = "shutdownNow")
    public ScheduledExecutorService zoneProbeScheduler(ZoneHealthProbe probe) {
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("gateway-zone-probe").daemon(true).factory());
        long period = ZoneHealthProbe.INTERVAL.toMillis();
        scheduler.scheduleWithFixedDelay(probe::probe, 1000, period, TimeUnit.MILLISECONDS);
        return scheduler;
    }

    /** gate 排空判定（每个 gateway 都跑，写入幂等），读原始 gate 目录与排空标记、写 drained 信号。 */
    @Bean
    public GateDrainMonitor gateDrainMonitor(ZoneDirectory zones, RedissonClient redis, RedisKeys redisKeys,
                                             GatewayProperties properties) {
        NodeDirectory<GateNodeInfo> gates = new NodeDirectory<>(redis, redisKeys, NodeTypes.GATE, GateNodeInfo.parser());
        GateDrainMarks marks = new GateDrainMarks(redis, redisKeys);
        return new GateDrainMonitor(zones::zones, gates::list, marks, properties.gateDrain(), marks::serverTimeSec);
    }

    @Bean(destroyMethod = "shutdownNow")
    public ScheduledExecutorService gateDrainScheduler(GateDrainMonitor monitor, GatewayProperties properties) {
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("gateway-gate-drain").daemon(true).factory());
        long period = properties.gateDrain().interval().toMillis();
        scheduler.scheduleWithFixedDelay(monitor::tick, period, period, TimeUnit.MILLISECONDS);
        return scheduler;
    }

    @Bean
    public GateTokenIssuer gateTokenIssuer(Environment environment, Clock clock) {
        return new GateTokenIssuer(GateTokens.ofUtf8(gateSecret(environment)), clock, new SecureRandom());
    }

    private static String gateSecret(Environment environment) {
        String secret = environment.getProperty(TOKEN_SECRET_ENV);
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("缺少环境变量 " + TOKEN_SECRET_ENV + "（gate 令牌签名密钥，须与 game-gate、game-scene-manager 一致）");
        }
        return secret;
    }

    /** 登录排队的存储（构造不碰 Redis；排队关闭时也建，没有调用方）。 */
    @Bean
    public LoginQueue loginQueue(RedissonClient redis, RedisKeys redisKeys, GatewayProperties properties,
                                 Environment environment, Clock clock) {
        return new LoginQueue(redis, redisKeys, clock::millis, properties.queue().entryTtl(),
                properties.queue().admitTtl(), gateSecret(environment).getBytes(StandardCharsets.UTF_8),
                properties.queue().maxQueueLength());
    }

    @Bean
    public QueueCapacity queueCapacity(GatewayProperties properties) {
        return new QueueCapacity(properties.queue().softCapMultiplier());
    }

    @Bean
    public GateInflight gateInflight() {
        return new GateInflight();
    }

    @Bean
    public AssignGateService assignGateService(ZoneDirectory zones, GateSource gates, GateTokenIssuer issuer,
                                               GatewayProperties properties, LoginQueue queue, QueueCapacity capacity,
                                               RateLimiter rateLimiter, GateInflight gateInflight,
                                               org.springframework.beans.factory.ObjectProvider<AccountLoginService> loginProvider,
                                               AssignGateMetrics assignGateMetrics,
                                               Environment environment, Clock clock) {
        QueueSettings settings = properties.queue();
        AssignGateService.Queueing queueing = null;
        if (settings.enabled()) {
            queueing = new AssignGateService.Queueing(queue, capacity,
                    new QueueTokens(gateSecret(environment).getBytes(StandardCharsets.UTF_8)), settings.retryAfterMs());
            log.info("登录排队已打开 条目有效期={} 放行有效期={} 软上限倍数={}", settings.entryTtl(), settings.admitTtl(),
                    settings.softCapMultiplier());
        }
        AccountLoginService loginService = loginProvider.getIfAvailable();
        AssignGateService.AccessTokenAuthenticator authenticator = loginService == null ? null : token -> {
            try {
                String account = loginService.resolveAccessTokenAccount(token).get(3, TimeUnit.SECONDS);
                return account == null || account.isBlank() ? java.util.Optional.empty() : java.util.Optional.of(account);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("access_token 校验被中断", e);
            } catch (Exception e) {
                throw new IllegalStateException("access_token 校验调用失败", e);
            }
        };
        AssignGateService.ReconnectingPlayerLookup reconnectingLookup = loginService == null
                ? AssignGateService.ReconnectingPlayerLookup.NONE
                : (account, zoneId) -> {
                    try {
                        Long pid = loginService.findReconnectingPlayer(account, zoneId).get(2, TimeUnit.SECONDS);
                        return pid == null ? 0L : pid;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return 0L;
                    } catch (Exception e) {
                        log.warn("调用 login.findReconnectingPlayer 失败 zone={}: {}", zoneId, e.toString());
                        return 0L;
                    }
                };
        return new AssignGateService(zones, gates, issuer, queueing, rateLimiter, clock, gateInflight,
                authenticator, Boolean.TRUE.equals(properties.legacyGateLoginEnabled()), assignGateMetrics::recordAuth,
                reconnectingLookup, assignGateMetrics::recordQueueFull, assignGateMetrics::recordReconnectBypass, null);
    }

    /** 开服限流（关闭时 check 一律放行，不碰 Redis；存储出错 fail-open）。 */
    @Bean
    public RateLimiter rateLimiter(RedissonClient redis, RedisKeys redisKeys, GatewayProperties properties, Clock clock) {
        RateLimitSettings settings = properties.rateLimit();
        if (settings.enabled()) {
            log.info("开服限流已打开 区桶 {}/s 容量 {}（覆盖 {} 个区）IP 桶 {}/s 容量 {} 冷却 {} ms 分波={}", settings.zoneDefaultRps(),
                    settings.zoneDefaultBurst(), settings.zoneOverrides().size(), settings.ipRps(), settings.ipBurst(),
                    settings.accountCooldownMs(), settings.wave().enabled());
        }
        return new RateLimiter(settings, new RedisRateLimitStore(redis), redisKeys, clock::millis);
    }

    @Bean
    public ClientIpResolver clientIpResolver(GatewayProperties properties) {
        return new ClientIpResolver(properties.rateLimit().trustedProxies());
    }

    /**
     * 排队放行循环（全部 game-gateway 里只有拿到选主锁的那个在放行）。与 {@link #assignGateService} 读同一个绑定好的开关，
     * 不用 {@code @ConditionalOnProperty}：后者按字面比较，{@code enabled: yes} 之类会出现「排队开了、放行循环没起」——全区卡死。
     */
    @Bean(destroyMethod = "close")
    public QueueDispatcherRunner queueDispatcher(LoginQueue queue, QueueCapacity capacity, ZoneDirectory zones,
                                                 GateSource gates, GateInflight gateInflight, RedissonClient redis,
                                                 RedisKeys redisKeys, GatewayProperties properties,
                                                 MeterRegistry meterRegistry) {
        if (!properties.queue().enabled()) {
            return QueueDispatcherRunner.idle();
        }
        Counter admits = Counter.builder("game.gateway.queue.admits").description("排队放行的人数").register(meterRegistry);
        QueueDispatcherRunner runner = new QueueDispatcherRunner(redis, redisKeys, properties.queue().dispatchInterval(),
                leadership -> new QueueDispatcher(queue, capacity, zones, gates, leadership, admits::increment,
                        gateInflight, properties.queue().maxDispatchPerTick()));
        // 各副本相加应当恰好为 1（告警 GameQueueDispatcherNotExactlyOne）；排队关着时没有这条序列，告警不响
        Gauge.builder("game.gateway.queue.dispatcher.leader", runner, r -> r.isLeader() ? 1 : 0)
                .description("1 while this replica holds the login queue dispatcher lock and admits players, 0 on standby replicas")
                .register(meterRegistry);
        return runner;
    }

    /** 开放区数 / 可建角区数（与区服列表同源）与区服探测的读数，供 deploy/k8s/login-alerts.yaml 使用。 */
    @Bean
    public MeterBinder newPlayerCapacityMetrics(ZoneDirectory zones, ZoneHealthProbe probe) {
        return registry -> {
            Gauge.builder("game.gateway.zones.open", () -> ServerListController.capacityCounts(zones, probe).openZones())
                    .description("区服列表显示 OPEN 的区数").register(registry);
            Gauge.builder("game.gateway.zones.accepting.new.players",
                            () -> ServerListController.capacityCounts(zones, probe).acceptingNewPlayerZones())
                    .description("区服列表显示 OPEN 且未暂停创角的区数").register(registry);
            Gauge.builder("game.gateway.zone.health.snapshot.age", probe, ZoneHealthProbe::snapshotAgeSeconds)
                    .description("Time since the zone health probe last succeeded on this replica")
                    .baseUnit("seconds").register(registry);
            for (ZoneHealthProbe.GateProblem problem : ZoneHealthProbe.GateProblem.values()) {
                Gauge.builder("game.gateway.zone.gate.problems", probe, p -> p.openZonesWith(problem))
                        .description("Open zones with this problem on the gate side, as of the last successful probe")
                        .tag("problem", problem.name().toLowerCase(Locale.ROOT)).register(registry);
            }
        };
    }

    /** 按本区注册角色软上限自动暂停创角守卫（10 秒巡检，仅查 role_capacity > 0 且未关创角的区）。 */
    @Bean
    public RoleCapacityGuard roleCapacityGuard(ZoneDirectory zones, AccountLoginService accountLoginService,
                                               GatewayStore store, MeterRegistry meterRegistry) {
        return new RoleCapacityGuard(zones::zones, zoneId -> {
            try {
                return accountLoginService.countZoneRoles(zoneId).get(3, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted", e);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, store, meterRegistry);
    }

    @Bean(destroyMethod = "shutdownNow")
    public ScheduledExecutorService roleCapacityScheduler(RoleCapacityGuard guard) {
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("gateway-role-capacity").daemon(true).factory());
        long period = RoleCapacityGuard.INTERVAL.toMillis();
        scheduler.scheduleWithFixedDelay(guard::tick, period, period, TimeUnit.MILLISECONDS);
        return scheduler;
    }

    @Bean
    public LoginHttpMetrics loginHttpMetrics(MeterRegistry meterRegistry) {
        return new LoginHttpMetrics(meterRegistry);
    }

    @Bean
    public LoginHttpService loginHttpService(AccountLoginService accountLoginService, ZoneDirectory zones,
                                             LoginHttpMetrics loginHttpMetrics, RateLimiter rateLimiter) {
        return new LoginHttpService(accountLoginService, zones, loginHttpMetrics, rateLimiter);
    }

    /** assign-gate 结局计数，注册到 actuator 提供的注册表（Prometheus 导出，见 architecture.md §11）。 */
    @Bean
    public AssignGateMetrics assignGateMetrics(MeterRegistry meterRegistry) {
        return new AssignGateMetrics(meterRegistry);
    }

    /** 运维热关停规则存储（读写 {@code <ns>:killswitch} 并核对在线节点目录）。 */
    @Bean
    public com.game.gateway.admin.KillSwitchRuleStore killSwitchRuleStore(
            RedissonClient redis, RedisKeys keys, ZoneDirectory zones) {
        return new com.game.gateway.admin.RedisKillSwitchRuleStore(redis, keys, zones);
    }

    /** 公网 HTTP 入口追踪过滤器：/api/** 忽略外部 traceparent 另起根，/admin/** 接续内网 traceparent，永不回显 trace_id。 */
    @Bean
    public org.springframework.boot.web.servlet.FilterRegistrationBean<com.game.gateway.http.GatewayTraceFilter> gatewayTraceFilter() {
        var reg = new org.springframework.boot.web.servlet.FilterRegistrationBean<>(
                new com.game.gateway.http.GatewayTraceFilter());
        reg.addUrlPatterns("/*");
        reg.setOrder(org.springframework.core.Ordered.HIGHEST_PRECEDENCE);
        return reg;
    }
}
