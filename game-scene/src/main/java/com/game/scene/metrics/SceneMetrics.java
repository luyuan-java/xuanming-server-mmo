package com.game.scene.metrics;

import com.game.api.asset.AssetRpc;
import com.game.api.proto.NodeLinkFrame;
import com.game.common.workshard.LoopLiveness;
import com.game.discovery.workshard.LoopLivenessMeters;
import com.game.proto.TeamFollowStopReason;
import com.game.scene.inbox.PlayerInboxRuntime.DeferReason;
import com.game.scene.inbox.PlayerInboxRuntime.HaltReason;
import io.micrometer.core.instrument.Clock;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.binder.jvm.ExecutorServiceMetrics;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import java.time.Duration;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.DoubleSupplier;
import java.util.function.IntSupplier;

/**
 * scene 的低基数指标（Micrometer，经 actuator 以 Prometheus 格式导出，见 architecture.md §11）。
 * 指标名与标签只在这里定义，业务代码只调语义方法。
 *
 * <p><b>标签基数约束</b>（AGENTS.md §5）：不以 player_id / session_id / 实体号 / 场景实例号 / gate 节点号 / 链路号 / zone 作标签。
 * 场景维度只用场景配置号（{@code scene_config}）：主世界频道按 scene-manager 的频道计划在运行期建 / 销毁（批次 5.1），
 * 但只建 World 表里的图（节点拒绝计划里的非世界图），所以它仍受 World 表约束、有界；
 * 链路帧类型取 {@code NodeLinkFrame} 的 oneof（有界）；其余标签都是本类里的枚举。
 *
 * <p><b>线程</b>：全部计量器线程安全，可从任意线程调——场景逻辑线程（人数、移动、视野、帧与广播耗时、逻辑任务）、
 * 链路 I/O 线程（收到的帧、背压暂停）、存储线程（写回结局）。Gauge 由抓取线程读，绑定的回调必须线程安全、不阻塞，
 * 不得读场景状态（场景状态只归逻辑线程），所以在线人数由逻辑线程推送到这里、而不是由抓取线程去数。
 * 枚举维度的计量器在构造时建好放进只读表，热路径（每帧、每条链路帧）不拼标签。
 */
public final class SceneMetrics {

    static final String PLAYERS = "game.scene.players";
    static final String LOGIC_PENDING = "game.scene.logic.pending.tasks";
    static final String LOGIC_TASK_WAIT = "game.scene.logic.task.wait";
    static final String LOGIC_TASK_RUN = "game.scene.logic.task.run";
    static final String TICK = "game.scene.tick";
    static final String BROADCAST = "game.scene.broadcast";
    static final String MOVES = "game.scene.moves";
    static final String ACTOR_MOVE_DELIVERIES = "game.scene.actor.move.deliveries";
    static final String TELEPORTS = "game.scene.teleports";
    static final String TELEPORT_SETTLES = "game.scene.teleport.settles";
    static final String PERIODIC_SAVES = "game.scene.periodic.saves";
    static final String SAVE_STAGE = "game.scene.save.stage";
    static final String PERIODIC_SAVE_CALLBACK = "game.scene.save.periodic.callback";
    static final String PERIODIC_SAVE_SLOW = "game.scene.save.periodic.slow";
    /** 周期存盘单次回调慢回调阈值（10 ms，对齐 mmorpg save_timing_stats.h 初值）。 */
    public static final long PERIODIC_SAVE_SLOW_THRESHOLD_NANOS = TimeUnit.MILLISECONDS.toNanos(10);
    static final String AOI_CHANGES = "game.scene.aoi.changes";
    static final String AOI_LOAD_STEP_UTILIZATION = "game.scene.aoi.load.step.utilization.percent";
    static final String AOI_LOAD_PRESSURE = "game.scene.aoi.load.pressure.percent";
    static final String AOI_LOAD_TRIMMED = "game.scene.aoi.load.trimmed.entries";
    static final String STORAGE_WRITES = "game.scene.storage.writes";
    static final String GATE_LINKS = "game.scene.gate.links";
    static final String LINK_FRAMES = "game.scene.link.frames";
    static final String LINK_DROPPED = "game.scene.link.dropped";
    static final String LINK_PAUSES = "game.scene.link.backpressure.pauses";
    /** 存储线程池的 Micrometer 标准线程池指标（{@code executor_*}）的 {@code name} 标签。 */
    static final String STORAGE_EXECUTOR_NAME = "scene-storage";
    static final String AUDIT_OUTBOX_DROPPED = "game.scene.audit.outbox.dropped";
    static final String INBOX_CONSUMER_ENABLED = "game.scene.inbox.consumer.enabled";
    static final String INBOX_REGISTRY_BROKEN = "game.scene.inbox.registry.broken";
    static final String INBOX_HALTED_PLAYER_DOMAINS = "game.scene.inbox.halted.player.domains";
    static final String INBOX_LEDGER_INVALID_PLAYERS = "game.scene.inbox.ledger.invalid.players";
    static final String INBOX_EVENTS = "game.scene.inbox.events";
    static final String INBOX_DEFERRAL_STARTS = "game.scene.inbox.deferral.starts";
    static final String INBOX_LEAVE_ACK = "game.scene.inbox.leave.ack";
    static final String MAIL_OUTBOX_STUCK = "game.scene.mail.outbox.stuck";
    static final String GAIN_BLOCK_ENTRIES = "game.scene.gain.block.entries";
    static final String GAIN_BLOCK_SYNC_AGE = "game.scene.gain.block.sync.age";
    static final String GAIN_BLOCK_SYNC_FAILURES = "game.scene.gain.block.sync.failures";
    static final String GAIN_BLOCKED = "game.scene.gain.blocked";
    static final String GAIN_ANOMALIES = "game.scene.gain.anomalies";
    static final String SKILL_RELEASES = "game.scene.skill.releases";
    static final String SKILL_INTERRUPTS = "game.scene.skill.interrupts";
    static final String TEAM_FOLLOW = "game.scene.team.follow";
    static final String TEAM_FOLLOW_EVENTS = "game.scene.team.follow.events";
    static final String TEAM_FOLLOW_ATTACHED = "game.scene.team.follow.attached";
    static final String HOSTED_ROLES = "game.scene.hosted.roles";
    static final String ASSET_OPS = "game.scene.asset.ops";
    static final String ASSET_OPS_INFLIGHT = "game.scene.asset.ops.inflight";
    /** 资产通道回写线程池（把 Dubbo 应答切出逻辑线程）的 {@code executor_*} 指标 {@code name} 标签。 */
    static final String ASSET_REPLY_EXECUTOR_NAME = "scene-asset-reply";
    static final String CHANNELS = "game.scene.channels";
    static final String CHANNEL_PLAN_APPLIES = "game.scene.channel.plan.applies";
    static final String CHANNEL_PLAN_POLL_FAILURES = "game.scene.channel.plan.poll.failures";
    static final String CHANNEL_RELOCATIONS = "game.scene.channel.relocations";
    static final String SWITCH_RESOLVES = "game.scene.switch.resolves";
    static final String TRANSFERS = "game.scene.transfers";
    static final String TRANSFER_FREEZE = "game.scene.transfer.freeze";
    static final String TRANSFERS_IN_FLIGHT = "game.scene.transfers.in.flight";
    static final String TRANSFER_ENTERS = "game.scene.transfer.enters";
    static final String TRANSFER_POST_FREEZE_MUTATIONS = "game.scene.transfer.post.freeze.mutations";
    static final String TRAVEL_REQUESTS = "game.scene.travel.requests";
    static final String TRAVEL_RESOLVES = "game.scene.travel.resolves";
    static final String TRAVEL_PLACEMENTS = "game.scene.travel.placements";
    static final String TRAVEL_FRAMES_PENDING = "game.scene.travel.frames.pending";
    static final String TRAVEL_FRAMES_WITHHELD = "game.scene.travel.frames.withheld";
    static final String FROZEN_REJECTIONS = "game.scene.frozen.rejections";
    static final String BATTLE_GATE_REJECTS = "game.scene.battle.gate.rejects";
    static final String INSTANCES = "game.scene.instances";
    static final String INSTANCE_LIFECYCLE = "game.scene.instance.lifecycle";
    static final String MIRROR_REQUESTS = "game.scene.mirror.requests";
    static final String MIRROR_RESOLVES = "game.scene.mirror.resolves";
    static final String ADMIN_REQUESTS = "game.scene.admin.requests";
    /** 不带 {@code game.scene} 前缀：与 Go 的 serverbase、C++ 场景节点同名（导出 {@code rpc_inband_fault_total}），一条查询覆盖三边。 */
    static final String INBAND_FAULTS = "rpc.inband.fault";
    /** 管理口指标的 op 标签（只取已知接口，任意路径都不得变成标签值）。 */
    public static final String ADMIN_OP_INSTANCE_CREATE = "instance_create";
    public static final String ADMIN_OP_INSTANCE_DESTROY = "instance_destroy";
    public static final String ADMIN_OP_PLAYER_TELEPORT = "player_teleport";
    public static final String ADMIN_OP_OTHER = "other";

    /**
     * 逻辑线程内耗时（帧、广播、逻辑任务排队与执行）的桶边界：固定 12 个，覆盖 0.1ms～1s，50ms 是一帧的预算
     * （20 FPS）；超过 1s 落在 +Inf 桶，最大值另见 {@code _max}。不开百分位直方图。
     */
    static final Duration[] LOGIC_BUCKETS = {
            Duration.ofNanos(100_000), Duration.ofNanos(250_000), Duration.ofNanos(500_000), Duration.ofMillis(1),
            Duration.ofNanos(2_500_000), Duration.ofMillis(5), Duration.ofMillis(10), Duration.ofMillis(25),
            Duration.ofMillis(50), Duration.ofMillis(100), Duration.ofMillis(250), Duration.ofSeconds(1)};

    /** 存储写（MySQL，含瞬时故障重试，预算 5s）的桶边界：与 gate / login 同一套，5ms～10s 共 11 个。 */
    static final Duration[] STORAGE_BUCKETS = {
            Duration.ofMillis(5), Duration.ofMillis(10), Duration.ofMillis(25), Duration.ofMillis(50),
            Duration.ofMillis(100), Duration.ofMillis(250), Duration.ofMillis(500), Duration.ofSeconds(1),
            Duration.ofMillis(2500), Duration.ofSeconds(5), Duration.ofSeconds(10)};

    /**
     * 跨节点换图冻结时长（从冻结到交出结局处理完：一笔交出事务，结局不明时再加一次探测，上界约 M = 15 s）的桶边界：
     * 存储写那组加上 15 s / 20 s（逻辑线程那组止于 1 s，装不下带重试的库事务）。
     */
    static final Duration[] TRANSFER_FREEZE_BUCKETS = {
            Duration.ofMillis(5), Duration.ofMillis(10), Duration.ofMillis(25), Duration.ofMillis(50),
            Duration.ofMillis(100), Duration.ofMillis(250), Duration.ofMillis(500), Duration.ofSeconds(1),
            Duration.ofMillis(2500), Duration.ofSeconds(5), Duration.ofSeconds(10), Duration.ofSeconds(15),
            Duration.ofSeconds(20)};

    /** 一条移动上行（134 / 132 / 131）的裁决结果（{@code game.scene.moves{result}}），每条恰好计一次。 */
    public enum MoveResult {
        /** 上报位置原样接受。 */
        ACCEPTED,
        /** 位移超出校验额度被截断，但与上报位置的水平偏差不超过 0.5 m，不回 137。 */
        CLAMPED,
        /** 被截断且水平偏差超过 0.5 m，给本人回了 137 纠偏。 */
        CORRECTED,
        /** 位置 / 朝向 / 速度含非有限值，或位置超出世界范围（±1e7 m），整条丢弃。 */
        INVALID,
        /** 玩家在冻结中（跨节点换图交出在途，scene-handoff-spec §5.9 DROP），整条静默丢弃。 */
        FROZEN,
        /** 玩家有在途的回合制战斗（134 / 132 静默丢、131 只清速度，scene-battle-spec §7.13）。 */
        IN_BATTLE,
        /** 瞬移落位等待中，离目标过远且尚未到期的旧位置上报，整条丢弃。 */
        TELEPORT_STALE
    }

    /** 一次放技能（84）的裁决（{@code game.scene.skill.releases{result}}），每条恰好计一次。 */
    public enum SkillResult {
        /** 成功（广播了 70）。 */
        OK,
        /** 技能不存在或未拥有（1001）。 */
        UNKNOWN_SKILL,
        /** 目标不合法（没有目标或查无此人 7001；别的玩家 7002）。 */
        INVALID_TARGET,
        /** 冷却中（7003）。 */
        COOLDOWN,
        /** 施法 / 引导 / 后摇中且新技能不能打断（7000）。 */
        UNINTERRUPTIBLE,
        /** 行为互斥表 / 战斗状态 / 技能许可表拒绝（表里的提示码），以及交接冻结中、被动与回合制技能不能实时施放（7004）。 */
        STATE_REJECTED,
        /** 施法者在回合制战斗中（7004，scene-battle-spec §7.13；没有 {@code in_battle} 这个取值，审计 OPS-14）。 */
        CASTER_IN_BATTLE
    }

    /** 周期存盘对一个到期玩家的处理（{@code game.scene.periodic.saves{result}}），每人每次到期恰好计一次。 */
    public enum PeriodicSave {
        /** 与上次落库的快照不同，提交了在线存盘。 */
        WRITTEN,
        /** 与上次落库的快照相同，跳过（脏比对快路径）。 */
        UNCHANGED,
        /** 上一次在线存盘还没回来，本次跳过（下个周期再比）。 */
        IN_FLIGHT,
        /** 存储线程池积压（续约 / 最终写回优先），推到下个周期。 */
        DEFERRED
    }

    /** 帧内的广播阶段（{@code game.scene.broadcast{kind}}）。 */
    public enum BroadcastKind {
        /** 输入触发的 133 在帧开头兑现（每帧一次，全部场景合计；停步当场发不计此段）。 */
        ACTOR_MOVE,
        /** 视野变化：每个观察者 47 / 135 / 64（每帧一次，全部场景合计）。 */
        VIEW_CHANGES,
        /** 属性同步：66（偶数帧一次，全部场景合计）。 */
        ATTRIBUTE_SYNC
    }

    /** 同场景瞬移的业务来源，保持低基数。 */
    public enum TeleportReason { TEAM_REGROUP, ADMIN }

    /** 每次瞬移请求恰好一个结局，含管理口找人阶段的拒绝。 */
    public enum TeleportResult { TELEPORTED, NOT_HERE, FROZEN, IN_BATTLE, INVALID_TARGET }

    /** 落位等待的结局：VOIDED 表示换场景或再次瞬移覆盖。 */
    public enum TeleportSettle { SETTLED, EXPIRED, VOIDED }

    /** 133 / 135 送出的（收件人，实体）对数。 */
    public enum ActorMoveDelivery { BROADCAST, CATCH_UP }

    /**
     * 一次组队跟随检查（进场 / 换场景后读成员关系，team-spec §6.10）的结局（{@code game.scene.team.follow{result}}），
     * 每次有效判定计一次；标脏后丢弃并重读的中间结果不计（扇出的成员各自判定）。
     */
    public enum TeamFollowResult {
        /** 换到了本节点上队长所在的场景实例。 */
        FOLLOWED,
        /** 已与队长同场景、不归队瞬移：已接上、够近且双向可见，或声明了跟随却暂时接不上（例如还在「战斗」）而留在原地。 */
        SAME_SCENE,
        /** 同场景归队成功（130 原因 5）。 */
        REGROUPED,
        /** 同场景瞬移的前置条件拒绝。 */
        REGROUP_REJECTED,
        /** 队长已进入归属交接冻结。 */
        LEADER_FROZEN,
        /** 仅刷新 AOI 成员提示，不发起跟随。 */
        REFRESHED,
        /** 不在队（索引 tid 为 0 或索引键缺失）。 */
        NOT_IN_TEAM,
        /** 在队但投影缺失，或投影与索引对不上（team_id 不符、leader_id 为 0）。 */
        PROJECTION_MISSING,
        /** 投影的成员里没有自己（索引刚过时）。 */
        NOT_MEMBER,
        /** 队长不在本节点（跨节点、跨 zone、离线）。 */
        LEADER_NOT_ON_NODE,
        /** 队长所在的频道在排空中（批次 5.1 §4.13）：不跟进去，等队长被改派后由它的进场扇出把队伍收拢。 */
        LEADER_SCENE_DRAINING,
        /** 自己有在途的跨节点换图（选目标中或冻结中，scene-handoff-spec §5.5）：不跟随，换图的结局优先。 */
        SWITCHING,
        /** 自己就是队长：自己进场时扇出给本节点的其他成员，被跟随 / 被扇出触发时什么都不做。 */
        IS_LEADER,
        /** 读回来时玩家已离开或已重新进场（不是发起读时的那个实例），丢弃。 */
        STALE,
        /** 读失败（SQL 故障 / 超时）、索引 / 投影损坏，或检查本身出错：不跟随。 */
        READ_ERROR,
        /** 自己有在途的回合制战斗（内存冻结；只在读回来后的回调里判一次、不做读前预判，scene-battle-spec §7.13）：不跟随。 */
        IN_BATTLE,
        /** 自己的战斗锁存在（或读锁失败，按在途）：不跟随（基线 team.cpp:378-402）。 */
        BATTLE_LOCK
    }

    /**
     * 组队跟随队形里发生的事（{@code game.scene.team.follow.events{event, reason}}，主仓 {@code scene_team_follow_events_total}）。
     * 停止驱动与解散队形的原因取自 {@link TeamFollowStopReason}，不在这里列；一次跟随检查停在哪一步看 {@link TeamFollowResult}。
     */
    public enum TeamFollowEvent {
        /** 没接上：队形已满。 */
        SKIPPED_FORMATION_FULL("skipped", "formation_full"),
        /** 托管中的角色想跟却没接上，每 15 秒再查一次。 */
        RECHECK_HOSTING_HEARTBEAT("recheck", "hosting_heartbeat"),
        /** 离开本节点的队长去留有了结论，原来跟着他的人再查一次。 */
        RECHECK_LEADER_SETTLED("recheck", "leader_settled"),
        INTENT_CLIENT_FOLLOW("intent", "client_follow"),
        INTENT_CLIENT_LEAVE("intent", "client_leave"),
        INTENT_OFFLINE_HOSTING("intent", "offline_hosting"),
        /** 落后太多，直接放进槽位。 */
        PLACED_FELL_BEHIND("placed", "fell_behind"),
        /** 队长不是走过去的（瞬移、被拉回远处）：轨迹从新位置重来，全体重新落位。 */
        RESTARTED("restarted", "none"),
        /** 队长一直没走成也没回来，不再等他。 */
        AWAIT_LEADER_EXPIRED("await_leader_expired", "none");

        private final String event;
        private final String reason;

        TeamFollowEvent(String event, String reason) {
            this.event = event;
            this.reason = reason;
        }
    }

    /** 队员接到队长身后时怎么落位（{@code game.scene.team.follow.attached{placement}}）：原地接上 / 走到队尾 / 直接放进槽位。 */
    public enum TeamFollowPlacement { SNAP, WALK, TELEPORT }

    /**
     * 离线托管角色在本节点上的去留（{@code game.scene.hosted.roles{event}}，主仓 {@code scene_afk_hosting_events_total}）。
     * 搬走没成的由 login 的归位对账接着管。
     */
    public enum HostedRoleEvent {
        /** 断线时月卡有效，或从别处搬来：在本节点开始托管。 */
        STARTED,
        /** 月卡到期或到了可玩时段的截止时刻，退出。 */
        EXPIRED,
        /** 搬走：目标节点收下了。 */
        MOVED,
        /** 搬走：目标确定没收下，归属已释放。 */
        MOVE_REFUSED,
        /** 搬走：没等到目标回话，归属留给租约到期。 */
        MOVE_UNKNOWN
    }

    /** 存储写的种类（{@code game.scene.storage.writes{op}}）。每种只登记它可能出现的结局（不建恒为 0 的组合）。 */
    public enum StorageOp {
        /** 最终写回并释放归属（离场、断线、被接管、停服）。 */
        SAVE(WriteResult.RELEASED, WriteResult.FENCED, WriteResult.FAILED, WriteResult.REJECTED),
        /** 只释放归属（没进成的进场）。 */
        RELEASE(WriteResult.RELEASED, WriteResult.FENCED, WriteResult.FAILED, WriteResult.REJECTED),
        /** 在线存盘（周期存盘，不释放归属）。 */
        PROGRESS(WriteResult.SAVED, WriteResult.FENCED, WriteResult.FAILED, WriteResult.REJECTED),
        /**
         * 交出归属（跨节点换图 / 跨 zone 传送：写回冻结快照 + epoch 加一，一笔事务）。FAILED / REJECTED = 结局不明，交给探测。
         * SUPERSEDED 只在「交出并释放」（批次 5.4）出现。
         */
        HANDOFF(WriteResult.HANDED_OFF, WriteResult.LEASE_TOO_SHORT, WriteResult.FENCED, WriteResult.FAILED,
                WriteResult.REJECTED, WriteResult.SUPERSEDED),
        /** 交出结局不明之后的加锁读探测（只读）。SUPERSEDED 只在「交出并释放」（批次 5.4）出现。 */
        PROBE(WriteResult.HANDED_OFF, WriteResult.NOT_COMMITTED, WriteResult.LOST, WriteResult.REJECTED,
                WriteResult.SUPERSEDED);

        private final Set<WriteResult> results;

        StorageOp(WriteResult first, WriteResult... rest) {
            this.results = Collections.unmodifiableSet(EnumSet.of(first, rest));
        }

        /** 这种写可能出现的结局。 */
        public Set<WriteResult> results() {
            return results;
        }
    }

    /** 存储写的结局（{@code game.scene.storage.writes{result}}），每个写任务恰好计一次。 */
    public enum WriteResult {
        /** 已落库并释放归属。 */
        RELEASED,
        /** 已落库（在线存盘，不释放归属）。 */
        SAVED,
        /** 被 owner_epoch 围栏拒绝（归属已被新的进场取代、已释放或玩家已不存在）：不是故障，什么也没写。 */
        FENCED,
        /** 重试用尽、非瞬时故障或重试等待被中断：写丢失，已记 ERROR 待人工修复（交出是「结局不明」，交给探测，不算丢失）。 */
        FAILED,
        /** 存储线程池拒绝（积压满或已关闭）：写丢失，已记 ERROR；没有执行，耗时记 0。交出被拒按结局不明交给探测，探测被拒按 LOST。 */
        REJECTED,
        /** 已交出（交出提交，或探测认出自己的提交）：epoch 加一、未释放、冻结快照已落库。 */
        HANDED_OFF,
        /** 交出没提交：剩余租约不足安全边际，什么也没改。 */
        LEASE_TOO_SHORT,
        /** 探测：交出没提交（仍由交出方持有、未释放），也不会再提交。 */
        NOT_COMMITTED,
        /** 探测：截止前判定不了，或读到别人的归属 / 已释放 / 玩家不存在，按失去归属处理（fail-closed）。 */
        LOST,
        /**
         * 交出并释放（批次 5.4）：有过结局不明的更早尝试，重试 / 探测读到库里已是 ≥ E+2（多半是已交出、随后被别的登录接管）。
         * 只是标签：后果与失去归属相同，不算「已交出」。
         */
        SUPERSEDED
    }

    /**
     * 一条审计记录没能排进发件箱队列、或排进了又被挤掉的原因（{@code game.scene.audit.outbox.dropped{reason}}）。
     * 资产改动照常生效，流水另写兜底日志 {@code game.audit.fallback}。
     */
    public enum AuditDrop {
        /** 流水没有恰好指名一名玩家，跟不了任何一笔存档。 */
        NO_SINGLE_PLAYER,
        /** 单条流水或整档快照超过发件箱一行的上限。 */
        ENTRY_TOO_LARGE,
        /** 这名玩家排着的记录到了上限，丢最旧的：他的存档很久没有提交了。 */
        PLAYER_BUFFER_CAP,
        /** 发不出全局唯一号（号段租约失效或时钟回拨）。 */
        NO_ID
    }

    /** 收件箱消费端的异常事件（{@code game.scene.inbox.events{event}}），与同名的 {@code metric=inbox_*} 日志一一对应。 */
    public enum InboxEvent {
        /** 本二进制不认识的类型或指令：停在这一条、停用该域。 */
        UNKNOWN_TYPE,
        /** 重复投递与账本里同一 seq 的记录对不上：什么都不确认、停用该域。 */
        REPLAY_MISMATCH,
        /** 确认的回包有一条结果异常，或整次回参数错：停用该域。 */
        ACK_ANOMALY,
        /** 同一局战斗结算换了新 seq 再投：只记已应用，不再执行。 */
        BATTLE_DUPLICATE_REQUEST,
        /** 拉取时收件箱判本节点已不是归属方：固定退避后重拉。 */
        STALE_OWNER
    }

    /** 玩家离开本节点时补发确认的结局（{@code game.scene.inbox.leave.ack{result}}）；没确认成的条目等他下次落地再确认。 */
    public enum InboxLeaveAck {
        SENT, NOT_SENT, NOT_DURABLE, FETCH_INFLIGHT, ACK_INFLIGHT, DELIVERED_UNDECIDED
    }

    /** 待寄邮件寄不出去、重试也不会自己好的原因（{@code game.scene.mail.outbox.stuck{reason}}），每次失败的尝试都计。 */
    public enum MailOutboxStuck {
        /** 没接上邮件服务：{@code game.dubbo.mail-url} 或 {@code MAIL_PRODUCER_SECRET_BATTLE} 没配。 */
        NO_SENDER,
        /** 本地签名失败，没有发出去。 */
        SIGN_FAILED,
        /** 邮件服务不认这个发件方：两边密钥不同，或时钟差超过签名窗口。 */
        SIGNATURE_REJECTED,
        /** 附件无效、请求冲突或参数错。 */
        MAIL_REJECTED
    }

    /**
     * 一次跨进程资产调用（帮会 / 交易经 Dubbo 调进来的 debit / abort_debit / credit）的结局（{@code game.scene.asset.ops{rpc, outcome}}，
     * guild-economy-spec E13；基线 scene 侧只有日志），每次调用恰好计一次。前五个是 scene 的答复（{@code AssetOutcome}），后两个是没进逻辑线程或
     * 没拿到答复的传输失败（调用方一律按 Retry 重投）。player_id / seq 只进日志，不进标签。
     */
    public enum AssetOpResult {
        APPLIED,
        REJECTED,
        RETRY,
        NOT_HERE,
        UNKNOWN,
        /** 超过在途上限（{@code game.scene.asset-op-max-inflight}），直接回失败（「过载」），没进逻辑线程。 */
        OVERLOADED,
        /** 资产通道未就绪、逻辑线程已停或处理中抛异常。 */
        ERROR
    }

    /**
     * 频道计划的应用（{@code game.scene.channel.plan.applies{result}}，§4.10）：每应用一个新版本计一次 {@code applied}；
     * 其中每条被拒的记录（零号、非世界图、同号异图、未知状态 / 种类）另计一次 {@code rejected}；节点号租约无效而跳过的一次拉取计一次 {@code skipped_lease}。
     */
    public enum ChannelPlanApply {
        APPLIED,
        REJECTED,
        SKIPPED_LEASE,
        /** 计划里已经没有、因而转为排空的一个本地频道（每个频道计一次；deploy/k8s/scene-ownership-alerts.yaml 引用）。 */
        ORPHAN_DRAINED
    }

    /**
     * 排空频道里的玩家改派 / 进场重定向（{@code game.scene.channel.relocations{result}}，§4.10.3、§4.10.4），每人每次计一次。
     */
    public enum ChannelRelocation {
        /** 改派到本节点同图的另一个 ACTIVE 频道（同图保留坐标）。 */
        SAME_MAP,
        /** 本节点没有同图 ACTIVE 频道，改派到本节点默认大世界（World 第一行，落出生点）。 */
        DEFAULT_WORLD,
        /** 本节点两者都没有：原地不动，下一次推进再试（per-node 覆盖模式下不会出现）。 */
        BLOCKED,
        /** 进场加载完成时目标频道已在排空，改进本节点的兄弟频道。 */
        ENTER_REDIRECT,
        /** 玩家在跨节点换图的冻结中（交出事务在途，scene-handoff-spec §5.5）：这次不改派，交出结局出来后实例即离开或解冻再改派。 */
        SWITCHING,
        /** 玩家有在途的回合制战斗：这次不改派，等结算解冻后下一次推进再看（D26）。 */
        IN_BATTLE,
        REMOTE,
        DEFERRED,
        DEFERRED_CAP,
        DEFERRED_STORAGE
    }

    /**
     * 63 远端去向的选目标结果（{@code game.scene.switch.resolves{result}}，scene-handoff-spec §7.2），每次远端选目标恰好计一次。
     * 只计经 scene-manager 的那部分；本节点直接解析掉的 63 不计。
     */
    public enum SwitchResolve {
        /** 结果在本节点（目录过时或选中本节点另一个频道）：同步换场景。 */
        LOCAL,
        /** 结果在别的节点：冻结、提交交出。 */
        REMOTE,
        /** 结果就是当前场景：什么都不发。 */
        SAME,
        /** scene-manager 业务拒绝，或结果指向本节点却不在本节点 / 在排空：推 23 {3023}。 */
        REJECTED,
        /** 调用失败、本地兜底超时或应答残缺：推 23 {1003}。 */
        ERROR,
        /** 结果回来时实例已离开 / 已重新进场 / 换图已作废：丢弃。 */
        STALE,
        /** 结果在别的节点，但玩家此刻有在途的回合制战斗（纵深防御，应恒为 0）：回 NONE、推 23 {3023}。 */
        IN_BATTLE
    }

    /**
     * 一次冻结交出是为了什么（{@code game.scene.transfers{reason}}，批次 5.4 起；zone-travel-spec §7.2，裁决 J3）。
     * 5.2 的跨节点换图一律是 {@link #PLAYER}，加标签之前的序列等于现在 {@code reason="player"} 的那一组。
     */
    public enum TransferReason {
        /** 63 的远端去向：同 zone 跨节点换图（交出并保持）。 */
        PLAYER,
        /** 226 跨 zone 传送（交出并释放）。 */
        TRAVEL,
        /** 服务器排空改派，复用跨节点交出事务。 */
        EVACUATE
    }

    /**
     * 一次交出的结局（{@code game.scene.transfers{reason, result}}，scene-handoff-spec §7.2），每次冻结恰好终结一次。
     * 下面各取值的说明按跨节点换图（{@code reason = player}）写；跨 zone 传送（{@code reason = travel}）用同一组取值，
     * 差别是不释放新 epoch、推的 tip 是 3027 而不是 3023（zone-travel-spec §5.5），以及 {@link #HANDED_OFF} / {@link #LINK_GONE} 的口径
     * （见这两个取值）。
     *
     * <p><b>跨 zone 传送的勾稽</b>（zone-travel-spec §7.3 第二条，按本类与 gate 的实际计数口径）：每次 {@code transfers{travel, handed_off}}
     * 的重定向帧恰好落进下面一项——gate {@code game.gate.redirects{source = travel}} 的 sent / invalid / stale / orphan（帧到了 gate；
     * 帧发出<b>之后</b>才交叉的离开也在这里，gate 计 stale / orphan，scene 不另计）、{@code transfers{travel, link_gone}}（帧没写出）、
     * {@code game.scene.travel.frames.withheld}（帧发出<b>之前</b>墓碑已被交叉的离开消费，不发帧）、{@code game.scene.travel.frames.pending}（还没定）。
     * 剩下的差额才是真正丢在路上的帧（已交给链路、gate 没收到也没报写失败）。
     */
    public enum TransferResult {
        /**
         * 已交出并把 PlayerTransfer 交给了链路。跨 zone 传送：已交出并释放、实例已移除（这一刻终结并计数，之后先写待落点再发重定向帧；
         * 帧没写出另计 {@link #LINK_GONE}，帧发出前墓碑已被交叉的离开消费另计 {@link SceneMetrics#travelFrameWithheld()}）。
         */
        HANDED_OFF,
        /** 没提交：剩余租约不足安全边际，原地解冻、推 23 {3023}。 */
        LEASE_TOO_SHORT,
        /** 没提交：归属已不是本实例的，移除并踢 2017。 */
        FENCED,
        /** 结局不明，探测确认没提交：原地解冻、推 23 {3023}。 */
        ABORTED_IN_PLACE,
        /** 结局不明且探测判定不了（或读到已失去）：移除并踢 3023（fail-closed）。 */
        LOST_UNKNOWN,
        /** 已交出，但冻结中会话已离开（或实例已被停服 / 换角色移出）：源节点释放新 epoch。 */
        LEFT,
        /** 已交出，但冻结中被请求让出（顶号）：源节点释放新 epoch、踢旧会话 2017。 */
        TAKEN_OVER,
        /**
         * 已交出，但写 PlayerTransfer 时链路已断 / 不可写：源节点释放新 epoch、写重连租约。跨 zone 传送（TF7）：重定向帧没写出（链路已断、
         * 异步写失败），位置改回源场景的重连租约、不释放；它<b>不是</b>终结——这次交出已计过 {@link #HANDED_OFF}，这里另计一次
         * （{@link SceneMetrics#travelLinkGone()}，不记冻结时长）。
         */
        LINK_GONE,
        /**
         * 只在 {@code reason = travel} 出现（批次 5.4）：交出并释放的重试 / 探测读到库里已是 ≥ E+2（多半已交出、随后被别的登录接管）。
         * 移除并踢 2017，与 {@link #FENCED} 的处理相同；不算「已交出」。名字不用 taken_over：那个取值是「冻结中被请求让出」，含义不同。
         */
        SUPERSEDED
    }

    /**
     * 一条 226 TravelToZone 在受理之前的结局（{@code game.scene.travel.requests{result}}，zone-travel-spec §7.2），每条请求恰好计一次。
     */
    public enum TravelRequest {
        /** 受理：应答 {@code {0}} 已回，进选目标。 */
        ACCEPTED,
        /** 目标 zone 为 0 或就是本 zone：3024。 */
        ZONE_INVALID,
        /** 指定的地图不是 World 表里的主世界地图：3007。 */
        MAP_INVALID,
        /** 回合制战斗 / 备战在途：3025（同步段，或在队检查读回来时复查到）。 */
        IN_BATTLE,
        /** 在队：3026（延迟应答）。 */
        IN_TEAM,
        /** 已有一次传送在途，或任何冻结（交出）在途：13000。 */
        BUSY_TRANSFER,
        /** 63 的选目标 / 镜像取号在途：3014。 */
        BUSY_SWITCH,
        /**
         * 在队检查读失败 / 超时 / 调用抛异常 / 槽过期（作废方回）：3027。在队检查期间实例被移出世界（会话已走）也计在这里，
         * 但延迟应答作废、不回（zone-travel-spec §5.5）。
         */
        TEAM_READ_ERROR,
        /** 跨 zone 传送没装配（没有可达的 scene-manager）：同步回 3027。 */
        UNAVAILABLE
    }

    /** 226 受理之后选目标的结局（{@code game.scene.travel.resolves{result}}），每次受理恰好计一次。 */
    public enum TravelResolve {
        /** 选中了目标 gate：冻结、提交「交出并释放」。 */
        CHOSEN,
        /** scene-manager 业务拒绝：推 23 {3027}。 */
        REJECTED,
        /**
         * 调用失败、本地兜底超时或应答残缺：推 23 {3027}。选目标槽过了期限（结果回调丢了或迟到，正常不会）由作废方推 3027 时也计在这里，
         * 之后迟到的结果不再计数。
         */
        ERROR,
        /** 结果回来时实例已离开 / 已重新进场，或这次选目标已有结论：丢弃（槽过期作废的已计在 ERROR，迟到的结果不再计）。 */
        STALE,
        /** 选中了，但玩家此刻有在途的回合制战斗：中止、推 23 {3025}。 */
        IN_BATTLE
    }

    /** 交出之后写待落点记录的结局（{@code game.scene.travel.placements{result}}）。写失败照样发重定向帧。 */
    public enum TravelPlacement {
        WRITTEN,
        /** 没写上（被更新的写盖过、Redis 故障）：第二条腿按首登落目标 zone 的默认主世界。 */
        FAILED
    }

    /**
     * 冻结闸（跨节点换图交出在途，scene-handoff-spec §5.9）在入口挡掉的一次操作（{@code game.scene.frozen.rejections{kind}}）。
     * 只计入口集中闸；GATED 方法由服务闸回的基线码不计（它们照常进处理器）。
     */
    public enum FrozenRejection {
        /** 客户端请求按缺省 / 声明的 REJECT 回了应答内 1005。 */
        REQUEST,
        /** 资产通道的未见 seq 回 RETRY 27003（未记账，调用方稍后重投）。 */
        ASSET_OP,
        /** 移动上行（134 / 132 / 131）静默丢弃（DROP）。 */
        MOVE
    }

    /**
     * 回合制战斗在途闸（scene-battle-spec §7.13，§9）挡掉的一次操作（{@code game.scene.battle.gate.rejects{gate}}）：入口集中闸（default = 缺省 REJECT、
     * move = 移动上行）与各服务闸（63 / 84 / 属性 / 宝宝 / 192 / 资产通道）各计一次。批次 5.4 加 {@code zone_travel}：226 被战斗在途拒（3025，
     * 码与 63 的 3023 不同，所以单列一个取值；裁决 J4）。装备扩展增加 equipment，六个写入口每次拒绝只计一次。
     */
    public enum BattleGate {
        ENTER_SCENE, SKILL, ATTRIBUTE, PET, BAG_SORT, ASSET, MOVE, DEFAULT, ZONE_TRAVEL, EQUIPMENT, MYSTERY_MERCHANT, SEASON, TRIAL_JOURNAL, SPIRIT_SHOP, REWARDED_AD, TRAVEL_PASS,
        JIANGHU
    }

    /** 目标节点上交出进场（{@code PlayerEnter.transfer = true}）的结果（{@code game.scene.transfer.enters{result}}）。 */
    public enum TransferEnter {
        OK,
        /** 回了失败的 PlayerEnterResult（场景不在、停止接客、epoch 不符、加载失败、初始化失败）。取消（离开 / 断链 / 接管 / 停服）不计。 */
        FAILED
    }

    /** 实例的种类标签（批次 5.3，dungeon-mirror-spec §8.2；主世界频道另见 {@code game.scene.channels}）。 */
    public enum InstanceKind {
        MIRROR,
        DUNGEON
    }

    /** 实例的状态（{@code game.scene.instances{state}}）。 */
    public enum InstanceState {
        /** 承载中（接受进入）。 */
        ACTIVE,
        /** 回收宽限中（空置满超时，宽限内在途进场到达即复活）。 */
        RECLAIMING,
        /** 级联排空 / 显式销毁中（居民改派，空了销毁）。 */
        DRAINING
    }

    /**
     * 实例生命周期事件（{@code game.scene.instance.lifecycle{kind, event}}，§8.2）。勾稽：每个 {@code created} 最终恰好对应一个 {@code destroyed_*}
     * （或停服）；{@code mirror.resolves{created}} = {@code lifecycle{kind=mirror, event=created}} − 管理口建的（管理口只建副本）。
     */
    public enum InstanceEvent {
        /** 建好了。 */
        CREATED,
        /** 建实例被拒（号为 0 / 本地重号 / 源不合格 / 副本地图不符 / 达上限 / 停止接客）：不建，记 ERROR。 */
        REJECTED,
        /** 空置满超时，进入回收宽限。 */
        RECLAIM_STARTED,
        /** 回收宽限中有在途进场到达，复活。 */
        REVIVED,
        /** 源频道已销毁（或兜底检查发现源不在），镜像转级联排空。 */
        CASCADE_STARTED,
        DESTROYED_IDLE,
        DESTROYED_CASCADE,
        DESTROYED_ADMIN,
        DESTROYED_NODE
    }

    /** 63 镜像分支的同步结局（{@code game.scene.mirror.requests{result}}，§6.7），每条镜像请求恰好计一次（3014 / 全 0 在分支之前，不计）。 */
    public enum MirrorRequest {
        /** 受理（应答 {0}），进取号在途。 */
        ACCEPTED,
        /** 当前场景不是主世界频道（镜像的镜像、副本作源，Q7）：3005。 */
        BAD_SOURCE,
        /** {@code mirror_config_id} 不在 Mirror 表（D7）：3005。 */
        BAD_MIRROR_CONFIG,
        /** 当前频道在排空中（D8）：3005。 */
        SOURCE_DRAINING,
        /** 本节点停止接客（节点号租约丢失 / 停服，D8）：3005。 */
        NOT_ACCEPTING,
        /** 本节点实例数达上限（D19）：3005。 */
        NODE_CAP,
        /** 本节点上本人创建的镜像数达上限（D19）：3005。 */
        CREATOR_CAP
    }

    /** 63 镜像分支取号结果回到逻辑线程后的结局（{@code game.scene.mirror.resolves{result}}，§6.7），每次受理恰好计一次。 */
    public enum MirrorResolve {
        /** 建好并换入。 */
        CREATED,
        /** scene-manager 业务拒绝：推 23 {3023}（D5）。 */
        REJECTED,
        /** 调用失败 / 超时 / 租约无效 / 没装配：推 23 {1003}。 */
        ERROR,
        /** 结果回来时实例已离开 / 已重新进场 / 在途已作废：丢弃，号作废。 */
        STALE,
        /** 号落在别的节点（5.3 不该出现，R11）：推 23 {3023}。 */
        WRONG_NODE,
        /** 玩家已不在源场景、源已不在 / 在排空、停止接客、达上限：不建，推 23 {3023}（D6）。 */
        SOURCE_MOVED,
        /** 号本地已存在或建实例被拒（发号器失效的迹象）：推 23 {3023}。 */
        CREATE_REJECTED
    }

    /** 没发出去的 scene → gate 链路帧（{@code game.scene.link.dropped{reason}}）。 */
    public enum LinkDrop {
        /** 链路已注销或已断开（其上会话随链路一起失效）。 */
        LINK_GONE,
        /** 出站缓冲越过高水位（gate 读不动）：丢掉这一帧并断开链路。 */
        WRITE_BUFFER_FULL,
        /**
         * 帧已交给链路、随后异步写失败（链路在冲刷前关闭）。目前只对 PlayerTransfer 挂了写结果监听（源节点据此释放新 epoch，
         * scene-handoff-spec §5.5），其余帧的异步失败随链路断开处理、不单独计。
         */
        WRITE_FAILED
    }

    /** 玩家存盘分段耗时阶段（{@code game.scene.save.stage{stage}}，不带 player_id 标签）。 */
    public enum SaveStage {
        /** 组装不可变 {@code PlayerSave} 快照（{@code ScenePlayer.toSave()}）。 */
        ASSEMBLE,
        /** 与 {@code lastPersisted} 判脏比对。 */
        DIRTY_CHECK,
        /** 存储线程序列化玩家状态字节。 */
        SERIALIZE,
        /** 存储线程写库事务耗时。 */
        DB_WRITE
    }

    private final MeterRegistry registry;
    private final Clock clock;
    private final Timer logicTaskWait;
    private final Timer logicTaskRun;
    private final Timer tick;
    private final Map<BroadcastKind, Timer> broadcasts;
    private final Map<MoveResult, Counter> moves;
    private final Map<ActorMoveDelivery, Counter> actorMoveDeliveries;
    private final Map<TeleportReason, Map<TeleportResult, Counter>> teleports;
    private final Map<TeleportSettle, Counter> teleportSettles;
    private final Map<SkillResult, Counter> skillReleases;
    private final Counter skillInterrupts;
    private final Map<PeriodicSave, Counter> periodicSaves;
    private final Map<SaveStage, Timer> saveStages;
    private final Timer periodicSaveCallback;
    private final Counter periodicSaveSlow;
    private final Map<TeamFollowResult, Counter> teamFollows;
    private final Map<TeamFollowEvent, Counter> teamFollowEvents;
    private final Map<TeamFollowStopReason, Counter> teamFollowDetached;
    private final Map<TeamFollowStopReason, Counter> teamFollowDissolved;
    private final Map<TeamFollowPlacement, Counter> teamFollowAttached;
    private final Map<HostedRoleEvent, Counter> hostedRoles;
    private final Counter aoiEntered;
    private final Counter aoiLeft;
    /** AOI 压力监测的读数（逻辑线程每秒推一次，抓取线程读）。 */
    private final AtomicInteger aoiStepUtilization = new AtomicInteger();
    private final AtomicInteger aoiPressure = new AtomicInteger();
    private final Counter aoiTrimmed;
    private final Map<StorageOp, Map<WriteResult, Timer>> storageWrites;
    private final Map<NodeLinkFrame.BodyCase, Counter> framesIn;
    private final Map<NodeLinkFrame.BodyCase, Counter> framesOut;
    private final Map<LinkDrop, Counter> linkDrops;
    private final Counter linkPauses;
    private final Map<AuditDrop, Counter> auditDrops;
    /** 收件箱停用中的「玩家 × 域」数与账本校验不过的在线玩家数（逻辑线程每秒推一次绝对值，抓取线程读）。 */
    private final Map<HaltReason, AtomicInteger> inboxHaltedPlayerDomains = new EnumMap<>(HaltReason.class);
    private final AtomicInteger inboxLedgerInvalidPlayers = new AtomicInteger();
    private final Map<InboxEvent, Counter> inboxEvents;
    private final Map<DeferReason, Counter> inboxDeferralStarts;
    private final Map<InboxLeaveAck, Counter> inboxLeaveAcks;
    private final Map<MailOutboxStuck, Counter> mailOutboxStuck;
    private final Map<AssetRpc, Map<AssetOpResult, Counter>> assetOps;
    private final Map<ChannelPlanApply, Counter> channelPlanApplies;
    private final Counter channelPlanPollFailures;
    private final Map<ChannelRelocation, Counter> channelRelocations;
    private final Map<SwitchResolve, Counter> switchResolves;
    private final Map<TransferReason, Map<TransferResult, Counter>> transfers;
    private final Timer transferFreeze;
    private final Map<TravelRequest, Counter> travelRequests;
    private final Map<TravelResolve, Counter> travelResolves;
    private final Map<TravelPlacement, Counter> travelPlacements;
    private final Counter travelFramesWithheld;
    private final Map<TransferEnter, Counter> transferEnters;
    private final Counter postFreezeMutations;
    private final Map<FrozenRejection, Counter> frozenRejections;
    private final Map<BattleGate, Counter> battleGateRejects;
    /** 实例数（种类 × 状态；逻辑线程推绝对值，抓取线程读）。 */
    private final Map<InstanceKind, Map<InstanceState, AtomicInteger>> instances;
    private final Map<InstanceKind, Map<InstanceEvent, Counter>> instanceLifecycle;
    private final Map<MirrorRequest, Counter> mirrorRequests;
    private final Map<MirrorResolve, Counter> mirrorResolves;
    /** 冻结中（交出在途）的玩家数（逻辑线程推绝对值，抓取线程读）。 */
    private final AtomicInteger transfersInFlight = new AtomicInteger();
    /** 已移出世界、重定向帧还没发出（或没收口）的旅客数（逻辑线程写，抓取线程读）。 */
    private final AtomicInteger travelFramesPending = new AtomicInteger();
    /** 本节点承载中 / 排空中的频道数（逻辑线程推绝对值，抓取线程读）。 */
    private final AtomicInteger activeChannels = new AtomicInteger();
    private final AtomicInteger drainingChannels = new AtomicInteger();
    /** 场景配置号 → 在线人数（逻辑线程写，抓取线程读）。首次出现时注册 Gauge。 */
    private final ConcurrentHashMap<Integer, AtomicInteger> scenePlayers = new ConcurrentHashMap<>();

    public SceneMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.clock = registry.config().clock();
        this.logicTaskWait = logicTimer(LOGIC_TASK_WAIT, "场景逻辑线程任务的排队等待（从投递到开始执行）");
        this.logicTaskRun = logicTimer(LOGIC_TASK_RUN, "场景逻辑线程任务的执行耗时");
        this.tick = logicTimer(TICK, "一帧的耗时（外推 + 视野刷新 + 广播；预算 50ms）");
        this.broadcasts = new EnumMap<>(BroadcastKind.class);
        for (BroadcastKind kind : BroadcastKind.values()) {
            broadcasts.put(kind, Timer.builder(BROADCAST)
                    .description("帧内广播阶段的耗时（组包、序列化、交给链路）")
                    .tag("kind", tagValue(kind))
                    .serviceLevelObjectives(LOGIC_BUCKETS)
                    .register(registry));
        }
        this.moves = counters(MoveResult.class, MOVES, "result", "移动上行的裁决结果");
        this.actorMoveDeliveries = counters(ActorMoveDelivery.class, ACTOR_MOVE_DELIVERIES, "kind",
                "移动广播与新观察者补发的收件人实体对数");
        this.teleportSettles = counters(TeleportSettle.class, TELEPORT_SETTLES, "result", "瞬移落位等待的结局");
        this.teleports = new EnumMap<>(TeleportReason.class);
        for (TeleportReason reason : TeleportReason.values()) {
            Map<TeleportResult, Counter> results = new EnumMap<>(TeleportResult.class);
            for (TeleportResult result : TeleportResult.values()) {
                results.put(result, Counter.builder(TELEPORTS).description("同场景瞬移请求的结局")
                        .tag("reason", tagValue(reason)).tag("result", tagValue(result)).register(registry));
            }
            this.teleports.put(reason, results);
        }
        this.skillReleases = counters(SkillResult.class, SKILL_RELEASES, "result", "放技能（84）的裁决结果");
        this.skillInterrupts = Counter.builder(SKILL_INTERRUPTS).description("放技能打断了进行中的施法（推了 33），每次打断计一次")
                .register(registry);
        this.periodicSaves = counters(PeriodicSave.class, PERIODIC_SAVES, "result", "周期存盘对到期玩家的处理（写 / 未变跳过 / 在途跳过 / 存储积压推迟）");
        this.teamFollows = counters(TeamFollowResult.class, TEAM_FOLLOW, "result", "组队跟随检查（进场 / 换场景后读成员关系）的结局");
        this.teamFollowEvents = new EnumMap<>(TeamFollowEvent.class);
        for (TeamFollowEvent event : TeamFollowEvent.values()) {
            teamFollowEvents.put(event, teamFollowEventCounter(event.event, event.reason));
        }
        this.teamFollowDetached = teamFollowStopCounters("detached");
        this.teamFollowDissolved = teamFollowStopCounters("dissolved");
        this.teamFollowAttached = counters(TeamFollowPlacement.class, TEAM_FOLLOW_ATTACHED, "placement",
                "Members attached behind their leader: snap (already on the trail), walk (walked to the tail), teleport (put into the slot)");
        this.hostedRoles = counters(HostedRoleEvent.class, HOSTED_ROLES, "event",
                "Offline hosted characters on this node: hosting started, expired, moved to another node, move refused, move outcome unknown");
        this.aoiEntered = aoiCounter("enter");
        this.aoiLeft = aoiCounter("leave");
        Gauge.builder(AOI_LOAD_STEP_UTILIZATION, aoiStepUtilization, AtomicInteger::get)
                .description("Smoothed simulation step time as a percentage of the fixed step on this scene node")
                .register(registry);
        Gauge.builder(AOI_LOAD_PRESSURE, aoiPressure, AtomicInteger::get)
                .description("AOI pressure applied to interest capacity: 0 means none, 100 means capacity at its floor")
                .register(registry);
        this.aoiTrimmed = Counter.builder(AOI_LOAD_TRIMMED)
                .description("Interest entries trimmed because AOI capacity shrank under pressure")
                .register(registry);
        this.storageWrites = new EnumMap<>(StorageOp.class);
        for (StorageOp op : StorageOp.values()) {
            EnumMap<WriteResult, Timer> byResult = new EnumMap<>(WriteResult.class);
            for (WriteResult result : op.results()) {
                byResult.put(result, Timer.builder(STORAGE_WRITES)
                        .description("玩家数据写（写回并释放 / 只释放 / 在线存盘 / 交出 / 交出探测）的结局与耗时（含瞬时故障重试）")
                        .tag("op", tagValue(op))
                        .tag("result", tagValue(result))
                        .serviceLevelObjectives(STORAGE_BUCKETS)
                        .register(registry));
            }
            storageWrites.put(op, byResult);
        }
        this.framesIn = frameCounters("in");
        this.framesOut = frameCounters("out");
        this.linkDrops = counters(LinkDrop.class, LINK_DROPPED, "reason", "没发出去的 scene → gate 链路帧");
        this.linkPauses = Counter.builder(LINK_PAUSES)
                .description("逻辑线程积压到上限、暂停读取 gate 链路的次数（背压）")
                .register(registry);
        this.auditDrops = counters(AuditDrop.class, AUDIT_OUTBOX_DROPPED, "reason",
                "Audit records (asset transactions, player snapshots) that never reached the save transaction");
        for (HaltReason reason : EnumSet.complementOf(EnumSet.of(HaltReason.NONE))) {
            AtomicInteger count = new AtomicInteger();
            inboxHaltedPlayerDomains.put(reason, count);
            Gauge.builder(INBOX_HALTED_PLAYER_DOMAINS, count, AtomicInteger::get)
                    .description("Player inbox domains halted on this node right now (players times domains)")
                    .tag("reason", reason.label())
                    .register(registry);
        }
        Gauge.builder(INBOX_LEDGER_INVALID_PLAYERS, inboxLedgerInvalidPlayers, AtomicInteger::get)
                .description("Players on this node whose inbox ledger failed validation at load")
                .register(registry);
        this.inboxEvents = counters(InboxEvent.class, INBOX_EVENTS, "event", "Abnormal events in the scene inbox consumer");
        this.inboxDeferralStarts = counters(DeferReason.class, INBOX_DEFERRAL_STARTS, "reason",
                "Times an inbox domain started waiting for this reason (repeats of the same reason are not counted)");
        this.inboxLeaveAcks = counters(InboxLeaveAck.class, INBOX_LEAVE_ACK, "result",
                "Outcome of the last acknowledgement sent when a player leaves this node");
        this.mailOutboxStuck = counters(MailOutboxStuck.class, MAIL_OUTBOX_STUCK, "reason",
                "Outgoing player mail attempts that failed in a way retrying will not fix");
        // 资产通道：rpc × outcome 全部预注册（3 × 7 条，有界），抓取时没有调用过的组合也是 0
        this.assetOps = new EnumMap<>(AssetRpc.class);
        for (AssetRpc rpc : AssetRpc.values()) {
            EnumMap<AssetOpResult, Counter> byResult = new EnumMap<>(AssetOpResult.class);
            for (AssetOpResult result : AssetOpResult.values()) {
                byResult.put(result, Counter.builder(ASSET_OPS)
                        .description("跨进程资产调用（debit / abort_debit / credit）的结局；overloaded / error 是没拿到 scene 答复的传输失败")
                        .tag("rpc", rpc.wireName())
                        .tag("outcome", tagValue(result))
                        .register(registry));
            }
            assetOps.put(rpc, byResult);
        }
        // 主世界频道（批次 5.1，scene-channels-spec §6.2）：全部预注册，不带 zone / scene_id / 节点号
        Gauge.builder(CHANNELS, activeChannels, AtomicInteger::get)
                .description("本节点的主世界频道数（active = 承载中，draining = 排空中）")
                .tag("state", "active")
                .register(registry);
        Gauge.builder(CHANNELS, drainingChannels, AtomicInteger::get)
                .description("本节点的主世界频道数（active = 承载中，draining = 排空中）")
                .tag("state", "draining")
                .register(registry);
        this.channelPlanApplies = counters(ChannelPlanApply.class, CHANNEL_PLAN_APPLIES, "result",
                "频道计划的应用：applied = 应用了一个新版本；rejected = 其中一条记录被拒；skipped_lease = 节点号租约无效跳过一次拉取");
        this.channelPlanPollFailures = Counter.builder(CHANNEL_PLAN_POLL_FAILURES)
                .description("频道计划拉取（读版本号 / 整读 / 投递逻辑线程应用）失败的次数；失败时什么也不应用，下一秒重试")
                .register(registry);
        this.channelRelocations = counters(ChannelRelocation.class, CHANNEL_RELOCATIONS, "result",
                "排空频道里的玩家改派 / 进场重定向（每人每次计一次）");
        // 跨节点换图（批次 5.2，scene-handoff-spec §7.2）：全部预注册，不带 player / zone / 场景实例号 / 节点号
        this.switchResolves = counters(SwitchResolve.class, SWITCH_RESOLVES, "result",
                "63 远端去向的选目标结果（经 scene-manager 的每次恰好计一次）");
        // 批次 5.4 起多一个 reason 标签（player = 63 跨节点换图，travel = 226 跨 zone 传送）：reason × result 全部预注册
        this.transfers = new EnumMap<>(TransferReason.class);
        for (TransferReason reason : TransferReason.values()) {
            EnumMap<TransferResult, Counter> byResult = new EnumMap<>(TransferResult.class);
            for (TransferResult result : TransferResult.values()) {
                byResult.put(result, Counter.builder(TRANSFERS)
                        .description("冻结交出的结局（每次冻结恰好终结一次）：reason = player 是跨节点换图，travel 是跨 zone 传送")
                        .tag("reason", tagValue(reason))
                        .tag("result", tagValue(result))
                        .register(registry));
            }
            transfers.put(reason, byResult);
        }
        this.transferFreeze = Timer.builder(TRANSFER_FREEZE)
                .description("跨节点换图 / 跨 zone 传送的冻结时长（从冻结到交出结局处理完）")
                .serviceLevelObjectives(TRANSFER_FREEZE_BUCKETS)
                .register(registry);
        // 跨 zone 传送（批次 5.4，zone-travel-spec §7.2）：全部预注册，不带 player / zone / 节点号
        this.travelRequests = counters(TravelRequest.class, TRAVEL_REQUESTS, "result",
                "226 TravelToZone 在受理之前的结局（每条请求恰好计一次）：accepted = 应答 {0}，其余各回一个拒绝码");
        this.travelResolves = counters(TravelResolve.class, TRAVEL_RESOLVES, "result",
                "226 受理之后选目标（scene-manager 选 gate、签票据）的结局（每次受理恰好计一次）");
        this.travelPlacements = counters(TravelPlacement.class, TRAVEL_PLACEMENTS, "result",
                "跨 zone 传送交出之后写待落点记录的结局（写失败照样发重定向帧）");
        this.travelFramesWithheld = Counter.builder(TRAVEL_FRAMES_WITHHELD)
                .description("跨 zone 传送已交出、待落点写完时墓碑已被交叉的离开消费，重定向帧不发（帧发出之后才交叉的由 gate 计 stale / orphan）")
                .register(registry);
        Gauge.builder(TRAVEL_FRAMES_PENDING, travelFramesPending, AtomicInteger::get)
                .description("已交出并移出世界、重定向帧还没发出的旅客数（待落点在写）；应很快回到 0")
                .register(registry);
        Gauge.builder(TRANSFERS_IN_FLIGHT, transfersInFlight, AtomicInteger::get)
                .description("冻结中（交出在途）的玩家数")
                .register(registry);
        this.transferEnters = counters(TransferEnter.class, TRANSFER_ENTERS, "result",
                "目标节点上交出进场（PlayerEnter.transfer）的结果");
        this.postFreezeMutations = Counter.builder(TRANSFER_POST_FREEZE_MUTATIONS)
                .description("交出提交后发现冻结期间状态被改过（漏掉的冻结闸），应恒为 0")
                .register(registry);
        this.frozenRejections = counters(FrozenRejection.class, FROZEN_REJECTIONS, "kind",
                "冻结闸（跨节点换图交出在途）在入口挡掉的操作：request = 回 1005，asset_op = 资产通道 RETRY 27003，move = 移动上行静默丢");
        this.battleGateRejects = counters(BattleGate.class, BATTLE_GATE_REJECTS, "gate",
                "回合制战斗在途闸挡掉的操作（scene-battle-spec §7.13）");
        // 镜像 / 副本实例（批次 5.3，dungeon-mirror-spec §8.2）：全部预注册，不带 zone / scene_id / 节点号 / player
        this.instances = new EnumMap<>(InstanceKind.class);
        this.instanceLifecycle = new EnumMap<>(InstanceKind.class);
        for (InstanceKind kind : InstanceKind.values()) {
            EnumMap<InstanceState, AtomicInteger> byState = new EnumMap<>(InstanceState.class);
            for (InstanceState state : InstanceState.values()) {
                AtomicInteger holder = new AtomicInteger();
                Gauge.builder(INSTANCES, holder, AtomicInteger::get)
                        .description("本节点的镜像 / 副本实例数（active = 承载中，reclaiming = 回收宽限中，draining = 级联 / 显式销毁排空中）")
                        .tag("kind", tagValue(kind))
                        .tag("state", tagValue(state))
                        .register(registry);
                byState.put(state, holder);
            }
            instances.put(kind, byState);
            EnumMap<InstanceEvent, Counter> byEvent = new EnumMap<>(InstanceEvent.class);
            for (InstanceEvent event : InstanceEvent.values()) {
                byEvent.put(event, Counter.builder(INSTANCE_LIFECYCLE)
                        .description("镜像 / 副本实例的生命周期事件（建、拒建、进入回收宽限、复活、级联、各种销毁）")
                        .tag("kind", tagValue(kind))
                        .tag("event", tagValue(event))
                        .register(registry));
            }
            instanceLifecycle.put(kind, byEvent);
        }
        this.mirrorRequests = counters(MirrorRequest.class, MIRROR_REQUESTS, "result",
                "63 镜像分支的同步结局：accepted = 受理（应答 {0}），其余各回 3005");
        this.mirrorResolves = counters(MirrorResolve.class, MIRROR_RESOLVES, "result",
                "63 镜像分支取号结果的结局（每次受理恰好计一次）");
        this.saveStages = new EnumMap<>(SaveStage.class);
        for (SaveStage stage : SaveStage.values()) {
            Duration[] buckets = stage == SaveStage.DB_WRITE ? STORAGE_BUCKETS : LOGIC_BUCKETS;
            saveStages.put(stage, Timer.builder(SAVE_STAGE)
                    .description("玩家存盘各阶段耗时（assemble / dirty_check / serialize / db_write，无 player_id 标签）")
                    .tag("stage", tagValue(stage))
                    .serviceLevelObjectives(buckets)
                    .register(registry));
        }
        this.periodicSaveCallback = logicTimer(PERIODIC_SAVE_CALLBACK, "周期存盘单次回调总耗时");
        this.periodicSaveSlow = Counter.builder(PERIODIC_SAVE_SLOW)
                .description("周期存盘单次回调超过 10ms 的次数")
                .register(registry);
    }

    /** 不导出任何指标的实例（测试 / 不关心指标的装配用）：没有子注册表的 {@link CompositeMeterRegistry} 上计量器都是空操作。 */
    public static SceneMetrics noop() {
        return new SceneMetrics(new CompositeMeterRegistry());
    }

    // ================================================================ 状态量（启动装配时绑定一次）

    /** 逻辑线程待执行的任务数（{@code game.scene.logic.pending.tasks}）。{@code pending} 在抓取线程上调用，必须线程安全、不阻塞。 */
    public void bindLogicQueue(IntSupplier pending) {
        Gauge.builder(LOGIC_PENDING, () -> pending.getAsInt())
                .description("场景逻辑线程待执行的任务数（链路帧、存储回调、归属事件；不含定时的帧任务）")
                .register(registry);
    }

    /** 逻辑线程的心跳（{@code game_loop_last_completed_epoch_seconds{service="scene",loop="logic"}}）。 */
    public LoopLiveness watchLogicLoop(ScheduledExecutorService logic) {
        return LoopLivenessMeters.watchLogicLoop(registry, "scene", logic);
    }

    public void bindNodeIdentity(IntSupplier identity, IntSupplier evacuating) {
        Gauge.builder("game.scene.node.identity", () -> identity.getAsInt())
                .description("节点身份：0有效，1挂起，2被占用").register(registry);
        Gauge.builder("game.scene.node.evacuating", () -> evacuating.getAsInt())
                .description("本节点是否正在疏散").register(registry);
    }

    public void linkIdleClosed() { registry.counter("game.scene.link.idle.closes").increment(); }
    public void linkIdleIgnored() { registry.counter("game.scene.link.idle.ignored").increment(); }

    /** 未登记仍由本进程承担，已登记未应用只保留小凭据；均无玩家维度。 */
    public void bindFinalSaveRecovery(IntSupplier unregistered,IntSupplier awaitingApplied,IntSupplier undelivered) {
        Gauge.builder("game.scene.final.save.unregistered",()->unregistered.getAsInt())
                .description("尚未取得SQL最终接管凭据的冻结快照数，非零停机必须记unclean").register(registry);
        Gauge.builder("game.scene.final.save.awaiting.applied",()->awaitingApplied.getAsInt())
                .description("已取得接管凭据但尚未确认player_state最终提交的本地凭据数").register(registry);
        Gauge.builder("game.scene.final.save.undelivered.results",()->undelivered.getAsInt())
                .description("最终结果投递失败或仍未执行的数量，独立于SQL未登记数并使停机unclean").register(registry);
    }

    /** 接入本节点的 gate 链路连接数（含握手中，{@code game.scene.gate.links}）。同上，必须线程安全、不阻塞。 */
    public void bindGateLinkCount(IntSupplier links) {
        Gauge.builder(GATE_LINKS, () -> links.getAsInt())
                .description("接入本节点的 gate 链路连接数（含握手中）")
                .register(registry);
    }

    /**
     * 存储线程池的 Micrometer 标准线程池指标（{@code executor_queued_tasks} / {@code executor_active_threads} /
     * {@code executor_queue_remaining_tasks} / {@code executor_completed_tasks_total} …，标签 {@code name=scene-storage}）。
     * 只绑定只读状态，不包装执行器（拒绝语义不变）。
     */
    public void bindStorageExecutor(ExecutorService executor) {
        new ExecutorServiceMetrics(executor, STORAGE_EXECUTOR_NAME, Tags.empty()).bindTo(registry);
    }

    /**
     * 全服产出封禁名单的同步状态：名单条目数（{@code game.scene.gain.block.entries}）与距上次成功同步的秒数
     * （{@code game.scene.gain.block.sync.age}，同步一直失败时持续增长——名单可能已过时，要告警）。回调在抓取线程上调用，
     * 必须线程安全、不阻塞。
     */
    public void bindGainBlocks(IntSupplier entries, DoubleSupplier syncAgeSeconds) {
        Gauge.builder(GAIN_BLOCK_ENTRIES, () -> entries.getAsInt())
                .description("本节点当前生效的全服产出封禁条目数")
                .register(registry);
        Gauge.builder(GAIN_BLOCK_SYNC_AGE, () -> syncAgeSeconds.getAsDouble())
                .description("距上次成功从 Redis 同步全服产出封禁名单的秒数")
                .baseUnit("seconds")
                .register(registry);
    }

    /** 全服产出封禁名单同步失败一次（{@code game.scene.gain.block.sync.failures}；沿用上次的名单）。 */
    public void gainBlockSyncFailed() {
        Counter.builder(GAIN_BLOCK_SYNC_FAILURES).description("全服产出封禁名单同步失败（沿用上次的名单）")
                .register(registry).increment();
    }

    /** 一次获取被全服产出封禁拒绝（{@code game.scene.gain.blocked{category}}，category 取固定集合）。 */
    public void gainBlocked(String category) {
        Counter.builder(GAIN_BLOCKED).description("被全服产出封禁拒绝的获取").tag("category", category)
                .register(registry).increment();
    }

    /**
     * 回给玩家的一个 tip 码是服务端内部故障（{@code rpc_inband_fault_total{method, code}}，与 {@code rpc_inband_fault} 日志一一对应）。
     * 取值有界：method 是契约里的客户端方法「服务短名/方法」，code 是 Tip.xlsx 标了 fault 的码。
     */
    public void inbandFault(String method, int code) {
        Counter.builder(INBAND_FAULTS).description("Tip codes sent to players that Tip.xlsx marks as server faults")
                .tag("method", method).tag("code", Integer.toString(code))
                .register(registry).increment();
    }

    /** 物品类告警的 currency_type 标签值（同一指标的每条序列标签键要一致）。 */
    public static final String NO_CURRENCY_TYPE = "none";

    /**
     * 一次获取异常告警（{@code game.scene.gain.anomalies{category, currency_type}}）。currency_type 只取已知币种
     * （个位数），物品类告警填 {@value #NO_CURRENCY_TYPE}、不带 config id（高基数，见 AGENTS §5），玩家号与配置号只进日志。
     */
    public void gainAnomaly(String category, String currencyType) {
        Counter.builder(GAIN_ANOMALIES).description("获取异常告警（滑动窗口内次数或累计量超阈值，每次越线计一次）")
                .tag("category", category).tag("currency_type", currencyType)
                .register(registry).increment();
    }

    /**
     * 某场景配置下的在线人数（{@code game.scene.players{scene_config}}，同配置的各条频道合计）。由逻辑线程在人数变化后
     * 推送<b>绝对值</b>（不是增量，漏推一次不会累积误差）；某配置第一次推送时注册它的 Gauge。
     */
    public void scenePlayers(int sceneConfigId, int players) {
        AtomicInteger value = scenePlayers.get(sceneConfigId);
        if (value == null) {
            value = scenePlayers.computeIfAbsent(sceneConfigId, id -> {
                AtomicInteger holder = new AtomicInteger();
                Gauge.builder(PLAYERS, holder, AtomicInteger::get)
                        .description("场景配置下的在线玩家数（同配置各频道合计）")
                        .tag("scene_config", Integer.toString(id))
                        .register(registry);
                return holder;
            });
        }
        value.set(players);
    }

    // ================================================================ 主世界频道（批次 5.1）

    /** 本节点承载中 / 排空中的频道数（{@code game.scene.channels{state}}）。逻辑线程在频道增删、状态变化后推绝对值。 */
    public void channels(int active, int draining) {
        activeChannels.set(active);
        drainingChannels.set(draining);
    }

    /** 频道计划应用的一次结局（任意线程：逻辑线程记 applied / rejected，拉取线程记 skipped_lease）。 */
    public void channelPlanApply(ChannelPlanApply result) {
        channelPlanApplies.get(result).increment();
    }

    /** 一次频道计划拉取失败（拉取线程）。 */
    public void channelPlanPollFailed() {
        channelPlanPollFailures.increment();
    }

    /** 一次改派 / 进场重定向（逻辑线程）。 */
    public void channelRelocation(ChannelRelocation result) {
        channelRelocations.get(result).increment();
    }

    // ================================================================ 跨节点换图（批次 5.2）

    /** 一次远端选目标的结果（逻辑线程）。 */
    public void switchResolve(SwitchResolve result) {
        switchResolves.get(result).increment();
    }

    /** 一次交出终结（逻辑线程）：按用途计结局，并记从冻结到此刻的冻结时长。 */
    public void transfer(TransferReason reason, TransferResult result, long frozenNanos) {
        transfers.get(reason).get(result).increment();
        transferFreeze.record(Math.max(0, frozenNanos), TimeUnit.NANOSECONDS);
    }

    /**
     * 跨 zone 传送已交出（已按 {@link TransferResult#HANDED_OFF} 终结）之后重定向帧确定没写出（逻辑线程；zone-travel-spec TF7）：
     * 另计一次 {@code transfers{reason = travel, result = link_gone}}，不记冻结时长（冻结在交出提交时已结束）。
     */
    public void travelLinkGone() {
        transfers.get(TransferReason.TRAVEL).get(TransferResult.LINK_GONE).increment();
    }

    // ================================================================ 跨 zone 传送（批次 5.4）

    /** 一条 226 在受理之前的结局（逻辑线程）。 */
    public void travelRequest(TravelRequest result) {
        travelRequests.get(result).increment();
    }

    /** 一次 226 选目标的结局（逻辑线程）。 */
    public void travelResolve(TravelResolve result) {
        travelResolves.get(result).increment();
    }

    /** 一次待落点写入的结局（逻辑线程）。 */
    public void travelPlacement(TravelPlacement result) {
        travelPlacements.get(result).increment();
    }

    /**
     * 跨 zone 传送已交出（已按 {@link TransferResult#HANDED_OFF} 终结），待落点写完时墓碑已被交叉的 {@code PlayerLeave} 消费（或被同会话的新墓碑取代），
     * 重定向帧不发（逻辑线程；{@code game.scene.travel.frames.withheld}）。只计帧发出<b>之前</b>的交叉：帧发出之后墓碑再被消费的，那一帧到 gate 时
     * 会话已离开，由 gate 计 {@code redirects{travel, stale / orphan}}，这里不计，免得同一次旅途在勾稽里算两遍（见 {@link TransferResult}）。
     */
    public void travelFrameWithheld() {
        travelFramesWithheld.increment();
    }

    /**
     * 已移出世界、重定向帧还没发出的旅客数（{@code game.scene.travel.frames.pending}；逻辑线程在变化后推绝对值）。
     * 本批只有计数，停服次序不读它（留给 5.5 的收敛谓词）。
     */
    public void travelFramesPending(int count) {
        travelFramesPending.set(count);
    }

    /** 冻结中的玩家数（逻辑线程在变化后推绝对值）。 */
    public void transfersInFlight(int count) {
        transfersInFlight.set(count);
    }

    /** 目标节点上一次交出进场的结果（逻辑线程）。 */
    public void transferEnter(TransferEnter result) {
        transferEnters.get(result).increment();
    }

    /** 交出提交后发现冻结期间状态被改过（逻辑线程；应恒为 0，非 0 说明有入口漏了冻结闸）。 */
    public void postFreezeMutation() {
        postFreezeMutations.increment();
    }

    /** 冻结闸在入口挡掉一次操作（逻辑线程：请求分发、资产通道）。 */
    public void frozenRejection(FrozenRejection kind) {
        frozenRejections.get(kind).increment();
    }

    /** 回合制战斗在途闸挡掉一次操作（任意线程）。 */
    public void battleGateReject(BattleGate gate) {
        battleGateRejects.get(gate).increment();
    }

    // ================================================================ 镜像 / 副本实例（批次 5.3）

    /** 某种实例的各状态数量（{@code game.scene.instances{kind, state}}）。逻辑线程在实例增删、状态变化后推绝对值。 */
    public void instances(InstanceKind kind, int active, int reclaiming, int draining) {
        Map<InstanceState, AtomicInteger> byState = instances.get(kind);
        byState.get(InstanceState.ACTIVE).set(active);
        byState.get(InstanceState.RECLAIMING).set(reclaiming);
        byState.get(InstanceState.DRAINING).set(draining);
    }

    /** 一个实例生命周期事件（逻辑线程）。 */
    public void instanceLifecycle(InstanceKind kind, InstanceEvent event) {
        instanceLifecycle.get(kind).get(event).increment();
    }

    /** 一次 63 镜像请求的同步结局（逻辑线程）。 */
    public void mirrorRequest(MirrorRequest result) {
        mirrorRequests.get(result).increment();
    }

    /** 一次镜像取号结果的结局（逻辑线程）。 */
    public void mirrorResolve(MirrorResolve result) {
        mirrorResolves.get(result).increment();
    }

    /**
     * dev 管理口的一次调用（{@code game.scene.admin.requests{op, status}}；HTTP 线程）。op 只取 {@link #ADMIN_OP_INSTANCE_CREATE} /
     * {@link #ADMIN_OP_INSTANCE_DESTROY} / {@link #ADMIN_OP_PLAYER_TELEPORT} / {@link #ADMIN_OP_OTHER}，status 是 HTTP 状态码（有界）。
     */
    public void adminRequest(String op, int status) {
        Counter.builder(ADMIN_REQUESTS).description("scene 管理端口 /admin/** 的调用（鉴权失败也计）")
                .tag("op", op).tag("status", Integer.toString(status))
                .register(registry).increment();
    }

    // ================================================================ 逻辑线程

    /**
     * 给投递到逻辑线程的任务计时：投递时刻（调用本方法时）起算排队等待（{@code game.scene.logic.task.wait}），
     * 开始执行起算执行耗时（{@code game.scene.logic.task.run}，任务抛异常也记）。用注册表的单调时钟。
     */
    public Runnable timeLogicTask(Runnable task) {
        long queued = clock.monotonicTime();
        return () -> {
            long started = clock.monotonicTime();
            logicTaskWait.record(started - queued, TimeUnit.NANOSECONDS);
            try {
                task.run();
            } finally {
                logicTaskRun.record(clock.monotonicTime() - started, TimeUnit.NANOSECONDS);
            }
        };
    }

    /** 一帧跑完（{@code game.scene.tick}）。 */
    public void tick(long elapsedNanos) {
        tick.record(Math.max(0, elapsedNanos), TimeUnit.NANOSECONDS);
    }

    /** 一个帧内广播阶段跑完（{@code game.scene.broadcast{kind}}），每次执行该阶段记一次。 */
    public void broadcast(BroadcastKind kind, long elapsedNanos) {
        broadcasts.get(kind).record(Math.max(0, elapsedNanos), TimeUnit.NANOSECONDS);
    }

    public void move(MoveResult result) {
        moves.get(result).increment();
    }

    public void actorMoveDelivered(ActorMoveDelivery kind, int pairs) {
        if (pairs > 0) actorMoveDeliveries.get(kind).increment(pairs);
    }

    public void teleport(TeleportReason reason, TeleportResult result) {
        teleports.get(reason).get(result).increment();
    }

    public void teleportSettle(TeleportSettle result) {
        teleportSettles.get(result).increment();
    }

    public void skillRelease(SkillResult result) {
        skillReleases.get(result).increment();
    }

    public void skillInterrupted() {
        skillInterrupts.increment();
    }

    /** 一次组队跟随检查的结局（逻辑线程）。 */
    public void teamFollow(TeamFollowResult result) {
        teamFollows.get(result).increment();
    }

    public void teamFollowEvent(TeamFollowEvent event) {
        teamFollowEvents.get(event).increment();
    }

    /** 一名队员停止被服务器带着走。 */
    public void teamFollowDetached(TeamFollowStopReason reason) {
        teamFollowDetached.get(reason).increment();
    }

    /** 一支跟随队形解散。 */
    public void teamFollowDissolved(TeamFollowStopReason reason) {
        teamFollowDissolved.get(reason).increment();
    }

    /** 一名队员接到了队长身后。 */
    public void teamFollowAttached(TeamFollowPlacement placement) {
        teamFollowAttached.get(placement).increment();
    }

    /** 离线托管角色的一次去留（逻辑线程）。 */
    public void hostedRole(HostedRoleEvent event) {
        hostedRoles.get(event).increment();
    }

    /**
     * 观察者被告知某实体进入视野的次数（{@code game.scene.aoi.changes{change=enter}}）：进场时给进场者的 47 条目、
     * 给看得见进场者的人的 21，以及帧内 47 的条目，一对（观察者, 目标）计一次。瞬移本人只计新增差集，旁人计重建。
     */
    public void aoiEntered(int pairs) {
        if (pairs > 0) {
            aoiEntered.increment(pairs);
        }
    }

    /**
     * 观察者被告知某实体离开视野的次数（{@code game.scene.aoi.changes{change=leave}}）：离场 / 换场景时的 51、帧内 64 的条目，
     * 一对计一次。瞬移本人只计消失差集，旁人计销毁；普通离场者自己的兴趣列表静默清空，不计。
     */
    public void aoiLeft(int pairs) {
        if (pairs > 0) {
            aoiLeft.increment(pairs);
        }
    }

    /** 服务器压力给 AOI 定的容量（每秒一次）：模拟步利用率、压力两个百分数，以及这次因容量收缩裁掉的条目数。 */
    public void aoiLoad(int stepUtilizationPercent, int pressurePercent, int trimmedEntries) {
        aoiStepUtilization.set(stepUtilizationPercent);
        aoiPressure.set(pressurePercent);
        aoiTrimmed.increment(trimmedEntries);
    }

    // ================================================================ 存储

    public void periodicSave(PeriodicSave result) {
        periodicSaves.get(result).increment();
    }

    /** 记录存盘单个阶段耗时（任意线程安全）。 */
    public void saveStage(SaveStage stage, long elapsedNanos) {
        saveStages.get(stage).record(Math.max(0L, elapsedNanos), TimeUnit.NANOSECONDS);
    }

    /** 记录一次周期存盘回调总耗时；超过 10ms 时另计慢回调次数。 */
    public void periodicSaveCallback(long elapsedNanos) {
        long clamped = Math.max(0L, elapsedNanos);
        periodicSaveCallback.record(clamped, TimeUnit.NANOSECONDS);
        if (clamped > PERIODIC_SAVE_SLOW_THRESHOLD_NANOS) {
            periodicSaveSlow.increment();
        }
    }

    /**
     * 一个存储写任务结束（{@code game.scene.storage.writes{op, result}}）；耗时从存储线程开始执行起算，含重试等待。
     * 不在 {@link StorageOp#results()} 里的组合不记（调用方的编程错误；不抛，存储线程还要接着投递结局）。
     */
    public void storageWrite(StorageOp op, WriteResult result, long elapsedNanos) {
        Timer timer = storageWrites.get(op).get(result);
        if (timer != null) {
            timer.record(Math.max(0, elapsedNanos), TimeUnit.NANOSECONDS);
        }
    }

    // ================================================================ gate 链路

    /** 从链路收到一帧（{@code game.scene.link.frames{direction=in}}，含握手帧与握手被拒后丢弃的帧）。 */
    public void linkFrameIn(NodeLinkFrame.BodyCase type) {
        framesIn.get(type).increment();
    }

    /** 一帧已交给链路写出（{@code game.scene.link.frames{direction=out}}）。 */
    public void linkFrameOut(NodeLinkFrame.BodyCase type) {
        framesOut.get(type).increment();
    }

    public void linkFrameDropped(LinkDrop reason) {
        linkDrops.get(reason).increment();
    }

    /** 丢掉一条审计记录。 */
    public void auditDropped(AuditDrop reason) {
        auditDrops.get(reason).increment();
    }

    // ================================================================ 收件箱消费与待寄邮件

    /** 本节点的收件箱消费状态（装配时一次，进程内不变）：配置开关开着没有、消费注册表自检过没过。 */
    public void bindInboxConsumer(boolean switchedOn, boolean registryBroken) {
        Gauge.builder(INBOX_CONSUMER_ENABLED, () -> switchedOn ? 1 : 0)
                .description("Whether game.scene.inbox.consumer-enabled is on for this node")
                .register(registry);
        Gauge.builder(INBOX_REGISTRY_BROKEN, () -> registryBroken ? 1 : 0)
                .description("Whether the inbox consumer registry failed its self-check, which stops inbox consumption on this node")
                .register(registry);
    }

    /** 停用中的「玩家 × 域」数，按原因；表里没有的原因归零。 */
    public void inboxHaltedPlayerDomains(Map<HaltReason, Integer> counts) {
        inboxHaltedPlayerDomains.forEach((reason, gauge) -> gauge.set(counts.getOrDefault(reason, 0)));
    }

    public void inboxLedgerInvalidPlayers(int count) {
        inboxLedgerInvalidPlayers.set(count);
    }

    public void inboxEvent(InboxEvent event) {
        inboxEvents.get(event).increment();
    }

    /** 某个域的延后原因变成了 {@code reason}。 */
    public void inboxDeferralStarted(DeferReason reason) {
        inboxDeferralStarts.get(reason).increment();
    }

    public void inboxLeaveAck(InboxLeaveAck result) {
        inboxLeaveAcks.get(result).increment();
    }

    public void mailOutboxStuck(MailOutboxStuck reason) {
        mailOutboxStuck.get(reason).increment();
    }

    // ================================================================ 资产通道（跨进程）

    /** 一次跨进程资产调用的结局（任意线程：回写线程或 Dubbo 业务线程）。 */
    public void assetOp(AssetRpc rpc, AssetOpResult result) {
        assetOps.get(rpc).get(result).increment();
    }

    /**
     * 资产通道在途调用数（{@code game.scene.asset.ops.inflight}；已占在途名额、还没回写的）。{@code inFlight} 在抓取线程上调用，
     * 必须线程安全、不阻塞。
     */
    public void bindAssetOpsInFlight(IntSupplier inFlight) {
        Gauge.builder(ASSET_OPS_INFLIGHT, () -> inFlight.getAsInt())
                .description("资产通道在途调用数（上限 game.scene.asset-op-max-inflight，超出直接回过载）")
                .register(registry);
    }

    /** 资产通道回写线程池（{@code executor.*{name="scene-asset-reply"}}）。 */
    public void bindAssetReplyExecutor(ExecutorService executor) {
        new ExecutorServiceMetrics(executor, ASSET_REPLY_EXECUTOR_NAME, Tags.empty()).bindTo(registry);
    }

    /** 一条链路因逻辑线程积压而暂停读取（{@code game.scene.link.backpressure.pauses}）。 */
    public void linkReadPaused() {
        linkPauses.increment();
    }

    // ================================================================ 内部

    private Timer logicTimer(String name, String description) {
        return Timer.builder(name).description(description).serviceLevelObjectives(LOGIC_BUCKETS).register(registry);
    }

    private Counter aoiCounter(String change) {
        return Counter.builder(AOI_CHANGES)
                .description("视野变化通知（观察者被告知某实体进入 / 离开视野），一对（观察者, 目标）计一次")
                .tag("change", change)
                .register(registry);
    }

    private Counter teamFollowEventCounter(String event, String reason) {
        return Counter.builder(TEAM_FOLLOW_EVENTS)
                .description("Team follow events, one per metric=team_follow_* log line; detached and dissolved carry the stop reason sent to clients")
                .tag("event", event).tag("reason", reason).register(registry);
    }

    private Map<TeamFollowStopReason, Counter> teamFollowStopCounters(String event) {
        EnumMap<TeamFollowStopReason, Counter> map = new EnumMap<>(TeamFollowStopReason.class);
        for (TeamFollowStopReason reason : TeamFollowStopReason.values()) {
            if (reason != TeamFollowStopReason.UNRECOGNIZED) {
                map.put(reason, teamFollowEventCounter(event, tagValue(reason).substring("team_follow_stop_reason_".length())));
            }
        }
        return map;
    }

    private <E extends Enum<E>> Map<E, Counter> counters(Class<E> type, String name, String tag, String description) {
        EnumMap<E, Counter> map = new EnumMap<>(type);
        for (E value : type.getEnumConstants()) {
            map.put(value, Counter.builder(name).description(description).tag(tag, tagValue(value)).register(registry));
        }
        return map;
    }

    private Map<NodeLinkFrame.BodyCase, Counter> frameCounters(String direction) {
        EnumMap<NodeLinkFrame.BodyCase, Counter> map = new EnumMap<>(NodeLinkFrame.BodyCase.class);
        for (NodeLinkFrame.BodyCase type : NodeLinkFrame.BodyCase.values()) {
            map.put(type, Counter.builder(LINK_FRAMES)
                    .description("gate ↔ scene 链路帧（in = 从链路收到，out = 已交给链路写出）")
                    .tag("direction", direction)
                    .tag("type", tagValue(type))
                    .register(registry));
        }
        return map;
    }

    static String tagValue(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
