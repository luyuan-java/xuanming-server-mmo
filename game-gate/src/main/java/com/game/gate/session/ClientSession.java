package com.game.gate.session;

import com.game.api.proto.SessionContext;
import com.game.net.limit.MessageRateLimiter;
import com.game.proto.ClientRequest;
import com.google.protobuf.Message;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 一条客户端连接的会话。
 *
 * <p>线程所有权：除 {@link #sessionId()} / {@link #clientIp()} 外，全部状态<b>只在该连接的 EventLoop 上读写</b>
 * （AGENTS.md §3）。别的线程（Dubbo 回调、节点链路）要动会话，一律经 {@link #execute} 投递回来。
 *
 * <p>连接的所有权在 Netty；关闭后本对象只在会话表里留到断线流程结束（{@link ClientDispatcher} 负责释放）。
 */
public final class ClientSession {

    private static final Logger log = LoggerFactory.getLogger(ClientSession.class);

    private final int sessionId;
    private final Channel channel;
    private final String clientIp;
    /** 建连时分配的单调代次（P2-4：验签建会话时原样继承未验签记录的代次）。 */
    private final long connectionGeneration;
    /** 本会话占用的 gate 票据键（一张票同一时刻只允许一条连接；断线释放会话时归还）。 */
    private final String ticketKey;

    // ---------------------------------------------------------------- 以下只在 channel.eventLoop() 上读写

    /** 已通过 gate 令牌校验。 */
    boolean verified;
    /** 票据绑定的账号摘要（GateTokenPayload.account_digest = 7 -> SessionContext.ticket_account_digest = 11）。 */
    com.google.protobuf.ByteString ticketAccountDigest = com.google.protobuf.ByteString.EMPTY;
    /**
     * 握手时出示的 gate 票据里的持票者（{@code GateTokenPayload.player_id}，批次 5.4）：重定向票据（226 传送、登录期重定向，
     * scene-manager 签）非 0，普通登录令牌为 0。验票通过时抄下一次、之后不再改（已验证的会话再次 verify 不覆盖），
     * 随 {@code SessionContext.ticket_player_id} 交给 login / 后端。gate 只存不判：持票者是否就是进游戏的角色由 login 判（2011）。
     */
    long ticketPlayerId;
    /** 同上，票据里的目标 zone（{@code GateTokenPayload.target_zone_id} → {@code SessionContext.ticket_target_zone_id}）。 */
    int ticketTargetZoneId;
    /** 公网来源地址与设备摘要（{@link ClientOrigin}）：验票通过时各算一次，随会话上下文交给业务服务做风控比对；看不到、没报时为空。 */
    String sourceAddress = "";
    String deviceDigest = "";
    /**
     * 已重定向（REDIRECTED，批次 5.4）：已给客户端推过 124 {@code RedirectToGateNotify}，请它改连别的 gate（别的 zone 的，或本 gate
     * 排空时同 zone 的）。
     * 推 124 时还在排队的请求先逐条回带请求 id 的信封 1003（写在 124 之前，{@code ClientDispatcher.failQueuedOnRedirect}）；
     * 此后到达的请求不转发，合法消息号一律回带请求 id 的信封 1003（{@code ClientDispatcher.onRequest}，2026-11-11 起，原为静默丢弃），
     * 再次握手静默丢弃；此前转出、此后才回来的 login / 后端应答照常下发，但其中的会话指令一律忽略；
     * 跨 zone 的两种没有场景绑定（推 124 之前已解绑或本就没有）；排空迁移的<b>还绑着场景</b>，断开时照常发 PlayerLeave，
     * 玩家进断线保留，等新连接接回。会话一直停在这个状态，直到客户端自己断开或收口时限到点由 gate 关闭。
     */
    boolean redirected;
    /** 已决定关闭（握手被拒、CloseSession 指令、超限）：不再处理任何上行。 */
    boolean closing;
    /** 连接已断开，断线流程已开始。 */
    boolean closed;
    /** 已认证账号（BindAccount 指令）；未登录为空串。 */
    String account = "";
    /**
     * 已绑定玩家（EnterScene 指令）；未进游戏、已离开游戏（UnbindPlayer 指令）或进场失败为 0——
     * 它随 {@code SessionContext.player_id} 发给 login，login 据此拒绝已在游戏里的会话再次进游戏 / 建角。
     */
    long playerId;
    /** 原进游戏指令的账号归属修订；只随player绑定清理，换场景不改写。 */
    long ownerRevision;
    /** 本次登录成功的原SQL夺权E；只随玩家绑定清理，跨scene交接保持。 */
    long loginGeneration;
    /** 首次进场时固定的原账号，后续转场不得读取可能重新绑定的登录账号补权。 */
    String ownerAccount = "";
    /**
     * 所在 scene 节点；0 = 不在场景里。以下四个「场景绑定」字段与 {@link #transferEntering} 同生同灭（{@code unbindScene} 一起清）。
     * 绑定的建立有两个入口：login 的 EnterScene 指令（进游戏），以及源 scene 的 PlayerTransfer（跨节点换图改绑）。
     */
    int sceneNodeId;
    /** 进场帧所在的节点链路代次；与 {@link #sceneNodeId} 一起判定下行 / 链路事件是否属于本会话的当前场景。 */
    long sceneLinkGen;
    /**
     * 送进场景的那个玩家（进场帧里的 player_id）。离场帧用它而不是 {@link #playerId}：会话关闭途中迟到的 UnbindPlayer
     * 会把 {@link #playerId} 清零，而场景里的玩家仍要按这个 id 放掉。
     */
    long scenePlayerId;
    /** 进场帧里的 owner_epoch：只认同一次进场的结果 / 踢出通知，丢弃更早一次进场的迟到帧。 */
    long sceneOwnerEpoch;
    /** 进场时由 login 带来的未成年人防沉迷可玩截止时刻（Unix 毫秒，0 = 不限），跨节点换图原样带往目标 scene。 */
    long sceneMinorPlayDeadlineMs;
    /** 未成年人到点踢线或 login CloseSession 下发时置位，断开时通知 scene 立即存盘退场，跳过断线保留与离线托管。 */
    boolean exitSceneImmediatelyOnClose;
    /**
     * 当前绑定是跨节点换图的交出进场、目标节点还没回结果（{@code PlayerEnter.transfer = true} 已发出）。
     * 这期间进场失败（目标节点拒绝、建链失败）不回大厅，推 23 {tip} 后断开：源节点已交出、实例已移除，会话上没有可回的场景。
     * 由进场结果、未送达回报、链路断开、断线四条路径之一终结（后三条经 {@code unbindScene}）。
     */
    boolean transferEntering;
    /** 本地尚未 write 的限时进场；第一次 write、取消或失败收口即清理。 */
    PendingSceneEntry pendingSceneEntry;
    /**
     * scene 已确认进场，{@link #scenePlayerId} 已登记进玩家在线目录（{@link PresenceRecorder#online}）；
     * 场景绑定结束或会话关闭时撤销。服务端推送（{@code GatePush}）只发给这种状态下、玩家对得上的会话。
     */
    boolean presenceOnline;
    /** 向 login 发过调用：断线时要通知 login 清理。 */
    boolean loginTouched;
    /** 待处理的上行请求（按到达顺序）；login 调用在途时后续请求在此排队，保证同一会话严格串行。 */
    final ArrayDeque<PendingRequest> pending = new ArrayDeque<>();
    /** 有一个 login 调用在途。 */
    boolean inFlight;
    /**
     * login 以外的后端（friend / team / match / guild / chat / trade）共用的会话后端 lane：按到达顺序逐条发出，
     * 上一条完成才发下一条，<b>跨后端域同样保序</b>（C++ 版 client-request-ordering.md O3 / 本仓 PARITY「客户端请求按会话保序」）。
     * 以前按域各一条队列，域之间并发：「取消匹配（match）→ 接受帮会历练（guild）」「退队（team）→ 单排（match）」会乱序。
     * 不占 {@link #inFlight}、不阻塞 login / scene——一个慢的好友调用不能让移动等 scene 消息排满上限而断线。
     */
    final ArrayDeque<BackendPending> backendQueue = new ArrayDeque<>();
    /** 会话后端 lane 上有一个调用在途。 */
    boolean backendInFlight;
    /**
     * 有一个 LeaveGame（17）排队或在途、还没回来：这时断线按主动离开通知 scene（客户端约定「发完 17 即关连接、不等应答」，
     * 不能把这次干净登出当成断线、留 30 s 重连租约）。LeaveGame 的调用回来后减掉（关闭途中成功的不减，留给断线流程按主动离开发）；
     * 排队中的 17 因转入已重定向回了 1003（确定没有执行）时也减掉。
     * 收包即计是有意的：它只决定断线时 {@code PlayerLeave.voluntary} 的取值；让 scene 放掉玩家只在 login 回 UnbindPlayer 之后发生，
     * 所以排队中的 17 被作废不会留下「scene 已退出、login 仍在游戏」的半截状态（与 mmorpg client-request-ordering.md 的对照核实，2026-11-10）。
     */
    int leaveGameRequests;
    /** 非法包计数（未知消息号、超长、超频、运行模式不放行的 GM 指令），达到阈值断开。 */
    int illegalPackets;
    /** 验签回包之后按完整入站帧判活；状态与定时器都归本连接的 EventLoop。 */
    boolean livenessTracked;
    long lastInboundNanos;
    long heartbeatWindowStartNanos;
    int heartbeatAnswersInWindow;
    private ScheduledFuture<?> idleTimeout;
    /** 按消息号的发送频率限制（C++ MessageLimiter 同义；与 battle 直连面共用 game-net 的实现）。 */
    final MessageRateLimiter rateLimiter = new MessageRateLimiter();
    private ScheduledFuture<?> handshakeTimeout;
    /** 验签后限时登录定时器（60s 内须完成 BindAccount，否则关闭连接；断线或登录绑定后撤销）。 */
    private ScheduledFuture<?> loginDeadlineTimeout;
    /** 已重定向会话的收口定时器（{@link #redirected} 之后挂上，断线时撤销）。 */
    private ScheduledFuture<?> redirectLinger;
    /**
     * 会话后端 lane 的延后放行定时器：后端调用以结果未知的错误结束时挂上，到点才清 {@link #backendInFlight}、发下一条
     * （见 {@code ClientDispatcher#BACKEND_RESULT_UNKNOWN_HOLD_NANOS}），断线时撤销。
     */
    private ScheduledFuture<?> backendRelease;
    /** 未成年人防沉迷可玩截止定时器（到点推送 2049 并关闭会话；断线或重新绑定时撤销）。 */
    private ScheduledFuture<?> playDeadlineTask;
    /** 周期向 login 续租的定时器（刷新设备与 NPPA 会话账本租约；断线、重定向或解绑时撤销）。 */
    private ScheduledFuture<?> sessionRenewTask;
    /**
     * 替客户端等角色归属的一次进游戏（login 的 {@code EnterGameWaiting}）；null = 没有在等。客户端早已收到受理应答，
     * gate 隔一会儿把同一个请求重发给 login；有了结果、断线，或客户端又发了登录域请求时清空。
     */
    EnterWait enterWait;
    private ScheduledFuture<?> enterResendTask;
    /**
     * 所在的场景实例：login 的 EnterScene 指令、跨节点换图的改绑指令、scene 推的 79 都会更新它；0 = 不在场景里，或换图请求已成功、
     * 新场景的 79 还没到。只用来认出「这条消息是在上一个场景里收的」（{@link SceneRequestLane.RouteKey}）。
     */
    long sceneId;
    /** 发往 scene 的请求队列（单飞、稍后重投、旧路由标记）。 */
    final SceneRequestLane sceneLane = new SceneRequestLane();
    private ScheduledFuture<?> sceneLaneWake;
    private long sceneLaneWakeAtMs;
    /** 排空迁移（{@link GateDrainMigrator}）：正在替这个会话向 login 要票。 */
    boolean migrationInFlight;
    /** 排空迁移：上次没迁成，最早什么时候再试（单调时钟毫秒，0 = 没失败过）。 */
    long migrationRetryAtMs;

    ClientSession(int sessionId, Channel channel, String clientIp) {
        this(sessionId, channel, clientIp, 0L, null);
    }

    ClientSession(int sessionId, Channel channel, String clientIp, long connectionGeneration, String ticketKey) {
        this.sessionId = sessionId;
        this.channel = channel;
        this.clientIp = clientIp;
        this.connectionGeneration = connectionGeneration;
        this.ticketKey = ticketKey;
    }

    /** uint32 会话号（按位存进 int；日志里用 {@link Integer#toUnsignedString}）。 */
    public int sessionId() {
        return sessionId;
    }

    /** 建连时分配的单调代次（验签前未验签记录与验签后会话共享同一代次）。 */
    public long connectionGeneration() {
        return connectionGeneration;
    }

    String ticketKey() {
        return ticketKey;
    }

    public String clientIp() {
        return clientIp;
    }

    Channel channel() {
        return channel;
    }

    /**
     * 把任务投递到会话所属线程（别的线程要动会话一律经它）。EventLoop 已关闭（进程退出中）时丢弃并返回 false，
     * 需要善后的调用方（例如必须放弃归属的链路事件）据此自己收尾。
     */
    public boolean execute(Runnable task) {
        try {
            channel.eventLoop().execute(task);
            return true;
        } catch (RejectedExecutionException e) {
            log.debug("会话线程已关闭，丢弃任务 session={}", Integer.toUnsignedString(sessionId));
            return false;
        }
    }

    /** 连接已关时写入静默失败（断线流程由 channelInactive 驱动，不靠写失败）。 */
    void send(Message message) {
        channel.writeAndFlush(message);
    }

    /**
     * 写一份已编码的客户端帧（观战扇出）。任意线程可调：只用 Netty 线程安全的 API，不碰会话状态。
     *
     * <p>写缓冲已积到 {@code softLimitBytes}（或连接已不可写）就跳过这一帧：观战帧每帧都带全量状态，丢一帧下一帧自愈；不能等写缓冲越过 2 MB 高水位——
     * {@link ClientChannelHandler#channelWritabilityChanged} 会把整条大厅连接断掉。
     *
     * @param frame 所有权移交：写成功、写失败、跳过都由这里或 Netty 释放
     * @return false = 跳过了这一帧
     */
    public boolean writeEncodedBelow(ByteBuf frame, long softLimitBytes) {
        long pending = channel.config().getWriteBufferHighWaterMark() - channel.bytesBeforeUnwritable();
        if (!channel.isWritable() || pending >= softLimitBytes) {
            frame.release();
            return false;
        }
        channel.writeAndFlush(frame);
        return true;
    }

    /**
     * 发完这条再关（给客户端一个收到原因的窗口，同时挂 100ms 强关兜底防零窗口拖住连接）。已重定向的会话不发、直接关：
     * 客户端正在换连接，它在新 gate 上重新登录会顶掉这一条，这时再弹「账号在别处登录」是误导。
     */
    void sendThenClose(Message message) {
        if (redirected) {
            close();
            return;
        }
        channel.writeAndFlush(message).addListener(ChannelFutureListener.CLOSE);
        if (channel.isActive()) {
            try {
                channel.eventLoop().schedule(() -> {
                    if (channel.isOpen()) {
                        channel.close();
                    }
                }, 100L, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException ignored) {
            }
        }
    }

    void close() {
        channel.close();
    }

    /** 记下这次进游戏在等，并挂重发定时器（在本连接的 EventLoop 上到点执行）。EventLoop 已关闭（进程退出中）时不挂：连接会随之关闭。 */
    void waitToEnter(EnterWait wait, long delayNanos, Runnable resend) {
        cancelEnterWait();
        enterWait = wait;
        try {
            enterResendTask = channel.eventLoop().schedule(resend, delayNanos, TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException e) {
            log.debug("session event loop is shut down, enter game will not be resent session={}",
                    Integer.toUnsignedString(sessionId));
        }
    }

    void cancelEnterWait() {
        enterWait = null;
        if (enterResendTask != null) {
            enterResendTask.cancel(false);
            enterResendTask = null;
        }
    }

    void scheduleHandshakeTimeout(Duration timeout, Runnable onTimeout) {
        if (timeout.isZero() || timeout.isNegative()) {
            return;
        }
        handshakeTimeout = channel.eventLoop().schedule(onTimeout, timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    void cancelHandshakeTimeout() {
        if (handshakeTimeout != null) {
            handshakeTimeout.cancel(false);
            handshakeTimeout = null;
        }
    }

    void scheduleIdleTimeout(long delayNanos, Runnable onTimeout) {
        idleTimeout = channel.eventLoop().schedule(onTimeout, delayNanos, TimeUnit.NANOSECONDS);
    }

    void cancelIdleTimeout() {
        if (idleTimeout != null) {
            idleTimeout.cancel(false);
            idleTimeout = null;
        }
    }

    void scheduleLoginDeadline(long delayNanos, Runnable onTimeout) {
        cancelLoginDeadline();
        try {
            loginDeadlineTimeout = channel.eventLoop().schedule(onTimeout, Math.max(1L, delayNanos), TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException e) {
            log.debug("会话线程已关闭，不挂验签后登录期限定时器 session={}", Integer.toUnsignedString(sessionId));
        }
    }

    void cancelLoginDeadline() {
        if (loginDeadlineTimeout != null) {
            loginDeadlineTimeout.cancel(false);
            loginDeadlineTimeout = null;
        }
    }

    /**
     * 挂已重定向会话的收口定时器（在本连接的 EventLoop 上到点执行）。{@code onExpired} 不应捕获本会话对象——
     * 到点时由调用方按会话号重新查找、确认会话仍在且仍是已重定向再动手（AGENTS.md §3 回调生命周期）。
     * EventLoop 已关闭（进程退出中）时不挂：连接会随之关闭，不需要收口。
     */
    void scheduleRedirectLinger(Duration linger, Runnable onExpired) {
        cancelRedirectLinger();
        try {
            redirectLinger = channel.eventLoop().schedule(onExpired, linger.toMillis(), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            log.debug("会话线程已关闭，不挂重定向收口定时器 session={}", Integer.toUnsignedString(sessionId));
        }
    }

    /** 撤销收口定时器（断线时；客户端先关则定时器作废）。 */
    void cancelRedirectLinger() {
        if (redirectLinger != null) {
            redirectLinger.cancel(false);
            redirectLinger = null;
        }
    }

    /**
     * 挂会话后端 lane 的延后放行（在本连接的 EventLoop 上到点执行）。EventLoop 已关闭（进程退出中）时不挂并返回 false：
     * 连接会随之关闭，调用方照常立即放行即可。
     */
    boolean scheduleBackendRelease(long delayNanos, Runnable onDue) {
        cancelBackendRelease();
        try {
            backendRelease = channel.eventLoop().schedule(onDue, delayNanos, TimeUnit.NANOSECONDS);
            return true;
        } catch (RejectedExecutionException e) {
            log.debug("会话线程已关闭，不挂后端 lane 延后放行 session={}", Integer.toUnsignedString(sessionId));
            return false;
        }
    }

    /** 撤销延后放行（断线时；到点之后再撤销是空操作）。 */
    void cancelBackendRelease() {
        if (backendRelease != null) {
            backendRelease.cancel(false);
            backendRelease = null;
        }
    }

    /**
     * 让场景车道最晚在 {@code dueAtMs} 醒一次（等重投到点、在途等满）。已挂着不晚于它的就不动，醒来再看下一次——
     * 不为每条请求建一个又撤一个定时器。EventLoop 已关闭（进程退出中）时不挂：连接会随之关闭。
     */
    void wakeSceneLaneBy(long dueAtMs, long nowMs, Runnable onDue) {
        if (sceneLaneWake != null) {
            if (sceneLaneWakeAtMs <= dueAtMs) {
                return;
            }
            cancelSceneLaneWake();
        }
        try {
            sceneLaneWake = channel.eventLoop().schedule(() -> {
                sceneLaneWake = null;
                onDue.run();
            }, Math.max(1L, dueAtMs - nowMs), TimeUnit.MILLISECONDS);
            sceneLaneWakeAtMs = dueAtMs;
        } catch (RejectedExecutionException e) {
            log.debug("session event loop is shut down, scene lane will not wake session={}",
                    Integer.toUnsignedString(sessionId));
        }
    }

    void cancelSceneLaneWake() {
        if (sceneLaneWake != null) {
            sceneLaneWake.cancel(false);
            sceneLaneWake = null;
        }
    }

    /** 挂未成年人防沉迷可玩截止定时器（在本连接的 EventLoop 上到点踢线）。 */
    void schedulePlayDeadline(long delayMs, Runnable onExpired) {
        cancelPlayDeadline();
        try {
            playDeadlineTask = channel.eventLoop().schedule(onExpired, Math.max(0L, delayMs), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            log.debug("会话线程已关闭，不挂防沉迷截止定时器 session={}", Integer.toUnsignedString(sessionId));
        }
    }

    void cancelPlayDeadline() {
        if (playDeadlineTask != null) {
            playDeadlineTask.cancel(false);
            playDeadlineTask = null;
        }
    }

    /** 挂 login 会话定期续租定时器（在本连接的 EventLoop 上到点触发）。 */
    void scheduleSessionRenew(long delayMs, Runnable onDue) {
        cancelSessionRenew();
        try {
            sessionRenewTask = channel.eventLoop().schedule(onDue, Math.max(1L, delayMs), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            log.debug("会话线程已关闭，不挂会话续租定时器 session={}", Integer.toUnsignedString(sessionId));
        }
    }

    void cancelSessionRenew() {
        if (sessionRenewTask != null) {
            sessionRenewTask.cancel(false);
            sessionRenewTask = null;
        }
    }

    /** 当前线程是不是本连接的 EventLoop（会话状态只能在它上面读写）。 */
    boolean inEventLoop() {
        return channel.eventLoop().inEventLoop();
    }

    boolean boundTo(int nodeId, long linkGen) {
        return sceneNodeId != 0 && sceneNodeId == nodeId && sceneLinkGen == linkGen;
    }

    /** 一条已通过入口校验、等待按序处理的上行请求。 */
    record PendingRequest(MessageRoute route, ClientRequest request) {
    }

    /**
     * 替客户端等角色归属的一次进游戏（{@link #enterWait}）。
     *
     * @param request        客户端发来的原请求，重发时原样带上
     * @param heldOwnerEpoch 正在等的那个持有者（{@code SessionContext.waited_owner_epoch}）
     * @param giveUpAtNanos  最多等到什么时候（单调时钟），第一次收到指令时定下，之后不再往后推
     */
    record EnterWait(ClientRequest request, long heldOwnerEpoch, long giveUpAtNanos) {
    }

    /**
     * 排在后端队列里的请求，带着<b>入队时</b>的会话身份快照：排队期间会话可能离开游戏、换角色进游戏（login 的调用不排在好友后面），
     * 按发出时的身份转发会把它当成别的角色的请求。发出时只降不升（{@code ClientDispatcher.sessionAtSend}）：快照里的玩家与会话当前
     * 绑定的玩家不一致就按 {@code player_id = 0} 发出——排队期间 LeaveGame 成功解绑之后，也不以已离开的角色执行
     * （mmorpg client-request-ordering.md §17）。{@code enqueuedAtNanos} 是入队时刻（单调时钟），用于排队等待上限。
     */
    record BackendPending(MessageRoute route, ClientRequest request, SessionContext session, long enqueuedAtNanos) {
    }
}
