package com.game.scene;

import com.game.api.proto.CreateDungeonInstanceResponse;
import com.game.api.proto.DestroyInstanceResponse;
import com.game.api.proto.TeleportPlayerResponse;
import com.game.api.proto.SceneEntry;
import com.game.api.proto.SceneNodeInfo;
import com.game.proto.BattleRouting;
import com.game.audit.AuditProperties;
import com.game.common.RunMode;
import com.game.common.id.LeaseGatedSnowflake;
import com.game.common.id.Snowflake;
import com.game.common.token.NodeLinkAuth;
import com.game.common.workshard.LoopLiveness;
import com.game.contract.MessageIdRegistry;
import com.game.discovery.NodeDirectory;
import com.game.discovery.NodeIdLease;
import com.game.discovery.NodeTypes;
import com.game.discovery.RedisKeys;
import com.game.discovery.battle.BattleLockReader;
import com.game.discovery.battle.BattleRedis;
import com.game.discovery.location.PlayerLocationDirectory;
import com.game.discovery.presence.HostedRoles;
import com.game.discovery.team.TeamMembershipReader;
import com.game.discovery.world.RedissonWorldChannelStore;
import com.game.player.store.PlayerStore;
import com.game.scene.asset.AssetOpAuth;
import com.game.scene.asset.AssetOpEndpoint;
import com.game.scene.asset.AssetOpService;
import com.game.scene.asset.AssetWakePublisher;
import com.game.scene.asset.SceneAssetOpProvider;
import com.game.scene.attribute.AttributeFeature;
import com.game.scene.attribute.AttributeService;
import com.game.scene.attribute.AttributeTables;
import com.game.scene.bag.BagFeature;
import com.game.scene.bag.BagService;
import com.game.scene.bag.BagTables;
import com.game.scene.audit.AssetAudit;
import com.game.scene.audit.GainAnomalyDetector;
import com.game.scene.audit.OutboxAssetAudit;
import com.game.scene.audit.OutboxPlayerSnapshots;
import com.game.scene.audit.PlayerAuditOutboxBuffer;
import com.game.scene.battle.BattleLocks;
import com.game.scene.battle.BattleSettlementService;
import com.game.scene.battle.PlayerBattleService;
import com.game.scene.battle.SceneBattleProvider;
import com.game.scene.battle.SceneBattleTables;
import com.game.scene.channel.ChannelPlanFollower;
import com.game.scene.currency.CurrencyFeature;
import com.game.scene.currency.CurrencyService;
import com.game.scene.equip.EquipmentFeature;
import com.game.scene.equip.EquipmentRules;
import com.game.scene.equip.EquipmentService;
import com.game.scene.equip.EquipmentTables;
import com.game.scene.discovery.SceneDirectoryPublisher;
import com.game.scene.gainblock.GainBlockSync;
import com.game.scene.gainblock.RedisGainBlockSource;
import com.game.scene.inbox.DubboInboxTransport;
import com.game.scene.inbox.InboxConsumers;
import com.game.scene.inbox.InboxService;
import com.game.scene.inbox.SceneInboxProvider;
import com.game.scene.link.GateLinks;
import com.game.scene.link.LinkIdentity;
import com.game.scene.link.NodeLinkHandler;
import com.game.scene.link.NodeLinkServer;
import com.game.scene.link.SceneLinkService;
import com.game.scene.location.RedisPlayerLocations;
import com.game.scene.metrics.SceneBattleMetrics;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.mission.ActivityFeature;
import com.game.scene.mission.MissionFeature;
import com.game.scene.mission.MissionService;
import com.game.scene.mission.MissionTables;
import com.game.scene.pet.PetFeature;
import com.game.scene.pet.PetService;
import com.game.scene.pet.PetTables;
import com.game.scene.skill.SkillFeature;
import com.game.scene.skill.SkillService;
import com.game.scene.skill.SkillTables;
import com.game.scene.ownership.OwnerLeaseRenewer;
import com.game.scene.ownership.OwnerTakeoverSubscriber;
import com.game.scene.player.ItemGuids;
import com.game.scene.rpc.SceneRpcServer;
import com.game.scene.storage.StoragePlayerRepository;
import com.game.scene.storage.TradeFreezeRecovery;
import com.game.player.store.PlayerTradeStore;
import com.game.scene.team.TeamFollowService;
import com.game.scene.team.TravelTeamChecks;
import com.game.scene.transfer.RemoteHostedPlacements;
import com.game.scene.transfer.SceneHostedPlacementProvider;
import com.game.scene.transfer.SceneManagerSwitchTargets;
import com.game.scene.world.ClientRequestHandler;
import com.game.scene.world.CrossNodeSwitch;
import com.game.scene.world.NodeEvacuation;
import com.game.scene.world.PlayerSnapshots;
import com.game.scene.world.SceneClock;
import com.game.scene.world.SceneInstances;
import com.game.scene.world.SceneMessageIds;
import com.game.scene.world.SceneTables;
import com.game.scene.world.SceneTicker;
import com.game.scene.world.SceneWorld;
import com.game.scene.world.ZoneTravel;
import com.game.scene.world.Vec3;
import io.netty.channel.DefaultEventLoop;
import io.netty.util.concurrent.DefaultThreadFactory;
import java.time.Duration;
import java.time.InstantSource;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.ByteArrayCodec;
import org.redisson.client.codec.StringCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * 场景节点的装配与生命周期（组合根）。启动、停止的顺序都写在这里，别处不隐式创建线程。
 *
 * <p>线程：
 * <ul>
 *   <li>{@code scene-logic}（1 个 {@link DefaultEventLoop}）：唯一拥有场景 / 玩家 / 链路登记表的线程；
 *       场景帧（20 FPS，{@link SceneTicker}）也以定时任务跑在它上面，与客户端消息串行，不需要锁；</li>
 *   <li>{@code scene-link-*}：Netty 链路 I/O，只做编解码与握手，事件投递到逻辑线程（每条链路有积压上限，见 NodeLinkHandler）；</li>
 *   <li>{@code scene-storage}：有界线程池，执行 MySQL 阻塞调用（加载、写回、释放、续约），结果投递回逻辑线程；</li>
 *   <li>{@code scene-sched}：节点号续租、节点目录发布、归属续约、主世界频道计划拉取（{@link ChannelPlanFollower}，批次 5.1）的调度
 *       （Redis I/O；MySQL 交给存储线程池；拉到的计划投递逻辑线程应用）；</li>
 *   <li>资产通道（architecture.md §4.12）：Dubbo Triple 的 I/O 与业务线程只把请求投递到逻辑线程；逻辑线程上完成的结局由
 *       {@code scene-asset-reply}（2 条，队列由在途上限 {@code game.scene.asset-op-max-inflight} 兜住）切出来回写，Dubbo 的序列化不占逻辑线程；</li>
 *   <li>{@code scene-switch-rpc}（1 条，{@link SceneManagerSwitchTargets}）：跨节点换图（批次 5.2）、实例取号（5.3）与跨 zone 传送（226，5.4）
 *       向 scene-manager 选目标的建引用与发起调用，结果投递回逻辑线程；</li>
 *   <li>226 受理前的在队检查（{@link TravelTeamChecks}）与待落点写（{@link RedisPlayerLocations}）不另起线程：在 Redisson 的回调线程
 *       （在队检查到时则在 JDK 的延迟线程）上完成，只做投递，回到逻辑线程再碰场景状态（zone-travel-spec §5.11）。</li>
 * </ul>
 *
 * <p>节点号租约丢失时（号可能已被别的实例占用，雪花号与目录条目都会撞）：停止刷新目录、关闭监听、
 * 拒绝新进场；已在场玩家继续服务直到离开，由运维决定何时重启。
 *
 * <p>指标（{@link SceneMetrics}，architecture.md §11）：这里绑定逻辑线程队列长度、gate 链路连接数与存储线程池的状态量，
 * 并给经 {@link #runOnLogic} 投递的每个逻辑任务计排队与执行耗时；其余指标由各组件自己记。
 */
public class SceneNode implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(SceneNode.class);

    /** 节点号即雪花 worker（10 位），0 保留不用。 */
    static final int MIN_NODE_ID = 1;
    static final int MAX_NODE_ID = Snowflake.MAX_WORKER;
    static final Duration LEASE_TTL = Duration.ofSeconds(15);
    /** 全服发号租约的作用域：0 = 全服（不按 zone 分，见 NodeTypes.SCENE_GUID）。 */
    static final int GUID_LEASE_SCOPE = 0;
    /** 其他线程同步等待逻辑线程执行一个任务的上限（目录快照、归属快照、应用频道计划）。停服写回不用它，用整个停服预算。 */
    private static final long LOGIC_CALL_TIMEOUT_MS = 5_000;
    /** 资产通道回写线程数（只做 future 完成与 Dubbo 回写，不做业务）。 */
    static final int ASSET_REPLY_THREADS = 2;
    /** {@code scene-sched} 的线程数。 */
    static final int SCHED_THREADS = 3;

    private final SceneNodeProperties props;
    private final RedissonClient redis;
    private final RedisKeys redisKeys;
    private final PlayerStore playerStore;
    private final PlayerTradeStore playerTrades;
    private javax.sql.DataSource teamAuthoritySource;
    private EvacuationProperties evacuation = EvacuationProperties.defaults();
    private Runnable conflictExit = this::stop;
    private final MessageIdRegistry registry;
    private final SceneTables tables;
    private final AttributeTables attributeTables;
    private final BagTables bagTables;
    private final MissionTables missionTables;
    private final SkillTables skillTables;
    private final PetTables petTables;
    private com.game.scene.appearance.AppearanceTables appearanceTables;
    private com.game.scene.rename.PlayerRenameTables renameTables;
    private com.game.scene.afkpass.AfkPassTables afkPassTables;
    private com.game.scene.merchant.MysteryMerchantTables mysteryMerchantTables;
    private com.game.scene.season.SeasonTables seasonTables;
    private com.game.scene.trial.TrialJournalTables trialJournalTables;
    private com.game.scene.craft.SkillCraftTables skillCraftTables;
    private com.game.scene.festivalbeast.FestivalBeastTables festivalBeastTables;
    private com.game.scene.spiritshop.SpiritShopTables spiritShopTables;
    private com.game.scene.travelpass.TravelPassTables travelPassTables;
    private com.game.scene.rewardedad.RewardedAdTables rewardedAdTables;
    private com.game.scene.progression.BattleProgressionTables battleProgressionTables;
    private java.util.function.Supplier<com.game.table.JianghuRuleTable> jianghuRule;
    private PlayerBattleService.BattleTerminalReviewer battleTerminalReviewer;
    private java.util.function.Function<com.game.proto.match.StartActivityBattleRequest,
            java.util.concurrent.CompletableFuture<com.game.proto.match.StartActivityBattleResponse>> matchActivityStarter;
    private com.game.scene.mail.PlayerMailOutboxService.MailSender mailOutboxSender;
    private com.game.scene.appearance.DubboCosmeticGiftRemote.FriendRelations friendRelations;
    private com.game.scene.player.SceneTextGuard textGuard;
    private final NodeLinkAuth linkAuth;
    private final SceneMetrics metrics;
    private final AuditProperties audit;
    private final SceneBattleTables battleTables;
    private final SceneBattleMetrics battleMetrics;
    private String instanceId = UUID.randomUUID().toString();
    private final com.game.scene.admin.SceneMaintenanceController.Gate maintenance=new com.game.scene.admin.SceneMaintenanceController.Gate();
    private com.game.common.sql.WriterAuthority writerBoot;
    private boolean maintenanceStorageStopped;
    @FunctionalInterface private interface PublicationStart{void start()throws Exception;}
    private PublicationStart publicationStart;
    private com.game.player.store.state.SqlWriterMaintenanceReceipt.IssuerReadiness preparedSource,preparedSourceRequest;
    private com.game.player.store.state.SqlWriterMaintenanceReceipt.SourceOpenAck sourceOpenIntent,sourceOpenAck;
    public synchronized SceneNode withAppearanceTables(com.game.scene.appearance.AppearanceTables appearanceTables) {
        if (running) throw new IllegalStateException("节点已启动");
        this.appearanceTables = java.util.Objects.requireNonNull(appearanceTables);
        return this;
    }

    public synchronized SceneNode withRenameTables(com.game.scene.rename.PlayerRenameTables renameTables) {
        if (running) throw new IllegalStateException("节点已启动");
        this.renameTables = java.util.Objects.requireNonNull(renameTables);
        return this;
    }

    public synchronized SceneNode withAfkPassTables(com.game.scene.afkpass.AfkPassTables afkPassTables) {
        if (running) throw new IllegalStateException("节点已启动");
        this.afkPassTables = java.util.Objects.requireNonNull(afkPassTables);
        return this;
    }

    public synchronized SceneNode withMysteryMerchantTables(com.game.scene.merchant.MysteryMerchantTables mysteryMerchantTables) {
        if (running) throw new IllegalStateException("节点已启动");
        this.mysteryMerchantTables = java.util.Objects.requireNonNull(mysteryMerchantTables);
        return this;
    }

    public synchronized SceneNode withSpiritShopTables(com.game.scene.spiritshop.SpiritShopTables spiritShopTables) {
        if (running) throw new IllegalStateException("节点已启动");
        this.spiritShopTables = java.util.Objects.requireNonNull(spiritShopTables);
        return this;
    }

    public synchronized SceneNode withTravelPassTables(com.game.scene.travelpass.TravelPassTables travelPassTables) {
        if (running) throw new IllegalStateException("节点已启动");
        this.travelPassTables = java.util.Objects.requireNonNull(travelPassTables);
        return this;
    }

    public synchronized SceneNode withRewardedAdTables(com.game.scene.rewardedad.RewardedAdTables rewardedAdTables) {
        if (running) throw new IllegalStateException("节点已启动");
        this.rewardedAdTables = java.util.Objects.requireNonNull(rewardedAdTables);
        return this;
    }

    public synchronized SceneNode withBattleProgressionTables(com.game.scene.progression.BattleProgressionTables battleProgressionTables) {
        if (running) throw new IllegalStateException("节点已启动");
        this.battleProgressionTables = java.util.Objects.requireNonNull(battleProgressionTables);
        return this;
    }

    /** 江湖战书与败印的规则行；取不到行时玩法按未开放处理（{@link com.game.scene.jianghu.JianghuService}）。 */
    public synchronized SceneNode withJianghuRule(java.util.function.Supplier<com.game.table.JianghuRuleTable> jianghuRule) {
        if (running) throw new IllegalStateException("节点已启动");
        this.jianghuRule = java.util.Objects.requireNonNull(jianghuRule);
        return this;
    }

    /** 冻结到期、道具预留与战书银两复核时查 match 的 SQL 终局；null = 只看 Redis 待结算记录的旧规则（仅开发）。 */
    public synchronized SceneNode withBattleTerminalReviewer(PlayerBattleService.BattleTerminalReviewer battleTerminalReviewer) {
        if (running) throw new IllegalStateException("节点已启动");
        this.battleTerminalReviewer = battleTerminalReviewer;
        return this;
    }

    public synchronized SceneNode withSeasonTables(com.game.scene.season.SeasonTables seasonTables) {
        if (running) throw new IllegalStateException("节点已启动");
        this.seasonTables = java.util.Objects.requireNonNull(seasonTables);
        return this;
    }

    public synchronized SceneNode withTrialJournalTables(com.game.scene.trial.TrialJournalTables trialJournalTables) {
        if (running) throw new IllegalStateException("节点已启动");
        this.trialJournalTables = java.util.Objects.requireNonNull(trialJournalTables);
        return this;
    }

    public synchronized SceneNode withSkillCraftTables(com.game.scene.craft.SkillCraftTables skillCraftTables) {
        if (running) throw new IllegalStateException("节点已启动");
        this.skillCraftTables = java.util.Objects.requireNonNull(skillCraftTables);
        return this;
    }

    public synchronized SceneNode withFestivalBeastTables(com.game.scene.festivalbeast.FestivalBeastTables festivalBeastTables) {
        if (running) throw new IllegalStateException("节点已启动");
        this.festivalBeastTables = java.util.Objects.requireNonNull(festivalBeastTables);
        return this;
    }

    public synchronized SceneNode withMatchActivityStarter(
            java.util.function.Function<com.game.proto.match.StartActivityBattleRequest,
                    java.util.concurrent.CompletableFuture<com.game.proto.match.StartActivityBattleResponse>> starter) {
        if (running) throw new IllegalStateException("节点已启动");
        this.matchActivityStarter = starter;
        return this;
    }

    public synchronized SceneNode withMailOutboxSender(
            com.game.scene.mail.PlayerMailOutboxService.MailSender mailOutboxSender) {
        if (running) throw new IllegalStateException("节点已启动");
        this.mailOutboxSender = mailOutboxSender;
        return this;
    }

    /** @param friendRelations null = 没配好友服务地址：好友赠礼一律送不出去、也不扣钱 */
    public synchronized SceneNode withFriendRelations(
            com.game.scene.appearance.DubboCosmeticGiftRemote.FriendRelations friendRelations) {
        if (running) throw new IllegalStateException("节点已启动");
        this.friendRelations = friendRelations;
        return this;
    }

    public synchronized SceneNode withTextGuard(com.game.scene.player.SceneTextGuard textGuard) {
        if (running) throw new IllegalStateException("节点已启动");
        this.textGuard = textGuard;
        return this;
    }

    public synchronized SceneNode withMaintenanceBoot(com.game.common.sql.WriterAuthority boot){
        if(running)throw new IllegalStateException("节点已启动");writerBoot=java.util.Objects.requireNonNull(boot);
        var bytes=java.nio.ByteBuffer.wrap(boot.instanceId());instanceId=new UUID(bytes.getLong(),bytes.getLong()).toString();
        if(boot.prepareOnly())maintenance.prepareOnly();return this;
    }
    /** 最近一次目录快照里的在线人数（停服写回没能执行时报告用，任意线程可读）。 */
    private final AtomicInteger approxPlayers = new AtomicInteger();

    // 以下在 start() 里依序创建、release() 里逆序释放；租约丢失回调在调度线程上读取，所以都是 volatile。
    private volatile ScheduledExecutorService scheduler;
    private volatile NodeIdLease lease;
    private volatile NodeIdLease guidLease;
    private volatile LeaseGatedSnowflake sceneGuids;
    private final Object guidLock = new Object();
    private volatile boolean closing;
    private volatile boolean identityRecovering;
    /** 仅逻辑线程更新，管理探针不跨线程遍历场景集合。 */
    private volatile boolean hasActiveWorldChannel;
    private volatile boolean evacuating;
    private final AtomicBoolean conflictExitScheduled = new AtomicBoolean();
    /** 只在逻辑线程上创建 / 完成；停止线程只等待 future。 */
    private CompletableFuture<String> evacuationDone;
    private ScheduledFuture<?> evacuationCheck;
    private volatile DefaultEventLoop logicLoop;
    private volatile LoopLiveness logicLiveness;
    private volatile ThreadPoolExecutor storageExecutor;
    private volatile ThreadPoolExecutor contentGuardExecutor;
    /** 玩家存储（停服时关存储线程池之前，等在途交出 / 探测的结局处理完）。 */
    private volatile StoragePlayerRepository playerRepository;
    private volatile TradeFreezeRecovery tradeFreezeRecovery;
    private volatile GateLinks links;
    private volatile SceneWorld world;
    /** 资产通道的进程内入口（跨进程传输 {@link #assetRpc} 接在它外面）。 */
    private volatile AssetOpEndpoint assetOps;
    /** 资产通道的跨进程提供方（Dubbo Triple，按节点直连）与它的回写线程池。 */
    private volatile SceneAssetOpProvider assetProvider;
    private volatile ThreadPoolExecutor assetReplyExecutor;
    private volatile SceneRpcServer assetRpc;
    private volatile DubboInboxTransport inboxTransport;
    private volatile InboxService inboxService;
    private volatile ScheduledFuture<?> inboxTask;
    private volatile ScheduledFuture<?> mailOutboxTask;
    /** 回合制战斗（批次 6.3）：逻辑线程上的业务与它的 Dubbo 提供方（与资产通道同一个端口、同一个回写池）。 */
    private volatile PlayerBattleService battleService;
    private volatile SceneBattleProvider battleProvider;
    private volatile ScheduledFuture<?> battleReaperTask;
    private volatile ScheduledFuture<?> frameTask;
    private volatile ScheduledFuture<?> saveTask;
    private volatile ScheduledFuture<?> locationTask;
    private volatile ScheduledFuture<?> drainTask;
    private volatile ScheduledFuture<?> mysteryMerchantTask;
    private volatile ScheduledFuture<?> craftProxyStallTask;
    private volatile ChannelPlanFollower channelFollower;
    private volatile NodeLinkServer linkServer;
    private volatile SceneDirectoryPublisher publisher;
    private volatile OwnerLeaseRenewer leaseRenewer;
    /** 跨节点换图选目标的 scene-manager 客户端（逻辑线程停了之后才关）。 */
    private volatile SceneManagerSwitchTargets switchTargets;
    /** 离线托管角色的落点客户端（同上，逻辑线程停了之后才关）。 */
    private volatile RemoteHostedPlacements hostedPlacements;
    private volatile OwnerTakeoverSubscriber takeoverSubscriber;
    private volatile GainBlockSync gainBlockSync;
    private volatile int gainBlockListener = -1;
    private volatile boolean running;

    /**
     * @param attributeTables 属性加点配表视图（与 {@code tables} 来自同一份配表快照）
     * @param bagTables       背包配表视图（同上）
     * @param missionTables   任务配表视图（同上）
     * @param skillTables     技能配表视图（同上）
     * @param petTables       宝宝配表视图（同上）
     * @param redisKeys 本部署命名空间的 Redis 键（节点号租约、目录、位置、战斗锁、频道计划、接管与掉落阻断频道）
     * @param audit    审计配置，本节点只看开没开：记录随存档进发件箱，转发到 Kafka 是 game-data 的事
     * @param linkAuth gate 链路握手鉴权（密钥来自环境变量 {@code GAME_NODE_LINK_SECRET}，须与 gate 一致）
     * @param metrics  scene 指标（各组件共用一份）
     * @param battleTables  回合制战斗的配表视图（指纹、技能可施放、道具 battle_usable、职业初值）
     * @param battleMetrics 回合制战斗的指标
     */
    public SceneNode(SceneNodeProperties props, RedissonClient redis, RedisKeys redisKeys, PlayerStore playerStore, PlayerTradeStore playerTrades,
                     MessageIdRegistry registry, SceneTables tables, AttributeTables attributeTables, BagTables bagTables,
                     MissionTables missionTables, SkillTables skillTables, PetTables petTables, NodeLinkAuth linkAuth,
                     SceneMetrics metrics, AuditProperties audit, SceneBattleTables battleTables,
                     SceneBattleMetrics battleMetrics) {
        this.props = props;
        this.redis = redis;
        this.redisKeys = Objects.requireNonNull(redisKeys, "redisKeys");
        this.playerStore = playerStore;
        this.playerTrades = playerTrades;
        this.registry = registry;
        this.tables = tables;
        this.attributeTables = attributeTables;
        this.bagTables = bagTables;
        this.missionTables = missionTables;
        this.skillTables = skillTables;
        this.petTables = petTables;
        this.linkAuth = linkAuth;
        this.metrics = metrics;
        this.audit = audit;
        this.battleTables = battleTables;
        this.battleMetrics = battleMetrics;
    }

    /** 生产构造显式注入同一TiDB事务域；旧签名仅兼容独立场景夹具。 */
    public SceneNode(SceneNodeProperties props,RedissonClient redis,RedisKeys redisKeys,PlayerStore playerStore,PlayerTradeStore playerTrades,
                     MessageIdRegistry registry,SceneTables tables,AttributeTables attributeTables,BagTables bagTables,MissionTables missionTables,
                     SkillTables skillTables,PetTables petTables,NodeLinkAuth linkAuth,SceneMetrics metrics,AuditProperties audit,
                     SceneBattleTables battleTables,SceneBattleMetrics battleMetrics,javax.sql.DataSource teamAuthoritySource) {
        this(props,redis,redisKeys,playerStore,playerTrades,registry,tables,attributeTables,bagTables,missionTables,skillTables,petTables,linkAuth,metrics,audit,battleTables,battleMetrics);
        this.teamAuthoritySource=Objects.requireNonNull(teamAuthoritySource);
    }

    public SceneNode(SceneNodeProperties props, RedissonClient redis, RedisKeys redisKeys, PlayerStore playerStore,
                     PlayerTradeStore playerTrades, MessageIdRegistry registry, SceneTables tables, AttributeTables attributeTables,
                     BagTables bagTables, MissionTables missionTables, SkillTables skillTables, PetTables petTables,
                     NodeLinkAuth linkAuth, SceneMetrics metrics, AuditProperties audit,
                     SceneBattleTables battleTables, SceneBattleMetrics battleMetrics, javax.sql.DataSource source,
                     EvacuationProperties evacuation, Runnable conflictExit) {
        this(props, redis, redisKeys, playerStore, playerTrades, registry, tables, attributeTables, bagTables, missionTables,
                skillTables, petTables, linkAuth, metrics, audit, battleTables, battleMetrics, source);
        this.evacuation = Objects.requireNonNull(evacuation);
        this.conflictExit = Objects.requireNonNull(conflictExit);
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        com.game.common.startup.OpenFileLimit.mustPass("game-scene", 0);
        com.game.common.startup.AdvertiseHost.mustPass("game-scene", "game.advertise-host", props.advertiseHost(),
                RunMode.parse(props.runMode()));
        try {
            doStart();
            running = true;
            // 身份可能在端口初始化期间被占用；启动结束仍必须走已确认冲突的收敛路径。
            if (lease.isLost()) onLeaseLost();
        } catch (Exception e) {
            release();
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("场景节点启动失败", e);
        }
    }

    private void doStart() throws Exception {
        SceneNodeProperties.SceneSettings settings = props.scene();
        int zoneId = props.zoneId();
        SceneMessageIds ids = SceneMessageIds.resolve(registry);

        // 3 条：频道计划拉取与目录发布都可能同步等逻辑线程（各至多 5 s），留一条给节点号续期，续期不被它们拖到有效期之外
        scheduler = Executors.newScheduledThreadPool(SCHED_THREADS, new DefaultThreadFactory("scene-sched", true));
        lease = NodeIdLease.acquireRecoverable(redis, redisKeys, scheduler, NodeTypes.SCENE, zoneId,
                MIN_NODE_ID, MAX_NODE_ID, instanceId, LEASE_TTL, new NodeIdLease.RecoveryListener() {
                    @Override public void onSuspended() { onIdentitySuspended(); }
                    @Override public void onResumed() { onIdentityRecovered(); }
                    @Override public void onRegained(long epoch) { onIdentityRecovered(); }
                    @Override public void onTaken() { onLeaseLost(); }
                });
        int nodeId = lease.nodeId();
        Snowflake snowflake = new Snowflake(nodeId);

        logicLoop = new DefaultEventLoop(new DefaultThreadFactory("scene-logic"));
        logicLiveness = metrics.watchLogicLoop(logicLoop);
        metrics.bindNodeIdentity(() -> lease == null || !lease.isValid() ? lease != null && lease.isLost() ? 2 : 1 : 0,
                () -> evacuating ? 1 : 0);
        // 状态量回调读 volatile 字段（抓取线程上调用，线程安全、不阻塞），组件还没建出来或已释放时报 0。
        metrics.bindLogicQueue(() -> {
            DefaultEventLoop loop = logicLoop;
            return loop == null ? 0 : loop.pendingTasks();
        });
        Executor logic = this::runOnLogic;
        storageExecutor = new ThreadPoolExecutor(settings.storageThreads(), settings.storageThreads(),
                0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(settings.storageQueueCapacity()),
                new DefaultThreadFactory("scene-storage"), new ThreadPoolExecutor.AbortPolicy());
        metrics.bindStorageExecutor(storageExecutor);
        StoragePlayerRepository repository = new StoragePlayerRepository(playerStore, storageExecutor, logic, metrics,
                settings.handOff(),instanceId);
        playerRepository = repository;

        GateLinks gateLinks = new GateLinks(metrics, logic);
        GainAnomalyDetector anomalies = new GainAnomalyDetector(settings.anomaly().defaults(),
                settings.anomaly().currencyThresholds(), settings.anomaly().itemThresholds(), SceneClock.SYSTEM, metrics);
        LeaseGatedSnowflake guids = acquireSceneGuids();
        // 审计记录与它描述的改动同一事务落库：先排进队列，由 SceneWorld 随存档交给存储层
        PlayerAuditOutboxBuffer auditOutbox = audit.enabled()
                ? new PlayerAuditOutboxBuffer(guids, SceneClock.SYSTEM, metrics) : null;
        if (auditOutbox == null) {
            log.warn("Audit is disabled (game.audit.enabled=false): asset transactions only go to the local log {}, no snapshots",
                    AssetAudit.LOGGER);
        }
        AssetAudit assetAudit = AssetAudit.withAssetSaveTrigger(
                auditOutbox == null ? AssetAudit.log() : new OutboxAssetAudit(auditOutbox, SceneClock.SYSTEM, zoneId),
                playerId -> {
                    SceneWorld w = this.world;
                    if (w != null) {
                        w.requestCoalescedAssetSave(playerId);
                    }
                });
        CurrencyService currency = new CurrencyService(assetAudit, anomalies, metrics, SceneClock.SYSTEM);
        // 关闭消费也装配真实服务：目录公布的是生效开关，PENDING 留在独立收件箱；运输失败不产生 SQL 持久确认。
        DubboInboxTransport inboxClient = DubboInboxTransport.direct(settings.inbox().url(), logic);
        inboxTransport = inboxClient;
        BagService bags = new BagService(bagTables, itemGuids(guids), assetAudit, anomalies, metrics);
        startGainBlockSync(currency, bags, settings);
        EquipmentRules equipmentRules = bagTables.equipmentRules() == null
                ? new EquipmentRules(EquipmentTables.empty(), bound -> 0) : bagTables.equipmentRules();
        AttributeService attributes = new AttributeService(attributeTables, SceneClock.SYSTEM, currency, metrics, equipmentRules)
                .withProgressionTables(battleProgressionTables);
        BagFeature bagFeature = new BagFeature(bags, currency);
        EquipmentService equipment = new EquipmentService(equipmentRules, bags, currency, attributes, metrics);
        String proxyStallKey = redisKeys.craftProxyStalls(zoneId);
        String proxyReputationKey = redisKeys.craftProxyReputation(zoneId);
        com.game.scene.craft.CraftProxyStallDirectory craftProxyDirectory = new com.game.scene.craft.CraftProxyStallDirectory(
                new com.game.scene.craft.CraftProxyStallDirectory.BackingStore() {
                    @Override
                    public java.util.concurrent.CompletionStage<Void> putAsync(long masterPlayerId, byte[] payload) {
                        byte[] field = Long.toUnsignedString(masterPlayerId).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        return redis.<byte[], byte[]>getMap(proxyStallKey, ByteArrayCodec.INSTANCE)
                                .fastPutAsync(field, payload).thenAccept(ignored -> { });
                    }
                    @Override
                    public java.util.concurrent.CompletionStage<Void> removeAsync(long masterPlayerId) {
                        byte[] field = Long.toUnsignedString(masterPlayerId).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        return redis.<byte[], byte[]>getMap(proxyStallKey, ByteArrayCodec.INSTANCE)
                                .fastRemoveAsync(field).thenAccept(ignored -> { });
                    }
                    @Override
                    public java.util.concurrent.CompletionStage<byte[]> readAsync(long masterPlayerId) {
                        byte[] field = Long.toUnsignedString(masterPlayerId).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        return redis.<byte[], byte[]>getMap(proxyStallKey, ByteArrayCodec.INSTANCE).getAsync(field);
                    }
                    @Override
                    public java.util.concurrent.CompletionStage<Void> incrReputationAsync(long masterPlayerId,
                                                                                         String fieldSuffix, long delta) {
                        String field = Long.toUnsignedString(masterPlayerId) + ":" + fieldSuffix;
                        return redis.getScript(StringCodec.INSTANCE)
                                .evalAsync(org.redisson.api.RScript.Mode.READ_WRITE,
                                        "return redis.call('HINCRBY', KEYS[1], ARGV[1], tonumber(ARGV[2]))",
                                        org.redisson.api.RScript.ReturnType.INTEGER,
                                        java.util.List.of(proxyReputationKey), field, Long.toString(delta))
                                .thenAccept(ignored -> { })
                                .exceptionally(err -> {
                                    log.warn("craft_proxy_reputation_incr_failed zone={} field={} delta={}",
                                            zoneId, field, delta, err);
                                    return null;
                                });
                    }
                    @Override
                    public java.util.concurrent.CompletionStage<Void> incrHotBucketAsync(long utcHour, long masterPlayerId,
                                                                                         int ordersDelta, int supremeDelta) {
                        String bucketKey = redisKeys.craftProxyHotBucket(zoneId, utcHour);
                        return redis.getScript(StringCodec.INSTANCE)
                                .evalAsync(org.redisson.api.RScript.Mode.READ_WRITE,
                                        com.game.scene.craft.CraftProxyStallDirectory.INCR_HOT_BUCKET_LUA,
                                        org.redisson.api.RScript.ReturnType.INTEGER,
                                        java.util.List.of(bucketKey),
                                        Long.toUnsignedString(masterPlayerId),
                                        Integer.toString(ordersDelta),
                                        Integer.toString(supremeDelta),
                                        Long.toString(com.game.scene.craft.CraftProxyStallDirectory.HOT_BUCKET_TTL_SECONDS))
                                .thenAccept(ignored -> { })
                                .exceptionally(err -> {
                                    log.warn("craft_proxy_hot_bucket_incr_failed zone={} hour={} master_id={}",
                                            zoneId, utcHour, Long.toUnsignedString(masterPlayerId), err);
                                    return null;
                                });
                    }
                    @Override
                    public java.util.concurrent.CompletionStage<Void> setLastBuyerAsync(long masterPlayerId,
                                                                                        String buyerName) {
                        String field = Long.toUnsignedString(masterPlayerId) + ":b";
                        return redis.<String, String>getMap(proxyReputationKey, StringCodec.INSTANCE)
                                .fastPutAsync(field, buyerName).thenAccept(ignored -> { })
                                .exceptionally(err -> {
                                    log.warn("craft_proxy_reputation_buyer_failed zone={} master_id={}", zoneId,
                                            Long.toUnsignedString(masterPlayerId), err);
                                    return null;
                                });
                    }
                    @Override
                    public boolean hasRemoteReputationLedger() {
                        return true;
                    }
                    @Override
                    public java.util.concurrent.CompletionStage<java.util.Optional<com.game.scene.craft.CraftProxyStallDirectory.TakenReputation>>
                    takeReputationAsync(long masterPlayerId) {
                        return redis.getScript(StringCodec.INSTANCE)
                                .<java.util.List<Object>>evalAsync(org.redisson.api.RScript.Mode.READ_WRITE,
                                        com.game.scene.craft.CraftProxyStallDirectory.TAKE_REPUTATION_LUA,
                                        org.redisson.api.RScript.ReturnType.MULTI,
                                        java.util.List.of(proxyReputationKey),
                                        Long.toUnsignedString(masterPlayerId))
                                .thenApply(com.game.scene.craft.CraftProxyStallDirectory::parseTakenReputation)
                                .exceptionally(err -> {
                                    log.warn("craft_proxy_reputation_take_failed zone={} master_id={}", zoneId,
                                            Long.toUnsignedString(masterPlayerId), err);
                                    return java.util.Optional.empty();
                                });
                    }
                }, logic);
        // 请求号是邮件库里的全服唯一键，必须用全服发号；本节点自己的雪花按区占号，两个区的同号节点会发出相同的号，后到的那封就寄不出去
        com.game.scene.mail.PlayerMailOutboxService mailOutboxService = new com.game.scene.mail.PlayerMailOutboxService(
                mailOutboxSender, () -> guids.tryNext().orElse(0L), SceneClock.SYSTEM, logic, metrics);
        com.game.scene.equip.EquipmentCraftService equipmentCraft = new com.game.scene.equip.EquipmentCraftService(
                equipmentRules, bags, currency, attributes, metrics, SceneClock.SYSTEM)
                .withProxyInfrastructure(craftProxyDirectory, mailOutboxService);
        com.game.scene.merchant.MysteryMerchantService mysteryMerchantService = mysteryMerchantTables == null ? null
                : new com.game.scene.merchant.MysteryMerchantService(mysteryMerchantTables, bags, currency, SceneClock.SYSTEM, metrics);
        com.game.scene.spiritshop.SpiritShopService spiritShopService = spiritShopTables == null ? null
                : new com.game.scene.spiritshop.SpiritShopService(spiritShopTables, bags, currency, SceneClock.SYSTEM, metrics);
        com.game.scene.travelpass.TravelPassService travelPassService = travelPassTables == null ? null
                : new com.game.scene.travelpass.TravelPassService(travelPassTables, bags, currency, SceneClock.SYSTEM, metrics);
        com.game.scene.rewardedad.RewardedAdService rewardedAdService = rewardedAdTables == null ? null
                : new com.game.scene.rewardedad.RewardedAdService(rewardedAdTables, currency, SceneClock.SYSTEM, metrics);
        com.game.scene.season.SeasonService seasonService = seasonTables == null ? null
                : new com.game.scene.season.SeasonService(seasonTables, currency, attributes, SceneClock.SYSTEM, metrics)
                        .withRealmLeaderboard(new com.game.scene.season.WuxingRealmLeaderboard(
                                new com.game.scene.season.RedisWuxingRealmLeaderboardStore(redis, redisKeys), logic));
        if (seasonService != null) {
            attributes.withSeason((p, out) -> seasonService.collectEffects(p, SceneClock.SYSTEM.epochMillis(), out),
                    seasonService::activeSeasonId);
        }
        MissionService missions = new MissionService(missionTables, bags, SceneClock.SYSTEM);
        SkillService skills = new SkillService(skillTables, SceneClock.SYSTEM, metrics, ids);
        PetService petService = new PetService(petTables, currency, itemGuids(guids), SceneClock.SYSTEM,
                new SplittableRandom(), metrics).withBags(bags);
        ThreadPoolExecutor guardPool = null;
        if (textGuard != null) {
            guardPool = new ThreadPoolExecutor(2, 8, 30L, TimeUnit.SECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(64),
                    Thread.ofPlatform().name("scene-text-guard-", 0).daemon(true).factory(),
                    new ThreadPoolExecutor.AbortPolicy());
            guardPool.allowCoreThreadTimeOut(true);
            contentGuardExecutor = guardPool;
        }
        PetFeature pets = new PetFeature(petService, registry, textGuard, guardPool, logic);
        com.game.scene.appearance.AppearanceService appearanceService = appearanceTables == null ? null
                : new com.game.scene.appearance.AppearanceService(appearanceTables, bags, SceneClock.SYSTEM, registry)
                        .withCurrency(currency)
                        .withCosmeticGiftSendEnabled(settings.gift().sendEnabled());
        com.game.scene.appearance.CosmeticGiftService giftService = appearanceService == null || travelPassService == null ? null
                : new com.game.scene.appearance.CosmeticGiftService(appearanceService, appearanceTables, travelPassService, currency,
                        mailOutboxService, new com.game.scene.appearance.DubboCosmeticGiftRemote(friendRelations,
                                inboxClient::enqueueCosmeticGiftCredit), () -> guids.tryNext().orElse(0L), SceneClock.SYSTEM, logic, registry);
        if (rewardedAdService != null) {
            rewardedAdService.withServices(seasonService, appearanceService, mysteryMerchantService);
        }
        com.game.scene.rename.PlayerRenameService renameService = renameTables == null ? null
                : new com.game.scene.rename.PlayerRenameService(renameTables, bags, SceneClock.SYSTEM, registry,
                        textGuard, guardPool, logic);
        com.game.scene.afkpass.AfkPassService afkPassService = afkPassTables == null ? null
                : new com.game.scene.afkpass.AfkPassService(afkPassTables, currency, SceneClock.SYSTEM,
                        new com.game.scene.afkpass.AfkPassService.ProjectionSink() {
                            @Override
                            public java.util.concurrent.CompletionStage<Boolean> set(long playerId, long expiresAtSec, Duration ttl) {
                                String key = redisKeys.playerAfkPass(playerId);
                                return redis.getBucket(key, org.redisson.client.codec.StringCodec.INSTANCE)
                                        .setAsync(Long.toUnsignedString(expiresAtSec), ttl)
                                        .thenApply(ignored -> true)
                                        .exceptionally(err -> false);
                            }
                            @Override
                            public java.util.concurrent.CompletionStage<Boolean> delete(long playerId) {
                                String key = redisKeys.playerAfkPass(playerId);
                                return redis.getBucket(key, org.redisson.client.codec.StringCodec.INSTANCE)
                                        .deleteAsync()
                                        .thenApply(ignored -> true)
                                        .exceptionally(err -> false);
                            }
                        }, logic);
        PlayerSnapshots snapshots = auditOutbox == null ? PlayerSnapshots.NONE
                : new OutboxPlayerSnapshots(auditOutbox, zoneId, settings.auditSnapshot());
        // 组队跟随：进场 / 换场景后异步读成员关系（数据库读不在逻辑线程上等），结果投递回逻辑线程（team-spec §6.10）
        TeamMembershipReader teamMemberships = new TeamMembershipReader(teamAuthoritySource,
                TeamFollowService.yieldingReads(storageExecutor, settings.storageQueueCapacity() / 2));
        // 6.3：与成员关系那次读并行发战斗锁 EXISTS（存在或读失败都按在途、不跟随，scene-battle-spec §7.13）
        BattleLockReader battleLocks = new BattleLockReader(redis, redisKeys);
        // 队长不在本节点时按他的位置记录找他（断线保留与离线托管中的人也有这条记录）
        PlayerLocationDirectory playerLocations = new PlayerLocationDirectory(redis, redisKeys);
        TeamFollowService teamFollow = new TeamFollowService(teamMemberships::readAsync, battleLocks::exists, logic, metrics)
                .withCrossNodeFollow(zoneId, leaderId -> playerLocations.readHolderAsync(leaderId)
                        .thenApply(read -> java.util.Optional.ofNullable(read.location())
                                .map(at -> new TeamFollowService.LeaderLocation(at.getZoneId(), at.getSceneId(), at.getSceneConfigId()))));
        // 找宗师代工：下单、预览、看摊位列表派发之前现读买家的队伍名单与宗师的摊位（mmorpg craft-proxy 设计 §8）
        com.game.scene.craft.ProxyOrderReader proxyOrderReads = new com.game.scene.craft.ProxyOrderReader(
                teamMemberships::readAsync, craftProxyDirectory, logic);
        // 跨节点换图（批次 5.2，scene-handoff-spec §5.4–§5.8）：选目标经 Dubbo 直连 scene-manager（引用在第一次调用时才建，不阻塞启动）；
        // 交出进场成功后的立即续约经 leaseRenewer（它在下面才建，所以经 volatile 字段转一手，还没建出来 / 已停时跳过，周期续约兜底）
        switchTargets = SceneManagerSwitchTargets.dubbo(settings.sceneManagerUrl(), zoneId, nodeId, instanceId,
                lease::leaseEpoch, logic, settings.switchResolveTimeout());
        CrossNodeSwitch crossNode = new CrossNodeSwitch(nodeId, switchTargets, owned -> {
            OwnerLeaseRenewer renewer = leaseRenewer;
            if (renewer != null) {
                renewer.renewSoon(owned);
            }
        }, settings.switchResolveTimeout(), settings.transferTombstoneTtl(),
                new com.game.scene.transfer.SharedPlayerChannels(zoneId,
                        new com.game.discovery.world.RedissonWorldChannelDirectoryStore(redis, redisKeys),
                        new com.game.discovery.world.RedissonChannelSwitchCooldown(redis, redisKeys), storageExecutor, logic),
                evacuation.policy());
        // 离线托管角色搬去别的节点（跟随、排空、回主城）没有 gate 可以改绑，直连目标节点的落点入口；没成的由 login 的归位对账接着管
        NodeDirectory<SceneNodeInfo> sceneNodes = new NodeDirectory<>(redis, redisKeys, NodeTypes.SCENE, SceneNodeInfo.parser());
        RemoteHostedPlacements hosted = new RemoteHostedPlacements(new HostedRoles(redis, redisKeys), instanceId,
                targetNodeId -> sceneNodes.findAsync(zoneId, targetNodeId),
                new com.game.api.rpc.NodeRpcClients<>("game-scene-hosted", com.game.api.SceneHostedPlacementService.class,
                        com.game.api.DubboGroups.SCENE_HOSTED, RemoteHostedPlacements.CALL_TIMEOUT, "scene-hosted-connect"),
                logic, SceneClock.SYSTEM);
        hostedPlacements = hosted;
        scheduler.scheduleWithFixedDelay(hosted::evictIdleClients, 1, 1, TimeUnit.MINUTES);
        // 跨 zone 传送（批次 5.4，zone-travel-spec §5.5）：选目标复用同一个 scene-manager 客户端；受理前的在队检查与组队跟随共用成员关系的读口。
        // 两个时限与 63 共用配置键，但装配记录各带各的——226 不依赖跨节点换图是否启用
        ZoneTravel zoneTravel = new ZoneTravel(zoneId, switchTargets, new TravelTeamChecks(teamMemberships::readAsync, logic),
                settings.travel().teamCheckTimeout(), settings.switchResolveTimeout(), settings.transferTombstoneTtl());
        // 镜像 / 副本实例（批次 5.3，dungeon-mirror-spec §6）：取号复用同一个 scene-manager 客户端（同一个 Dubbo 引用，retries = 0）；
        // 实例建立 / 回收 / 级联 / 销毁后立即补发目录（目录是实例的唯一登记，D1）
        SceneNodeProperties.InstanceSettings instance = settings.instance();
        SceneInstances instances = new SceneInstances(nodeId, switchTargets, instance.mirrorIdleTimeout(),
                instance.idleTimeout(), instance.reclaimGrace(), instance.maxPerNode(), instance.maxPerCreator(),
                settings.switchResolveTimeout(), this::requestDirectoryPublish);
        // 回合制战斗（批次 6.3，scene-battle-spec §7）：冻结 / 确认 / 进场恢复 / reaper / 结算应用 / 销账都在逻辑线程上，Redis 脚本异步；
        // 世界的战斗钩子就是它（进场恢复、落盘后销账、原地解冻后重跑进场恢复），世界建好后再绑定
        BattleSettlementService settlements = new BattleSettlementService(currency, bags, petService, missions, battleTables,
                battleMetrics, SceneClock.SYSTEM, registry.requireId("ScenePetClientPlayer", "NotifyPetListChanged"))
                .withProgression(attributes, battleProgressionTables)
                .withMailOutboxService(mailOutboxService);
        com.game.scene.jianghu.JianghuService jianghuService = jianghuRule == null ? null
                : new com.game.scene.jianghu.JianghuService(currency, bags, jianghuRule, SceneClock.SYSTEM::epochMillis, metrics);
        if (jianghuService != null) {
            settlements.withJianghuService(jianghuService);
        }
        if (seasonService != null) {
            settlements.withSeasonService(seasonService);
        }
        if (travelPassService != null) {
            settlements.withTravelPassService(travelPassService);
        }
        com.game.scene.trial.TrialJournalService trialJournalService = trialJournalTables == null ? null
                : new com.game.scene.trial.TrialJournalService(trialJournalTables, bags, appearanceService,
                        SceneClock.SYSTEM, metrics, seasonService == null ? () -> 0 : seasonService::activeSeasonId);
        if (trialJournalService != null) {
            settlements.withTrialJournalService(trialJournalService);
        }
        com.game.scene.festivalbeast.FestivalBeastService festivalBeastService = festivalBeastTables == null ? null
                : new com.game.scene.festivalbeast.FestivalBeastService(
                        festivalBeastTables, petService, SceneClock.SYSTEM,
                        registry.requireId("ScenePetClientPlayer", "NotifyPetListChanged"));
        if (festivalBeastService != null) {
            var starter = matchActivityStarter;
            if (starter != null) {
                festivalBeastService.withLaunchSender((req, cb) -> {
                    starter.apply(req).whenComplete((rep, err) -> {
                        try {
                            logic.execute(() -> cb.onReply(err == null && rep != null, rep));
                        } catch (java.util.concurrent.RejectedExecutionException ignored) {
                            // 节点停服后丢弃迟到回调
                        }
                    });
                    return true;
                });
            }
            settlements.withFestivalBeastService(festivalBeastService);
        }
        PlayerBattleService battle = new PlayerBattleService(BattleLocks.redis(new BattleRedis(redis, redisKeys)), settlements,
                battleTables, petService, player -> battleRouting(gateLinks, player, zoneId, nodeId), teamFollow, battleMetrics,
                SceneClock.SYSTEM, logic, registry.requireId("BattleClientPlayer", "NotifyBattleReconnect"),
                registry.requireId("BattleClientPlayer", "NotifyBattleEnd"))
                .withProgressionPush(attributes,
                        registry.requireId("SceneAttributeClientPlayer", "NotifyAttributePanelChanged"),
                        registry.requireId("ScenePetClientPlayer", "NotifyPetListChanged"))
                .withJianghuService(jianghuService)
                .withBattleTerminalReviewer(battleTerminalReviewer);
        if (trialJournalService != null) {
            battle.withTrialJournalService(trialJournalService);
        }
        if (festivalBeastService != null) {
            battle.withFestivalBeastService(festivalBeastService);
        }
        if (seasonService != null) {
            battle.withSeasonService(seasonService);
        }
        InboxService inbox = new InboxService(InboxConsumers.production(currency, bags, battle, giftService), inboxClient, SceneClock.SYSTEM,
                metrics, new InboxService.Settings(settings.inbox().consumerEnabled(), settings.inbox().periodicFetchMinutes()),
                () -> nodeId, () -> ThreadLocalRandom.current().nextInt(1001));
        // 进场景前的规整：先背包（坏档拒绝进场），再属性、宝宝（同基线加载顺序），最后重建任务索引
        SceneWorld sceneWorld = new SceneWorld(tables, ids, gateLinks, repository, snowflake::nextId,
                SceneClock.SYSTEM, metrics, player -> {
                    bags.initializeOnLoad(player);
                    attributes.initializeOnLoad(player);
                    petService.initializeOnLoad(player);
                    missions.initializeOnLoad(player);
                    skills.initializeOnLoad(player);
                    if (appearanceService != null) {
                        appearanceService.initializeOnLoad(player);
                    }
                    if (player.craft().state().getProxyStallOpen()) {
                        craftProxyDirectory.syncPlayer(player);
                    }
                    AssetOpService.checkLedgerOnLoad(player);
                    InboxService.checkLedgerOnLoad(player);
                    // 战斗结算账本损坏时大声报一次（结算一律延后、备战一律 1006，原样保留；scene-battle-spec §7.12，D24）
                    PlayerBattleService.checkLedgerOnLoad(player);
                }, snapshots, new RedisPlayerLocations(playerLocations, zoneId, nodeId, logic), teamFollow,
                crossNode, instances, battle, zoneTravel, inbox,
                new com.game.scene.world.SceneAdmissionSource(Integer.toUnsignedString(nodeId), instanceId, zoneId));
        inbox.attach(sceneWorld);
        bags.withOnInventorySpaceFreed(inbox::onBagSpaceFreed);
        if (giftService != null) {
            giftService.attach(sceneWorld);
        }
        if (auditOutbox != null) {
            sceneWorld.withAuditOutboxBuffer(auditOutbox);
        }
        inboxService = inbox;
        battle.attach(sceneWorld);
        battleService = battle;
        links = gateLinks;
        world = sceneWorld;
        skills.registerActionStateExitHook(SkillService.STATE_COMBAT, (player, reason) -> {
            if (reason == com.game.common.combatai.StateMutexMatrix.StateExitReason.INTERRUPTED) {
                skills.interruptActiveCast(sceneWorld, player, 0);
            }
        });
        sceneWorld.attachSkills(skills);
        skills.registerActionStateExitHook(SkillService.STATE_TEAM_FOLLOW, (player, reason) -> {
            if (reason == com.game.common.combatai.StateMutexMatrix.StateExitReason.INTERRUPTED) {
                sceneWorld.teamFollowCoordinator().detach(sceneWorld, player,
                        com.game.proto.TeamFollowStopReason.TEAM_FOLLOW_STOP_REASON_LEFT_FOLLOW);
            }
        });
        sceneWorld.withLogicThreadGuard(() -> {
                    DefaultEventLoop l = logicLoop;
                    return l == null || l.inEventLoop();
                })
                .withAfkPassService(afkPassService)
                .withConnectionLostHold(true)
                .withHostedPlacements(hosted)
                .withSyncDigests(new com.game.scene.storage.RedisPlayerSyncDigests(redis, redisKeys, logic));
        AssetWakePublisher assetWakes = new AssetWakePublisher(redis, redisKeys);
        sceneWorld.withAssetWakes(assetWakes::onEntered, assetWakes::onBattleFreezeCleared);
        if (seasonService != null) {
            sceneWorld.withActiveSeason(seasonService::activeSeasonId);
        }
        final int starterPetListPushId = registry.requireId("ScenePetClientPlayer", "NotifyPetListChanged");
        craftProxyDirectory.withReputationCallbacks(sceneWorld::playerById, sceneWorld::requestKeyProgressSave);
        sceneWorld.withOnEnteredPostBattle(player -> {
            PetService.StarterGrantResult grant = petService.ensureStarterPetGranted(player);
            if (grant == PetService.StarterGrantResult.GRANTED) {
                sceneWorld.sendTo(player, com.game.scene.world.SceneMessageIds.push(starterPetListPushId,
                        com.game.proto.PetListChangedS2C.newBuilder().setPets(petService.buildList(player)).build()));
                sceneWorld.requestSave(player);
            } else if (grant == PetService.StarterGrantResult.MARKED_EXISTING) {
                sceneWorld.requestSave(player);
            }
            if (craftProxyDirectory.drainPendingReputation(player)) {
                sceneWorld.requestKeyProgressSave(player);
            }
        });
        battle.withInboxFailureHandler((player,failure)->sceneWorld.discardUnpersistedBattleEffect(player,player.ownerEpoch(),failure));
        repository.onFinalApplied(sceneWorld::onFinalApplied);
        repository.startFinalRecovery(scheduler);
        TradeFreezeRecovery tradeFreezes = new TradeFreezeRecovery(playerTrades, instanceId, storageExecutor, logic,
                (request, drained) -> sceneWorld.drainForTrade(request.request().playerId(), request.ownerEpoch(), drained));
        tradeFreezeRecovery = tradeFreezes;
        tradeFreezes.start(scheduler);
        int attributePanelPushId = registry.requireId("SceneAttributeClientPlayer", "NotifyAttributePanelChanged");
        assetOps = new AssetOpEndpoint(logic, new AssetOpService(sceneWorld, currency, bags,
                AssetOpAuth.fromEnvironment(), SceneClock.SYSTEM, metrics, petService::transferCapacity)
                .withPetRules(petService::isKnownSpecies, petService::isTransferableSpecies, petService::hasNormalPetSlot)
                .withOnWornRemoved(player -> {
                    attributes.equipmentChanged(player);
                    sceneWorld.sendTo(player, SceneMessageIds.push(attributePanelPushId,
                            com.game.proto.AttributePanelChangedS2C.newBuilder().setPanel(attributes.buildPanel(player)).build()));
                }));
        // 资产通道的跨进程提供方：先建好（导出在接受链路之后、发布目录之前）。回写池队列无界，但同时排队的至多是在途上限条
        assetReplyExecutor = new ThreadPoolExecutor(ASSET_REPLY_THREADS, ASSET_REPLY_THREADS, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(), new DefaultThreadFactory("scene-asset-reply", true));
        metrics.bindAssetReplyExecutor(assetReplyExecutor);
        assetProvider = new SceneAssetOpProvider(() -> assetOps, settings.assetOpMaxInflight(), assetReplyExecutor,
                metrics).withMaintenance(maintenance);
        metrics.bindAssetOpsInFlight(() -> {
            SceneAssetOpProvider p = assetProvider;
            return p == null ? 0 : p.inFlight();
        });
        // 回合制战斗入口的跨进程提供方：同一端口、同一个回写池，在途上限各自独立（scene-battle-spec §7.3）
        battleProvider = new SceneBattleProvider(() -> battleService, instanceId, logic, settings.battleRpcMaxInflight(),
                assetReplyExecutor, battleMetrics).withMaintenance(maintenance);
        RunMode runMode = RunMode.parse(props.runMode());
        if (!RunMode.isRecognized(props.runMode())) {
            log.warn("game.run-mode（GAME_RUN_MODE）取值不认识，按 prod 运行（GM 指令拒绝）: '{}'", props.runMode());
        }
        com.game.scene.craft.SkillCraftService skillCraftService = skillCraftTables == null ? null
                : new com.game.scene.craft.SkillCraftService(skillCraftTables, bags, currency, attributes, petService,
                        SceneClock.SYSTEM, metrics)
                        .withProxyInfrastructure(craftProxyDirectory, mailOutboxService);
        if (skillCraftService != null) {
            sceneWorld.withCraftUnlockGate(skillCraftService::isCraftUnlockGateEnabled);
        }
        com.game.scene.skill.ClassSkillService classSkillService = new com.game.scene.skill.ClassSkillService(currency, attributes, petService)
                .withMetrics(metrics);
        if (seasonService != null) {
            classSkillService.withActiveSeason(seasonService::activeSeasonId);
        }
        if (skillCraftService != null) {
            classSkillService.withCraftUnlockGate(skillCraftService::isCraftUnlockGateEnabled);
        }
        ActivityFeature activityFeature = new ActivityFeature(missions);
        if (festivalBeastService != null) {
            activityFeature.withFestivalBeastService(festivalBeastService);
        }
        if (travelPassService != null) {
            activityFeature.withTravelPassCatalog(travelPassService, appearanceService, spiritShopService);
        }
        AttributeFeature attributeFeature = new AttributeFeature(attributes, registry, (owner, player) -> {
            pets.onOwnerLevelChanged(owner, player);
            missions.onLevelChanged(player);
        });
        var gmCommands = new com.game.scene.admin.SceneGmCommandProvider(() -> sceneWorld,
                new com.game.common.token.GmPlayerCommandAuth(System.getenv(com.game.common.token.GmPlayerCommandAuth.SECRET_ENV), nodeId,
                        () -> System.currentTimeMillis() / 1000),
                runMode.allowsGmCommands(), logic, maintenance, currency, equipment, pets, attributeFeature);
        java.util.List<com.game.scene.world.SceneFeature> features = new java.util.ArrayList<>(List.of(
                new CurrencyFeature(currency), attributeFeature,
                bagFeature, new EquipmentFeature(equipment, equipmentCraft, bagFeature, attributes, proxyOrderReads, registry),
                new com.game.scene.equip.EquipLoadoutFeature(new com.game.scene.equip.EquipLoadoutService(equipment, bags, bagFeature,
                        attributes, petService, seasonService, SceneClock.SYSTEM), attributes, petService, registry),
                new com.game.scene.battle.BattleResultFeature(),
                new MissionFeature(missions), activityFeature,
                new SkillFeature(skills), new com.game.scene.skill.ClassSkillFeature(
                        classSkillService, attributes, registry, petService), pets));
        if (festivalBeastService != null) {
            features.add(new com.game.scene.festivalbeast.FestivalBeastFeature(festivalBeastService));
        }
        if (jianghuService != null) {
            features.add(new com.game.scene.jianghu.JianghuFeature(jianghuService, bagFeature));
        }
        if (appearanceService != null) {
            features.add(new com.game.scene.appearance.AppearanceFeature(appearanceService, giftService));
        }
        if (renameService != null) {
            features.add(new com.game.scene.rename.PlayerRenameFeature(renameService));
        }
        if (afkPassService != null) {
            afkPassService.withBags(bags);
            features.add(new com.game.scene.afkpass.AfkPassFeature(afkPassService, attributes, registry, bagFeature));
        }
        if (mysteryMerchantService != null) {
            features.add(new com.game.scene.merchant.MysteryMerchantFeature(mysteryMerchantService, bagFeature));
        }
        if (spiritShopService != null) {
            features.add(new com.game.scene.spiritshop.SpiritShopFeature(spiritShopService, bagFeature));
        }
        if (travelPassService != null) {
            features.add(new com.game.scene.travelpass.TravelPassFeature(travelPassService, bagFeature));
        }
        if (rewardedAdService != null) {
            features.add(new com.game.scene.rewardedad.RewardedAdFeature(rewardedAdService));
        }
        if (seasonService != null) {
            features.add(new com.game.scene.season.SeasonFeature(seasonService, attributes, registry));
        }
        if (trialJournalService != null) {
            features.add(new com.game.scene.trial.TrialJournalFeature(trialJournalService));
        }
        if (skillCraftService != null) {
            features.add(new com.game.scene.craft.SkillCraftFeature(skillCraftService, attributes, petService, proxyOrderReads, registry));
        }
        ClientRequestHandler requests = new ClientRequestHandler(sceneWorld, registry, ids, runMode, features)
                .withHandoffRetryLater(true);
        log.info("场景请求分发就绪 运行模式={}（GM 指令{}）", runMode, runMode.allowsGmCommands() ? "放行" : "拒绝");
        // 主世界频道（批次 5.1，scene-channels-spec §4.10.5）：节点不再自己发号建场景（D18），按 scene-manager 写在 Redis 的频道计划建。
        // 先登记 zone、同步拉一次计划并在逻辑线程上应用（启动时本地没有场景，只会建出 ACTIVE 记录），再起周期拉取。
        // 拉不到只告警、不带频道启动：领导者下一拍按覆盖规则给本节点铺频道，拉取每周期重试。
        NodeIdLease nodeLease = lease;
        ChannelPlanFollower follower = new ChannelPlanFollower(new RedissonWorldChannelStore(redis, redisKeys), zoneId, nodeId,
                nodeLease::isValid, nodeLease::leaseEpoch,
                (version, mine, epoch) -> callOnLogic(() -> applyChannelPlanForIdentity(nodeLease, epoch, sceneWorld, version, mine)),
                this::requestDirectoryPublish, metrics, epoch -> onPlanSynchronized(nodeLease, epoch));
        channelFollower = follower;
        follower.syncOnce();
        follower.start(scheduler, settings.channelPlanPollInterval());
        // 场景维护：每秒一次（应用计划后另会立即推进一次排空）。排空频道里的人同节点改派，空了即销毁（§4.10.3）；
        // 批次 5.3 起同一个任务里做实例的空闲回收、回收宽限、级联兜底（dungeon-mirror-spec §6.10、§6.11，1 s 粒度）
        drainTask = logicLoop.scheduleAtFixedRate(() -> {
            try {
                if (!nodeLease.isValid()) {
                    identityRecovering = true;
                    sceneWorld.stopAcceptingEnters();
                }
                sceneWorld.maintainScenes();
                if (appearanceService != null) {
                    appearanceService.tickExpiries(sceneWorld);
                }
                if (giftService != null) {
                    giftService.tick();
                }
                if (renameService != null) {
                    renameService.tick(sceneWorld);
                }
                sceneWorld.sweepConnectionLostHolds();
                updateChannelReadiness(sceneWorld);
            } catch (RuntimeException e) {
                log.error("场景维护（排空推进 / 实例回收）这一秒出错，下一秒照常", e);
            }
        }, 1, 1, TimeUnit.SECONDS);
        // 回合制战斗 reaper（scene-battle-spec §7.9）：与帧同一个执行器，启动注册、停服注销；缺省 30 s（本机切片调小）
        long reaperMillis = settings.battle().reaperInterval().toMillis();
        battleReaperTask = logicLoop.scheduleAtFixedRate(() -> {
            try {
                battle.reap();
            } catch (RuntimeException e) {
                log.error("回合制战斗 reaper 这一轮出错，下一轮照常", e);
            }
        }, reaperMillis, reaperMillis, TimeUnit.MILLISECONDS);
        // 拉取、重试与 SQL 已提交账本的 ACK 检查都归同一逻辑线程；发送提醒成功不代表处置或落盘成功。
        inboxTask = logicLoop.scheduleAtFixedRate(() -> {
            try {
                inbox.tick();
            } catch (RuntimeException e) {
                log.error("持久收件箱这一秒出错，条目保留 PENDING，下一秒照常", e);
            }
        }, 1, 1, TimeUnit.SECONDS);
        mailOutboxTask = logicLoop.scheduleAtFixedRate(() -> {
            try {
                mailOutboxService.tick(sceneWorld);
            } catch (RuntimeException e) {
                log.error("待寄邮件出箱这一秒出错，条目保留，下一秒照常", e);
            }
        }, 1, 1, TimeUnit.SECONDS);
        // 场景帧：固定周期触发，SceneTicker 按单调时钟补帧（每次最多 5 帧），帧内异常只记日志、不让定时任务停掉。
        SceneTicker ticker = new SceneTicker(sceneWorld::step, SceneClock.SYSTEM::nanoTime);
        long periodNanos = SceneTicker.STEP_NANOS;
        frameTask = logicLoop.scheduleAtFixedRate(ticker, periodNanos, periodNanos, TimeUnit.NANOSECONDS);
        // 周期存盘：按 0.1 秒一个细槽摊开（总槽数 = 周期秒数 × 10，对齐 mmorpg 2026-11-11 摊细，单次回调工作量降为 1/10）；周期为 0 = 关闭。
        int saveIntervalSeconds = (int) settings.saveInterval().toSeconds();
        if (saveIntervalSeconds > 0) {
            int fineSlots = saveIntervalSeconds * 10;
            saveTask = logicLoop.scheduleAtFixedRate(() -> {
                try {
                    sceneWorld.saveDuePlayers(fineSlots);
                } catch (RuntimeException e) {
                    log.error("周期存盘本槽出错，下一槽照常", e);
                }
            }, 100, 100, TimeUnit.MILLISECONDS);
        }

        // 玩家位置续期：每秒一个槽，每人每 20 s 一次（异步发出，不阻塞逻辑线程）。
        locationTask = logicLoop.scheduleAtFixedRate(() -> {
            try {
                sceneWorld.refreshDueLocations();
            } catch (RuntimeException e) {
                log.error("玩家位置续期这一秒出错，下一秒照常", e);
            }
        }, 1, 1, TimeUnit.SECONDS);

        if (mysteryMerchantService != null) {
            int notifyMerchantId = registry.requireId("SceneMysteryMerchantClientPlayer", "NotifyMysteryMerchant");
            byte[] stateField = "state".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            String merchantKey = redisKeys.mysteryMerchant(zoneId);
            mysteryMerchantTask = scheduler.scheduleWithFixedDelay(() -> {
                try {
                    Object raw = redis.getMap(merchantKey, ByteArrayCodec.INSTANCE).get(stateField);
                    if (!(raw instanceof byte[] bytes) || bytes.length == 0) {
                        return;
                    }
                    com.game.proto.MysteryMerchantState parsed = com.game.proto.MysteryMerchantState.parseFrom(bytes);
                    postToLogic(() -> mysteryMerchantService.applyState(parsed, mysteryMerchantService.nowMillis())
                            .ifPresent(notify -> sceneWorld.broadcastToAllPlayers(SceneMessageIds.push(notifyMerchantId, notify))));
                } catch (Exception e) {
                    log.warn("mystery_merchant_poll_failed zone={}", zoneId, e);
                }
            }, 0, 5, TimeUnit.SECONDS);
        }
        craftProxyStallTask = scheduler.scheduleWithFixedDelay(() -> {
            try {
                postToLogic(craftProxyDirectory::resendUnconfirmedPublishes);
                java.util.Map<byte[], byte[]> raw = redis.<byte[], byte[]>getMap(proxyStallKey, ByteArrayCodec.INSTANCE).readAllMap();
                java.util.Map<String, byte[]> snapshot = new java.util.HashMap<>(raw.size());
                for (var entry : raw.entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        snapshot.put(new String(entry.getKey(), java.nio.charset.StandardCharsets.UTF_8), entry.getValue());
                    }
                }
                java.util.Map<String, String> repSnapshot = redis.<String, String>getMap(proxyReputationKey, StringCodec.INSTANCE).readAllMap();
                long nowUtcHour = com.game.scene.craft.CraftProxyStallDirectory.utcHourOfMillis(SceneClock.SYSTEM.epochMillis());
                java.util.List<Object> hotBucketKeys = new java.util.ArrayList<>(com.game.scene.craft.CraftProxyStallDirectory.HOT_WINDOW_HOURS);
                for (int i = 0; i < com.game.scene.craft.CraftProxyStallDirectory.HOT_WINDOW_HOURS; i++) {
                    hotBucketKeys.add(redisKeys.craftProxyHotBucket(zoneId, nowUtcHour - i));
                }
                java.util.List<Object> hotRaw = redis.getScript(StringCodec.INSTANCE).eval(
                        org.redisson.api.RScript.Mode.READ_ONLY,
                        com.game.scene.craft.CraftProxyStallDirectory.SUM_HOT_24H_LUA,
                        org.redisson.api.RScript.ReturnType.MULTI,
                        hotBucketKeys);
                java.util.Map<String, String> hotSnapshot = com.game.scene.craft.CraftProxyStallDirectory.parseHot24hLuaReply(hotRaw);
                postToLogic(() -> {
                    craftProxyDirectory.applyRemoteSnapshot(snapshot, sceneWorld.playersSnapshot());
                    craftProxyDirectory.applyRemoteReputationSnapshot(repSnapshot);
                    craftProxyDirectory.applyRemoteHot24hSnapshot(hotSnapshot);
                    for (var online : sceneWorld.playersSnapshot()) {
                        if (craftProxyDirectory.drainPendingReputation(online)) {
                            sceneWorld.requestKeyProgressSave(online);
                        }
                    }
                });
            } catch (Exception e) {
                log.warn("craft_proxy_stall_poll_failed zone={}", zoneId, e);
            }
        }, 0, 5, TimeUnit.SECONDS);

        // 归属：接管请求（login → 全部 scene）与续约。都要在接受链路之前就绪：进场的玩家一上来就需要续约、可被接管。
        takeoverSubscriber = new OwnerTakeoverSubscriber(
                redis.getTopic(redisKeys.ownerTakeoverTopic(), ByteArrayCodec.INSTANCE),
                (playerId, epoch) -> postToLogic(() -> sceneWorld.onTakeoverRequested(playerId, epoch)));
        takeoverSubscriber.start();
        leaseRenewer = new OwnerLeaseRenewer(() -> callOnLogic(sceneWorld::ownedPlayers), playerStore, storageExecutor,
                lost -> postToLogic(() -> sceneWorld.onOwnershipLost(lost)));
        leaseRenewer.start(scheduler);

        publicationStart=()->{
        LinkIdentity identity = new LinkIdentity(nodeId, instanceId, zoneId, nodeLease::leaseEpoch);
        SceneLinkService linkService = new SceneLinkService(identity, gateLinks, sceneWorld, requests, metrics);
        AtomicLong linkIds = new AtomicLong();
        Duration handshakeTimeout = settings.linkHandshakeTimeout();
        int maxPendingFrames = settings.linkMaxPendingFrames();
        linkServer = new NodeLinkServer(settings.linkIoThreads());
        metrics.bindGateLinkCount(() -> {
            NodeLinkServer server = linkServer;
            return server == null ? 0 : server.connectionCount();
        });
        int linkPort = linkServer.start(settings.linkBindHost(), settings.linkPort(),
                () -> new NodeLinkHandler(identity, linkAuth, InstantSource.system(), linkService, logic, linkIds,
                        handshakeTimeout, maxPendingFrames, metrics).withMaintenance(maintenance));

        // 资产通道导出：成功之后才把 rpc 地址写进目录（调用方只从目录找它，guild-economy-spec §4.6 第 6 条）；端口被占 / 缺 GAME_DUBBO_SECRET 拒绝启动
        SceneRpcServer rpc = SceneRpcServer.export(assetProvider, battleProvider, new SceneInboxProvider(() -> inboxService, instanceId, logic).withMaintenance(maintenance),
                new com.game.scene.team.SceneTeamProvider(() -> sceneWorld, instanceId, logic),
                new SceneHostedPlacementProvider(() -> sceneWorld, instanceId, logic), gmCommands,
                props.advertiseHost(), settings.assetRpcPort());
        assetRpc = rpc;

        String deploymentBuildId = com.game.discovery.BuildGenerationSelector.composeBuildId(
                System.getenv("GAME_DEPLOYMENT_BUILD_ID"), System.getenv("GAME_WORKLOAD_REVISION"));
        SceneNodeInfo info = SceneNodeInfo.newBuilder()
                .setZoneId(zoneId)
                .setNodeId(nodeId)
                .setInstanceId(instanceId)
                .setLinkHost(props.advertiseHost())
                .setLinkPort(linkPort)
                .setRpcHost(props.advertiseHost())
                .setRpcPort(rpc.port())
                .setInboxConsumerEnabled(inbox.consumerEnabled())
                .setDeploymentBuildId(deploymentBuildId)
                .build();
        publisher = new SceneDirectoryPublisher(sceneNodes, info,
                () -> callOnLogic(() -> {
                    List<SceneEntry> entries = sceneWorld.sceneEntries();
                    approxPlayers.set(entries.stream().mapToInt(SceneEntry::getPlayerCount).sum());
                    return new SceneDirectoryPublisher.Snapshot(entries, sceneWorld.appliedPlanVersion(),
                            sceneWorld.nodeEvacuating(), nodeLease.leaseEpoch());
                }), nodeLease::isValid);
        publisher.start(scheduler);

        log.info("场景节点已启动 zone={} node_id={} instance={} link={}:{} asset_rpc={}:{} 频道计划版本={}", zoneId, nodeId,
                instanceId, props.advertiseHost(), linkPort, props.advertiseHost(), rpc.port(),
                follower.appliedVersion() < 0 ? "未拉到" : Long.toUnsignedString(follower.appliedVersion()));
        };
        if(writerBoot==null||!writerBoot.prepareOnly())publicationStart.start();
    }

    /**
     * 立即补发节点目录：应用了新的频道计划之后（拉取线程）、实例建立 / 回收 / 复活 / 级联 / 销毁之后（场景逻辑线程，批次 5.3）。
     * 任意线程可调，不加锁、不等 Redis（{@link SceneDirectoryPublisher#requestPublishNow} 只标脏，连发合并成至多一个调度任务）；
     * 目录发布者还没建出来或已停时什么也不做。
     */
    private void requestDirectoryPublish() {
        SceneDirectoryPublisher p = publisher;
        if (p != null) {
            p.requestPublishNow();
        }
    }

    /** 新SQL_RELEASED boot先启动真实存储/补偿/消费者，监听与目录仍关闭。 */
    public synchronized com.game.player.store.state.SqlWriterMaintenanceReceipt.IssuerReadiness prepareMaintenanceSource(
            com.game.player.store.state.SqlWriterMaintenanceReceipt.IssuerReadiness input)throws Exception{
        rejectUnknownMaintenance(input);
        if(writerBoot==null||!writerBoot.prepareOnly()||!running||world==null||playerRepository==null||storageExecutor==null||publicationStart==null||maintenance.accepting()||sourceOpenIntent!=null)throw new IllegalStateException("新boot消费者尚未完成prepare-only启动");
        if(input.getIssuerId().isEmpty()||input.getLogicalRole().isBlank()||!java.util.Arrays.equals(input.getInstanceId().toByteArray(),writerBoot.instanceId())||!java.util.Arrays.equals(input.getPhysicalWriterKey().toByteArray(),writerBoot.writerKey())||input.getRegistrationReceiptId().size()!=16||!java.util.Arrays.equals(input.getRegistrationReceiptDigest().toByteArray(),writerBoot.registrationDigest())||input.getPreparedClosedMs()!=0||!input.getConsumerReadyFrontierDigest().isEmpty())throw new IllegalArgumentException("prepare原件身份或结果字段不符");
        verifyPublicationPins(input.getSourcePinsList());try(var connection=teamAuthoritySource.getConnection()){writerBoot.verifyPrepareBinding(connection,writerBoot.maintenanceRunId(),input.getRegistrationReceiptId().toByteArray(),input.getRegistrationReceiptDigest().toByteArray());}
        if(preparedSource!=null){if(!preparedSourceRequest.equals(input))throw new IllegalStateException("prepare请求不能换原件");return preparedSource;}
        if(!maintenance.settled()||storageExecutor.isShutdown())throw new IllegalStateException("prepare仍有UNKNOWN或存储不可用");
        // Scene没有Kafka消费者；实际Redis/存储gate准备检查仍在上方，空组报告不能代替这些检查。
        byte[] report=new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsBytes(java.util.Map.of("groups",java.util.List.of(),"manualAssignments",java.util.List.of()));
        byte[] digest=java.security.MessageDigest.getInstance("SHA-256").digest(report);
        if(input.getSourcePinsList().stream().anyMatch(pin->java.util.Arrays.equals(pin.getSha256().toByteArray(),digest)))throw new IllegalArgumentException("输入source pins不能预填消费者报告摘要");
        var reportPath=writerBoot.persistConsumerReadiness(report);
        if(input.getSourcePinsList().stream().anyMatch(pin->java.nio.file.Path.of(pin.getAbsolutePath()).normalize().equals(reportPath.normalize())))throw new IllegalArgumentException("消费者报告由实际owner生成，输入不能预填同路径");
        var pin=com.game.player.store.state.SqlWriterMaintenanceReceipt.SourcePin.newBuilder().setAbsolutePath(reportPath.toString()).setSha256(com.google.protobuf.ByteString.copyFrom(digest));
        preparedSourceRequest=input;preparedSource=input.toBuilder().setPreparedClosedMs(System.currentTimeMillis()).setConsumerReadyFrontierDigest(com.google.protobuf.ByteString.copyFrom(digest)).addSourcePins(pin).build();return preparedSource;
    }
    public synchronized com.game.player.store.state.SqlWriterMaintenanceReceipt.SourceOpenAck openMaintenanceSource(
            com.game.player.store.state.SqlWriterMaintenanceReceipt.SourceOpenAck input)throws Exception{
        rejectUnknownMaintenance(input);
        if(sourceOpenIntent!=null){if(!sourceOpenIntent.equals(input))throw new IllegalStateException("source open请求不能换目标");if(sourceOpenAck!=null)return sourceOpenAck;throw new IllegalStateException("source open在途或结局UNKNOWN，不重放副作用");}
        if(preparedSource==null||writerBoot==null||input.getOpenRequestId().size()!=16||input.getOpenRequestId().equals(com.google.protobuf.ByteString.copyFrom(new byte[16]))||input.getOpenedMs()!=0||!input.getAcceptedFrontierDigest().isEmpty()||!input.getIssuerId().equals(preparedSource.getIssuerId())||!input.getLogicalRole().equals(preparedSource.getLogicalRole())||!input.getInstanceId().equals(preparedSource.getInstanceId())||!input.getPhysicalWriterKey().equals(preparedSource.getPhysicalWriterKey())||!input.getRegistrationReceiptId().equals(preparedSource.getRegistrationReceiptId())||!input.getRegistrationReceiptDigest().equals(preparedSource.getRegistrationReceiptDigest())||!input.getSourcePinsList().equals(preparedSource.getSourcePinsList()))throw new IllegalArgumentException("source open不是已准备的新boot完整原件");
        verifyPublicationPins(input.getSourcePinsList());byte[] manifest;try(var connection=teamAuthoritySource.getConnection()){manifest=writerBoot.verifyPrepareBinding(connection,input.getOperationId().toByteArray(),input.getRegistrationReceiptId().toByteArray(),input.getRegistrationReceiptDigest().toByteArray());}
        if(!java.util.Arrays.equals(manifest,input.getManifestDigest().toByteArray()))throw new IllegalStateException("source open manifest不符");
        sourceOpenIntent=input;publicationStart.start();maintenance.openPrepared();
        sourceOpenAck=input.toBuilder().setOpenedMs(System.currentTimeMillis()).setAcceptedFrontierDigest(com.google.protobuf.ByteString.copyFrom(maintenance.frontier())).build();return sourceOpenAck;
    }
    private static void rejectUnknownMaintenance(com.google.protobuf.Message input){
        if(!input.getUnknownFields().asMap().isEmpty())throw new IllegalArgumentException("维护原件包含未知字段");
        for(var entry:input.getAllFields().entrySet())if(entry.getKey().getJavaType()==com.google.protobuf.Descriptors.FieldDescriptor.JavaType.MESSAGE){if(entry.getKey().isRepeated())for(Object value:(java.util.List<?>)entry.getValue())rejectUnknownMaintenance((com.google.protobuf.Message)value);else rejectUnknownMaintenance((com.google.protobuf.Message)entry.getValue());}
    }
    private static void verifyPublicationPins(java.util.List<com.game.player.store.state.SqlWriterMaintenanceReceipt.SourcePin> pins)throws Exception{
        if(pins.isEmpty())throw new IllegalArgumentException("缺source pins");java.util.Set<String> paths=new java.util.HashSet<>();
        for(var pin:pins){var path=java.nio.file.Path.of(pin.getAbsolutePath());if(!path.isAbsolute()||pin.getSha256().size()!=32||!paths.add(path.normalize().toString())||!java.nio.file.Files.isRegularFile(path,java.nio.file.LinkOption.NOFOLLOW_LINKS)||java.nio.file.Files.isSymbolicLink(path))throw new IllegalArgumentException("source pin形状不符");var digest=java.security.MessageDigest.getInstance("SHA-256");try(var input=java.nio.file.Files.newInputStream(path)){byte[] block=new byte[65536];int size;while((size=input.read(block))!=-1)digest.update(block,0,size);}if(!java.util.Arrays.equals(digest.digest(),pin.getSha256().toByteArray()))throw new IllegalStateException("source原件已漂移");}
    }

    /** P1永久cut：真实关闭监听、目录与三个provider，存储和最终快照补偿继续存活。 */
    public synchronized com.game.player.store.state.SqlWriterMaintenanceReceipt.IssuerClosure closeMaintenanceRoots(String operation,
            com.game.player.store.state.SqlWriterMaintenanceReceipt.IssuerClosure expected)throws Exception {
        verifyMaintenanceIdentity(expected);maintenance.close(operation,expected.getPermanentRevivalFenceId().toByteArray());
        if(channelFollower!=null)channelFollower.stop();
        if(publisher!=null)publisher.stop(false);
        if(linkServer!=null&&!linkServer.closeAndJoin(Duration.ofSeconds(6)))throw new IllegalStateException("客户端链路实际关闭/IO屏障未完成；保持relay存活");
        if(world!=null)callOnLogic(()->{world.stopAcceptingEnters();return null;});
        if(!maintenance.settled())throw new IllegalStateException("客户端帧/provider仍有未结算或UNKNOWN publication，不能给闭合原件");
        return maintenanceReport(expected,false);
    }
    /** 只在真实TX2 APPLIED/owner释放和已受理工作全部终结后停止relay；失败保留补偿与原writer。 */
    public synchronized com.game.player.store.state.SqlWriterMaintenanceReceipt.IssuerClosure maintenanceStopAndReport(String operation,
            com.game.player.store.state.SqlWriterMaintenanceReceipt.IssuerClosure expected)throws Exception {
        closeMaintenanceRoots(operation,expected);
        if(!maintenance.settled())throw new IllegalStateException("provider尚有在途或UNKNOWN；保持relay存活");
        if(!maintenanceStorageStopped){
            if(playerRepository==null||world==null||logicLoop==null||storageExecutor==null)throw new IllegalStateException("缺少真实scene排空依赖");
            long until=System.nanoTime()+Math.min(props.scene().shutdownSaveTimeout().toNanos(),60_000_000_000L);
            callOnLogic(()->{world.shutdown();if(links!=null)links.closeAll();return null;});
            if(playerRepository.awaitTransfersSettled(Math.max(0,until-System.nanoTime()))!=0
                    ||playerRepository.awaitFinalApplied(Math.max(0,until-System.nanoTime()))!=0
                    ||playerRepository.undeliveredFinalResults()!=0)
                throw new IllegalStateException("最终快照只到TX1、owner未释放或结果UNKNOWN；保持补偿和存储存活");
            if(!playerRepository.stopFinalRecoveryIfApplied())throw new IllegalStateException("最终应用正在并发推进，保持relay存活");
            storageExecutor.shutdown();
            if(!storageExecutor.awaitTermination(Math.max(0,until-System.nanoTime()),TimeUnit.NANOSECONDS))
                throw new IllegalStateException("存储任务尚未真实终止，不生成闭合报告");
            writerBoot.seal();maintenanceStorageStopped=true;
        }
        return maintenanceReport(expected,true);
    }
    private void verifyMaintenanceIdentity(com.game.player.store.state.SqlWriterMaintenanceReceipt.IssuerClosure expected)throws Exception {
        if(writerBoot==null||expected.getIssuerId().isEmpty()||expected.getPermanentRevivalFenceId().size()!=16
                ||!java.util.Arrays.equals(writerBoot.writerKey(),expected.getPhysicalWriterKey().toByteArray())
                ||!java.util.Arrays.equals(writerBoot.instanceId(),expected.getInstanceId().toByteArray())||expected.getLogicalRole().isBlank())
            throw new IllegalArgumentException("维护P0角色/boot/writer原件不符");
        if(expected.getSourceEvidenceCount()==0)throw new IllegalArgumentException("缺少source pins");
        for(var pin:expected.getSourceEvidenceList()){
            var file=java.nio.file.Path.of(pin.getAbsolutePath());
            if(!file.isAbsolute()||pin.getSha256().size()!=32||!java.nio.file.Files.isRegularFile(file))throw new IllegalArgumentException("source pin形状不符");
            try(var input=java.nio.file.Files.newInputStream(file)){var hash=java.security.MessageDigest.getInstance("SHA-256");byte[] block=new byte[65536];int count;while((count=input.read(block))!=-1)hash.update(block,0,count);
                if(!java.security.MessageDigest.isEqual(hash.digest(),pin.getSha256().toByteArray()))throw new IllegalStateException("source pin已漂移");}
        }
    }
    private com.game.player.store.state.SqlWriterMaintenanceReceipt.IssuerClosure maintenanceReport(
            com.game.player.store.state.SqlWriterMaintenanceReceipt.IssuerClosure expected,boolean relayClosed){
        if(relayClosed&&!maintenance.settled())throw new IllegalStateException("publication未闭合");
        return expected.toBuilder().setAcceptingClosedMs(maintenance.closedMs())
                .setAcceptedSettledMs(maintenance.settled()?System.currentTimeMillis():0)
                .setAcceptedFrontierDigest(com.google.protobuf.ByteString.copyFrom(maintenance.frontier()))
                .setUnresolvedPublications(maintenance.unresolved()).build();
    }

    @Override
    public synchronized void stop() {
        if (!running) {
            return;
        }
        running = false;
        log.info("场景节点停止中");
        evacuateBeforeStop();
        closing = true;
        release();
        log.info("场景节点已停止");
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** readiness 同时要求身份已确认、频道已同步且当前未疏散。 */
    public boolean ready() {
        NodeIdLease held = lease;
        return running && maintenance.accepting() && !closing && !identityRecovering && !evacuating && hasActiveWorldChannel
                && held != null && held.isValid();
    }

    /** 逻辑线程卡死（30 秒没跑完一拍）：存活探针据此失败，只有换进程能救。 */
    public boolean logicStalled() {
        LoopLiveness liveness = logicLiveness;
        return liveness != null && liveness.stalled();
    }

    /** 逻辑线程快照；镜像、副本与排空中的世界频道不能证明可承接普通登录。 */
    private void updateChannelReadiness(SceneWorld current) {
        hasActiveWorldChannel = current.sceneEntries().stream()
                .anyMatch(entry -> !entry.getDraining() && com.game.api.ChannelKinds.isWorldChannel(entry.getKind()));
    }

    public String identityState() {
        NodeIdLease held = lease;
        if (held == null || closing) return "stopped";
        if (held.isLost()) return "taken";
        if (!held.isValid() || identityRecovering) return "suspended";
        return evacuating ? "evacuating" : "active";
    }

    /** 在逻辑线程上发起 / 升级疏散，收敛检查只读该线程所有的状态。 */
    private CompletableFuture<String> beginEvacuation(NodeEvacuation.Cause cause) {
        CompletableFuture<String> result = new CompletableFuture<>();
        submitAdmin(result, () -> {
            SceneWorld w = world;
            if (w == null || closing) { result.complete("stopping"); return; }
            w.beginNodeEvacuation(cause, evacuation.budget());
            evacuating = true;
            requestDirectoryPublish();
            if (cause == NodeEvacuation.Cause.ADMIN) { result.complete("marked"); return; }
            if (evacuationDone == null || evacuationDone.isDone()) {
                evacuationDone = new CompletableFuture<>();
                CompletableFuture<String> current = evacuationDone;
                evacuationCheck = logicLoop.scheduleAtFixedRate(() -> {
                    try {
                        if (current.isDone()) return;
                        NodeEvacuation state = w.nodeEvacuation();
                        if (w.nodeEvacuated()) current.complete("drained");
                        else if (state != null && state.expired(System.nanoTime())) current.complete("budget_exceeded");
                        if (current.isDone()) evacuationCheck.cancel(false);
                    } catch (RuntimeException e) {
                        log.warn("疏散收敛检查异常，下个周期重试", e);
                    }
                }, 0, 100, TimeUnit.MILLISECONDS);
            }
            evacuationDone.whenComplete((value, failure) -> {
                if (failure == null) result.complete(value); else result.completeExceptionally(failure);
            });
        });
        return result;
    }

    /** Redis 目录只决定是否值得尝试迁移；无法证明有接客节点时直接走既有最终写回。 */
    private boolean hasOtherEvacuationTarget() {
        NodeIdLease held = lease;
        if (held == null) return false;
        try {
            return new NodeDirectory<>(redis, redisKeys, NodeTypes.SCENE, SceneNodeInfo.parser())
                    .listAsync(props.zoneId()).get(1, TimeUnit.SECONDS).stream()
                    .anyMatch(node -> node.getZoneId() == props.zoneId() && node.getNodeId() != held.nodeId()
                            && !node.getEvacuating() && !node.getInstanceId().isBlank()
                            && !node.getLinkHost().isBlank() && node.getLinkPort() > 0 && node.getLinkPort() <= 65535);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            log.warn("无法确认其他疏散目标，转最终写回", e);
            return false;
        }
    }

    private void evacuateBeforeStop() {
        NodeIdLease held = lease;
        if (!evacuation.evacuateBeforeShutdown() || held == null || !held.isValid() || world == null
                || !hasOtherEvacuationTarget()) return;
        long started = System.nanoTime();
        long deadline = started + evacuation.budget().toNanos();
        CompletableFuture<String> done = beginEvacuation(NodeEvacuation.Cause.SHUTDOWN);
        String outcome = "budget_exceeded";
        try {
            while (deadline - System.nanoTime() > 0) {
                try {
                    outcome = done.get(Math.min(TimeUnit.SECONDS.toNanos(1), deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                    break;
                } catch (TimeoutException timeout) {
                    if (!hasOtherEvacuationTarget()) { outcome = "no_target"; break; }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            outcome = "interrupted";
        } catch (Exception e) {
            outcome = "failed";
            log.warn("停服前疏散失败，继续最终写回", e);
        }
        log.info("停服前疏散完成 result={} elapsed_ms={}", outcome,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
    }

    /** 本场景节点的节点号；没在运行（没启动、正在停）为 0。任意线程可调。 */
    public int nodeId() {
        NodeIdLease l = lease;
        return running && l != null ? l.nodeId() : 0;
    }

    public int zoneId() {
        return props.zoneId();
    }

    /** 本进程的实例 id（启动时随机生成，写进节点目录条目）。 */
    public String instanceId() {
        return instanceId;
    }

    /** 在线玩家数（到逻辑线程上数）；没在运行或逻辑线程没及时应答为 -1。任意线程可调（阻塞至多一个逻辑调用超时）。 */
    public int onlinePlayerCount() {
        SceneWorld w = world;
        if (!running || w == null) {
            return -1;
        }
        try {
            return callOnLogic(w::playerCount);
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return -1;
        }
    }

    /**
     * GM 查实体：到逻辑线程上描述一名玩家（任意线程可调，阻塞至多一个逻辑调用超时）；他不在本节点为 null。
     *
     * @throws Exception 节点没在运行、逻辑线程没及时应答或描述时出错
     */
    public String describePlayer(long playerId, boolean includeValues) throws Exception {
        SceneWorld w = world;
        if (!running || w == null) {
            throw new IllegalStateException("scene node is not running");
        }
        return callOnLogic(() -> w.describePlayer(playerId, includeValues));
    }

    /** 资产通道的进程内入口（任意线程可调）；节点没启动过为 null。 */
    public AssetOpEndpoint assetOps() {
        return assetOps;
    }

    /**
     * dev 管理口建副本（批次 5.3 §6.13；任意线程可调，不阻塞）：业务在逻辑线程上（{@link SceneWorld#createDungeon}，取号经 scene-manager，
     * 结果回到逻辑线程建实例）。节点没在运行、逻辑线程已停或处理出错时异常完成。调用方不再等结果时 {@code cancel} 返回的 future：
     * 还没取号就不取、号回来时不建、刚建好交不回去就当场销毁（不留没人知道号的副本）。
     */
    public CompletableFuture<CreateDungeonInstanceResponse> createDungeonInstance(int dungeonConfigId) {
        CompletableFuture<CreateDungeonInstanceResponse> result = new CompletableFuture<>();
        SceneWorld w = world;
        if (!running || w == null) {
            result.completeExceptionally(new IllegalStateException("场景节点没在运行"));
            return result;
        }
        // result 同时是放弃信号：管理口等超时会 cancel 它，SceneWorld 据此不取号 / 不建 / 建好交不回去就当场销毁
        submitAdmin(result, () -> w.createDungeon(dungeonConfigId, result));
        return result;
    }

    /** dev 管理口显式销毁实例（批次 5.3 §6.11；任意线程可调，不阻塞）：{@link SceneWorld#destroyInstance} 在逻辑线程上执行。 */
    public CompletableFuture<DestroyInstanceResponse> destroyInstance(long sceneId) {
        CompletableFuture<DestroyInstanceResponse> result = new CompletableFuture<>();
        SceneWorld w = world;
        if (!running || w == null) {
            result.completeExceptionally(new IllegalStateException("场景节点没在运行"));
            return result;
        }
        submitAdmin(result, () -> result.complete(
                DestroyInstanceResponse.newBuilder().setTipId(w.destroyInstance(sceneId)).build()));
        return result;
    }

    /**
     * dev 管理口同场景瞬移（2.10 §5.9；任意线程可调，不阻塞）。场景状态只在逻辑任务中访问；HTTP 超时撤掉结果后，
     * 尚未执行的任务不瞬移也不计瞬移指标。任务已开始后与取消发生的极窄竞态，可能已经瞬移但 HTTP 回了 503（dev 验证工具的既定边界）。
     */
    public CompletableFuture<TeleportPlayerResponse> teleportPlayer(long playerId, double x, double y, double z) {
        CompletableFuture<TeleportPlayerResponse> result = new CompletableFuture<>();
        SceneWorld w = world;
        if (!running || w == null) {
            result.completeExceptionally(new IllegalStateException("场景节点没在运行"));
            return result;
        }
        submitAdmin(result, () -> {
            if (result.isDone()) {
                return;
            }
            result.complete(TeleportPlayerResponse.newBuilder()
                    .setTipId(w.adminTeleport(playerId, new Vec3(x, y, z))).build());
        });
        return result;
    }

    /** 管理口的逻辑任务：抛异常或逻辑线程已停时让等着的 HTTP 线程立刻拿到失败，而不是等到超时。 */
    private void submitAdmin(CompletableFuture<?> result, Runnable task) {
        try {
            runOnLogic(() -> {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    result.completeExceptionally(e);
                    throw e;
                }
            });
        } catch (RejectedExecutionException e) {
            result.completeExceptionally(e);
        }
    }

    /**
     * 按启动的逆序释放，每一步都容忍前面没建出来（启动失败时也走这里）：
     * 停频道计划拉取与排空推进 → 摘目录（资产通道的调用方随之找不到本节点）→ 停监听 → 停封禁名单同步、接管订阅与续约 → 断开全部 gate 链路（不再有新帧进来，逻辑线程的积压只减不增）
     * → 逻辑线程上写回全部玩家并关链路，写回提交之后先等在途交出 / 探测的结局在逻辑线程上处理完（其中的「释放 E+1」赶在关池前提交），
     * 再关存储线程池并等写回落库（{@link SceneShutdown}，共用一个停服预算）
     * → 资产通道反导出 → 关线程（逻辑线程停之后才关选目标客户端与资产回写池）→ 最后才释放节点号（写回期间号仍归本实例，别的实例拿不到同一个号）。
     */
    private void release() {
        closing = true;
        // 第一步停频道计划拉取（§4.10.5）：停服期间不再按计划建 / 排空场景；正在跑的一次最多再应用完这一版
        ChannelPlanFollower follower = channelFollower;
        if (follower != null) {
            follower.stop();
        }
        ScheduledFuture<?> drains = drainTask;
        if (drains != null) {
            drains.cancel(false);
        }
        ScheduledFuture<?> inboxChecks = inboxTask;
        if (inboxChecks != null) {
            inboxChecks.cancel(false);
        }
        ScheduledFuture<?> outboxChecks = mailOutboxTask;
        if (outboxChecks != null) {
            outboxChecks.cancel(false);
        }
        ScheduledFuture<?> reaper = battleReaperTask;
        if (reaper != null) {
            reaper.cancel(false);
        }
        ScheduledFuture<?> locationRefresh = locationTask;
        if (locationRefresh != null) {
            locationRefresh.cancel(false);
        }
        ScheduledFuture<?> merchantPoll = mysteryMerchantTask;
        if (merchantPoll != null) {
            merchantPoll.cancel(false);
        }
        ScheduledFuture<?> proxyStallPoll = craftProxyStallTask;
        if (proxyStallPoll != null) {
            proxyStallPoll.cancel(false);
        }
        ScheduledFuture<?> saves = saveTask;
        if (saves != null) {
            // 第一步就停周期存盘：最终写回由下面的停服写回统一做，不让新提交的在线存盘排在停服写回前面占停服预算
            // （SceneWorld.shutdown 也会挡掉之后到期的槽）。
            saves.cancel(false);
        }
        SceneDirectoryPublisher p = publisher;
        NodeIdLease l = lease;
        if (p != null) {
            p.stop(l != null && l.isValid());
        }
        NodeLinkServer server = linkServer;
        if (server != null) {
            server.stopAccepting();
        }
        stopGainBlockSync();
        TradeFreezeRecovery tradeFreezes = tradeFreezeRecovery;
        if (tradeFreezes != null) tradeFreezes.close();
        OwnerTakeoverSubscriber subscriber = takeoverSubscriber;
        if (subscriber != null) {
            subscriber.stop();
        }
        OwnerLeaseRenewer renewer = leaseRenewer;
        if (renewer != null) {
            renewer.stop();
        }
        if (server != null) {
            server.closeLinks();
        }
        ScheduledFuture<?> frames = frameTask;
        if (frames != null) {
            // 停帧：写回之后不再外推（写回任务与帧同在逻辑线程上串行，取消只是省掉之后的空帧）。
            frames.cancel(false);
        }
        SceneWorld w = world;
        GateLinks g = links;
        ThreadPoolExecutor storage = storageExecutor;
        DefaultEventLoop loop = logicLoop;
        StoragePlayerRepository repo = playerRepository;
        if (loop != null && w != null && g != null && storage != null) {
            // 写回之后、关存储线程池之前等在途交出 / 探测的结局在逻辑线程上处理完：其中「释放 E+1」要赶在关池之前提交
            SceneShutdown.TransferSettlement transfers =
                    SceneShutdown.writesThenTransfers(g::awaitTransferWrites,
                            repo == null ? SceneShutdown.TransferSettlement.NONE : repo::awaitTransfersSettled, System::nanoTime);
            SceneShutdown.TransferSettlement finals =
                    repo == null ? SceneShutdown.TransferSettlement.NONE : repo::awaitFinalRegistered;
            SceneShutdown.Result result = SceneShutdown.writeBackThenDrainStorage(loop, () -> {
                int count = w.shutdown();
                g.closeAll();
                return count;
            }, transfers, finals, repo==null?()->0:repo::undeliveredFinalResults,repo==null?()->0:repo::writeFailures,
                    storage, props.scene().shutdownSaveTimeout(), approxPlayers::get, System::nanoTime);
            log.info("停服写回 已执行={} 人数={} 丢弃存储任务={} 未登记最终快照={} 未送达最终结果={} 仓储累计写失败={} clean={}", result.writeBackRan(),
                    result.playersSubmitted(),result.droppedTasks(),result.unregisteredFinals(),result.undeliveredFinalResults(),
                    result.storageWriteFailures(),result.clean());
        } else if (storage != null) {
            storage.shutdownNow();
        }
        if(repo!=null)repo.closeFinalRecovery();
        // 资产通道反导出：在摘目录（第一步）之后、逻辑线程停之前（guild-economy-spec §4.6 第 6 条）。到这里写回都已交出去，
        // 期间到的请求只会是 NOT_HERE；反导出之后调用方连不上 = 传输失败、重投，此前已记账已落库的结局可经离线读已落盘账本终结。
        SceneRpcServer rpc = assetRpc;
        if (rpc != null) {
            rpc.close();
            assetRpc = null;
        }
        if (server != null) {
            server.shutdown();
        }
        ThreadPoolExecutor guardPool = contentGuardExecutor;
        if (guardPool != null) {
            guardPool.shutdownNow();
            contentGuardExecutor = null;
        }
        if (logicLiveness != null) {
            logicLiveness.close();
        }
        if (loop != null) {
            loop.shutdownGracefully(0, 2, TimeUnit.SECONDS).awaitUninterruptibly(5, TimeUnit.SECONDS);
        }
        // 离场只补发此前已获 SQL 回执的前缀。运输保留到存储及逻辑线程排空后，迟到回调被拒也不会把 PENDING 当成功。
        DubboInboxTransport inboxClient = inboxTransport;
        if (inboxClient != null) {
            inboxClient.close();
            inboxTransport = null;
        }
        inboxService = null;
        // 选目标客户端在逻辑线程停之后才关：之后不会再有新的选目标请求（迟到的结果投递被拒、丢弃）
        SceneManagerSwitchTargets targets = switchTargets;
        if (targets != null) {
            targets.close();
            switchTargets = null;
        }
        RemoteHostedPlacements hosted = hostedPlacements;
        if (hosted != null) {
            hosted.close();
            hostedPlacements = null;
        }
        // 回写池在逻辑线程停之后才关：之后不会再有逻辑线程上完成的结局（关闭后迟到的完成由提供方退回到完成线程上直接回写）
        ThreadPoolExecutor replies = assetReplyExecutor;
        if (replies != null) {
            replies.shutdown();
            try {
                if (!replies.awaitTermination(2, TimeUnit.SECONDS)) {
                    replies.shutdownNow();
                }
            } catch (InterruptedException e) {
                replies.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        // 逻辑线程已停、不再发号，才交还发号租约：反过来别的实例可能拿到同一个 worker、发重号
        synchronized (guidLock) {
            NodeIdLease guids = guidLease;
            if (guids != null) guids.close();
        }
        if (l != null) {
            l.close();
        }
        ScheduledExecutorService sched = scheduler;
        if (sched != null) {
            sched.shutdownNow();
        }
    }

    /**
     * 全服发号：占全服范围的号段租约（{@code NodeTypes.SCENE_GUID}），只建一个 {@link LeaseGatedSnowflake}，物品 uuid、资产流水号、快照号、邮件请求号
     * 共用（两个同 worker 的雪花实例会发出相同的号）。不论审计开不开都要：物品入包离不开它。
     */
    private LeaseGatedSnowflake acquireSceneGuids() {
        NodeIdLease guids = acquireGuidLease();
        guidLease = guids;
        sceneGuids = new LeaseGatedSnowflake(new Snowflake(guids.nodeId()), guids::isValid);
        scheduler.scheduleWithFixedDelay(this::recoverGuidWorker, LEASE_TTL.toMillis() / 3,
                LEASE_TTL.toMillis() / 3, TimeUnit.MILLISECONDS);
        log.info("全服发号就绪 worker={}", guids.nodeId());
        return sceneGuids;
    }

    private NodeIdLease acquireGuidLease() {
        return NodeIdLease.acquireRecoverable(redis, redisKeys, scheduler, NodeTypes.SCENE_GUID, GUID_LEASE_SCOPE, 1,
                Snowflake.MAX_WORKER, instanceId, LEASE_TTL, new NodeIdLease.RecoveryListener() {
                    @Override public void onSuspended() { log.warn("全服发号身份挂起，暂停新号"); }
                    @Override public void onResumed() { log.info("全服发号身份恢复"); }
                    @Override public void onRegained(long epoch) { log.info("全服发号原号复占 epoch={}", epoch); }
                    @Override public void onTaken() { log.error("全服发号 worker 已被占用，暂停发号并申请新 worker"); }
                });
    }

    private void recoverGuidWorker() {
        synchronized (guidLock) {
            if (closing || guidLease == null || !guidLease.isLost()) return;
            NodeIdLease replacement = null;
            try {
                replacement = acquireGuidLease();
                sceneGuids.replace(new Snowflake(replacement.nodeId()), replacement::isValid);
                guidLease.close();
                guidLease = replacement;
                log.warn("全服发号已换 worker={}", replacement.nodeId());
            } catch (RuntimeException e) {
                if (replacement != null) replacement.close();
                log.warn("申领新发号 worker 失败，保持暂停，下一轮重试", e);
            }
        }
    }

    /**
     * 回合制战斗快照的路由（scene-battle-spec §7.11 快照表）：会话号；gate 节点号与实例 id 取链路登记表；scene 节点号 / 实例 / zone 取本节点。
     * 断线托管的玩家没有会话，会话与 gate 三项留空：不拿断开的旧会话顶替，battle 会把推送发给一条不存在的连接；battle 只对
     * {@code offline_hosted} 的成员接受空 gate 路由。会话所在链路不在登记表里（不该发生）为 null。逻辑线程上调用。
     */
    private BattleRouting battleRouting(GateLinks gateLinks, com.game.scene.world.ScenePlayer player, int zoneId, int nodeId) {
        BattleRouting.Builder route = BattleRouting.newBuilder()
                .setSceneNodeId(nodeId)
                .setSceneInstanceId(instanceId)
                .setZoneId(zoneId);
        com.game.scene.world.SessionKey session = player.session();
        if (session == null) {
            return route.build();
        }
        GateLinks.Link link = gateLinks.link(session.linkId());
        if (link == null) {
            return null;
        }
        return route.setSessionId(session.sessionId())
                .setGateNodeId(link.gateNodeId())
                .setGateInstanceId(link.gateInstanceId())
                .build();
    }

    /** 物品 guid：一次铸齐一批，任何一个发不出来就整批放弃（调用方零写入地回 6004）。 */
    private static ItemGuids itemGuids(LeaseGatedSnowflake guids) {
        return count -> {
            long[] out = new long[count];
            for (int i = 0; i < count; i++) {
                OptionalLong id = guids.tryNext();
                if (id.isEmpty()) {
                    return null;
                }
                out[i] = id.getAsLong();
            }
            return out;
        };
    }

    private void onIdentitySuspended() {
        identityRecovering = true;
        SceneDirectoryPublisher p = publisher;
        if (p != null) p.pause();
        SceneWorld w = world;
        if (w != null) postToLogic(w::stopAcceptingEnters);
    }

    private void onIdentityRecovered() {
        // 周期计划拉取会重试，不能只凭租约回包就恢复旧频道接客；慢回包时 isValid 仍可能为假。
        identityRecovering = true;
        ChannelPlanFollower follower = channelFollower;
        if (follower != null && !closing) scheduler.execute(follower::syncOnce);
    }

    /** 逻辑线程：排队期间租约已失效 / 换代的旧拍不能再建场景或推进排空。 */
    private boolean applyChannelPlanForIdentity(NodeIdLease held, long epoch, SceneWorld targetWorld,
                                               long version, List<com.game.api.proto.WorldChannel> records) {
        if (lease != held || world != targetWorld || closing || !held.isValid() || held.leaseEpoch() != epoch) {
            throw new IllegalStateException("频道计划所属节点身份已失效或换代");
        }
        return targetWorld.applyChannelPlan(version, records);
    }

    /** 计划拉取线程：沿用读取计划前的原件，读运维标记后在逻辑线程再次核验。 */
    private void onPlanSynchronized(NodeIdLease held, long epoch) {
        if (lease != held || !held.isValid() || held.leaseEpoch() != epoch || closing) return;
        Boolean marked = null;
        try {
            var mark = new com.game.discovery.drain.SceneEvacuationMarks(redis, redisKeys).read(props.zoneId(), held.nodeId());
            marked = mark != null && mark.appliesTo(instanceId);
        } catch (RuntimeException e) {
            log.warn("读取节点疏散标记失败，保持当前状态", e);
        }
        Boolean desired = marked;
        postToLogic(() -> {
            if (lease != held || closing || !held.isValid() || held.leaseEpoch() != epoch) return;
            SceneWorld w = world;
            if (w == null) return;
            boolean wasEvacuating = w.nodeEvacuating();
            boolean wasRecovering = identityRecovering;
            if (Boolean.TRUE.equals(desired) && !wasEvacuating) w.beginNodeEvacuation(NodeEvacuation.Cause.ADMIN, evacuation.budget());
            else if (Boolean.FALSE.equals(desired)) w.endNodeEvacuation();
            evacuating = w.nodeEvacuating();
            identityRecovering = false;
            // 身份恢复不能撤销prepare-only或维护cut已经关闭的接客根。
            if (maintenance.accepting()) w.resumeAcceptingEnters();
            else w.stopAcceptingEnters();
            updateChannelReadiness(w);
            SceneDirectoryPublisher p = publisher;
            if (p != null && maintenance.accepting() && (wasRecovering || wasEvacuating != evacuating)) p.resume();
        });
    }

    /** 已确认身份被占用，只停止控制面；保留链路和 SQL 归属续约直至疏散 / 最终写回完成。 */
    private void onLeaseLost() {
        log.error("场景节点身份已被占用：开始有界疏散并退出");
        // 号可能已归别的实例：不再按这个号名下的计划建 / 排空场景（已有场景照常服务）
        ChannelPlanFollower follower = channelFollower;
        if (follower != null) {
            follower.stop();
        }
        SceneDirectoryPublisher p = publisher;
        if (p != null) {
            p.stop(false);
        }
        NodeLinkServer server = linkServer;
        if (server != null) {
            server.stopAccepting();
        }
        SceneWorld w = world;
        if (w != null) {
            postToLogic(w::stopAcceptingEnters);
        }
        if (closing) return;
        CompletableFuture<String> done = beginEvacuation(NodeEvacuation.Cause.CONFLICT);
        if (running && conflictExitScheduled.compareAndSet(false, true)) {
            // 逻辑线程卡住时也不能无限持有冲突进程；退出在独立线程发起，不占续租调度器。
            done.completeOnTimeout("logic_timeout", evacuation.budget().toMillis() + LOGIC_CALL_TIMEOUT_MS,
                    TimeUnit.MILLISECONDS).whenComplete((value, failure) ->
                    Thread.ofPlatform().name("scene-conflict-exit").start(conflictExit));
        }
    }

    /**
     * 全服产出封禁名单：先起同步线程并订阅变更通知，再同步读第一份（读不到就拒绝启动）——这样读的同时来的变更不会漏。
     * 名单投递到逻辑线程换上；第一份在接受 gate 链路之前就排进逻辑线程，所以第一个玩家请求到来时名单已生效。
     */
    private void startGainBlockSync(CurrencyService currency, BagService bags, SceneNodeProperties.SceneSettings settings) {
        GainBlockSync sync = new GainBlockSync(new RedisGainBlockSource(redis, redisKeys), blocks -> postToLogic(() -> {
            currency.applyGlobalBlocks(blocks);
            bags.applyGlobalBlocks(blocks);
        }), metrics, SceneClock.SYSTEM::nanoTime);
        gainBlockSync = sync;
        // 状态量经 volatile 字段读当前实例（同 bindLogicQueue）：节点停了再起也不会读到旧实例
        metrics.bindGainBlocks(() -> {
            GainBlockSync s = gainBlockSync;
            return s == null ? 0 : s.entries();
        }, () -> {
            GainBlockSync s = gainBlockSync;
            return s == null ? Double.NaN : s.syncAgeSeconds();
        });
        sync.start(settings.gainBlockRefresh());
        gainBlockListener = redis.getTopic(redisKeys.gainBlockChangedTopic(), StringCodec.INSTANCE)
                .addListener(String.class, (channel, category) -> sync.requestRefresh());
        sync.loadNow();
    }

    /** 先停同步线程（中断可能卡在 Redis 上的重读），再取消订阅；之后迟到的通知遇到已停的同步直接忽略。 */
    private void stopGainBlockSync() {
        GainBlockSync sync = gainBlockSync;
        if (sync != null) {
            sync.stop();
        }
        int listener = gainBlockListener;
        if (listener >= 0) {
            try {
                redis.getTopic(redisKeys.gainBlockChangedTopic(), StringCodec.INSTANCE).removeListener(listener);
            } catch (RuntimeException e) {
                log.warn("取消订阅全服产出封禁变更通知失败", e);
            }
            gainBlockListener = -1;
        }
    }

    /** 投递到逻辑线程；逻辑线程已停（停服中）时丢弃并记 DEBUG。 */
    private void postToLogic(Runnable task) {
        try {
            runOnLogic(task);
        } catch (RejectedExecutionException e) {
            log.debug("逻辑线程已停止，丢弃任务");
        }
    }

    /**
     * 投递到逻辑线程；任务里的异常记错误日志，不让它悄悄吞掉。逻辑线程已停时抛 {@link RejectedExecutionException}。
     * 每个任务计排队等待与执行耗时（{@code game.scene.logic.task.wait} / {@code .run}）：链路帧、存储回调、接管与失去归属
     * 都经这里；同步调用（{@link #callOnLogic}：目录 / 归属快照）与定时的帧任务不经过这里（帧耗时另记）。
     */
    private void runOnLogic(Runnable task) {
        logicLoop.execute(metrics.timeLogicTask(() -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                log.error("场景逻辑任务异常", e);
            }
        }));
    }

    private <T> T callOnLogic(Callable<T> task) throws Exception {
        return logicLoop.submit(task).get(LOGIC_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }
}
