package com.game.gate;

import com.game.api.ClientMessageService;
import com.game.api.proto.GateNodeInfo;
import com.game.api.proto.SceneNodeInfo;
import com.game.common.RunMode;
import com.game.common.token.GateTokens;
import com.game.common.token.NodeLinkAuth;
import com.game.common.token.SpectateTickets;
import com.game.contract.MessageIdRegistry;
import com.game.discovery.BuildGenerationSelector;
import com.game.discovery.NodeDirectory;
import com.game.discovery.NodeIdLease;
import com.game.discovery.NodeTypes;
import com.game.discovery.RedisKeys;
import com.game.discovery.drain.GateDrainMarks;
import com.game.discovery.presence.PlayerPresenceDirectory;
import com.game.discovery.spectate.SpectateFrameChannel;
import com.game.gate.presence.GatePresence;
import com.game.gate.presence.GatePushSubscriber;
import com.game.gate.presence.WorldChatSubscriber;
import com.game.gate.link.LinkHellos;
import com.game.gate.link.LinkSettings;
import com.game.gate.link.NettyLinkConnector;
import com.game.gate.link.SceneLinkManager;
import com.game.gate.link.SceneNodeResolver;
import com.game.gate.link.SupersessionSweep;
import com.game.gate.metrics.GateMetrics;
import com.game.gate.session.ClientDispatcher;
import com.game.gate.session.ClientPipeline;
import com.game.gate.session.GateDrainMigrator;
import com.game.gate.session.GateIdentity;
import com.game.gate.session.GateLimits;
import com.game.gate.session.MessageRoutes;
import com.game.gate.session.PushMessageIds;
import com.game.gate.session.SceneEventRouter;
import com.game.gate.session.SessionIdAllocator;
import com.game.gate.session.SessionRegistry;
import com.game.gate.spectate.SpectateHub;
import com.game.net.limit.MessageLimits;
import com.game.net.limit.TableMessageLimits;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.util.concurrent.DefaultThreadFactory;
import java.nio.file.Path;
import java.time.Duration;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.ByteArrayCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.LivenessState;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.ApplicationEventPublisherAware;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

/**
 * gate 进程的运行时：节点号租约 → 会话层 / 链路层装配 → 客户端端口 → 节点目录上报；退出时逆序收尾。
 *
 * <p>启动时机是 {@link ApplicationReadyEvent}（Dubbo 在 ContextRefreshedEvent 上完成部署之后），
 * 保证第一个客户端请求到来时 login 引用已就绪。退出在 {@link ContextClosedEvent} 上以最高优先级执行，
 * 赶在 Dubbo 销毁引用之前把断线通知发出去。
 */
public final class GateNode implements ApplicationEventPublisherAware {

    private static final Logger log = LoggerFactory.getLogger(GateNode.class);

    static final Duration LEASE_TTL = Duration.ofSeconds(15);
    static final Duration DIRECTORY_TTL = Duration.ofSeconds(15);
    static final Duration PUBLISH_PERIOD = Duration.ofSeconds(5);
    /** 观战空闲 / 过期巡检的间隔（远小于 30 s 的空闲上限；收尾最多晚这么久）。 */
    static final Duration SPECTATE_SWEEP_PERIOD = Duration.ofSeconds(5);
    /** 客户端写缓冲高水位（C++ kClientHighWaterMark = 2MB），越过即断开。 */
    private static final WriteBufferWaterMark CLIENT_WATER_MARK = new WriteBufferWaterMark(1 << 20, 2 << 20);

    private final RedissonClient redis;
    /** 本部署命名空间的键名（节点目录、节点号租约、在线目录、推送频道都由它取名）。 */
    private final RedisKeys keys;
    private final MessageIdRegistry messageIdRegistry;
    private final GateTokens tokens;
    private final NodeLinkAuth linkAuth;
    private final ClientMessageService login;
    /** login 以外的客户端消息后端（消息域 → Dubbo 服务）。 */
    private final Map<String, ClientMessageService> backends;
    private final GateProperties properties;
    private final int zoneId;
    private final String advertiseHost;
    private final String clientWsUrl;
    private final Path tableDir;
    private final GateMetrics metrics;
    /** 运行模式：只决定 GM 类客户端指令放不放行（prod 拒绝）。 */
    private final RunMode runMode;
    private final String instanceId = UUID.randomUUID().toString();
    /** 本进程所属发布轨道（读自 MMORPG_RELEASE_TRACK，启动即校验，进程存续期间不变）。 */
    private final com.game.common.release.ReleaseTrack releaseTrack = com.game.common.release.ReleaseTrack.fromEnv();
    /** 部署代次（镜像构建标识 + 工作负载修订，部署清单经环境变量注入，没注入为空串）：别的 gate 排空时，迁移优先选不在换下来的构建上的。 */
    private final String deploymentBuildId = BuildGenerationSelector.composeBuildId(
            System.getenv("GAME_DEPLOYMENT_BUILD_ID"), System.getenv("GAME_WORKLOAD_REVISION"));
    /**
     * 进程启动时刻（Unix 毫秒）：构造时取定一次，之后每次刷新目录都写这同一个值（{@code GateNodeInfo.started_at_ms}，批次 5.4）。
     * 读的是墙钟：只用来在同一地址的几条目录条目之间比新旧，对钟的要求同租约（部署要求 NTP）。
     */
    private final long startedAtMs;
    private final NodeDirectory<GateNodeInfo> gateDirectory;
    /** 发布与正常摘除互斥；停服不能越过已经开始的发布后再被该发布复活。 */
    private final Object directoryIoLock = new Object();

    private boolean started;
    private volatile boolean stopped;
    private volatile boolean acceptingStopped;
    private ScheduledExecutorService scheduler;
    private ExecutorService linkResolver;
    /** 管理端口的 GM 停机请求在 Tomcat 线程上读它，所以 volatile。 */
    private volatile NodeIdLease lease;
    /** 租约丢失回调在调度线程上读它，所以 volatile。 */
    private volatile SessionRegistry registry;
    /** 连接准入总控与未验签连接池（P1 / P0-2 / P2-2 / P2-4）。 */
    private volatile com.game.common.net.ConnectionAdmissionController<Channel> admission;
    private volatile ScheduledFuture<?> admissionBeatTask;
    private SceneLinkManager links;
    private SupersessionSweep supersessionSweep;
    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private EventLoopGroup linkGroup;
    private volatile Channel serverChannel;
    private volatile ScheduledFuture<?> publishTask;
    /** 本 gate 排空时把在线连接迁走；许可靠 {@link #followDrainMark} 续。 */
    private GateDrainMigrator drainMigrator;
    /** 本 gate 在玩家在线目录里的条目（gate 是唯一写者）。 */
    private volatile GatePresence presence;
    /** 本 gate 的服务端推送频道订阅。 */
    private volatile GatePushSubscriber pushSubscriber;
    private volatile WorldChatSubscriber worldChatSubscriber;
    /** 观战订阅凭证的验签（{@link #withSpectateTickets}；缺省一律拒绝）。 */
    private SpectateTickets spectateTickets = SpectateTickets.disabled();
    private ExecutorService spectateThread;
    private volatile SpectateHub spectateHub;
    /** 容器注入；单独构造（测试）时不发。 */
    private ApplicationEventPublisher events = event -> { };

    @Override
    public void setApplicationEventPublisher(ApplicationEventPublisher events) {
        this.events = events;
    }

    /** 接上观战凭证的验签（装配时调用一次，启动之前）。 */
    public GateNode withSpectateTickets(SpectateTickets tickets) {
        this.spectateTickets = Objects.requireNonNull(tickets, "tickets");
        return this;
    }

    /**
     * @param keys     本部署命名空间的键名
     * @param backends login 以外的客户端消息后端（消息域 → Dubbo 服务，friend ……）
     * @param linkAuth gate → scene 链路握手鉴权（密钥来自环境变量 {@code GAME_NODE_LINK_SECRET}，须与 scene 一致）
     * @param tableDir 配置表目录（只读 MessageLimiter 表做按消息号限频）
     * @param metrics  gate 指标（会话层与链路层共用一份）
     */
    public GateNode(RedissonClient redis, RedisKeys keys, MessageIdRegistry messageIdRegistry, GateTokens tokens,
                    NodeLinkAuth linkAuth, ClientMessageService login, Map<String, ClientMessageService> backends,
                    GateProperties properties, int zoneId, String advertiseHost, Path tableDir, GateMetrics metrics,
                    RunMode runMode) {
        this.runMode = runMode;
        this.redis = redis;
        this.keys = Objects.requireNonNull(keys, "keys");
        this.messageIdRegistry = messageIdRegistry;
        this.tokens = tokens;
        this.linkAuth = linkAuth;
        this.login = login;
        this.backends = Map.copyOf(backends);
        this.properties = properties;
        this.zoneId = zoneId;
        this.advertiseHost = advertiseHost;
        String wsBase = properties.clientWsBaseUrl();
        if (wsBase == null || wsBase.isEmpty()) {
            wsBase = System.getenv(com.game.common.net.ClientWsUrls.BASE_URL_ENV);
        }
        this.clientWsUrl = com.game.common.net.ClientWsUrls.buildAdvertiseUrl(wsBase, advertiseHost, properties.advertisePort());
        this.tableDir = tableDir;
        this.metrics = metrics;
        this.startedAtMs = System.currentTimeMillis();
        this.gateDirectory = new NodeDirectory<>(redis, keys, NodeTypes.GATE, GateNodeInfo.parser());
    }

    @EventListener(ApplicationReadyEvent.class)
    public synchronized void start() {
        if (started) {
            return;
        }
        com.game.common.startup.OpenFileLimit.mustPass("game-gate", properties.maxConnections());
        com.game.common.startup.AdvertiseHost.mustPass("game-gate", "game.advertise-host", advertiseHost, runMode);
        started = true;
        try {
            doStart();
        } catch (RuntimeException e) {
            log.error("gate 启动失败，释放已占用的资源", e);
            stop();
            throw e;
        }
    }

    private void doStart() {
        // 至少 2 线程：避免 Redis 目录 publish 阻塞时饿死同池上的 NodeIdLease 租约续期
        scheduler = Executors.newScheduledThreadPool(2, Thread.ofPlatform().name("gate-bg-", 0).daemon(true).factory());
        lease = NodeIdLease.acquire(redis, keys, scheduler, NodeTypes.GATE, zoneId,
                SessionIdAllocator.MIN_NODE_ID, SessionIdAllocator.MAX_NODE_ID, instanceId, LEASE_TTL, this::onLeaseLost);
        GateIdentity identity = new GateIdentity(lease.nodeId(), instanceId, zoneId, releaseTrack);
        registry = new SessionRegistry(new SessionIdAllocator(identity.nodeId()));
        presence = new GatePresence(new PlayerPresenceDirectory(redis, keys), zoneId, identity.nodeId(), instanceId,
                System::currentTimeMillis);

        // scene 链路：寻址查 Redis（阻塞）放在单独线程，连接放在链路 I/O 线程。
        linkGroup = new NioEventLoopGroup(properties.linkThreads(), new DefaultThreadFactory("gate-link"));
        linkResolver = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("gate-link-resolve").daemon(true).factory());
        NodeDirectory<SceneNodeInfo> sceneDirectory = new NodeDirectory<>(redis, keys, NodeTypes.SCENE, SceneNodeInfo.parser());
        SceneNodeResolver resolver = nodeId -> sceneDirectory.list(zoneId).stream()
                .filter(info -> info.getNodeId() == nodeId)
                .findFirst();
        // 节点号租约无效（丢失或续期滞后）时不新建 scene 链路：scene 按 gate 节点号登记链路，一个可能已归别人的号
        // 建链会顶掉新持有者的链路。握手帧带上本次占号的防护代次，scene 拒绝代次更低的旧持有者。
        NodeIdLease heldLease = lease;
        links = new SceneLinkManager(
                new LinkHellos(identity.nodeId(), instanceId, zoneId, heldLease.leaseEpoch(), linkAuth, InstantSource.system(), properties.linkPingInterval()),
                new NettyLinkConnector(resolver, linkResolver, linkGroup, properties.linkConnectTimeout()),
                new LinkSettings(properties.linkHelloTimeout(), properties.linkMaxQueuedFrames(), properties.linkPingInterval(),
                        properties.linkIdleTimeout(), properties.linkSupersededGrace()),
                heldLease::isValid, metrics);

        // gate 自己组包下发的两个推送：23 tip 与 124 重定向通知（批次 5.4）。号按名字解析，缺一个即启动失败
        PushMessageIds pushIds = PushMessageIds.resolve(messageIdRegistry);
        MessageLimits messageLimits = TableMessageLimits.load(tableDir);
        ClientDispatcher dispatcher = new ClientDispatcher(identity, tokens, InstantSource.system(),
                MessageRoutes.fromGenerated(), pushIds, login, backends, links, registry,
                new GateLimits(properties.maxPendingRequests(), properties.illegalPacketThreshold(), properties.handshakeTimeout(),
                        messageLimits, runMode.allowsGmCommands(), properties.redirectLinger()), metrics, presence)
                .withBackendCircuitBreaker(com.game.common.net.EndpointCircuitBreaker.defaults())
                .withDisconnectRetryScheduler(scheduler);
        links.bindListener(new SceneEventRouter(registry, dispatcher));
        // 观战订阅：hub 独占一条线程（Redis 回调只投递任务，扇出不占 Redisson 与 gate-bg 的线程）。频道是 hub 按需订阅的，这里不碰 Redis
        spectateThread = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("gate-spectate").daemon(true).factory());
        spectateHub = new SpectateHub(spectateThread, SpectateHub.of(new SpectateFrameChannel(redis, keys)),
                SpectateHub.MessageIds.resolve(messageIdRegistry), metrics, System::nanoTime, System::currentTimeMillis);
        dispatcher.withSpectate(spectateTickets, spectateHub);
        scheduler.scheduleWithFixedDelay(spectateHub::sweepLater, SPECTATE_SWEEP_PERIOD.toMillis(), SPECTATE_SWEEP_PERIOD.toMillis(), TimeUnit.MILLISECONDS);
        supersessionSweep = new SupersessionSweep(() -> sceneDirectory.list(zoneId), links);
        supersessionSweep.start(scheduler, linkResolver, properties.linkSupersedeCheckInterval());
        // 服务端 → 玩家推送：订阅本 gate 的频道（任何服务按在线目录找到本 gate 后发布到这里）。
        pushSubscriber = new GatePushSubscriber(
                redis.getTopic(keys.gatePushTopic(zoneId, identity.nodeId()), ByteArrayCodec.INSTANCE),
                instanceId, registry, dispatcher, metrics);
        pushSubscriber.start();
        worldChatSubscriber = new WorldChatSubscriber(
                redis.getTopic(keys.chatWorldTopic(), ByteArrayCodec.INSTANCE),
                registry, dispatcher,
                messageIdRegistry.requireId("ClientPlayerChat", "NotifyWorldChat"),
                messageIdRegistry.requireId("ClientPlayerChat", "NotifyWorldChatRetracted"));
        worldChatSubscriber.start();
        presence.start(scheduler);
        drainMigrator = new GateDrainMigrator(registry, dispatcher,
                messageIdRegistry.requireId("ClientPlayerLogin", "RequestGateMigration"));
        scheduler.scheduleWithFixedDelay(drainMigrator::tick, 1, 1, TimeUnit.SECONDS);
        // 状态量由抓取线程读：会话表与链路表都是并发容器，size() 线程安全、不阻塞。
        metrics.bindSessionCount(registry::size);
        metrics.bindSceneLinkCount(links::linkCount);

        boolean useEpoll = com.game.net.client.NettyServerTransports.epollAvailable();
        bossGroup = com.game.net.client.NettyServerTransports.newEventLoopGroup(1, "gate-accept", useEpoll);
        workerGroup = com.game.net.client.NettyServerTransports.newEventLoopGroup(properties.workerThreads(), "gate-io", useEpoll);
        SessionRegistry sessions = registry;
        var admissionPolicy = com.game.common.net.ConnectionAdmissionPolicy.fromEnv(
                "GATE_", properties.maxConnections(), properties.handshakeTimeout().toMillis());
        var admissionController = new com.game.common.net.ConnectionAdmissionController<Channel>(
                admissionPolicy, sessions::size);
        this.admission = admissionController;
        metrics.bindAdmission(admissionController);
        admissionController.stallDetector().recordBeat(System.nanoTime());
        admissionBeatTask = workerGroup.next().scheduleAtFixedRate(() -> {
            admissionController.stallDetector().recordBeat(System.nanoTime());
            admissionController.sweepExpired(e -> {
                Channel ch = e.attachment();
                if (ch != null && ch.isOpen()) {
                    ch.eventLoop().execute(() -> {
                        metrics.handshake(GateMetrics.HandshakeResult.TIMEOUT);
                        metrics.disconnected(GateMetrics.DisconnectReason.HANDSHAKE_TIMEOUT);
                        metrics.heartbeat(GateMetrics.HeartbeatResult.HANDSHAKE_TIMEOUTS);
                        ch.close();
                    });
                }
            });
        }, 1, 1, TimeUnit.SECONDS);
        ServerBootstrap bootstrap = com.game.net.client.NettyServerTransports.configureServer(
                new ServerBootstrap().group(bossGroup, workerGroup),
                useEpoll, com.game.net.client.NettyServerTransports.DEFAULT_TCP_DEFER_ACCEPT_SECONDS);
        serverChannel = bootstrap
                .option(ChannelOption.SO_BACKLOG, 1024)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, CLIENT_WATER_MARK)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ClientPipeline.install(ch.pipeline(), sessions, dispatcher, admissionController, false, true);
                    }
                })
                .bind(properties.clientPort())
                .syncUninterruptibly()
                .channel();
        log.info("gate 已启动 zone={} node_id={} instance={} 客户端端口={} 通告地址={}:{} 运行模式={}（GM 指令{}）",
                zoneId, identity.nodeId(), instanceId, properties.clientPort(), advertiseHost, properties.advertisePort(),
                runMode, runMode.allowsGmCommands() ? "放行" : "拒绝");

        // 读排空标记跟在上报目录后面、同一个任务里：两件都是阻塞的 Redis 调用，各占一条线程会饿死同池上的租约续期
        GateDrainMarks drainMarks = new GateDrainMarks(redis, keys);
        publishTask = scheduler.scheduleAtFixedRate(() -> {
            publish();
            followDrainMark(drainMarks);
        }, 0, PUBLISH_PERIOD.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** 每 5 秒看一次本实例有没有被打上排空标记（运维经 game-data 打）。读不到 Redis 就不动：正在进行的迁移撑到许可到期。 */
    private void followDrainMark(GateDrainMarks marks) {
        int nodeId = lease.nodeId();
        try {
            GateDrainMarks.Mark mark = marks.draining(zoneId, List.of(nodeId)).get(nodeId);
            drainMigrator.onDrainMark(mark != null && mark.appliesTo(instanceId));
        } catch (RuntimeException e) {
            log.warn("cannot read the drain mark of this gate, retrying next round node_id={}", nodeId, e);
        }
    }

    /** 本 gate 的节点号；还没启动、已退出或租约已丢为 0。任意线程可调。 */
    public int nodeId() {
        NodeIdLease l = lease;
        return l == null || stopped || l.isLost() ? 0 : l.nodeId();
    }

    public int zoneId() {
        return zoneId;
    }

    /** 本进程的实例 id（启动时随机生成，写进节点目录条目）。 */
    public String instanceId() {
        return instanceId;
    }

    /** 当前会话数（含未完成登录的连接）。任意线程可调。 */
    public int sessionCount() {
        SessionRegistry r = registry;
        return r == null ? 0 : r.size();
    }

    /** 本进程的启动时刻（Unix 毫秒，构造时取定一次；写进节点目录条目的 {@code started_at_ms}）。 */
    long startedAtMs() {
        return startedAtMs;
    }

    /**
     * 本 gate 的节点目录条目。{@code started_at_ms}（批次 5.4）是进程启动时刻：同一个进程每次刷新都写同一个值，
     * 读方据此在「同一个客户端地址有多条条目」（进程重启换了节点号、旧条目还没过期）时只留最新的一条。
     * gate 自己从不标排空（{@code draining} 恒为 false；排空标记由运维另写，见 {@code RedisGateSource}）。
     */

    static GateNodeInfo directoryEntry(int zoneId, int nodeId, String instanceId, String clientHost, int clientPort,
                                       int playerCount, long startedAtMs, long leaseEpoch, String clientWsUrl,
                                       int maxConnections, com.game.common.release.ReleaseTrack releaseTrack) {
        GateNodeInfo.Builder b = GateNodeInfo.newBuilder()
                .setZoneId(zoneId)
                .setNodeId(nodeId)
                .setInstanceId(instanceId)
                .setClientHost(clientHost)
                .setClientPort(clientPort)
                .setPlayerCount(playerCount)
                .setDraining(false)
                .setStartedAtMs(startedAtMs)
                .setLeaseEpoch(leaseEpoch)
                .setMaxConnections(Math.max(0, maxConnections))
                .setReleaseTrack((releaseTrack == null ? com.game.common.release.ReleaseTrack.STABLE : releaseTrack).value());
        if (clientWsUrl != null && !clientWsUrl.isEmpty()) {
            b.setClientWsUrl(clientWsUrl);
        }
        return b.build();
    }

    /** 每 5s 刷新一次节点目录条目（TTL 15s）。在后台线程上执行，阻塞 Redis 调用不碰 I/O 线程。 */
    private void publish() {
        synchronized (directoryIoLock) {
            if (acceptingStopped) return;
            GateNodeInfo info = directoryEntry(zoneId, lease.nodeId(), instanceId, advertiseHost, properties.advertisePort(),
                    registry.size(), startedAtMs, lease.leaseEpoch(), clientWsUrl, properties.maxConnections(), releaseTrack)
                    .toBuilder().setDeploymentBuildId(deploymentBuildId).build();
            try {
                gateDirectory.publish(zoneId, lease.nodeId(), info, DIRECTORY_TTL);
            } catch (RuntimeException e) {
                log.warn("刷新 gate 节点目录失败，下一轮重试 node_id={}", lease.nodeId(), e);
            }
        }
    }

    /**
     * 节点号被夺或续期失败超过 TTL（fail-closed）：停止接客（关监听、停上报），不再新建 scene 链路（SceneLinkManager 按租约
     * 有效性拒绝），并关闭全部现有会话——它们的会话号带着这个节点号作高位，新持有者会发出同样的会话号。
     * 各会话照常走断线流程：经仍然就绪的旧链路让 scene 放掉玩家（写回），并通知 login。
     * 不主动摘目录条目：这个号可能已归新持有者，条目键相同，删了会误删对方刚上报的条目；旧条目最多一个 TTL 后自然过期。
     * 本进程之后不会再接客，所以存活探针从这一刻起失败，由 K8s 换一个进程重新占号（约半分钟后动手，下面的收尾早已做完）。
     */
    private void onLeaseLost() {
        SessionRegistry sessions = registry;
        log.error("gate 节点号租约丢失：停止接受新连接、不再新建 scene 链路、关闭全部会话 node_id={} instance={} 会话数={}",
                lease.nodeId(), instanceId, sessions == null ? 0 : sessions.size());
        AvailabilityChangeEvent.publish(events, this, LivenessState.BROKEN);
        stopAccepting(false);
        stopPush();
        if (sessions != null) {
            sessions.closeAll();
        }
        stopPresence();
        if (supersessionSweep != null) supersessionSweep.close();
    }

    private void stopAccepting(boolean removeDirectoryEntry) {
        acceptingStopped = true;
        var adm = admission;
        if (adm != null) {
            adm.setShuttingDown(true);
        }
        ScheduledFuture<?> beat = admissionBeatTask;
        if (beat != null) {
            beat.cancel(false);
        }
        ScheduledFuture<?> task = publishTask;
        if (task != null) {
            task.cancel(false);
        }
        Channel server = serverChannel;
        if (server != null) {
            server.close().syncUninterruptibly();
        }
        if (adm != null) {
            adm.closeAllPreAuth(e -> {
                Channel ch = e.attachment();
                if (ch != null && ch.isOpen()) {
                    ch.eventLoop().execute(ch::close);
                }
            });
        }
        synchronized (directoryIoLock) {
            if (removeDirectoryEntry && lease != null && !lease.isLost()) {
                try {
                    gateDirectory.remove(zoneId, lease.nodeId());
                } catch (RuntimeException e) {
                    log.warn("从节点目录摘除 gate 失败（TTL 到期后自动消失） node_id={}", lease.nodeId(), e);
                }
            }
        }
    }

    /** 赶在 Dubbo 销毁 login 引用之前收尾，断线通知才发得出去。 */
    @EventListener(ContextClosedEvent.class)
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public void onContextClosed() {
        stop();
    }

    /** 逆序收尾（幂等）：停接客 → 关会话并等收尾 → 关链路 → 关线程 → 释放节点号。 */
    public synchronized void stop() {
        if (!started || stopped) {
            return;
        }
        stopped = true;
        log.info("gate 正在退出");
        stopAccepting(true);
        stopPush();
        if (registry != null) {
            registry.closeAll();
            awaitSessionsDrained(properties.shutdownDrainTimeout());
        }
        stopPresence();
        stopSpectate();
        if (links != null) {
            if (supersessionSweep != null) supersessionSweep.close();
            links.close();
        }
        shutdownGroup(workerGroup);
        shutdownGroup(bossGroup);
        shutdownGroup(linkGroup);
        if (lease != null) {
            lease.close();
        }
        if (linkResolver != null) {
            linkResolver.shutdownNow();
        }
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        log.info("gate 已退出");
    }

    private void stopPush() {
        GatePushSubscriber subscriber = pushSubscriber;
        if (subscriber != null) {
            subscriber.stop();
        }
        WorldChatSubscriber worldChat = worldChatSubscriber;
        if (worldChat != null) {
            worldChat.stop();
        }
    }

    /** 停续期并撤销剩下的在线目录条目（正常收尾的会话已在断线流程里撤销自己的）。 */
    private void stopPresence() {
        GatePresence p = presence;
        if (p != null) {
            p.stop();
        }
    }

    /** 会话都断开之后：退订全部观战频道，停 hub 线程（投递过的任务跑完；之后到达的帧被线程池拒收、丢弃）。 */
    private void stopSpectate() {
        SpectateHub hub = spectateHub;
        if (hub != null) {
            hub.close();
        }
        if (spectateThread != null) {
            spectateThread.shutdown();
        }
    }

    private void awaitSessionsDrained(Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (registry.size() > 0 && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
        }
        if (registry.size() > 0) {
            log.warn("退出时仍有 {} 个会话未收尾完（在途 login 调用未返回），放弃等待", registry.size());
        }
    }

    private static void shutdownGroup(EventLoopGroup group) {
        if (group != null) {
            group.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }
}
