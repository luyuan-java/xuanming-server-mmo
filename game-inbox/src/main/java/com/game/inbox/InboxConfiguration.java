package com.game.inbox;

import com.game.api.DubboGroups;
import com.game.api.SceneInboxService;
import com.game.api.proto.SceneNodeInfo;
import com.game.api.rpc.NodeRpcClients;
import com.game.common.RunMode;
import com.game.common.token.DubboCallAuth;
import com.game.api.inbox.InboxCallContract;
import com.game.discovery.serviceauth.ServiceCallSignatures;
import com.game.discovery.NodeDirectory;
import com.game.discovery.NodeTypes;
import com.game.discovery.RedisKeys;
import com.game.discovery.location.PlayerLocationDirectory;
import com.game.discovery.sql.AuthorityJdbc;
import com.game.discovery.sql.StrongTiDbConnectionPolicy;
import com.game.discovery.world.RedissonWorldChannelStore;
import com.game.inbox.admin.InboxAdminAuthFilter;
import com.game.inbox.gate.ConsumerGate;
import com.game.inbox.gate.SceneDirectoryConsumerGate;
import com.game.inbox.maintenance.InboxMaintenance;
import com.game.inbox.maintenance.LeaderLease;
import com.game.inbox.metrics.InboxMetrics;
import com.game.inbox.notify.Notifier;
import com.game.inbox.notify.SceneNotifier;
import com.game.inbox.registry.InboxRegistry;
import com.game.inbox.service.GmSanctions;
import com.game.inbox.store.InboxAdminStore;
import com.game.inbox.store.InboxGiftStore;
import com.game.inbox.store.InboxMaintenanceStore;
import com.game.inbox.store.InboxRolePurge;
import com.game.inbox.store.InboxStore;
import com.game.inbox.store.InboxTables;
import com.game.inbox.store.JdbcPlayerTables;
import com.game.pbmysql.PbMysql;
import com.game.proto.player_inbox.PlayerInboxMessageType;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * game-inbox 的装配。所有依赖显式经构造参数传入业务类；这里是唯一读配置、碰外部系统的地方。启动时依次：只读核对权威库（TiDB 强读门禁）与表结构
 * （不一致拒启）→ 读类型注册表并自检（不过拒启）→ 解析入箱白名单（v1 不开放的类型、放了赠礼到账却没放退款与撤回都拒启）。
 */
@Configuration(proxyBeanMethods = false)
public class InboxConfiguration {

    private static final Logger log = LoggerFactory.getLogger(InboxConfiguration.class);

    /** scene 提醒客户端的 Dubbo 应用名（隔离模型、按节点直连；进对端 URL 便于认出调用方）。 */
    static final String SCENE_CLIENT_APPLICATION = "game-inbox-scene";
    /** 提醒的单次 Dubbo 超时上限（调用时按剩余预算传更小的值）。 */
    static final Duration SCENE_CALL_TIMEOUT = Duration.ofSeconds(1);

    /** 静态工厂：在 Druid 池初始化之前装好强读会话策略。生产运行模式（没写也算）不得关闭 TiDB 门禁。 */
    @Bean
    static StrongTiDbConnectionPolicy inboxConnectionPolicy(Environment environment,
                                                            @Value("${game.inbox.require-tidb:true}") boolean requireTiDb) {
        if (!requireTiDb && RunMode.parse(environment.getProperty("game.run-mode")) == RunMode.PROD) {
            throw new IllegalStateException("生产收件箱不得关闭 TiDB 权威门禁（game.inbox.require-tidb）");
        }
        return new StrongTiDbConnectionPolicy("inbox", requireTiDb);
    }

    /** 调用方鉴权密钥：缺失即拒启（Dubbo 提供方与 scene 提醒客户端都要）。 */
    @Bean
    DubboCallAuth dubboCallAuth() {
        return DubboCallAuth.requireFromEnvValue(System.getenv(DubboCallAuth.SECRET_ENV));
    }

    /** 收件箱的表与权威库策略：只读核对，不建表。 */
    @Bean
    PbMysql inboxTables(DataSource dataSource, @Value("${game.inbox.require-tidb:true}") boolean requireTiDb) {
        return InboxTables.sync(dataSource, connection -> StrongTiDbConnectionPolicy.verify(connection, requireTiDb));
    }

    @Bean
    AuthorityJdbc inboxJdbc(DataSource dataSource, PbMysql inboxTables) {
        return new AuthorityJdbc(dataSource);
    }

    @Bean
    InboxRegistry inboxRegistry() {
        return InboxRegistry.load();
    }

    @Bean
    InboxMetrics inboxMetrics(MeterRegistry registry) {
        return new InboxMetrics(registry);
    }

    @Bean
    JdbcPlayerTables playerTables(AuthorityJdbc jdbc) {
        return new JdbcPlayerTables(jdbc);
    }

    @Bean
    NodeDirectory<SceneNodeInfo> sceneDirectory(RedissonClient redis, RedisKeys keys) {
        return new NodeDirectory<>(redis, keys, NodeTypes.SCENE, SceneNodeInfo.parser());
    }

    @Bean(destroyMethod = "close")
    NodeRpcClients<SceneInboxService> sceneInboxClients() {
        return new NodeRpcClients<>(SCENE_CLIENT_APPLICATION, SceneInboxService.class, DubboGroups.SCENE_INBOX, SCENE_CALL_TIMEOUT,
                "inbox-scene-connect");
    }

    @Bean
    Notifier sceneNotifier(RedissonClient redis, RedisKeys keys, NodeDirectory<SceneNodeInfo> sceneDirectory,
                           NodeRpcClients<SceneInboxService> clients, InboxMetrics metrics) {
        PlayerLocationDirectory locations = new PlayerLocationDirectory(redis, keys);
        return new SceneNotifier(locations::findHolderAsync, sceneDirectory::findAsync,
                (target, request, timeout) -> clients.call(target, timeout, service -> service.notifyInbox(request)), metrics);
    }

    @Bean
    ConsumerGate consumerGate(RedissonClient redis, RedisKeys keys, NodeDirectory<SceneNodeInfo> sceneDirectory) {
        RedissonWorldChannelStore world = new RedissonWorldChannelStore(redis, keys);
        return new SceneDirectoryConsumerGate(world::zones, sceneDirectory::list);
    }

    @Bean
    InboxStore inboxStore(AuthorityJdbc jdbc, InboxRegistry registry, InboxProperties properties, JdbcPlayerTables players,
                          ConsumerGate gate, Notifier notifier, InboxMetrics metrics) {
        Set<PlayerInboxMessageType> allowed = InboxRegistry.parseEnqueueTypes(properties.enqueueTypes());
        if (allowed.isEmpty()) {
            log.info("[PlayerInbox] game.inbox.enqueue-types is empty: every enqueue answers Disabled, fetch and ack keep working");
        } else {
            log.info("[PlayerInbox] enqueue types {}; every enqueue first checks that all live scene nodes consume", allowed);
        }
        String secret = System.getenv(InboxCallContract.SECRET_ENV);
        ServiceCallSignatures signatures = new ServiceCallSignatures(java.util.Map.of(InboxCallContract.CALLER, secret == null ? "" : secret), System::currentTimeMillis);
        return new InboxStore(jdbc, registry, allowed, players, gate, notifier, metrics, System::currentTimeMillis, signatures);
    }

    @Bean
    InboxGiftStore inboxGiftStore(AuthorityJdbc jdbc, InboxStore inbox, InboxProperties properties, InboxMetrics metrics) {
        return new InboxGiftStore(jdbc, inbox, InboxRegistry.parseEnqueueTypes(properties.enqueueTypes()), metrics, System::currentTimeMillis);
    }

    @Bean
    InboxRolePurge inboxRolePurge(AuthorityJdbc jdbc) {
        return new InboxRolePurge(jdbc, System::currentTimeMillis);
    }

    @Bean
    InboxAdminStore inboxAdminStore(AuthorityJdbc jdbc, InboxRegistry registry, JdbcPlayerTables players, InboxMetrics metrics) {
        return new InboxAdminStore(jdbc, registry, players, metrics, System::currentTimeMillis);
    }

    @Bean
    InboxMaintenanceStore inboxMaintenanceStore(AuthorityJdbc jdbc, Notifier notifier, InboxMetrics metrics) {
        return new InboxMaintenanceStore(jdbc, notifier, metrics, System::currentTimeMillis);
    }

    @Bean
    GmSanctions gmSanctions(InboxStore store) {
        return new GmSanctions(store);
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    com.game.discovery.workshard.RedisWorkShardMembership inboxWorkShardMembership(
            RedissonClient redis, RedisKeys keys,
            @org.springframework.beans.factory.annotation.Value("${game.instance-id:}") String configuredInstanceId) {
        String instanceId = configuredInstanceId == null || configuredInstanceId.isBlank()
                ? "inbox-" + UUID.randomUUID()
                : configuredInstanceId.strip();
        return new com.game.discovery.workshard.RedisWorkShardMembership(redis, keys, "inbox", 0, instanceId);
    }

    @Bean
    InboxMaintenance inboxMaintenance(RedissonClient redis, RedisKeys keys, InboxMaintenanceStore store, InboxGiftStore gifts,
                                      InboxMetrics metrics, InboxProperties properties,
                                      com.game.discovery.workshard.RedisWorkShardMembership shards) {
        LeaderLease lease = new LeaderLease(redis, keys, "inbox-" + UUID.randomUUID(), properties.leaderTtl());
        return new InboxMaintenance(lease, store, gifts, metrics, new InboxMaintenance.Settings(
                properties.notifyResendInterval(), properties.gaugeInterval(), properties.terminalPayloadRetention()),
                System::currentTimeMillis, System::nanoTime).withWorkShard(shards.membership());
    }

    /** 运维接口 /admin/inbox/** 的鉴权（独立口令 GAME_INBOX_ADMIN_TOKEN；没配置一律 503）。 */
    @Bean
    FilterRegistrationBean<InboxAdminAuthFilter> inboxAdminAuthFilter() {
        InboxAdminAuthFilter filter = new InboxAdminAuthFilter(System.getenv(InboxAdminAuthFilter.TOKEN_ENV));
        if (!filter.tokenConfigured()) {
            log.warn("[PlayerInbox] admin token {} is not set: /admin/inbox/** answers 503, so GM sanctions, voids and reconciles are all off",
                    InboxAdminAuthFilter.TOKEN_ENV);
        }
        FilterRegistrationBean<InboxAdminAuthFilter> registration = new FilterRegistrationBean<>(filter);
        registration.addUrlPatterns("/admin/inbox/*");
        return registration;
    }
}
