package com.game.match;

import com.game.api.BattleNodeService;
import com.game.api.DubboGroups;
import com.game.api.SceneBattleService;
import com.game.api.match.MatchBudgets;
import com.game.api.proto.BattleNodeInfo;
import com.game.api.proto.SceneNodeInfo;
import com.game.api.rpc.NodeRpcClients;
import com.game.common.RunMode;
import com.game.common.id.Snowflake;
import com.game.common.token.DubboCallAuth;
import com.game.contract.MessageIdRegistry;
import com.game.discovery.NodeDirectory;
import com.game.discovery.NodeIdLease;
import com.game.discovery.NodeTypes;
import com.game.discovery.RedisKeys;
import com.game.discovery.RedisProperties;
import com.game.discovery.battle.BattleLockReader;
import com.game.discovery.location.PlayerLocationDirectory;
import com.game.discovery.location.SceneAssetLocator;
import com.game.discovery.presence.PlayerPresenceDirectory;
import com.game.discovery.presence.PlayerPushes;
import com.game.match.admin.MatchAdminAuthFilter;
import com.game.match.dispatch.MatchWorkerPool;
import com.game.match.gather.GatherLauncher;
import com.game.match.id.MatchIds;
import com.game.match.lifecycle.InflightWatches;
import com.game.match.lifecycle.MatchLeaseHealthIndicator;
import com.game.match.lifecycle.MatchLifecycle;
import com.game.match.lifecycle.MatchStartupChecks;
import com.game.match.ranked.PlayModeCatalog;
import com.game.match.lifecycle.MatcherControl;
import com.game.match.lifecycle.ResultConsumerControl;
import com.game.match.lifecycle.SweeperControl;
import com.game.match.metrics.MatchMetrics;
import com.game.match.metrics.MetricLabels;
import com.game.match.port.IdleSweep;
import com.game.match.port.NodeCalls;
import com.game.match.port.NodeClientCache;
import com.game.match.port.NodeClientSweeper;
import com.game.match.port.PlayerPusher;
import com.game.match.port.PlayerStatusReader;
import com.game.match.port.RedisClock;
import com.game.match.port.RedisPlayerStatusReader;
import com.game.match.port.RedissonRedisClock;
import com.game.table.ConfigTables;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.LivenessState;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * game-match 的<b>基础设施</b>装配（match-spec §9.1、§9.7、§9.8）：启动门禁（密钥、配置表）、发号租约、指标、对别的进程的只读目录与出站口。
 * 业务 bean 不放这里——各包自带自己的 {@code XxxConfiguration}，经下面的接口互相往来，谁也不直接 new 别的包的实现：
 *
 * <table>
 *   <caption>包与包之间的接口（并行开发的协调面；契约见各接口的注释）</caption>
 *   <tr><th>接口</th><th>实现在</th><th>谁用</th></tr>
 *   <tr><td>{@code ticket.TicketStore} / {@code TicketReader} / {@code TicketHealing}</td><td>ticket 包</td><td>排队、凑单、gather、预检、整队、活动</td></tr>
 *   <tr><td>{@code rating.RatingReader}</td><td>rating 包</td><td>排队（入队读分）、gather（5V5 分队）</td></tr>
 *   <tr><td>{@code gather.GatherLauncher}</td><td>gather 包</td><td>凑单、PVE_SOLO、切磋、整队、活动</td></tr>
 *   <tr><td>{@code gather.BattleNodes}</td><td>gather 包</td><td>gather、凑单（暂停判定）、落点直拨（判死）</td></tr>
 *   <tr><td>{@code gather.GatherHooks}</td><td>spectate 包（{@code WatchableConfiguration}：开局前清退观众、开局后登记可观战索引）</td><td>gather</td></tr>
 *   <tr><td>{@code placement.PlacementStore} / {@code PlacementDialer} / {@code PlacementRecords}</td><td>placement 包</td>
 *       <td>gather、补签 179、观战（观众 RPC 的直拨用带硬截止的重载；落点 HASH 的字段名与损坏判据共用）</td></tr>
 *   <tr><td>{@code spectate.SpectateStore}（观战标记、可观战索引、落点的原子读）</td><td>spectate 包（{@code SpectateStoreConfiguration}）</td>
 *       <td>163、164、开局钩子、观战清扫</td></tr>
 *   <tr><td>{@code spectate.ObserverDialer}（观众 RPC）</td><td>spectate 包（{@code WatchBattleConfiguration}）</td><td>163、开局钩子</td></tr>
 *   <tr><td>{@code precheck.MemberPrecheck}</td><td>precheck 包（{@code PrecheckConfiguration}）</td><td>整队、活动</td></tr>
 *   <tr><td>{@code challenge.ChallengeStore} / {@code MatchPushExecutor}（{@code match-push}）</td><td>challenge 包</td><td>切磋</td></tr>
 *   <tr><td>{@code activity.ActivityBattleService}</td><td>activity 包（{@code ActivityConfiguration}）</td>
 *       <td>活动开战的 Dubbo 提供方与 dev 管理口共用</td></tr>
 *   <tr><td>{@code dispatch.MatchMethodHandler}</td><td>排队、切磋、补签、观战各包提供处理器 bean（163 另带自己的执行器，见
 *       {@code MatchMethodHandler.executor()}）</td><td>派发器</td></tr>
 *   <tr><td>{@code dispatch.MatchWorkers}</td><td>dispatch 包（{@code match-worker} 工作池）</td><td>派发器、整队 / 活动两个内部接口的提供方</td></tr>
 *   <tr><td>{@code port.PlayerStatusReader} / {@code RedisClock} / {@code NodeCalls} / {@code PlayerPusher}</td><td>本类（包 game-discovery / game-api）</td>
 *       <td>各包按需注入</td></tr>
 *   <tr><td>{@code port.IdleSweep}</td><td>本类的两份直连客户端缓存、placement 包的 {@code PlacementClients}</td>
 *       <td>本类的 {@code NodeClientSweeper}（定时清空闲的引用）</td></tr>
 *   <tr><td>{@code lifecycle.MatcherControl} / {@code ResultConsumerControl}</td><td>凑单包的 {@code matcher.MatcherRunner}、评分包的
 *       {@code rating.BattleResultIngest}（都不得自带启停）</td><td>{@link MatchLifecycle}（启动第 8、9 步与停机）</td></tr>
 *   <tr><td>{@code lifecycle.InflightWatches} / {@code SweeperControl}</td><td>spectate 包：163 的在途执行器（{@code WatchBattleConfiguration}）、
 *       观战清扫器（{@code WatchableConfiguration}；不得自带启停）</td><td>{@link MatchLifecycle}（停机时等在途 163；清扫的启停）</td></tr>
 *   <tr><td>{@code admin.MatchAdminAuthFilter}</td><td>本类登记在 {@code /admin/*}</td><td>dev 管理口的控制器（令牌、操作人、运行模式都已在过滤器里判过）</td></tr>
 * </table>
 *
 * <p><b>启动门禁</b>（match-spec §9.8 的九步；前六步由 bean 的参数依赖钉住次序，任一步失败即拒绝启动）：
 * <ol>
 *   <li>运行模式（{@link #matchRunMode}；不认识的值按 prod 并告警，不拒启）；{@code game.match.*} 的绑定与自身校验（{@link MatchProperties}，
 *       含指纹模式的枚举绑定）；</li>
 *   <li>{@code GAME_DUBBO_SECRET}（{@link #dubboCallAuth}）。{@code GAME_MYSQL_PASSWORD} 允许为空，与其它模块一致，不单独拒启；</li>
 *   <li>配置表（{@link #matchConfigTables}）与玩法入口白名单（{@link #playModeCatalog}：任何一行不合法都拒启）；</li>
 *   <li>预算断言：Redis 单条命令最坏耗时 ≤ 6100 ms、各跳超时不超上限、matched TTL 表仍是基线值（第 3、4 步在 {@link #matchStartupChecks}）；</li>
 *   <li>发号租约（{@link #matchIdLease}）；</li>
 *   <li>评分两张表的建表（评分包的 bean）；其余单例；</li>
 *   <li>Dubbo 导出（上下文刷新完成时）；</li>
 *   <li>起凑单、起观战清扫；</li>
 *   <li>起评分消费（对局结果 topic 首次核对同步做、至多等 init-timeout：与契约不符拒启，Kafka 不可达只告警）。第 8、9 步与停机次序见
 *       {@link MatchLifecycle}。</li>
 * </ol>
 * 销毁时 Spring 按依赖逆序：先停用到租约与直连客户端的业务 bean，再还租约、关直连客户端。
 *
 * <p><b>别的包的 bean 都是硬依赖</b>：凑单 / 评分消费 / 观战清扫的启停口、163 的在途口、开局管线与它的钩子、十个号的处理器，缺任何一个都拒绝启动（{@link #matchLifecycle} 直接注入；
 * 处理器不全由 {@code MatchDispatchConfiguration} 拒）——少一包的进程会照收请求而永不成局 / 不入账，不如不起。包与包之间不用
 * {@code @ConditionalOnMissingBean} 给缺省 bean：组件扫描到的配置类之间，它的判定取决于类的扫描次序（随平台而变），不可靠。
 */
@Configuration(proxyBeanMethods = false)
public class MatchConfiguration {

    private static final Logger log = LoggerFactory.getLogger(MatchConfiguration.class);

    /** battle_id / challenge_id 雪花 worker 的租约作用域：0 = 全服（号要全服唯一，不按 zone 分；理由同 {@code NodeTypes.SCENE_GUID}）。 */
    static final int ID_LEASE_SCOPE = 0;
    static final Duration LEASE_TTL = Duration.ofSeconds(15);

    // ================================================================ 启动门禁与只读数据

    @Bean
    public MessageIdRegistry messageIdRegistry() {
        return MessageIdRegistry.loadFromClasspath();
    }

    /**
     * 第 2 步：Dubbo 调用鉴权密钥的启动检查（fail-fast）。签名 / 校验在 game-api 的 Dubbo 过滤器里（过滤器自己读环境变量，缺密钥时导出也会失败）；
     * 这个 bean 只为在建 bean 阶段就给出明确的原因。
     */
    @Bean
    public DubboCallAuth dubboCallAuth(Environment environment) {
        return DubboCallAuth.requireFromEnvValue(environment.getProperty(DubboCallAuth.SECRET_ENV));
    }

    /** 运行模式（{@code game.run-mode}）：只有 dev / test 开放 dev 管理口；不认识的值按 prod 并告警。 */
    @Bean
    public RunMode matchRunMode(@Value("${game.run-mode:prod}") String value) {
        if (!RunMode.isRecognized(value)) {
            log.warn("game.run-mode（GAME_RUN_MODE）取值不认识，按 prod 运行（dev 管理口回 403）: '{}'", value);
        }
        return RunMode.parse(value);
    }

    /** 配置表快照（加载失败拒启）：玩法入口白名单、指标的 config 标签净化等都读它。 */
    @Bean
    public ConfigTables matchConfigTables(@Value("${game.table-dir:config-data/tables}") String tableDir, DubboCallAuth dubboCallAuth) {
        Path dir = Path.of(tableDir);
        ConfigTables tables = ConfigTables.load(dir);
        log.info("配置表已加载 dir={} dungeon={}", dir.toAbsolutePath().normalize(), tables.dungeon().size());
        return tables;
    }

    /** 第 3 步：玩法入口白名单与模板时长。表里任何一行不合法都在这里抛，启动即失败。 */
    @Bean
    public PlayModeCatalog playModeCatalog(ConfigTables matchConfigTables) {
        return PlayModeCatalog.from(matchConfigTables);
    }

    /**
     * 第 4 步：预算断言（Redis 单条命令最坏耗时、各跳超时、matched TTL 表），不过即拒启。白名单参数只为钉住次序：它也要先查完。
     * 返回的凭据给后面的步骤当参数，钉住「先查完再申领租约」。
     */
    @Bean
    public MatchStartupChecks.Passed matchStartupChecks(MatchProperties props, PlayModeCatalog playModeCatalog, RedisProperties redisProperties) {
        MatchStartupChecks.Passed passed = MatchStartupChecks.verify(redisProperties.worstCaseCommandMillis());
        log.info("match startup checks passed: worst redis command ~{} ms (limit {} ms) table_fingerprint_mode={}",
                passed.redisWorstCaseMillis(), MatchBudgets.PLACEMENT_WRITE_WORST_MS, props.tableFingerprintMode());
        return passed;
    }

    @Bean
    public MetricLabels matchMetricLabels(ConfigTables matchConfigTables) {
        return new MetricLabels(matchConfigTables.dungeon()::contains);
    }

    @Bean
    public MatchMetrics matchMetrics(MeterRegistry meterRegistry, MetricLabels matchMetricLabels) {
        return new MatchMetrics(meterRegistry, matchMetricLabels);
    }

    // ================================================================ 发号

    @Bean
    public MatchInstance matchInstance(com.game.common.sql.WriterAuthority boot) {
        var value=java.nio.ByteBuffer.wrap(boot.instanceId());return new MatchInstance(new UUID(value.getLong(),value.getLong()).toString());
    }

    @Bean(destroyMethod = "shutdownNow")
    public ScheduledExecutorService matchLeaseScheduler() {
        return Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("match-lease").daemon(true).factory());
    }

    /**
     * 第 5 步：雪花 worker 租约（{@code NodeTypes.MATCH}，作用域 0）。申领失败（号段全被占、Redis 不可达）抛异常 → 拒启。
     * 续期滞后（超过 2/3 TTL）与 Redis 中断期间停止发号，恢复后续上原号、自动恢复。号被别的实例占走才是<b>真正丢失，不会自愈</b>（lead 裁决 2）：
     * 回调里记 ERROR、置 {@code game_match_lease_lost = 1}，存活探针随即失败，由 K8s 换一个进程重新占号；在那之前派发器拒收 157 / 152
     * （{@code MatchDispatcher}），整队 / 活动 / PVE_SOLO 这些要发号的入口本来就按 {@link MatchIds#leaseValid()} 拒，凑单暂停，健康检查 DOWN
     * （{@link #matchLeaseHealthIndicator}）。{@code matchStartupChecks} 参数只为钉住次序：门禁没过不去占号。
     */
    @Bean(destroyMethod = "close")
    public NodeIdLease matchIdLease(RedissonClient redis, RedisKeys redisKeys,
                                    @Qualifier("matchLeaseScheduler") ScheduledExecutorService matchLeaseScheduler,
                                    MatchInstance matchInstance, MatchMetrics matchMetrics, MatchStartupChecks.Passed matchStartupChecks,
                                    ApplicationEventPublisher events) {
        return NodeIdLease.acquireRecoverable(redis, redisKeys, matchLeaseScheduler, NodeTypes.MATCH, ID_LEASE_SCOPE, 0,
                Snowflake.MAX_WORKER, matchInstance.id(), LEASE_TTL, () -> {
                    matchMetrics.leaseLost(true);
                    log.error("match id worker taken by another instance: queueing and every battle entry refused until this process is "
                            + "restarted (cancel, status and ticket reissue still work)");
                    AvailabilityChangeEvent.publish(events, this, LivenessState.BROKEN);
                });
    }

    @Bean
    public MatchIds matchIds(NodeIdLease matchIdLease) {
        log.info("match 雪花 worker={}（battle_id / challenge_id）", matchIdLease.nodeId());
        return new MatchIds(new Snowflake(matchIdLease.nodeId()), matchIdLease::isValid, matchIdLease::isLost);
    }

    /** 健康组件 {@code matchLease}：租约真正丢失时 DOWN（{@code /actuator/health} 回 503，等编排层重启）；续期滞后仍 UP。 */
    @Bean
    public MatchLeaseHealthIndicator matchLeaseHealthIndicator(MatchIds matchIds) {
        return new MatchLeaseHealthIndicator(matchIds);
    }

    // ================================================================ 启停次序（第 8、9 步与停机）

    /**
     * 凑单 / 观战清扫 / 评分消费的启动与整个停机序列（{@link MatchLifecycle}）。五样东西都来自别的包（凑单包的 {@code MatcherRunner}、评分包的
     * {@code BattleResultIngest}、gather 包的 {@code VirtualThreadGatherLauncher}、观战包的 163 在途口与清扫器），都是硬依赖：缺任何一个、
     * 或同一个接口出现两个 bean，上下文起不来（测试里要换掉其中一个时把替身标 {@code @Primary}）。
     * 等在途 163 的上限取 {@link MatchBudgets#SPECTATE_DRAIN_TIMEOUT_MS}（一次 163 的预算 + 500 ms），与排空工作池并行。
     */
    @Bean
    public MatchLifecycle matchLifecycle(MatcherControl matcherControl, ResultConsumerControl resultConsumerControl,
                                         GatherLauncher gatherLauncher, MatchWorkerPool matchWorkerPool,
                                         InflightWatches inflightWatches, com.game.match.reissue.ReissueHandler reissues, SweeperControl sweeperControl,
                                         @Value("${game.match.global.enabled:false}") boolean globalEnabled,
                                         org.springframework.beans.factory.ObjectProvider<com.game.match.global.GlobalMatchService> global,
                                         org.springframework.beans.factory.ObjectProvider<com.game.match.rating.BattleCompletionReplay> replay,
                                         org.springframework.beans.factory.ObjectProvider<com.game.match.global.RatingRankOutbox> outbox,
                                         com.game.common.sql.WriterAuthority boot,
                                         org.springframework.beans.factory.ObjectProvider<com.game.match.spectate.SqlSpectateStore> spectate,
                                         @org.springframework.beans.factory.annotation.Qualifier("matchMaintenanceConsumerFrontier") com.game.match.rating.BattleResultConsumer.ReadinessControl consumerFrontier,
                                         @org.springframework.beans.factory.annotation.Qualifier("matchMaintenanceConsumerStopped") java.util.function.BooleanSupplier consumerStopped) {
        // 补签 179 和观战 163 一样要等战斗节点应答：停机时合用一份等待
        InflightWatches battleCalls = timeout -> {
            long until = System.nanoTime() + timeout.toNanos();
            return inflightWatches.awaitIdle(timeout) && reissues.awaitIdle(Duration.ofNanos(Math.max(0, until - System.nanoTime())));
        };
        MatchLifecycle lifecycle = new MatchLifecycle(matcherControl, resultConsumerControl, gatherLauncher, matchWorkerPool::close,
                MatchLifecycle.GATHER_DRAIN_TIMEOUT, battleCalls, Duration.ofMillis(MatchBudgets.SPECTATE_DRAIN_TIMEOUT_MS), sweeperControl);
        if (!globalEnabled) {
            // 本机兼容模式仍排空既有后台件；不能漏掉意外装入的全局SQL写者并签出不完整维护证明。
            if (boot.prepareOnly() || global.getIfAvailable() != null || replay.getIfAvailable() != null
                    || outbox.getIfAvailable() != null || spectate.getIfAvailable() != null) {
                throw new IllegalStateException("关闭全球模式时不能装入维护启动资格或全局SQL后台写者");
            }
            return lifecycle;
        }
        return lifecycle.withMaintenance(global.getObject(), replay.getObject(), outbox.getObject(), boot,
                spectate.getObject(), consumerFrontier, consumerStopped);
    }

    // ================================================================ 管理端口：dev / test 管理口的鉴权

    /**
     * 只注册在 {@code /admin/*}（容器按规范路径匹配）；令牌只从环境变量 {@code GAME_ADMIN_TOKEN} 读。运行模式不是 dev / test 时
     * {@code /admin/match/dev/*} 一律 403（在令牌与操作人都过了之后）。
     */
    @Bean
    public FilterRegistrationBean<MatchAdminAuthFilter> matchAdminAuthFilter(Environment environment, RunMode matchRunMode, MatchMetrics matchMetrics) {
        MatchAdminAuthFilter filter = new MatchAdminAuthFilter(environment.getProperty(MatchAdminAuthFilter.TOKEN_ENV), matchRunMode, matchMetrics);
        if (!filter.tokenConfigured()) {
            log.warn("运维令牌 {} 未配置：管理端口 /admin/** 一律 503", MatchAdminAuthFilter.TOKEN_ENV);
        } else if (!filter.devEndpointsOpen()) {
            log.info("运行模式 {}：dev 管理口 {}* 一律 403", matchRunMode, MatchAdminAuthFilter.DEV_PREFIX);
        }
        FilterRegistrationBean<MatchAdminAuthFilter> registration = new FilterRegistrationBean<>(filter);
        registration.addUrlPatterns("/admin/*");
        return registration;
    }

    // ================================================================ 只读目录（都是别的进程写的键）

    /** battle 节点目录 {@code <ns>:nodes:battle:0}（全服一个池；缺省命名空间下即 {@code game:nodes:battle:0}）。 */
    @Bean
    public NodeDirectory<BattleNodeInfo> battleNodeDirectory(RedissonClient redis, RedisKeys redisKeys) {
        return new NodeDirectory<>(redis, redisKeys, NodeTypes.BATTLE, BattleNodeInfo.parser());
    }

    /** scene 节点目录 {@code <ns>:nodes:scene:<zone>}（按玩家位置记录里的 zone 读）。 */
    @Bean
    public NodeDirectory<SceneNodeInfo> sceneNodeDirectory(RedissonClient redis, RedisKeys redisKeys) {
        return new NodeDirectory<>(redis, redisKeys, NodeTypes.SCENE, SceneNodeInfo.parser());
    }

    @Bean
    public PlayerPresenceDirectory playerPresenceDirectory(RedissonClient redis, RedisKeys redisKeys) {
        return new PlayerPresenceDirectory(redis, redisKeys);
    }

    @Bean
    public PlayerLocationDirectory playerLocationDirectory(RedissonClient redis, RedisKeys redisKeys) {
        return new PlayerLocationDirectory(redis, redisKeys);
    }

    @Bean
    public PlayerPushes playerPushes(RedissonClient redis, RedisKeys redisKeys, PlayerPresenceDirectory presence) {
        return new PlayerPushes(redis, redisKeys, presence);
    }

    /** 战斗锁的只读工具（咨询性读，权威在 scene 的备战写锁）。 */
    @Bean
    public BattleLockReader battleLockReader(RedissonClient redis, RedisKeys redisKeys) {
        return new BattleLockReader(redis, redisKeys);
    }

    /**
     * 玩家 → 持有他的 scene 节点的直连地址（位置记录 → 按 (zone, 节点号) 读 scene 目录；判定顺序见 {@link SceneAssetLocator}）。
     * scene 的战斗入口与资产通道在同一个端口上，所以 gather 的备战定位直接复用它。
     */
    @Bean
    public SceneAssetLocator sceneLocator(PlayerLocationDirectory locations, NodeDirectory<SceneNodeInfo> sceneNodeDirectory) {
        return new SceneAssetLocator(locations, sceneNodeDirectory, result -> { });
    }

    // ================================================================ 出站口

    /**
     * gather 用的两个直连客户端缓存空闲多久清掉一个地址。远大于任何一跳的超时（最长是建房的 5 s），
     * 空闲的地址上不会有在途调用；误清的代价只是下次多建一次引用。
     */
    static final Duration NODE_CLIENT_IDLE = Duration.ofMinutes(6);
    /** 清扫直连客户端缓存的间隔。 */
    static final Duration NODE_CLIENT_SWEEP_INTERVAL = Duration.ofSeconds(60);

    /**
     * scene 的回合制战斗入口（备战 / 取消）的直连客户端缓存；引用上的缺省超时是备战的 3 s，每次调用再按次给。
     * 外面包一层 {@link NodeClientCache}：清掉空闲的引用（scene 节点下线 / 换地址之后不再留着反复重连），
     * 并让补偿的取消不顶掉别的 gather 正在用的引用（见那个类的注释）。
     */
    @Bean(destroyMethod = "close")
    public NodeClientCache<SceneBattleService> sceneBattleClients() {
        return new NodeClientCache<>("scene-battle", new NodeRpcClients<>("game-match-scene-battle", SceneBattleService.class,
                DubboGroups.SCENE_BATTLE, Duration.ofMillis(MatchBudgets.PREPARE_BATTLE_TIMEOUT_MS), "match-scene-connect"), NODE_CLIENT_IDLE);
    }

    /**
     * battle 节点控制面的直连客户端缓存，<b>只给 gather 的建房 / 销毁用</b>；补签与观众 RPC 按落点记录直拨用另一份
     * （{@code placement.PlacementClients}，两者共用会在 battle 原地重启后互相销毁对方的引用）。
     */
    @Bean(destroyMethod = "close")
    public NodeClientCache<BattleNodeService> battleNodeClients() {
        return new NodeClientCache<>("battle-node", new NodeRpcClients<>("game-match-battle-node", BattleNodeService.class,
                DubboGroups.BATTLE_NODE, Duration.ofMillis(MatchBudgets.CREATE_BATTLE_TIMEOUT_MS), "match-battle-connect"), NODE_CLIENT_IDLE);
    }

    @Bean
    public NodeCalls<SceneBattleService> sceneBattleCalls(NodeClientCache<SceneBattleService> sceneBattleClients) {
        return sceneBattleClients.calls();
    }

    @Bean
    public NodeCalls<BattleNodeService> battleNodeCalls(NodeClientCache<BattleNodeService> battleNodeClients) {
        return battleNodeClients.calls();
    }

    /**
     * 直连客户端缓存的定时清扫（守护线程 {@code match-rpc-sweep}，60 s 一轮）：收集容器里全部 {@link IdleSweep}——上面两份，
     * 加补签直拨的那一份——各清一次空闲超过阈值的地址。它依赖这些缓存，所以销毁时先于它们停下。
     */
    @Bean(initMethod = "start", destroyMethod = "close")
    public NodeClientSweeper nodeClientSweeper(List<IdleSweep> caches) {
        return new NodeClientSweeper(caches, NODE_CLIENT_SWEEP_INTERVAL);
    }

    @Bean
    public RedisClock redisClock(RedissonClient redis) {
        return new RedissonRedisClock(redis);
    }

    @Bean
    public PlayerStatusReader playerStatusReader(BattleLockReader locks, PlayerPresenceDirectory presence, PlayerLocationDirectory locations,
                                                 RedissonClient redis, RedisKeys keys) {
        return new RedisPlayerStatusReader(locks, presence, locations,
                playerId -> redis.<String>getBucket(keys.playerAfkPass(playerId), org.redisson.client.codec.StringCodec.INSTANCE).getAsync());
    }

    @Bean
    public PlayerPusher playerPusher(PlayerPushes pushes) {
        return pushes::pushToPlayer;
    }
}
