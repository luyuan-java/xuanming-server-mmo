package com.game.team;

import com.alibaba.druid.pool.DruidDataSource;
import com.game.common.id.Snowflake;
import com.game.common.player.PlayerHomeZones;
import com.game.common.player.PlayerProfiles;
import com.game.common.token.DubboCallAuth;
import com.game.contract.MessageIdRegistry;
import com.game.discovery.NodeIdLease;
import com.game.discovery.RedisKeys;
import com.game.discovery.NodeTypes;
import com.game.discovery.battle.BattleLockReader;
import com.game.discovery.location.PlayerLocationDirectory;
import com.game.discovery.presence.PlayerPresenceDirectory;
import com.game.discovery.presence.PlayerPushes;
import com.game.team.dispatch.TeamDispatcher;
import com.game.team.dispatch.TeamWorkerPool;
import com.game.team.id.TeamIds;
import com.game.team.match.TeamBattlePort;
import com.game.team.metrics.TeamMetrics;
import com.game.team.presence.TeamDisplay;
import com.game.team.presence.TeamSessions;
import com.game.team.push.TeamPushes;
import com.game.team.rules.RuleConfig;
import com.game.team.rules.TeamRankedRules;
import com.game.team.service.TeamMethods;
import com.game.team.service.TeamService;
import com.game.team.voice.TeamVoiceIssuer;
import com.game.table.ConfigTables;
import com.game.team.store.RedissonTeamRedis;
import com.game.team.store.TeamStore;
import com.game.team.store.TeamTables;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import javax.sql.DataSource;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;

/**
 * game-team 的装配。所有依赖显式经构造参数传入业务类；这里是唯一读配置、碰外部系统的地方（调 game-match 的 Dubbo 引用单独放在
 * {@link TeamDubboConfiguration}，只装配业务的测试可以换上 {@link TeamBattlePort} 的替身、不起 Dubbo）。
 */
@Configuration(proxyBeanMethods = false)
public class TeamConfiguration {

    private static final Logger log = LoggerFactory.getLogger(TeamConfiguration.class);

    /**
     * team_id 雪花 worker 的租约作用域。故意<b>不按 zone 分</b>（理由同 {@code NodeTypes.SCENE_GUID}）：team_id 全服唯一，
     * 按 zone 各占 [0, 1023] 会让不同 zone 的 game-team 拿到同一个 worker、发出逐位相同的号。0 表示「全服」。
     */
    static final int TEAM_ID_LEASE_SCOPE = 0;
    static final Duration LEASE_TTL = Duration.ofSeconds(15);
    static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(10);

    @Bean
    public MessageIdRegistry messageIdRegistry() {
        return MessageIdRegistry.loadFromClasspath();
    }

    @Bean
    public TeamMetrics teamMetrics(MeterRegistry meterRegistry, TeamProperties props) {
        return new TeamMetrics(meterRegistry, props.allowCrossZone());
    }

    @Bean
    public TeamStore teamStore(DataSource source,org.springframework.core.env.Environment environment,TeamProperties props) throws java.sql.SQLException {
        boolean required=environment.getProperty("game.team.require-tidb",Boolean.class,true);
        if(com.game.common.RunMode.parse(environment.getProperty("game.run-mode","prod"))==com.game.common.RunMode.PROD&&!required)throw new IllegalStateException("生产Team不得关闭TiDB强一致门禁");
        try(var connection=source.getConnection()){com.game.discovery.sql.StrongTiDbConnectionPolicy.verify(connection,required);}
        TeamTables.sync(source);
        TeamTables.ensurePolicy(source,props.allowCrossZone(),props.pvpRatingGapMax());
        try(var connection=source.getConnection()){com.game.common.player.PlayerRouteAuthority.verifySchema(connection);}
        try(var connection=source.getConnection();var statement=connection.createStatement()){
            statement.setQueryTimeout(3);
            try(var ignored=statement.executeQuery("SELECT kind,owner_id,request_high,request_low,battle_id,owner_account,owner_revision,payload,cancelled FROM match_global_direct_intent WHERE 1=0")){}
            try(var ignored=statement.executeQuery("SELECT battle_id,state,host,port,node_id,instance_id FROM match_global_formation WHERE 1=0")){}
            try(var ignored=statement.executeQuery("SELECT unit_id,state,battle_id,team_id,launch_original,original_tickets FROM match_global_queue_unit WHERE 1=0")){}
            try(var ignored=statement.executeQuery("SELECT player_id,ticket,queue_unit_id,state,owner_account,owner_revision FROM match_global_ticket WHERE 1=0")){}
            try(var ignored=statement.executeQuery("SELECT player_id,request_high,request_low,cancelled,owner_account,owner_revision FROM match_global_join_intent WHERE 1=0")){}
            try(var ignored=statement.executeQuery("SELECT player_id,operation_id,owner_account,owner_revision,state,add_request FROM match_global_watching WHERE 1=0")){}
            try(var ignored=statement.executeQuery("SELECT player_id,request_id FROM match_global_watch_head WHERE 1=0")){}
            try(var ignored=statement.executeQuery("SELECT player_id,request_id,owner_account,owner_revision,cancelled,original_add FROM match_global_watch_request WHERE 1=0")){}
            try(var ignored=statement.executeQuery("SELECT player_id,request_id,state FROM guild_trial_launch_role WHERE 1=0")){}
            try(var ignored=statement.executeQuery("SELECT request_id,state FROM guild_trial_launch WHERE 1=0")){}
            try(var ignored=statement.executeQuery("SELECT player_id,account,owner_revision,trade_listing_id FROM player WHERE 1=0")){}
            try(var rows=statement.executeQuery("SELECT t.team_id FROM team_authority t LEFT JOIN team_launch l ON l.request_id=t.active_launch_id WHERE t.active_launch_id<>'' AND (l.request_id IS NULL OR l.active<>1) LIMIT 1")){if(rows.next())throw new IllegalStateException("Team原launch关联与有界恢复索引不符，必须停写审核迁移");}
            try(var rows=statement.executeQuery("SELECT l.request_id FROM team_launch l LEFT JOIN team_authority t ON t.team_id=l.team_id AND t.active_launch_id=l.request_id WHERE l.active=1 AND t.team_id IS NULL LIMIT 1")){if(rows.next())throw new IllegalStateException("Team活动恢复索引缺少原业务关联，拒绝启动");}
        }
        return new TeamStore(source);
    }

    @Bean static org.springframework.beans.factory.config.BeanPostProcessor teamConnectionPolicy(org.springframework.core.env.Environment environment){return new com.game.discovery.sql.StrongTiDbConnectionPolicy("Team",environment.getProperty("game.team.require-tidb",Boolean.class,true));}
    @Bean(initMethod="start",destroyMethod="close")
    public com.game.team.service.TeamLaunchRecovery teamLaunchRecovery(DataSource source,TeamService service){return new com.game.team.service.TeamLaunchRecovery(source,service);}

    @Bean
    public PlayerPresenceDirectory playerPresenceDirectory(RedissonClient redis, RedisKeys keys) {
        return new PlayerPresenceDirectory(redis, keys);
    }

    @Bean
    public PlayerLocationDirectory playerLocationDirectory(RedissonClient redis, RedisKeys keys) {
        return new PlayerLocationDirectory(redis, keys);
    }

    @Bean
    public PlayerPushes playerPushes(RedissonClient redis, RedisKeys keys, PlayerPresenceDirectory presence) {
        return new PlayerPushes(redis, keys, presence);
    }

    /** 只读 {@code game.player}（展示资料与 home zone；这张表不归 game-team 所有）。 */
    @Bean
    public PlayerProfiles playerProfiles(DataSource dataSource, TeamProperties props) {
        // Druid 能按次限等连接：取连接不超过请求剩余预算（连接池的固定 max-wait 不认预算，见 PlayerProfiles.ConnectionSource）
        PlayerProfiles.ConnectionSource connections = dataSource instanceof DruidDataSource druid
                ? druid::getConnection : maxWait -> dataSource.getConnection();
        return new PlayerProfiles(connections, props.queryTimeoutCapSeconds());
    }

    @Bean
    public TeamSessions teamSessions(PlayerPresenceDirectory presence, PlayerLocationDirectory locations) {
        return new TeamSessions(presence::findEachStrictAsync, locations::statusesAsync, presence::findStrictAsync);
    }

    /**
     * 回合制战斗锁的只读工具（scene-battle-spec §2.4）：game-team 只读不写，只有队伍视图的 in_battle 用它。整队开战预检的 4025
     * （成员在战斗）<b>不在</b> game-team 读这把锁：预检整个在 game-match 做（它用同一个 {@code BattleLockReader}、与在线 / 位置 / 票据
     * 按名单逐人交错检查，拆开做会改变「谁先被报出来」，match-spec §7.5）。
     */
    @Bean
    public BattleLockReader battleLockReader(RedissonClient redis, RedisKeys keys) {
        return new BattleLockReader(redis, keys);
    }

    /** in_battle 由战斗锁批量 EXISTS 算出，is_hosted 由离线托管在场标记批量读算出；读失败按 false，不让 RPC 失败（见 {@link TeamDisplay}）。 */
    @Bean
    public TeamDisplay teamDisplay(PlayerProfiles profiles, PlayerPresenceDirectory presence, BattleLockReader battleLocks,
                                   RedissonClient redis, RedisKeys keys) {
        java.util.function.Function<java.util.Collection<Long>, java.util.concurrent.CompletionStage<java.util.Map<Long, Boolean>>> hostedPresence = ids -> {
            if (ids == null || ids.isEmpty()) {
                return java.util.concurrent.CompletableFuture.completedFuture(java.util.Map.of());
            }
            java.util.Map<Long, java.util.concurrent.CompletableFuture<Boolean>> futures = new java.util.LinkedHashMap<>();
            for (long id : ids) {
                org.redisson.api.RBucket<String> bucket = redis.getBucket(
                        keys.playerHostedPresence(id), org.redisson.client.codec.StringCodec.INSTANCE);
                futures.put(id, bucket.getAsync().toCompletableFuture()
                        .thenApply(val -> val != null && !val.isEmpty()));
            }
            return java.util.concurrent.CompletableFuture.allOf(
                    futures.values().toArray(new java.util.concurrent.CompletableFuture[0]))
                    .thenApply(ignored -> {
                        java.util.Map<Long, Boolean> res = new java.util.LinkedHashMap<>();
                        futures.forEach((id, f) -> res.put(id, Boolean.TRUE.equals(f.join())));
                        return res;
                    });
        };
        return new TeamDisplay(profiles::load, presence::findAllAsync, battleLocks::existsAll, hostedPresence);
    }

    @Bean(destroyMethod = "shutdownNow")
    public ScheduledExecutorService teamLeaseScheduler() {
        return Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("team-lease").daemon(true).factory());
    }

    /**
     * team_id 雪花 worker 租约（{@code NodeTypes.TEAM}，作用域 0）。租约无效（丢失，或续期滞后超过 2/3 TTL）期间 {@link TeamIds}
     * 拒绝发号，CreateTeam 回 4030 + 空视图（其余 RPC 不受影响）；续期滞后恢复后自动恢复，丢失则需重启。
     */
    @Bean(destroyMethod = "close")
    public NodeIdLease teamIdLease(RedissonClient redis, RedisKeys keys, ScheduledExecutorService teamLeaseScheduler) {
        return NodeIdLease.acquire(redis, keys, teamLeaseScheduler, NodeTypes.TEAM, TEAM_ID_LEASE_SCOPE, 0, Snowflake.MAX_WORKER,
                UUID.randomUUID().toString(), LEASE_TTL,
                () -> log.error("team_id 雪花 worker 租约丢失：停止建队（新的 CreateTeam 一律 4030），需要重启本进程"));
    }

    @Bean
    public TeamIds teamIds(NodeIdLease teamIdLease) {
        log.info("team_id 雪花 worker={}", teamIdLease.nodeId());
        return new TeamIds(new Snowflake(teamIdLease.nodeId()), teamIdLease::isValid);
    }

    /**
     * 依赖收尾池与推送池：Spring 按依赖逆序销毁，请求池先排空（排空中的请求还会往收尾池投清锁、往推送池投推送），
     * 然后收尾池，推送池最后关。
     */
    @Bean(destroyMethod = "close")
    @DependsOn({"teamMatchEndPool", "teamPushPool", "teamSceneSignalPool"})
    public TeamWorkerPool teamWorkerPool(TeamProperties props) {
        return new TeamWorkerPool(TeamWorkerPool.WORKER, props.workerThreads(), props.workerQueueCapacity(), DRAIN_TIMEOUT);
    }

    /**
     * 整队开战加锁之后的收尾池（{@code team-match-end}：清开战锁、退票，再往推送池投结果推送，所以先于推送池关）。
     * 关闭时等不完的清锁被中断即停止，锁靠自然过期（同基线「进程退出不等 EndMatch」，team-spec §5.2）；关闭之后才到的
     * gather 结果投不进来，同样靠锁自然过期。停机开始（{@link TeamShutdown}）到本池关闭之间<b>异常完成</b>的 gather 也不往这里投：
     * 那多半是本进程自己的 Dubbo 引用被销毁造成的，game-match 的 gather 照常在跑（match-spec §7.5）。
     */
    @Bean(destroyMethod = "close")
    @DependsOn("teamPushPool")
    public TeamWorkerPool teamMatchEndPool(TeamProperties props) {
        return new TeamWorkerPool(TeamWorkerPool.MATCH_END, props.matchEndThreads(), props.matchEndQueueCapacity(), DRAIN_TIMEOUT);
    }

    @Bean(destroyMethod = "close")
    public TeamWorkerPool teamPushPool(TeamProperties props) {
        return new TeamWorkerPool(TeamWorkerPool.PUSH, props.pushThreads(), props.pushQueueCapacity(), DRAIN_TIMEOUT);
    }

    /** scene 定位/RPC 不与客户端快照推送争用工作线程或批预算。 */
    @Bean(destroyMethod = "close")
    @DependsOn({"sceneTeamClients", "sceneTeamEndpointSweeper"})
    public TeamWorkerPool teamSceneSignalPool(TeamProperties props) {
        return new TeamWorkerPool("team-scene-signal", props.pushThreads(), props.pushQueueCapacity(), DRAIN_TIMEOUT);
    }

    @Bean
    public TeamPushes teamPushes(TeamStore store, TeamDisplay display, PlayerPushes pushes,
                                 @Qualifier("teamPushPool") TeamWorkerPool teamPushPool, TeamMetrics metrics,
                                 TeamProperties props, MessageIdRegistry registry, com.game.team.push.SceneTeamSignals sceneSignals,
                                 @Qualifier("teamSceneSignalPool") TeamWorkerPool sceneSignalPool) {
        return new TeamPushes(store, display, pushes::pushToPlayer, teamPushPool, metrics, props.pushBatchBudget(),
                new TeamPushes.MessageIds(
                        registry.requireId(TeamMethods.SERVICE, TeamMethods.NOTIFY_TEAM_SNAPSHOT),
                        registry.requireId(TeamMethods.SERVICE, TeamMethods.NOTIFY_TEAM_INVITE),
                        registry.requireId(TeamMethods.SERVICE, TeamMethods.NOTIFY_TEAM_EVENT)), sceneSignals, sceneSignalPool);
    }

    @Bean(destroyMethod = "close")
    public com.game.api.rpc.NodeRpcClients<com.game.api.SceneTeamService> sceneTeamClients(TeamProperties props) {
        return new com.game.api.rpc.NodeRpcClients<>("game-team-scene", com.game.api.SceneTeamService.class,
                com.game.api.DubboGroups.SCENE_TEAM, props.pushBatchBudget(), "team-scene-connect");
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    public com.game.team.push.SceneTeamEndpointSweeper sceneTeamEndpointSweeper(RedissonClient redis, RedisKeys keys,
            com.game.api.rpc.NodeRpcClients<com.game.api.SceneTeamService> sceneTeamClients) {
        var nodes = new com.game.discovery.NodeDirectory<>(redis, keys, NodeTypes.SCENE, com.game.api.proto.SceneNodeInfo.parser());
        return new com.game.team.push.SceneTeamEndpointSweeper(nodes::list, sceneTeamClients);
    }

    @Bean
    public com.game.team.push.SceneTeamSignals sceneTeamSignals(PlayerLocationDirectory locations, RedissonClient redis,
            RedisKeys keys, com.game.team.push.SceneTeamEndpointSweeper sceneTeamEndpointSweeper) {
        var nodes = new com.game.discovery.NodeDirectory<>(redis, keys, NodeTypes.SCENE, com.game.api.proto.SceneNodeInfo.parser());
        return new com.game.team.push.DubboSceneTeamSignals(
                new com.game.discovery.location.SceneAssetLocator(locations, nodes, null), sceneTeamEndpointSweeper);
    }

    /**
     * 停机标志：上下文关闭事件一到就置位，排在 Dubbo 销毁引用之前（{@link TeamShutdown#LISTENER_ORDER}）。
     */
    @Bean
    public TeamShutdown teamShutdown() {
        return new TeamShutdown();
    }

    @Bean
    public TeamRankedRules teamRankedRules(ObjectProvider<ConfigTables> tables) {
        ConfigTables config = tables.getIfAvailable();
        return config != null ? TeamRankedRules.from(config) : TeamRankedRules.defaults();
    }

    @Bean
    public TeamVoiceIssuer teamVoiceIssuer(org.springframework.core.env.Environment environment) {
        return TeamVoiceIssuer.fromEnvironment(environment::getProperty, System::getenv);
    }

    /**
     * @param battle   整队开战的票据域端口（生产为 {@link TeamDubboConfiguration} 里的 {@code MatchTeamBattle}：调 game-match）
     * @param shutdown 停机标志：置位后异常完成的 gather 不再清锁、不推送
     */
    @Bean
    public TeamService teamService(TeamStore store, TeamSessions sessions, TeamDisplay display, PlayerProfiles profiles,
                                   TeamIds teamIds, TeamBattlePort battle,
                                   @Qualifier("teamMatchEndPool") TeamWorkerPool teamMatchEndPool, TeamPushes pushes,
                                   TeamMetrics metrics, TeamProperties props, TeamShutdown shutdown, DataSource source,
                                   TeamRankedRules rankedRules, TeamVoiceIssuer voiceIssuer) {
        PlayerHomeZones homeZones = new PlayerHomeZones(source, props.homeZoneTimeout());
        return new TeamService(store, sessions, display, homeZones, teamIds::nextId, battle, teamMatchEndPool, pushes, metrics,
                new RuleConfig(props.allowCrossZone(), props.pvpRatingGapMax()), shutdown::stopping, rankedRules, voiceIssuer);
    }

    @Bean
    public TeamDispatcher teamDispatcher(MessageIdRegistry registry, TeamService service,
                                         @Qualifier("teamWorkerPool") TeamWorkerPool teamWorkerPool, TeamMetrics metrics,
                                         TeamProperties props) {
        TeamDispatcher dispatcher = new TeamDispatcher(registry, service, teamWorkerPool, metrics,
                props.requestBudget().toMillis());
        log.info("team 接管的消息号={} 推送占位={} 跨区组队={} 请求预算={} 推送批预算={}", dispatcher.routedMessageIds(),
                dispatcher.pushMessageIds(), props.allowCrossZone(), props.requestBudget(), props.pushBatchBudget());
        return dispatcher;
    }

    /** Dubbo 调用鉴权密钥的启动检查（fail-fast）；签名 / 校验在 game-api 的 Dubbo 过滤器里。 */
    @Bean
    public DubboCallAuth dubboCallAuth() {
        return DubboCallAuth.requireFromEnvValue(System.getenv(DubboCallAuth.SECRET_ENV));
    }
}
