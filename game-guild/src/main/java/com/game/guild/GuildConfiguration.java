package com.game.guild;

import com.alibaba.druid.pool.DruidDataSource;
import com.game.guild.activity.GuildActivityService;
import com.game.api.ContentGuardService;
import com.game.api.DubboGroups;
import com.game.api.FriendInternalService;
import com.game.api.SceneBattleService;
import com.game.api.TeamInternalService;
import com.game.api.asset.SceneAssetOpClients;
import com.game.api.proto.ReadPlayerTeamsRequest;
import com.game.api.proto.SceneNodeInfo;
import com.game.api.rpc.NodeRpcClients;
import com.game.proto.content_guard.CheckTextRequest;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import com.game.common.GameNamespace;
import com.game.common.deadline.Deadline;
import com.game.common.id.Snowflake;
import com.game.common.player.PlayerHomeZones;
import com.game.common.player.PlayerProfiles;
import com.game.common.release.ReleaseTrack;
import com.game.common.token.DubboCallAuth;
import com.game.common.workshard.LoopLiveness;
import com.game.common.workshard.WorkShard;
import com.game.contract.MessageIdRegistry;
import com.game.discovery.NodeDirectory;
import com.game.discovery.NodeIdLease;
import com.game.discovery.NodeTypes;
import com.game.discovery.RedisKeys;
import com.game.discovery.asset.AssetOpWakeSubscriber;
import com.game.discovery.location.PlayerLocationDirectory;
import com.game.discovery.location.SceneAssetLocator;
import com.game.discovery.presence.PlayerPresenceDirectory;
import com.game.discovery.presence.PlayerPushes;
import com.game.discovery.presence.PlayerSyncDigestWriter;
import com.game.discovery.workshard.LoopLivenessMeters;
import com.game.discovery.zone.MergedZoneCache;
import com.game.guild.asset.AssetOpAbandon;
import com.game.guild.asset.AssetOpCaller;
import com.game.guild.asset.AssetOpCleanup;
import com.game.guild.asset.AssetOpLoop;
import com.game.guild.asset.AssetOpSigner;
import com.game.guild.asset.GuildAssetRuntime;
import com.game.guild.asset.GuildAssetStore;
import com.game.guild.asset.JdbcGuildAssetStore;
import com.game.guild.asset.PersistedLedgerReader;
import com.game.guild.asset.SceneEndpointSweeper;
import com.game.guild.cache.ApplyPushCooldown;
import com.game.guild.cache.GuildCache;
import com.game.guild.cache.GuildCacheInvalidator;
import com.game.guild.cache.InvalidationOp;
import com.game.guild.cache.RedissonGuildCacheRedis;
import com.game.guild.dispatch.GuildDispatcher;
import com.game.guild.dispatch.GuildMethods;
import com.game.guild.dispatch.GuildWorkerPool;
import com.game.guild.id.GuildIds;
import com.game.guild.metrics.GuildMetrics;
import com.game.guild.presence.OnlineStatuses;
import com.game.guild.presence.PlayerNames;
import com.game.guild.push.GuildPushes;
import com.game.guild.quota.GuildApplyQuota;
import com.game.guild.rank.GuildRanks;
import com.game.guild.rank.RedissonGuildRankRedis;
import com.game.guild.rules.GuildLimits;
import com.game.guild.rules.GuildTableRules;
import com.game.guild.service.EconomyAssetEffects;
import com.game.guild.service.EconomyTables;
import com.game.guild.service.GuildAccess;
import com.game.guild.service.GuildEconomyService;
import com.game.guild.service.GuildInternalQueries;
import com.game.guild.service.GuildManageService;
import com.game.guild.service.GuildRankService;
import com.game.guild.service.GuildService;
import com.game.guild.service.GuildSnapshots;
import com.game.guild.service.GuildTableLookup;
import com.game.guild.service.GuildViews;
import com.game.guild.store.BackgroundTx;
import com.game.guild.store.EconomyStore;
import com.game.guild.store.EconomyTxHooks;
import com.game.guild.store.EmblemRefundOwedStore;
import com.game.guild.store.GuildActivityStore;
import com.game.guild.store.GuildData;
import com.game.guild.store.GuildStartupChecks;
import com.game.guild.store.GuildStore;
import com.game.guild.store.GuildTx;
import com.game.guild.store.JdbcEconomyStore;
import com.game.guild.store.JdbcGuildStore;
import com.game.guild.war.GuildWarRules;
import com.game.guild.war.GuildWarScenes;
import com.game.guild.war.GuildWarService;
import com.game.guild.war.GuildWarStore;
import com.game.pbmysql.TidbLayout;
import com.game.player.store.asset.PersistedAssetLedgerReader;
import com.game.proto.SyncDomain;
import com.game.proto.friend.BatchCheckSocialRelationsRequest;
import com.game.proto.friend.BatchCheckSocialRelationsResponse;
import com.game.proto.guild.GuildChangeKind;
import com.game.table.ConfigTables;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import javax.sql.DataSource;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.LivenessState;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;

/**
 * game-guild 的装配（guild-spec §7.1、§7.11；guild-economy-spec §7.7）。所有依赖显式经构造参数传入业务类；这里是唯一读配置、碰外部系统的地方。
 *
 * <p><b>启动顺序</b>（照基线 guild.go:85-393，每一步失败都拒启；顺序由 bean 依赖链钉住，Dubbo 在全部单例就绪之后才暴露）：
 * <ol>
 *   <li>配表校验（{@link GuildTableRules#validate} + {@link EconomyTables#validate}：经济四表含 Item 存在与 MaxBuyCount）——{@link #guildConfigTables}；</li>
 *   <li>只读核对全部表（{@link GuildSchema}；表由发布步骤 {@code --migrate} 建，常驻进程不建表）、数据库版本检查（MySQL ≥ 8.0.29 或 TiDB）、
 *       影响行数语义（{@code useAffectedRows=true}，带上限 upsert 依赖它）与全局插入守卫哨兵行——{@link #guildSchemaReady}；</li>
 *   <li>雪花租约（{@code NodeTypes.GUILD}，作用域 0；guild_id 与 op_id 共用，E6）——{@link #guildIdLease}；</li>
 *   <li>资产通道（{@code game.guild.asset-op.enabled}）：交叉校验（租约 + 间隔 &lt; 捐献截止，退避基数 ≤ 封顶）→ 签名器（缺
 *       {@code GAME_ASSET_OP_SECRET_GUILD} 或不足 32 字节即拒启）→ 定位 → 调用方 → 重投循环（未启动）→ 离线读账本（E8）；关闭时打一条 ERROR——
 *       {@link #guildAssetRuntime}；资产 Store 的终结回调（推送）在构造时绑定，先于循环与 Dubbo（{@link #guildAssetStore}）；</li>
 *   <li>从 MySQL 全量重建排行——{@link #guildRanks}；</li>
 *   <li>启动重投循环与清理（{@link GuildAssetRuntime}，SmartLifecycle），随后 Dubbo 在上下文刷新完成时暴露 GuildService 与 GuildInternalService。</li>
 * </ol>
 *
 * <p><b>关闭顺序</b>：Dubbo 先注销并等在途调用；然后停重投循环与清理（等 worker 落库）；工作线程池、落库执行器、循环 worker 池都以数据源与 Redis 为参数、
 * 并 {@code @DependsOn} 后台调度器与租约，所以 Spring 先排空它们，再关资产通道客户端、调度器（缓存失效后台重试、排行锁续期）、租约、Redis 与连接池。
 */
@Configuration(proxyBeanMethods = false)
public class GuildConfiguration {

    private static final Logger log = LoggerFactory.getLogger(GuildConfiguration.class);

    /**
     * guild_id 雪花 worker 的租约作用域。故意<b>不按 zone 分</b>（理由同 {@code NodeTypes.SCENE_GUID}）：guild_id 全服唯一，
     * 按 zone 各占 worker 号段会让不同 zone 的 game-guild 拿到同一个 worker、发出逐位相同的号。0 表示「全服」。
     */
    static final int GUILD_ID_LEASE_SCOPE = 0;
    static final Duration LEASE_TTL = Duration.ofSeconds(15);
    static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(10);
    /** 启动期版本检查的预算（基线 guild.go:124-130）。 */
    static final long VERSION_CHECK_BUDGET_MS = 5_000L;
    /** 启动期建哨兵行的预算（基线 guild.go:137-142；必须明显长于 GET_LOCK 的 5 s）。 */
    static final long INSERT_GUARD_BUDGET_MS = 10_000L;
    /** 启动期重建排行时 G10 全表扫的请求预算（语句超时仍受 game.guild.query-timeout 封顶）。 */
    static final long RANK_REBUILD_SCAN_BUDGET_MS = 30_000L;
    /** 资产通道客户端缓存的 Dubbo 应用名（进 URL，便于在 scene 日志里认出调用方）。 */
    static final String ASSET_CLIENT_APPLICATION = "game-guild-asset";
    /** 守旗阵抓拍的 Dubbo 应用名（与资产通道分开两份缓存：scene 上是两个服务）。 */
    static final String GARRISON_CLIENT_APPLICATION = "game-guild-garrison";
    /** 守旗阵抓拍引用的缺省超时；每次调用另按请求预算收紧（{@link GuildWarScenes}）。 */
    static final Duration GARRISON_CALL_TIMEOUT = Duration.ofSeconds(2);
    /** 周期收尾的间隔：待入账要尽快补发，其余步骤没活时只是一次索引扫描。 */
    static final Duration SWEEP_INTERVAL = Duration.ofSeconds(10);
    /** 一次清理的语句预算（基线每步 5 s）。 */
    static final long SWEEP_STEP_BUDGET_MS = 5_000L;
    /** 停服时等重投循环 / 清理做完手上那一行的上限（每行至多 op-budget 10 s 上限 + 余量）。 */
    static final Duration ASSET_STOP_TIMEOUT = Duration.ofSeconds(15);

    /** 启动期数据库检查通过的标记（版本串只进日志）；依赖它的 bean 一定排在版本检查与哨兵行之后。 */
    public record SchemaReady(String serverVersion) {
    }

    @Bean
    public MessageIdRegistry messageIdRegistry() {
        return MessageIdRegistry.loadFromClasspath();
    }

    @Bean
    public GuildMetrics guildMetrics(MeterRegistry meterRegistry) {
        return new GuildMetrics(meterRegistry);
    }

    // ================================================================ 启动第 1–2 步：配表与数据库

    /**
     * 第 1 步：加载并整体校验全部配置表，再按帮会规则校验 GuildRule[1] 与 GuildLevel、按经济规则校验 GuildDonate / GuildShop / Item 与资产参数列
     * （缺行或越界拒启，不降级成告警：捐献扣的是玩家的货币，表错了在运行期表现为不可逆的静默错误）。
     *
     * @param tableDir 配置表目录（导表器 .pb 产物）；相对进程工作目录，进程约定从仓库根目录启动，别处启动时用 {@code GAME_TABLE_DIR} 覆盖
     */
    @Bean
    public ConfigTables guildConfigTables(@Value("${game.table-dir:config-data/tables}") String tableDir) {
        ConfigTables tables = ConfigTables.load(Path.of(tableDir));
        GuildTableRules.validate(tables);
        EconomyTables.validate(tables);
        log.info("[guild] config tables passed validation: dir={} guildLevelRows={} guildDonateRows={} guildShopRows={}",
                Path.of(tableDir).toAbsolutePath().normalize(), tables.guildLevel().all().size(),
                tables.guildDonate().all().size(), tables.guildShop().all().size());
        return tables;
    }

    /** 帮会写事务的唯一基座：取连接按请求剩余预算限等（Druid {@code getConnection(long)}），指标钩子绑到 Micrometer。 */
    @Bean
    public GuildTx guildTx(DataSource dataSource, GuildProperties props, GuildMetrics metrics) {
        return new GuildTx(connections(dataSource), props.queryTimeoutCapSeconds(), metrics);
    }

    /**
     * 第 2 步：只读核对全部表（不符即拒启）、数据库版本下限（低于 MySQL 8.0.29、MariaDB、解析不出一律拒启）、影响行数语义（连接池漏了
     * {@code useAffectedRows=true} 时带上限的 upsert 「达上限」与「新插」都回 1，捐献次数与限购会被突破，拒启）与全局插入守卫哨兵行。
     * {@code guildConfigTables} 参数只为保证「配表校验通过之后才碰库」。
     */
    @Bean
    public SchemaReady guildSchemaReady(DataSource dataSource, GuildTx guildTx, ConfigTables guildConfigTables, GameNamespace gameNamespace) {
        GuildSchema.verify(dataSource);
        GuildStartupChecks checks = new GuildStartupChecks(guildTx, gameNamespace);
        String version = checks.checkServerVersion(Deadline.after(VERSION_CHECK_BUDGET_MS));
        log.info("[guild] database version {} is supported (TiDB, or MySQL 8.0.29 and later)", version);
        checks.checkAffectedRowsSemantics(Deadline.after(VERSION_CHECK_BUDGET_MS));
        checks.ensureGlobalInsertGuard(System.currentTimeMillis(), Deadline.after(INSERT_GUARD_BUDGET_MS));
        return new SchemaReady(version);
    }

    /** 4.5 填上的事务钩子：踢人 / 退帮 / 解散在同一事务里把本帮未决捐献的截止提前到 now（guild-economy-spec §2.9）。 */
    /** 测试直接装配入口（不依赖帮战表）。 */
    public GuildStore guildStore(GuildTx guildTx, SchemaReady guildSchemaReady) {
        return new JdbcGuildStore(guildTx, EconomyTxHooks.INSTANCE);
    }

    @Bean("guildStore")
    public GuildStore guildStore(GuildTx guildTx, SchemaReady guildSchemaReady, MergedZoneCache mergedZones,
                                 ObjectProvider<com.game.guild.war.GuildWarStore> warStoreProvider) {
        if (warStoreProvider.getIfAvailable() == null) {
            return new JdbcGuildStore(guildTx, EconomyTxHooks.INSTANCE)
                    .withTargetFence(com.game.guild.war.GuildWarStore.RoleFence.PLAYER_TABLE)
                    .withMergedZones(mergedZones::current);
        }
        com.game.guild.store.GuildTxHooks hooks = new com.game.guild.store.GuildTxHooks() {
            @Override
            public void accelerateDonationDeadlines(com.game.guild.store.GuildJdbc tx, long guildId,
                                                    java.util.List<Long> playerIds, long nowMs) throws SQLException {
                EconomyTxHooks.INSTANCE.accelerateDonationDeadlines(tx, guildId, playerIds, nowMs);
            }

            @Override
            public void accelerateDeadlinesOnDisband(com.game.guild.store.GuildJdbc tx, long guildId,
                                                     java.util.List<Long> memberIds, long nowMs) throws SQLException {
                EconomyTxHooks.INSTANCE.accelerateDeadlinesOnDisband(tx, guildId, memberIds, nowMs);
            }

            @Override
            public void deleteGuildActivityProgress(com.game.guild.store.GuildJdbc tx, long guildId) throws SQLException {
                EconomyTxHooks.INSTANCE.deleteGuildActivityProgress(tx, guildId);
            }

            @Override
            public void cleanupGuildWarGarrison(com.game.guild.store.GuildJdbc tx, long guildId,
                                                java.util.List<Long> playerIds) throws SQLException {
                com.game.guild.war.GuildWarStore.cleanupGarrisonTx(tx, guildId, playerIds);
            }

            @Override
            public long cleanupGuildWarOnDisband(com.game.guild.store.GuildJdbc tx, long guildId, long nowMs) throws SQLException {
                return com.game.guild.war.GuildWarStore.cleanupDisbandTx(tx, guildId, nowMs);
            }
        };
        return new JdbcGuildStore(guildTx, hooks)
                .withTargetFence(com.game.guild.war.GuildWarStore.RoleFence.PLAYER_TABLE)
                .withMergedZones(mergedZones::current);
    }

    /** 经济请求路径存储（捐献 / 兑换预留、升级、读页；GuildTx 事务基座）。 */
    @Bean
    public EconomyStore economyStore(GuildTx guildTx, SchemaReady guildSchemaReady) {
        return new JdbcEconomyStore(guildTx);
    }

    // ================================================================ 第 3 步：雪花租约

    @Bean(destroyMethod = "shutdownNow")
    public ScheduledExecutorService guildLeaseScheduler() {
        return Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("guild-lease").daemon(true).factory());
    }

    /**
     * 雪花 worker 租约（{@code NodeTypes.GUILD}，作用域 0，worker ∈ [1, {@value Snowflake#MAX_WORKER}]）：guild_id 与资产指令的 op_id 共用
     * （E6 / Q6；基线 op_id 只由号段发，Java 没有号段服务）。租约无效（Redis 中断、续期滞后超过 2/3 TTL，或已丢失）期间 {@link GuildIds} 拒绝发号，
     * 建帮 / 捐献 / 兑换回 14008（其余 RPC 不受影响）；Redis 恢复后续上原号，自动恢复。号被别的实例占走才算丢失，存活探针随即失败，由 K8s 换一个进程重新占号。
     */
    @Bean(destroyMethod = "close")
    public NodeIdLease guildIdLease(RedissonClient redis, RedisKeys redisKeys,
                                    @Qualifier("guildLeaseScheduler") ScheduledExecutorService guildLeaseScheduler,
                                    SchemaReady guildSchemaReady, ApplicationEventPublisher events) {
        return NodeIdLease.acquireRecoverable(redis, redisKeys, guildLeaseScheduler, NodeTypes.GUILD, GUILD_ID_LEASE_SCOPE, 1,
                Snowflake.MAX_WORKER, UUID.randomUUID().toString(), LEASE_TTL, () -> {
                    log.error("guild id worker taken by another instance: CreateGuild / DonateToGuild / BuyGuildShopGoods answer 14008 "
                            + "until this process is restarted");
                    AvailabilityChangeEvent.publish(events, this, LivenessState.BROKEN);
                });
    }

    @Bean
    public GuildIds guildIds(NodeIdLease guildIdLease) {
        log.info("[guild] snowflake worker={}, shared by guild ids and op ids", guildIdLease.nodeId());
        return new GuildIds(new Snowflake(guildIdLease.nodeId()), guildIdLease::isValid);
    }

    // ================================================================ Redis：缓存、排行、冷却

    /** 缓存失效的后台重试与排行维护锁续期共用的调度器（任务只发异步 Redis 命令，不阻塞）。 */
    @Bean(destroyMethod = "shutdownNow")
    public ScheduledExecutorService guildBackgroundScheduler() {
        return Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("guild-background").daemon(true).factory());
    }

    @Bean
    public GuildCache.CacheRedis guildCacheRedis(RedissonClient redis) {
        return new RedissonGuildCacheRedis(redis);
    }

    @Bean
    public GuildCacheInvalidator guildCacheInvalidator(GuildCache.CacheRedis guildCacheRedis, RedisKeys redisKeys,
                                                       GuildProperties props,
                                                       @Qualifier("guildBackgroundScheduler") ScheduledExecutorService background,
                                                       GuildMetrics metrics) {
        return new GuildCacheInvalidator(guildCacheRedis, redisKeys, props.cacheTtl(), background, metrics);
    }

    /** 帮会快照与玩家 → 帮会映射：回源读 MySQL（G9 + M11 / M5），快照转成 Java 自有 proto 存 Redis。 */
    @Bean
    public GuildCache guildCache(GuildCache.CacheRedis guildCacheRedis, RedisKeys redisKeys, GuildProperties props,
                                 GuildStore store, GuildCacheInvalidator invalidator, GuildMetrics metrics) {
        return new GuildCache(guildCacheRedis, redisKeys, props.cacheTtl(),
                (guildId, deadline) -> store.loadGuild(guildId, deadline).map(GuildSnapshots::toSnapshot).orElse(null),
                store::playerGuildId, invalidator, metrics,true);
    }

    /** 不停服合服的映射：帮会行里记的一直是原始区，凡按区比较、分榜或给客户端看都先折合成最终区。读不到就起不来。 */
    @Bean(destroyMethod = "close")
    public MergedZoneCache mergedZoneCache(DataSource dataSource, MeterRegistry meterRegistry) {
        return new MergedZoneCache(dataSource, meterRegistry);
    }

    /**
     * 第 5 步：从 MySQL 全量重建全服榜与全部区榜（每次启动都跑，失败拒启；金丝雀副本不重建，那是稳定副本的事）。{@code guildIdLease} 与 {@code guildAssetRuntime} 参数只为钉住
     * 「租约与资产通道装配之后才重建」的顺序。
     */
    @Bean
    public GuildRanks guildRanks(RedissonClient redis, RedisKeys redisKeys,
                                 @Qualifier("guildBackgroundScheduler") ScheduledExecutorService background,
                                 GuildMetrics metrics, GuildStore store, NodeIdLease guildIdLease,
                                 GuildAssetRuntime guildAssetRuntime, MergedZoneCache mergedZones) {
        GuildRanks ranks = new GuildRanks(new RedissonGuildRankRedis(redis), redisKeys, background, metrics, mergedZones::current);
        if (!ReleaseTrack.fromEnv().runsGlobalBackgroundWork()) {
            log.info("[guild] canary replica: the startup rank rebuild is left to the stable replicas");
            return ranks;
        }
        GuildRanks.RebuildResult rebuilt = ranks.rebuild(store.allVersionedGuildScores(Deadline.after(RANK_REBUILD_SCAN_BUDGET_MS)),
                guildIds -> store.guildScores(guildIds, Deadline.after(RANK_REBUILD_SCAN_BUDGET_MS)), System.currentTimeMillis());
        log.info("[guild] guild ranks rebuilt from MySQL: guilds={} zones={} corrected={}", rebuilt.guilds(), rebuilt.zones(),
                rebuilt.corrected());
        return ranks;
    }

    @Bean
    public ApplyPushCooldown guildApplyPushCooldown(RedissonClient redis, RedisKeys redisKeys) {
        return ApplyPushCooldown.redisson(redis, redisKeys);
    }

    // ================================================================ 在线、名字、归属区、推送

    @Bean
    public PlayerPresenceDirectory playerPresenceDirectory(RedissonClient redis, RedisKeys redisKeys) {
        return new PlayerPresenceDirectory(redis, redisKeys);
    }

    @Bean
    public PlayerPushes playerPushes(RedissonClient redis, RedisKeys redisKeys, PlayerPresenceDirectory presence) {
        return new PlayerPushes(redis, redisKeys, presence);
    }

    /** 只读 {@code game.player}（展示名与归属区；这张表不归 game-guild 所有）。 */
    @Bean
    public PlayerProfiles playerProfiles(DataSource dataSource, GuildProperties props) {
        return new PlayerProfiles(connections(dataSource), props.queryTimeoutCapSeconds());
    }

    @Bean
    public PlayerSyncDigestWriter playerSyncDigestWriter(RedissonClient redis, RedisKeys keys, MeterRegistry registry) {
        return new PlayerSyncDigestWriter(redis, keys, "guild", registry);
    }

    @Bean
    public GuildPushes guildPushes(PlayerPushes pushes, PlayerSyncDigestWriter syncDigests, GuildMetrics metrics,
                                   GuildProperties props, MessageIdRegistry registry) {
        return new GuildPushes(pushes::pushToPlayers, metrics,
                registry.requireId(GuildMethods.SERVICE, GuildMethods.NOTIFY_GUILD_CHANGED),
                registry.requireId(GuildMethods.SERVICE, GuildMethods.NOTIFY_GUILD_WAR_ALERT),
                props.pushTimeout(), syncDigests::bump);
    }

    // ================================================================ 第 4 步：资产指令账本与通道

    /** 资产指令后台写的事务基座（RC；1213 / 9007 / 1205 都重跑；子预算取调用方给的 settle 截止）。 */
    @Bean
    public BackgroundTx guildBackgroundTx(DataSource dataSource, GuildProperties props) {
        return new BackgroundTx(connections(dataSource), props.queryTimeoutCapSeconds(), BackgroundTx.Listener.NONE);
    }

    /** 资产 Store 提交后的副作用：失效缓存、orphan / 清理计数、后台终结推送（基线 OnFinalized，必须先于循环与 Dubbo 绑定）。 */
    @Bean
    public EconomyAssetEffects economyAssetEffects(GuildCacheInvalidator invalidator, GuildCache cache, GuildPushes pushes,
                                                   GuildMetrics metrics) {
        return new EconomyAssetEffects(invalidator, cache, pushes, metrics);
    }

    /** 资产指令账本的后台 Store：无条件建（升级、读页、清理、内部查询都不依赖通道开关，guild.go:235-245）。 */
    @Bean
    public GuildAssetStore guildAssetStore(DataSource dataSource, BackgroundTx guildBackgroundTx,
                                           EconomyAssetEffects economyAssetEffects, SchemaReady guildSchemaReady,
                                           RedissonClient redis, RedisKeys keys, MergedZoneCache mergedZones) throws SQLException {
        return new JdbcGuildAssetStore(guildBackgroundTx, economyAssetEffects,
                new com.game.guild.asset.RedissonTerminalCleanupWatermark(redis, keys), TidbLayout.onTiDb(dataSource))
                .withMergedZones(mergedZones::current);
    }

    @Bean
    public EconomyTables.Lookup economyTables(ConfigTables guildConfigTables) {
        return EconomyTables.Lookup.of(() -> guildConfigTables);
    }

    /**
     * 同步投递的落库执行器（{@code guild-asset-settle}，有界；700 ms 自有预算的阻塞 JDBC）：满了 → 那一行不落库、留在 PENDING，插行租约到期后由循环
     * 用同一 seq 重投（scene 只读答复）。以数据源与 Redis 为参数、依赖后台调度器：销毁时先排空它，再关这些。
     */
    @Bean(destroyMethod = "close")
    @DependsOn({"guildBackgroundScheduler"})
    public GuildWorkerPool guildAssetSettlePool(GuildProperties props, DataSource dataSource, RedissonClient redis) {
        return new GuildWorkerPool(GuildWorkerPool.ASSET_SETTLE_NAME, props.workerThreads(), props.workerQueueCapacity(),
                DRAIN_TIMEOUT);
    }

    /** 重投循环的 worker 池（{@code guild-asset-worker}，线程数 = workers：每副本同时在途的资产 RPC 上限）。 */
    @Bean(destroyMethod = "close")
    @DependsOn({"guildBackgroundScheduler"})
    public GuildWorkerPool guildAssetWorkerPool(GuildProperties props, DataSource dataSource, RedissonClient redis) {
        GuildProperties.AssetOp assetOp = props.assetOp();
        return new GuildWorkerPool(GuildWorkerPool.ASSET_WORKER_NAME, assetOp.workers(), assetOp.workers(), DRAIN_TIMEOUT);
    }

    /** 资产调用 durable 重查的定时器（只做「到点完成一个 future」，不阻塞）。 */
    @Bean(destroyMethod = "shutdownNow")
    public ScheduledExecutorService guildAssetTimer() {
        return Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("guild-asset-timer").daemon(true).factory());
    }

    /**
     * 资产通道的 Dubbo 客户端缓存（按 scene 节点直连、{@code retries = 0}、单次 800 ms）：Dubbo 模型在第一次调用时才建（那时 Spring 的 Dubbo 早已初始化，
     * 不会抢走进程的缺省框架模型）。节点从目录消失 / 换实例时由定位结果驱动重建，进程退出时整体销毁。
     */
    @Bean(destroyMethod = "close")
    public SceneAssetOpClients sceneAssetOpClients() {
        return new SceneAssetOpClients(ASSET_CLIENT_APPLICATION);
    }

    /**
     * 资产通道的运行件（第 4 步）。{@code enabled = false}：不建签名器 / 定位 / 循环，捐献 / 兑换回 14026，打一条 ERROR（基线 guild.go:256-281）。
     * 开启时任何一步失败都拒启：交叉校验、签名器（缺密钥）、循环参数（含退避基数取自配表 GuildRule.asset_op_retry_base_ms）。
     * 清理按自己的开关（与通道互相独立）。
     */
    @Bean(initMethod = "start", destroyMethod = "close")
    public com.game.discovery.workshard.RedisWorkShardMembership guildWorkShardMembership(
            RedissonClient redis, RedisKeys redisKeys,
            @org.springframework.beans.factory.annotation.Value("${game.zone-id:0}") int zoneId,
            @org.springframework.beans.factory.annotation.Value("${game.instance-id:}") String configuredInstanceId) {
        String instanceId = configuredInstanceId == null || configuredInstanceId.isBlank()
                ? "guild-" + java.util.UUID.randomUUID()
                : configuredInstanceId.strip();
        return new com.game.discovery.workshard.RedisWorkShardMembership(redis, redisKeys, "guild", zoneId, instanceId);
    }

    @Bean
    public GuildAssetRuntime guildAssetRuntime(GuildProperties props, ConfigTables guildConfigTables, GuildAssetStore store,
                                               DataSource dataSource, RedissonClient redis, RedisKeys redisKeys,
                                               GuildMetrics metrics,
                                               @Qualifier("guildAssetSettlePool") GuildWorkerPool settlePool,
                                               @Qualifier("guildAssetWorkerPool") GuildWorkerPool workerPool,
                                               @Qualifier("guildAssetTimer") ScheduledExecutorService timer,
                                               SceneAssetOpClients clients, NodeIdLease guildIdLease,
                                               com.game.discovery.workshard.RedisWorkShardMembership shards,
                                               io.micrometer.core.instrument.MeterRegistry meterRegistry) {
        GuildProperties.AssetOp cfg = props.assetOp();
        AssetOpLoop loop = null;
        SceneEndpointSweeper sweeper = null;
        AssetOpWakeSubscriber wake = null;
        AssetOpAbandon abandon = null;
        if (cfg.enabled()) {
            EconomyTables.validateAssetOpTiming(guildConfigTables, cfg.lease(), cfg.reconcileInterval(), cfg.maxBackoff());
            AssetOpSigner signer = AssetOpSigner.fromEnvironment();
            NodeDirectory<SceneNodeInfo> scenes = new NodeDirectory<>(redis, redisKeys, NodeTypes.SCENE, SceneNodeInfo.parser());
            SceneAssetLocator locator = new SceneAssetLocator(new PlayerLocationDirectory(redis, redisKeys), scenes, metrics::resolved);
            SceneEndpointSweeper tracker = new SceneEndpointSweeper(scenes::list, clients);
            sweeper = tracker;
            // 定位每找到一个节点就登记：节点从目录消失 / 换实例后由清扫销毁它的客户端（基线 watcher 删连接，svc/asset_op.go:166-170）
            AssetOpCaller.Locator tracked = playerId -> locator.resolveAsync(playerId).thenApply(resolution -> {
                if (resolution instanceof SceneAssetLocator.Found found) {
                    tracker.track(found.endpoint());
                }
                return resolution;
            });
            AssetOpCaller caller = new AssetOpCaller(tracked, clients::call, signer, timer, System::currentTimeMillis, metrics);
            AssetOpLoop.Config loopConfig = new AssetOpLoop.Config(cfg.reconcileInterval(), cfg.reconcileBatch(), cfg.workers(),
                    cfg.lease(), cfg.opBudget(), EconomyTables.assetOpRetryBaseMs(guildConfigTables), cfg.maxBackoff(),
                    cfg.poisonDelay(), cfg.ledgerReadMinAttempts(), cfg.offlineAfterAttempts(), cfg.offlineBackoff());
            AssetOpLoop redelivery = new AssetOpLoop(loopConfig, store, caller, PersistedLedgerReader.of(dataSource), metrics,
                    System::currentTimeMillis, workerPool, settlePool, new SecureRandom(),
                    () -> ThreadLocalRandom.current().nextDouble());
            loop = redelivery;
            WorkShard.Membership membership = shards == null ? null : shards.membership();
            long wakeBudgetMs = Math.max(GuildLimits.ASSET_WAKE_BUDGET_MS, 2 * cfg.opBudget().toMillis());
            wake = new AssetOpWakeSubscriber(redis, redisKeys, "guild",
                    shard -> membership == null || membership.owns(WorkShard.shardKey("guild_asset_op", shard)),
                    GuildLimits.ASSET_WAKE_CONCURRENCY, playerId -> redelivery.wakePlayer(playerId, Deadline.after(wakeBudgetMs)),
                    metrics);
            if (!cfg.abandonAfter().isZero()) {
                abandon = new AssetOpAbandon(redelivery, store, new PersistedAssetLedgerReader(dataSource,
                        Duration.ofMillis(GuildLimits.ASSET_LEDGER_READ_TIMEOUT_MS))::readWithOwner, membership, cfg.abandonAfter(),
                        cfg.abandonSafetyGap(), metrics, System::currentTimeMillis);
            }
            if (shards != null) {
                loop.withWorkShard(shards.membership());
                if (meterRegistry != null) {
                    com.game.discovery.workshard.LoopLivenessMeters.bindOwnedShards(
                            meterRegistry, "guild", "guild_asset_op", shards.membership());
                }
            }
            if (meterRegistry != null) {
                loop.withLiveness(com.game.discovery.workshard.LoopLivenessMeters.bind(
                        meterRegistry, new com.game.common.workshard.LoopLiveness("guild", "asset_reconcile")));
                loop.withPendingAgeFreshness(com.game.discovery.workshard.GaugeFreshness.expect(
                        meterRegistry, "guild.assetop_pending_age", Duration.ofMinutes(5)));
            }
            log.info("[guild] asset channel is on: caller=guild, signing secret from GAME_ASSET_OP_SECRET_GUILD, scenes located through {}location"
                    + " and the scene node directory, committed ledgers read for offline players, work split over 64 shards", redisKeys.prefix());
        } else {
            log.error("[guild] asset channel is off (game.guild.asset-op.enabled=false): donations and shop purchases answer 14026 and write nothing;"
                    + " upgrades, the two read pages, cleanup and internal queries still work");
        }
        AssetOpCleanup cleanup = null;
        boolean stable = ReleaseTrack.fromEnv().runsGlobalBackgroundWork();
        if (cfg.cleanupEnabled() && stable) {
            cleanup = new AssetOpCleanup(store, cfg.cleanupInterval(), cfg.terminalRetention(), cfg.counterRetention(),
                    System::currentTimeMillis);
            if (meterRegistry != null) {
                cleanup.withLiveness(com.game.discovery.workshard.LoopLivenessMeters.bind(
                        meterRegistry, new com.game.common.workshard.LoopLiveness("guild", "asset_cleanup", cfg.cleanupInterval())));
            }
            if (cfg.enabled() && shards != null) {
                if (meterRegistry != null) {
                    com.game.discovery.workshard.LoopLivenessMeters.bindOwnedShards(
                            meterRegistry, "guild", "guild_asset_cleanup", shards.membership());
                }
                cleanup.withWorkShard(shards.membership());
            }
        } else {
            log.info("[AssetOp] ledger cleanup does not run on this replica: cleanup-enabled={} stable-track={}", cfg.cleanupEnabled(), stable);
        }
        return new GuildAssetRuntime(loop, cleanup, sweeper, wake, abandon, ASSET_STOP_TIMEOUT);
    }

    // ================================================================ 服务

    @Bean
    public GuildTableLookup guildTableLookup(ConfigTables guildConfigTables) {
        return GuildTableLookup.of(() -> guildConfigTables);
    }

    /**
     * 归属区读 player.zone_id 并折合成最终区（D3；game-common 的 {@link PlayerHomeZones}，与组队、聚宝斋共用，单次上限 1500 ms）。
     * expected_guild_id 栅栏的计数记到 {@link GuildMetrics}（{@code game_guild_expected_guild_total}，mmorpg client-request-ordering.md O14）。
     */
    @Bean
    public GuildAccess guildAccess(GuildCache cache, GuildCacheInvalidator invalidator, GuildMetrics metrics, DataSource source,
                                   MergedZoneCache mergedZones) {
        return new GuildAccess(cache, new PlayerHomeZones(source, Duration.ofMillis(GuildLimits.HOME_ZONE_LOOKUP_TIMEOUT_MS)),
                invalidator, metrics, mergedZones::current);
    }

    @Bean
    public GuildViews guildViews(PlayerPresenceDirectory presence, PlayerProfiles profiles, GuildMetrics metrics,
                                 GuildProperties props, GuildTableLookup tables, GuildStore store, MergedZoneCache mergedZones) {
        return new GuildViews(new OnlineStatuses(presence::findAllAsync, props.onlineLookupTimeout(), metrics),
                new PlayerNames(profiles::loadStrictOnce, metrics), tables, store::countLiveApplications,
                System::currentTimeMillis, mergedZones::current);
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "game.guild.content-guard-enabled", havingValue = "true")
    static class ContentGuardClientConfiguration {
        @DubboReference(group = DubboGroups.CONTENT_GUARD, url = "${game.dubbo.content-guard-url:}", check = false, timeout = 1500, retries = 0,
                parameters = {org.apache.dubbo.remoting.Constants.HEARTBEAT_KEY, com.game.api.rpc.DubboReconnectParameters.HEARTBEAT_MS,
                        org.apache.dubbo.remoting.Constants.LEAST_RECONNECT_DURATION_KEY, com.game.api.rpc.DubboReconnectParameters.LEAST_RECONNECT_MS})
        private ContentGuardService contentGuard;

        @Bean
        public GuildService.TextGuard guildTextGuard() {
            return (scene, playerId, text) -> contentGuard.checkText(CheckTextRequest.newBuilder()
                    .setScene(scene).setPlayerId(playerId).setText(text).build());
        }
    }

    @Bean
    public GuildService guildService(GuildStore store, GuildCache cache, GuildAccess access, GuildViews views,
                                     GuildRanks ranks, GuildPushes pushes, GuildIds guildIds, GuildTableLookup tables,
                                     ObjectProvider<GuildService.TextGuard> textGuardProvider, GuildWarService war,
                                     @Value("${game.run-mode:prod}") String runMode) {
        return new GuildService(store, cache, access, views, ranks, pushes, guildIds::nextId, tables,
                System::currentTimeMillis,
                resolveTextGuard(textGuardProvider.getIfAvailable(), com.game.common.RunMode.parse(runMode)),
                war::announceForfeitedFeud);
    }

    static GuildService.TextGuard resolveTextGuard(GuildService.TextGuard configured, com.game.common.RunMode runMode) {
        if (configured != null || runMode != com.game.common.RunMode.PROD) {
            return configured;
        }
        log.warn("[guild] game.guild.content-guard-enabled is off in prod, every guild name and announcement will be refused");
        return (scene, playerId, text) -> {
            throw new IllegalStateException("content guard disabled in prod");
        };
    }

    @Bean
    public GuildApplyQuota guildApplyQuota(RedissonClient redis, RedisKeys keys, GuildProperties props,
                                          io.micrometer.core.instrument.MeterRegistry meters) {
        return GuildApplyQuota.redisson(redis, keys, props.applyPerMinute(), meters);
    }

    @Bean
    public GuildManageService guildManageService(GuildStore store, GuildCache cache, GuildAccess access, GuildViews views,
                                                 GuildPushes pushes, ApplyPushCooldown cooldown, GuildTableLookup tables,
                                                 GuildApplyQuota applicationQuota) {
        return new GuildManageService(store, cache, access, views, pushes, cooldown::tryMark, tables,
                System::currentTimeMillis, applicationQuota::tryAcquire);
    }

    @Bean
    public GuildRankService guildRankService(GuildRanks ranks, GuildCache cache, GuildAccess access, GuildViews views) {
        return new GuildRankService(ranks, cache, access, views);
    }

    /** 帮会经济五个 RPC；op_id 与 guild_id 同一个雪花（E6），插行租约 = {@code game.guild.asset-op.lease}。 */
    @Bean
    public GuildEconomyService guildEconomyService(EconomyStore economyStore, GuildCache cache, GuildAccess access,
                                                   GuildViews views, EconomyTables.Lookup economyTables, GuildPushes pushes,
                                                   GuildMetrics metrics, GuildIds guildIds, GuildAssetRuntime guildAssetRuntime,
                                                   GuildProperties props,
                                                   @Qualifier("guildWorkerPool") GuildWorkerPool guildWorkerPool) {
        return new GuildEconomyService(economyStore, cache, access, views, economyTables, pushes, metrics, guildIds::nextId,
                new SecureRandom(), guildAssetRuntime.loop().orElse(null), props.assetOp().lease(), guildWorkerPool,
                System::currentTimeMillis);
    }

    /** 内部查询（回档闸用；与通道开关无关，保留期取 {@code game.guild.asset-op.terminal-retention}）。SQL 在 guild-worker 上跑。 */
    @Bean
    public GuildInternalQueries guildInternalQueries(GuildAssetStore store, GuildProperties props,
                                                     @Qualifier("guildWorkerPool") GuildWorkerPool guildWorkerPool,
                                                     GuildMetrics metrics) {
        return new GuildInternalQueries(store, props.assetOp().terminalRetention(), guildWorkerPool, metrics,
                System::currentTimeMillis, props.requestBudget().toMillis());
    }

    // ================================================================ 派发

    /**
     * 依赖后台调度器与租约、并以数据源为参数（只为钉住销毁顺序）：Spring 按依赖逆序销毁，工作池先排空（排空中的请求还会用到失效重试调度器、
     * 发号租约、MySQL 连接池），之后它们才关。
     */
    @Bean(destroyMethod = "close")
    @DependsOn({"guildBackgroundScheduler", "guildIdLease"})
    public GuildWorkerPool guildWorkerPool(GuildProperties props, DataSource dataSource) {
        return new GuildWorkerPool(props.workerThreads(), props.workerQueueCapacity(), DRAIN_TIMEOUT);
    }

    /** 帮战改了帮会战功、资金或成员的贡献，提交后要失效帮会快照。 */
    @Bean
    public GuildWarStore guildWarStore(DataSource dataSource, SchemaReady guildSchemaReady, GuildCacheInvalidator invalidator,
                                       MergedZoneCache mergedZones) {
        return new GuildWarStore(dataSource)
                .withRoleFence(GuildWarStore.RoleFence.PLAYER_TABLE)
                .withMergedZones(mergedZones::current)
                .onGuildCommitted(guildId -> invalidator.afterCommit(InvalidationOp.ASSET_FINALIZE, guildId,
                        Deadline.after(300)));
    }

    /** 守旗阵登记时直连玩家所在 scene 抓拍养成。 */
    @Bean(destroyMethod = "close")
    public NodeRpcClients<SceneBattleService> guildGarrisonClients() {
        return new NodeRpcClients<>(GARRISON_CLIENT_APPLICATION, SceneBattleService.class, DubboGroups.SCENE_BATTLE,
                GARRISON_CALL_TIMEOUT, "guild-garrison-connect");
    }

    /** 帮战要问的两个服务：参战名单按此刻的队伍定，好友之间不许互挂追杀令。问不到一律抛，不当成「没组队」「不是好友」。 */
    @Configuration(proxyBeanMethods = false)
    static class WarPeerClientConfiguration {
        @DubboReference(group = DubboGroups.TEAM, url = "${game.dubbo.team-url:}", check = false, timeout = 1500, retries = 0,
                parameters = {org.apache.dubbo.remoting.Constants.HEARTBEAT_KEY, com.game.api.rpc.DubboReconnectParameters.HEARTBEAT_MS,
                        org.apache.dubbo.remoting.Constants.LEAST_RECONNECT_DURATION_KEY, com.game.api.rpc.DubboReconnectParameters.LEAST_RECONNECT_MS})
        private TeamInternalService teams;

        @DubboReference(group = DubboGroups.FRIEND, url = "${game.dubbo.friend-url:}", check = false, timeout = 1000, retries = 0,
                parameters = {org.apache.dubbo.remoting.Constants.HEARTBEAT_KEY, com.game.api.rpc.DubboReconnectParameters.HEARTBEAT_MS,
                        org.apache.dubbo.remoting.Constants.LEAST_RECONNECT_DURATION_KEY, com.game.api.rpc.DubboReconnectParameters.LEAST_RECONNECT_MS})
        private FriendInternalService friends;

        @Bean
        public GuildWarService.TeamLookup guildWarTeams() {
            return (playerIds, d) -> {
                Map<Long, GuildWarService.Team> out = new HashMap<>();
                d.await(teams.readPlayerTeams(ReadPlayerTeamsRequest.newBuilder().addAllPlayerIds(playerIds).build()), "guild war player teams")
                        .getTeamsMap().forEach((playerId, team) ->
                                out.put(playerId, new GuildWarService.Team(team.getLeaderId(), team.getMemberIdsList())));
                return out;
            };
        }

        @Bean
        public GuildWarService.FriendLookup guildWarFriends() {
            return (playerId, otherPlayerId, d) -> {
                BatchCheckSocialRelationsResponse reply = d.await(friends.batchCheckSocialRelations(BatchCheckSocialRelationsRequest.newBuilder()
                        .addSideAPlayerIds(playerId).addSideBPlayerIds(otherPlayerId).build()), "guild war friend relation");
                if (reply.getErrorMessage().getId() != 0) {
                    throw new IllegalStateException("friend relation is unavailable: tip=" + reply.getErrorMessage().getId());
                }
                return reply.getAllAreFriends();
            };
        }
    }

    /** 队伍、好友、战锁、位置、在线读不到都抛出去，不当成「没组队」「没在打」「不在线」；昵称与等级读不到留空：昵称由客户端补占位，等级按「读不到」处理。 */
    @Bean
    public GuildWarService guildWarService(GuildWarStore warStore, GuildStore store, GuildAssetRuntime guildAssetRuntime, GuildProperties props,
                                           ConfigTables guildConfigTables,
                                           ObjectProvider<com.game.guild.activity.GuildActivityRuntime> activityRuntimeProvider,
                                           RedissonClient redis, RedisKeys redisKeys, NodeRpcClients<SceneBattleService> guildGarrisonClients,
                                           PlayerPresenceDirectory presence, GuildPushes pushes, PlayerProfiles profiles, GuildIds guildIds,
                                           GuildWarService.TeamLookup guildWarTeams, GuildWarService.FriendLookup guildWarFriends,
                                           MergedZoneCache mergedZones) {
        GuildWarRules.validate(guildConfigTables);
        com.game.guild.activity.GuildActivityRuntime runtime = activityRuntimeProvider.getIfAvailable();
        GuildWarScenes scenes = new GuildWarScenes(redis, redisKeys, guildGarrisonClients);
        GuildWarService.GuildLookup guilds = new GuildWarService.GuildLookup() {
            @Override
            public Optional<GuildData> findByPlayer(long playerId, Deadline d) {
                return findByGuildId(store.playerGuildId(playerId, d), d);
            }

            @Override
            public Optional<GuildData> findByGuildId(long guildId, Deadline d) {
                return guildId == 0 ? Optional.empty() : store.loadGuild(guildId, d);
            }
        };
        GuildWarService service = new GuildWarService(warStore, new GuildWarService.Ports(guilds,
                runtime == null ? null : runtime::startGuildWarBattle, guildWarTeams, guildWarFriends, scenes, scenes,
                (ids, d) -> Deadline.after(props.onlineLookupTimeout().toMillis()).earlierOf(d)
                        .await(presence.findAllAsync(ids), "online players").keySet(),
                scenes, (ids, d) -> profilesOf(profiles, ids, d), mergedZones::current, pushes::notifyWarAlert,
                (guildId, participants) -> pushes.notify(GuildChangeKind.GUILD_CHANGE_KIND_WAR_UPDATED, guildId, 0L, 0L, participants),
                players -> pushes.bumpDigest(players, SyncDomain.SYNC_DOMAIN_GUILD),
                guildAssetRuntime.loop().orElse(null)),
                () -> guildConfigTables, guildIds::nextId, System::currentTimeMillis, props.assetOp().lease());
        if (runtime != null) {
            runtime.setGuildWarSettler(service::settleBattleResult);
        }
        return service;
    }

    /**
     * 各步每轮的行数照基线：到期追杀令与灵脉分红 100、待入账 64、对局与追杀令每张表 200、历练 50。积压读数放最后，报的是这一轮收尾之后还剩多少。
     * 金丝雀副本只收自己的空闲连接，其余作用于全服，归稳定副本（主仓 {@code docs/design/release-track-gray-canary.md} §2.5）。
     */
    @Bean(destroyMethod = "close")
    public AutoCloseable guildSweeper(GuildWarService war, GuildActivityStore activities,
                                      com.game.guild.activity.GuildActivityRuntime activityRuntime,
                                      NodeRpcClients<SceneBattleService> guildGarrisonClients,
                                      BackgroundTx guildBackgroundTx, GuildIds guildIds, MeterRegistry meterRegistry,
                                      GuildRanks ranks, GuildStore store,
                                      @Qualifier("guildBackgroundScheduler") ScheduledExecutorService background,
                                      @Qualifier("guildWorkerPool") GuildWorkerPool guildWorkerPool) {
        Map<String, GuildSweeper.Step> steps = new LinkedHashMap<>();
        steps.put("garrison_clients", () -> guildGarrisonClients.evictIdle(NodeRpcClients.DEFAULT_IDLE_TIMEOUT));
        if (ReleaseTrack.fromEnv().runsGlobalBackgroundWork()) {
            addFleetSteps(steps, war, activities, activityRuntime, guildBackgroundTx, guildIds, meterRegistry, ranks, store);
        }
        return new GuildSweeper(steps, guildWorkerPool, LoopLivenessMeters.bind(meterRegistry, new LoopLiveness("guild", "sweep")),
                background, SWEEP_INTERVAL);
    }

    private static void addFleetSteps(Map<String, GuildSweeper.Step> steps, GuildWarService war, GuildActivityStore activities,
                                      com.game.guild.activity.GuildActivityRuntime activityRuntime,
                                      BackgroundTx guildBackgroundTx, GuildIds guildIds, MeterRegistry meterRegistry, GuildRanks ranks,
                                      GuildStore store) {
        EmblemRefundOwedStore emblemRefunds = new EmblemRefundOwedStore(guildBackgroundTx, GuildWarStore.RoleFence.PLAYER_TABLE);
        GuildBacklogGauges backlog = new GuildBacklogGauges(guildBackgroundTx, meterRegistry);
        steps.put("war_bounty_expiry", () -> war.expireDueBounties(100));
        steps.put("war_dividends", () -> war.accrueDueLeylineDividends(100));
        steps.put("war_credit_owed", () -> war.convertOwedCredits(64));
        steps.put("emblem_refund_owed", () -> emblemRefunds.convertDue(guildIds::nextId, System::currentTimeMillis,
                Deadline.after(SWEEP_STEP_BUDGET_MS)));
        steps.put("war_purge", () -> war.purgeExpiredRows(200));
        steps.put("trial_purge", () -> activities.purgeEndedTrials(System.currentTimeMillis(), 50, Deadline.after(SWEEP_STEP_BUDGET_MS)));
        steps.put("result_replay", () -> activityRuntime.replayQuarantined(Deadline.after(SWEEP_STEP_BUDGET_MS)));
        steps.put("result_quarantine_purge", () -> activities.purgeQuarantined(System.currentTimeMillis(), 200, Deadline.after(SWEEP_STEP_BUDGET_MS)));
        steps.put("merged_zone_ranks", () -> {
            Deadline d = Deadline.after(SWEEP_STEP_BUDGET_MS);
            int moved = ranks.foldMergedZones(ids -> store.guildScores(ids, d), System.currentTimeMillis(), d);
            if (moved > 0) {
                log.info("[guild] guild rank entries moved from merged zones to their final zone: moved={}", moved);
            }
        });
        steps.put("backlog_gauges", () -> backlog.refresh(System.currentTimeMillis(), Deadline.after(SWEEP_STEP_BUDGET_MS)));
    }

    private static Map<Long, PlayerProfiles.Profile> profilesOf(PlayerProfiles profiles, Collection<Long> playerIds, Deadline d) {
        try {
            return profiles.loadStrictOnce(new ArrayList<>(playerIds), d);
        } catch (RuntimeException e) {
            log.warn("[guild-war] player profiles are unavailable, names are shown as placeholders and levels are unknown: {}", e.toString());
            return Map.of();
        }
    }

    @Bean
    public com.game.guild.jianghu.GuildJianghuGrudgeService guildJianghuGrudgeService(
            GuildTx guildTx,
            BackgroundTx guildBackgroundTx,
            SchemaReady guildSchemaReady,
            GuildStore store,
            ObjectProvider<com.game.guild.activity.GuildActivityRuntime> activityRuntimeProvider) {
        com.game.guild.jianghu.GuildJianghuGrudgeService service =
                new com.game.guild.jianghu.GuildJianghuGrudgeService(guildTx, guildBackgroundTx, store::playerGuildId);
        com.game.guild.activity.GuildActivityRuntime runtime = activityRuntimeProvider.getIfAvailable();
        if (runtime != null) {
            runtime.setJianghuGrudgeSettler(service::recordDuelResult);
        }
        return service;
    }

    @Bean
    public GuildDispatcher guildDispatcher(MessageIdRegistry registry, GuildService guilds, GuildManageService manage,
                                           GuildRankService ranks, GuildEconomyService economy, GuildActivityService activities,
                                           com.game.guild.war.GuildWarService war,
                                           com.game.guild.jianghu.GuildJianghuGrudgeService jianghuGrudge,
                                           @Qualifier("guildWorkerPool") GuildWorkerPool guildWorkerPool, GuildMetrics metrics,
                                           GuildProperties props, DataSource dataSource) {
        GuildDispatcher dispatcher = new GuildDispatcher(registry, guilds, manage, ranks, economy, activities, war, jianghuGrudge,
                guildWorkerPool, metrics, props.requestBudget().toMillis())
                .withReadOnlyOwnerCheck(com.game.common.player.PlayerSessionAuthority.readOnlyChecker(dataSource, 2));
        log.info("[guild] message ids handled here: core={} economy={} activity={} war={} jianghu={} refused={} requestBudget={} cacheTtl={}"
                        + " pushTimeout={} assetChannel={}",
                dispatcher.messageIdsOf(GuildMethods.CLIENT_REQUESTS), dispatcher.messageIdsOf(GuildMethods.ECONOMY_REQUESTS),
                dispatcher.messageIdsOf(GuildMethods.ACTIVITY_REQUESTS), dispatcher.messageIdsOf(GuildMethods.WAR_REQUESTS),
                dispatcher.messageIdsOf(GuildMethods.JIANGHU_REQUESTS), dispatcher.messageIdsOf(GuildMethods.FORBIDDEN),
                props.requestBudget(), props.cacheTtl(), props.pushTimeout(), economy.assetChannelEnabled() ? "on" : "off");
        return dispatcher;
    }

    /** Dubbo 调用鉴权密钥的启动检查（fail-fast）；签名 / 校验在 game-api 的 Dubbo 过滤器里。 */
    @Bean
    public DubboCallAuth dubboCallAuth() {
        return DubboCallAuth.requireFromEnvValue(System.getenv(DubboCallAuth.SECRET_ENV));
    }

    /** Druid 能按次限等连接：取连接不超过请求剩余预算（连接池的固定 max-wait 不认预算，见 PlayerProfiles.ConnectionSource）。 */
    private static PlayerProfiles.ConnectionSource connections(DataSource dataSource) {
        return dataSource instanceof DruidDataSource druid ? druid::getConnection : maxWait -> dataSource.getConnection();
    }
}
