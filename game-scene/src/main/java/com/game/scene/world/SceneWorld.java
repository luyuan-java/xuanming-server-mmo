package com.game.scene.world;

import static com.game.scene.world.SceneMessageIds.push;

import com.game.api.ChannelKinds;
import com.game.api.proto.ChannelState;
import com.game.api.proto.CreateDungeonInstanceResponse;
import com.game.api.proto.ExitGameReason;
import com.game.api.proto.PlayerEnter;
import com.game.api.proto.PlayerLeave;
import com.game.api.proto.SceneEntry;
import com.game.api.proto.WorldChannel;
import com.game.api.proto.ZoneRedirect;
import com.game.proto.common.base.RoleAdmissionIdentity;
import com.game.discovery.location.PlayerLocationDirectory;
import com.game.discovery.presence.HostedRoles;
import com.game.player.store.PlayerStore.HandOffMode;
import com.game.player.store.state.PlayerState;
import com.game.proto.ActorCreateS2C;
import com.game.proto.ActorDestroyS2C;
import com.game.proto.ActorListCreateS2C;
import com.game.proto.ActorListDestroyS2C;
import com.game.proto.ActorMoveListS2C;
import com.game.proto.EnterSceneS2C;
import com.game.proto.MessageContent;
import com.game.proto.MoveAckS2C;
import com.game.proto.Rotation;
import com.game.proto.SceneInfoComp;
import com.game.proto.SceneInfoS2C;
import com.game.proto.SelfActorStateFlagsS2C;
import com.game.proto.TravelToZoneResponse;
import com.game.scene.audit.SaveAudit;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.metrics.SceneMetrics.BattleGate;
import com.game.scene.metrics.SceneMetrics.ActorMoveDelivery;
import com.game.scene.metrics.SceneMetrics.BroadcastKind;
import com.game.scene.metrics.SceneMetrics.ChannelPlanApply;
import com.game.scene.metrics.SceneMetrics.ChannelRelocation;
import com.game.scene.metrics.SceneMetrics.HostedRoleEvent;
import com.game.scene.metrics.SceneMetrics.InstanceEvent;
import com.game.scene.metrics.SceneMetrics.InstanceKind;
import com.game.scene.metrics.SceneMetrics.MirrorRequest;
import com.game.scene.metrics.SceneMetrics.MirrorResolve;
import com.game.scene.metrics.SceneMetrics.MoveResult;
import com.game.scene.metrics.SceneMetrics.PeriodicSave;
import com.game.scene.metrics.SceneMetrics.TeleportReason;
import com.game.scene.metrics.SceneMetrics.TeleportResult;
import com.game.scene.metrics.SceneMetrics.TeleportSettle;
import com.game.scene.metrics.SceneMetrics.SwitchResolve;
import com.game.scene.metrics.SceneMetrics.TeamFollowEvent;
import com.game.scene.metrics.SceneMetrics.TransferEnter;
import com.game.scene.metrics.SceneMetrics.TransferReason;
import com.game.scene.metrics.SceneMetrics.TransferResult;
import com.game.scene.metrics.SceneMetrics.TravelPlacement;
import com.game.scene.metrics.SceneMetrics.TravelRequest;
import com.game.scene.metrics.SceneMetrics.TravelResolve;
import com.game.scene.player.PlayerLevels;
import com.game.scene.skill.SkillService;
import com.game.scene.team.TeamFollow;
import com.game.scene.world.PlayerRepository.HandOffOutcome;
import com.game.scene.world.PlayerRepository.LoadResult;
import com.game.scene.world.PlayerRepository.ProbeOutcome;
import com.game.scene.world.PlayerRepository.ProgressResult;
import com.game.scene.world.RemoteSwitchTargets.Selection;
import com.game.scene.world.TeamChecks.TeamCheck;
import com.game.scene.world.TravelTargets.TravelSelection;
import com.game.table.CommonErrorTip;
import com.game.table.CrossServerErrorTip;
import com.game.table.LoginErrorTip;
import com.game.table.SceneErrorTip;
import com.game.table.tip.TipFaults;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 场景节点上的全部场景与玩家状态，以及进场 / 离场 / 换场景 / 移动 / 视野 / 属性同步的规则。
 *
 * <p><b>线程模型</b>：本类不加锁，所有方法只能在场景逻辑线程上调用（包括 {@link PlayerRepository#load} 的回调与
 * {@link #step()}）。阻塞 I/O 全在 {@link PlayerRepository} 实现里，出站全经 {@link ClientSink}，时间经 {@link SceneClock}，
 * 所以本类可以脱离 Netty / MySQL / 真实时钟单测。
 *
 * <p><b>进场下行顺序</b>（契约文档 {@code docs/reference/mmorpg-client-contract-scene.md} §3）：
 * 79 NotifyEnterScene → 21 NotifyActorCreate(自己) → 47 NotifyActorListCreate(进场者看得见的人，非空才发)
 * → 给看得见进场者的人补发 21(新进场者)，最后给 gate 回 {@code PlayerEnterResult}。与基线的两处差异是有意修复：
 * 每次进场成功都发 79 / 21（基线同场景幂等早退不发）；老观察者会收到新进场者的 21（基线收不到）。
 * 进场失败只回 {@code PlayerEnterResult{tip=3023}}，给客户端的 23 由 gate 发（见 {@code failEnter}）。
 * 进场结果总是回显这次进场的 owner_epoch，gate 据此丢弃同一会话上更早一次进场的迟到结果。
 *
 * <p><b>视野</b>：每个场景一个 {@link ViewIndex}（均匀方格 + 双向兴趣列表，规则见该类）。进场 / 离场当场发 21 / 47 / 51；
 * 移动带来的进出视野在帧里合并成每个观察者一条 47、一条 64。51、66、70 的收件人都是「看得见该玩家的人」，
 * 所以客户端收到某实体的任何推送之前一定先收到过它的创建消息，收到销毁消息之后不会再收到它的推送。
 * 21 / 47 带位置与已有朝向；新观察者在 47 后收到在动目标的 135。原有 66 脏位补发保留，仍每实体最多 10 Hz。
 *
 * <p><b>移动</b>（契约文档 {@code mmorpg-client-contract-movement.md}）：134 / 132 / 131 在收到时当场裁决（{@link #applyMove}），
 * 永不回包；只有裁决位置与上报位置水平偏差 &gt; 0.5 m 时给本人发 137。接受输入挂 133 待发，帧开头合并兑现；
 * 服务器让仍在场的人由动变停时当场广播 133，普通外推不发。
 *
 * <p><b>帧</b>（{@link #step()}，20 FPS，由 {@link SceneTicker} 驱动）：兑现 133 → 外推（含挂机 / 撞墙停步）→ 视野刷新并发 47 / 135 / 64 →
 * 偶数帧属性同步（66）→ 帧号 +1。外推放在视野刷新之前，这一帧的 47 / 64 与随后的 66 用的是同一份位置
 * （基线是视野 → 外推 → 同步，移动带来的 47 / 64 晚一帧；两种顺序都满足「47 先于 66、64 之后不再有 66」）。
 *
 * <p><b>归属</b>（game-player-store 的 PlayerStore「归属协议」）：
 * <ul>
 *   <li>进场要求库里的 {@code owner_epoch} 等于 gate 带来的 epoch（login 进游戏时夺得），且不低于本节点上同一玩家
 *       现有实例的 epoch；</li>
 *   <li>玩家离开（主动 / 断线 / 链路断开 / 停服）一律「最终写回并释放」（{@link PlayerRepository#save}），
 *       先清速度再写回（基线 StopMotionForExit 的顺序），写回的是离开这一刻的位置（外推在同一线程上，离开之后不会再推）；
 *       之后到来的移动输入找不到实例，直接丢弃；
 *       没进成的进场（失败、取消、链路断开时还在加载）只释放（{@link PlayerRepository#release}），
 *       否则那份归属要等租约过期才能再被夺取；</li>
 *   <li>login 发来接管请求（{@link #onTakeoverRequested}，别的会话要进这个角色）：持有该 epoch 的实例写回释放，
 *       并通知 gate 把旧会话踢下线（23 {2017}）。来的几乎都是他本人，所以旁人的画面替他留几秒（{@link Departed}）：
 *       回到原处就沿用原实体号、旁人什么也不用收，没回来才发 51；</li>
 *   <li>续约报告失去归属（{@link #onOwnershipLost}）：实例的写回只会被围栏拒掉，立即移除（不写回）并踢掉会话。</li>
 *   <li>周期存盘（{@link #saveDuePlayers}，每秒一次）：{@code player_id} 对周期取模等于当前槽号的玩家到期，每人每周期恰好一次；
 *       与上次确认落库的快照相同就跳过（基线脏比较快路径），不同才提交在线存盘（{@link PlayerRepository#saveProgress}，不释放归属）。
 *       同一玩家同时至多一个在途；成功才更新快照（失败下个周期按最新状态重写）；被围栏拒绝 = 已失去归属，按续约失去归属处理。
 *       在线存盘要求归属未释放，迟到的在线存盘盖不过已提交的最终写回，所以离场不必等在途的在线存盘。</li>
 * </ul>
 *
 * <p><b>技能</b>：game-player-store 目前没有技能列，每次进场都按配表发放初始技能（等同基线「新号」），
 * 老号存档里的技能要等存储补列后再接。
 *
 * <p><b>主世界频道</b>（批次 5.1，scene-channels-spec §4.10、§4.12）：场景（频道）不再由节点自己发号自建，而是按 scene-manager 写在 Redis 的
 * 频道计划建出来（{@link #applyChannelPlan}，scene_id 来自计划）；计划把频道转为排空、或本地有而计划里没有时，频道转为排空中：
 * 在场玩家由 {@link #drainStep} 同节点改派（同图优先，否则本节点默认大世界），空了即销毁。排空中的频道不接受 63 显式进入、
 * 进场加载完成时改进兄弟频道。对应基线 C++ CreateScene / DestroyScene（cpp/nodes/scene/handler/grpc/scene_node_service.cpp:19-125）
 * 与 BeginSceneDrain（cpp/libs/services/scene/player/system/player_lifecycle.cpp:2140-2363），Java 不经 RPC、不跨进程（D3、D8）。
 *
 * <p><b>跨节点换图</b>（批次 5.2，scene-handoff-spec §5.5–§5.8；装配见 {@link CrossNodeSwitch}）：63 的目标本节点解析不了时
 * （{@link SwitchTarget.Remote}）先回应答 {@code {0}}、进 RESOLVING，经 scene-manager 选目标（{@link RemoteSwitchTargets}）；结果在别的节点就
 * 冻结（停下 → 拍冻结快照 → FREEZING）并提交一笔<b>交出</b>事务（{@link PlayerRepository#handOff}：带围栏写回快照 + epoch E→E+1，原子）。
 * 交出提交后移除实例（旁人 51，不写回、不拍快照）、留墓碑，经同一条链路给 gate 发 {@code PlayerTransfer}，gate 改绑后由目标节点
 * 按普通进场加载 E+1（{@code PlayerEnter.transfer = true}：不拍 LOGIN 快照、立即续约一次）。冻结中的离开 / 接管只记下，等交出结局出来再处理；
 * 冻结中续约报失去 E、在线存盘被围栏拒都不踢人（交出提交后 E 当然写不进去），由交出结局裁决。新 epoch E+1 的释放方只有三个且互斥：
 * 源节点（只在 PlayerTransfer 确定没发出时）、gate 的 abandonEnter（只在 PlayerEnter{E+1} 确定没发出时）、目标节点的进场失败 / 离场。
 *
 * <p><b>镜像 / 副本实例</b>（批次 5.3，dungeon-mirror-spec §6.7–§6.11）：实例由本节点自有、随进程消亡，节点目录（{@link #sceneEntries}）是唯一登记（D1）。
 * 镜像恒与源频道同节点（D2）：63 {@code {mirror_config_id ≠ 0, scene_id = 0}} 同步校验后回 {@code {0}}、进 RESOLVING，向 scene-manager 取一个全服
 * scene_id（{@link InstanceIds}），结果回到逻辑线程复核后在同一个任务里建镜像（{@link #createInstance}）并 {@link #switchScene} 换入。副本只经
 * dev 管理口建（{@link #createDungeon}）。实例空置满超时进入回收宽限、宽限满且仍空才销毁（宽限内在途进场到达即复活）；源频道销毁时镜像级联排空、
 * 居民同图改派；管理口显式销毁同样「排空后销毁」（{@link #maintainScenes}、{@link #destroyInstance}）。人数、在途进场、销毁同在本线程，
 * 不需要基线那套 Redis Lua CAS。
 *
 * <p><b>跨 zone 传送</b>（批次 5.4，zone-travel-spec §5.5；装配见 {@link ZoneTravel}）：226 同步校验（3024 / 3007 / 3025 / 13000 或 3014）后
 * 应答转成延迟应答、进 PRECHECK 读在队关系（{@link TeamChecks}）；不在队才回 {@code {0}}、进 RESOLVING 请 scene-manager 在目标 zone 选 gate、
 * 签票据（{@link TravelTargets}）；选中就复用 5.2 的冻结，提交一笔<b>交出并释放</b>（{@link HandOffMode#RELEASE}：写回快照 + E→E+1 + 释放，原子），
 * 两条腿之间没有持有者。提交后移除实例（旁人 51，不写回、不拍 LOGOUT）、留墓碑，先写<b>待落点</b>位置记录（E, 序号+1），写完才经同一条链路
 * 发重定向帧（{@link ClientSink#playerRedirect}），gate 推 124、客户端到目标 zone 重新登录。与 5.2 共用在途槽、冻结闸、pendingAbort、
 * 交出 / 探测结局的分派与墓碑；差别是任何路径都不再释放新 epoch、失败推 3027、读到 ≥ E+2（Superseded）踢 2017。
 *
 * <p><b>指标</b>（{@link SceneMetrics}）：场景配置下的在线人数在每次人数变化后推送绝对值；移动裁决、视野变化通知、
 * 帧与帧内广播耗时（经 {@link SceneClock} 计时）、频道数与计划应用 / 改派、跨节点换图的选目标 / 交出 / 交出进场都在这里记，
 * 与规则写在同一处，不另设观察者。
 */
public final class SceneWorld {

    private static final Logger log = LoggerFactory.getLogger(SceneWorld.class);

    private static final int ENTER_FAILED = SceneErrorTip.scene_error.kEnterSceneFailed_VALUE;
    /** 63 参数错（镜像分支的一切同步拒绝也用它，dungeon-mirror-spec Q11）；管理口：Dungeon 表没有这一行 / 销毁的是主世界频道。 */
    private static final int ENTER_PARAM_ERROR = SceneErrorTip.scene_error.kEnterSceneParamError_VALUE;
    /** 管理口销毁：本节点没有这个场景。 */
    private static final int SCENE_NOT_FOUND = SceneErrorTip.scene_error.kEnterSceneNotFound_VALUE;
    /** 通用服务不可用（管理口与其它业务）；换图传输失败单独用 3028。 */
    private static final int SERVICE_UNAVAILABLE = CommonErrorTip.common_error.kServiceUnavailable_VALUE;
    private static final int ENTER_SERVER_BUSY = SceneErrorTip.scene_error.kEnterSceneServerBusy_VALUE;
    /** 被别的会话接管 / 失去归属时推给旧会话的 tip（基线顶号同码，经 23 推送，本里程碑不发 34）。 */
    static final int KICKED_BY_ANOTHER = LoginErrorTip.login_error.kLoginBeKickByAnOtherAccount_VALUE;
    /** 226：目标 zone 为 0 或就是本 zone（基线 player_lifecycle.cpp:2759-2763）。 */
    private static final int TRAVEL_ZONE_INVALID = SceneErrorTip.scene_error.kZoneTravelTargetZoneNotFound_VALUE;
    /** 226：指定的地图不在 World 表（基线复用 3007，:2773-2779）。 */
    private static final int TRAVEL_MAP_INVALID = SceneErrorTip.scene_error.kEnterSceneSceneNotFound_VALUE;
    /** 226：回合制战斗 / 备战在途（:2784-2788）。 */
    private static final int TRAVEL_IN_BATTLE = SceneErrorTip.scene_error.kZoneTravelInBattle_VALUE;
    /** 226：在队（:2789-2799；Java 是延迟应答，X4）。 */
    private static final int TRAVEL_IN_TEAM = SceneErrorTip.scene_error.kZoneTravelInTeam_VALUE;
    /** 跨 zone 传送的兜底失败码（基线 genericFailTip）：在队检查判不了、选目标失败 / 拒绝、交出没提交 / 结局判不了。 */
    private static final int TRAVEL_FAILED = SceneErrorTip.scene_error.kZoneTravelTargetBusy_VALUE;
    /** 226：已有一次传送在途或交出冻结在途（基线 IsSceneChangeBusy 的「已冻结 / 已有交接组件」，:2803-2812）。 */
    private static final int TRANSFER_IN_PROGRESS = CrossServerErrorTip.cross_server_error.kSceneTransferInProgress_VALUE;
    /** 226：63 的选目标 / 镜像取号在途（基线「普通 63 在途」）。 */
    private static final int CHANGING_SCENE = SceneErrorTip.scene_error.kEnterSceneChangingScene_VALUE;
    /**
     * RESOLVING 槽比选目标的本地兜底超时多活的时长：结果回调由实现保证恰好一次（兜底超时到了也会回），这个槽只防回调丢失
     * 让玩家永远卡在 3014；多给 1 s，正常的超时结果总是先于槽过期回来。
     */
    static final long RESOLVE_SLOT_GRACE_NANOS = TimeUnit.SECONDS.toNanos(1);
    /** 位置续期的槽数（每秒一个槽）：每个在线玩家每这么多秒续一次。 */
    static final int LOCATION_REFRESH_SLOTS = (int) PlayerLocationDirectory.REFRESH_INTERVAL.toSeconds();

    private final SceneTables tables;
    private final SceneMessageIds ids;
    private final ClientSink sink;
    private final PlayerRepository repository;
    /** 生产固定来源；旧构造器只给不涉及SQL准入的纯世界夹具。 */
    private final SceneAdmissionSource admissions;
    /**
     * 实体号的发号器（本节点的雪花），必须恒非 0。生产的场景号来自频道计划（scene-manager 全服租约发，D18），
     * 只有测试 / 本地入口 {@link #createScene(int)} 还用它发场景号。
     */
    private final LongSupplier idGenerator;
    private final SceneClock clock;
    private final SceneMetrics metrics;
    private final PlayerInitializer playerInitializer;
    private final PlayerSnapshots snapshots;
    private final PlayerLocations locations;
    private final TeamFollow teamFollow;
    private final CrossNodeSwitch crossNode;
    private final SceneInstances instances;
    private final BattleHooks battle;
    /** 玩家持久收件箱消费端的钩子（mmorpg player-inbox-service.md §7、§12）。 */
    private final InboxHooks inbox;
    /** 跨 zone 传送（226，批次 5.4）的装配：本 zone 号、选目标、在队检查与三个时限。 */
    private final ZoneTravel zoneTravel;

    private final Map<Long, Scene> scenes = new LinkedHashMap<>();
    private final Map<Long, ScenePlayer> playersById = new HashMap<>();
    private final Map<SessionKey, ScenePlayer> playersBySession = new HashMap<>();
    /** 场景实体号 → 玩家（节点内全部场景；技能目标按实体号找人，同基线 actorRegistry）。 */
    private final Map<Long, ScenePlayer> playersByEntity = new HashMap<>();
    /** 关键进度存盘撞到已有在途写时记下待补存标记，等当前写回调完成后立即补发，不丢关键进度。 */
    private final java.util.Set<Long> pendingKeyProgressSaves = new java.util.HashSet<>();
    /** 审计流水与快照请求的队列，随存档同一事务落库；没接审计的装配为 null。 */
    private com.game.scene.audit.PlayerAuditOutboxBuffer auditOutboxBuffer;

    public SceneWorld withAuditOutboxBuffer(com.game.scene.audit.PlayerAuditOutboxBuffer buffer) {
        this.auditOutboxBuffer = buffer;
        return this;
    }
    /** 已收到 PlayerEnter、正在加载存档的会话。离开 / 断链时删掉即取消，加载回来发现不在就丢弃。 */
    private final Map<SessionKey, PendingEnter> pendingEnters = new HashMap<>();
    private record FinalKey(long playerId,long epoch) { }
    private static final class FinalExit {
        PlayerSave snapshot;
        PlayerRepository.FinalSaveReceipt receipt;
        com.game.player.store.PlayerStore.FinalSaveReceipt earlyApplied;
        boolean applied;
        FinalExit(PlayerSave snapshot){this.snapshot=snapshot;}
    }
    /** 只在逻辑线程访问；最终退出开始即不可撤销，保护SQL前已在途的同E加载。 */
    private final Map<FinalKey,FinalExit> finalizing=new HashMap<>();
    private final Map<FinalKey,Integer> loadsInFlight=new HashMap<>();
    /** 只在逻辑线程访问；同代所有load回调和实体都退出后才把排空交给SQL验真。 */
    private final Map<FinalKey,List<Runnable>> tradeDrains=new HashMap<>();
    private final java.util.Set<PendingEnter> loadRequests=java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());

    /** 帧内视野变化的复用缓冲（只在 {@link #step()} 里用）。 */
    private final ViewChanges viewChanges = new ViewChanges();
    private final AoiLoadMonitor aoiLoad = new AoiLoadMonitor();
    private boolean acceptingEnters = true;
    private NodeEvacuation nodeEvacuation;
    private List<WorldChannel> latestChannelPlan = List.of();
    private final EvacuationRetries evacuationRetries = new EvacuationRetries();
    private final Map<ScenePlayer, PlayerSwitch> evacuationsInFlight = new java.util.IdentityHashMap<>();
    private int evacuationStorageFailures;
    private boolean resumingEvacuations;
    /** 已应用的频道计划版本（节点目录的 applied_plan_version；0 = 还没应用过）。 */
    private long appliedPlanVersion;
    /** 停服开始后不再做周期存盘（最终写回由 {@link #shutdown()} 统一做）。 */
    private boolean periodicSaveStopped;
    /** 周期存盘已走过的秒数（槽号 = 它对存盘周期取模）。 */
    private long saveSecond;
    /** 位置续期已走过的秒数（槽号 = 它对 {@link #LOCATION_REFRESH_SLOTS} 取模）。 */
    private long locationSecond;
    /** 已跑过的帧数（下一帧的帧号）。偶数帧做属性同步。 */
    private long frame;
    /** 逻辑线程所有；整个 step（含假链路回调）期间不允许瞬移。 */
    private boolean stepping;
    /** 跨节点换图的令牌（单调递增，只用于日志对照）。 */
    private long switchTokens;
    /** 冻结中（交出在途）的玩家数（指标 {@code game.scene.transfers.in.flight}）。 */
    private int transfersInFlight;
    /**
     * 交出后留下的墓碑（会话 → 墓碑；见 {@link TransferTombstone}）。过期的在每秒的位置续期里清掉；跨 zone 传送里重定向帧还没定的不过期、
     * 也不随链路断开 / 停服清掉（由待落点写完的回调裁决，{@link #onPlacementWritten}）。
     */
    private final Map<SessionKey, TransferTombstone> transferTombstones = new HashMap<>();
    /** 旁人的画面替让出归属的人留多久。login 第一轮让出退避合计 1.5 秒，正常的重连、顶号、换 gate 都在这之内回来。 */
    static final long DEPARTED_PICTURE_NANOS = TimeUnit.SECONDS.toNanos(5);
    /**
     * 刚让出归属、旁人的客户端还显示着的人。{@code picture} 是他们看到的样子；{@code watchers} 是还显示着他的人，谁离开这个场景就随手划掉。
     */
    private record Departed(ScenePlayer actor, ActorCreateS2C picture, Set<ScenePlayer> watchers, long expiresAtNanos) { }
    private final Map<Long, Departed> departed = new HashMap<>();
    /** 本机已切线、共享冷却仍在途：按玩家保留，重连重建实体也不能在写入前再手动选线。只由逻辑线程访问。 */
    private record ChannelCooldownWrite(long token, long deadlineNanos) { }
    /** 服务器驱动组队跟随协调器（单逻辑线程独占）。 */
    private final com.game.scene.team.TeamFollowCoordinator teamFollowCoordinator;
    private SkillService skills;
    /** 可选挂机月卡服务（加载/存盘提交/托管心跳同步 Redis 投影）。 */
    private com.game.scene.afkpass.AfkPassService afkPassService;
    /** 断线 25s 保留与挂机月卡离线托管开关（生产 SceneNode 默认开启；存量单测默认关闭以免改动旧断线即移出预期）。 */
    private boolean connectionLostHoldEnabled;
    private HostedPlacements hostedPlacements = HostedPlacements.NONE;
    /** 已请目标节点收下、还没回话的托管角色数：回话之前不能关掉承担后续释放的存储池。 */
    private int hostedPlacementsInFlight;

    public SceneWorld withHostedPlacements(HostedPlacements hostedPlacements) {
        this.hostedPlacements = Objects.requireNonNull(hostedPlacements, "hostedPlacements");
        return this;
    }

    public long nanoTime() {
        return clock.nanoTime();
    }

    public long epochMillis() {
        return clock.epochMillis();
    }

    public void recheckTeamFollow(ScenePlayer player) {
        if (player != null && playersById.get(player.playerId()) == player) {
            teamFollow.onRefresh(this, player, true);
        }
    }

    public com.game.scene.team.TeamFollowCoordinator teamFollowCoordinator() {
        return teamFollowCoordinator;
    }

    /** 挂上实时技能：每个场景步离开「战斗」、组队跟随进出「跟随」都经它（不挂则没有行为状态，纯核心单测用）。 */
    public void attachSkills(SkillService skills) {
        this.skills = skills;
        teamFollowCoordinator.attachSkills(skills);
    }

    /** 场景逻辑线程归属守卫（生产 SceneNode 绑定为 logic::inEventLoop；单测默认放行）。 */
    private volatile java.util.function.BooleanSupplier logicThreadCheck = () -> true;

    public SceneWorld withLogicThreadGuard(java.util.function.BooleanSupplier inLoop) {
        this.logicThreadCheck = Objects.requireNonNull(inLoop, "inLoop");
        return this;
    }

    /** 断言当前处于场景逻辑线程；跨线程越界直调立即快速失败。 */
    public void assertLogicThread() {
        if (!logicThreadCheck.getAsBoolean()) {
            throw new IllegalStateException("SceneWorld must only be accessed on scene-logic thread, current="
                    + Thread.currentThread().getName());
        }
    }

    public SceneWorld withAfkPassService(com.game.scene.afkpass.AfkPassService afkPassService) {
        this.afkPassService = afkPassService;
        if (afkPassService != null) {
            afkPassService.bindPlayerLookup(this::playerById);
        }
        return this;
    }

    public SceneWorld withConnectionLostHold(boolean enabled) {
        this.connectionLostHoldEnabled = enabled;
        return this;
    }

    private PlayerSyncDigests syncDigests = PlayerSyncDigests.UNAVAILABLE;
    private java.util.function.IntSupplier activeSeasonSupplier = () -> 0;
    private java.util.function.BooleanSupplier craftUnlockGateSupplier = () -> true;

    public SceneWorld withSyncDigests(PlayerSyncDigests syncDigests) {
        this.syncDigests = syncDigests == null ? PlayerSyncDigests.UNAVAILABLE : syncDigests;
        return this;
    }

    private java.util.function.Consumer<ScenePlayer> onEnteredPostBattle = p -> {};

    public SceneWorld withActiveSeason(java.util.function.IntSupplier supplier) {
        this.activeSeasonSupplier = supplier == null ? () -> 0 : supplier;
        return this;
    }

    public SceneWorld withCraftUnlockGate(java.util.function.BooleanSupplier supplier) {
        this.craftUnlockGateSupplier = supplier == null ? () -> true : supplier;
        return this;
    }

    public boolean isCraftUnlockGateEnabled() {
        return craftUnlockGateSupplier.getAsBoolean();
    }

    private java.util.function.Consumer<ScenePlayer> wakeAssetsOnEntered = p -> {};
    private java.util.function.Consumer<ScenePlayer> wakeAssetsOnUnfrozen = p -> {};

    /** 进场完成、战斗解冻之后各唤醒一次帮会 / 交易的资产重投（{@code AssetWakePublisher}）；不设 = 不唤醒，只走退避。 */
    public SceneWorld withAssetWakes(java.util.function.Consumer<ScenePlayer> onEntered,
                                     java.util.function.Consumer<ScenePlayer> onBattleFreezeCleared) {
        this.wakeAssetsOnEntered = Objects.requireNonNull(onEntered, "onEntered");
        this.wakeAssetsOnUnfrozen = Objects.requireNonNull(onBattleFreezeCleared, "onBattleFreezeCleared");
        return this;
    }

    /** 进场景战斗恢复后的扩展钩子（用于起步首宠绛铃一次性发放等场景逻辑线程后置动作）。 */
    public SceneWorld withOnEnteredPostBattle(java.util.function.Consumer<ScenePlayer> hook) {
        this.onEnteredPostBattle = hook == null ? p -> {} : hook;
        return this;
    }

    public int activeSeasonId() {
        return activeSeasonSupplier.getAsInt();
    }
    private final Map<Long, ChannelCooldownWrite> channelCooldownWrites = new HashMap<>();
    /**
     * 已交出并释放、实例已移出世界、重定向帧还没定（发出或确定不发）的旅客数（zone-travel-spec §5.3「世界计数」、TF16）：
     * 交出提交且实例移除时 +1，待落点写完的回调里定下帧的去留时 −1。给 5.5 的停服 / 冲突疏散收敛谓词用（{@link #travelFramesPending()}）。
     */
    private int travelFramesPending;

    public SceneWorld(SceneTables tables, SceneMessageIds ids, ClientSink sink, PlayerRepository repository,
                      LongSupplier idGenerator, SceneClock clock, SceneMetrics metrics) {
        this(tables, ids, sink, repository, idGenerator, clock, metrics, PlayerInitializer.NONE, PlayerSnapshots.NONE);
    }

    /**
     * @param playerInitializer 玩家实例建好后、进场景前调用（玩法按配表规整状态、算派生值）
     * @param snapshots         进场 / 离场写回时各拍一份玩家快照（回档素材）
     */
    public SceneWorld(SceneTables tables, SceneMessageIds ids, ClientSink sink, PlayerRepository repository,
                      LongSupplier idGenerator, SceneClock clock, SceneMetrics metrics,
                      PlayerInitializer playerInitializer, PlayerSnapshots snapshots) {
        this(tables, ids, sink, repository, idGenerator, clock, metrics, playerInitializer, snapshots,
                PlayerLocations.NONE);
    }

    /** @param locations 玩家位置记录（进场 / 换场景写、在线续期、断线缩到重连租约、主动离开删），login 进游戏时按它落点 */
    public SceneWorld(SceneTables tables, SceneMessageIds ids, ClientSink sink, PlayerRepository repository,
                      LongSupplier idGenerator, SceneClock clock, SceneMetrics metrics,
                      PlayerInitializer playerInitializer, PlayerSnapshots snapshots, PlayerLocations locations) {
        this(tables, ids, sink, repository, idGenerator, clock, metrics, playerInitializer, snapshots, locations,
                TeamFollow.NONE);
    }

    /** @param teamFollow 进场 / 换场景之后的组队跟随检查（team-spec §6.10；缺省不跟随） */
    public SceneWorld(SceneTables tables, SceneMessageIds ids, ClientSink sink, PlayerRepository repository,
                      LongSupplier idGenerator, SceneClock clock, SceneMetrics metrics,
                      PlayerInitializer playerInitializer, PlayerSnapshots snapshots, PlayerLocations locations,
                      TeamFollow teamFollow) {
        this(tables, ids, sink, repository, idGenerator, clock, metrics, playerInitializer, snapshots, locations,
                teamFollow, CrossNodeSwitch.DISABLED);
    }

    /** @param crossNode 跨节点换图的装配（批次 5.2；{@link CrossNodeSwitch#DISABLED} = 63 的远端去向回 3023） */
    public SceneWorld(SceneTables tables, SceneMessageIds ids, ClientSink sink, PlayerRepository repository,
                      LongSupplier idGenerator, SceneClock clock, SceneMetrics metrics,
                      PlayerInitializer playerInitializer, PlayerSnapshots snapshots, PlayerLocations locations,
                      TeamFollow teamFollow, CrossNodeSwitch crossNode) {
        this(tables, ids, sink, repository, idGenerator, clock, metrics, playerInitializer, snapshots, locations,
                teamFollow, crossNode, SceneInstances.DISABLED);
    }

    /**
     * @param instances 镜像 / 副本实例的装配与参数（批次 5.3；{@link SceneInstances#DISABLED} = 不接取号：63 镜像分支受理后推 23 {3028}，
     *                  节点本地的回收 / 级联照常）
     */
    public SceneWorld(SceneTables tables, SceneMessageIds ids, ClientSink sink, PlayerRepository repository,
                      LongSupplier idGenerator, SceneClock clock, SceneMetrics metrics,
                      PlayerInitializer playerInitializer, PlayerSnapshots snapshots, PlayerLocations locations,
                      TeamFollow teamFollow, CrossNodeSwitch crossNode, SceneInstances instances) {
        this(tables, ids, sink, repository, idGenerator, clock, metrics, playerInitializer, snapshots, locations,
                teamFollow, crossNode, instances, BattleHooks.NONE);
    }

    /**
     * @param battle 回合制战斗的钩子（批次 6.3：进场恢复、落盘后销账、原地解冻后重跑进场恢复；{@link BattleHooks#NONE} = 不接战斗）
     */
    public SceneWorld(SceneTables tables, SceneMessageIds ids, ClientSink sink, PlayerRepository repository,
                      LongSupplier idGenerator, SceneClock clock, SceneMetrics metrics,
                      PlayerInitializer playerInitializer, PlayerSnapshots snapshots, PlayerLocations locations,
                      TeamFollow teamFollow, CrossNodeSwitch crossNode, SceneInstances instances, BattleHooks battle) {
        this(tables, ids, sink, repository, idGenerator, clock, metrics, playerInitializer, snapshots, locations,
                teamFollow, crossNode, instances, battle, ZoneTravel.DISABLED);
    }

    /**
     * @param zoneTravel 跨 zone 传送的装配（批次 5.4；{@link ZoneTravel#DISABLED} = 226 同步回 3027）
     */
    public SceneWorld(SceneTables tables, SceneMessageIds ids, ClientSink sink, PlayerRepository repository,
                      LongSupplier idGenerator, SceneClock clock, SceneMetrics metrics,
                      PlayerInitializer playerInitializer, PlayerSnapshots snapshots, PlayerLocations locations,
                      TeamFollow teamFollow, CrossNodeSwitch crossNode, SceneInstances instances, BattleHooks battle,
                      ZoneTravel zoneTravel) {
        this(tables, ids, sink, repository, idGenerator, clock, metrics, playerInitializer, snapshots, locations,
                teamFollow, crossNode, instances, battle, zoneTravel, InboxHooks.NONE);
    }

    /**
     * @param inbox 玩家持久收件箱消费端的钩子（落地拉取、落盘后确认、离场补发确认、战斗解冻重查；{@link InboxHooks#NONE} = 不接收件箱）
     */
    public SceneWorld(SceneTables tables, SceneMessageIds ids, ClientSink sink, PlayerRepository repository,
                      LongSupplier idGenerator, SceneClock clock, SceneMetrics metrics,
                      PlayerInitializer playerInitializer, PlayerSnapshots snapshots, PlayerLocations locations,
                      TeamFollow teamFollow, CrossNodeSwitch crossNode, SceneInstances instances, BattleHooks battle,
                      ZoneTravel zoneTravel, InboxHooks inbox) {
        this(tables, ids, sink, repository, idGenerator, clock, metrics, playerInitializer, snapshots, locations,
                teamFollow, crossNode, instances, battle, zoneTravel, inbox, null);
    }

    /** 生产入口必须显式提供本进程固定准入来源；旧构造器保留纯世界测试。 */
    public SceneWorld(SceneTables tables, SceneMessageIds ids, ClientSink sink, PlayerRepository repository,
                      LongSupplier idGenerator, SceneClock clock, SceneMetrics metrics,
                      PlayerInitializer playerInitializer, PlayerSnapshots snapshots, PlayerLocations locations,
                      TeamFollow teamFollow, CrossNodeSwitch crossNode, SceneInstances instances, BattleHooks battle,
                      ZoneTravel zoneTravel, InboxHooks inbox, SceneAdmissionSource admissions) {
        this.admissions = admissions;
        this.inbox = Objects.requireNonNull(inbox, "inbox");
        this.zoneTravel = Objects.requireNonNull(zoneTravel, "zoneTravel");
        this.battle = battle;
        this.crossNode = crossNode;
        this.instances = instances;
        this.playerInitializer = playerInitializer;
        this.snapshots = snapshots;
        this.locations = locations;
        this.teamFollow = teamFollow;
        this.tables = tables;
        this.ids = ids;
        this.sink = sink;
        this.repository = repository;
        this.idGenerator = idGenerator;
        this.clock = clock;
        this.metrics = metrics;
        this.teamFollowCoordinator = new com.game.scene.team.TeamFollowCoordinator(metrics);
    }

    // ------------------------------------------------------------------ 场景

    /**
     * 用本节点的发号器建一个承载中的场景。<b>只给单测与本地装配用</b>：生产路径只走频道计划（{@link #applyChannelPlan}，
     * scene_id 由 scene-manager 全服租约发，D18）——这里发的号与别的节点不保证不撞。
     */
    public Scene createScene(int configId) {
        return addScene(SceneInfoComp.newBuilder().setSceneConfigId(configId).setSceneId(nextId()).build());
    }

    private Scene addScene(SceneInfoComp info) {
        return addScene(info, SceneKind.WORLD, 0);
    }

    /**
     * 登记一个场景（低层入口，<b>不做业务校验</b>）：频道由 {@link #applyChannelPlan} / {@link #createScene} 经 {@link #addScene(SceneInfoComp)} 进来；
     * 批次 5.3 的镜像 / 副本实例只能经建实例的入口（dungeon-mirror-spec §6.8 {@code createInstance(spec)}：号非 0、种类、源是本地未排空的主世界频道、
     * 上限、停止接客等全部校验过）再调这里。scene_id 本地已存在是调用方的编程错误（号全服唯一），抛 {@link IllegalStateException}、不覆盖。
     *
     * @param sourceSceneId 镜像的源频道（{@link SceneKind#MIRROR} 必须非 0），其它种类为 0
     */
    Scene addScene(SceneInfoComp info, SceneKind kind, long sourceSceneId) {
        if (scenes.containsKey(info.getSceneId())) {
            throw new IllegalStateException("场景号本地已存在 scene_id=" + Long.toUnsignedString(info.getSceneId()));
        }
        Scene scene = new Scene(info, kind, sourceSceneId);
        scenes.put(scene.sceneId(), scene);
        publishPopulation(scene.configId());
        publishChannels();
        if (kind.isInstance()) {
            log.info("创建实例 scene_id={} scene_config_id={} kind={} source={}", Long.toUnsignedString(scene.sceneId()),
                    scene.configId(), kind, Long.toUnsignedString(sourceSceneId));
        } else {
            log.info("创建场景 scene_id={} scene_config_id={}", Long.toUnsignedString(scene.sceneId()), scene.configId());
        }
        return scene;
    }

    /**
     * 把某场景配置下的在线人数（各频道合计）推给指标。频道数受 World 表与期望频道数约束（每节点至多几百个），按配置现数一遍即可；
     * 推的是绝对值，任何一次人数变化后推都能纠正之前的偏差（频道销毁后剩下的同图频道照样合计）。
     */
    private void publishPopulation(int configId) {
        int players = 0;
        for (Scene scene : scenes.values()) {
            if (scene.configId() == configId) {
                players += scene.playerCount();
            }
        }
        metrics.scenePlayers(configId, players);
    }

    /**
     * 承载中 / 排空中的<b>主世界频道</b>数推给指标（建、销毁、状态变化之后）。镜像 / 副本实例不是频道，不计入（批次 5.3 R4；实例另有指标）。
     */
    private void publishChannels() {
        int active = 0;
        int draining = 0;
        for (Scene scene : scenes.values()) {
            if (!scene.isWorldChannel()) {
                continue;
            }
            if (scene.draining()) {
                draining++;
            } else {
                active++;
            }
        }
        metrics.channels(active, draining);
    }

    /**
     * 节点目录快照（scene-manager 按它分配场景；排空中的带 {@code draining}，分配不再选它，D13）。批次 5.3 起每条带种类与镜像源
     * （dungeon-mirror-spec §6.5）：scene-manager 按地图选频道只认 WORLD（R1），「谁是镜像源」从 MIRROR 条目的 {@code source_scene_id} 推导；
     * 目录是实例的唯一登记（D1）。
     */
    public List<SceneEntry> sceneEntries() {
        List<SceneEntry> entries = new ArrayList<>(scenes.size());
        for (Scene scene : scenes.values()) {
            entries.add(SceneEntry.newBuilder()
                    .setSceneId(scene.sceneId())
                    .setSceneConfigId(scene.configId())
                    .setPlayerCount(scene.playerCount())
                    .setDraining(scene.draining())
                    .setKind(scene.kind().channelKind())
                    .setSourceSceneId(scene.sourceSceneId())
                    .build());
        }
        return entries;
    }

    /** 已应用的频道计划版本（节点目录的 {@code applied_plan_version}，与 {@link #sceneEntries()} 在同一个逻辑任务里取）。 */
    public long appliedPlanVersion() {
        return appliedPlanVersion;
    }

    // ------------------------------------------------------------------ 主世界频道：按计划建 / 排空 / 销毁

    /**
     * 应用频道计划里属于本节点的记录（scene-channels-spec §4.10.2；对应基线 C++ HandleCreateScene / HandleDestroyScene，
     * cpp/nodes/scene/handler/grpc/scene_node_service.cpp:19-125——基线由 scene_manager 发 RPC，Java 由节点按计划自己收敛，D3）：
     * <ul>
     *   <li>版本号与已应用的相同 → 什么也不做（拉取者重投同一版本；领导者每次写入的版本号以 Redis TIME 托底，丢写后重写也不会撞上
     *       已应用的号，见 {@code WorldPlanBatch}）。版本号<b>回退</b>（Redis 被清空、主从切换丢了写、领导者还没重写）→ ERROR 后照样应用：
     *       计划是唯一权威（§4.1），拒绝它会让节点停在旧计划上、与领导者永远对不齐（单个拉取者串行应用，不会乱序）；</li>
     *   <li>ACTIVE 记录：本地没有 → 按计划的 scene_id 建（按 scene_id 幂等，同 scene_node_service.cpp:23-37）；本地有且在排空 → 改回承载中
     *       （缩容排空超时回滚，D10）。拒绝（ERROR + {@code rejected}，不建、不动本地）：scene_id 或 conf 为 0（补上基线 gRPC 入口缺的零号检查，
     *       B12；muduo 入口有，scene_handler.cpp:854-859）、conf 不是本节点 World 表里的图、种类不是主世界、本地同号异图；</li>
     *   <li>DRAINING 记录：本地有 → 标排空（孤儿图也照样排空，所以这里不查 World 表）；本地没有 → 什么也不做（不为排空记录建场景：
     *       节点重启后领导者看到 applied_plan_version 追上、场景缺席就删记录，§4.14）；</li>
     *   <li>本地有、计划里没有 → 按排空处理（节点侧孤儿：记录已删、频道换了节点号，或计划外自建的场景）。<b>只对主世界频道</b>：
     *       镜像 / 副本实例本来就不在计划里（批次 5.3 R2）；计划里出现与本地实例同号的记录一律拒绝、不动实例。</li>
     * </ul>
     * 频道从不跨节点「搬」：调用方只交来本节点号名下的记录，别的节点号名下的同号记录对本节点等于「计划里没有」（D4）。
     * 记下版本号，随即推进一次排空（{@link #drainStep}）。逻辑线程上调用。
     *
     * @param records 本节点号名下的记录（调用方按节点号过滤，{@code WorldPlan.channelsOn}）
     * @return 是否应用了（与已应用的版本相同时为 false）
     */
    public boolean applyChannelPlan(long version, List<WorldChannel> records) {
        if (version == appliedPlanVersion) {
            return false;
        }
        if (Long.compareUnsigned(version, appliedPlanVersion) < 0) {
            log.error("频道计划版本号回退 {} -> {}（Redis 被清空或主从切换丢了写？），按当前计划应用",
                    Long.toUnsignedString(appliedPlanVersion), Long.toUnsignedString(version));
        }
        Set<Integer> worldMaps = new HashSet<>(tables.worldSceneConfigIds());
        Set<Long> planned = new HashSet<>();
        int created = 0;
        int drained = 0;
        int reactivated = 0;
        int rejected = 0;
        for (WorldChannel record : records) {
            long sceneId = record.getSceneId();
            planned.add(sceneId);
            Scene local = scenes.get(sceneId);
            String problem = rejection(record, local, worldMaps);
            if (problem != null) {
                rejected++;
                metrics.channelPlanApply(ChannelPlanApply.REJECTED);
                log.error("拒绝频道计划记录（{}）version={} scene_id={} scene_config_id={} state={} kind={}", problem,
                        Long.toUnsignedString(version), Long.toUnsignedString(sceneId),
                        Integer.toUnsignedString(record.getSceneConfigId()), record.getState(), record.getKind());
                continue;
            }
            if (record.getState() == ChannelState.CHANNEL_ACTIVE && !nodeEvacuating()) {
                if (local == null) {
                    addScene(SceneInfoComp.newBuilder()
                            .setSceneConfigId(record.getSceneConfigId())
                            .setSceneId(sceneId)
                            .build());
                    created++;
                } else if (local.draining()) {
                    local.setDraining(false);
                    reactivated++;
                    log.info("频道改回承载中 scene_id={} scene_config_id={}", Long.toUnsignedString(sceneId),
                            local.configId());
                }
            } else if (local != null && !local.draining()) {
                local.setDraining(true);
                drained++;
                log.info("频道转为排空 scene_id={} scene_config_id={} 原因={} 在场={}", Long.toUnsignedString(sceneId),
                        local.configId(), record.getDrainReason(), local.playerCount());
            }
        }
        for (Scene scene : scenes.values()) {
            // 「计划外即排空」只作用于主世界频道（批次 5.3 R2）：镜像 / 副本实例本来就不在计划里（节点自有，D1），
            // 不能一建出来就被当孤儿排空；它们的回收、级联与显式销毁由节点本地处理（dungeon-mirror-spec §6.10、§6.11）
            if (scene.isWorldChannel() && !planned.contains(scene.sceneId()) && !scene.draining()) {
                scene.setDraining(true);
                drained++;
                metrics.channelPlanApply(ChannelPlanApply.ORPHAN_DRAINED);
                log.info("计划里没有本地场景，转为排空 scene_id={} scene_config_id={} 在场={}",
                        Long.toUnsignedString(scene.sceneId()), scene.configId(), scene.playerCount());
            }
        }
        appliedPlanVersion = version;
        latestChannelPlan = List.copyOf(records);
        metrics.channelPlanApply(ChannelPlanApply.APPLIED);
        publishChannels();
        log.info("应用频道计划 version={} 本节点记录={} 新建={} 转排空={} 改回承载={} 拒绝={}", Long.toUnsignedString(version),
                records.size(), created, drained, reactivated, rejected);
        drainStep();
        return true;
    }

    /** 一条计划记录为什么不能应用；能应用为 null。 */
    private static String rejection(WorldChannel record, Scene local, Set<Integer> worldMaps) {
        if (record.getSceneId() == 0) {
            return "scene_id 为 0";
        }
        if (local != null && !local.isWorldChannel()) {
            // 实例号与频道号同一个全服发号器发（Q8），撞号只可能是发号器坏了：两种状态都不动本地实例（fail-closed，批次 5.3）
            return "本地同号场景是实例（" + local.kind() + "，发号器撞号？）";
        }
        if (record.getState() == ChannelState.CHANNEL_DRAINING) {
            return null;
        }
        if (record.getState() != ChannelState.CHANNEL_ACTIVE) {
            return "未知状态";
        }
        if (record.getSceneConfigId() == 0) {
            return "scene_config_id 为 0";
        }
        // 计划里只有主世界频道；UNSPECIFIED 按主世界收（proto3 缺省值），5.3 的镜像 / 副本（只出现在节点目录）与不认识的种类
        // 不当主世界建（fail-closed，dungeon-mirror-spec §6.5）
        if (!ChannelKinds.isWorldChannel(record.getKind())) {
            return "不是主世界频道";
        }
        if (!worldMaps.contains(record.getSceneConfigId())) {
            return "不是本节点 World 表里的图（两边配表不一致？）";
        }
        if (local != null && local.configId() != record.getSceneConfigId()) {
            return "本地同号场景的图不同（本地 " + local.configId() + "）";
        }
        return null;
    }

    /** 每次推进排空最多搬走多少人（主仓 scene-node-ownership-reconcile.md：每轮每节点 200 名住户）；空场景不占这个数。 */
    static final int MAX_DRAIN_RESIDENTS_PER_ROUND = 200;
    private int maxDrainResidentsPerRound = MAX_DRAIN_RESIDENTS_PER_ROUND;

    /** 只给测试调小。 */
    void setMaxDrainResidentsPerRound(int maxResidents) {
        maxDrainResidentsPerRound = maxResidents;
    }

    /**
     * 推进一次排空（scene-channels-spec §4.10.3）：排空中的场景里每个在场玩家按「本节点同图承载中频道里人数最少的（并列取 scene_id 无符号小的）
     * → 本节点默认大世界（World 第一行）承载中频道里人数最少的 → 原地不动（计 blocked，下次再试）」改派，经 {@link #switchScene}：
     * 旁人收到 51，本人收到 79（新 scene_id）/ 21 / 47，同图保留坐标、换图落出生点，写位置记录，触发组队跟随（跟随不会跟进排空频道，§4.13）。
     * <b>不存盘、不动归属</b>：玩家留在同一进程、owner_epoch 不变，所以省掉基线的「存盘 → handoff 标记 → EnterScene(0,0)」
     * （player_lifecycle.cpp:2140-2363）；基线落默认大世界（B1），Java 同图优先（D8）。
     * 人数为 0 且没有指向它的在途进场 → 销毁（基线 DestroyScene「先排空再销毁」，scene_node_service.cpp:91-121）。
     * 每次应用计划后与每秒各调一次（逻辑线程）。跨节点换图冻结中（FREEZING）的玩家跳过、等下一次推进（计 {@code switching}，
     * scene-handoff-spec §5.5；选目标中的 RESOLVING 不冻结，照常改派）；回合制战斗在途的玩家同样跳过（计 {@code in_battle}，scene-battle-spec D26）。
     *
     * <p>批次 5.3：回收宽限中（{@link DrainCause#IDLE}）的实例不改派（宽限中不会有人），宽限满且仍空、没有在途进场才销毁；主世界频道在这里被销毁时，
     * 以它为源的镜像转级联排空（{@link #destroyScene}），并在<b>同一次推进</b>里接着改派、销毁（dungeon-mirror-spec §6.11）。
     *
     * @return 本次销毁的场景数
     */
    public int drainStep() {
        long now = clock.nanoTime();
        // 计划排空过半预算进入自疏散：把尚未排空的本节点场景（含副本/实例）一并置入排空
        if (nodeEvacuation != null && nodeEvacuation.halfBudgetReached(now)) {
            for (Scene scene : scenes.values()) {
                if (!scene.draining()) {
                    scene.beginDrain(DrainCause.NODE, now);
                }
            }
        }
        Deque<Scene> work = new ArrayDeque<>();
        for (Scene scene : scenes.values().stream()
                .sorted((left, right) -> Long.compareUnsigned(left.sceneId(), right.sceneId())).toList()) {
            if (scene.draining()) {
                work.add(scene);
            }
        }
        long grace = instances.reclaimGrace().toNanos();
        int destroyed = 0;
        int remainingResidentBudget = maxDrainResidentsPerRound;
        while (!work.isEmpty()) {
            Scene from = work.poll();
            if (scenes.get(from.sceneId()) != from || !from.draining()) {
                continue;
            }
            if (from.drainCause() == DrainCause.IDLE) {
                if (from.playerCount() == 0 && !hasPendingEnter(from.sceneId())
                        && now - from.drainingSinceNanos() >= grace) {
                    destroyScene(from, work);
                    destroyed++;
                }
                continue;
            }
            // 空场景不受住户预算限制，直接销毁；有人场景按本轮剩余住户配额限速迁移
            if (from.playerCount() > 0 && remainingResidentBudget > 0) {
                int moved = relocateResidents(from, remainingResidentBudget);
                remainingResidentBudget = Math.max(0, remainingResidentBudget - moved);
            }
            if (from.playerCount() == 0 && !hasPendingEnter(from.sceneId())) {
                destroyScene(from, work);
                destroyed++;
            }
        }
        return destroyed;
    }

    private void relocateResidents(Scene from) {
        relocateResidents(from, maxDrainResidentsPerRound);
    }

    private int relocateResidents(Scene from, int maxMovements) {
        if (from.playerCount() == 0 || maxMovements <= 0) {
            return 0;
        }
        List<ScenePlayer> movable = new ArrayList<>(from.playerCount());
        for (ScenePlayer player : from.players()) {
            if (relocationSwitchInFlight(player)) {
                // 跨节点换图冻结中（scene-handoff-spec §5.5）：冻结快照与内存必须一致，这次不改派；交出结局出来后实例离开或解冻，下一次推进再看
                metrics.channelRelocation(ChannelRelocation.SWITCHING);
            } else if (player.inBattle()) {
                // 回合制战斗在途（scene-battle-spec §7.13 世界内部第 2 条，D26）：留在原频道直到结算解冻，下一次推进再看
                metrics.channelRelocation(ChannelRelocation.IN_BATTLE);
            } else {
                movable.add(player);
            }
        }
        movable.sort((left, right) -> Long.compareUnsigned(left.playerId(), right.playerId()));
        int moved = 0;
        for (ScenePlayer player : movable) {
            if (moved >= maxMovements) {
                break;
            }
            if (player.scene() != from || relocationSwitchInFlight(player) || player.inBattle()) {
                continue;
            }
            // 断线保留中的人存盘退出，不替他搬；离线托管中的照常改派，由目标节点接着托管
            if (player.connectionLostHold() != null && !player.offlineHosted(clock.epochMillis())) {
                endHosting(player);
                removePlayer(player, true);
                locations.disconnected(player);
                moved++;
                continue;
            }
            long now = clock.nanoTime();
            int wanted = relocationConfigId(from);
            Scene local = nodeEvacuating() ? null : leastLoadedActive(wanted, from);
            if (local != null) {
                relocateLocally(player, local);
                moved++;
            } else if (crossNode.enabled() && wanted != 0) {
                if (!evacuationRetries.ready(player, now)) {
                    metrics.channelRelocation(ChannelRelocation.DEFERRED);
                    continue;
                }
                if (evacuationsInFlight.size() >= crossNode.evacuation().maxInFlight()) {
                    metrics.channelRelocation(ChannelRelocation.DEFERRED_CAP);
                    return moved;
                }
                if (!repository.evacuationCapacityAvailable() || !evacuationRetries.storageReady(now)) {
                    metrics.channelRelocation(ChannelRelocation.DEFERRED_STORAGE);
                    return moved;
                }
                int fallback = defaultWorldConfigId();
                if (fallback == wanted || !nodeEvacuating() && leastLoadedActive(fallback, from) != null) fallback = 0;
                beginEvacuationSwitch(player, wanted, fallback);
                moved++;
            } else {
                retryEvacuationOrUseLocalFallback(player);
                moved++;
            }
        }
        return moved;
    }

    /** 镜像取号永不冻结，可以被权威改派取代；普通选点、传送和已有疏散仍然等待自己的结局。 */
    private boolean relocationSwitchInFlight(ScenePlayer player) {
        if (!switchInFlight(player)) return false;
        return player.frozen() || player.switching().purpose() != PlayerSwitch.Purpose.MIRROR_CREATE;
    }

    private int defaultWorldConfigId() {
        List<Integer> maps = tables.worldSceneConfigIds();
        return maps.isEmpty() ? 0 : maps.getFirst();
    }

    private int relocationConfigId(Scene from) {
        return from.kind() != SceneKind.DUNGEON && tables.worldSceneConfigIds().contains(from.configId())
                ? from.configId() : defaultWorldConfigId();
    }

    private void relocateLocally(ScenePlayer player, Scene target) {
        evacuationRetries.forget(player);
        metrics.channelRelocation(target.configId() == player.scene().configId()
                ? ChannelRelocation.SAME_MAP : ChannelRelocation.DEFAULT_WORLD);
        switchScene(player, target);
    }

    private void retryEvacuationOrUseLocalFallback(ScenePlayer player) {
        if (playersById.get(player.playerId()) != player || !player.scene().draining()) return;
        Scene fallback = nodeEvacuating() || player.frozen() || player.inBattle()
                ? null : leastLoadedActive(defaultWorldConfigId(), player.scene());
        if (fallback != null) {
            relocateLocally(player, fallback);
        } else {
            metrics.channelRelocation(ChannelRelocation.BLOCKED);
            if (crossNode.enabled()) evacuationRetries.failed(player, clock.nanoTime(), crossNode.evacuation());
        }
    }

    private void beginEvacuationSwitch(ScenePlayer player, int configId, int fallbackConfigId) {
        PlayerSwitch sw = PlayerSwitch.evacuate(++switchTokens, configId,
                clock.nanoTime() + crossNode.resolveTimeout().toNanos() + RESOLVE_SLOT_GRACE_NANOS);
        player.setSwitching(sw);
        evacuationsInFlight.put(player, sw);
        Scene source = player.scene();
        metrics.channelRelocation(ChannelRelocation.REMOTE);
        crossNode.targets().select(player.playerId(), source.sceneId(),
                RemoteSwitchTargets.Request.evacuate(configId, fallbackConfigId),
                selection -> onSwitchTargetSelected(player, source, sw, selection));
    }

    /** 补位只发起改派，不在回调栈中销毁场景；同步替身回调也不能递归耗尽栈。 */
    private void resumeEvacuations() {
        if (resumingEvacuations) return;
        resumingEvacuations = true;
        try {
            for (Scene scene : scenes.values().stream().filter(Scene::draining)
                    .sorted((left, right) -> Long.compareUnsigned(left.sceneId(), right.sceneId())).toList()) {
                if (scene.drainCause() != DrainCause.IDLE) relocateResidents(scene);
            }
        } finally {
            resumingEvacuations = false;
        }
    }

    /** 排空改派 / 进场重定向的去向（§4.10.3 的顺序）：本节点同图承载中频道 → 本节点默认大世界承载中频道 → 没有（null）。 */
    private Scene relocationTarget(Scene from) {
        Scene sameMap = leastLoadedActive(from.configId(), from);
        if (sameMap != null) {
            return sameMap;
        }
        List<Integer> maps = tables.worldSceneConfigIds();
        if (maps.isEmpty()) {
            return null;
        }
        int defaultWorld = maps.get(0);
        return defaultWorld == from.configId() ? null : leastLoadedActive(defaultWorld, null);
    }

    /**
     * 本节点某图承载中<b>主世界频道</b>里人数最少的（并列取 scene_id 无符号小的，确定、不依赖插入序）；{@code exclude} 不参与。没有为 null。
     * 镜像 / 副本实例不当频道（批次 5.3 R3）：镜像与源同图，不过滤就会把排空改派、进场重定向、只带地图的 63 分进别人的私有镜像。
     */
    private Scene leastLoadedActive(int configId, Scene exclude) {
        Scene best = null;
        for (Scene scene : scenes.values()) {
            if (scene == exclude || !scene.isWorldChannel() || scene.draining() || scene.configId() != configId) {
                continue;
            }
            if (best == null || scene.playerCount() < best.playerCount() || scene.playerCount() == best.playerCount()
                    && Long.compareUnsigned(scene.sceneId(), best.sceneId()) < 0) {
                best = scene;
            }
        }
        return best;
    }

    private boolean hasPendingEnter(long sceneId) {
        for (PendingEnter pending : pendingEnters.values()) {
            if (pending.sceneId() == sceneId) {
                return true;
            }
        }
        return false;
    }

    /**
     * 销毁一个已空、没有在途进场的场景（调用方保证）。实例计 {@code destroyed_*}（按排空原因）；主世界频道被销毁时，本节点以它为源、
     * 还没在级联 / 显式销毁中的镜像（含回收宽限中的：源已不在，不再给它复活的机会）转级联排空并放进 {@code cascaded}，由调用方接着推进
     * （dungeon-mirror-spec §6.11；对应基线 instance_lifecycle.go:276-297 与 world_autoscale.go:437-457 的强制级联，Java 在节点本地做、
     * 居民同图改派，D11）。销毁之后立即补发目录。
     */
    private void destroyScene(Scene scene, Collection<Scene> cascaded) {
        scenes.remove(scene.sceneId());
        scene.clear();
        publishPopulation(scene.configId());
        publishChannels();
        if (scene.kind().isInstance()) {
            InstanceEvent event = switch (scene.drainCause()) {
                case IDLE -> InstanceEvent.DESTROYED_IDLE;
                case CASCADE -> InstanceEvent.DESTROYED_CASCADE;
                case ADMIN -> InstanceEvent.DESTROYED_ADMIN;
                case NODE -> InstanceEvent.DESTROYED_NODE;
                case NONE, PLAN -> null;
            };
            if (event == null) {
                log.error("实例以意外的排空原因被销毁（实例不在频道计划里，不该是 {}） scene_id={}", scene.drainCause(),
                        Long.toUnsignedString(scene.sceneId()));
            } else {
                metrics.instanceLifecycle(instanceKind(scene.kind()), event);
            }
            publishInstances();
            log.info("销毁实例 scene_id={} scene_config_id={} kind={} 原因={}", Long.toUnsignedString(scene.sceneId()),
                    scene.configId(), scene.kind(), scene.drainCause());
        } else {
            log.info("销毁场景 scene_id={} scene_config_id={}", Long.toUnsignedString(scene.sceneId()), scene.configId());
            long now = clock.nanoTime();
            boolean any = false;
            for (Scene mirror : scenes.values()) {
                if (mirror.kind() == SceneKind.MIRROR && mirror.sourceSceneId() == scene.sceneId() && !cascading(mirror)) {
                    startCascade(mirror, now, "源频道已销毁");
                    cascaded.add(mirror);
                    any = true;
                }
            }
            if (any) {
                publishInstances();
            }
        }
        instances.directoryChanged().run();
    }

    /** 已在级联或显式销毁中（这两种不复活、也不再改原因）。 */
    private static boolean cascading(Scene scene) {
        return scene.draining() && (scene.drainCause() == DrainCause.CASCADE || scene.drainCause() == DrainCause.ADMIN);
    }

    private void startCascade(Scene mirror, long now, String reason) {
        DrainCause before = mirror.drainCause();
        mirror.beginDrain(DrainCause.CASCADE, now);
        metrics.instanceLifecycle(InstanceKind.MIRROR, InstanceEvent.CASCADE_STARTED);
        log.info("镜像级联排空（{}） scene_id={} source={} 在场={} 原状态={}", reason, Long.toUnsignedString(mirror.sceneId()),
                Long.toUnsignedString(mirror.sourceSceneId()), mirror.playerCount(), before);
    }

    // ------------------------------------------------------------------ 镜像 / 副本实例（批次 5.3，dungeon-mirror-spec §6.7–§6.11）

    /**
     * 每秒一次的场景维护（逻辑线程；替代单纯的排空推进，§6.10、§6.11）：对每个实例先做级联兜底（镜像的源不在本地或不是主世界频道 → 级联），
     * 再做空闲回收判定（空置满超时 → 回收宽限；宽限中发现有人 → 复活，纵深防御），最后 {@link #drainStep} 推进排空并销毁。
     * 实例的状态有变就立即补发目录。
     *
     * @return 本次销毁的场景数
     */
    public int maintainScenes() {
        long now = clock.nanoTime();
        Set<Long> pendingTargets = pendingEnterTargets();
        boolean changed = false;
        for (Scene scene : scenes.values()) {
            if (scene.isWorldChannel()) {
                continue;
            }
            if (cascadeIfSourceGone(scene, now)) {
                changed = true;
            } else if (checkIdle(scene, pendingTargets, now)) {
                changed = true;
            }
        }
        if (changed) {
            publishInstances();
            instances.directoryChanged().run();
        }
        return drainStep();
    }

    /** 级联兜底（§6.11「兜底」）：镜像的源已不在本地或不是主世界频道 → 转级联。已在级联 / 显式销毁中的不动。 */
    private boolean cascadeIfSourceGone(Scene scene, long now) {
        if (scene.kind() != SceneKind.MIRROR || cascading(scene)) {
            return false;
        }
        Scene source = scenes.get(scene.sourceSceneId());
        if (source != null && source.isWorldChannel()) {
            return false;
        }
        startCascade(scene, now, "兜底检查：源频道不在本节点");
        return true;
    }

    /**
     * 空闲回收判定（§6.10 第 1–2 条）：有人或有指向它的在途进场 → 清空置起点；否则没有起点就记 now，满超时（按种类，0 = 不回收）就进入回收宽限。
     * 回收宽限中发现有人（本地进入一律不放行、在途进场到达即复活，正常不会出现）→ 当复活处理。
     *
     * @return 状态是否变了
     */
    private boolean checkIdle(Scene scene, Set<Long> pendingTargets, long now) {
        if (scene.draining()) {
            if (scene.drainCause() == DrainCause.IDLE && scene.playerCount() > 0) {
                log.error("回收宽限中的实例里有人（漏了「宽限中不接本地进入」的闸？），按复活处理 scene_id={} 在场={}",
                        Long.toUnsignedString(scene.sceneId()), scene.playerCount());
                revive(scene, "宽限中发现有人");
                return true;
            }
            return false;
        }
        if (scene.playerCount() > 0 || pendingTargets.contains(scene.sceneId())) {
            scene.markOccupied();
            return false;
        }
        if (!scene.emptySinceKnown()) {
            scene.markEmptySince(now);
            return false;
        }
        long timeout = instances.idleTimeoutNanos(scene.kind());
        if (timeout <= 0 || now - scene.emptySinceNanos() < timeout) {
            return false;
        }
        scene.beginDrain(DrainCause.IDLE, now);
        metrics.instanceLifecycle(instanceKind(scene.kind()), InstanceEvent.RECLAIM_STARTED);
        log.info("实例空置满 {} 秒，进入回收宽限 scene_id={} kind={} 宽限={}", TimeUnit.NANOSECONDS.toSeconds(timeout),
                Long.toUnsignedString(scene.sceneId()), scene.kind(), instances.reclaimGrace());
        return true;
    }

    /** 回收宽限中复活（§6.10 第 3 条）：改回承载中、清空置起点；调用方负责补发目录与实例指标（在途进场到达时由 {@link #onPlayerLoaded} 一并做）。 */
    private void revive(Scene scene, String why) {
        scene.stopDraining();
        scene.markOccupied();
        metrics.instanceLifecycle(instanceKind(scene.kind()), InstanceEvent.REVIVED);
        log.info("回收宽限中的实例复活（{}） scene_id={} kind={}", why, Long.toUnsignedString(scene.sceneId()), scene.kind());
    }

    /** 加载中的进场指向的场景号（每秒维护一次取一份，不在每个实例上扫一遍）。 */
    private Set<Long> pendingEnterTargets() {
        if (pendingEnters.isEmpty()) {
            return Set.of();
        }
        Set<Long> targets = new HashSet<>();
        for (PendingEnter pending : pendingEnters.values()) {
            targets.add(pending.sceneId());
        }
        return targets;
    }

    /** 人数变化之后更新实例的空置起点（变空记 now、有人清掉；在途进场由每秒维护补判，精度 1 s 以内）。 */
    private void noteOccupancy(Scene scene) {
        if (scene.isWorldChannel()) {
            return;
        }
        if (scene.playerCount() > 0) {
            scene.markOccupied();
        } else if (!scene.emptySinceKnown()) {
            scene.markEmptySince(clock.nanoTime());
        }
    }

    /**
     * 建一个实例（§6.8；逻辑线程）——<b>建实例的唯一入口</b>：63 镜像分支拿到号之后、dev 管理口建副本都经这里。拒绝（不建，ERROR，计
     * {@code lifecycle{rejected}}）：scene_id 或 conf 为 0、本地已有同号（号全服唯一，同号就是发号器坏了）、本节点停止接客、实例数达上限；
     * 镜像：源不在本地 / 不是主世界频道 / 在排空、地图与源不同；副本：地图与 Dungeon 表不符。建好后空置起点 = now（创建者在同一个任务里换入后清掉），
     * 计 {@code created}、更新实例指标、立即补发目录。
     *
     * @return 建好的实例；被拒为 null
     */
    public Scene createInstance(InstanceSpec spec) {
        String problem = instanceRejection(spec);
        InstanceKind kind = instanceKind(spec.kind());
        if (problem != null) {
            metrics.instanceLifecycle(kind, InstanceEvent.REJECTED);
            log.error("拒绝建实例（{}） scene_id={} kind={} scene_config_id={} source={} mirror={} dungeon={}", problem,
                    Long.toUnsignedString(spec.sceneId()), spec.kind(), spec.sceneConfigId(),
                    Long.toUnsignedString(spec.sourceSceneId()), Integer.toUnsignedString(spec.mirrorConfigId()),
                    Integer.toUnsignedString(spec.dungeonConfigId()));
            return null;
        }
        Scene scene = addScene(spec.toInfo(), spec.kind(), spec.sourceSceneId());
        scene.markEmptySince(clock.nanoTime());
        metrics.instanceLifecycle(kind, InstanceEvent.CREATED);
        publishInstances();
        instances.directoryChanged().run();
        return scene;
    }

    private String instanceRejection(InstanceSpec spec) {
        if (spec.sceneId() == 0 || spec.sceneConfigId() == 0) {
            return "scene_id 或 scene_config_id 为 0";
        }
        if (scenes.containsKey(spec.sceneId())) {
            return "scene_id 本地已存在（发号器撞号？）";
        }
        if (!acceptingEnters) {
            return "本节点已停止接客";
        }
        if (instanceCount() >= instances.maxPerNode()) {
            return "本节点实例数已达上限 " + instances.maxPerNode();
        }
        if (spec.kind() == SceneKind.MIRROR) {
            Scene source = scenes.get(spec.sourceSceneId());
            if (source == null) {
                return "源频道不在本节点";
            }
            if (!source.isWorldChannel()) {
                return "源不是主世界频道（" + source.kind() + "）";
            }
            if (source.draining()) {
                return "源频道在排空";
            }
            if (source.configId() != spec.sceneConfigId()) {
                return "镜像的地图与源频道不同（源 " + source.configId() + "）";
            }
            return null;
        }
        OptionalInt map = tables.dungeonSceneConfigId(spec.dungeonConfigId());
        if (map.isEmpty() || map.getAsInt() != spec.sceneConfigId()) {
            return "副本地图与 Dungeon 表不符（表里 " + (map.isEmpty() ? "没有这一行" : map.getAsInt()) + "）";
        }
        return null;
    }

    /** 本节点的实例数（镜像 + 副本，含回收宽限 / 排空中的；每节点上限 D19 按它算）。 */
    int instanceCount() {
        int count = 0;
        for (Scene scene : scenes.values()) {
            if (scene.kind().isInstance()) {
                count++;
            }
        }
        return count;
    }

    /** 本节点上 {@code creators} 含这个玩家的实例数（每创建者上限 D19 按它算）。 */
    int instancesCreatedBy(long playerId) {
        int count = 0;
        for (Scene scene : scenes.values()) {
            if (scene.kind().isInstance() && scene.createdBy(playerId)) {
                count++;
            }
        }
        return count;
    }

    /** 各种实例按状态的数量推给指标（建、销毁、状态变化之后）。 */
    private void publishInstances() {
        int[][] counts = new int[InstanceKind.values().length][3];
        for (Scene scene : scenes.values()) {
            if (!scene.kind().isInstance()) {
                continue;
            }
            int state = !scene.draining() ? 0 : scene.drainCause() == DrainCause.IDLE ? 1 : 2;
            counts[instanceKind(scene.kind()).ordinal()][state]++;
        }
        for (InstanceKind kind : InstanceKind.values()) {
            int[] c = counts[kind.ordinal()];
            metrics.instances(kind, c[0], c[1], c[2]);
        }
    }

    private static InstanceKind instanceKind(SceneKind kind) {
        return kind == SceneKind.DUNGEON ? InstanceKind.DUNGEON : InstanceKind.MIRROR;
    }

    /**
     * 63 镜像分支的同步校验（§6.7「镜像分支同步校验」；排在 3014、全 0 之后，3008 之前）：返回 0 = 受理（调用方回 {@code {0}} 后调
     * {@link #beginMirrorCreate}），否则 3005——当前场景不是主世界频道（镜像的镜像、副本作源，Q7）、{@code mirror_config_id} 不在 Mirror 表（D7）、
     * 当前频道在排空、本节点停止接客（D8）、本节点实例数或本人创建的实例数达上限（D19）。每条镜像请求恰好计一次 {@code mirror.requests}。
     */
    int checkMirrorRequest(ScenePlayer player, int mirrorConfigId) {
        MirrorRequest result = mirrorRequestResult(player, mirrorConfigId);
        metrics.mirrorRequest(result);
        if (result == MirrorRequest.ACCEPTED) {
            return 0;
        }
        log.info("拒绝建镜像（{}） player={} scene_id={} mirror_config_id={}", result,
                Long.toUnsignedString(player.playerId()), Long.toUnsignedString(player.scene().sceneId()),
                Integer.toUnsignedString(mirrorConfigId));
        return ENTER_PARAM_ERROR;
    }

    private MirrorRequest mirrorRequestResult(ScenePlayer player, int mirrorConfigId) {
        Scene current = player.scene();
        if (!current.isWorldChannel()) {
            return MirrorRequest.BAD_SOURCE;
        }
        if (!tables.mirrorExists(mirrorConfigId)) {
            return MirrorRequest.BAD_MIRROR_CONFIG;
        }
        if (current.draining()) {
            return MirrorRequest.SOURCE_DRAINING;
        }
        if (!acceptingEnters) {
            return MirrorRequest.NOT_ACCEPTING;
        }
        if (instanceCount() >= instances.maxPerNode()) {
            return MirrorRequest.NODE_CAP;
        }
        if (instancesCreatedBy(player.playerId()) >= instances.maxPerCreator()) {
            return MirrorRequest.CREATOR_CAP;
        }
        return MirrorRequest.ACCEPTED;
    }

    /**
     * 63 镜像分支已受理（应答 {@code {0}} 已回）：进 RESOLVING（{@link PlayerSwitch#mirrorCreate}，复用 5.2 的在途槽与本地兜底超时——
     * 期间再发 63 回 3014，D4），向 scene-manager 取一个全服 scene_id。不冻结：离场 / 断链 / 接管 / 失去归属照现有逻辑处理，迟到的结果按引用比对丢弃
     * （号作废，任何地方都不留幽灵镜像，D3）。没装配取号（{@link SceneInstances#DISABLED}）= 没有 scene-manager 可用：推 23 {3028}（5.6 更新 D9）。
     */
    void beginMirrorCreate(ScenePlayer player, int mirrorConfigId) {
        Scene source = player.scene();
        long token = ++switchTokens;
        PlayerSwitch sw = PlayerSwitch.mirrorCreate(token, source.sceneId(), mirrorConfigId,
                clock.nanoTime() + instances.resolveTimeout().toNanos() + RESOLVE_SLOT_GRACE_NANOS);
        player.setSwitching(sw);
        log.info("建镜像：请 scene-manager 发实例号 player={} token={} 源 scene_id={} scene_config_id={} mirror_config_id={}",
                Long.toUnsignedString(player.playerId()), token, Long.toUnsignedString(source.sceneId()),
                source.configId(), Integer.toUnsignedString(mirrorConfigId));
        if (!instances.enabled()) {
            onMirrorIssued(player, sw, new InstanceIds.Result.Failed("实例取号没装配"));
            return;
        }
        instances.ids().create(new InstanceIds.Request(player.playerId(), SceneKind.MIRROR, source.sceneId(),
                source.configId(), mirrorConfigId, 0), result -> onMirrorIssued(player, sw, result));
    }

    /** 镜像取号的结果（逻辑线程，§6.7「结果回到逻辑线程」）：先核对实例与在途槽，再按结果分派。 */
    private void onMirrorIssued(ScenePlayer player, PlayerSwitch sw, InstanceIds.Result result) {
        if (playersById.get(player.playerId()) != player || player.switching() != sw) {
            metrics.mirrorResolve(MirrorResolve.STALE);
            log.info("镜像取号结果回来时实例已离开 / 已重新进场 / 在途已作废，丢弃（号作废） player={} token={} 结果={}",
                    Long.toUnsignedString(player.playerId()), sw.token(), result);
            return;
        }
        // RPC 结果先排入逻辑队列，调用层超时不能覆盖这段排队；认领旧槽后仍须复核同一截止时间。
        boolean expired = clock.nanoTime() - sw.deadlineNanos() >= 0;
        player.setSwitching(null);
        if (expired) {
            metrics.mirrorResolve(MirrorResolve.STALE);
            log.info("镜像取号结果处理时已过截止时间，作废这次在途、丢弃结果 player={} token={}",
                    Long.toUnsignedString(player.playerId()), sw.token());
            return;
        }
        switch (result) {
            case InstanceIds.Result.Failed failed -> {
                metrics.mirrorResolve(MirrorResolve.ERROR);
                log.warn("镜像取号调用失败，留在原地 player={} token={}: {}", Long.toUnsignedString(player.playerId()),
                        sw.token(), failed.reason());
                pushTip(player, ENTER_SERVER_BUSY);
            }
            case InstanceIds.Result.Refused refused -> {
                metrics.mirrorResolve(MirrorResolve.REJECTED);
                log.info("scene-manager 拒绝发镜像号，留在原地 player={} token={} tip={}",
                        Long.toUnsignedString(player.playerId()), sw.token(), refused.tipId());
                pushTip(player, ENTER_FAILED);
            }
            case InstanceIds.Result.Issued issued -> onMirrorIdIssued(player, sw, issued);
        }
    }

    private void onMirrorIdIssued(ScenePlayer player, PlayerSwitch sw, InstanceIds.Result.Issued issued) {
        long sourceSceneId = sw.wantSceneId();
        int mirrorConfigId = sw.wantConfigId();
        if (issued.sceneNodeId() != instances.localNodeId()) {
            // 5.3 放置恒为发起节点（D2）；跨节点放置（Q2）接上时这里改为 SceneTransfers.begin(Reason.MIRROR)，绝不当成本地实例（R11）
            metrics.mirrorResolve(MirrorResolve.WRONG_NODE);
            log.error("scene-manager 把镜像放到了别的节点（5.3 不支持跨节点放置），不建 player={} node={} scene_id={}",
                    Long.toUnsignedString(player.playerId()), issued.sceneNodeId(), Long.toUnsignedString(issued.sceneId()));
            pushTip(player, ENTER_FAILED);
            return;
        }
        String moved = mirrorSourceMoved(player, sourceSceneId);
        if (moved != null) {
            metrics.mirrorResolve(MirrorResolve.SOURCE_MOVED);
            log.info("镜像号回来时条件已不满足（{}），不建 player={} 源 scene_id={} 号={}", moved,
                    Long.toUnsignedString(player.playerId()), Long.toUnsignedString(sourceSceneId),
                    Long.toUnsignedString(issued.sceneId()));
            pushTip(player, ENTER_FAILED);
            return;
        }
        Scene source = player.scene();
        Scene mirror = createInstance(InstanceSpec.mirror(issued.sceneId(), source.configId(), sourceSceneId,
                mirrorConfigId, player.playerId()));
        if (mirror == null) {
            // 本地重号（发号器失效的迹象）等：createInstance 已记 ERROR
            metrics.mirrorResolve(MirrorResolve.CREATE_REJECTED);
            pushTip(player, ENTER_FAILED);
            return;
        }
        metrics.mirrorResolve(MirrorResolve.CREATED);
        log.info("建镜像成功，换入 player={} 源 scene_id={} 镜像 scene_id={}", Long.toUnsignedString(player.playerId()),
                Long.toUnsignedString(sourceSceneId), Long.toUnsignedString(mirror.sceneId()));
        switchScene(player, mirror);
    }

    /** 号回来时复核（D6）：玩家仍在源频道、源仍是承载中的主世界频道、节点仍接客、没到上限；不满足的原因，满足为 null。 */
    private String mirrorSourceMoved(ScenePlayer player, long sourceSceneId) {
        if (player.inBattle()) {
            // 迟到确认可在取号期间按权威战斗锁恢复冻结，不能因镜像成功再把玩家换走。
            return "玩家已进入回合制战斗";
        }
        Scene current = player.scene();
        if (current.sceneId() != sourceSceneId) {
            return "玩家已不在源场景（被排空改派走了？）";
        }
        if (!current.isWorldChannel() || current.draining()) {
            return "源频道在排空";
        }
        if (!acceptingEnters) {
            return "本节点已停止接客";
        }
        if (instanceCount() >= instances.maxPerNode()) {
            return "本节点实例数已达上限";
        }
        if (instancesCreatedBy(player.playerId()) >= instances.maxPerCreator()) {
            return "本人创建的实例数已达上限";
        }
        return null;
    }

    /**
     * dev 管理口建副本（§6.13；逻辑线程）：Dungeon 表没有这一行（或为 0）→ 3005；取号调用失败 / 超时 / 没装配 → 1003；scene-manager 拒绝、
     * 号落在别的节点或本地拒建 → 3023；成功 → {@code {0, scene_id, scene_config_id = Dungeon.scene_id, scene_node_id = 本节点}}。
     * 结果经 {@code result} 交回（在逻辑线程上完成；取号在途时不在本调用栈内）。
     *
     * <p>调用方放弃（HTTP 线程等结果超时 / 被中断时 {@code cancel} 了 {@code result}）之后不留没人知道号的副本（D3「不留幽灵」）：开始前已放弃 → 不取号；
     * 号回来时已放弃 → 不建（号作废）；建好之后交不回去（放弃恰好落在建与交之间，{@code complete} 返回 false）→ 当场显式销毁（副本还是空的，
     * 同一个任务里就销毁掉，计 {@code destroyed_admin}）。{@code complete} 与 {@code cancel} 是原子的，两边恰好一边赢：要么操作者拿到号，要么副本不在。
     */
    public void createDungeon(int dungeonConfigId, CompletableFuture<CreateDungeonInstanceResponse> result) {
        if (result.isDone()) {
            log.info("管理口建副本：调用方已放弃（等结果超时），不再取号 dungeon_config_id={}",
                    Integer.toUnsignedString(dungeonConfigId));
            return;
        }
        OptionalInt map = tables.dungeonSceneConfigId(dungeonConfigId);
        if (map.isEmpty()) {
            log.info("管理口建副本：Dungeon 表没有这一行 dungeon_config_id={}", Integer.toUnsignedString(dungeonConfigId));
            result.complete(dungeonResult(ENTER_PARAM_ERROR));
            return;
        }
        int sceneConfigId = map.getAsInt();
        if (!acceptingEnters) {
            result.complete(dungeonResult(ENTER_FAILED));
            return;
        }
        if (!instances.enabled()) {
            result.complete(dungeonResult(SERVICE_UNAVAILABLE));
            return;
        }
        instances.ids().create(new InstanceIds.Request(0, SceneKind.DUNGEON, 0, sceneConfigId, 0, dungeonConfigId),
                issued -> onDungeonIssued(dungeonConfigId, sceneConfigId, issued, result));
    }

    private void onDungeonIssued(int dungeonConfigId, int sceneConfigId, InstanceIds.Result issuedResult,
                                 CompletableFuture<CreateDungeonInstanceResponse> result) {
        switch (issuedResult) {
            case InstanceIds.Result.Failed failed -> {
                log.warn("管理口建副本：取号调用失败 dungeon_config_id={}: {}", dungeonConfigId, failed.reason());
                result.complete(dungeonResult(SERVICE_UNAVAILABLE));
            }
            case InstanceIds.Result.Refused refused -> {
                log.info("管理口建副本：scene-manager 拒绝发号 dungeon_config_id={} tip={}", dungeonConfigId, refused.tipId());
                result.complete(dungeonResult(ENTER_FAILED));
            }
            case InstanceIds.Result.Issued issued -> {
                if (issued.sceneNodeId() != instances.localNodeId()) {
                    log.error("scene-manager 把副本放到了别的节点（5.3 不支持跨节点放置），不建 node={} scene_id={}",
                            issued.sceneNodeId(), Long.toUnsignedString(issued.sceneId()));
                    result.complete(dungeonResult(ENTER_FAILED));
                    return;
                }
                if (result.isDone()) {
                    log.warn("管理口建副本：号回来时调用方已放弃（等结果超时），不建，号作废 scene_id={} dungeon_config_id={}",
                            Long.toUnsignedString(issued.sceneId()), dungeonConfigId);
                    return;
                }
                Scene dungeon = createInstance(InstanceSpec.dungeon(issued.sceneId(), sceneConfigId, dungeonConfigId));
                if (dungeon == null) {
                    result.complete(dungeonResult(ENTER_FAILED));
                    return;
                }
                log.info("管理口建副本 scene_id={} scene_config_id={} dungeon_config_id={}",
                        Long.toUnsignedString(dungeon.sceneId()), sceneConfigId, dungeonConfigId);
                boolean delivered = result.complete(CreateDungeonInstanceResponse.newBuilder()
                        .setSceneId(dungeon.sceneId())
                        .setSceneConfigId(sceneConfigId)
                        .setSceneNodeId(instances.localNodeId())
                        .build());
                if (!delivered) {
                    log.warn("管理口建副本：刚建好调用方就放弃了（等结果超时），当场销毁，不留没人知道号的副本 scene_id={}",
                            Long.toUnsignedString(dungeon.sceneId()));
                    destroyInstance(dungeon.sceneId());
                }
            }
        }
    }

    private static CreateDungeonInstanceResponse dungeonResult(int tipId) {
        return CreateDungeonInstanceResponse.newBuilder().setTipId(tipId).build();
    }

    /**
     * dev 管理口显式销毁一个实例（§6.11、D17；逻辑线程）：scene_id 为 0 或是主世界频道（只能由频道计划销毁，修基线 B10）→ 3005；
     * 不在本节点 → 3000；已在级联 / 显式销毁中 → 0（幂等）；否则（含回收宽限中的：不再给它复活的机会）转排空（ADMIN），当场推进一次——
     * 居民按改派规则移走（镜像 → 同图主世界频道、坐标保留；副本 → 默认主世界出生点），空了即销毁、计 {@code destroyed_admin}。
     *
     * @return tip（0 = 已受理）
     */
    public int destroyInstance(long sceneId) {
        if (sceneId == 0) {
            return ENTER_PARAM_ERROR;
        }
        Scene scene = scenes.get(sceneId);
        if (scene == null) {
            return SCENE_NOT_FOUND;
        }
        if (scene.isWorldChannel()) {
            return ENTER_PARAM_ERROR;
        }
        if (cascading(scene)) {
            return 0;
        }
        scene.beginDrain(DrainCause.ADMIN, clock.nanoTime());
        log.info("管理口显式销毁实例 scene_id={} kind={} 在场={}", Long.toUnsignedString(sceneId), scene.kind(),
                scene.playerCount());
        publishInstances();
        instances.directoryChanged().run();
        drainStep();
        return 0;
    }

    public int playerCount() {
        return playersById.size();
    }

    /** 本节点内存里持有的全部归属（续约用的快照；每个玩家一项）。 */
    public List<OwnedPlayer> ownedPlayers() {
        List<OwnedPlayer> owned = new ArrayList<>(playersById.size());
        for (ScenePlayer player : playersById.values()) {
            owned.add(new OwnedPlayer(player.playerId(), player.ownerEpoch()));
        }
        return owned;
    }

    Scene sceneById(long sceneId) {
        return scenes.get(sceneId);
    }

    /** 253 落地恢复版本摘要：异步读共享 Redis，回调复核玩家仍在本节点同会话同代次后推 254。 */
    void requestSyncDigest(ScenePlayer player) {
        long playerId = player.playerId();
        SessionKey session = player.session();
        long epoch = player.ownerEpoch();
        syncDigests.read(playerId, digest -> {
            ScenePlayer current = playerById(playerId);
            if (current != player || current.session() == null || !current.session().equals(session)
                    || current.ownerEpoch() != epoch) {
                return;
            }
            sendTo(current, push(ids.notifySyncDigest(), digest == null ? SyncDigestParser.unavailable() : digest));
        });
    }

    /** 43：普通请求保持原有零 IO 路径；显式请求目录或世界地图总览时异步读取，失败仍推一条 31。 */
    void requestSceneInfo(ScenePlayer player, boolean withDirectory, boolean withOverview) {
        Scene source = player.scene();
        SceneInfoS2C.Builder info = SceneInfoS2C.newBuilder().addSceneInfo(source.info());
        boolean wantDirectory = withDirectory && source.isWorldChannel();
        boolean wantOverview = withOverview;
        if (!wantDirectory && !wantOverview) {
            sendTo(player, push(ids.notifySceneInfo(), info.build()));
            return;
        }
        SessionKey session = player.session();
        long epoch = player.ownerEpoch();
        crossNode.channels().sceneView(source.configId(), wantDirectory, wantOverview, view -> {
            if (playerById(player.playerId()) != player || playerBySession(session) != player
                    || player.ownerEpoch() != epoch || player.scene() != source) return;
            if (view != null) {
                if (view.directory() != null) info.setChannelDirectory(view.directory());
                if (view.overview() != null) info.setWorldMapOverview(view.overview());
            }
            sendTo(player, push(ids.notifySceneInfo(), info.build()));
        });
    }

    /** 生产节点的显式世界线统一经 manager；本地镜像 / 副本仍走既有路径。 */
    boolean needsChannelPrecheck(long sceneId) {
        if (sceneId == 0 || !crossNode.enabled()) return false;
        Scene target = scenes.get(sceneId);
        return target == null || target.isWorldChannel();
    }

    /** 独立于实例的换图槽：只拦手动世界选线，不让 226 等调用方误以为新实体已有 PlayerSwitch。 */
    boolean channelCooldownPending(long playerId) {
        ChannelCooldownWrite pending = channelCooldownWrites.get(playerId);
        if (pending == null) return false;
        if (clock.nanoTime() - pending.deadlineNanos() >= 0) {
            channelCooldownWrites.remove(playerId, pending);
            return false;
        }
        return true;
    }

    /**
     * 客户端换场景（63）的去向（scene-channels-spec §4.12，scene-handoff-spec §5.5、D6）：
     * <ul>
     *   <li>指定了 scene_id：本节点上的这个场景、且在承载中才放行（不看种类：按号加入镜像 / 副本实例，同基线不查 creators）；在排空中拒绝
     *       （D11，基线放行、B5）；不在本节点 → 远端（scene-manager 在全 zone 目录里找，不回落到按地图挑）；</li>
     *   <li>按地图选只在<b>主世界频道</b>里选（批次 5.3 R3）；当前场景是镜像 / 副本实例时只带当前地图也必须离开实例：本节点该图有主世界频道就去
     *       人数最少的，没有则按下面「只带别的地图」的规则；</li>
     *   <li>只带当前地图（基线 scene_manager 在全 zone 该图频道里预占最少者，enterscenelogic.go:1267-1286、world_init.go:437-513）：
     *       在本节点同图承载中频道里选人数最少的，当前场景的人数含自己；并列<b>优先留在原地</b>，再取 scene_id 小的（D17，基线并列取 SMEMBERS
     *       顺序第一个、B13）；当前场景在排空中就不算它，本节点再没有该图的承载中频道 → 远端。选回原场景 = 应答成功、不发 79
     *       （基线挑回原频道走同落点重连，同样不发）；</li>
     *   <li>只带别的地图：本节点该图承载中频道里人数最少的（并列取 scene_id 小的）；本节点没有时，是主世界图 → 远端（5.1 切 hash 覆盖后才常见；
     *       per-node 覆盖下每节点每图都有频道，Q4），不是 → 拒绝（scene-manager 同样不为非主世界图选频道，省一次往返）。</li>
     * </ul>
     * 只带地图时先在本节点选、本节点没有才跨节点（D6：少一次库写与客户端重新加载）。跨节点换图没装配（{@link CrossNodeSwitch#DISABLED}）时
     * 远端一律按 5.1 回 3023。
     */
    SwitchTarget resolveSwitchTarget(Scene current, long sceneId, int configId) {
        if (sceneId != 0) {
            Scene target = scenes.get(sceneId);
            if (target == null) {
                return remoteOrReject();
            }
            return target.draining() ? new SwitchTarget.Reject(ENTER_FAILED) : new SwitchTarget.Local(target);
        }
        if (configId == current.configId()) {
            Scene other = leastLoadedActive(configId, current);
            if (!current.isWorldChannel()) {
                // 身在镜像 / 副本里只带当前地图（批次 5.3 R3）：只在该图的主世界频道里选，不允许留在实例里（基线只在 world_channels 里选，
                // 镜像不在其中）；本地没有时同「只带别的地图」：世界地图（镜像）→ 远端，否则（副本地图 17–19）→ 拒绝
                if (other != null) {
                    return new SwitchTarget.Local(other);
                }
                return tables.worldSceneConfigIds().contains(configId) ? remoteOrReject()
                        : new SwitchTarget.Reject(ENTER_FAILED);
            }
            if (current.draining()) {
                return other == null ? remoteOrReject() : new SwitchTarget.Local(other);
            }
            return new SwitchTarget.Local(other != null && other.playerCount() < current.playerCount() ? other : current);
        }
        Scene best = leastLoadedActive(configId, null);
        if (best != null) {
            return new SwitchTarget.Local(best);
        }
        return tables.worldSceneConfigIds().contains(configId) ? remoteOrReject() : new SwitchTarget.Reject(ENTER_FAILED);
    }

    private SwitchTarget remoteOrReject() {
        return crossNode.enabled() ? new SwitchTarget.Remote() : new SwitchTarget.Reject(ENTER_FAILED);
    }

    // ------------------------------------------------------------------ 进场

    /**
     * gate 发来的进场（登录 / 重连 / 顶号，或跨节点换图的交出进场 {@code transfer = true}）。两者走同一套加载与归属校验
     * （库里 epoch 不是请求的 epoch 就 3023），交出进场只多三点（scene-handoff-spec §5.8）：不拍 LOGIN 快照（D8）、计
     * {@code game.scene.transfer.enters}、进场成功后立即单独续约一次新 epoch。落位规则相同：交出事务写的是源场景的地图与坐标，
     * 所以同图保留坐标、换图落出生点（D10）。
     */
    public void onPlayerEnter(long linkId, PlayerEnter enter) {
        boolean hostedPlacement = enter.getHostedPlacement();
        long playerId = enter.getPlayerId();
        // 托管落点没有 gate 链路：用负的链路号占位，真实链路号都是正的
        SessionKey key = hostedPlacement
                ? new SessionKey(-1L - (playerId & Long.MAX_VALUE), enter.getSessionId())
                : new SessionKey(linkId, enter.getSessionId());
        SessionKey lostSessionForHosted = hostedPlacement && enter.getSessionId() != 0
                ? new SessionKey(linkId, enter.getSessionId()) : null;
        long epoch = enter.getOwnerEpoch();
        boolean transfer = enter.getTransfer();
        RoleAdmissionIdentity original;
        try { original = admissions == null ? null : admissions.original(enter); }
        catch (RuntimeException invalid) {
            failEnter(key, playerId, epoch, transfer, hostedPlacement, "原进场身份不完整");
            return;
        }
        PendingEnter pending = new PendingEnter(key, playerId, enter.getSceneId(), epoch, transfer, original,
                enter.getAccount(), enter.getMinorPlayDeadlineMs(), enter.getLoginGeneration(), hostedPlacement, lostSessionForHosted);
        PendingEnter existing = pendingEnters.get(key);
        if (original != null && existing != null && existing.playerId() == playerId && existing.ownerEpoch() == epoch
                && (!original.equals(existing.admission()) || !enter.getAccount().equals(existing.account()))) {
            // 原加载已在途：坏重放不能把它从本地索引赶掉，也不能释放其原OPEN。
            failEnter(key, playerId, epoch, transfer, hostedPlacement, "同一持有代的准入原件冲突");
            return;
        }
        if (!acceptingEnters) {
            failEnter(pending, "本节点已停止接收新玩家");
            return;
        }
        if (playerId == 0 || (!hostedPlacement && enter.getSessionId() == 0)) {
            failEnter(pending, "player_id 或 session_id 为 0");
            return;
        }
        // 排空中的场景照样放行：在途进场挡住它的销毁，加载完成时改进兄弟频道（§4.10.4）
        if (!scenes.containsKey(enter.getSceneId())) {
            failEnter(pending,
                    "场景不在本节点 scene_id=" + Long.toUnsignedString(enter.getSceneId()));
            return;
        }
        // 退出途中到达的同一次登录托管落点绝不取消退出
        if(finalizing.containsKey(new FinalKey(playerId,epoch)) || tradeDrains.containsKey(new FinalKey(playerId,epoch))) {
            failEnter(pending,"该归属代已开始最终退出，禁止同代复活");return;
        }
        ScenePlayer present = playersById.get(playerId);
        if (hostedPlacement && present != null && present.ownerEpoch() == epoch) {
            // 重复的托管落点：他已经在这里了，不管是还托管着还是已经重连
            return;
        }
        PendingEnter replaced = pendingEnters.put(key, pending);
        if (replaced != null) {
            log.warn("同一会话在加载完成前再次进场，只处理最新一次 player={} session={}", playerId, key);
            if (replaced.playerId() != playerId || replaced.ownerEpoch() != epoch) {
                // 被取代的那次进场不会再有写者：释放它夺得的归属（带围栏，已被更新的夺权取代时什么也不做）。
                releaseClaim(replaced);
            }
        }
        FinalKey loadingKey=new FinalKey(playerId,epoch);
        loadsInFlight.merge(loadingKey,1,Integer::sum);
        loadRequests.add(pending);
        try {
            if (original == null) repository.load(playerId, epoch, result -> onPlayerLoaded(pending, result));
            else repository.load(original, pending.account(), result -> onPlayerLoaded(pending, result));
        }
        catch(RuntimeException failure){onPlayerLoaded(pending,new LoadResult.Failed(failure));}
    }

    private void onPlayerLoaded(PendingEnter pending,LoadResult result) {
        if(!loadRequests.remove(pending))return;
        FinalKey key=new FinalKey(pending.playerId(),pending.ownerEpoch());
        try{
            // SQL已经OPEN但尚未创建实体的加载也须产生原来源的最终快照，不能只丢回调就宣称排空。
            if(tradeDrains.containsKey(key) && result instanceof LoadResult.Found found
                    && found.data().ownerEpoch()==key.epoch() && !finalizing.containsKey(key)
                    && (playersById.get(key.playerId())==null || playersById.get(key.playerId()).ownerEpoch()!=key.epoch())) {
                beginFinalExitSnapshot(found.data().asPersisted(), SaveAudit.NONE);
            }
            finishPlayerLoaded(pending,result);
        }
        finally{
            loadsInFlight.computeIfPresent(key,(ignored,count)->count<=1?null:count-1);
            retireFinalExit(key);
        }
    }

    private void finishPlayerLoaded(PendingEnter pending, LoadResult result) {
        SessionKey key = pending.session();
        long playerId = pending.playerId();
        long epoch = pending.ownerEpoch();
        boolean transfer = pending.transfer();
        if (pendingEnters.get(key) != pending) {
            // 取消这次进场的一方（离开 / 断链 / 被取代 / 接管 / 停服）已经负责释放归属。
            log.info("进场加载返回时会话已离开或已被新的进场取代，丢弃 player={} session={}", playerId, key);
            return;
        }
        pendingEnters.remove(key);

        if (!(result instanceof LoadResult.Found found)) {
            if (result instanceof LoadResult.Failed failed) {
                log.error("加载玩家数据失败 player={}", playerId, failed.error());
                failEnter(pending, "加载玩家数据失败");
            } else {
                failEnter(pending, "玩家不存在");
            }
            return;
        }
        PlayerData data = found.data();
        // SQL读取后仍可能已经开始最终退出；在实体索引提交点重新校验票据，不只校验读到的E。
        if(finalizing.containsKey(new FinalKey(playerId,epoch)) || tradeDrains.containsKey(new FinalKey(playerId,epoch))) {
            failEnter(pending,"加载完成前该归属代已最终退出");return;
        }
        if (!acceptingEnters) {
            failEnter(pending, "本节点已停止接收新玩家");
            return;
        }
        if (data.ownerEpoch() != epoch) {
            failEnter(pending,
                    "owner_epoch 不符（库里 " + data.ownerEpoch() + "，请求 " + epoch + "），进场请求已过期");
            return;
        }
        ScenePlayer previous = playersById.get(playerId);
        if (previous != null && previous.ownerEpoch() > epoch) {
            failEnter(pending,
                    "本节点已有更新归属的实例（epoch " + previous.ownerEpoch() + "），进场请求已过期");
            return;
        }
        Scene scene = scenes.get(pending.sceneId());
        if (scene == null) {
            failEnter(pending,
                    "场景不在本节点 scene_id=" + Long.toUnsignedString(pending.sceneId()));
            return;
        }
        // 回收宽限中的实例（批次 5.3 §6.10 第 3 条）：在途进场（登录重连回原实例、5.2 显式加入）在宽限内到达 → 复活，照常进入。
        // 宽限的意义就是「scene-manager 分配时还在 → 到达时还在」；在途期间 hasPendingEnter 挡住了销毁。复活推迟到玩家状态初始化成功之后：
        // 存档损坏等原因进场失败时不复活，否则这个空实例会被反复重连续命、复活计数虚高（评审意见）。本方法整段在逻辑线程上同步执行，中间不会被销毁
        Scene reviveOnEnter = scene.draining() && scene.drainCause() == DrainCause.IDLE ? scene : null;
        if (reviveOnEnter != null) {
            // 照常进入这个实例，不改派
        } else if (scene.draining()) {
            // 分配时目录还没报排空（节点拉到计划后 ≤1 s 内才补发目录，D13）：改进兄弟频道（§4.10.4），顺序同排空改派；
            // 都没有就进排空中的这个、随后被改派。79 与位置记录给的都是实际进入的场景（gate 只按节点路由，不看场景号）。
            // 级联 / 显式销毁中的实例同样改派：镜像 → 同图主世界频道，副本 → 默认大世界（批次 5.3 §6.11）
            Scene sibling = relocationTarget(scene);
            if (sibling != null) {
                metrics.channelRelocation(ChannelRelocation.ENTER_REDIRECT);
                log.info("进场目标频道在排空，改进兄弟频道 player={} {} -> {}", Long.toUnsignedString(playerId),
                        Long.toUnsignedString(scene.sceneId()), Long.toUnsignedString(sibling.sceneId()));
                scene = sibling;
            }
        }

        // 刚从本节点让出归属的人回来了：沿用原来的实体号
        Departed left = departed.get(playerId);
        // actor 发号可能因时钟回拨失败：在移除旧实例或修改 AOI 前拒入并释放本次归属。
        final long actorEntity;
        try {
            actorEntity = left != null ? left.actor().entity() : nextId();
        } catch (RuntimeException e) {
            log.error("玩家 actor 发号失败 player={}", playerId, e);
            failEnter(pending, "玩家 actor 发号失败");
            return;
        }

        // 同一会话上挂着另一个玩家（gate 复用会话换角色）：按正常离开处理，它自己的 epoch 仍有效，写回并释放。
        // 托管落点无客户端会话，不参与会话占用驱逐。
        ScenePlayer sessionOccupant = pending.hostedPlacement() ? null : playersBySession.get(key);
        if (sessionOccupant != null && sessionOccupant != previous) {
            removePlayer(sessionOccupant, true);
            locations.loggedOut(sessionOccupant);
        }

        int savedConfigId = data.sceneConfigId();
        Vec3 savedPosition = data.position();
        int level = data.level();   // 原样带着、原样存回；玩法读 PlayerLevels.effective
        if (level < 0 || level > PlayerLevels.MAX_LEVEL) {
            log.warn("[PlayerLoad] metric=level_above_cap player_id={} stored_level={} cap={}; stored level carried as-is, capped level is effective",
                    Long.toUnsignedString(playerId), Integer.toUnsignedString(level), PlayerLevels.MAX_LEVEL);
        }
        PlayerState state = data.state();
        String appearanceId = data.appearanceId();
        String name = data.name();
        long renamedMs = data.renamedMs();
        long afkPassExpiresAt = data.afkPassExpiresAt();
        long afkPassLastReqId = data.afkPassLastReqId();
        List<Integer> skills = tables.initialSkills(data.classId());
        boolean carriesPrevious = false;
        if (previous != null) {
            // 本节点上还挂着这个玩家的旧实例，而库里的归属已经被这次进场夺走——只会发生在旧实例失去归属之后
            // （续约失败、租约过期被强制夺权，续约检测还没来得及移除它）。它的 epoch 已过期，写回只会被围栏拒绝，所以不写。
            // 旧实例挂在别的会话上时，告诉 gate 把那个会话踢掉，不让它悬空（请求转到 scene 后找不到玩家、收不到任何提示）。
            if (previous.ownerEpoch() == epoch
                    || previous.lastPersisted() != null && sameContent(previous.lastPersisted(), data.asPersisted())) {
                // 同一 epoch 的重复进场（旧实例仍持有归属，不可能有别的写者），或库里仍是旧实例最近一次确认写进去的样子
                // （期间没有别的节点写过）：旧实例的内存只会更新，沿用它（含形象、改名冷却、月卡标量列，防顶号丢状态）。
                savedConfigId = previous.scene().configId();
                savedPosition = previous.position();
                level = previous.level();
                state = previous.persistentState();
                appearanceId = previous.appearanceId();
                name = previous.name();
                renamedMs = previous.renamedMs();
                afkPassExpiresAt = previous.afkPassExpiresAt();
                afkPassLastReqId = previous.toSave().afkPassLastReqId();
                carriesPrevious = true;
                // 持久技能已包含在 previous.persistentState()；只补本职业种子。
            } else {
                // 期间别的节点夺过归属并写过库（或旧实例上次存盘结局不明）：库里那份才是权威，沿用旧内存会把别人已落库的改动
                // （含资产通道已回报 durable 的结局）整个盖掉。旧实例没落库的改动随之作废，与宕机丢失同等。
                log.warn("接管旧实例时库里的数据已不是它最近一次落库的样子，以库为准 player={} 旧epoch={} 新epoch={}",
                        playerId, previous.ownerEpoch(), epoch);
            }
            // 沿用旧内存时，它还没落库的改动由新实例接着存，对应的审计记录也留给新实例
            removePlayer(previous, false, carriesPrevious, false);
            if (previous.session() != null && !previous.session().equals(key)) {
                kick(previous, KICKED_BY_ANOTHER, "被新的进场接管（旧实例已失去归属）");
            }
        }
        if (!carriesPrevious) {
            discardAudit(playerId);
        }

        // 让出时就站在这里的不重新落位：网格投影会动末位小数，旁人就得换一次人
        boolean backInPlace = left != null && left.actor().scene() == scene && savedConfigId == scene.configId()
                && left.actor().position().equals(savedPosition);
        Vec3 enterAt = backInPlace ? savedPosition : resolveEnterPosition(scene.configId(), savedConfigId, savedPosition);
        ScenePlayer player = new ScenePlayer(playerId, actorEntity, pending.hostedPlacement() ? null : key, epoch, data.classId(),
                data.gender(), data.appearanceId(), level, skills, enterAt, state, clock.nanoTime(), tables.classSkills());
        if (!java.util.Objects.equals(appearanceId, data.appearanceId())) {
            player.setPermanentAppearanceId(appearanceId);
        }
        player.setName(name);
        player.setRenamedMs(renamedMs);
        player.restoreAfkPass(afkPassExpiresAt, afkPassLastReqId);
        player.setMinorPlayDeadlineMs(pending.minorPlayDeadlineMs());
        player.setLoginGeneration(pending.loginGeneration());
        if (pending.admission() != null) player.bindAdmission(pending.admission(), pending.account());
        if (previous != null && previous.ownerEpoch() == epoch) {
            player.continueLocationSeq(previous.locationSeq());
            // 顶号/同 epoch 进场会重建实例；旧快照的 SQL 仍在途，必须把唯一写槽交给新实例。
            // 否则新实例可先提交更新账本，随后被旧快照在同一 epoch 内覆盖。
            player.setProgressSaveInFlight(previous.progressSaveInFlight());
        }
        try {
            playerInitializer.initialize(player);
        } catch (RuntimeException e) {
            log.error("玩家状态初始化失败 player={}", playerId, e);
            failEnter(pending, "玩家状态初始化失败");
            return;
        }
        if (reviveOnEnter != null) {
            revive(reviveOnEnter, "在途进场到达 player=" + Long.toUnsignedString(playerId));
            publishInstances();
            instances.directoryChanged().run();
        }
        // 脏比对基准是库里此刻的样子（不是刚建出来的内存状态）：接管旧实例、出生点改派等与库不同的情形，第一次到期就会写。
        player.markPersisted(data.asPersisted());
        playersById.put(playerId, player);
        if (!pending.hostedPlacement()) {
            playersBySession.put(key, player);
        }
        playersByEntity.put(player.entity(), player);
        enterScene(player, scene, departed.remove(playerId));
        if (!pending.hostedPlacement()) {
            sink.enterResult(key.linkId(), key.sessionId(), playerId, epoch, 0);
        }
        locations.entered(player);
        if (!pending.hostedPlacement()) {
            // 有客户端进来，离线托管就结束了：收获简报还开着就在这里封，不看本节点有没有保留可接（托管中节点停了、归属被接管的都没有）。
            // 不封的话它永远不弹，还会并进下一次托管（主仓 player-connection-lost-hold.md §4.1）
            com.game.scene.afkpass.AfkPassService.onHostingEnded(
                    this, player, Math.floorDiv(clock.epochMillis(), 1000L), true);
        }
        if (transfer || pending.hostedPlacement()) {
            // 交出进场 / 托管落点：不是新登录，不拍 LOGIN 快照，立即单独续约一次把归属余量拉回来
            if (transfer) {
                metrics.transferEnter(TransferEnter.OK);
            }
            crossNode.renewSoon().accept(new OwnedPlayer(playerId, epoch));
        } else {
            // 用内存状态拍（接管旧实例时库里那份是旧的）
            snapshots.capture(player.toSave(), PlayerSnapshots.Cause.LOGIN);
        }
        log.info("玩家进场 player={} session={} scene_id={} entity={} epoch={} 接管旧实例={} 交出进场={} 托管落点={}", playerId, key,
                Long.toUnsignedString(scene.sceneId()), player.entity(), player.ownerEpoch(), previous != null, transfer,
                pending.hostedPlacement());
        if (pending.hostedPlacement()) {
            // 托管落点入场：直接重建断线保留并重新确认月卡，确认有效即开启跟随并维持心跳/归位信息
            enterConnectionLostHold(player, pending.lostSessionForHosted(), false);
        }
        // 进场（登录 / 重连 / 顶号 / 交出进场）之后查组队跟随：异步读，结果回到逻辑线程（team-spec §6.10）
        if (afkPassService != null) {
            afkPassService.onPlayerLoaded(player);
        }
        syncAccountStage1Tradable(player, clock.epochMillis());
        teamFollow.onEnteredScene(this, player);
        // 进场恢复（scene-battle-spec §7.8）：组队跟随之后（同基线组队 3.5 步在战斗 6 步之前）；同 epoch 接替旧实例时沿用它的冻结
        battle.onEntered(this, player, previous != null && previous.ownerEpoch() == epoch ? previous : null);
        // 6.5 起步首宠一次性发放（core-gameplay-loop.md §3）：在战斗进场恢复之后、收件箱拉取之前执行
        if (playersById.get(playerId) == player) {
            onEnteredPostBattle.accept(player);
        }
        // 收件箱落地拉取（mmorpg 设计 §7.3 第 1 条）：战斗进场恢复之后；同 epoch 接替旧实例时沿用它的运行时（不算新落地）
        inbox.onEntered(this, player, previous != null && previous.ownerEpoch() == epoch ? previous : null);
        wakeAssetsOnEntered.accept(player);
        if (auditOutboxBuffer != null && auditOutboxBuffer.hasPending(playerId)) {
            // 进场快照随存档提交：玩法数据没变也立刻存一笔，不等周期存盘
            requestKeyProgressSave(player);
        }
    }

    /** 两份写回内容相同（不比 owner_epoch：库里的 epoch 已被这次进场夺权改掉）。 */
    private static boolean sameContent(PlayerSave a, PlayerSave b) {
        return a.level() == b.level() && a.sceneConfigId() == b.sceneConfigId() && a.position().equals(b.position())
                && java.util.Objects.equals(a.appearanceId(), b.appearanceId())
                && a.state().equals(b.state())
                && a.afkPassExpiresAt() == b.afkPassExpiresAt()
                && a.afkPassLastReqId() == b.afkPassLastReqId();
    }

    /**
     * 进场落位：存档坐标属于同一场景配置、在世界范围内并通过该地图的导航
     * （{@link MovementRules#insideWorld}，旧版本可能写进过极端坐标）且不是 (0,0,0) 就沿用；
     * 换地图、新号或坐标无效一律落到目标场景出生点。
     */
    private Vec3 resolveEnterPosition(int targetConfigId, int savedConfigId, Vec3 saved) {
        SceneNavigation navigation = tables.navigation(targetConfigId);
        if (savedConfigId == targetConfigId && MovementRules.insideWorld(saved) && !saved.isOrigin()
                && navigation.isWalkable(saved)) {
            return navigation.trace(saved, saved).position();
        }
        return tables.spawnPoint(targetConfigId);
    }

    /**
     * 放进场景并当场发进场下行。基线进场落位会置 Transform 脏位、之后发一条不带 entity_id 的 66；
     * 这里不置：21 / 47 已经带了位置，那条 66 对客户端没有新信息（scene 契约文档 §7.4「可以不发」）。
     *
     * @param left 他几秒前从本节点让出归属时留下的画面，没有为 null。回到原处、样子没变，接着看得见他的人什么也不收；
     *             别的还显示着旧画面的人先收 51
     */
    private void enterScene(ScenePlayer player, Scene scene, Departed left) {
        player.setScene(scene);
        player.markActive(frame);
        ActorCreateS2C self = player.toActorCreate();
        boolean unchanged = left != null && left.actor().scene() == scene && left.picture().equals(self);
        ViewIndex.Entered entered = unchanged ? scene.add(player, left.watchers()) : scene.add(player);
        noteOccupancy(scene);
        publishPopulation(scene.configId());
        metrics.aoiEntered(entered.seen().size() + entered.seers().size());
        emitViewChanges(entered.displaced());
        List<ScenePlayer> newSeers = new ArrayList<>(entered.seers());
        if (left != null) {
            if (unchanged) {
                newSeers.removeAll(left.watchers());
                left.watchers().removeAll(entered.seers());
            }
            broadcast(left.watchers(), destroyMessage(left.actor()));
        }
        // 66 的新观察者补发保持原样；客户端可见初态另由 21 / 47 的朝向与 135 的速度提供。
        for (ScenePlayer seen : entered.seen()) {
            seen.markFullStateForNewWatcher();
        }
        if (!newSeers.isEmpty()) {
            player.markFullStateForNewWatcher();
        }

        sendTo(player, push(ids.notifyEnterScene(), EnterSceneS2C.newBuilder().setSceneInfo(scene.info()).build()));
        resendSelfStateFlagsAfterEntry(player);
        sendTo(player, push(ids.notifyActorCreate(), self));
        if (!entered.seen().isEmpty()) {
            sendTo(player, push(ids.notifyActorListCreate(), actorList(entered.seen())));
            catchUpMoves(player, entered.seen());
        }
        broadcast(newSeers, push(ids.notifyActorCreate(), self));
    }

    /** 离开所在场景，返回看得见他的人（51 的收件人）。他自己的客户端也不再显示这里的任何人。 */
    private List<ScenePlayer> leaveScene(ScenePlayer player) {
        Scene scene = player.scene();
        List<ScenePlayer> watchers = scene.remove(player);
        departed.values().forEach(left -> left.watchers().remove(player));
        noteOccupancy(scene);
        publishPopulation(scene.configId());
        metrics.aoiLeft(watchers.size());
        return watchers;
    }

    /**
     * 进场 / 同节点换场景落地后补推主角状态互斥位图：客户端收到 {@code EnterSceneS2C} 已将本地位清零，
     * 此处重置推送基线并在存在非零状态（且未冻结）时立刻单播一次；首次进场全 0 时不发多余包。
     */
    private void resendSelfStateFlagsAfterEntry(ScenePlayer player) {
        player.skillState().resetSyncedStateBaseline();
        syncSelfStateFlagsIfChanged(player);
    }

    /**
     * 主角的行为 / 战斗异常状态位图比上次推送变了，就单播一次给本人。冻结中不推，基线也不动：玩家可能已在新节点进场（客户端序号归零），
     * 迟到的一条会让它丢掉新节点随后的推送；攒下的变化由 {@link #unfreezeInPlace} 补，换到新节点的由进场重推。
     */
    public void syncSelfStateFlagsIfChanged(ScenePlayer player) {
        if (player.frozen()) {
            return;
        }
        var skillState = player.skillState();
        long seq = skillState.nextStateSyncSeqIfChanged();
        if (seq == 0L) {
            return;
        }
        sendTo(player, push(ids.notifySelfActorStateFlags(), SelfActorStateFlagsS2C.newBuilder()
                .setActionStateMask(skillState.actionStateMask())
                .setCombatStateMask(skillState.combatStateMask())
                .setStateSeq(seq)
                .build()));
    }

    /**
     * 进场失败只回 {@code PlayerEnterResult{tip=3023}}（回显 epoch），客户端看到的 23 {@code TipInfoMessage{3023}} 由 gate 发
     * （game-api node_link.proto 约定「失败时 gate 解绑会话上的场景与玩家并把 tip 发给客户端」）。scene 再直推一条 23
     * 会让客户端收到两次同一提示。同时释放这次进场夺得的归属（带围栏：它已被更新的夺权取代时什么也不做），
     * 客户端重试进游戏不必等租约过期。交出进场（{@code transfer}）同样处理：gate 据结果推 23 后断开（不回大厅），释放的是交出铸出的 E+1。
     */
    private void failEnter(SessionKey key, long playerId, long epoch, boolean transfer, boolean hostedPlacement, String reason) {
        log.warn("进场失败 player={} session={} epoch={} 交出进场={} 托管落点={} 原因={}",
                playerId, key, epoch, transfer, hostedPlacement, reason);
        if (transfer) {
            metrics.transferEnter(TransferEnter.FAILED);
        }
        if (!hostedPlacement) {
            sink.enterResult(key.linkId(), key.sessionId(), playerId, epoch, ENTER_FAILED);
        } else if (transfer) {
            // 源节点已经不管他了，没有客户端会来重试
            hostedPlacements.recheckSoon(playerId);
        }
        // 原件尚未构造成功的生产请求只有拒绝权，不能凭裸E终结其它准入。
        if (admissions == null) releaseClaim(playerId, epoch);
    }

    private void failEnter(PendingEnter pending, String reason) {
        failEnter(pending.session(), pending.playerId(), pending.ownerEpoch(), pending.transfer(), pending.hostedPlacement(), reason);
        if (pending.admission() != null) releaseClaim(pending);
    }

    private void releaseClaim(PendingEnter pending) {
        if (pending.admission() == null) { releaseClaim(pending.playerId(), pending.ownerEpoch()); return; }
        ScenePlayer active = playersById.get(pending.playerId());
        FinalKey key = new FinalKey(pending.playerId(), pending.ownerEpoch());
        if (finalizing.containsKey(key) || tradeDrains.containsKey(key)
                || active != null && active.ownerEpoch() == pending.ownerEpoch()) return;
        repository.release(pending.admission(), pending.account());
    }

    private void releaseClaim(long playerId, long epoch) {
        ScenePlayer active=playersById.get(playerId);
        if(finalizing.containsKey(new FinalKey(playerId,epoch)) || tradeDrains.containsKey(new FinalKey(playerId,epoch))
                || active!=null && active.ownerEpoch()==epoch) return;
        if (playerId != 0 && epoch != 0) {
            repository.release(playerId, epoch);
        }
    }

    // ------------------------------------------------------------------ 换场景（本节点内）

    /**
     * 离开当前场景（看得见它的人收到 51）再进入目标场景（79 / 21 / 47 / 21）。换地图落到出生点，同图换线保留坐标。
     * 换场景时停下（速度清零）并把位移校验的锚点移到落点：新场景里的人从 21 看到的是静止的它，客户端的下一条移动上行
     * 会重新带上速度。换完同步调组队跟随钩子（{@link TeamFollow}；被跟随换场景也调，它已与队长同场景，不会循环）。
     * 冻结中（交出在途）的玩家不换（调用方都已挡掉：63 回 3014、排空改派与组队跟随跳过；这里是纵深防御，记 ERROR）。
     */
    public void switchScene(ScenePlayer player, Scene target) {
        Scene from = player.scene();
        if (from == target) {
            return;
        }
        if (player.frozen()) {
            log.error("冻结中的玩家不能换场景（调用方漏了冻结闸），忽略 player={} {} -> {}", Long.toUnsignedString(player.playerId()),
                    Long.toUnsignedString(from.sceneId()), Long.toUnsignedString(target.sceneId()));
            return;
        }
        PlayerSwitch previousSwitch = player.switching();
        broadcast(leaveScene(player), destroyMessage(player));
        Vec3 at = target.configId() != from.configId() ? tables.spawnPoint(target.configId()) : player.position();
        if (tables.navigation(target.configId()) != SceneNavigation.NONE) {
            at = resolveEnterPosition(target.configId(), from.configId(), player.position());
        }
        player.setPosition(at);
        player.stopMotion();
        player.moveGuard().reset(at, clock.nanoTime());
        player.clearMoveBroadcast();
        voidTeleportSettle(player);
        enterScene(player, target, null);
        if (previousSwitch != null && previousSwitch.purpose() == PlayerSwitch.Purpose.MIRROR_CREATE
                && player.switching() == previousSwitch) {
            // 权威落点已提交：旧镜像取号永久作废，后来回到源频道也不能复活；普通换图槽由各自的完成路径收口。
            player.setSwitching(null);
        }
        locations.entered(player);
        log.info("玩家换场景 player={} {} -> {}", Long.toUnsignedString(player.playerId()),
                Long.toUnsignedString(from.sceneId()), Long.toUnsignedString(target.sceneId()));
        teamFollow.onEnteredScene(this, player);
    }

    // ------------------------------------------------------------------ 跨节点换图（批次 5.2，scene-handoff-spec §5.5）

    /**
     * 换图「在途」判定（基线 IsSceneChangeBusy）：226 的在队检查中（PRECHECK，批次 5.4）、选目标中 / 镜像取号中（RESOLVING，批次 5.3 D4）
     * 或冻结中（FREEZING）为 true。PRECHECK / RESOLVING 槽过了期限（结果回调丢了，正常不会）就<b>当场作废</b>（有副作用：清掉这个槽）、不再挡，
     * 迟到的结果按过期丢弃（{@code player.switching() != sw}）。作废的是 226 的槽时，作废方<b>先给出这次传送的结论再清槽</b>
     * （{@link #concludeExpiredTravel}）：PRECHECK 经槽上的延迟应答回 3027（zone-travel-spec TF17，226 的应答因此一定在在队检查上限 + 1 s 内到）；
     * RESOLVING（{@code {0}} 已回、客户端在「已受理」窗口里）推 23 {3027}（§4.4：受理之后一定有 124 或失败 tip）。之后迟到的结果不会二次应答 / 推送。
     * 63 的 RESOLVING 照 5.2 只清槽（玩家在原地游玩，应答 {@code {0}} 之后没有等待中的结论）。逻辑线程上调用。
     *
     * <p>四个调用方：63 的处理器（在途回 3014）；226 的处理器（在途回 13000 / 3014）；回合制战斗的备战闸（在途回 1006，scene-battle-spec §7.5
     * 第 1.3 步 / D4）；组队跟随的守卫（在途不跟随，{@code TeamFollowService.followLeader}）。后两个必须经这里而不是直接看
     * {@link ScenePlayer#switchPhase()}：后者不做过期判定，回调万一丢了，这名玩家的备战 / 跟随会一直被挡到他再发一次 63 或重登
     * （审计 GAT-14；D4 只允许 ≤ 选目标兜底超时的竞态）。槽在这里清掉之后，迟到的选目标结果不会在战斗冻结挂上之后再进交出。
     */
    public boolean switchInFlight(ScenePlayer player) {
        PlayerSwitch sw = player.switching();
        if (sw == null) {
            return false;
        }
        if (sw.phase() != SwitchPhase.FREEZING && clock.nanoTime() - sw.deadlineNanos() >= 0) {
            log.warn("在队检查 / 选目标 / 取号的结果过了期限还没回来，作废这次在途 player={} token={} 用途={} 阶段={}",
                    Long.toUnsignedString(player.playerId()), sw.token(), sw.reason(), sw.phase());
            if (sw.reason() == SwitchReason.TRAVEL) {
                concludeExpiredTravel(player, sw);
            }
            player.setSwitching(null);
            if (sw.reason() == SwitchReason.EVACUATE) {
                evacuationsInFlight.remove(player, sw);
                evacuationRetries.failed(player, clock.nanoTime(), crossNode.evacuation());
            }
            return false;
        }
        return true;
    }

    /** 还在世界里的玩家是不是正在离开本节点、因为谁（{@link #departure}）。 */
    public enum Departure {
        STAYING,
        /** 客户端已经走了，实例只等交出结局出来就移除。 */
        CLIENT_GONE,
        /** 客户端还在，是服务器在搬他（排空改派），或他正从别处重新进游戏。 */
        SERVER_MOVING
    }

    /** 备战用（主仓 turn-based-battle-server.md §23.5）。玩家自己发起的换图算 STAYING，由 {@link #switchInFlight} 判。 */
    public Departure departure(ScenePlayer player) {
        if (!switchInFlight(player)) {
            return Departure.STAYING;
        }
        PlayerSwitch sw = player.switching();
        return switch (sw.pendingAbort()) {
            case LEAVE -> Departure.CLIENT_GONE;
            case TAKEOVER -> Departure.SERVER_MOVING;
            case NONE -> sw.reason() != SwitchReason.EVACUATE ? Departure.STAYING
                    : player.session() == null ? Departure.CLIENT_GONE : Departure.SERVER_MOVING;
        };
    }

    /**
     * 作废过期的 226 槽之前给出这次传送的结论（{@link #switchInFlight} 调，槽还挂着）。PRECHECK：经延迟应答回 3027、计
     * {@code travel_requests{team_read_error}}（TF17）。RESOLVING：{@code {0}} 已回，客户端在「已受理」窗口里等 124 或失败 tip——
     * 同选目标超时（TF4）推 23 {3027}、计 {@code travel_resolves{error}}，不让旅客在 75 s 的客户端预算里干等（§4.4）。两种都把槽记成
     * {@link PlayerSwitch#expired}：迟到的结果按引用比对丢弃，不再应答、推送或计数。实例已不在世界里（调用方都是世界里的玩家，纵深防御）的
     * RESOLVING 槽不推不计，迟到的结果照常计 stale。
     */
    private void concludeExpiredTravel(ScenePlayer player, PlayerSwitch sw) {
        if (sw.phase() == SwitchPhase.PRECHECK) {
            sw.expire();
            if (sw.deferred().reply(travelResponse(TRAVEL_FAILED))) {
                metrics.travelRequest(TravelRequest.TEAM_READ_ERROR);
            }
            return;
        }
        if (playersById.get(player.playerId()) != player) {
            return;
        }
        sw.expire();
        metrics.travelResolve(TravelResolve.ERROR);
        pushTip(player, TRAVEL_FAILED);
    }

    /**
     * 63 的远端去向已受理（应答 {@code {0}} 已回）：进 RESOLVING，请 scene-manager 选目标。不冻结——玩家照常游玩，
     * 离场 / 断链 / 接管 / 失去归属照现有逻辑处理；结果回来时实例已不在或换图已作废就丢弃（计 stale）。
     */
    void beginRemoteSwitch(ScenePlayer player, long wantSceneId, int wantConfigId) {
        beginRemoteSwitch(player, wantSceneId, wantConfigId, false);
    }

    void beginRemoteSwitch(ScenePlayer player, long wantSceneId, int wantConfigId, boolean clientChannelPick) {
        if (!crossNode.enabled()) {
            throw new IllegalStateException("跨节点换图没装配，不该解析出远端去向");
        }
        if (player.inBattle()) {
            // handoff-spec :106「begin 拒绝战斗中的玩家」（scene-battle-spec §7.13）：63 已先回 3023，走到这里是调用方漏了战斗闸
            metrics.switchResolve(SwitchResolve.IN_BATTLE);
            log.error("回合制战斗中的玩家不能发起跨节点换图（调用方漏了战斗闸），忽略 player={} battle={}",
                    Long.toUnsignedString(player.playerId()), player.battle().freeze());
            return;
        }
        long token = ++switchTokens;
        PlayerSwitch sw = new PlayerSwitch(token, wantSceneId, wantConfigId,
                clock.nanoTime() + crossNode.resolveTimeout().toNanos() + RESOLVE_SLOT_GRACE_NANOS);
        sw.clientChannelPick(clientChannelPick);
        player.setSwitching(sw);
        Scene source = player.scene();
        log.info("跨节点换图：请 scene-manager 选目标 player={} token={} 当前 scene_id={} 指定 scene_id={} scene_config_id={}",
                Long.toUnsignedString(player.playerId()), token, Long.toUnsignedString(player.scene().sceneId()),
                Long.toUnsignedString(wantSceneId), wantConfigId);
        crossNode.targets().select(player.playerId(), source.sceneId(), new RemoteSwitchTargets.Request(
                        wantSceneId, wantConfigId, 0, nodeEvacuating(), SwitchReason.PLAYER, clientChannelPick),
                selection -> onSwitchTargetSelected(player, source, sw, selection));
    }

    /** 选目标的结果（逻辑线程）。先核对实例与令牌（§5.5 第 4 步），再按结果分派。 */
    private void onSwitchTargetSelected(ScenePlayer player, Scene source, PlayerSwitch sw, Selection selection) {
        if (playersById.get(player.playerId()) != player || player.switching() != sw
                || sw.phase() != SwitchPhase.RESOLVING) {
            if (sw.reason() == SwitchReason.EVACUATE) evacuationsInFlight.remove(player, sw);
            metrics.switchResolve(SwitchResolve.STALE);
            log.debug("选目标的结果回来时实例已离开 / 已重新进场 / 换图已作废，丢弃 player={} token={}",
                    Long.toUnsignedString(player.playerId()), sw.token());
            return;
        }
        if (sw.reason() == SwitchReason.EVACUATE && (player.scene() != source || !source.draining())) {
            player.setSwitching(null);
            evacuationsInFlight.remove(player, sw);
            evacuationRetries.forget(player);
            metrics.switchResolve(SwitchResolve.STALE);
            return;
        }
        if (sw.clientChannelPick() && player.scene() != source) {
            player.setSwitching(null);
            metrics.switchResolve(SwitchResolve.STALE);
            pushTip(player, ENTER_FAILED);
            return;
        }
        switch (selection) {
            case Selection.Failed failed -> {
                player.setSwitching(null);
                metrics.switchResolve(SwitchResolve.ERROR);
                log.warn("选目标调用失败，留在原地 player={} token={}: {}", Long.toUnsignedString(player.playerId()),
                        sw.token(), failed.reason());
                if (sw.reason() == SwitchReason.EVACUATE) {
                    evacuationsInFlight.remove(player, sw);
                    retryEvacuationOrUseLocalFallback(player);
                } else pushSwitchFailure(player, sw, ENTER_SERVER_BUSY);
            }
            case Selection.Refused refused -> {
                player.setSwitching(null);
                metrics.switchResolve(SwitchResolve.REJECTED);
                // 玩家预检拒绝只记低基数结果，不把正常冷却 / 满员当作告警。
                if (!sw.clientChannelPick()) log.info("scene-manager 拒绝换图目标，留在原地 player={} token={} tip={}",
                        Long.toUnsignedString(player.playerId()), sw.token(), refused.tipId());
                if (sw.reason() == SwitchReason.EVACUATE) {
                    evacuationsInFlight.remove(player, sw);
                    retryEvacuationOrUseLocalFallback(player);
                } else pushSwitchFailure(player, sw, switchRefusedTip(refused.tipId()));
            }
            case Selection.Chosen chosen -> onSwitchTargetChosen(player, sw, chosen);
        }
        if (sw.reason() == SwitchReason.EVACUATE) resumeEvacuations();
    }

    /**
     * scene-manager 拒绝换图时推给玩家的 tip（主仓 SceneChangeRejectionTip，world-channel-switch.md §3.3）：主动选线的三种拒绝原样给，
     * 玩家看得到是线不可用、满了还是冷却中；其余他做不了什么，统一 3023。多给一个码要同批改客户端，否则它会等满 75 秒。
     */
    private static int switchRefusedTip(int tipId) {
        return switch (tipId) {
            case SceneErrorTip.scene_error.kSceneChannelUnavailable_VALUE,
                 SceneErrorTip.scene_error.kEnterSceneSceneFull_VALUE,
                 SceneErrorTip.scene_error.kSceneChannelSwitchCooldown_VALUE -> tipId;
            default -> ENTER_FAILED;
        };
    }

    private void onSwitchTargetChosen(ScenePlayer player, PlayerSwitch sw, Selection.Chosen chosen) {
        if (sw.reason() == SwitchReason.EVACUATE && (chosen.sceneNodeId() == 0 || chosen.sceneId() == 0
                || chosen.sceneNodeId() == crossNode.localNodeId() || scenes.containsKey(chosen.sceneId()))) {
            player.setSwitching(null);
            evacuationsInFlight.remove(player, sw);
            metrics.switchResolve(SwitchResolve.REJECTED);
            retryEvacuationOrUseLocalFallback(player);
            return;
        }
        sw.channelCooldownSeconds(sw.reason() == SwitchReason.PLAYER ? chosen.switchCooldownSeconds() : 0);
        if (chosen.sceneNodeId() == 0 || chosen.sceneId() == 0) {
            player.setSwitching(null);
            metrics.switchResolve(SwitchResolve.ERROR);
            log.error("scene-manager 的选目标应答残缺（节点号或场景号为 0），留在原地 player={} 应答={}",
                    Long.toUnsignedString(player.playerId()), chosen);
            pushSwitchFailure(player, sw, ENTER_SERVER_BUSY);
            return;
        }
        Scene local = scenes.get(chosen.sceneId());
        if (local != null) {
            // 结果在本节点：目录过时（63 时还不在 / 已在排空），或只带地图时选中本节点另一个频道
            if (local == player.scene()) {
                player.setSwitching(null);
                metrics.switchResolve(SwitchResolve.SAME);
                return;
            }
            if (local.draining()) {
                player.setSwitching(null);
                metrics.switchResolve(SwitchResolve.REJECTED);
                log.info("选中的本节点场景在排空，留在原地 player={} scene_id={}", Long.toUnsignedString(player.playerId()),
                        Long.toUnsignedString(local.sceneId()));
                pushSwitchFailure(player, sw, ENTER_FAILED);
                return;
            }
            metrics.switchResolve(SwitchResolve.LOCAL);
            if (sw.channelCooldownSeconds() == 0 || !local.isWorldChannel()) player.setSwitching(null);
            switchScene(player, local);
            if (player.scene() == local && sw.channelCooldownSeconds() != 0 && local.isWorldChannel()) {
                long deadline = clock.nanoTime() + Duration.ofSeconds(4).toNanos();
                sw.startChannelCooldown(deadline);
                ChannelCooldownWrite pending = new ChannelCooldownWrite(sw.token(), deadline);
                channelCooldownWrites.put(player.playerId(), pending);
                crossNode.channels().switched(player.playerId(), sw.channelCooldownSeconds(), () -> {
                    channelCooldownWrites.remove(player.playerId(), pending);
                    if (playerById(player.playerId()) == player && player.switching() == sw) {
                        player.setSwitching(null);
                        teamFollow.onRefresh(this, player, true);
                    }
                });
            }
            return;
        }
        if (chosen.sceneNodeId() == crossNode.localNodeId()) {
            // 指向本节点却不在本节点：目录过时（场景已销毁）。绝不交给自己（同一实例不能换 epoch）
            player.setSwitching(null);
            metrics.switchResolve(SwitchResolve.REJECTED);
            log.warn("选目标指向本节点上已不存在的场景，留在原地 player={} scene_id={}",
                    Long.toUnsignedString(player.playerId()), Long.toUnsignedString(chosen.sceneId()));
            pushSwitchFailure(player, sw, ENTER_FAILED);
            return;
        }
        // 选目标期间迟到的战斗确认只阻止跨节点交出；同节点换场保持既有语义，战斗冻结随人走。
        if (player.inBattle()) {
            player.setSwitching(null);
            metrics.switchResolve(SwitchResolve.IN_BATTLE);
            if (sw.reason() == SwitchReason.EVACUATE) {
                evacuationsInFlight.remove(player, sw);
                evacuationRetries.failed(player, clock.nanoTime(), crossNode.evacuation());
            } else pushSwitchFailure(player, sw, ENTER_FAILED);
            return;
        }
        metrics.switchResolve(SwitchResolve.REMOTE);
        freeze(player, sw, chosen);
    }

    /** 换图没成的提示；服务器自己发起的（组队跟随、托管回主城）不打扰玩家，日志已经记了。 */
    private void pushSwitchFailure(ScenePlayer player, PlayerSwitch sw, int tipId) {
        if (!sw.silentOnFailure()) {
            pushTip(player, tipId);
        }
    }

    /**
     * 冻结并提交交出（§5.5「目标在别的节点」）：停下（旁人收到「停了」的 66，服务器不再外推）→ 拍冻结快照 → FREEZING →
     * {@link PlayerRepository#handOff}。冻结前已在途的在线存盘不等：它与交出都带 (E, 未释放) 围栏，谁先提交都安全。
     */
    private void freeze(ScenePlayer player, PlayerSwitch sw, Selection.Chosen target) {
        PlayerSave snapshot = haltForFreeze(player);
        sw.freeze(target.sceneNodeId(), target.sceneId(), target.sceneConfigId(), snapshot, clock.nanoTime());
        transfersInFlight++;
        metrics.transfersInFlight(transfersInFlight);
        log.info("跨节点换图：冻结并提交交出 player={} token={} epoch={} → node={} scene_id={} scene_config_id={}",
                Long.toUnsignedString(player.playerId()), sw.token(), player.ownerEpoch(), target.sceneNodeId(),
                Long.toUnsignedString(target.sceneId()), target.sceneConfigId());
        repository.handOff(snapshot, auditFor(snapshot), HandOffMode.HOLD, outcome -> onHandOffDone(player, sw, outcome));
    }

    /** 冻结前停下（旁人当场收到零速 133，下一个同步帧仍收到 66）并拍冻结快照；跨节点换图与跨 zone 传送共用。 */
    private PlayerSave haltForFreeze(ScenePlayer player) {
        if (!player.velocity().isOrigin()) {
            haltMotion(player);
        }
        return player.toSave();
    }

    /** 交出的结局（逻辑线程）。 */
    private void onHandOffDone(ScenePlayer player, PlayerSwitch sw, HandOffOutcome outcome) {
        if (player.switching() != sw || sw.phase() != SwitchPhase.FREEZING) {
            log.error("交出结局到达时换图状态不符（同一次交出的结局回了两次？），忽略 player={} token={} 结局={}",
                    Long.toUnsignedString(player.playerId()), sw.token(), outcome);
            return;
        }
        if (sw.reason() == SwitchReason.EVACUATE && !(outcome instanceof HandOffOutcome.Failed)) evacuationStorageFailures = 0;
        switch (outcome) {
            case HandOffOutcome.HandedOff handedOff -> onHandedOff(player, sw, handedOff.newEpoch());
            case HandOffOutcome.LeaseTooShort ignored -> unfreezeInPlace(player, sw, TransferResult.LEASE_TOO_SHORT);
            case HandOffOutcome.Fenced ignored -> onTransferFenced(player, sw, TransferResult.FENCED);
            // 只在「交出并释放」（226，批次 5.4）出现：读到 ≥ E+2（多半已交出、随后被别的登录接管，§0.6 裁决 14）。
            // 后果与 Fenced 完全相同（移除、不写回、踢 2017）——它不是「本次已提交」的证据，不写待落点、不发重定向帧，只是另计一个结局
            case HandOffOutcome.Superseded ignored -> onTransferFenced(player, sw, TransferResult.SUPERSEDED);
            case HandOffOutcome.Failed failed -> {
                if (sw.reason() == SwitchReason.EVACUATE && ++evacuationStorageFailures >= 3) {
                    evacuationRetries.storageUncertain(clock.nanoTime(), crossNode.evacuation());
                    evacuationStorageFailures = 0;
                }
                // 结局不明（重试用尽 / 线程池拒绝）：加锁读探测，截止前给出确定结论；仍然冻结
                log.warn("交出结局不明，探测归属 player={} token={} epoch={} 尝试={}",
                        Long.toUnsignedString(player.playerId()), sw.token(), player.ownerEpoch(),
                        failed.attempts().leases().size());
                repository.probe(failed, probed -> onProbeDone(player, sw, probed));
            }
        }
        if (sw.reason() == SwitchReason.EVACUATE) resumeEvacuations();
    }

    /** 交出探测的结局（逻辑线程）。 */
    private void onProbeDone(ScenePlayer player, PlayerSwitch sw, ProbeOutcome outcome) {
        if (player.switching() != sw || sw.phase() != SwitchPhase.FREEZING) {
            log.error("交出探测结局到达时换图状态不符，忽略 player={} token={} 结局={}",
                    Long.toUnsignedString(player.playerId()), sw.token(), outcome);
            return;
        }
        if (sw.reason() == SwitchReason.EVACUATE && !(outcome instanceof ProbeOutcome.Lost)) evacuationStorageFailures = 0;
        switch (outcome) {
            case ProbeOutcome.NotCommitted ignored -> unfreezeInPlace(player, sw, TransferResult.ABORTED_IN_PLACE);
            case ProbeOutcome.HandedOff handedOff -> onHandedOff(player, sw, handedOff.newEpoch());
            // 同上：只在「交出并释放」出现，后果与失去归属相同
            case ProbeOutcome.Superseded ignored -> onTransferFenced(player, sw, TransferResult.SUPERSEDED);
            case ProbeOutcome.Lost ignored -> onTransferLost(player, sw);
        }
        if (sw.reason() == SwitchReason.EVACUATE) resumeEvacuations();
    }

    /**
     * 已交出（库里 E+1、冻结快照已落库；跨节点换图 E+1 未释放，跨 zone 传送 E+1 已释放）。冻结中没有别的事：移除实例（旁人 51，不写回、
     * 不拍 LOGOUT）→ 留墓碑 → 跨节点换图经同一条链路发 PlayerTransfer（{@link #sendTransfer}）；跨 zone 传送先写待落点、写完再发重定向帧
     * （{@link #sendRedirect}）。冻结中会话已离开 / 被请求让出 → 不发帧，照离开 / 接管收尾：跨节点换图释放 E+1（没人会拿它进场，释放安全）；
     * 跨 zone 传送什么都不释放（E+1 已在交出事务里释放，zone-travel-spec §5.5）。
     */
    private void onHandedOff(ScenePlayer player, PlayerSwitch sw, long newEpoch) {
        long playerId = player.playerId();
        long fromEpoch = player.ownerEpoch();
        if (newEpoch != fromEpoch + 1) {
            // 存储层保证 = E+1（同一行锁内读回）；对不上照样按库里的值走，只留 ERROR 待查
            log.error("交出后的 epoch 不是 E+1 player={} E={} 新={}", Long.toUnsignedString(playerId), fromEpoch, newEpoch);
        }
        if (sw.detached()) {
            // 实例已被停服 / 换角色 / 接替移出（那条路径已写回，必被围栏拒）：帧没发、也不会发。跨节点换图的新 epoch 只有本节点知道，释放它；
            // 跨 zone 传送的新 epoch 已释放，只计结局
            finishTransfer(player, sw, TransferResult.LEFT);
            releaseHandedOff(sw, playerId, newEpoch);
            log.info("交出已提交但实例已移出世界 player={} epoch {}→{} 用途={}", Long.toUnsignedString(playerId), fromEpoch, newEpoch,
                    sw.reason());
            return;
        }
        if (auditOutboxBuffer != null) {
            // 冻结前排着的审计记录已随交出事务落库，冻结期间不产生新的
            auditOutboxBuffer.committed(playerId, Long.MAX_VALUE);
        }
        if (!player.toSave().equals(sw.snapshot())) {
            // 冻结快照已经落库、内存却在冻结期间被改过：改动随实例移除而丢失。说明有入口漏了冻结闸（§5.9 事后检测），应恒为 0
            metrics.postFreezeMutation();
            log.error("冻结期间玩家状态被改过（漏掉的冻结闸），这部分改动随交出丢失 player={} token={}",
                    Long.toUnsignedString(playerId), sw.token());
        }
        switch (sw.pendingAbort()) {
            case LEAVE -> {
                finishTransfer(player, sw, TransferResult.LEFT);
                removePlayer(player, false);
                releaseHandedOff(sw, playerId, newEpoch);
                writeLeaveLocation(player, sw.leaveVoluntary());
                log.info("交出已提交但冻结中会话已离开，不发帧 player={} epoch {}→{} 主动={} 用途={}",
                        Long.toUnsignedString(playerId), fromEpoch, newEpoch, sw.leaveVoluntary(), sw.reason());
            }
            case TAKEOVER -> {
                finishTransfer(player, sw, TransferResult.TAKEN_OVER);
                endHosting(player);
                removePlayer(player, false);
                releaseHandedOff(sw, playerId, newEpoch);
                kick(player, KICKED_BY_ANOTHER, "冻结中数据归属被新的进游戏接管（交出已提交，不发帧）");
            }
            case NONE -> {
                if (sw.reason() == SwitchReason.TRAVEL) {
                    sendRedirect(player, sw, newEpoch);
                } else if (sw.channelCooldownSeconds() != 0 && !sw.channelCooldownStarted()) {
                    // SQL 已确认 E→E+1，目标节点尚未收到交接；写冷却结束后再按当前离开 / 接管状态收尾。
                    sw.startChannelCooldown(clock.nanoTime() + Duration.ofSeconds(4).toNanos());
                    // 在原 handOff/probe 回调返回前接过结算责任；停服须等冷却续接把 E+1 释放入队，才可关存储池。
                    var continuation = repository.retainTransferContinuation();
                    crossNode.channels().switched(playerId, sw.channelCooldownSeconds(), () -> {
                        try { onHandedOff(player, sw, newEpoch); }
                        finally { continuation.close(); }
                    }, () -> {
                        // 逻辑线程已停，绝不读写世界；交接帧尚未发，只有源节点知道 E+1，直接交出异步释放。
                        try { repository.release(playerId, newEpoch); }
                        finally { continuation.close(); }
                    });
                } else {
                    sendTransfer(player, sw, newEpoch);
                }
            }
        }
    }

    /**
     * 已交出、帧不发的收尾里释放新 epoch：只有跨节点换图（交出并保持）要释放；跨 zone 传送（交出并释放）的 E+1 在交出事务里已释放，
     * 再释放是空操作，按规格一律不调（zone-travel-spec §5.2「RELEASE 下任何路径都不再释放新 epoch」）。
     */
    private void releaseHandedOff(PlayerSwitch sw, long playerId, long newEpoch) {
        if (sw.reason() != SwitchReason.TRAVEL) {
            repository.release(playerId, newEpoch);
        }
    }

    public boolean hostsScene(long sceneId) {
        return scenes.containsKey(sceneId);
    }

    /**
     * 组队跟随去别的节点上队长所在的场景实例：和玩家自己换图一样请 scene-manager 选（它会查满员、排空并预占位置）。
     * 没成只记日志，下次检查再来。
     *
     * @return 已经在请 scene-manager 选
     */
    public boolean followLeaderTo(ScenePlayer player, long targetSceneId, int targetSceneConfigId) {
        if (playersById.get(player.playerId()) != player || targetSceneId == 0 || switchInFlight(player) || player.inBattle()
                || player.connectionLostHold() != null && !player.offlineHosted(clock.epochMillis()) || !crossNode.enabled()) {
            return false;
        }
        selectServerDrivenTarget(player, targetSceneId, targetSceneConfigId);
        return true;
    }

    /** 服务器替玩家发起的换图：与 63 走同一条链路，不占玩家的手动换线冷却，失败不提示。 */
    private void selectServerDrivenTarget(ScenePlayer player, long sceneId, int sceneConfigId) {
        Scene source = player.scene();
        PlayerSwitch sw = PlayerSwitch.teamFollow(++switchTokens, sceneId, sceneConfigId,
                clock.nanoTime() + crossNode.resolveTimeout().toNanos() + RESOLVE_SLOT_GRACE_NANOS);
        player.setSwitching(sw);
        crossNode.targets().select(player.playerId(), source.sceneId(),
                new RemoteSwitchTargets.Request(sceneId, sceneConfigId, 0, nodeEvacuating(), sw.reason(), false),
                selection -> onSwitchTargetSelected(player, source, sw, selection));
    }

    /**
     * 离线托管的角色已交出：没有 gate 可以改绑，直接请目标节点按新的一代收下他。没收下就在这里释放；没等到回话的不能释放，
     * 目标可能已经用上这一代了，等租约到期。两种都请归位对账早点来看他，本节点不重试。
     */
    private void placeHosted(ScenePlayer player, PlayerSwitch sw, long newEpoch) {
        long playerId = player.playerId();
        SessionKey lostSession = player.connectionLostHold().lostSession();
        player.setSwitching(null);
        removePlayer(player, false);
        finishTransfer(player, sw, TransferResult.HANDED_OFF);
        recordHosting(player, newEpoch);
        PlayerEnter enter = PlayerEnter.newBuilder()
                .setSessionId(lostSession == null ? 0 : lostSession.sessionId())
                .setPlayerId(playerId)
                .setSceneId(sw.targetSceneId())
                .setOwnerEpoch(newEpoch)
                .setTransfer(true)
                .setAccount(player.account())
                .setOwnerRevision(player.admission() == null ? 0 : player.admission().getOwnerRevision())
                .setLoginGeneration(player.loginGeneration())
                .setMinorPlayDeadlineMs(player.minorPlayDeadlineMs())
                .setHostedPlacement(true)
                .build();
        hostedPlacementsInFlight++;
        hostedPlacements.place(sw.targetNodeId(), enter, result -> {
            hostedPlacementsInFlight--;
            switch (result) {
                case ACCEPTED -> metrics.hostedRole(HostedRoleEvent.MOVED);
                case NOT_TAKEN -> {
                    metrics.hostedRole(HostedRoleEvent.MOVE_REFUSED);
                    repository.release(playerId, newEpoch);
                    locations.disconnected(player);
                    hostedPlacements.recheckSoon(playerId);
                }
                case UNKNOWN -> {
                    metrics.hostedRole(HostedRoleEvent.MOVE_UNKNOWN);
                    hostedPlacements.recheckSoon(playerId);
                }
            }
            log.info("Hosted role handed to another node player={} epoch {}->{} node={} scene_id={} result={}",
                    Long.toUnsignedString(playerId), player.ownerEpoch(), newEpoch, sw.targetNodeId(),
                    Long.toUnsignedString(sw.targetSceneId()), result);
        });
    }

    private void sendTransfer(ScenePlayer player, PlayerSwitch sw, long newEpoch) {
        long playerId = player.playerId();
        SessionKey session = player.session();
        if (session == null) {
            placeHosted(player, sw, newEpoch);
            return;
        }
        player.setSwitching(null);
        removePlayer(player, false);
        TransferTombstone tombstone = new TransferTombstone(session, newEpoch, player,
                clock.nanoTime() + crossNode.tombstoneTtl().toNanos());
        boolean written = sink.playerTransfer(session.linkId(), session.sessionId(), playerId, player.ownerEpoch(),
                newEpoch, sw.targetNodeId(), sw.targetSceneId(), () -> onTransferWriteFailed(tombstone));
        if (!written) {
            // 帧确定没写出：gate 不知道 E+1（它随链路断开关会话），由源节点释放；位置转重连租约（重连回到原场景，库里就是冻结快照）
            finishTransfer(player, sw, TransferResult.LINK_GONE);
            repository.release(playerId, newEpoch);
            locations.disconnected(player);
            log.warn("交出已提交但到 gate 的链路已断 / 不可写，释放新 epoch player={} epoch {}→{}",
                    Long.toUnsignedString(playerId), player.ownerEpoch(), newEpoch);
            return;
        }
        purgeExpiredTombstones();
        transferTombstones.put(session, tombstone);
        finishTransfer(player, sw, TransferResult.HANDED_OFF);
        log.info("跨节点换图：已交出并通知 gate 改绑 player={} token={} epoch {}→{} → node={} scene_id={}",
                Long.toUnsignedString(playerId), sw.token(), player.ownerEpoch(), newEpoch, sw.targetNodeId(),
                Long.toUnsignedString(sw.targetSceneId()));
    }

    /**
     * PlayerTransfer 交给链路之后异步写失败（链路在冲刷前关闭；逻辑线程）：gate 没收到改绑指令、不会发 PlayerEnter{E+1}，源节点释放 E+1；
     * 位置转重连租约（交叉的 leave 已按墓碑写过就不再写）。
     */
    private void onTransferWriteFailed(TransferTombstone tombstone) {
        transferTombstones.remove(tombstone.session(), tombstone);
        repository.release(tombstone.playerId(), tombstone.toEpoch());
        if (tombstone.markLocationWritten()) {
            locations.disconnected(tombstone.removed());
        }
        log.warn("PlayerTransfer 没写出去，释放新 epoch player={} epoch {}→{}", Long.toUnsignedString(tombstone.playerId()),
                tombstone.fromEpoch(), tombstone.toEpoch());
    }

    /** 交出没提交（剩余租约不足 / 探测确认没提交）：原地解冻。冻结中会话已离开 / 被请求让出的，照现有离开 / 接管流程写回并释放 E。 */
    private void unfreezeInPlace(ScenePlayer player, PlayerSwitch sw, TransferResult result) {
        finishTransfer(player, sw, result);
        if (sw.detached()) {
            return;
        }
        switch (sw.pendingAbort()) {
            case LEAVE -> {
                removePlayer(player, true);
                writeLeaveLocation(player, sw.leaveVoluntary());
                log.info("交出没提交，冻结中会话已离开，写回并释放 player={} 结局={}", Long.toUnsignedString(player.playerId()),
                        result);
            }
            case TAKEOVER -> {
                endHosting(player);
                removePlayer(player, true);
                kick(player, KICKED_BY_ANOTHER, "冻结中数据归属被新的进游戏接管（交出没提交，写回并释放）");
            }
            case NONE -> {
                log.info("交出没提交，原地解冻 player={} token={} 结局={} 用途={}", Long.toUnsignedString(player.playerId()),
                        sw.token(), result, sw.reason());
                syncSelfStateFlagsIfChanged(player); // 冻结期间变了的状态没推过（例如跟随，冻结后的下一步就被摘掉）
                // 跨 zone 传送推 3027（基线跨 zone 兜底码），跨节点换图推 3023；服务端跨节点跟随失败只记日志不推错提示
                if (sw.reason() == SwitchReason.EVACUATE) {
                    evacuationRetries.failed(player, clock.nanoTime(), crossNode.evacuation());
                } else if (!sw.silentOnFailure()) {
                    pushTip(player, sw.reason() == SwitchReason.TRAVEL ? TRAVEL_FAILED : ENTER_FAILED);
                }
                // 冻结期间到达的确认只续了锁、没挂冻结，到达的结算被延后，销账回来也没 forget 账本（scene-battle-spec §7.7、§7.10、§7.12）：
                // 原地解冻后重跑一次完整的进场恢复（第 1 步起，不是只补「锁步骤」；同规格 §7.8 末段、§10.5，D34）。期间 recovery = PENDING：
                // 备战 1006、结算 DEFERRED，读失败由 reaper 重试
                battle.onUnfrozenInPlace(this, player);
            }
        }
    }

    /**
     * 交出被围栏拒：归属已不是本实例的（租约过期被夺），同续约失去归属——移除（不写回）并踢 2017；会话已离开的不踢。
     * 跨 zone 传送读到 ≥ E+2（{@code Superseded}，已交出且已被别的登录接管，§0.6 裁决 14）同样处理，只是结局计 {@code superseded}。
     */
    private void onTransferFenced(ScenePlayer player, PlayerSwitch sw, TransferResult result) {
        finishTransfer(player, sw, result);
        if (sw.detached()) {
            return;
        }
        removePlayer(player, false);
        if (sw.pendingAbort() != PlayerSwitch.PendingAbort.LEAVE) {
            kick(player, KICKED_BY_ANOTHER, "交出时发现已失去数据归属");
        } else {
            log.warn("交出时发现已失去数据归属（会话已离开） player={}", Long.toUnsignedString(player.playerId()));
        }
    }

    /**
     * 交出结局不明且探测判定不了（锁等待超时、读到别人的归属 / 已释放）：fail-closed，移除（不写回、不释放）并踢 3023
     * （gate 推 23 {3023} 后断开，D5）；跨 zone 传送踢 3027（23 {3027} 后断开，不发 34，X7）。可能已提交（跨节点换图的 E+1 无人持有，
     * 等租约过期）或已被夺。会话已离开的不踢。
     */
    private void onTransferLost(ScenePlayer player, PlayerSwitch sw) {
        if (sw.reason() == SwitchReason.EVACUATE) {
            evacuationRetries.storageUncertain(clock.nanoTime(), crossNode.evacuation());
        }
        finishTransfer(player, sw, TransferResult.LOST_UNKNOWN);
        if (sw.detached()) {
            return;
        }
        removePlayer(player, false);
        if (sw.pendingAbort() != PlayerSwitch.PendingAbort.LEAVE) {
            kick(player, sw.reason() == SwitchReason.TRAVEL ? TRAVEL_FAILED : ENTER_FAILED, "交出结局无法确认（fail-closed）");
        } else {
            log.warn("交出结局无法确认（会话已离开） player={}", Long.toUnsignedString(player.playerId()));
        }
    }

    /** 一次交出终结：摘掉换图状态（之后 removePlayer 不再把它当「冻结中被移出」）、计结局与冻结时长。 */
    private void finishTransfer(ScenePlayer player, PlayerSwitch sw, TransferResult result) {
        if (sw.reason() == SwitchReason.EVACUATE) evacuationsInFlight.remove(player, sw);
        if (sw.reason() == SwitchReason.EVACUATE && result == TransferResult.HANDED_OFF) evacuationStorageFailures = 0;
        if (player.switching() == sw) {
            player.setSwitching(null);
        }
        transfersInFlight--;
        metrics.transfersInFlight(transfersInFlight);
        // 批次 5.4 起带用途标签（§0.6 裁决 16）：63 的跨节点换图一律 player，226 的跨 zone 传送是 travel
        metrics.transfer(switch (sw.reason()) {
            case PLAYER -> TransferReason.PLAYER;
            case TRAVEL -> TransferReason.TRAVEL;
            case EVACUATE -> TransferReason.EVACUATE;
        }, result,
                clock.nanoTime() - sw.frozenAtNanos());
    }

    /** 冻结中会话离开 / 所在链路断开：只记下，等交出结局（同一玩家只有一个写在途；实例与旁人视野保持到结局回来）。 */
    private boolean deferLeaveIfFrozen(ScenePlayer player, boolean voluntary) {
        PlayerSwitch sw = player.switching();
        if (sw == null || sw.phase() != SwitchPhase.FREEZING) {
            return false;
        }
        sw.requestLeave(voluntary);
        log.info("冻结中会话离开，等交出结局再处理 player={} token={} 主动={}", Long.toUnsignedString(player.playerId()),
                sw.token(), voluntary);
        return true;
    }

    /**
     * 实例已不在时到来的 PlayerLeave：若这个会话刚交出（墓碑在、玩家对得上、没过期），就是与 PlayerTransfer 在链路上交叉的那条——
     * 按 voluntary 用旧 epoch E、续接的序号写登出墓碑或重连租约（跨节点换图是 (E, 序号+1)，gate 随后把那次 transfer 当过期并放弃 E+1；
     * 跨 zone 传送是 (E, 序号+2)，排在待落点之后）。绝不释放 E+1。跨 zone 传送的墓碑在待落点写完之前被消费时，重定向帧随之不再发
     * （{@link #onPlacementWritten} 看墓碑还在不在，在那里计 {@code travel.frames.withheld}）；帧发出之后才被消费的这里不计——那一帧到 gate 时
     * 会话已离开，gate 计 {@code stale / orphan}。
     */
    private boolean consumeTransferTombstone(SessionKey key, PlayerLeave leave) {
        TransferTombstone tombstone = transferTombstones.get(key);
        if (tombstone == null || tombstone.playerId() != leave.getPlayerId()) {
            return false;
        }
        transferTombstones.remove(key);
        if (tombstone.expired(clock.nanoTime())) {
            return false;
        }
        if (tombstone.markLocationWritten()) {
            writeLeaveLocation(tombstone.removed(), leave.getVoluntary());
        }
        log.info("交出后迟到的离开（与 PlayerTransfer 在链路上交叉），按旧 epoch 补写位置 player={} session={} 主动={}",
                Long.toUnsignedString(tombstone.playerId()), key, leave.getVoluntary());
        return true;
    }

    private void purgeExpiredTombstones() {
        long now = clock.nanoTime();
        channelCooldownWrites.values().removeIf(pending -> now - pending.deadlineNanos() >= 0);
        if (transferTombstones.isEmpty()) {
            return;
        }
        transferTombstones.values().removeIf(tombstone -> tombstone.expired(now));
    }

    /** 离开后的位置记录：主动离开写登出墓碑，断线写重连租约（同 {@link #onPlayerLeave}）。 */
    private void writeLeaveLocation(ScenePlayer player, boolean voluntary) {
        if (voluntary) {
            locations.loggedOut(player);
        } else {
            locations.disconnected(player);
        }
    }

    /** 给本人推 23 {@code TipInfoMessage{tip}}（异步换图的结局，应答早已回过）。 */
    private void pushTip(ScenePlayer player, int tipId) {
        observeTip("SceneClientPlayerCommon", "SendTipToClient", tipId);
        sendTo(player, push(ids.sendTipToClient(), SceneMessageIds.tip(tipId)));
    }

    /**
     * 回给玩家的 tip 码做故障定性（mmorpg {@code docs/design/tip-code-axis.md} §2.13，与 Go 的 serverbase 同一口径）：Tip.xlsx 标了
     * fault 的码打稳定事件名 {@code rpc_inband_fault} 并计数，业务拒绝与 0 什么都不做。应答由 {@link PlayerCall#reply}、
     * {@link DeferredReply#reply} 与分发处的拒绝调，推送由 {@link #pushTip} 调。热关停回的 1003 是运维主动关的，不经这里；
     * 派发前丢弃的 1003 回执（{@code replyNotDispatched}）是「没执行」，与 C++ 版一样不算。
     */
    void observeTip(String service, String method, int tipId) {
        if (TipFaults.isFault(tipId)) {
            String label = service + "/" + method;
            log.error("rpc_inband_fault method={} code={}", label, tipId);
            metrics.inbandFault(label, tipId);
        }
    }

    // ------------------------------------------------------------------ 跨 zone 传送（批次 5.4，zone-travel-spec §5.5）

    /**
     * 226 TravelToZone（逻辑线程，{@link ClientRequestHandler} 调；冻结闸与战斗闸都对它放行，它自己判）。同步段按基线顺序（§1.5、§5.5 表），
     * 命中即在应答里回码、不改任何状态：
     * <ol>
     *   <li>目标 zone 为 0 或就是本 zone → 3024；</li>
     *   <li>指定了地图且不在 World 表（表空不拦）→ 3007；</li>
     *   <li>回合制战斗 / 备战在途 → 3025（计 {@code battle.gate.rejects{zone_travel}}）；</li>
     *   <li>换图在途（{@link #switchInFlight}，过期的槽在这里当场作废）：任一阶段的跨 zone 传送或任何交出冻结 → 13000，63 的选目标 / 镜像取号 → 3014；</li>
     *   <li>没装配跨 zone 传送（没有可达的 scene-manager）→ 3027（基线 :2870-2873 的同步 3027）。</li>
     * </ol>
     * 都过了：应答转成延迟应答（{@link PlayerCall#defer}），挂上 PRECHECK 槽读在队关系（{@link TeamChecks}，上限
     * {@code game.scene.travel.team-check-timeout}）；结果回到逻辑线程再回应答（{@link #onTravelTeamChecked}）。第 4 步排在在队检查之前，所以 PRECHECK
     * 期间再发的 226 回 13000、63 回 3014（等价基线「受理即冻结」挡住后来的请求）。每条 226 在 {@code game.scene.travel.requests} 上恰好计一次：
     * 同步段当场计，延迟的在出结论时计。
     */
    void requestTravel(PlayerCall call, int targetZoneId, int sceneConfigId) {
        ScenePlayer player = call.player();
        TravelRequest rejected = travelRejection(player, targetZoneId, sceneConfigId);
        if (rejected != null) {
            metrics.travelRequest(rejected);
            if (rejected == TravelRequest.IN_BATTLE) {
                metrics.battleGateReject(BattleGate.ZONE_TRAVEL);
            }
            log.info("拒绝跨 zone 传送（{}） player={} 目标 zone={} scene_config_id={}", rejected,
                    Long.toUnsignedString(player.playerId()), Integer.toUnsignedString(targetZoneId),
                    Integer.toUnsignedString(sceneConfigId));
            call.reply(travelResponse(travelTip(rejected)));
            return;
        }
        DeferredReply deferred = call.defer();
        long token = ++switchTokens;
        PlayerSwitch sw = PlayerSwitch.travel(token, targetZoneId, sceneConfigId, deferred,
                clock.nanoTime() + zoneTravel.teamCheckTimeout().toNanos() + RESOLVE_SLOT_GRACE_NANOS);
        player.setSwitching(sw);
        log.info("跨 zone 传送：在队检查 player={} token={} 目标 zone={} scene_config_id={} request_id={}",
                Long.toUnsignedString(player.playerId()), token, Integer.toUnsignedString(targetZoneId),
                Integer.toUnsignedString(sceneConfigId), call.requestId());
        try {
            zoneTravel.teamChecks().check(player.playerId(), zoneTravel.teamCheckTimeout(),
                    result -> onTravelTeamChecked(player, sw, result));
        } catch (RuntimeException e) {
            // 实现的编程错误（契约是不抛、恰好回一次）：判定不了 = fail-closed，当场回 3027、清槽，不让 226 挂到槽过期
            log.error("在队检查调用抛出异常，回 3027 player={} token={}", Long.toUnsignedString(player.playerId()), token, e);
            if (player.switching() == sw && sw.phase() == SwitchPhase.PRECHECK) {
                player.setSwitching(null);
                if (deferred.reply(travelResponse(TRAVEL_FAILED))) {
                    metrics.travelRequest(TravelRequest.TEAM_READ_ERROR);
                }
            }
        }
    }

    /** 226 的同步段（§5.5 表第 1–4 步与「没装配」）：拒绝的结局，放行为 null。第 4 步经 {@link #switchInFlight}（过期的槽当场作废）。 */
    private TravelRequest travelRejection(ScenePlayer player, int targetZoneId, int sceneConfigId) {
        if (targetZoneId == 0 || targetZoneId == zoneTravel.localZoneId()) {
            return TravelRequest.ZONE_INVALID;
        }
        List<Integer> worldMaps = tables.worldSceneConfigIds();
        if (sceneConfigId != 0 && !worldMaps.isEmpty() && !worldMaps.contains(sceneConfigId)) {
            return TravelRequest.MAP_INVALID;
        }
        if (player.inBattle()) {
            // 6.3 的战斗在途（备战或战斗中）：基线 kZoneTravelInBattle
            return TravelRequest.IN_BATTLE;
        }
        if (switchInFlight(player)) {
            PlayerSwitch busy = player.switching();
            return busy.reason() == SwitchReason.TRAVEL || busy.phase() == SwitchPhase.FREEZING ? TravelRequest.BUSY_TRANSFER
                    : TravelRequest.BUSY_SWITCH;
        }
        if (!zoneTravel.enabled()) {
            return TravelRequest.UNAVAILABLE;
        }
        return null;
    }

    private static int travelTip(TravelRequest result) {
        return switch (result) {
            case ACCEPTED -> 0;
            case ZONE_INVALID -> TRAVEL_ZONE_INVALID;
            case MAP_INVALID -> TRAVEL_MAP_INVALID;
            case IN_BATTLE -> TRAVEL_IN_BATTLE;
            case IN_TEAM -> TRAVEL_IN_TEAM;
            case BUSY_TRANSFER -> TRANSFER_IN_PROGRESS;
            case BUSY_SWITCH -> CHANGING_SCENE;
            case TEAM_READ_ERROR, UNAVAILABLE -> TRAVEL_FAILED;
        };
    }

    /** 226 的应答：{@code error_message} 总是带上（受理时是空子消息，编码为 {@code 0a 00}，§4.5）。 */
    private static TravelToZoneResponse travelResponse(int tipId) {
        return TravelToZoneResponse.newBuilder().setErrorMessage(SceneMessageIds.tip(tipId)).build();
    }

    /**
     * 在队检查的结果（逻辑线程）。先核对槽：已被作废（过期，作废方已回 3027 并计数）→ 丢弃；实例已移出世界（会话已走）→ 延迟应答作废、不回，
     * 计 {@code team_read_error}。然后：在队 → 3026；判定不了 → 3027（fail-closed，X4）；不在队但此刻已有回合制战斗在途（迟到确认挂上的冻结，
     * 纵深防御）→ 3025；都不是 → 回 {@code {0}}（已受理）、进 RESOLVING 请 scene-manager 选 gate、签票据（本地兜底复用 {@code switch-resolve-timeout}）。
     * {@code {0}} 在发起选目标之前回、走同一条链路，所以之后的 23 恒在它之后到（X3）。
     */
    private void onTravelTeamChecked(ScenePlayer player, PlayerSwitch sw, TeamCheck result) {
        if (player.switching() != sw || sw.phase() != SwitchPhase.PRECHECK) {
            log.info("在队检查的结果回来时这次传送已作废（槽过期，已由作废方回 3027），丢弃 player={} token={} 结果={}",
                    Long.toUnsignedString(player.playerId()), sw.token(), result);
            return;
        }
        if (playersById.get(player.playerId()) != player) {
            player.setSwitching(null);
            sw.deferred().cancel();
            metrics.travelRequest(TravelRequest.TEAM_READ_ERROR);
            log.info("在队检查的结果回来时实例已离开 / 已重新进场，作废 226 的应答 player={} token={}",
                    Long.toUnsignedString(player.playerId()), sw.token());
            return;
        }
        TravelRequest outcome;
        if (result == TeamCheck.NOT_IN_TEAM) {
            outcome = player.inBattle() ? TravelRequest.IN_BATTLE : TravelRequest.ACCEPTED;
        } else if (result == TeamCheck.IN_TEAM) {
            outcome = TravelRequest.IN_TEAM;
        } else {
            outcome = TravelRequest.TEAM_READ_ERROR;
        }
        metrics.travelRequest(outcome);
        if (outcome != TravelRequest.ACCEPTED) {
            player.setSwitching(null);
            sw.deferred().reply(travelResponse(travelTip(outcome)));
            log.info("拒绝跨 zone 传送（{}） player={} token={} 在队检查={}", outcome, Long.toUnsignedString(player.playerId()),
                    sw.token(), result);
            return;
        }
        sw.deferred().reply(travelResponse(0));
        sw.accept(clock.nanoTime() + zoneTravel.resolveTimeout().toNanos() + RESOLVE_SLOT_GRACE_NANOS);
        log.info("跨 zone 传送已受理，请 scene-manager 选 gate、签票据 player={} token={} 目标 zone={} scene_config_id={}",
                Long.toUnsignedString(player.playerId()), sw.token(), Integer.toUnsignedString(sw.toZoneId()),
                Integer.toUnsignedString(sw.wantConfigId()));
        try {
            zoneTravel.targets().selectTravel(player.playerId(), sw.toZoneId(), sw.wantConfigId(),
                    selection -> onTravelTargetSelected(player, sw, selection));
        } catch (RuntimeException e) {
            // 实现的编程错误（契约是不抛、恰好回一次）：按调用失败收口，不让玩家挂在 RESOLVING 到槽过期
            log.error("选目标调用抛出异常，按调用失败处理 player={} token={}", Long.toUnsignedString(player.playerId()), sw.token(), e);
            onTravelTargetSelected(player, sw, new TravelSelection.Failed("选目标调用抛出异常: " + e));
        }
    }

    /**
     * 选目标的结果（逻辑线程，同 5.2 {@link #onSwitchTargetSelected} 的纪律：先核对实例与槽，对不上计 stale、丢弃；槽是过期作废的
     * ——作废方已推 23 {3027} 并计 error——只丢弃、不再计）。
     * 调用失败 / 超时 / 应答残缺 → 23 {3027}（计 error）；scene-manager 拒绝（没这张图、没 gate…）→ 23 {3027}（计 rejected）；
     * 选中但此刻有回合制战斗在途 → 23 {3025}（纵深防御）；选中 → 冻结并提交交出并释放（{@link #freezeForTravel}）。前三种都清槽、留原地、照常游玩。
     */
    private void onTravelTargetSelected(ScenePlayer player, PlayerSwitch sw, TravelSelection selection) {
        if (playersById.get(player.playerId()) != player || player.switching() != sw
                || sw.phase() != SwitchPhase.RESOLVING) {
            if (sw.expired()) {
                // 槽过期时作废方已推 23 {3027} 并计 error（concludeExpiredTravel）：这次受理已有结论，不再推、不再计
                log.info("跨 zone 选目标的结果在槽过期作废之后才回来（已推过 3027），丢弃 player={} token={} 结果={}",
                        Long.toUnsignedString(player.playerId()), sw.token(), selection.getClass().getSimpleName());
                return;
            }
            metrics.travelResolve(TravelResolve.STALE);
            log.debug("跨 zone 选目标的结果回来时实例已离开 / 已重新进场 / 这次传送已作废，丢弃 player={} token={}",
                    Long.toUnsignedString(player.playerId()), sw.token());
            return;
        }
        switch (selection) {
            case TravelSelection.Failed failed -> {
                player.setSwitching(null);
                metrics.travelResolve(TravelResolve.ERROR);
                log.warn("跨 zone 选目标调用失败，留在原地 player={} token={}: {}", Long.toUnsignedString(player.playerId()),
                        sw.token(), failed.reason());
                pushTip(player, TRAVEL_FAILED);
            }
            case TravelSelection.Refused refused -> {
                player.setSwitching(null);
                metrics.travelResolve(TravelResolve.REJECTED);
                log.info("scene-manager 拒绝跨 zone 传送，留在原地 player={} token={} 目标 zone={} tip={}",
                        Long.toUnsignedString(player.playerId()), sw.token(), Integer.toUnsignedString(sw.toZoneId()),
                        refused.tipId());
                pushTip(player, TRAVEL_FAILED);
            }
            case TravelSelection.Chosen chosen -> onTravelTargetChosen(player, sw, chosen);
        }
    }

    private void onTravelTargetChosen(ScenePlayer player, PlayerSwitch sw, TravelSelection.Chosen chosen) {
        String residual = residualRedirect(sw, chosen);
        if (residual != null) {
            // 实现已把残缺的应答转成 Failed；这里是纵深防御：残缺的票据交出去之后客户端跟不过去，而那时归属已经释放
            player.setSwitching(null);
            metrics.travelResolve(TravelResolve.ERROR);
            log.error("scene-manager 的跨 zone 选目标应答残缺（{}），留在原地 player={} token={}", residual,
                    Long.toUnsignedString(player.playerId()), sw.token());
            pushTip(player, TRAVEL_FAILED);
            return;
        }
        if (player.inBattle()) {
            // 两种冻结互斥（scene-battle-spec §7.13 世界内部第 1 条）：选目标期间迟到确认 / 进场恢复挂上了战斗冻结 → 中止，按应恒为 0
            player.setSwitching(null);
            metrics.travelResolve(TravelResolve.IN_BATTLE);
            log.info("跨 zone 选目标回来时玩家已在回合制战斗中，中止传送 player={} battle={}",
                    Long.toUnsignedString(player.playerId()), player.battle().freeze());
            pushTip(player, TRAVEL_IN_BATTLE);
            return;
        }
        metrics.travelResolve(TravelResolve.CHOSEN);
        freezeForTravel(player, sw, chosen);
    }

    /** 选中结果的完整性（{@link TravelSelection.Failed} 列的那几条，外加目标 zone 对得上）：不完整的原因，完整为 null。 */
    private static String residualRedirect(PlayerSwitch sw, TravelSelection.Chosen chosen) {
        ZoneRedirect redirect = chosen.redirect();
        if (chosen.sceneConfigId() == 0) {
            return "地图为 0";
        }
        if (redirect.getTargetZoneId() != sw.toZoneId()) {
            return "目标 zone 不符 " + Integer.toUnsignedString(redirect.getTargetZoneId());
        }
        if (redirect.getGateHost().isEmpty()) {
            return "gate 地址为空";
        }
        if (redirect.getGatePort() < 1 || redirect.getGatePort() > 65535) {
            return "gate 端口不在 1..65535: " + Integer.toUnsignedString(redirect.getGatePort());
        }
        if (redirect.getTokenPayload().isEmpty() || redirect.getTokenSignature().isEmpty()) {
            return "票据或签名为空";
        }
        if (redirect.getTokenDeadline() <= 0) {
            return "票据过期时刻 ≤ 0";
        }
        return null;
    }

    /**
     * 冻结并提交<b>交出并释放</b>（§5.5「选中」行，复用 5.2 的冻结）：停下 → 拍冻结快照 → FREEZING（记下解析后的地图与重定向载荷）→
     * {@link PlayerRepository#handOff}（{@link HandOffMode#RELEASE}：写回快照 + E→E+1 + 释放，原子）。结局走与 5.2 共用的分派
     * （{@link #onHandOffDone} / {@link #onProbeDone}），按 {@link SwitchReason#TRAVEL} 分流。
     */
    private void freezeForTravel(ScenePlayer player, PlayerSwitch sw, TravelSelection.Chosen chosen) {
        PlayerSave snapshot = haltForFreeze(player);
        sw.freezeTravel(chosen.sceneConfigId(), chosen.redirect(), snapshot, clock.nanoTime());
        transfersInFlight++;
        metrics.transfersInFlight(transfersInFlight);
        log.info("跨 zone 传送：冻结并提交交出并释放 player={} token={} epoch={} → zone={} gate={} scene_config_id={}",
                Long.toUnsignedString(player.playerId()), sw.token(), player.ownerEpoch(),
                Integer.toUnsignedString(sw.toZoneId()), Integer.toUnsignedString(chosen.redirect().getGateNodeId()),
                chosen.sceneConfigId());
        repository.handOff(snapshot, auditFor(snapshot), HandOffMode.RELEASE, outcome -> onHandOffDone(player, sw, outcome));
    }

    /**
     * 跨 zone 传送已交出并释放、会话没离开（§5.5「HandedOff / NONE」行）：② 移除实例（旁人 51，不写回、不拍 LOGOUT）→ ③ 留墓碑、
     * {@code travelFramesPending++}、计 {@code handed_off} → ④ 写待落点 (E, 序号+1)（§5.9）→ ⑤ 写完（或写失败）的回调回到逻辑线程后
     * 墓碑仍在才发重定向帧（{@link #onPlacementWritten}）。墓碑与计数先放好再调写口：写口的回调可能就在调用栈内。
     */
    private void sendRedirect(ScenePlayer player, PlayerSwitch sw, long newEpoch) {
        SessionKey session = player.session();
        player.setSwitching(null);
        removePlayer(player, false);
        TransferTombstone tombstone = TransferTombstone.forRedirect(session, newEpoch, player,
                clock.nanoTime() + zoneTravel.tombstoneTtl().toNanos());
        purgeExpiredTombstones();
        transferTombstones.put(session, tombstone);
        travelFramesPending++;
        metrics.travelFramesPending(travelFramesPending);
        finishTransfer(player, sw, TransferResult.HANDED_OFF);
        ZoneRedirect redirect = sw.redirect();
        Duration ttl = placementTtl(redirect);
        log.info("跨 zone 传送：已交出并释放、实例已移除，写待落点 player={} token={} epoch {}→{} → zone={} scene_config_id={} ttl={}",
                Long.toUnsignedString(player.playerId()), sw.token(), player.ownerEpoch(), newEpoch,
                Integer.toUnsignedString(sw.toZoneId()), sw.targetConfigId(), ttl);
        locations.awaitingPlacement(player, sw.toZoneId(), sw.targetConfigId(), ttl,
                written -> onPlacementWritten(tombstone, redirect, written));
    }

    /** 待落点的存活时长：票据过期时刻 − 现在（墙钟），截到 [1 s, {@link PlayerLocationDirectory#AWAIT_PLACEMENT_MAX_TTL}]（§5.9、R-T10）。 */
    private Duration placementTtl(ZoneRedirect redirect) {
        // token_deadline 是 Unix 秒（选中时已校验 > 0）；离谱的大值直接按上限截
        long deadlineSeconds = redirect.getTokenDeadline();
        long remainingMillis = deadlineSeconds > Long.MAX_VALUE / 1000 ? Long.MAX_VALUE
                : deadlineSeconds * 1000 - clock.epochMillis();
        long max = PlayerLocationDirectory.AWAIT_PLACEMENT_MAX_TTL.toMillis();
        return Duration.ofMillis(Math.max(1000, Math.min(max, remainingMillis)));
    }

    /**
     * 待落点写完 / 写失败（逻辑线程；写口保证投递回来、恰好一次）。不论写没写上都定下帧的去留、{@code travelFramesPending--}：
     * 墓碑已被交叉的 PlayerLeave 消费（它已按 voluntary 写过 (E, 序号+2)）或被同会话的新墓碑取代 → 不发帧，计 {@code travel.frames.withheld}
     * （gate 收不到这一帧、什么都不计，不计这一项勾稽里它就像丢了一帧 124，见 {@link TransferResult}）；墓碑还在 → 发重定向帧——
     * 写失败也照发（TF15：第二条腿落目标 zone 的默认主世界），帧确定没写出（链路已断，含写待落点期间链路断开）→ TF7：
     * 位置以 (E, 序号+2) 改回源场景的重连租约，另计 {@code link_gone}，什么都不释放。
     */
    private void onPlacementWritten(TransferTombstone tombstone, ZoneRedirect redirect, boolean written) {
        if (!tombstone.settleRedirect()) {
            log.error("同一次待落点写的结果回了两次，忽略 player={}", Long.toUnsignedString(tombstone.playerId()));
            return;
        }
        travelFramesPending--;
        metrics.travelFramesPending(travelFramesPending);
        metrics.travelPlacement(written ? TravelPlacement.WRITTEN : TravelPlacement.FAILED);
        if (!written) {
            log.warn("待落点没写上（照样发重定向帧，第二条腿按首登落目标 zone 的默认主世界） player={} epoch={}",
                    Long.toUnsignedString(tombstone.playerId()), tombstone.fromEpoch());
        }
        SessionKey session = tombstone.session();
        if (transferTombstones.get(session) != tombstone) {
            metrics.travelFrameWithheld();
            log.info("待落点写完时墓碑已被交叉的离开消费，不发重定向帧 player={} session={}",
                    Long.toUnsignedString(tombstone.playerId()), session);
            return;
        }
        boolean sent = sink.playerRedirect(session.linkId(), session.sessionId(), tombstone.playerId(), tombstone.fromEpoch(),
                tombstone.toEpoch(), redirect, () -> onRedirectWriteFailed(tombstone));
        if (!sent) {
            transferTombstones.remove(session, tombstone);
            if (tombstone.markLocationWritten()) {
                locations.disconnected(tombstone.removed());
            }
            metrics.travelLinkGone();
            log.warn("跨 zone 传送已交出但到 gate 的链路已断 / 不可写，重定向帧没发出，位置改回源场景重连租约 player={} epoch {}→{}",
                    Long.toUnsignedString(tombstone.playerId()), tombstone.fromEpoch(), tombstone.toEpoch());
            return;
        }
        log.info("跨 zone 传送：重定向帧已交给链路 player={} epoch {}→{} → zone={} gate={}",
                Long.toUnsignedString(tombstone.playerId()), tombstone.fromEpoch(), tombstone.toEpoch(),
                Integer.toUnsignedString(redirect.getTargetZoneId()), Integer.toUnsignedString(redirect.getGateNodeId()));
    }

    /**
     * 重定向帧交给链路之后异步写失败（逻辑线程，TF7）：gate 没收到、不会推 124（它随链路断开关会话）。位置改回源场景的重连租约
     * （交叉的 leave 已按墓碑写过就不再写），另计 {@code link_gone}；E+1 已释放，什么都不释放。同一墓碑重复回调只处理一次。
     */
    private void onRedirectWriteFailed(TransferTombstone tombstone) {
        if (!tombstone.markWriteFailed()) {
            return;
        }
        transferTombstones.remove(tombstone.session(), tombstone);
        if (tombstone.markLocationWritten()) {
            locations.disconnected(tombstone.removed());
        }
        metrics.travelLinkGone();
        log.warn("重定向帧没写出去，位置改回源场景重连租约 player={} epoch {}→{}", Long.toUnsignedString(tombstone.playerId()),
                tombstone.fromEpoch(), tombstone.toEpoch());
    }

    /**
     * 已交出并释放、实例已移出世界、重定向帧还没定的旅客数（zone-travel-spec TF16）。给 5.5 的停服 / 冲突疏散收敛谓词用：
     * 逻辑线程在帧定下之前退出，客户端就收不到 124。逻辑线程上调用。
     */
    public int travelFramesPending() {
        return travelFramesPending;
    }

    // ------------------------------------------------------------------ 移动

    /**
     * 134 MoveStart / 132 MoveSync / 131 MoveStop（契约文档 movement §4.3）。应答是 {@code Empty}，任何情况都不回包。
     * <ol>
     *   <li>位置、朝向、速度有任何非有限值，或位置任一分量超出世界范围 ±{@link MovementRules#WORLD_LIMIT}：
     *       整条静默丢弃，状态不变、不发 137（基线不查，NaN 会进 Transform 并被广播，极端坐标原样接受）；</li>
     *   <li>位置：经 {@link MoveGuard} 位移校验（Java 版比基线严：基线无导航网格时原样接受任何坐标），超额度就把水平分量
     *       沿上报方向截断，高度取上报值；校验给不出有限位置时同样整条丢弃（上一条已挡住，属纵深防御）；</li>
     *   <li>朝向：用请求里的 rotation 整体覆盖（请求没带就是全零，基线同）；</li>
     *   <li>速度：MoveStart / MoveSync 按三维模长截断到 10 m/s，MoveStop 清零；Transform 与 Velocity 都置脏位
     *       （即使值没变，基线同），下一个偶数帧的 66 带上；</li>
     *   <li>裁决位置与上报位置水平偏差 &gt; 0.5 m：给本人发 137，{@code server_velocity} 填<b>处理完这条输入之后</b>的速度
     *       （基线填的是之前的速度；客户端据此重演预测，处理后的才对，契约文档 §9 第 4 条）。</li>
     * </ol>
     * 位置变化在帧内的视野刷新里重新判定进出视野（{@link ViewIndex} 的重判节奏：静止立即，移动中每累计 1 m）。
     */
    void applyMove(ScenePlayer player, MoveInput input) {
        if (teamFollowCoordinator.isDriven(player)) {
            return;
        }
        if (!input.isAcceptable()) {
            metrics.move(MoveResult.INVALID);
            log.debug("移动输入含非有限值或坐标超出世界范围，丢弃 player={} input_seq={}", player.playerId(),
                    input.inputSeq());
            return;
        }
        ScenePlayer.TeleportSettle settle = player.teleportSettle();
        if (settle != null) {
            double distance = Math.hypot(input.location().x() - settle.targetX(), input.location().y() - settle.targetY());
            MovementRules.TeleportVerdict verdict = MovementRules.judgeAfterTeleport(distance, clock.nanoTime(), settle.deadlineNanos());
            if (verdict == MovementRules.TeleportVerdict.STALE) {
                metrics.move(MoveResult.TELEPORT_STALE);
                return;
            }
            player.setTeleportSettle(null);
            metrics.teleportSettle(verdict == MovementRules.TeleportVerdict.SETTLED
                    ? TeleportSettle.SETTLED : TeleportSettle.EXPIRED);
            if (verdict == MovementRules.TeleportVerdict.EXPIRED) {
                log.warn("瞬移落位等待超时 player={} 目标=({}, {}) 上报={}", player.playerId(),
                        settle.targetX(), settle.targetY(), input.location());
            }
        }
        Optional<Vec3> admitted = player.moveGuard().admit(input.location(), clock.nanoTime());
        if (admitted.isEmpty()) {
            metrics.move(MoveResult.INVALID);
            log.warn("位移校验给不出有限位置，丢弃（上游范围检查应已挡住） player={} input_seq={} 上报={} 锚点={}",
                    player.playerId(), input.inputSeq(), input.location(), player.moveGuard().anchor());
            return;
        }
        SceneNavigation navigation = tables.navigation(player.scene().configId());
        SceneNavigation.Move move = navigation.traceReported(player.position(), admitted.get());
        Vec3 accepted = move.position();
        player.moveGuard().correctAnchor(accepted);
        player.scene().relocate(player, accepted);
        player.setRotation(input.rotation());
        player.setVelocity(move.blocked() ? Vec3.ORIGIN : navigation.velocity(MovementRules.clampSpeed(input.velocity())));
        player.markDirty(ScenePlayer.DIRTY_TRANSFORM | ScenePlayer.DIRTY_VELOCITY);
        player.markMoveBroadcast();
        boolean correct = MovementRules.needsCorrection(accepted, input.location());
        metrics.move(correct ? MoveResult.CORRECTED
                : accepted.equals(input.location()) ? MoveResult.ACCEPTED : MoveResult.CLAMPED);
        if (correct) {
            log.debug("移动纠偏 player={} input_seq={} 上报={} 裁决={}", player.playerId(), input.inputSeq(),
                    input.location(), accepted);
            sendTo(player, push(ids.notifyMoveAck(), MoveAckS2C.newBuilder()
                    .setInputSeq(input.inputSeq())
                    .setServerLocation(accepted.toLocation())
                    .setServerVelocity(player.velocity().toVelocity())
                    .setServerTimeMs(clock.epochMillis())
                    .build()));
        }
    }

    /** 收到该玩家的任一客户端消息：刷新活跃帧（挂机判定的唯一输入，基线 LastActiveFrameComp）。 */
    void touch(ScenePlayer player) {
        player.markActive(frame);
    }

    // ------------------------------------------------------------------ 同场景瞬移

    /**
     * 逻辑线程上同步瞬移；step 期间除组队跟随那一段之外禁止调用，以免改动帧正在遍历的兴趣集合。
     * facing 为 null 表示保持原朝向（Java 管理口扩展）。旧图保持世界范围校验；
     * 矩形版本化导航及隔离节庆图仅允许在已加载导航的同一可达域内落位，归队不能自动连通独立平台。
     */
    public TeleportResult teleportWithinScene(ScenePlayer player, Vec3 target, Rotation facing, TeleportReason reason) {
        if (stepping) throw new IllegalStateException("场景帧内不能瞬移");
        Objects.requireNonNull(reason, "瞬移原因");
        TeleportResult rejected = null;
        if (player == null || playerById(player.playerId()) != player) rejected = TeleportResult.NOT_HERE;
        else if (player.frozen()) rejected = TeleportResult.FROZEN;
        else if (player.inBattle()) rejected = TeleportResult.IN_BATTLE;
        else if (target == null || !MovementRules.insideWorld(target)
                || facing != null && (!Double.isFinite(facing.getX()) || !Double.isFinite(facing.getY())
                || !Double.isFinite(facing.getZ()))) rejected = TeleportResult.INVALID_TARGET;
        if (rejected == null) {
            int configId = player.scene().configId();
            SceneNavigation navigation = tables.navigation(configId);
            CurrentMapNavigation grid = navigation instanceof CurrentMapNavigation current ? current : null;
            if (grid != null && grid.requiresConnectedTeleport()) {
                if (Math.abs(target.z()) > 0.2 || !grid.sameConnectedDomain(player.position(), target)) {
                    rejected = TeleportResult.INVALID_TARGET;
                } else {
                    // 与该图普通移动一致，权威落点使用平面高度；不改变旧图的高度规则。
                    target = grid.trace(target, target).position();
                }
            }
        }
        if (rejected != null) {
            metrics.teleport(reason, rejected);
            return rejected;
        }

        Scene scene = player.scene();
        Vec3 from = player.position();
        ViewIndex.Reentered reentered = scene.teleport(player, target);
        if (facing != null) player.setRotation(facing);
        player.stopMotion();
        player.markDirty(ScenePlayer.DIRTY_TRANSFORM | ScenePlayer.DIRTY_VELOCITY);
        long now = clock.nanoTime();
        player.moveGuard().reset(target, now);
        voidTeleportSettle(player);
        player.setTeleportSettle(new ScenePlayer.TeleportSettle(target.x(), target.y(),
                now + MovementRules.TELEPORT_SETTLE_TIMEOUT.toNanos()));
        player.clearMoveBroadcast();

        Set<ScenePlayer> old = new HashSet<>(reentered.lostWatching());
        Set<ScenePlayer> seen = new HashSet<>(reentered.seen());
        List<ScenePlayer> gone = reentered.lostWatching().stream().filter(p -> !seen.contains(p)).toList();
        List<ScenePlayer> fresh = reentered.seen().stream().filter(p -> !old.contains(p)).toList();
        for (ScenePlayer targetPlayer : fresh) targetPlayer.markFullStateForNewWatcher();

        sendTo(player, push(ids.notifyTeleport(), player.toTeleport(teleportReasonCode(reason))));
        if (!gone.isEmpty()) {
            ActorListDestroyS2C.Builder destroyed = ActorListDestroyS2C.newBuilder();
            for (ScenePlayer targetPlayer : gone) destroyed.addEntity(targetPlayer.entity());
            sendTo(player, push(ids.notifyActorListDestroy(), destroyed.build()));
        }
        if (!fresh.isEmpty()) {
            sendTo(player, push(ids.notifyActorListCreate(), actorList(fresh)));
            catchUpMoves(player, fresh);
        }
        // 旁人手里的实体真的换了位置：必须先销毁，再创建；本人只通知差集，保留交集插值状态。
        if (!reentered.lostWatchers().isEmpty()) {
            broadcast(reentered.lostWatchers(), push(ids.notifyActorListDestroy(),
                    ActorListDestroyS2C.newBuilder().addEntity(player.entity()).build()));
        }
        emitViewChanges(reentered.displaced());
        if (!reentered.seers().isEmpty()) {
            broadcast(reentered.seers(), push(ids.notifyActorCreate(), player.toActorCreate()));
        }
        metrics.aoiLeft(reentered.lostWatchers().size() + gone.size());
        metrics.aoiEntered(reentered.seers().size() + fresh.size());
        metrics.teleport(reason, TeleportResult.TELEPORTED);
        log.info("同场景瞬移 player={} scene={} from={} to={} reason={} lostWatchers={} gone={} fresh={} seers={}",
                player.playerId(), scene.sceneId(), from, target, reason, reentered.lostWatchers().size(),
                gone.size(), fresh.size(), reentered.seers().size());
        return TeleportResult.TELEPORTED;
    }

    /** 本节点同场景且双向可见；队友优先级已由视野索引统一裁决。 */
    public boolean mutuallyVisible(ScenePlayer a, ScenePlayer b) {
        if (a == null || b == null || a.scene() == null || a.scene() != b.scene()) return false;
        return a.scene().watching(a).contains(b) && a.scene().watching(b).contains(a);
    }

    /** 内部提示只触发强读；调用方必须先排入逻辑线程，不接受提示携带的成员关系。 */
    public void refreshTeam(long playerId, boolean follow) {
        if (stepping) throw new IllegalStateException("场景帧内不能刷新组队关系");
        ScenePlayer player = playerById(playerId);
        if (player != null) teamFollow.onRefresh(this, player, follow);
    }

    /** 应用本次进场实例的权威成员关系提示。epoch 只允许前进，同 epoch 不能换队。 */
    public boolean applyTeamMembership(ScenePlayer player, long teamId, long epoch) {
        return applyTeamMembership(player, teamId, epoch, false);
    }

    /** 离线托管角色离队/被踢/解散时按偏好自动回到默认主城安全区（战中延迟至战斗解冻后生效）。 */
    public boolean tryAutoReturnHostedPlayerToMainCity(ScenePlayer player) {
        if (player == null || playerById(player.playerId()) != player) {
            return false;
        }
        if (!player.hostedRecap().getAutoReturnCityOnTeamEnd() || !player.offlineHosted(clock.epochMillis())) {
            player.setPendingAutoReturnCity(false);
            return false;
        }
        if (player.inBattle()) {
            player.setPendingAutoReturnCity(true);
            log.info("[PlayerTeam] metric=hosted_auto_return_city_deferred reason=in_battle player_id={}",
                    Long.toUnsignedString(player.playerId()));
            return false;
        }
        if (player.frozen() || switchInFlight(player)) {
            return false;
        }
        player.setPendingAutoReturnCity(false);
        // 默认主城是 World 表的第一张地图
        int targetConfId = defaultWorldConfigId();
        if (targetConfId == 0 || player.scene().configId() == targetConfId) {
            return false;
        }
        Scene local = leastLoadedActive(targetConfId, null);
        if (local != null) {
            switchScene(player, local);
        } else if (crossNode.enabled()) {
            selectServerDrivenTarget(player, 0L, targetConfId);
        } else {
            return false;
        }
        log.info("[PlayerTeam] metric=hosted_auto_return_city mode={} player_id={} target_scene_conf_id={}",
                local == null ? "cross_node" : "local", Long.toUnsignedString(player.playerId()), targetConfId);
        return true;
    }

    public boolean applyTeamMembership(ScenePlayer player, long teamId, long epoch, boolean isLeader) {
        if (stepping) throw new IllegalStateException("场景帧内不能刷新组队关系");
        long oldTeamId = player.teamId();
        if (playerById(player.playerId()) != player || !player.applyTeamMembership(teamId, epoch, isLeader)) return false;
        ViewChanges changed = new ViewChanges();
        player.scene().refreshTeamView(player, changed);
        emitViewChanges(changed);
        if (oldTeamId != 0 && teamId == 0) {
            tryAutoReturnHostedPlayerToMainCity(player);
        } else if (teamId != 0) {
            player.setPendingAutoReturnCity(false);
        }
        return true;
    }

    /** GM 查实体（主仓 {@code Scene.GmDescribeEntity}）：这名玩家此刻内存里有哪些状态；不在本节点为 null。 */
    public String describePlayer(long playerId, boolean includeValues) {
        ScenePlayer player = playerById(playerId);
        return player == null ? null : PlayerDescription.of(player, includeValues);
    }

    /** dev 管理口的逻辑线程入口；找人失败同样计一次请求，不碰 HTTP 线程上的世界状态。 */
    public int adminTeleport(long playerId, Vec3 target) {
        if (stepping) throw new IllegalStateException("场景帧内不能瞬移");
        if (playerId == 0) {
            metrics.teleport(TeleportReason.ADMIN, TeleportResult.INVALID_TARGET);
            return CommonErrorTip.common_error.kInvalidParameter_VALUE;
        }
        ScenePlayer player = playerById(playerId);
        if (player == null) {
            metrics.teleport(TeleportReason.ADMIN, TeleportResult.NOT_HERE);
            return CommonErrorTip.common_error.kEntityIsNull_VALUE;
        }
        return switch (teleportWithinScene(player, target, null, TeleportReason.ADMIN)) {
            case TELEPORTED -> 0;
            case INVALID_TARGET -> CommonErrorTip.common_error.kInvalidParameter_VALUE;
            case NOT_HERE -> CommonErrorTip.common_error.kEntityIsNull_VALUE;
            case FROZEN, IN_BATTLE -> CommonErrorTip.common_error.kFeatureUnavailable_VALUE;
        };
    }

    private static int teleportReasonCode(TeleportReason reason) {
        return switch (reason) {
            case ADMIN -> MovementRules.TELEPORT_REASON_ADMIN;
            case TEAM_REGROUP -> MovementRules.TELEPORT_REASON_TEAM_REGROUP;
        };
    }

    private void voidTeleportSettle(ScenePlayer player) {
        if (player.teleportSettle() != null) {
            player.setTeleportSettle(null);
            metrics.teleportSettle(TeleportSettle.VOIDED);
        }
    }

    // ------------------------------------------------------------------ 帧

    /**
     * 跑一帧（固定步长 {@link MovementRules#STEP_SECONDS}）：兑现 133 → 外推 → 组队跟随 → 视野刷新（47 / 135 / 64）→ 偶数帧 66 → 帧号 +1。
     * 由 {@link SceneTicker} 在场景逻辑线程上调用。没有移动、没有脏字段时只是遍历一遍玩家，不新建集合、不发消息。
     * 指标：整帧、移动兑现与视野变化每帧各一次；属性同步偶数帧一次。帧内禁止瞬移以免改动正在遍历的兴趣集合，
     * 只有组队跟随那一段例外：那时没有人在遍历，它要把掉队的人直接放进槽位。
     * 整帧耗时另外报给 {@link AoiLoadMonitor}，每秒按压力调一次每人最多显示多少人。
     */
    public void step() {
        assertLogicThread();
        if (stepping) throw new IllegalStateException("场景帧不能重入");
        stepping = true;
        try {
            long start = clock.nanoTime();
            long moveStart = clock.nanoTime();
            for (Scene scene : scenes.values()) {
                flushMoveBroadcasts(scene);
            }
            metrics.broadcast(BroadcastKind.ACTOR_MOVE, clock.nanoTime() - moveStart);
            long viewBroadcastNanos = 0;
            for (Scene scene : scenes.values()) {
                integrate(scene);
            }
            stepping = false;
            teamFollowCoordinator.tick(this, MovementRules.STEP_SECONDS, frame);
            stepping = true;
            for (Scene scene : scenes.values()) {
                scene.refreshViews(viewChanges);
                scene.tickEngagements(start / 1_000_000L, viewChanges);
                long emitStart = clock.nanoTime();
                emitViewChanges();
                viewBroadcastNanos += clock.nanoTime() - emitStart;
                leaveFinishedCombat(scene);
            }
            metrics.broadcast(BroadcastKind.VIEW_CHANGES, viewBroadcastNanos);
            if (frame % 2 == 0) {
                long syncStart = clock.nanoTime();
                for (Scene scene : scenes.values()) {
                    syncAttributes(scene);
                }
                metrics.broadcast(BroadcastKind.ATTRIBUTE_SYNC, clock.nanoTime() - syncStart);
            }
            frame++;
            long elapsed = clock.nanoTime() - start;
            metrics.tick(elapsed);
            if (aoiLoad.observe(elapsed)) {
                applyServerPressure();
            }
        } finally {
            stepping = false;
        }
    }

    /** 当前压力写进每个场景：容量变了的场景裁表或补回，每个观察者一条列表消息。新建的场景最迟 1 秒后拿到。 */
    private void applyServerPressure() {
        int trimmed = 0;
        for (Scene scene : scenes.values()) {
            trimmed += scene.applyServerCapacity(aoiLoad.serverCapacity(), viewChanges);
        }
        emitViewChanges();
        metrics.aoiLoad(aoiLoad.utilizationPercent(), aoiLoad.pressurePercent(), trimmed);
    }

    /** 不在交手、也没有施法在途的离开「战斗」；不离开的话，放过一次实时技能，这次在线期间就再也不能跟随。 */
    private void leaveFinishedCombat(Scene scene) {
        if (skills == null) return;
        for (ScenePlayer player : scene.players()) {
            if (player.skillState().hasActionState(SkillService.STATE_COMBAT) && !scene.engagements().isEngaged(player)) {
                skills.leaveFinishedCombat(this, player);
            }
        }
    }

    /** 输入每实体每帧至多兑现一次；被冻结或进战的目标与观察者同样要收到最新状态。 */
    private void flushMoveBroadcasts(Scene scene) {
        for (ScenePlayer player : scene.players()) {
            if (player.moveBroadcastPending()) broadcastMove(player);
        }
    }

    /** 133 唯一发送点。只读观察者集合，消息体只序列化一次；无人观察也清标记。 */
    private void broadcastMove(ScenePlayer player) {
        player.clearMoveBroadcast();
        Set<ScenePlayer> watchers = player.scene().watchers(player);
        if (watchers.isEmpty()) return;
        broadcast(watchers, push(ids.notifyActorMove(), player.toActorMove(clock.epochMillis())));
        metrics.actorMoveDelivered(ActorMoveDelivery.BROADCAST, watchers.size());
    }

    /** 仅给新观察者补当前在动的目标，不清目标待发，其他观察者仍须收到帧开头的 133。 */
    private void catchUpMoves(ScenePlayer watcher, Collection<ScenePlayer> targets) {
        ActorMoveListS2C.Builder moves = ActorMoveListS2C.newBuilder();
        long now = clock.epochMillis();
        for (ScenePlayer target : targets) {
            if (target.isMoving()) moves.addMoves(target.toActorMove(now));
        }
        if (moves.getMovesCount() == 0) return;
        sendTo(watcher, push(ids.notifyActorMoveList(), moves.build()));
        metrics.actorMoveDelivered(ActorMoveDelivery.CATCH_UP, moves.getMovesCount());
    }

    /** 仍留在场的服务器停步：保持 66 脏位规则；原先在动才当场发 133，并吃掉输入待发。 */
    private void haltMotion(ScenePlayer player) {
        boolean wasMoving = player.isMoving();
        player.stopMotion();
        player.markDirty(ScenePlayer.DIRTY_VELOCITY);
        if (wasMoving) broadcastMove(player);
    }

    long frame() {
        return frame;
    }

    /**
     * 服务器外推（基线 MovementSystem）：速度非零的玩家 {@code location += velocity × 0.05}，置 Transform 脏位。
     * 连续 {@link MovementRules#AFK_FRAMES} 帧没有任何客户端消息即停推（基线 AfkSystem）；停推时把速度清零并置脏位，
     * 让看得见它的人当场收到「停了」的 133，66 照旧。客户端 1 秒外推上限只是兜底，不能代替停止通知。
     * 有导航的地图逐格检查整段位移，撞墙夹持并清速度；旧无导航场景保留原有外推规则。
     *
     * <p><b>回合制战斗在途（有战斗冻结，备战或战斗中）的玩家整个跳过</b>：不外推、不动速度、不置脏位（基线 {@code MovementSystem::Update} 的
     * {@code exclude<InBattleComp>}：进战时的残留速度会让玩家在战斗中一路飘走，战后位置与客户端画面对不上）。Java 挂冻结时已经停步
     * （{@link #haltForBattle}）、在途的移动上行也不收速度，正常流程里在途玩家的速度恒为 0，这里是纵深防御；解冻后照常外推。
     *
     * <p><b>服务器带着走的队员也整个跳过</b>（基线排除 {@code TeamFollowerComp}）：他每帧的位置由组队跟随写，速度只给旁人外推用，
     * 在这里再推一次就每帧走两遍；他的客户端不上报移动，也不能按挂机停推。
     */
    private void integrate(Scene scene) {
        for (ScenePlayer player : scene.players()) {
            Vec3 velocity = player.velocity();
            if (velocity.isOrigin()) {
                continue;
            }
            if (player.inBattle() || teamFollowCoordinator.isDriven(player)) {
                continue;
            }
            if (frame - player.lastActiveFrame() >= MovementRules.AFK_FRAMES) {
                haltMotion(player);
                log.debug("玩家 {} 帧内无消息，停止外推 player={}", MovementRules.AFK_FRAMES, player.playerId());
                continue;
            }
            SceneNavigation.Move move = tables.navigation(scene.configId()).trace(player.position(),
                    player.position().plusScaled(velocity, MovementRules.STEP_SECONDS));
            scene.relocate(player, move.position());
            if (move.blocked()) {
                player.moveGuard().correctAnchor(move.position());
                // 实现前复核：当前三图导航已接入，撞墙由动变停也必须当场告知观察者（规格 §5.3 ⑦）。
                haltMotion(player);
            }
            player.markDirty(ScenePlayer.DIRTY_TRANSFORM);
        }
    }

    /** 视野变化按观察者发送：47 → 135（新看见且在动）→ 64，保持先创建后移动的顺序。 */
    private void emitViewChanges() {
        emitViewChanges(viewChanges);
    }

    private void emitViewChanges(ViewChanges changes) {
        if (changes.isEmpty()) {
            return;
        }
        changes.forEach((watcher, delta) -> {
            metrics.aoiEntered(delta.added().size());
            metrics.aoiLeft(delta.removed().size());
            if (!delta.added().isEmpty()) {
                sendTo(watcher, push(ids.notifyActorListCreate(), actorList(delta.added())));
                for (ScenePlayer target : delta.added()) {
                    target.markFullStateForNewWatcher();
                }
                catchUpMoves(watcher, delta.added());
            }
            if (!delta.removed().isEmpty()) {
                ActorListDestroyS2C.Builder destroyed = ActorListDestroyS2C.newBuilder();
                for (ScenePlayer target : delta.removed()) {
                    destroyed.addEntity(target.entity());
                }
                sendTo(watcher, push(ids.notifyActorListDestroy(), destroyed.build()));
            }
        });
        changes.clear();
    }

    /**
     * 属性同步（基线 ActorStateAttributeSyncSystem，偶数帧，每个玩家最多 10 Hz）：有脏字段的玩家把脏字段拼成一条 66，
     * 序列化一次，发给看得见它的人（不含自己：自己的移动靠客户端预测 + 137 纠偏），发完清脏位。
     * 没人看得见它时<b>保留</b>脏位，等第一次有人看见时把积压的字段一次发出（基线同）。
     */
    private void syncAttributes(Scene scene) {
        for (ScenePlayer player : scene.players()) {
            int dirty = player.syncDirty();
            if (dirty == 0) {
                continue;
            }
            Set<ScenePlayer> watchers = scene.watchers(player);
            if (watchers.isEmpty()) {
                continue;
            }
            broadcast(watchers, push(ids.syncBaseAttribute(), player.toBaseAttributes(dirty)));
            player.clearDirty();
        }
    }

    // ------------------------------------------------------------------ 离场

    public void onPlayerLeave(long linkId, PlayerLeave leave) {
        SessionKey key = new SessionKey(linkId, leave.getSessionId());
        PendingEnter pending = pendingEnters.get(key);
        if (pending != null && pending.playerId() == leave.getPlayerId()) {
            pendingEnters.remove(key);
            releaseClaim(pending);
            if (leave.getVoluntary()) {
                // 加载中就 LeaveGame：同样是干净登出，盖掉更早那次进场留下的位置记录（断线则留着，它就是重连租约）
                locations.loggedOutWhileLoading(pending.playerId(), pending.ownerEpoch());
            }
            log.info("进场加载中离开，取消本次进场 player={} session={}", leave.getPlayerId(), key);
        }
        ScenePlayer player = playersBySession.get(key);
        if (player == null) {
            if (!consumeTransferTombstone(key, leave)) {
                log.debug("离开的会话不在本节点（已离开或已被顶替） player={} session={}", leave.getPlayerId(), key);
            }
            return;
        }
        if (player.playerId() != leave.getPlayerId()) {
            log.warn("离开帧的 player_id 与会话上的玩家不符，忽略 帧={} 会话上={} session={}",
                    leave.getPlayerId(), player.playerId(), key);
            return;
        }
        ExitGameReason reason = leave.getReason();
        if (reason == ExitGameReason.EXIT_GAME_REASON_UNSPECIFIED || reason == ExitGameReason.UNRECOGNIZED) {
            reason = leave.getVoluntary() ? ExitGameReason.EXIT_GAME_REASON_LOGOUT : ExitGameReason.EXIT_GAME_REASON_DISCONNECTED;
        }
        boolean cleanLogout = leave.getVoluntary() || reason == ExitGameReason.EXIT_GAME_REASON_LOGOUT
                || reason == ExitGameReason.EXIT_GAME_REASON_LEASE_EXPIRED;
        boolean immediateExit = leave.getImmediateExit() || reason == ExitGameReason.EXIT_GAME_REASON_LEASE_EXPIRED;
        boolean pastMinorDeadline = player.minorPlayDeadlineMs() > 0L && clock.epochMillis() >= player.minorPlayDeadlineMs();
        if (deferLeaveIfFrozen(player, cleanLogout || immediateExit)) {
            return;
        }
        if (reason == ExitGameReason.EXIT_GAME_REASON_DISCONNECTED && !cleanLogout && !immediateExit
                && !pastMinorDeadline && connectionLostHoldEnabled && !nodeEvacuating()
                && !switchInFlight(player) && player.session() != null) {
            enterConnectionLostHold(player, key, true);
            return;
        }
        removePlayer(player, true);
        // 主动离开（LeaveGame）或强制立即退场（防沉迷到点下线/租约到期）= 干净登出：删位置记录；普通断线留 30 s 重连租约
        writeLeaveLocation(player, cleanLogout || immediateExit);
        log.info("玩家离场 player={} session={} reason={} 主动={} 强制立即退场={}",
                player.playerId(), key, reason, leave.getVoluntary(), immediateExit);
    }

    /**
     * gate 链路断开：取消这条链路上的进场（释放归属），移除其上全部玩家（看得见它们的人收到 51）并写回。幂等。
     * 冻结中（交出在途）的玩家只记下「断线离开」，实例保留到交出结局出来（见「跨节点换图」）；这条链路上的交出墓碑随之作废
     * （之后不会再有从它来的 PlayerLeave），跨 zone 传送里重定向帧还没定的除外（见 {@link #onPlacementWritten}）。
     */
    public void onLinkClosed(long linkId) {
        for (Iterator<PendingEnter> it = pendingEnters.values().iterator(); it.hasNext(); ) {
            PendingEnter pending = it.next();
            if (pending.session().linkId() == linkId) {
                it.remove();
                releaseClaim(pending);
            }
        }
        List<ScenePlayer> onLink = new ArrayList<>();
        for (ScenePlayer player : playersBySession.values()) {
            if (player.session().linkId() == linkId) {
                onLink.add(player);
            }
        }
        int removed = 0;
        for (ScenePlayer player : onLink) {
            if (deferLeaveIfFrozen(player, false)) {
                continue;
            }
            if (connectionLostHoldEnabled && !nodeEvacuating() && !switchInFlight(player)) {
                enterConnectionLostHold(player, player.session(), true);
                continue;
            }
            removePlayer(player, true);
            locations.disconnected(player);
            removed++;
        }
        // 跨 zone 传送里重定向帧还没定的墓碑留着：待落点写完时照常尝试发帧，链路已断就按 TF7 改回源场景重连租约（§5.5）
        transferTombstones.values().removeIf(tombstone -> tombstone.session().linkId() == linkId && !tombstone.redirectPending());
        if (!onLink.isEmpty()) {
            log.info("gate 链路断开，移除其上玩家 link={} 人数={} 冻结中待结局={}", linkId, removed, onLink.size() - removed);
        }
    }

    // ------------------------------------------------------------------ 归属：接管与失去

    /**
     * login 请本节点让出 (playerId, ownerEpoch)：别的会话要进这个角色（顶号），或上次离开的写回还没落库。
     * 持有正是这个 epoch 的实例写回并释放、通知 gate 踢掉它的会话，旁人的画面先替他留着（{@link Departed}）；
     * 还在加载中的进场取消并释放。
     * 别的 epoch（更旧或更新）一律不动：迟到的接管请求碰不到之后新进场的实例。幂等。
     * 冻结中（交出在途）的实例只记下「被请求让出」，等交出结局：没提交就照这里写回并释放、踢旧会话；已提交就释放 E+1、踢旧会话
     * （login 退避期内重试会再发，那时 E 已释放或 E+1 已释放）。交出提交后对 E+1 的让出请求在源节点什么也碰不到，由目标节点处理。
     */
    public void onTakeoverRequested(long playerId, long ownerEpoch) {
        ScenePlayer player = playersById.get(playerId);
        if (player != null && player.ownerEpoch() == ownerEpoch) {
            PlayerSwitch sw = player.switching();
            if (sw != null && sw.phase() == SwitchPhase.FREEZING) {
                sw.requestTakeover();
                log.info("冻结中被请求让出，等交出结局再处理 player={} token={} epoch={}",
                        Long.toUnsignedString(playerId), sw.token(), ownerEpoch);
                return;
            }
            endHosting(player);
            // 旁人接着显示他，先让他们看到他停在哪里
            haltMotion(player);
            if (player.moveBroadcastPending()) broadcastMove(player);
            removePlayer(player, true, false, true);
            kick(player, KICKED_BY_ANOTHER, "数据归属被新的进游戏接管");
            return;
        }
        for (Iterator<PendingEnter> it = pendingEnters.values().iterator(); it.hasNext(); ) {
            PendingEnter pending = it.next();
            if (pending.playerId() == playerId && pending.ownerEpoch() == ownerEpoch) {
                it.remove();
                releaseClaim(pending);
                sink.playerKicked(pending.session().linkId(), pending.session().sessionId(), playerId, ownerEpoch,
                        KICKED_BY_ANOTHER);
                log.info("加载中的进场被新的进游戏接管，取消并踢掉会话 player={} session={} epoch={}",
                        playerId, pending.session(), ownerEpoch);
                return;
            }
        }
        log.debug("接管请求不涉及本节点 player={} epoch={}", playerId, ownerEpoch);
    }

    /**
     * 续约报告这些归属已经不在本节点手里（epoch 被夺走、已释放或玩家已删）：对应实例的写回只会被围栏拒绝，
     * 立即移除（不写回）并踢掉会话，不让一个没有归属的实例继续被玩、被别人看见。epoch 对不上的（已离开后又进来）不动。
     * 冻结中（交出在途）的实例忽略：交出提交之后 E 当然续不上，交出结局会裁决它的去留（scene-handoff-spec §5.5）。
     */
    public void onOwnershipLost(Collection<OwnedPlayer> lost) {
        for (OwnedPlayer owned : lost) {
            ScenePlayer player = playersById.get(owned.playerId());
            if (player != null && player.ownerEpoch() == owned.ownerEpoch()) {
                if (player.frozen()) {
                    log.info("续约报告失去归属，但实例正冻结在交出中，交给交出结局裁决 player={} epoch={}",
                            Long.toUnsignedString(owned.playerId()), owned.ownerEpoch());
                    continue;
                }
                removePlayer(player, false);
                kick(player, KICKED_BY_ANOTHER, "续约发现已失去数据归属");
            }
        }
    }

    /** 新终局的同步效果与故障隔离共用准入：旧SQL快照必须先排空，原对象/归属代不得被替换。 */
    public boolean canApplyBattleInbox(ScenePlayer expected,long ownerEpoch) {
        return expected!=null&&playersById.get(expected.playerId())==expected&&expected.ownerEpoch()==ownerEpoch
                &&!expected.frozen()&&!expected.progressSaveInFlight();
    }

    /** 新终局执行发生普通异常时隔离原实体，不作正常退出/最终存盘、不ACK部分效果。 */
    public void discardUnpersistedBattleEffect(ScenePlayer expected,long ownerEpoch,RuntimeException failure) {
        ScenePlayer current=playersById.get(expected.playerId());
        if(current!=expected||expected.ownerEpoch()!=ownerEpoch)return;
        if(!canApplyBattleInbox(expected,ownerEpoch))
            throw new IllegalStateException("交出或旧存盘在途不得进入Battle效果执行及隔离移除",failure);
        // 逻辑线程不交错：本次效果尚未返回给Inbox，尚未记水位/调用requestPersist。
        // 首副作用前已经排除旧progressSave；本同步调用链不启动玩家存盘，不留下同E迟到写槽。
        log.error("战斗Inbox执行异常，原实体不存盘移除；待从SQL完整快照重载，类别={}",failure.getClass().getSimpleName());
        removePlayer(expected,false);
        kick(expected,SERVICE_UNAVAILABLE,"战斗来源执行异常，原实例已不存盘隔离");
    }

    // ------------------------------------------------------------------ 周期存盘

    /**
     * 周期存盘的一秒（每秒在逻辑线程上调一次）：{@code player_id} 对 {@code intervalSeconds} 取模等于本秒槽号的玩家到期，
     * 每人每周期恰好一次、单次工作量约为在线人数 / 周期秒数（基线 SCENE_PLAYER_SAVE_INTERVAL_SECONDS 的分槽做法）。
     * 停服开始后什么也不做。
     *
     * @return 本次提交的在线存盘数
     */
    public int saveDuePlayers(int intervalSeconds) {
        if (intervalSeconds <= 0) {
            throw new IllegalArgumentException("存盘周期必须为正: " + intervalSeconds);
        }
        long cbStart = clock.nanoTime();
        long slot = saveSecond++ % intervalSeconds;
        if (periodicSaveStopped) {
            return 0;
        }
        int submitted = 0;
        for (ScenePlayer player : playersById.values()) {
            if (Long.remainderUnsigned(player.playerId(), intervalSeconds) != slot) {
                continue;
            }
            switch (submitProgress(player)) {
                case IN_FLIGHT -> metrics.periodicSave(PeriodicSave.IN_FLIGHT);
                case UNCHANGED -> metrics.periodicSave(PeriodicSave.UNCHANGED);
                // 存储积压：这一轮余下的到期玩家都推到下个周期，不把续约 / 最终写回堵在后面。
                case DEFERRED -> metrics.periodicSave(PeriodicSave.DEFERRED);
                case WRITTEN -> {
                    metrics.periodicSave(PeriodicSave.WRITTEN);
                    submitted++;
                }
                case STOPPED -> {
                }
            }
        }
        metrics.periodicSaveCallback(clock.nanoTime() - cbStart);
        return submitted;
    }

    /**
     * 位置续期的一秒（每秒在逻辑线程上调一次）：{@code player_id} 对 {@link #LOCATION_REFRESH_SLOTS} 取模等于本秒槽号的在线玩家
     * 续一次位置记录的 TTL，每人每 {@link PlayerLocationDirectory#REFRESH_INTERVAL} 恰好一次。顺带的每秒维护：清过期的交出墓碑；
     * 过期的 226 冻结前的槽（在队检查 / 选目标）当场作废并给出结论（{@link #switchInFlight}：PRECHECK 补回 3027，RESOLVING 推 23 {3027}）。
     *
     * @return 本次续期的人数
     */
    public int refreshDueLocations() {
        purgeExpiredTombstones();
        flushDueCoalescedAssetSaves();
        long slot = locationSecond++ % LOCATION_REFRESH_SLOTS;
        List<ScenePlayer> due = new ArrayList<>();
        for (ScenePlayer player : playersById.values()) {
            if (Long.remainderUnsigned(player.playerId(), LOCATION_REFRESH_SLOTS) == slot) {
                due.add(player);
            }
            PlayerSwitch sw = player.switching();
            if (sw != null && sw.reason() == SwitchReason.TRAVEL && sw.phase() != SwitchPhase.FREEZING) {
                // 226 冻结前的槽：结果回调丢了（正常不会）而这名玩家又没再发请求时，也在槽过期后一秒内经 switchInFlight 作废并给出结论——
                // PRECHECK 补回 3027（TF17，226 的应答一定在在队检查上限 + 1 s（+ 至多一秒）内到）；RESOLVING 推 23 {3027}
                // （受理之后一定有结论，§4.4）。不靠玩家再碰一次
                switchInFlight(player);
            }
        }
        if (!due.isEmpty()) {
            locations.refresh(due);
        }
        return due.size();
    }

    /** 资产变动合并存盘窗口（1 秒内同一玩家多次货币/物品变动合并成一笔在线存盘）。 */
    public static final long ASSET_SAVE_COALESCE_MS = 1_000L;
    private final java.util.Map<Long, Long> coalescedAssetSaves = new java.util.HashMap<>();

    /**
     * 资产变动统一收口请求的 1 秒合并存盘（逻辑线程）。
     * 同一玩家在 1 秒窗口内多次变动只保留最早到期时刻，到期时经 {@link #requestKeyProgressSave} 落盘。
     */
    public void requestCoalescedAssetSave(long playerId) {
        if (periodicSaveStopped || playerId == 0L || !playersById.containsKey(playerId)) {
            return;
        }
        long dueMs = clock.epochMillis() + ASSET_SAVE_COALESCE_MS;
        coalescedAssetSaves.putIfAbsent(playerId, dueMs);
    }

    /** 冲刷所有到期（>= 1 秒）的资产变动合并存盘请求，返回本次触发存盘的玩家数。 */
    public int flushDueCoalescedAssetSaves() {
        if (periodicSaveStopped || coalescedAssetSaves.isEmpty()) {
            return 0;
        }
        long nowMs = clock.epochMillis();
        int triggered = 0;
        var it = coalescedAssetSaves.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            if (nowMs < entry.getValue()) {
                continue;
            }
            it.remove();
            ScenePlayer player = playersById.get(entry.getKey());
            if (player != null) {
                requestKeyProgressSave(player);
                triggered++;
            }
        }
        return triggered;
    }

    /** 一次立即存盘请求的结局（{@link #requestSave}）。 */
    public enum SaveRequest {
        /** 已提交在线存盘，结局回来后更新落库快照。 */
        WRITTEN,
        /** 与最近一次确认落库的快照相同：库里已是此刻的样子，不写。 */
        UNCHANGED,
        /** 已有一次在线存盘在途（它的快照可能不含最新改动，回来后下次请求 / 下个周期再比）。 */
        IN_FLIGHT,
        /** 存储积压，没提交。 */
        DEFERRED,
        /** 已停服或该实例已不在本节点，没提交。 */
        STOPPED
    }

    /**
     * 立刻为这个玩家提交一次在线存盘（不等周期）：资产通道记账后要尽快落盘、据实回报 durable（基线 SavePlayerToRedis）。
     * 规则同周期存盘（同一玩家至多一个在途、与落库快照相同且没有待落库的审计记录就不写、存储积压就不提交），只是不按槽号。
     * 冻结中（交出在途）回 {@link SaveRequest#IN_FLIGHT}：那笔交出就是它的写（scene-handoff-spec §5.5）。
     */
    public SaveRequest requestSave(ScenePlayer player) {
        if (periodicSaveStopped || playersById.get(player.playerId()) != player) {
            return SaveRequest.STOPPED;
        }
        return submitProgress(player);
    }

    private SaveRequest submitProgress(ScenePlayer player) {
        if (player.progressSaveInFlight() || player.frozen()) {
            // 冻结中：交出事务写的就是冻结快照，同一玩家不再提交第二笔写
            return SaveRequest.IN_FLIGHT;
        }
        long t0 = clock.nanoTime();
        PlayerSave snapshot = player.toSave();
        long t1 = clock.nanoTime();
        metrics.saveStage(SceneMetrics.SaveStage.ASSEMBLE, t1 - t0);
        boolean unchanged = snapshot.equals(player.lastPersisted());
        metrics.saveStage(SceneMetrics.SaveStage.DIRTY_CHECK, clock.nanoTime() - t1);
        if (unchanged && (auditOutboxBuffer == null || !auditOutboxBuffer.hasPending(player.playerId()))) {
            return SaveRequest.UNCHANGED;
        }
        if (!repository.acceptsProgress()) {
            return SaveRequest.DEFERRED;
        }
        writeProgress(player, snapshot);
        return SaveRequest.WRITTEN;
    }

    /** 提交一笔在线存盘，这名玩家排着的审计记录随它进同一个事务。 */
    private void writeProgress(ScenePlayer player, PlayerSave snapshot) {
        SaveAudit audit = auditFor(snapshot);
        player.setProgressSaveInFlight(true);
        repository.saveProgress(snapshot, audit, result -> onProgressSaved(player, snapshot, result, audit.upToSeq()));
    }

    private SaveAudit auditFor(PlayerSave snapshot) {
        return auditOutboxBuffer == null ? SaveAudit.NONE : auditOutboxBuffer.capture(snapshot);
    }

    private void discardAudit(long playerId) {
        if (auditOutboxBuffer != null) {
            auditOutboxBuffer.discard(playerId);
        }
    }

    /** 在线存盘的结局（逻辑线程）。实例可能已经离场（离场不等在途的在线存盘），那就只清在途标记。 */
    private void onProgressSaved(ScenePlayer player, PlayerSave snapshot, ProgressResult result, long auditUpToSeq) {
        player.setProgressSaveInFlight(false);
        ScenePlayer current = playersById.get(player.playerId());
        if (current != null && current != player && current.ownerEpoch() == player.ownerEpoch()) {
            // 写槽只在同一归属代内移交；旧 epoch 的回调不能改变新 owner 的持久化基准或在途状态。
            player = current;
            player.setProgressSaveInFlight(false);
        }
        switch (result) {
            case SAVED -> {
                player.markPersisted(snapshot);
                if (auditOutboxBuffer != null) {
                    auditOutboxBuffer.committed(player.playerId(), auditUpToSeq);
                }
                if (playersById.get(player.playerId()) == player) {
                    // 快路径销账（scene-battle-spec §7.12，D19）：账本条目此刻已在落库快照里的逐条销账
                    battle.onPersisted(this, player);
                    // 收件箱：落盘之后才确认的快路径（结局此刻已在落库快照里的，确认掉）
                    inbox.onPersisted(this, player);
                    // 挂机月卡：存档提交后同步 Redis 投影并在失败时自愈
                    if (afkPassService != null) {
                        afkPassService.onSaveCommitted(player, snapshot.afkPassExpiresAt());
                    }
                    if (pendingKeyProgressSaves.remove(player.playerId())) {
                        requestKeyProgressSave(player);
                    }
                }
            }
            case FAILED -> {
                // 失败不等于没写进去（提交阶段断连时结局未知）：库里是什么不再确定，作废比对基准，下个周期无条件重写。
                player.markPersisted(null);
                log.warn("在线存盘失败，下个周期按最新状态重写 player={} epoch={}", player.playerId(), player.ownerEpoch());
            }
            case FENCED -> {
                // 归属已被夺走（epoch 变了）或已释放：实例写回只会被拒，按续约发现失去归属处理。离场后才回来的不动。
                // 冻结中的不踢：冻结前就在途的在线存盘晚于交出提交时当然被拒，交出结局会裁决去留（scene-handoff-spec §5.5）。
                if (playersById.get(player.playerId()) == player) {
                    if (player.frozen()) {
                        log.info("冻结前在途的在线存盘被围栏拒绝，交给交出结局裁决 player={} epoch={}",
                                Long.toUnsignedString(player.playerId()), player.ownerEpoch());
                        return;
                    }
                    removePlayer(player, false);
                    kick(player, KICKED_BY_ANOTHER, "在线存盘被归属围栏拒绝（已失去数据归属）");
                }
            }
        }
    }

    /**
     * 通知 gate 踢掉这个实例的会话：gate 推 23 {@code TipInfoMessage{tipId}} 后断开（按会话当前绑定的 epoch 过滤）。
     * 顶号 / 失去归属用 2017；交出结局无法确认用 3023（scene-handoff-spec §5.5）。
     */
    private void kick(ScenePlayer player, int tipId, String reason) {
        if (player.session() == null) {
            return;
        }
        sink.playerKicked(player.session().linkId(), player.session().sessionId(), player.playerId(),
                player.ownerEpoch(), tipId);
        log.warn("踢出玩家 player={} session={} epoch={} tip={} 原因={}", player.playerId(), player.session(),
                player.ownerEpoch(), tipId, reason);
    }

    /**
     * 移出场景（看得见它的人收到 51，离开者什么也收不到）并按需写回，顺序同基线退出流程：
     * 先停下（速度清零，StopMotionForExit）→ 离开场景（51）→ 写回此刻的位置（含 z）。
     * 外推与写回在同一线程上，停下之后到写回之间不会再被推；实例移出后不在任何场景的玩家列表里，此后不再外推，
     * 迟到的移动输入按会话找不到它、直接丢弃，写回的状态不会再变。
     * 冻结中（交出在途）的实例被别的路径移出（同会话换角色、被更高 epoch 的进场接替）时，把那次换图标成「已移出」：
     * 交出结局出来后只做收尾（见 {@link #onHandedOff}）。交出结局自己的收尾先摘掉换图状态再移除，不会走到这里的标记。
     */
    private void removePlayer(ScenePlayer player, boolean save) {
        removePlayer(player, save, false, false);
    }

    /**
     * @param keepAudit   未落库的改动由同一玩家的新实例接着存，审计队列留给它
     * @param keepPicture 他多半马上回来：不当场发 51，旁人的画面替他留着（{@link Departed}）
     */
    private void removePlayer(ScenePlayer player, boolean save, boolean keepAudit, boolean keepPicture) {
        if (save) beginFinalExit(player);
        PlayerSwitch sw = player.switching();
        evacuationRetries.forget(player);
        if (sw == null || sw.phase() != SwitchPhase.FREEZING) evacuationsInFlight.remove(player);
        if (sw != null && sw.phase() == SwitchPhase.FREEZING) {
            sw.detach();
        }
        player.stopMotion();
        teamFollowCoordinator.onPlayerRemoved(this, player);
        List<ScenePlayer> watchers = leaveScene(player);
        playersById.remove(player.playerId(), player);
        pendingKeyProgressSaves.remove(player.playerId());
        if (player.session() != null) {
            playersBySession.remove(player.session(), player);
        }
        playersByEntity.remove(player.entity(), player);
        if (keepPicture) {
            departed.put(player.playerId(), new Departed(player, player.toActorCreate(), new LinkedHashSet<>(watchers),
                    clock.nanoTime() + DEPARTED_PICTURE_NANOS));
        } else {
            broadcast(watchers, destroyMessage(player));
        }
        // 这里只补发此前player_state已确认的资产前缀；TX1接管凭据不提升persistedState。
        if (save) inbox.onLeaving(this, player);
        // 最终存档已带走的不在队列里了；还剩下的，对应的改动不会再落库
        if (!keepAudit) discardAudit(player.playerId());
    }

    /** 先冻结并建立墓碑，再发SQL/移出索引；持久接管以前保留唯一原快照。 */
    private void beginFinalExit(ScenePlayer player) {
        FinalKey key=new FinalKey(player.playerId(),player.ownerEpoch());
        if(finalizing.containsKey(key)) return;
        player.stopMotion();PlayerSave snapshot=player.toSave();
        // 离场快照随最终存档提交，先请求再取走整个审计队列
        snapshots.capture(snapshot,PlayerSnapshots.Cause.LOGOUT);
        beginFinalExitSnapshot(snapshot,auditOutboxBuffer==null?SaveAudit.NONE:auditOutboxBuffer.take(snapshot));
    }
    private void beginFinalExitSnapshot(PlayerSave snapshot,SaveAudit audit) {
        FinalKey key=new FinalKey(snapshot.playerId(),snapshot.ownerEpoch());
        if(finalizing.containsKey(key)) return;
        FinalExit exit=new FinalExit(snapshot);
        finalizing.put(key,exit);
        for(var iterator=pendingEnters.entrySet().iterator();iterator.hasNext();) {
            PendingEnter pending=iterator.next().getValue();
            if(pending.playerId()==key.playerId() && pending.ownerEpoch()==key.epoch()) {
                iterator.remove();
                sink.enterResult(pending.session().linkId(),pending.session().sessionId(),key.playerId(),key.epoch(),ENTER_FAILED);
            }
        }
        try {repository.saveFinal(snapshot,audit,result->onFinalRegistered(key,exit,result));}
        catch(RuntimeException failure) {log.error("最终接管投递异常，冻结快照保留且退出不报成功 epoch={}",key.epoch(),failure);}
    }
    private void onFinalRegistered(FinalKey key,FinalExit expected,PlayerRepository.FinalSaveRegistration result) {
        if(finalizing.get(key)!=expected) return;
        if(result instanceof PlayerRepository.FinalSaveRegistration.Durable durable) {
            var receipt=durable.receipt();
            if(receipt.playerId()!=key.playerId() || receipt.ownerEpoch()!=key.epoch() || receipt.saveSeq()!=1) {
                log.error("最终保存回执身份错误，保留冻结状态 epoch={}",key.epoch());return;
            }
            expected.receipt=receipt;expected.snapshot=null;expected.applied=durable.applied();
            if(expected.earlyApplied!=null) onFinalApplied(expected.earlyApplied);
            retireFinalExit(key);
        } else if(result instanceof PlayerRepository.FinalSaveRegistration.Fenced) {
            // 新代已经取得权威；旧payload绝不能改绑新E重放。
            expected.snapshot=null;expected.applied=true;retireFinalExit(key);
        } else {
            log.error("最终退出尚未完成，冻结原状态保留 epoch={} result={}",key.epoch(),result.getClass().getSimpleName());
        }
    }
    /** 独立SQL完成通知；不改变资产durable基准，也不操作新E玩家。 */
    public void onFinalApplied(com.game.player.store.PlayerStore.FinalSaveReceipt receipt) {
        FinalKey key=new FinalKey(receipt.playerId(),receipt.ownerEpoch());FinalExit exit=finalizing.get(key);
        if(exit==null || receipt.status()!=com.game.player.store.PlayerStore.FinalSaveStatus.APPLIED || receipt.saveSeq()!=1) return;
        if(exit.receipt==null){exit.earlyApplied=receipt;return;}
        if(!exit.receipt.sourceInstance().equals(receipt.sourceInstance())
                || !exit.receipt.payloadDigest().equals(receipt.payloadDigest())) {
            log.error("最终SQL完成通知与接管凭据不符，不能回收墓碑 epoch={}",key.epoch());return;
        }
        exit.applied=true;retireFinalExit(key);
    }
    private void retireFinalExit(FinalKey key) {
        FinalExit exit=finalizing.get(key);
        if(exit!=null && exit.applied && exit.snapshot==null && !loadsInFlight.containsKey(key)) finalizing.remove(key,exit);
        completeTradeDrain(key);
    }

    /** 固定(player,E)排空，不操作后来的E；SQL收据尚未落库时持久交易锁仍拦新加载。 */
    public void drainForTrade(long playerId,long epoch,Runnable drained) {
        Objects.requireNonNull(drained);
        FinalKey key=new FinalKey(playerId,epoch);
        tradeDrains.computeIfAbsent(key,ignored->new ArrayList<>()).add(drained);
        for(var iterator=pendingEnters.entrySet().iterator();iterator.hasNext();) {
            var pending=iterator.next().getValue();
            if(pending.playerId()==playerId && pending.ownerEpoch()==epoch) {
                iterator.remove();
                sink.enterResult(pending.session().linkId(),pending.session().sessionId(),playerId,epoch,ENTER_FAILED);
            }
        }
        ScenePlayer player=playersById.get(playerId);
        if(player!=null && player.ownerEpoch()==epoch) {
            endHosting(player);
            removePlayer(player,true);
            kick(player,ENTER_FAILED,"角色寄售排空");
        }
        completeTradeDrain(key);
    }
    private void completeTradeDrain(FinalKey key) {
        if(loadsInFlight.containsKey(key)) return;
        var finalExit=finalizing.get(key);
        // 已持久接管才能登记排空ACK；SQL完成仍由存储层实际APPLIED判断，不在这里伪造。
        if(finalExit!=null && finalExit.snapshot!=null) return;
        ScenePlayer player=playersById.get(key.playerId());
        if(player!=null && player.ownerEpoch()==key.epoch()) return;
        var callbacks=tradeDrains.remove(key);
        if(callbacks==null) return;
        for(var callback:callbacks) {
            try{callback.run();}
            catch(RuntimeException failure){log.error("角色排空证明投递失败，SQL交易锁保留 epoch={}",key.epoch(),failure);}
        }
    }
    public int unconfirmedFinalExits(){return (int)finalizing.values().stream().filter(exit->exit.snapshot!=null).count();}

    /**
     * 回合制战斗冻结解除之后（{@code PlayerBattleService} 解冻的唯一入口调）：之前因为战斗延后的收件箱检查立即重查（mmorpg 设计 §7.3 第 4 条）。
     * 逻辑线程上调用。
     */
    public void battleFreezeCleared(ScenePlayer player) {
        inbox.onBattleFreezeCleared(this, player);
        wakeAssetsOnUnfrozen.accept(player);
    }

    private MessageContent destroyMessage(ScenePlayer player) {
        return push(ids.notifyActorDestroy(), ActorDestroyS2C.newBuilder().setEntity(player.entity()).build());
    }

    // ------------------------------------------------------------------ 停服 / 失去节点号

    public boolean nodeEvacuating() { return nodeEvacuation != null; }

    public NodeEvacuation nodeEvacuation() { return nodeEvacuation; }

    /** 不先销毁玩家；交出仍由既有 SQL 事务确认，新进场立即失败并释放认领。 */
    public void beginNodeEvacuation(NodeEvacuation.Cause cause, java.time.Duration budget) {
        long now = clock.nanoTime();
        nodeEvacuation = nodeEvacuation == null ? NodeEvacuation.begin(cause, now, budget)
                : nodeEvacuation.upgrade(cause, now, budget);
        acceptingEnters = false;
        for (PendingEnter pending : List.copyOf(pendingEnters.values())) {
            failEnter(pending, "本节点开始疏散");
        }
        pendingEnters.clear();
        for (Scene scene : scenes.values()) {
            if (!scene.draining()) scene.beginDrain(DrainCause.NODE, now);
        }
        publishChannels();
        drainStep();
    }

    /** 只有原运维疏散可撤销；停服或身份冲突不能被迟到的撤销标记重新打开。 */
    public boolean endNodeEvacuation() {
        if (nodeEvacuation == null || nodeEvacuation.cause() != NodeEvacuation.Cause.ADMIN) return false;
        nodeEvacuation = null;
        acceptingEnters = true;
        for (Scene scene : scenes.values()) {
            if (scene.drainCause() == DrainCause.NODE) scene.stopDraining();
        }
        evacuationRetries.clearPlayers();
        long version = appliedPlanVersion;
        if (version != 0) {
            appliedPlanVersion = 0;
            applyChannelPlan(version, latestChannelPlan);
        }
        publishChannels();
        return true;
    }

    /** 包含尚未冲刷的 gate 帧与还没回话的托管落点，不能只凭玩家实体已经移出就宣称排空。 */
    public boolean nodeEvacuated() {
        return playersById.isEmpty() && pendingEnters.isEmpty() && transfersInFlight == 0
                && evacuationsInFlight.isEmpty() && hostedPlacementsInFlight == 0
                && travelFramesPending() == 0 && sink.pendingTransferWrites() == 0;
    }

    /** 不再接收新玩家（节点号租约丢失时）：已在场的玩家照常服务直到离开。 */
    public void stopAcceptingEnters() {
        acceptingEnters = false;
    }

    /** 身份恢复且已同步计划后调用；节点疏散中的拒绝接客不被恢复回调撤销。 */
    public void resumeAcceptingEnters() {
        if (!nodeEvacuating() && !periodicSaveStopped) acceptingEnters = true;
    }

    /**
     * 停服：拒绝新进场、取消加载中的进场（释放归属）、把在场玩家全部写回并释放、清空（不再给客户端发消息）。
     * 返回写回人数。之后 {@link #step()} 没有玩家可推，是空操作。
     * 冻结中（交出在途）的玩家照常提交写回 E：与在途交出谁先提交都安全（写回先 → 交出被围栏拒；交出先 → 写回被拒，
     * 结局回到逻辑线程时释放新 epoch，scene-handoff-spec §5.2、§5.5）。这笔释放在本方法返回之后才提交，所以停服流程在关存储线程池
     * 之前要等在途交出 / 探测的结局处理完（{@code SceneShutdown} → {@code StoragePlayerRepository.awaitTransfersSettled}），
     * 否则它撞上已关闭的池被拒、E+1 悬空到租约过期；逻辑线程先停的（投递被拒）由存储线程代为释放。
     * 跨 zone 传送（批次 5.4）的冻结中玩家同样照常提交写回 E：交出并释放先提交则写回被拒、什么都不用释放。已交出、重定向帧还没定的旅客
     * （{@link #travelFramesPending()}）的墓碑留着：逻辑线程还在时待落点写完照常发帧；逻辑线程先停的客户端收不到 124（TF16，5.5 的收敛谓词等它归零）。
     */
    public int shutdown() {
        acceptingEnters = false;
        evacuationRetries.clear();
        evacuationsInFlight.entrySet().removeIf(entry -> entry.getValue().phase() != SwitchPhase.FREEZING);
        periodicSaveStopped = true;
        for (PendingEnter pending : pendingEnters.values()) {
            releaseClaim(pending);
        }
        pendingEnters.clear();
        channelCooldownWrites.clear();
        departed.clear();
        transferTombstones.values().removeIf(tombstone -> !tombstone.redirectPending());
        List<ScenePlayer> all = List.copyOf(playersById.values());
        for (ScenePlayer player : all) {
            PlayerSwitch sw = player.switching();
            if (sw != null && sw.phase() == SwitchPhase.FREEZING) {
                sw.detach();
            }
            beginFinalExit(player);
            // 同离场路径，只确认此前已落player_state的前缀，不把最终意图登记当资产耐久。
            inbox.onLeaving(this, player);
        }
        playersById.clear();
        playersBySession.clear();
        playersByEntity.clear();
        for (Scene scene : scenes.values()) {
            scene.clear();
            metrics.scenePlayers(scene.configId(), 0);
        }
        return all.size();
    }

    // ------------------------------------------------------------------ 查询与下行（包内给请求处理用）

    ScenePlayer playerBySession(SessionKey key) {
        return playersBySession.get(key);
    }

    /** 本世界的指标出口（包内给请求分发计冻结闸的拒绝 / 丢弃用）。 */
    SceneMetrics metrics() {
        return metrics;
    }

    /** 跨 zone 传送的装配（包内给 226 的处理器用：本 zone 号、是否启用、时限）。 */
    ZoneTravel zoneTravel() {
        return zoneTravel;
    }

    /** 按 player_id 找本节点上的玩家（已进场的实例；加载中的不算）；没有为 null。 */
    public ScenePlayer playerById(long playerId) {
        assertLogicThread();
        return playersById.get(playerId);
    }

    /** 玩家存储入口（供改名等需要原子目录更新的场景服务调用；须只接收逻辑线程回调）。 */
    public PlayerRepository repository() {
        return repository;
    }

    /** 按场景实体号找本节点上的玩家（任意场景）；没有为 null。 */
    public ScenePlayer playerByEntity(long entity) {
        return playersByEntity.get(entity);
    }

    /** 给本人下发一条消息（经它所在 gate 链路的会话）。断线保留/离线托管已摘除会话时静默跳过。 */
    public void sendTo(ScenePlayer player, MessageContent content) {
        SessionKey session = player.session();
        if (session == null) {
            return;
        }
        sendToSession(session, content);
    }

    /**
     * 给某条 gate 链路上的某个会话下发一条消息，不要求本节点上有对应的玩家实例。只给请求分发用：派发前就丢弃的请求
     * （会话不在本节点或还在加载、player_id 与会话不符等）此刻没有可用的实例，回执按转发帧自己的 (链路, 会话) 原路送回，
     * 与正常应答的寻址相同（正常应答经 {@link #sendTo} 发往实例的会话，而实例正是按这个键查到的）；
     * gate 侧照常按会话当前的场景绑定过滤（{@code ClientDispatcher.onToClient}），链路已断开时由 {@link ClientSink} 丢弃。逻辑线程上调用。
     */
    void sendToSession(SessionKey session, MessageContent content) {
        sink.send(session.linkId(), List.of(session.sessionId()), content);
    }

    /** 场景 lane 确定未执行：通知 gate 把白名单请求放回队头按 >=200ms 间隔重投。 */
    void sendRetryLater(SessionKey session, long playerId, long requestId, int messageId) {
        sink.retryLater(session.linkId(), session.sessionId(), playerId, requestId, messageId);
    }

    /**
     * 回合制战斗备战即停步（scene-battle-spec §7.5 第 3 步，D5）：速度清零并置速度脏位，原先在动时旁人当场收到零速 133，下一个同步帧仍收到 66。
     * 与跨节点换图冻结的停步同一做法（{@link #freeze}）。逻辑线程上调用。
     */
    public void haltForBattle(ScenePlayer player) {
        haltMotion(player);
    }

    /** 本节点在场玩家的快照（逻辑线程上调用；遍历时可以改集合）。 */
    public List<ScenePlayer> playersSnapshot() {
        return new ArrayList<>(playersById.values());
    }

    /**
     * 发给自己和看得见自己的人（70 SkillUsed、33 SkillInterrupted）。基线的收件人不含施法者本人，Java 版含本人
     * （PARITY「70 收件人」行：客户端只按 70 播特效、33 只记日志），「视野内」换成兴趣列表。
     */
    public void broadcastToSelfAndWatchers(ScenePlayer player, MessageContent content) {
        Set<ScenePlayer> watchers = player.scene().watchers(player);
        List<ScenePlayer> recipients = new ArrayList<>(watchers.size() + 1);
        recipients.add(player);
        recipients.addAll(watchers);
        broadcast(recipients, content);
    }

    /** 向本节点所有在线玩家广播推送（如神秘商人 316 出现公告）。 */
    public void broadcastToAllPlayers(MessageContent content) {
        broadcast(playersById.values(), content);
    }

    /** 按链路分组，同一链路上的会话合成一帧下发；离线托管实体无活会话时静默跳过，避免刷屏与无效序列化。 */
    private void broadcast(Collection<ScenePlayer> recipients, MessageContent content) {
        if (recipients.isEmpty()) {
            return;
        }
        Map<Long, List<Integer>> sessionsByLink = new LinkedHashMap<>();
        for (ScenePlayer recipient : recipients) {
            SessionKey session = recipient.session();
            if (session == null) {
                continue;
            }
            sessionsByLink.computeIfAbsent(session.linkId(), k -> new ArrayList<>())
                    .add(session.sessionId());
        }
        sessionsByLink.forEach((linkId, sessionIds) -> sink.send(linkId, sessionIds, content));
    }

    // ------------------------------------------------------------------ 挂机月卡 / 断线保留离线托管 / 组队跟随桥接

    /** 关键进度变动（开通/GM 设置挂机月卡等）后立即提交一次在线存盘；若已有在途写则挂起待补存标记，完工后立刻跟进。 */
    public void requestKeyProgressSave(ScenePlayer player) {
        if (player == null || periodicSaveStopped || player.frozen()
                || playersById.get(player.playerId()) != player) {
            return;
        }
        if (player.progressSaveInFlight()) {
            pendingKeyProgressSaves.add(player.playerId());
            return;
        }
        pendingKeyProgressSaves.remove(player.playerId());
        if (!repository.acceptsProgress()) {
            return;
        }
        writeProgress(player, player.toSave());
    }

    /** 客户端发送 TeamFollowC2S：声明跟随（挂意图并刷新组队检查）或暂离（摘意图并立刻停止驱动）。 */
    void handleTeamFollow(ScenePlayer player, boolean follow) {
        metrics.teamFollowEvent(follow ? TeamFollowEvent.INTENT_CLIENT_FOLLOW : TeamFollowEvent.INTENT_CLIENT_LEAVE);
        log.info("[PlayerTeam] metric=team_follow_intent follow={} player_id={}", follow, Long.toUnsignedString(player.playerId()));
        teamFollowCoordinator.setFollowIntent(this, player, follow);
        if (follow) {
            teamFollow.onRefresh(this, player, true);
        }
    }

    public long currentFrame() {
        return frame;
    }

    public SceneNavigation navigationFor(Scene scene) {
        return tables.navigation(scene.configId());
    }

    public void relocateTeamFollower(ScenePlayer follower, Vec3 target) {
        follower.scene().relocate(follower, target);
    }

    /** 不再带着他走，往后由他的客户端自己走：位移校验从此刻的位置算起，带走期间挂着的瞬移落位等待作废。 */
    public void resumeClientMovement(ScenePlayer follower) {
        voidTeleportSettle(follower);
        follower.moveGuard().correctAnchor(follower.position());
    }

    public void sendTeamFollowState(ScenePlayer follower, com.game.proto.TeamFollowStateS2C state) {
        sendTo(follower, push(ids.notifyTeamFollowState(), state));
    }

    public void broadcastTeamFollowMove(ScenePlayer follower) {
        Set<ScenePlayer> watchers = follower.scene().watchers(follower);
        List<ScenePlayer> recipients = new ArrayList<>(watchers.size() + 1);
        recipients.add(follower);
        recipients.addAll(watchers);
        broadcast(recipients, push(ids.notifyActorMove(), follower.toActorMove(clock.epochMillis())));
    }

    /**
     * 同一队形同一 tick 的移动合并广播（对齐主仓 2026-11-12 组队跟随收尾）：
     * 按每个接收者需要收到的队员子集分组，1 人发 133 {@code ActorMoveS2C}，多人按队形顺序合并为 1 条 135 {@code ActorMoveListS2C}；
     * 离线托管无活会话的接收者静默跳过。
     */
    public void broadcastTeamFollowMoves(List<ScenePlayer> followers) {
        if (followers.isEmpty()) {
            return;
        }
        if (followers.size() == 1) {
            broadcastTeamFollowMove(followers.getFirst());
            return;
        }
        long nowMs = clock.epochMillis();
        List<com.game.proto.ActorMoveS2C> moves = new ArrayList<>(followers.size());
        Map<ScenePlayer, List<Integer>> byRecipient = new LinkedHashMap<>();
        for (int i = 0; i < followers.size(); i++) {
            ScenePlayer f = followers.get(i);
            moves.add(f.toActorMove(nowMs));
            if (f.session() != null) {
                byRecipient.computeIfAbsent(f, k -> new ArrayList<>(followers.size())).add(i);
            }
            for (ScenePlayer watcher : f.scene().watchers(f)) {
                if (watcher.session() != null) {
                    byRecipient.computeIfAbsent(watcher, k -> new ArrayList<>(followers.size())).add(i);
                }
            }
        }
        if (byRecipient.isEmpty()) {
            return;
        }
        // 按接收到的下标子集再归并链路广播，同一组观众共享一次编码与发帧
        Map<List<Integer>, List<ScenePlayer>> groups = new LinkedHashMap<>();
        byRecipient.forEach((recipient, indices) ->
                groups.computeIfAbsent(indices, k -> new ArrayList<>()).add(recipient));
        groups.forEach((indices, recipients) -> {
            if (indices.size() == 1) {
                broadcast(recipients, push(ids.notifyActorMove(), moves.get(indices.getFirst())));
            } else {
                ActorMoveListS2C.Builder batch = ActorMoveListS2C.newBuilder();
                for (int idx : indices) {
                    batch.addMoves(moves.get(idx));
                }
                broadcast(recipients, push(ids.notifyActorMoveList(), batch.build()));
            }
        });
    }

    private void enterConnectionLostHold(ScenePlayer player, SessionKey lostSession, boolean triggerKeySave) {
        if (lostSession != null) {
            playersBySession.remove(lostSession, player);
        }
        haltMotion(player);
        ConnectionLostHold.State hold = new ConnectionLostHold.State(clock.nanoTime(), lostSession);
        player.enterConnectionLostHold(hold);
        // 月卡只在这一刻看一次：之后才开出来的月卡管下一次断线
        if (ConnectionLostHold.passCoversHosting(player.afkPassExpiresAt(), player.minorPlayDeadlineMs(), clock.epochMillis())) {
            startHosting(player, hold);
        }
        if (triggerKeySave) {
            requestKeyProgressSave(player);
        }
        log.info("玩家进入断线保留 player={} hosting={} afk_expires_at={}",
                Long.toUnsignedString(player.playerId()), hold.hostingStarted(), player.afkPassExpiresAt());
    }

    private void startHosting(ScenePlayer player, ConnectionLostHold.State hold) {
        long nowSec = Math.floorDiv(clock.epochMillis(), 1000L);
        hold.startHosting(nowSec);
        metrics.hostedRole(HostedRoleEvent.STARTED);
        com.game.scene.afkpass.AfkPassService.onHostingStarted(this, player, nowSec);
        recordHosting(player, player.ownerEpoch());
        if (afkPassService != null) {
            afkPassService.refreshProjection(player);
        }
        // 已确认不在队里的没有可跟的人；还没读到组队关系的先挂上意图，读到时立即接到队长身后。
        // 队长也挂：托管期间队长被转让，刷新到达后他就跟上新队长。
        if (!player.teamMembershipKnown() || player.teamId() != 0) {
            metrics.teamFollowEvent(TeamFollowEvent.INTENT_OFFLINE_HOSTING);
            log.info("[PlayerTeam] metric=team_follow_intent follow=true source=offline_hosting player_id={}",
                    Long.toUnsignedString(player.playerId()));
            teamFollowCoordinator.setFollowIntent(this, player, true);
            if (!teamFollowCoordinator.isDriven(player) && !player.confirmedTeamLeader()) {
                teamFollow.onRefresh(this, player, true);
            }
        }
    }

    /** 续在场心跳并重写归位信息。归位要凭完整的准入原件替他进场，没有原件的（单测）只续心跳。 */
    private void recordHosting(ScenePlayer player, long ownerEpoch) {
        hostedPlacements.renewPresence(player.playerId());
        RoleAdmissionIdentity admission = player.admission();
        if (admission != null) {
            hostedPlacements.writeHoming(player.playerId(), new HostedRoles.Homing(admission.getZoneId(), ownerEpoch,
                    admission.getOwnerRevision(), admission.getSessionId(), player.loginGeneration(),
                    player.afkPassExpiresAt(), player.minorPlayDeadlineMs()));
        }
    }

    /**
     * 托管到此为止，之后不要再替他归位：重连了、到期了、被新的登录接管了、要卖掉了。
     * 失去归属、停服和搬走的不调：他还该被托管，记录留给归位对账。
     */
    private void endHosting(ScenePlayer player) {
        ConnectionLostHold.State hold = player.connectionLostHold();
        if (hold != null && hold.hostingStarted()) {
            hostedPlacements.end(player.playerId());
        }
    }

    /**
     * 1 秒周期巡检：让出归属后没回来的给旁人补 51、断线保留 / 离线托管到期退出、20s 托管在场心跳与归位信息、60s 月卡投影刷新、
     * 15s 错峰跟随重查。返回到期退出的人数。
     */
    public int sweepConnectionLostHolds() {
        long nowMs = clock.epochMillis();
        retryAccountStage1TradableSyncs(nowMs);
        long nowNanos = clock.nanoTime();
        departed.values().removeIf(left -> {
            if (nowNanos - left.expiresAtNanos() < 0) return false;
            broadcast(left.watchers(), destroyMessage(left.actor()));
            return true;
        });
        long nowSec = Math.floorDiv(nowMs, 1000L);
        teamFollow.sweepScheduledReads(this);
        int exited = 0;
        for (ScenePlayer player : new ArrayList<>(playersById.values())) {
            ConnectionLostHold.State hold = player.connectionLostHold();
            if (hold == null) {
                continue;
            }
            long heldSec = TimeUnit.NANOSECONDS.toSeconds(Math.max(0L, nowNanos - hold.lostAtNanos()));
            boolean offlineHosted = player.offlineHosted(nowMs);
            if (ConnectionLostHold.shouldExit(heldSec, offlineHosted, player.minorPlayDeadlineMs(), nowMs)) {
                if (hold.hostingStarted()) {
                    metrics.hostedRole(HostedRoleEvent.EXPIRED);
                }
                com.game.scene.afkpass.AfkPassService.onHostingEnded(this, player, nowSec, false);
                endHosting(player);
                removePlayer(player, true);
                locations.disconnected(player);
                exited++;
                continue;
            }
            if (offlineHosted) {
                if (nowSec - hold.lastPresenceHeartbeatSec() >= ConnectionLostHold.HOSTED_PRESENCE_HEARTBEAT_SECONDS) {
                    hold.setLastPresenceHeartbeatSec(nowSec);
                    recordHosting(player, player.ownerEpoch());
                }
                if (afkPassService != null
                        && nowSec - hold.lastProjectionRefreshSec() >= com.game.scene.afkpass.AfkPassRules.PROJECTION_REFRESH_PERIOD_SECONDS) {
                    hold.setLastProjectionRefreshSec(nowSec);
                    afkPassService.refreshProjection(player);
                }
                if (needsHostedFollowRecheck(player) && ConnectionLostHold.isHostedFollowRecheckDue(player.playerId(), nowSec)) {
                    metrics.teamFollowEvent(TeamFollowEvent.RECHECK_HOSTING_HEARTBEAT);
                    log.debug("[PlayerTeam] metric=team_follow_recheck reason=hosting_heartbeat player_id={}",
                            Long.toUnsignedString(player.playerId()));
                    teamFollow.onRefresh(this, player, true);
                }
            }
        }
        return exited;
    }

    /** 托管中想跟却没接在队长身后：已确认不在队里的没有可跟的人，自己是队长的也不查。战斗、交接、换图在途由跟随检查自己挡。 */
    private boolean needsHostedFollowRecheck(ScenePlayer player) {
        return (!player.teamMembershipKnown() || player.teamId() != 0) && !player.confirmedTeamLeader()
                && teamFollowCoordinator.wantsFollow(player.playerId()) && !teamFollowCoordinator.isDriven(player);
    }

    /** 异步向玩家库同步并占坑账号级阶段一 60 份可交易配额（逻辑线程调用，不阻塞场景主循环）。 */
    public void syncAccountStage1Tradable(ScenePlayer player, long nowMs) {
        if (player == null || !repository.supportsAccountStage1TradableSync()) {
            return;
        }
        if (playersById.get(player.playerId()) != player || player.accountStage1TradableSyncInFlight()) {
            return;
        }
        var ledger = player.clientRequestLedger();
        int desired = ledger.materialReward().getMigratedToV2()
                ? Math.min(ledger.materialReward().getTradableEarnedTotal(),
                com.game.scene.player.PlayerClientRequestLedger.TRADABLE_LIFETIME_LIMIT)
                : 0;
        player.mergeAccountStage1TradableUsed(desired);
        player.setAccountStage1TradableSyncInFlight(true);
        long playerId = player.playerId();
        repository.syncAccountStage1Tradable(playerId, desired,
                outcome -> onAccountStage1TradableSynced(playerId, player, desired, outcome, nowMs));
    }

    private void onAccountStage1TradableSynced(long playerId, ScenePlayer expectedPlayer, int desiredCharTotal,
                                               com.game.player.store.PlayerStore.Stage1TradableQuotaOutcome outcome,
                                               long dispatchNowMs) {
        if (playersById.get(playerId) != expectedPlayer) {
            return;
        }
        expectedPlayer.setAccountStage1TradableSyncInFlight(false);
        long nowMs = Math.max(dispatchNowMs, clock.epochMillis());
        if (outcome == null) {
            int attempts = expectedPlayer.incrementAccountStage1TradableRetryAttempts();
            int shift = Math.min(Math.max(0, attempts - 1), 4);
            long delayMs = Math.min(30_000L, 2_000L << shift);
            expectedPlayer.setAccountStage1TradableNextRetryAtMs(nowMs + delayMs);
            return;
        }
        expectedPlayer.resetAccountStage1TradableRetry();
        expectedPlayer.setAccountStage1TradableLoaded(true);
        if (!outcome.found()) {
            return;
        }
        expectedPlayer.mergeAccountStage1TradableUsed(outcome.accountUsedTotal());
        var ledger = expectedPlayer.clientRequestLedger();
        if (!ledger.isValid()) {
            return;
        }
        var state = ledger.materialReward();
        if (!state.getMigratedToV2()) {
            return;
        }
        int cap = com.game.scene.player.PlayerClientRequestLedger.TRADABLE_LIFETIME_LIMIT;
        int confirmedByDir = Math.min(Math.max(0, outcome.confirmedCharTotal()), cap);
        var updated = state.toBuilder();
        boolean changed = false;
        // 若账号级 60 上限已被同账号其他角色（或已删角色）抢先占满，将本角色超额未确认可交易额平滑降级为绑定自用（总份数不变）。
        if (Integer.compareUnsigned(state.getTradableEarnedTotal(), confirmedByDir) > 0
                && (Integer.compareUnsigned(confirmedByDir, desiredCharTotal) < 0
                || expectedPlayer.accountStage1TradableUsed() >= cap)) {
            int revoked = state.getTradableEarnedTotal() - confirmedByDir;
            long availTrad = state.getAvailableTradableUnits();
            updated.setTradableEarnedTotal(confirmedByDir)
                    .setAvailableTradableUnits(Long.compareUnsigned(availTrad, Integer.toUnsignedLong(revoked)) > 0
                            ? availTrad - Integer.toUnsignedLong(revoked) : 0L);
            changed = true;
        }
        int nextConfirmed = Math.min(updated.getTradableEarnedTotal(),
                Math.max(updated.getStage1TradableConfirmed(), confirmedByDir));
        if (nextConfirmed != updated.getStage1TradableConfirmed()) {
            updated.setStage1TradableConfirmed(nextConfirmed);
            changed = true;
        }
        if (changed) {
            var built = updated.build();
            if (com.game.scene.player.PlayerClientRequestLedger.isMaterialRewardValid(built)) {
                ledger.setMaterialReward(built);
                requestKeyProgressSave(expectedPlayer);
            }
        }
        var after = ledger.materialReward();
        if (Integer.compareUnsigned(after.getTradableEarnedTotal(), after.getStage1TradableConfirmed()) > 0
                && expectedPlayer.accountStage1TradableUsed() < cap) {
            syncAccountStage1Tradable(expectedPlayer, nowMs);
        }
    }

    private void retryAccountStage1TradableSyncs(long nowMs) {
        if (!repository.supportsAccountStage1TradableSync()) {
            return;
        }
        for (ScenePlayer player : new ArrayList<>(playersById.values())) {
            if (player.accountStage1TradableSyncInFlight()) {
                continue;
            }
            long nextRetryAt = player.accountStage1TradableNextRetryAtMs();
            if (nextRetryAt != 0L && nowMs < nextRetryAt) {
                continue;
            }
            var state = player.clientRequestLedger().materialReward();
            int desired = state.getMigratedToV2() ? state.getTradableEarnedTotal() : 0;
            int confirmed = state.getMigratedToV2() ? state.getStage1TradableConfirmed() : 0;
            if (!player.accountStage1TradableLoaded() || Integer.compareUnsigned(desired, confirmed) > 0) {
                syncAccountStage1Tradable(player, nowMs);
            }
        }
    }

    private static ActorListCreateS2C actorList(Collection<ScenePlayer> actors) {
        ActorListCreateS2C.Builder list = ActorListCreateS2C.newBuilder();
        for (ScenePlayer actor : actors) {
            list.addActorList(actor.toActorCreate());
        }
        return list.build();
    }

    private long nextId() {
        long id = idGenerator.getAsLong();
        if (id == 0) {
            // 客户端把实体号 0 当作「没有目标」（契约文档 §7.6），发出 0 会让该实体永远无法被选为技能目标。
            throw new IllegalStateException("发号器返回了 0");
        }
        return id;
    }

    /** @param transfer 跨节点换图的交出进场（{@code PlayerEnter.transfer}） */
    private record PendingEnter(SessionKey session, long playerId, long sceneId, long ownerEpoch, boolean transfer,
                                RoleAdmissionIdentity admission, String account, long minorPlayDeadlineMs,
                                long loginGeneration, boolean hostedPlacement, SessionKey lostSessionForHosted) {
    }
}
