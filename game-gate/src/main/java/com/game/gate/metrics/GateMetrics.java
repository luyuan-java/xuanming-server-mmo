package com.game.gate.metrics;

import com.game.api.proto.NodeLinkFrame;
import com.game.common.net.ConnectionAdmissionController;
import com.game.common.token.GateTokens;
import com.game.common.token.SpectateTickets;
import com.game.net.client.ClientFrameException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntSupplier;

/**
 * gate 的低基数指标（Micrometer，经 actuator 以 Prometheus 格式导出，见 architecture.md §11）。
 * 指标名与标签只在这里定义，业务代码只调语义方法。
 *
 * <p><b>标签基数约束</b>（AGENTS.md §5）：不以 player_id / session_id / 账号 / IP 作标签。消息维度只用契约里客户端可发的
 * 方法名（{@code MessageIdRegistry} 的客户端白名单，有界）；不认识的消息号一律归到 {@code unknown}，
 * 公网流量造不出新的时间序列。其余标签都是本类里的枚举。
 *
 * <p><b>线程安全</b>：任意线程可调（Netty I/O 线程、Dubbo 回调线程、链路线程）。枚举维度的计数器在构造时建好放进只读表，
 * 热路径不拼标签；按消息方法的计数器首次出现时注册一次，之后查表（例外：战斗上行拒绝 {@code result=battle_rejected}
 * 的那几条由会话层在装配时经 {@link #registerRequest} 预建）。
 */
public final class GateMetrics {

    static final String SESSIONS_ACTIVE = "game.gate.sessions.active";
    static final String SCENE_LINKS = "game.gate.scene.links";
    static final String HANDSHAKES = "game.gate.handshakes";
    static final String CLIENT_REQUESTS = "game.gate.client.requests";
    static final String INVALID_FRAMES = "game.gate.client.invalid.frames";
    static final String DISCONNECTS = "game.gate.disconnects";
    static final String BACKEND_CALLS = "game.gate.backend.calls";
    static final String LINK_FRAMES = "game.gate.link.frames";
    static final String LINK_DROPPED = "game.gate.link.dropped";
    static final String LINK_EVENTS = "game.gate.link.events";
    static final String PUSHES = "game.gate.pushes";
    static final String SCENE_TRANSFERS = "game.gate.scene.transfers";
    static final String SCENE_LANE_EVENTS = "game.gate.scene.lane.events";
    static final String REDIRECTS = "game.gate.redirects";
    static final String DRAIN_MIGRATIONS = "game.gate.drain.migrations";
    static final String DRAIN_MIGRATION_ACTIVE = "game.gate.drain.migration.active";
    static final String DRAIN_MIGRATION_IN_FLIGHT = "game.gate.drain.migration.in.flight";
    static final String SPECTATE_SUBSCRIBERS = "game.gate.spectate.subscribers";
    static final String SPECTATE_ENTRIES = "game.gate.spectate.entries";
    static final String SPECTATE_FRAMES = "game.gate.spectate.frames";
    static final String SPECTATE_FANOUT = "game.gate.spectate.fanout";
    static final String SPECTATE_TICKET_REJECTS = "game.gate.spectate.ticket.rejects";
    static final String SPECTATE_SOURCE_LOST = "game.gate.spectate.source.lost";
    static final String SPECTATE_CHANNEL_FAILURES = "game.gate.spectate.channel.failures";
    static final String WEBSOCKET_HANDSHAKES = "game.gate.websocket.handshakes";
    static final String WEBSOCKET_PROTOCOL_CLOSED = "game.gate.websocket.protocol.closed";
    /** 与主仓 deploy/k8s/gate-connection-alerts.yaml 共享同名 Prometheus 指标。 */
    static final String ADMISSION_REJECTED = "gate.rejected";
    static final String HANDSHAKE_DURATION_MS = "gate.handshake.duration.ms";
    private static final double[] HANDSHAKE_DURATION_BUCKETS_MS = {
            10, 25, 50, 100, 250, 500, 1_000, 2_500, 5_000, 10_000};

    /** 不在客户端白名单里的消息号（以及没有路由的请求）统一用的标签值。 */
    public static final String UNKNOWN = "unknown";

    /**
     * 延迟直方图的桶边界（Prometheus {@code _bucket{le=...}}）。固定 11 个，覆盖 5ms～10s（Dubbo 调用超时 5s）；
     * 不开百分位直方图：它每个时间序列要带上百个桶。
     */
    static final Duration[] LATENCY_BUCKETS = {
            Duration.ofMillis(5), Duration.ofMillis(10), Duration.ofMillis(25), Duration.ofMillis(50),
            Duration.ofMillis(100), Duration.ofMillis(250), Duration.ofMillis(500), Duration.ofSeconds(1),
            Duration.ofMillis(2500), Duration.ofSeconds(5), Duration.ofSeconds(10)};

    /** 令牌握手结果（{@code game.gate.handshakes{result}}）。 */
    public enum HandshakeResult {
        OK,
        BAD_SIGNATURE,
        BAD_PAYLOAD,
        WRONG_GATE,
        WRONG_ZONE,
        EXPIRED,
        /** 连上后在时限内没握手。 */
        TIMEOUT,
        /** 没握手就发业务包（断线自动重连的 robot 会这样）。 */
        MISSING;

        public static HandshakeResult of(GateTokens.Failure failure) {
            return switch (failure) {
                case BAD_SIGNATURE -> BAD_SIGNATURE;
                case BAD_PAYLOAD -> BAD_PAYLOAD;
                case WRONG_GATE -> WRONG_GATE;
                case WRONG_ZONE -> WRONG_ZONE;
                case EXPIRED -> EXPIRED;
            };
        }
    }

    /**
     * 已握手会话上的一个 {@code ClientRequest} 在 gate 的最终去向（{@code game.gate.client.requests{result}}），每个请求恰好计一次。
     * {@code unknown_message} / {@code oversized} / {@code rate_limited} / {@code gm_rejected} 四种即 C++ gate 的「非法包」。
     */
    public enum RequestResult {
        /** 已交给后端（login 调用已发出 / scene 帧已被链路层受理）。login 调用的结果另见 {@code game.gate.backend.calls}。 */
        FORWARDED,
        /** gate 本地处理（观战订阅 {@code GateClientSpectate}）：不转发。凭证被拒另见 {@code game.gate.spectate.ticket.rejects}。 */
        LOCAL,
        /** scene 域消息，但会话不在场景里：回带请求 id 的信封 1003（2026-10-15 起，原为推 23 {1003}；mmorpg client-request-ordering.md O6）。 */
        NOT_IN_SCENE,
        /** scene 链路层不可用（帧未被受理）：回带请求 id 的信封 1003（2026-10-15 起，原为不回任何回执；对齐 mmorpg 的「RpcClient 未挂」）。 */
        LINK_UNAVAILABLE,
        /** Java 版尚未接入的后端域：回带请求 id 的信封 1003（2026-10-15 起，原为推 23 {1003}）。 */
        UNSUPPORTED,
        /** 消息号不存在或不属于客户端协议服务：不回包，计非法包。 */
        UNKNOWN_MESSAGE,
        /** 整包超过 1KB：回 1010，计非法包。 */
        OVERSIZED,
        /** 按消息号超频：回 1008，计非法包。 */
        RATE_LIMITED,
        /** GM 类指令而运行模式不是 dev / test：回带请求 id 的信封 1006（2026-10-15 起，原为 23 推送；mmorpg client-request-ordering.md O6），计非法包，不转发。 */
        GM_REJECTED,
        /**
         * 只走客户端直连的号（战斗服务 {@code BattleClientPlayer} 的 12 个号）发到了大厅连接上：GM 闸之后当场回带请求 id 的信封 1003（2026-10-15 起，原为 23 推送；mmorpg client-request-ordering.md O6），
         * 不计非法包、不断连、不进待处理队列、不过热关停（scene-battle-spec §7.19，D12）。正常客户端不会发，持续增长说明有
         * 旧客户端或误走大厅的战斗上行。这 12 个时间序列在装配时预建（{@link GateMetrics#registerRequest}）。
         */
        BATTLE_REJECTED,
        /** 命中热关停规则：回信封 1003（同基线经路由服看到的形状），不转发、不计非法包。 */
        KILLED,
        /** 会话排队请求超限（login / scene 队列）：断开。 */
        OVERFLOW,
        /**
         * 会话后端 lane 满（排队 + 在途达到 {@code ClientDispatcher.MAX_BACKEND_LANE_DEPTH}）：回带请求 id 的信封 1008，
         * 不断连、不计非法包（与 C++ 版 gate 路由 lane 同形，mmorpg client-request-ordering.md O6）。
         * 场景请求车道满（{@code SceneRequestLane.MAX_DEPTH}）同此；单向消息只丢弃、不回。
         */
        LANE_FULL,
        /**
         * 在会话后端 lane 里排队超过 {@code ClientDispatcher.MAX_BACKEND_LANE_WAIT_NANOS}：不再发出，回带请求 id 的信封 1003，
         * 明确「没有执行」，客户端重试安全（mmorpg client-request-ordering.md O6 / §5.2 不变式 I4）。
         * 场景请求车道里等满 {@code SceneRequestLane.MAX_WAIT_MS} 同此。
         */
        QUEUE_EXPIRED,
        /** 会话已在关闭，排队中或迟到的请求被丢弃。 */
        DROPPED,
        /**
         * 会话已被重定向（推过 124 RedirectToGateNotify，批次 5.4，zone-travel-spec §5.7）：请求不再发出，回带请求 id 的信封 1003
         * （确定没有执行，客户端到新 gate 重试安全），不计非法包。两种来源都计在这里：推 124 时还在排队的请求，回执逐条写在 124 之前；
         * 推过 124 之后新到的请求，当场回执（未知消息号不回包，只计数）。2026-11-11 起，原为一律不回包
         * （mmorpg client-request-ordering.md O4 / O6 / O9，与 C++ 版 gate 路由 lane 同形）。
         */
        REDIRECTED,
        /** 目标后端熔断打开：快速回带请求 id 的信封 1003，不计非法包、不阻滞会话 lane。 */
        CIRCUIT_OPEN
    }

    /** gate 主动断开连接的原因（{@code game.gate.disconnects{reason}}），每次主动断开恰好计一次；客户端自己断开、停服 / 丢租约的批量关闭不计。 */
    public enum DisconnectReason {
        CLIENT_IDLE,
        HANDSHAKE_TIMEOUT,
        /** 验签后 60 秒内未完成登录绑定（防已验签连接只发心跳不登录长期占满 gate 人数）。 */
        LOGIN_TIMEOUT,
        HANDSHAKE_REJECTED,
        NO_HANDSHAKE,
        /** 非法包累计到阈值。 */
        ILLEGAL_PACKETS,
        PENDING_OVERFLOW,
        /** 客户端写缓冲越过高水位（客户端不读）。 */
        WRITE_BUFFER_FULL,
        /** 帧格式非法（解码层）。 */
        INVALID_FRAME,
        SESSION_ID_EXHAUSTED,
        /** login 下发 CloseSession。 */
        SERVER_DIRECTIVE,
        /** scene 发来 PlayerKicked（顶号 / 失去归属）。 */
        KICKED,
        /** 会话所在的 scene 链路断开。 */
        SCENE_LINK_DOWN,
        SCENE_LINK_SUPERSEDED,
        SCENE_ENTRY_FAILED,
        /** 服务端经推送通道踢下线（GatePush.kick_tip_id）。 */
        SERVER_KICK,
        /**
         * 跨节点换图交出之后没能落到目标节点（目标节点拒绝、到目标的链路不可用 / 建链失败、改绑指令非法）：
         * 推 23 {tip} 后断开，不回大厅、不发 34（scene-handoff-spec D5 / D11）。
         * 重定向帧 / 重定向指令内容非法（{@code game.gate.redirects{result = invalid}}，批次 5.4）推 23 {3027} 后断开，也计在这里。
         */
        TRANSFER_FAILED,
        /**
         * 已重定向的会话（推过 124，批次 5.4）在收口时限（{@code game.gate.redirect-linger}）内没有自己断开：到点直接关，不推 tip。
         */
        REDIRECT_LINGER,
        /** 本 gate 当前连接数已达到 {@code game.gate.max-connections} 硬上限，拒连兜底。 */
        MAX_CONNECTIONS,
        /** 承压期命中公网来源前缀限速，拒连保护。 */
        SOURCE_RATE_LIMITED
    }

    /** 重定向（给客户端推 124 RedirectToGateNotify，批次 5.4）的来源（{@code game.gate.redirects{source}}）。 */
    public enum RedirectSource {
        /** 226 跨 zone 传送：源 scene 发来带 {@code redirect} 的 {@code PlayerTransfer}。 */
        TRAVEL,
        /** 登录期重定向（GO-5）：login 在 EnterGame 的应答里带 {@code RedirectToGate} 会话指令。 */
        LOGIN,
        /** 排空迁移：本 gate 正在排空，把在线连接迁到同区别的 gate（{@code GateDrainMigrator}）。只会出现 sent 与 invalid。 */
        DRAIN
    }

    /**
     * 排空迁移里一次要票的进展（{@code game.gate.drain.migrations{result}}）：每次要票先计 {@code REQUESTED}，
     * 应答回来再计其余之一（{@code OFFERED} = 已推 124）。
     */
    public enum DrainMigration {
        REQUESTED,
        OFFERED,
        /** login 说本 gate 没在排空 / 迁移开关关着：本轮停。 */
        NOT_DRAINING,
        DISABLED,
        /** 同区没有合格的目标 gate：这个会话过一会儿再试。 */
        NO_TARGET,
        /** 调用失败、login 签不出票，或票据内容不完整：过一会儿再试。 */
        FAILED,
        /** 票回来时会话已断、换了角色或又有请求在跑：票作废，过一会儿再试。 */
        STALE_REPLY
    }

    /**
     * 一次重定向在 gate 的结局（{@code game.gate.redirects{result}}），每条重定向帧 / 每条重定向指令恰好计一次。
     * 重定向帧<b>不</b>计进 {@code game.gate.scene.transfers}：那个指标与 5.2 改绑的 {@code handed_off} 勾稽，不能混。
     * 勾稽（zone-travel-spec §7.3 第二条，按两边实际的计数口径）：scene 侧 {@code transfers{reason = travel, result = handed_off}} ≈
     * 本指标 {@code source = travel} 的 sent + invalid + stale + orphan + scene 侧 {@code transfers{reason = travel, result = link_gone}}（帧没写出）
     * + scene 侧 {@code game.scene.travel.frames.withheld}（帧发出之前墓碑已被交叉的离开消费，帧不发）+ scene 侧 {@code game.scene.travel.frames.pending}
     * （还没定）。帧发出<b>之后</b>才交叉的离开只在这里计 stale / orphan（scene 侧补写位置但不计数），不会算两遍。
     */
    public enum RedirectResult {
        /** 已给客户端推 124，会话转入已重定向状态。 */
        SENT,
        /** 绑定对得上但内容非法（地址空、端口越界、票据或签名为空、同时带目标节点、新 epoch 不大于旧 epoch）：推 23 {3027} 后断开。 */
        INVALID,
        /**
         * 会话线程上判定过期（会话已关闭 / 正在关闭，或绑定对不上）：丢弃，不推 124、不放弃任何 epoch。
         * {@code source = login} 时是迟到的应答（会话已断 / 正在断）或已重定向的会话上又来的重定向指令。
         */
        STALE,
        /** 路由层找不到会话（已断开并从会话表释放）：丢弃。只会出现在 {@code source = travel}。 */
        ORPHAN
    }

    /**
     * 跨节点换图改绑（源 scene 的 {@code PlayerTransfer}）在 gate 的结局（{@code game.gate.scene.transfers{result}}）。
     * 每条改绑指令恰好计 {@code rebound} / {@code stale} / {@code orphan} / {@code invalid} 之一；
     * 每次 {@code rebound} 至多再计 {@code entered} / {@code enter_failed} / {@code link_unavailable} / {@code undeliverable} 之一
     * （之间断线、离开游戏、目标链路断开的不计）。勾稽：scene 侧 {@code transfers{handed_off}} ≈ rebound + stale + orphan。
     */
    public enum SceneTransferResult {
        /** 会话已改绑到目标节点，并向它发出（或尝试发出）{@code PlayerEnter{transfer = true}}。 */
        REBOUND,
        /** 会话线程上判定过期（会话已关闭 / 正在关闭，或绑定对不上）：请 login 放弃新 epoch，不改绑。 */
        STALE,
        /** 路由层找不到会话（已断开并从会话表释放）：请 login 放弃新 epoch。 */
        ORPHAN,
        /** 绑定对得上但帧内容非法（目标节点为 0、新 epoch 不大于旧 epoch）：推 23 {3023} 后断开。 */
        INVALID,
        /** 改绑后到目标节点的链路层不可用（send 返回 0）：放弃新 epoch，推 23 {3023} 后断开。 */
        LINK_UNAVAILABLE,
        /** 交出进场帧没能送到目标节点（建链失败 / 排队溢出）：放弃新 epoch；会话仍在这次进场上时推 23 {3023} 后断开。 */
        UNDELIVERABLE,
        /** 目标节点确认交出进场。 */
        ENTERED,
        /** 目标节点拒绝交出进场（已由目标节点释放新 epoch）：推 23 {tip} 后断开。 */
        ENTER_FAILED
    }

    /** 场景请求车道里 {@code client.requests{result}} 看不出来的几件事（{@code game.gate.scene.lane.events{event}}）。 */
    public enum SceneLaneEvent {
        /** scene 说这条没执行、稍后再投：放回队头。 */
        HELD,
        /** 等重投的请求最后回了 1003：等满 2 秒、会话已重定向，或到点时已经没有可用的场景。 */
        HOLD_FAILED,
        /** 在途请求等不到应答（12 秒没回，或那条链路没了）：回 1003，不重投。 */
        IN_FLIGHT_LOST,
        /** 已经回过 1003 之后才到的 scene 应答：丢弃，保证每个请求只有一个结果。 */
        LATE_DROPPED,
        /** 发出时会话已不在收包时的那个场景：带旧路由标记发出，由 scene 决定执行还是拒绝。 */
        SENT_ON_PREVIOUS_ROUTE
    }

    /** gate 对 login 的 Dubbo 调用（{@code ClientMessageService} 的方法）。 */
    public enum LoginCall {
        HANDLE("handle"),
        SESSION_CLOSED("sessionClosed"),
        ABANDON_ENTER("abandonEnter");

        private final String method;

        LoginCall(String method) {
            this.method = method;
        }
    }

    /** scene 链路状态变化（{@code game.gate.link.events{event}}）。 */
    public enum LinkEvent {
        /** 开始建链（新代次）。 */
        CONNECTING,
        READY,
        /** 建链失败（寻址 / 连接 / 握手）。 */
        CONNECT_FAILED,
        /** 就绪过的链路断开。 */
        DOWN
    }

    /** 服务端推送的种类（{@code game.gate.pushes{kind}}）。单条消息与按序的一批消息（{@code MessageBatch}）都计 MESSAGE。 */
    public enum PushKind {
        MESSAGE,
        KICK
    }

    /** 服务端推送对每个目标会话的结局（{@code game.gate.pushes{result}}），每个目标恰好计一次（一批消息也只计一次）。 */
    public enum PushResult {
        /** 已写给客户端（一批消息：全部送出；踢下线：已推 tip 并开始关闭）。 */
        DELIVERED,
        /** 会话号在本 gate 上已不存在。 */
        NO_SESSION,
        /** 会话还在，但已不在游戏里、正在关闭或在游戏里的不是目标玩家（玩家栅栏）。 */
        NOT_BOUND,
        /** 推送指向的 gate 实例不是本进程（节点号被复用前的旧条目）：整条丢弃，按目标数计。 */
        STALE_INSTANCE,
        /** 消息格式不对（解析失败、没有动作、MessageContent 损坏、MessageBatch 为空或有一条损坏）：整条丢弃，按目标数计（无目标计 1）。 */
        INVALID
    }

    /**
     * 从观战频道（含最新帧键）收到的一帧在 hub 里的去向（{@code game.gate.spectate.frames{result}}）：
     * {@code ACCEPTED} = 更新了缓存（TURN / END 还扇出了）；{@code DUPLICATE} = 回合号没有前进（pub/sub 重投、读键与频道重叠）；
     * {@code STALE_INSTANCE} = 不是凭证登记的 battle 实例（僵尸帧）；{@code INVALID} = 解析失败或种类不认识。
     */
    public enum SpectateFrameResult { ACCEPTED, DUPLICATE, STALE_INSTANCE, INVALID }

    /** 没发出去的链路帧（{@code game.gate.link.dropped{reason}}）。 */
    public enum LinkDrop {
        /** 本 gate 节点号租约无效，不新建链路。 */
        LEASE_INVALID,
        /** 链路未就绪且排队已满。 */
        QUEUE_FULL,
        /** 排队中的帧随建链失败 / 断链被丢弃。 */
        LINK_FAILED,
        /** 链路层已关闭或重试后仍不可用。 */
        UNAVAILABLE
    }

    private final MeterRegistry registry;
    /** 公网连接心跳的结果标签固定，不携带玩家、会话或地址。 */
    public enum HeartbeatResult { ANSWERED, EXCESS, BEFORE_VERIFY, TRACKED, IDLE_CLOSED, HANDSHAKE_TIMEOUTS, DEFERRED }
    private final Map<HeartbeatResult, Counter> heartbeats;
    private final Counter linkIdleTimeouts;
    private final Counter linksSuperseded;
    private final Map<HandshakeResult, Counter> handshakes;
    private final Map<DisconnectReason, Counter> disconnects;
    private final Map<ClientFrameException.Reason, Counter> invalidFrames;
    private final Map<LinkEvent, Counter> linkEvents;
    private final Map<LinkDrop, Counter> linkDrops;
    private final Map<PushKind, Map<PushResult, Counter>> pushes;
    private final Map<SceneTransferResult, Counter> sceneTransfers;
    private final Map<SceneLaneEvent, Counter> sceneLaneEvents;
    private final Map<RedirectSource, Map<RedirectResult, Counter>> redirects;
    private final Map<DrainMigration, Counter> drainMigrations;
    private final Map<SpectateFrameResult, Counter> spectateFrames;
    private final Map<SpectateTickets.Failure, Counter> spectateTicketRejects;
    private final Counter spectateDelivered;
    private final Counter spectateSkipped;
    private final Counter spectateSourceLost;
    private final Counter spectateChannelFailures;
    private final Counter wsHandshakeAccepted;
    private final Counter wsHandshakeRejected;
    private final Counter wsProtocolClosed;
    private final Map<NodeLinkFrame.BodyCase, Counter> framesOut;
    private final Map<NodeLinkFrame.BodyCase, Counter> framesIn;
    private final Map<LoginCall, Timer> loginCallsOk;
    private final Map<LoginCall, Timer> loginCallsFailed;
    private final Map<ConnectionAdmissionController.RejectReason, Counter> admissionRejects;
    private final DistributionSummary handshakeDurationMs;
    /** login 以外的后端：键 = backend + "/ok" 或 "/error"（只有 gate 配置的几个后端）。 */
    private final Map<String, Timer> backendTimers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<RequestKey, Counter> requests = new ConcurrentHashMap<>();

    public GateMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.heartbeats = counters(HeartbeatResult.class, "game.gate.client.heartbeat", "result", "客户端心跳与连接期限");
        linkIdleTimeouts = registry.counter("game.gate.link.idle.timeouts");
        linksSuperseded = registry.counter("game.gate.scene.links.superseded");
        this.handshakes = counters(HandshakeResult.class, HANDSHAKES, "result", "gate 令牌握手结果");
        this.disconnects = counters(DisconnectReason.class, DISCONNECTS, "reason", "gate 主动断开的客户端连接");
        this.invalidFrames = counters(ClientFrameException.Reason.class, INVALID_FRAMES, "reason",
                "解码层非法的客户端帧（随即断开）");
        this.linkEvents = counters(LinkEvent.class, LINK_EVENTS, "event", "gate → scene 链路状态变化");
        this.linkDrops = counters(LinkDrop.class, LINK_DROPPED, "reason", "没发出去的 gate → scene 链路帧");
        this.pushes = new EnumMap<>(PushKind.class);
        for (PushKind kind : PushKind.values()) {
            EnumMap<PushResult, Counter> byResult = new EnumMap<>(PushResult.class);
            for (PushResult result : PushResult.values()) {
                byResult.put(result, Counter.builder(PUSHES)
                        .description("服务端经推送通道发给会话的消息 / 踢下线，按目标会话计结局")
                        .tag("kind", tagValue(kind))
                        .tag("result", tagValue(result))
                        .register(registry));
            }
            pushes.put(kind, byResult);
        }
        this.sceneTransfers = counters(SceneTransferResult.class, SCENE_TRANSFERS, "result",
                "跨节点换图改绑指令（scene 的 PlayerTransfer）在 gate 的结局");
        this.sceneLaneEvents = counters(SceneLaneEvent.class, SCENE_LANE_EVENTS, "event",
                "Retries, losses and late replies in the per-session queue of requests to scene");
        // 重定向（批次 5.4）：source × result 全量预建（3 × 4 条），平时恒为 0 的组合也在
        this.redirects = new EnumMap<>(RedirectSource.class);
        for (RedirectSource source : RedirectSource.values()) {
            EnumMap<RedirectResult, Counter> byResult = new EnumMap<>(RedirectResult.class);
            for (RedirectResult result : RedirectResult.values()) {
                byResult.put(result, Counter.builder(REDIRECTS)
                        .description("Redirect notices (message 124) by origin and outcome: travel = cross-zone travel, "
                                + "login = role is in another zone, drain = this gate is draining")
                        .tag("source", tagValue(source))
                        .tag("result", tagValue(result))
                        .register(registry));
            }
            redirects.put(source, byResult);
        }
        this.drainMigrations = counters(DrainMigration.class, DRAIN_MIGRATIONS, "result",
                "Migration tickets a draining gate requested from login, by outcome");
        this.spectateFrames = counters(SpectateFrameResult.class, SPECTATE_FRAMES, "result", "从观战频道收到的帧在 hub 里的去向");
        this.spectateTicketRejects = counters(SpectateTickets.Failure.class, SPECTATE_TICKET_REJECTS, "reason", "观战订阅凭证被拒");
        this.spectateDelivered = Counter.builder(SPECTATE_FANOUT).description("观战帧扇出，按会话计").tag("result", "delivered").register(registry);
        this.spectateSkipped = Counter.builder(SPECTATE_FANOUT).description("观战帧扇出，按会话计").tag("result", "skipped").register(registry);
        this.spectateSourceLost = Counter.builder(SPECTATE_SOURCE_LOST).description("源站失联（空闲超时、过期或频道订阅失败）由 gate 本地收尾的观战条目").register(registry);
        this.spectateChannelFailures = Counter.builder(SPECTATE_CHANNEL_FAILURES)
                .description("观战频道订阅失败（持续增长多半是订阅容量到顶：game.redis.subscription-connection-pool-size × subscriptions-per-connection）").register(registry);
        this.wsHandshakeAccepted = Counter.builder(WEBSOCKET_HANDSHAKES).description("WebSocket 升级握手计数")
                .tag("result", "accepted").register(registry);
        this.wsHandshakeRejected = Counter.builder(WEBSOCKET_HANDSHAKES).description("WebSocket 升级握手计数")
                .tag("result", "rejected").register(registry);
        this.wsProtocolClosed = Counter.builder(WEBSOCKET_PROTOCOL_CLOSED)
                .description("WebSocket 协议错误或超长帧关闭连接计数").register(registry);
        this.framesOut = frameCounters("out");
        this.framesIn = frameCounters("in");
        this.loginCallsOk = loginTimers("ok");
        this.loginCallsFailed = loginTimers("error");
        this.admissionRejects = new EnumMap<>(ConnectionAdmissionController.RejectReason.class);
        for (ConnectionAdmissionController.RejectReason reason : ConnectionAdmissionController.RejectReason.values()) {
            admissionRejects.put(reason, Counter.builder(ADMISSION_REJECTED)
                    .description("gate 连接准入拒绝计数（按 reason 区分）")
                    .tag("reason", reason.tag())
                    .register(registry));
        }
        this.handshakeDurationMs = DistributionSummary.builder(HANDSHAKE_DURATION_MS)
                .description("gate 建连到票据验签通过耗时（毫秒）")
                .serviceLevelObjectives(HANDSHAKE_DURATION_BUCKETS_MS)
                .register(registry);
    }

    /** 不导出任何指标的实例（测试 / 不关心指标的装配用）：没有子注册表的 {@link CompositeMeterRegistry} 上计量器都是空操作。 */
    public static GateMetrics noop() {
        return new GateMetrics(new CompositeMeterRegistry());
    }

    // ================================================================ 状态量（启动装配时绑定一次）

    /** 绑定连接准入指标（同名对齐主仓 gate-connection-alerts.yaml）。 */
    public void bindAdmission(ConnectionAdmissionController<?> admission) {
        if (admission == null) {
            return;
        }
        var p = admission.policy();
        Gauge.builder("gate.connections.current", admission, ConnectionAdmissionController::totalConnections)
                .description("gate 当前总连接数（已验签会话 + 未验签连接）").register(registry);
        Gauge.builder("gate.connections.max", p, x -> x.maxConnections())
                .description("gate 连接数上限").register(registry);
        Gauge.builder("gate.unauthenticated.connections", admission, ConnectionAdmissionController::preAuthCount)
                .description("gate 未验签连接池大小").register(registry);
        FunctionCounter.builder("gate.accepted", admission, ConnectionAdmissionController::acceptedTotal)
                .description("gate 准入放行的累计连接数").register(registry);
        Gauge.builder("gate.accept.rate.limit.per.second", p, x -> x.acceptRatePerSecond())
                .description("gate 全局新建连接持续速率上限").register(registry);
        Gauge.builder("gate.accept.burst", p, x -> x.acceptBurst())
                .description("gate 全局新建连接桶深").register(registry);
        FunctionCounter.builder("gate.preauth.reaped", admission, ConnectionAdmissionController::preAuthReapedTotal)
                .description("gate 未验签握手超时收割累计连接数").register(registry);
        FunctionCounter.builder("gate.preauth.evicted", admission, ConnectionAdmissionController::preAuthEvictedTotal)
                .description("gate 承压期按建连先后淘汰的未验签连接累计值").register(registry);
        Gauge.builder("gate.preauth.budget", p, x -> x.preAuthBudget())
                .description("gate 未验签连接池预算上限").register(registry);
        Gauge.builder("gate.preauth.early.drop.start", p, x -> x.preAuthEarlyDropStart())
                .description("gate 未验签连接池早拒起点").register(registry);
        Gauge.builder("gate.preauth.evictable.age.ms", p, x -> x.preAuthEvictableAgeMs())
                .description("gate 未验签连接可淘汰最短建连年龄（毫秒）").register(registry);
        Gauge.builder("gate.source.rate.limit.per.second", p, x -> x.sourceRatePerSecond())
                .description("gate 公网来源前缀限速持续速率").register(registry);
        Gauge.builder("gate.source.burst", p, x -> x.sourceBurst())
                .description("gate 公网来源前缀限速桶深").register(registry);
        Gauge.builder("gate.source.rate.active", admission, a -> a.isSourceRateActive() ? 1.0 : 0.0)
                .description("gate 公网来源前缀限速是否处于承压激活态（0/1）").register(registry);
        Gauge.builder("gate.source.tracked", admission, a -> a.sourceRateLimiter().trackedPrefixes())
                .description("gate 当前追踪的公网来源前缀数").register(registry);
        FunctionCounter.builder("gate.source.untracked", admission, a -> a.sourceRateLimiter().untrackedTotal())
                .description("gate 来源前缀表满 fail-open 放行的累计连接数").register(registry);
    }

    public void admissionRejected(ConnectionAdmissionController.RejectReason reason) {
        if (reason != null) {
            admissionRejects.get(reason).increment();
        }
    }

    public void recordHandshakeDurationMs(double durationMs) {
        if (durationMs >= 0 && !Double.isNaN(durationMs)) {
            handshakeDurationMs.record(durationMs);
        }
    }

    /** 在线会话数（{@code game.gate.sessions.active}）。{@code sessions} 在抓取线程上调用，必须线程安全、不阻塞。 */
    public void bindSessionCount(IntSupplier sessions) {
        Gauge.builder(SESSIONS_ACTIVE, () -> sessions.getAsInt())
                .description("gate 当前会话数（含未握手、正在收尾的）")
                .register(registry);
    }

    /** 当前 scene 链路数（建链中 + 就绪，{@code game.gate.scene.links}）。同上，必须线程安全、不阻塞。 */
    public void bindSceneLinkCount(IntSupplier links) {
        Gauge.builder(SCENE_LINKS, () -> links.getAsInt())
                .description("gate 到各 scene 节点的链路数（建链中 + 就绪）")
                .register(registry);
    }

    /** 排空迁移的两个状态量：是否正在迁（0/1）、发出还没回的要票数。同上，必须线程安全、不阻塞。 */
    public void bindDrainMigration(IntSupplier active, IntSupplier inFlight) {
        Gauge.builder(DRAIN_MIGRATION_ACTIVE, () -> active.getAsInt())
                .description("1 while this gate is moving its players to other gates")
                .register(registry);
        Gauge.builder(DRAIN_MIGRATION_IN_FLIGHT, () -> inFlight.getAsInt())
                .description("Migration tickets requested from login and not answered yet")
                .register(registry);
    }

    // ================================================================ 客户端连接

    public void handshake(HandshakeResult result) {
        handshakes.get(result).increment();
    }

    public void heartbeat(HeartbeatResult result) {
        heartbeats.get(result).increment();
    }

    public void disconnected(DisconnectReason reason) {
        disconnects.get(reason).increment();
    }

    public void invalidFrame(ClientFrameException.Reason reason) {
        invalidFrames.get(reason).increment();
    }

    /**
     * 一个客户端请求的最终去向（{@code game.gate.client.requests{route, method, result}}）。
     *
     * @param route  后端域（{@code login} / {@code scene} / {@code unsupported}）；消息号不认识时传 null
     * @param method 客户端白名单里的方法名（{@code 服务.方法}）；消息号不认识时传 null
     */
    public void request(String route, String method, RequestResult result) {
        requestCounter(route, method, result).increment();
    }

    /**
     * 预建一个请求去向的计数器（值为 0，不计数；重复调用无副作用）。请求计数器缺省是首次出现时才注册，
     * 平时恒为 0、一出现就要告警的去向（{@link RequestResult#BATTLE_REJECTED}）要在装配时先建好，否则第一次增长之前
     * 这条时间序列不存在，{@code rate()} / {@code increase()} 看不到从 0 到 1 的那一跳。
     * {@code route} / {@code method} 必须来自客户端白名单（基数有界），参数含义同 {@link #request}。
     */
    public void registerRequest(String route, String method, RequestResult result) {
        requestCounter(route, method, result);
    }

    private Counter requestCounter(String route, String method, RequestResult result) {
        RequestKey key = new RequestKey(route == null ? UNKNOWN : route, method == null ? UNKNOWN : method, result);
        Counter counter = requests.get(key);
        if (counter == null) {
            counter = requests.computeIfAbsent(key, k -> Counter.builder(CLIENT_REQUESTS)
                    .description("已握手会话上的客户端请求，按最终去向")
                    .tag("route", k.route())
                    .tag("method", k.method())
                    .tag("result", tagValue(k.result()))
                    .register(registry));
        }
        return counter;
    }

    // ================================================================ login（Dubbo）

    /** 开始一次后端调用计时（用注册表的单调时钟）。 */
    public Timer.Sample startTimer() {
        return Timer.start(registry);
    }

    /** 一次 login 调用结束（{@code game.gate.backend.calls{backend=login, method, result}}）；ok = 正常应答（含带 tip 的应答）。 */
    public void loginCallCompleted(LoginCall call, Timer.Sample sample, boolean ok) {
        sample.stop((ok ? loginCallsOk : loginCallsFailed).get(call));
    }

    /**
     * 一次 login 以外的客户端消息后端（friend ……）调用结束（{@code game.gate.backend.calls{backend, method=handle, result}}）。
     * backend 取值只来自 gate 配置的后端集合（{@code MessageRoutes.SERVICE_BACKENDS}），基数有界。
     */
    public void backendCallCompleted(String backend, Timer.Sample sample, boolean ok) {
        sample.stop(backendTimers.computeIfAbsent(backend + (ok ? "/ok" : "/error"), k -> Timer.builder(BACKEND_CALLS)
                .description("gate 对后端的 Dubbo 调用耗时（从发出到应答回到回调）")
                .tag("backend", backend)
                .tag("method", "handle")
                .tag("result", ok ? "ok" : "error")
                .serviceLevelObjectives(LATENCY_BUCKETS)
                .register(registry)));
    }

    // ================================================================ scene 链路

    public void linkFrameOut(NodeLinkFrame.BodyCase type) {
        framesOut.get(type).increment();
    }

    public void linkFrameIn(NodeLinkFrame.BodyCase type) {
        framesIn.get(type).increment();
    }

    public void linkEvent(LinkEvent event) {
        linkEvents.get(event).increment();
    }

    public void linkIdleTimeout() { linkIdleTimeouts.increment(); }
    public void linkSuperseded() { linksSuperseded.increment(); }

    /** 跨节点换图改绑的一个结局（见 {@link SceneTransferResult} 的计数口径）。 */
    public void sceneTransfer(SceneTransferResult result) {
        sceneTransfers.get(result).increment();
    }

    public void sceneLane(SceneLaneEvent event) {
        sceneLaneEvents.get(event).increment();
    }

    public enum EntryRetryOutcome { DEFERRED, RECOVERED, EXHAUSTED, CANCELLED }

    /** 每个结果仅一个低基数标签，不带玩家、会话、节点身份。 */
    public void entryRetry(EntryRetryOutcome outcome) {
        registry.counter("game.gate.scene.entry.retries", "result", outcome.name().toLowerCase(java.util.Locale.ROOT)).increment();
    }

    /** 一次重定向的结局（{@code game.gate.redirects{source, result}}，见 {@link RedirectResult} 的计数口径）。 */
    public void redirect(RedirectSource source, RedirectResult result) {
        redirects.get(source).get(result).increment();
    }

    public void drainMigration(DrainMigration outcome) {
        drainMigrations.get(outcome).increment();
    }

    public void push(PushKind kind, PushResult result, int targets) {
        pushes.get(kind).get(result).increment(targets);
    }

    public void linkDropped(LinkDrop reason, int frames) {
        if (frames > 0) {
            linkDrops.get(reason).increment(frames);
        }
    }

    // ================================================================ 观战订阅（mmorpg battle-spectate-tiered-fanout.md §15.5；不带 battle_id / player_id）

    /** 本机订阅会话数与条目数（{@code game.gate.spectate.subscribers} / {@code entries}）。在抓取线程上调用，必须线程安全、不阻塞。 */
    public void bindSpectate(IntSupplier subscribers, IntSupplier entries) {
        Gauge.builder(SPECTATE_SUBSCRIBERS, () -> subscribers.getAsInt()).description("本 gate 上订阅观战的会话数").register(registry);
        Gauge.builder(SPECTATE_ENTRIES, () -> entries.getAsInt()).description("本 gate 上的观战条目数（含 linger 与终局墓碑）").register(registry);
    }

    public void spectateFrame(SpectateFrameResult result) {
        spectateFrames.get(result).increment();
    }

    /** 一次扇出的结局（按会话计）：{@code skipped} = 写缓冲过了软水位，跳过这一帧，不断开大厅连接。 */
    public void spectateFanout(int delivered, int skipped) {
        if (delivered > 0) {
            spectateDelivered.increment(delivered);
        }
        if (skipped > 0) {
            spectateSkipped.increment(skipped);
        }
    }

    public void spectateTicketRejected(SpectateTickets.Failure reason) {
        spectateTicketRejects.get(reason).increment();
    }

    /** 一个条目因源站失联（空闲超时、过了战斗期限或频道订阅失败）被 gate 本地收尾。 */
    public void spectateSourceLost() {
        spectateSourceLost.increment();
    }

    /** 一次观战频道订阅失败。 */
    public void spectateChannelFailed() {
        spectateChannelFailures.increment();
    }

    /** 供同端口 WebSocket 复用层记录握手与协议关闭指标。 */
    public com.game.net.client.WebSocketObserver webSocketObserver() {
        return new com.game.net.client.WebSocketObserver() {
            @Override public void onHandshakeAccepted() { wsHandshakeAccepted.increment(); }
            @Override public void onHandshakeRejected(String reason) { wsHandshakeRejected.increment(); }
            @Override public void onProtocolClosed(int closeCode) { wsProtocolClosed.increment(); }
        };
    }

    // ================================================================ 内部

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
                    .description("gate ↔ scene 链路帧（out = 已写上链路，in = 从链路收到）")
                    .tag("direction", direction)
                    .tag("type", tagValue(type))
                    .register(registry));
        }
        return map;
    }

    private Map<LoginCall, Timer> loginTimers(String result) {
        EnumMap<LoginCall, Timer> map = new EnumMap<>(LoginCall.class);
        for (LoginCall call : LoginCall.values()) {
            map.put(call, Timer.builder(BACKEND_CALLS)
                    .description("gate 对后端的 Dubbo 调用耗时（从发出到应答回到回调）")
                    .tag("backend", "login")
                    .tag("method", call.method)
                    .tag("result", result)
                    .serviceLevelObjectives(LATENCY_BUCKETS)
                    .register(registry));
        }
        return map;
    }

    static String tagValue(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }

    private record RequestKey(String route, String method, RequestResult result) {
    }
}
