package com.game.data;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.game.audit.AuditProperties;
import com.game.audit.AuditTopics;
import com.game.audit.KafkaTopicAdmin;
import com.game.common.KafkaNames;
import com.game.common.token.DubboCallAuth;
import com.game.data.admin.AdminAuthFilter;
import com.game.data.consume.AuditTopicScalingPolicy;
import com.game.data.gainblock.GainBlockStore;
import com.game.data.metrics.DataMetrics;
import com.game.data.merge.ZoneMergeTables;
import com.game.data.ops.OpsIds;
import com.game.data.ops.OpsJobRunner;
import com.game.data.ops.OpsJobService;
import com.game.data.ops.OpsJobStore;
import com.game.data.ops.OpsTables;
import com.game.data.ops.OrphanPlayerDetacher;
import com.game.data.ops.ZoneScope;
import com.game.data.ops.fence.AdminOwnership;
import com.game.data.ops.fence.RedisTakeoverRequests;
import com.game.data.ops.fence.StrictClock;
import com.game.data.query.TransactionLogQueryService;
import com.game.data.recall.IngestCompleteness;
import com.game.data.recall.RecallJob;
import com.game.data.recall.RecallPlanner;
import com.game.data.recall.RecallService;
import com.game.data.recall.RecallWriter;
import com.game.data.relay.AuditOutboxRelay;
import com.game.data.relay.KafkaAuditPublisher;
import com.game.data.rollback.BattleLockGate;
import com.game.data.rollback.DubboGuildInternalClient;
import com.game.data.rollback.GuildDivergenceGate;
import com.game.data.rollback.PaymentDivergenceGate;
import com.game.data.rollback.RollbackJob;
import com.game.data.rollback.RollbackPlanner;
import com.game.data.rollback.RollbackService;
import com.game.data.rollback.RollbackWriter;
import com.game.data.snapshot.SnapshotAdminService;
import com.game.data.snapshot.SnapshotDiffService;
import com.game.data.snapshot.ZoneSnapshotService;
import com.game.data.store.BucketedRetentionPurger;
import com.game.data.store.PersistedPlayerMapper;
import com.game.data.store.PlayerSnapshotMapper;
import com.game.data.store.TransactionLogMapper;
import com.game.discovery.RedisKeys;
import com.game.discovery.battle.BattleLockReader;
import com.game.discovery.location.PlayerLocationDirectory;
import com.game.discovery.workshard.RedisWorkShardMembership;
import com.game.gateway.store.GatewayStore;
import com.game.pbmysql.PbMysql;
import com.game.pbmysql.SchemaMigration;
import com.game.pbmysql.SchemaScript;
import com.game.player.store.PlayerMapper;
import com.game.player.store.PlayerStore;
import com.game.table.ConfigTables;
import io.micrometer.core.instrument.MeterRegistry;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.apache.ibatis.annotations.Mapper;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.mybatis.spring.annotation.MapperScan;
import org.mybatis.spring.boot.autoconfigure.ConfigurationCustomizer;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * game-data 的装配。所有依赖显式经构造参数传入。
 *
 * <p>MyBatis：本服务的 Mapper（{@code com.game.data.store}）与 game-player-store 的 {@link PlayerMapper}（批次 7.2b 起：夺权 / 续约 / 释放 /
 * 带围栏写 / 加锁读）共用同一个 {@code SqlSessionFactory} 与数据源（同事务的前提，data-ops-spec §7.5）。game-player-store 的自动装配仍被
 * {@link DataApplication} 排除：{@link PlayerStore} 由这里定义（严格递增时钟，见 {@link StrictClock}）。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({DataProperties.class, AuditProperties.class})
@MapperScan(basePackages = "com.game.data.store", basePackageClasses = PlayerMapper.class, annotationClass = Mapper.class)
public class DataConfiguration {

    private static final Logger log = LoggerFactory.getLogger(DataConfiguration.class);

    /** 流水与快照两张表是手写 DDL（列宽由 MyBatis 语句约定）；与 {@link #tables()} 合起来是本服务拥有的全部表。 */
    static final SchemaScript AUDIT_TABLES = new SchemaScript("/db/game-data-schema.sql");

    /** 由 proto 登记的表：发布步骤 {@code --migrate} 与启动核对用同一份。首个是运维作业表。 */
    static List<PbMysql> tables() {
        return List.of(OpsTables.registry(), ZoneMergeTables.registry());
    }

    /** 列名下划线转驼峰（与 game-player-store 同口径）。 */
    @Bean
    public ConfigurationCustomizer mapUnderscoreToCamelCase() {
        return configuration -> configuration.setMapUnderscoreToCamelCase(true);
    }

    @Bean
    public DataMetrics dataMetrics(MeterRegistry registry) {
        return new DataMetrics(registry);
    }

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    /**
     * 全服产出封禁名单（Redis）。客户端是懒加载 bean，经 {@code ObjectProvider} 在用到时取——装配期不连接，Redis 不可用不挡住启动与审计消费；
     * 批次 7.2a 起它实际由发号器 {@link OpsIds} 在启动后的后台线程上先连上（见 {@link #opsIds}）。
     */
    @Bean
    public GainBlockStore gainBlockStore(ObjectProvider<RedissonClient> redis, ObjectMapper json, RedisKeys keys) {
        return new GainBlockStore(redis, json, keys);
    }

    /** 审计生产者（懒建，装配期不连 broker）：发件箱转发与消费者的死信共用。 */
    @Bean(destroyMethod = "close")
    public KafkaAuditPublisher auditPublisher(AuditProperties audit, KafkaNames names) {
        AuditTopics topics = new AuditTopics(names);
        Properties config = KafkaAuditPublisher.producerConfig(audit.bootstrapServers(), names.dataAuditRelayClientId());
        return new KafkaAuditPublisher(() -> new KafkaProducer<>(config, new StringSerializer(), new ByteArraySerializer()),
                topics.transactionLog(audit.topicGeneration()).name(), topics.playerSnapshot(audit.topicGeneration()).name(),
                System::currentTimeMillis);
    }

    /**
     * 审计消费。Kafka 侧的名字（topic 基名、消费组缺省值、消费者与 topic 管理客户端的 client.id）都取自注入的 {@link KafkaNames}：
     * 核对审计 topic 用的 admin 客户端 client.id 为 {@code <ns>-data-admin}（缺省 {@code game-data-admin}）。
     * 保留期清理从随机一桶起，各副本错开。
     */
    @Bean
    public DataNode dataNode(AuditProperties audit, DataProperties props, KafkaNames names, TransactionLogMapper transactionLog,
                             PlayerSnapshotMapper playerSnapshot, PlatformTransactionManager transactionManager,
                             DataMetrics metrics, KafkaAuditPublisher publisher, DataSource dataSource, Clock clock,
                             @Value("${spring.datasource.druid.max-active}") int dbPoolSize,
                             @Value("${game.run-mode:prod}") String runMode) {
        audit.validateFor(com.game.common.RunMode.parse(runMode));
        String adminClientId = names.dataAdminClientId();
        BucketedRetentionPurger purger = new BucketedRetentionPurger(BucketedRetentionPurger.ShardLock.mysqlGetLock(dataSource),
                ThreadLocalRandom.current().nextInt(AuditTopicScalingPolicy.SHARD_COUNT));
        return new DataNode(audit, props, names, transactionLog, playerSnapshot, new TransactionTemplate(transactionManager),
                metrics, () -> new KafkaTopicAdmin(audit.bootstrapServers(), adminClientId), publisher, purger, dbPoolSize, clock);
    }

    /**
     * 审计发件箱的转发（表由 scene 随存档写，见 {@code player_audit_outbox}）。各副本按 64 片分工，成员表 {@code <ns>:workshard:data:0}；
     * {@code game.audit.enabled=false} 时只量积压、不发，topic 换代时用。
     */
    @Bean
    public AuditOutboxRelay auditOutboxRelay(PlayerMapper players, KafkaAuditPublisher publisher, DataNode data, AuditProperties audit,
                                             ObjectProvider<RedissonClient> redis, RedisKeys keys, MeterRegistry meters,
                                             @Value("${game.instance-id:}") String configuredInstanceId) {
        String instanceId = configuredInstanceId.isBlank() ? "data-" + UUID.randomUUID() : configuredInstanceId.strip();
        return new AuditOutboxRelay(players, publisher,
                () -> new RedisWorkShardMembership(redis.getObject(), keys, "data", 0, instanceId),
                () -> audit.enabled() && data.topicsVerified(), meters);
    }

    @Bean
    public FilterRegistrationBean<AdminAuthFilter> adminAuthFilter(DataProperties props, DataMetrics metrics,
            @Value("${spring.mvc.servlet.path:}") String servletPath) {
        FilterRegistrationBean<AdminAuthFilter> registration =
                new FilterRegistrationBean<>(new AdminAuthFilter(props.adminToken(), metrics));
        registration.addUrlPatterns("/admin/*");
        // context由容器剥离，DispatcherServlet的自定义前缀仍属于过滤器匹配路径。
        if (servletPath != null && !servletPath.isEmpty() && !"/".equals(servletPath)) {
            String prefix = servletPath.replaceAll("/+$", "");
            registration.addUrlPatterns(prefix + "/admin/*");
        }
        return registration;
    }

    // ================================================================ 运维面（批次 7.2a）

    /** 本实例的标识（作业行的 runner 列；排障用）：pid@主机名。 */
    static String runnerId() {
        return "game-data/" + ManagementFactory.getRuntimeMXBean().getName();
    }

    /** 发号租约的申领、重试与续期线程（阻塞 Redis 调用，不是 I/O 线程）。 */
    @Bean(destroyMethod = "shutdownNow")
    public ScheduledExecutorService opsIdsScheduler() {
        return Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("data-ops-ids").daemon(true).factory());
    }

    /**
     * 直写快照号 / 作业号的号源：{@code NodeTypes.SCENE_GUID} 全服池（与 scene 同池，data-ops-spec §2.3 硬约束）。后台申领、不挡启动；
     * 生命周期阶段低于 Web 服务器，停机时最后交还。
     */
    @Bean
    public OpsIds opsIds(ObjectProvider<RedissonClient> redis, RedisKeys keys,
                         @Qualifier("opsIdsScheduler") ScheduledExecutorService opsIdsScheduler, Clock clock) {
        String instanceId = "game-data-" + UUID.randomUUID();
        return new OpsIds(OpsIds.sceneGuidPool(redis::getObject, keys, opsIdsScheduler, instanceId), opsIdsScheduler,
                clock::millis, OpsIds.RETRY);
    }

    /** 运维作业表与合区原件表：只读核对，不建表（{@link SchemaMigration}）；Freeze/审批/Release 只由显式维护工具执行。 */
    @Bean
    public PbMysql opsTables(DataSource dataSource) {
        List<PbMysql> tables = tables();
        SchemaMigration.verify("game-data", dataSource, tables, AUDIT_TABLES);
        return tables.getFirst();
    }

    @Bean
    public OpsJobStore opsJobStore(DataSource dataSource, @Qualifier("opsTables") PbMysql opsTables) {
        return new OpsJobStore(dataSource, opsTables);
    }

    @Bean
    public TransactionLogQueryService transactionLogQueryService(TransactionLogMapper mapper, DataProperties props) {
        return new TransactionLogQueryService(mapper, props.ops().maxWindow());
    }

    @Bean
    public SnapshotAdminService snapshotAdminService(PersistedPlayerMapper players, PlayerSnapshotMapper snapshots,
                                                     OpsJobStore jobs, OpsIds opsIds,
                                                     PlatformTransactionManager transactionManager, DataMetrics metrics,
                                                     ObjectMapper json, Clock clock) {
        return new SnapshotAdminService(players, snapshots, jobs, opsIds, new TransactionTemplate(transactionManager),
                metrics, json, clock, runnerId());
    }

    /** 带资产流水保留期：快照早于「现在 − 保留期」时转移证据可能已被清理，差异里标成不完整而不是「没转移」。 */
    @Bean
    public SnapshotDiffService snapshotDiffService(PersistedPlayerMapper players, PlayerSnapshotMapper snapshots,
                                                   TransactionLogQueryService txlog, Clock clock, DataProperties props) {
        return new SnapshotDiffService(players, snapshots, txlog, clock, props.retention().transactionLog());
    }

    @Bean
    public RecallPlanner recallPlanner(TransactionLogQueryService txlog, PersistedPlayerMapper players, OpsJobStore jobs,
                                       OpsIds opsIds, PlatformTransactionManager transactionManager, ObjectMapper json,
                                       Clock clock, DataProperties props) {
        return new RecallPlanner(txlog, players, jobs, opsIds, new TransactionTemplate(transactionManager), json, clock,
                props.recall().maxRows(), runnerId());
    }

    @Bean
    public OrphanPlayerDetacher orphanPlayerDetacher(PlayerStore playerStore, PlayerMapper playerMapper,
                                                     PlatformTransactionManager transactionManager, Clock clock) {
        return new OrphanPlayerDetacher(playerStore, playerMapper, new TransactionTemplate(transactionManager), clock);
    }

    // ================================================================ 作业框架、栅栏与回档（批次 7.2b）

    /**
     * 写操作开关打开时 {@code GAME_DUBBO_SECRET} 必填（帮会检查是 Dubbo 调用方；缺了拒绝启动，data-ops-spec §4.6.1）。关闭时不要求：
     * 只读与 dry-run 不调 Dubbo。
     */
    static void checkOpsWriteGate(DataProperties props, String dubboSecret) {
        if (props.ops().enabled()) {
            DubboCallAuth.requireFromEnvValue(dubboSecret);
            log.info("ops writes enabled (game.data.ops.enabled=true): rollback, recall, job cancel and orphan detach accepted");
        } else {
            log.info("ops writes disabled (game.data.ops.enabled=false): writes to player data answer 503 ops_disabled, "
                    + "read-only and dry-run stay available");
        }
    }

    /**
     * game-data 自己的 {@link PlayerStore}（game-player-store 的自动装配被排除）：时钟严格递增（{@link StrictClock}，
     * 防 {@code useAffectedRows=true} 下同毫秒无变化写被误判为失去围栏）；与本服务同一数据源、同一事务管理器。
     */
    @Bean
    public PlayerStore playerStore(PlayerMapper mapper, PlatformTransactionManager transactionManager) {
        return new PlayerStore(mapper, new StrictClock(System::currentTimeMillis), transactionManager);
    }

    /** 作业心跳与栅栏续约线程（{@code data-ops-fence}；阻塞 JDBC，不是 I/O 线程）。 */
    @Bean(destroyMethod = "shutdownNow")
    public ScheduledExecutorService opsFenceScheduler() {
        return Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("data-ops-fence").daemon(true).factory());
    }

    @Bean
    public OpsJobRunner opsJobRunner(OpsJobStore jobs, PlatformTransactionManager transactionManager, ObjectMapper json,
                                     DataMetrics metrics, Clock clock, DataProperties props,
                                     @Qualifier("opsFenceScheduler") ScheduledExecutorService fence) {
        checkOpsWriteGate(props, System.getenv(DubboCallAuth.SECRET_ENV));
        return new OpsJobRunner(jobs, new TransactionTemplate(transactionManager), json, metrics, clock, runnerId(),
                props.ops().heartbeat(), props.ops().staleAfter(), props.ops().jobTimeout(), fence);
    }

    @Bean
    public OpsJobService opsJobService(OpsJobStore jobs, OpsIds opsIds, OpsJobRunner runner,
                                       PlatformTransactionManager transactionManager, ObjectMapper json, Clock clock) {
        return new OpsJobService(jobs, opsIds, runner, new TransactionTemplate(transactionManager), json, clock);
    }

    /**
     * 离线栅栏（归属夺权）。让出请求走 {@code game:owner-takeover}，墓碑写 {@code game:location}。Redis 客户端是懒加载 bean，这里只经
     * {@code ObjectProvider} 在用到时取、装配期不连接；实际的连接时机是启动之后——发号器 {@link OpsIds} 在 {@code data-ops-ids}
     * 线程上后台申领租约时就连上了（连不上每 10 s 重试，与写开关无关），并不是等到第一次夺权才连。
     * 续约在 {@code data-ops-fence} 线程上每 {@code OWNER_LEASE / 3}（10 s）一次，与 scene 续约同口径。
     */
    @Bean
    public AdminOwnership adminOwnership(PlayerStore playerStore, PlatformTransactionManager transactionManager,
                                         ObjectProvider<RedissonClient> redis, RedisKeys keys, DataMetrics metrics,
                                         @Qualifier("opsFenceScheduler") ScheduledExecutorService fence) {
        AdminOwnership ownership = new AdminOwnership(playerStore, new TransactionTemplate(transactionManager),
                new RedisTakeoverRequests(redis::getObject, keys),
                (playerId, epoch) -> new PlayerLocationDirectory(redis.getObject(), keys).removeAsync(playerId, epoch,
                        AdminOwnership.TOMBSTONE_SEQ),
                metrics);
        long renewMs = PlayerStore.OWNER_LEASE.toMillis() / 3;
        fence.scheduleWithFixedDelay(ownership::renew, renewMs, renewMs, TimeUnit.MILLISECONDS);
        return ownership;
    }

    /** 帮会内部查询的 Dubbo 调用方：{@code game.dubbo.guild-url} 为空 = 没有装配（帮会检查一律 check_failed）。 */
    @Bean(destroyMethod = "close")
    public DubboGuildInternalClient guildInternalClient(@Value("${game.dubbo.guild-url:}") String guildUrl,
                                                        DataProperties props) {
        return new DubboGuildInternalClient(guildUrl, props.rollback().guild().callTimeout());
    }

    @Bean
    public GuildDivergenceGate guildDivergenceGate(DubboGuildInternalClient client,
                                                   @Value("${game.dubbo.guild-url:}") String guildUrl, DataProperties props) {
        return new GuildDivergenceGate(guildUrl.isBlank() ? null : client, props.rollback().guild().callTimeout());
    }

    /**
     * 回档前的战斗锁闸（批次 6.3，data-ops-spec §13.3）：夺权之后、账本差集之前批量读 {@code game:battle:{pid}:lock}（game-discovery 的
     * {@link BattleLockReader#existsAll}，与 game-scene 同一个 Redis 库）。Redis 客户端每次读锁时才经 {@code ObjectProvider} 取
     * （同 {@link RedisTakeoverRequests} 的接法），装配期不连接；取不到 / 读失败 / 超时都折成 {@code battle_lock_unknown}（不写）。
     */
    @Bean
    public BattleLockGate battleLockGate(ObjectProvider<RedissonClient> redis, RedisKeys keys, DataProperties props) {
        return new BattleLockGate(playerIds -> new BattleLockReader(redis.getObject(), keys).existsAll(playerIds),
                props.ops().battleLockWait());
    }

    @Bean
    public RollbackJob.Deps rollbackDeps(PersistedPlayerMapper players, PlayerSnapshotMapper snapshots,
                                         TransactionLogMapper txlog, PlayerStore playerStore, PlayerMapper playerMapper,
                                         OpsJobStore jobs, OpsIds opsIds,
                                         AdminOwnership ownership, GuildDivergenceGate guild, BattleLockGate battleLocks,
                                         TransactionLogQueryService txlogQuery, IngestCompleteness ingest,
                                         PlatformTransactionManager transactionManager, ObjectMapper json, Clock clock,
                                         DataProperties props, DataMetrics metrics) {
        RollbackWriter writer = new RollbackWriter(playerStore, playerMapper, players, snapshots, txlog, jobs, opsIds,
                new TransactionTemplate(transactionManager), json, clock);
        return new RollbackJob.Deps(new RollbackPlanner(players, snapshots), writer, ownership, guild,
                new PaymentDivergenceGate(txlogQuery, ingest, props.retention().transactionLog(), clock), battleLocks, players,
                snapshots, jobs, props, metrics, json);
    }

    /** 整区回档与维护前快照共用：全服有哪些区、区停了没有，都要连合服映射一起看。 */
    @Bean
    public ZoneScope zoneScope(GatewayStore gatewayStore, DataSource dataSource) {
        return new ZoneScope(gatewayStore, new JdbcTemplate(dataSource));
    }

    @Bean
    public RollbackService rollbackService(RollbackJob.Deps deps, OpsJobService jobs, ZoneScope zoneScope,
                                           DataProperties props, Clock clock) {
        return new RollbackService(deps, jobs, zoneScope, props, clock);
    }

    /** 批量回收（data-ops-spec §5）：与回档共用归属栅栏、战斗锁闸与单飞槽；物品能不能叠加查物品表。 */
    @Bean
    public RecallService recallService(RecallPlanner planner, IngestCompleteness ingest, PersistedPlayerMapper players,
                                       PlayerSnapshotMapper snapshots, TransactionLogMapper txlog, PlayerStore playerStore,
                                       PlayerMapper playerMapper, OpsJobStore jobStore, OpsIds opsIds, AdminOwnership ownership,
                                       BattleLockGate battleLocks, OpsJobService jobs, DataMetrics metrics,
                                       PlatformTransactionManager transactionManager, ObjectMapper json, Clock clock,
                                       DataProperties props, @Value("${game.table-dir:config-data/tables}") String tableDir) {
        RecallWriter writer = new RecallWriter(playerStore, playerMapper, players, snapshots, txlog, jobStore, opsIds,
                new TransactionTemplate(transactionManager), json, clock);
        return new RecallService(planner, ingest, ConfigTables.load(Path.of(tableDir)),
                new RecallJob.Deps(writer, ownership, battleLocks, jobStore, metrics, json, props.ops().claimWait()), jobs, props,
                clock);
    }

    @Bean
    public ZoneSnapshotService zoneSnapshotService(PersistedPlayerMapper players, PlayerSnapshotMapper snapshots,
                                                   OpsIds opsIds, OpsJobService jobs, ZoneScope zoneScope,
                                                   PlatformTransactionManager transactionManager, Clock clock) {
        return new ZoneSnapshotService(players, snapshots, opsIds, jobs, zoneScope,
                new TransactionTemplate(transactionManager), clock);
    }
}
