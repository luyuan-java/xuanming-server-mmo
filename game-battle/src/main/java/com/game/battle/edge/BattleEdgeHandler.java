package com.game.battle.edge;

import com.game.battle.BattleIdentity;
import com.game.battle.metrics.BattleMetrics;
import com.game.battle.metrics.BattleMetrics.Disconnect;
import com.game.battle.metrics.BattleMetrics.HandshakeResult;
import com.game.battle.metrics.BattleMetrics.RequestResult;
import com.game.battle.protocol.BattleFrames;
import com.game.battle.protocol.BattleMessageIds;
import com.game.battle.protocol.BattleMessageIds.Upstream;
import com.game.battle.room.BattleRoomService;
import com.game.common.killswitch.KillSwitch;
import com.game.common.net.ConnectionAdmissionController;
import com.game.common.net.ConnectionAdmissionController.PreAuthEntry;
import com.game.common.token.BattleTickets;
import com.game.net.client.ClientFrameException;
import com.game.proto.BattleStateS2C;
import com.game.proto.BattleTicketPayload;
import com.game.proto.BattleTokenVerifyRequest;
import com.game.proto.ClientHeartbeatRequest;
import com.game.proto.ClientHeartbeatResponse;
import com.game.proto.ClientRequest;
import com.game.proto.GetBattleStateRequest;
import com.game.proto.SendBattlePingRequest;
import com.game.proto.SendBattlePingResponse;
import com.game.proto.SetAutoBattleRequest;
import com.game.proto.SetAutoBattleResponse;
import com.game.proto.StopWatchBattleRequest;
import com.game.proto.StopWatchBattleResponse;
import com.game.proto.SubmitBattleActionRequest;
import com.game.proto.SubmitBattleActionResponse;
import com.game.proto.SurrenderBattleRequest;
import com.game.proto.SurrenderBattleResponse;
import com.game.proto.UpdateBattlePrepRequest;
import com.game.proto.UpdateBattlePrepResponse;
import com.game.table.CommonErrorTip;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.MessageLite;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.ScheduledFuture;
import java.io.IOException;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 一条客户端直连的 handler（每连接一个实例，持有一个 {@link DirectSession}；基线 {@code BattleClientEdge} 的连接回调与分发，
 * {@code edge.cpp:141-528}；battle-node-spec §3、§7.4）。全部回调都在连接所属的 EventLoop 上——它就是 battle 逻辑线程（§7.3、Q16），
 * 所以这里直接调 {@link BattleRoomService}，不跨线程。
 *
 * <p><b>握手之前的闸</b>（都不回包）：G1 并发上限（{@link #channelActive}）、G3 握手期限、G4 握手前发 {@code ClientRequest} 立即关且不计非法包；
 * G4′ 合法但不收的类型名由解码器立即关（§11 N9）。Java 没有 G2：密钥任何模式必填，启动门禁已挡（§11 N5）。
 *
 * <p><b>握手判定</b>（§3.4，任一步失败回 {@code {success = false, error}} → FIN → 0.1 s 强关，R4）：
 * 0 已验证 → 回旧 battle_id（B1，不看新票）；2 验签（原字节）；3 解析 payload；4 字段判定（最便宜的先拒）；5 房间挂接。
 * 成功：置为已验证 → 写应答 → 只对观众推 161（{@code onDirectVerified}，R1 / O2）。
 *
 * <p><b>已验证连接的上行闸</b>（§3.5，顺序就是语义）：体积 1010 → 限频 1008 → 白名单 1005 → 热关停 1003 → 体解析 1005；除热关停外各计非法包一次，达阈值强关；
 * 过闸后交给房间，处理器<b>返回之后</b>才写这次请求的应答（R2）——处理器里推出的帧（投降表决与它促成的 150 / 166、变阵与亮牌）先于应答，
 * 房间在处理器里发起的优雅关闭排在应答之后（R3）；回合结果 139 / 158 由回合计时器推，总在促成它的那条应答之后。
 * 身份只来自票据：player_id 用会话里绑定的，请求体里没有、也不信任。
 */
final class BattleEdgeHandler extends ChannelInboundHandlerAdapter {

    private static final Logger log = LoggerFactory.getLogger(BattleEdgeHandler.class);

    /** 单条 {@code ClientRequest} 整条序列化后的上限（基线 {@code kMaxClientRequestBytes}，{@code edge.h:53}；与 gate 同口径）。 */
    static final int MAX_CLIENT_REQUEST_BYTES = 1024;
    /** 握手被拒后的强关兜底（基线 {@code forceCloseWithDelay(0.1)}，{@code edge.cpp:273}）。 */
    static final long HANDSHAKE_REJECT_FORCE_CLOSE_MS = 100;
    /** 应用层心跳窗口与读空闲超时（与 gate 同口径：10s / 30s，每 10s 最多回 3 条）。 */
    static final long HEARTBEAT_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(BattleFrames.HEARTBEAT_INTERVAL_MS);
    static final long HEARTBEAT_TIMEOUT_NANOS = TimeUnit.MILLISECONDS.toNanos(BattleFrames.HEARTBEAT_TIMEOUT_MS);
    static final long IDLE_DEFER_THRESHOLD_NANOS = TimeUnit.SECONDS.toNanos(2);
    static final long IDLE_DEFER_DELAY_NANOS = TimeUnit.SECONDS.toNanos(1);
    static final int MAX_HEARTBEATS_PER_WINDOW = 3;

    /** 信封错误：白名单外的号、请求体解析失败（基线 {@code kInvalidParameter}）。 */
    static final int TIP_INVALID_PARAMETER = CommonErrorTip.common_error.kInvalidParameter_VALUE;
    /** 信封错误：按消息号限频（基线 {@code MessageLimiter::CanSend} 的 {@code kRateLimitExceeded}）。 */
    static final int TIP_RATE_LIMIT_EXCEEDED = CommonErrorTip.common_error.kRateLimitExceeded_VALUE;
    /** 信封错误：整条超过 1024 B（基线 {@code kMessageSizeExceeded}）。 */
    static final int TIP_MESSAGE_SIZE_EXCEEDED = CommonErrorTip.common_error.kMessageSizeExceeded_VALUE;
    /** 信封错误：方法被热关停（基线 {@code kServiceUnavailable}）。 */
    static final int TIP_SERVICE_UNAVAILABLE = CommonErrorTip.common_error.kServiceUnavailable_VALUE;

    /** 探测连接总期限：建连时刻 + 10 秒（P2-4 规格）。 */
    private static final long PROBE_DEADLINE_NANOS = TimeUnit.SECONDS.toNanos(10);

    private final BattleEdgeServer edge;
    private final BattleMetrics metrics;
    private final BattleRoomService rooms;
    /** 票据先行（P2-4）：验签或探测授权通过之前为 null，仅持有轻量 preAuth 记录。 */
    private DirectSession session;
    private PreAuthEntry<Channel> preAuth;
    /** 仅在 EmbeddedChannel 单测未启动服务节拍清扫时兜底；生产由 BattleEdgeServer 1s 节拍扫池头。 */
    private ScheduledFuture<?> fallbackHandshakeTimer;
    private BattleTicketPayload verifiedPayload;
    /** 本次read内，原连接已核槽的成功业务请求触发正常摘槽；只允许后续140回空态，绝不再访问房间。 */
    private boolean terminalStateReplyThisRead;
    private com.game.proto.match.NetworkProbeGrant probeGrant;
    private com.google.protobuf.ByteString probeNonce;
    private int probeSamples,probeMaxRtt;
    private long probeSent;
    private static final java.security.SecureRandom PROBE_RANDOM=new java.security.SecureRandom();

    BattleEdgeHandler(BattleEdgeServer edge) {
        this.edge = edge;
        this.metrics = edge.dependencies().metrics();
        this.rooms = edge.dependencies().rooms();
    }

    /**
     * 入站字节是否还该交给解码器、解码器是否还解下一帧（{@link EdgeInboundGuard}、game-net {@code ClientFrameDecoder} 的
     * keepDecoding）：未认证且不在关闭中，或已建会话且不在关闭中。
     * 房间发起、还没生效的优雅关闭不算关闭中（同一次读里后面的帧照常分发，见 {@link DirectSession} 类注释）。
     */
    boolean acceptsInbound() {
        DirectSession s = session;
        if (s != null) {
            return s.acceptsFrames();
        }
        PreAuthEntry<Channel> entry = preAuth;
        return entry != null && !entry.isClosing();
    }

    /** 直连是否已通过票据验签或网络探测授权（未认证前帧长收紧至 4 KiB，认证后恢复 64 KiB）。 */
    boolean isAuthenticated() {
        DirectSession s = session;
        return s != null && (s.state() == DirectSession.State.VERIFIED || probeGrant != null);
    }

    /** 一次读到的字节已经解码、分发完（{@link EdgeInboundGuard}）：房间在这次读里发起的优雅关闭从这里生效，下一次读到的字节作废。 */
    void afterInboundRead() {
        terminalStateReplyThisRead = false;
        DirectSession s = session;
        if (s != null) {
            s.applyRequestedClose();
        }
    }

    /** 本连接的会话（测试用；未验签/未通过探测或被准入拒掉的连接为 null）。 */
    DirectSession session() {
        return session;
    }

    /** 当前未认证轻量记录（测试用；认证通过或关闭后归零）。 */
    PreAuthEntry<Channel> preAuthEntry() {
        return preAuth;
    }

    // ---------------------------------------------------------------- 连接生命周期

    @Override
    public void channelActive(ChannelHandlerContext ctx) {
        Channel ch = ctx.channel();
        var outcome = edge.tryAdmitChannel(ch);
        if (!outcome.admitted()) {
            var reason = outcome.rejectReason();
            metrics.admissionRejected(reason);
            String peer = DirectSession.describe(ch.remoteAddress());
            if (reason == ConnectionAdmissionController.RejectReason.SOURCE_RATE) {
                edge.rejectLog().record(EdgeRejectReason.SOURCE_RATE_LIMITED, peer);
                metrics.disconnect(Disconnect.AT_CAPACITY);
            } else if (reason == ConnectionAdmissionController.RejectReason.CAPACITY) {
                edge.rejectLog().record(EdgeRejectReason.AT_CAPACITY, peer);
                metrics.disconnect(Disconnect.AT_CAPACITY);
            }
            BattleEdgeServer.rejectWithRst(ch);
            return;
        }
        if (outcome.evicted() != null) {
            Channel evictedCh = outcome.evicted().attachment();
            if (evictedCh != null) {
                evictedCh.eventLoop().execute(() -> {
                    BattleEdgeHandler h = evictedCh.pipeline().get(BattleEdgeHandler.class);
                    if (h != null) {
                        h.onEvicted(evictedCh);
                    } else {
                        evictedCh.close();
                    }
                });
            }
        }
        PreAuthEntry<Channel> entry = outcome.entry();
        this.preAuth = entry;
        if (!edge.isServerSweepActive()) {
            long timeoutNanos = edge.dependencies().properties().handshakeTimeout().toNanos();
            fallbackHandshakeTimer = ch.eventLoop().schedule(
                    () -> onFallbackHandshakeTimeout(ch, entry), timeoutNanos, TimeUnit.NANOSECONDS);
        }
        edge.sampleAccepted(DirectSession.describe(ch.remoteAddress()));
        ctx.fireChannelActive();
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        cancelFallbackHandshakeTimer();
        PreAuthEntry<Channel> entry = preAuth;
        if (entry != null) {
            entry.markClosing();
            edge.releasePreAuth(entry);
            preAuth = null;
        }
        DirectSession s = session;
        if (s != null) {
            try {
                if (s.wasVerified()) {
                    // 只摘「仍指向本连接」的直连槽：旧连接迟到的断开不能把重连后的新连接摘掉（R7，房间按引用比较）
                    rooms.detachDirect(s.battleId(), s.playerId(), s);
                    log.info("battle 直连断开 battle_id={} player_id={} role={} peer={} reason={} remaining={}",
                            Long.toUnsignedString(s.battleId()), Long.toUnsignedString(s.playerId()), s.role(), s.peer(),
                            s.disconnectReason() == null ? "peer" : s.disconnectReason().name().toLowerCase(Locale.ROOT),
                            Math.max(0, edge.connectionCount() - 1));
                }
            } catch (RuntimeException e) {
                log.error("battle 直连断开时摘除直连槽失败 battle_id={} player_id={}",
                        Long.toUnsignedString(s.battleId()), Long.toUnsignedString(s.playerId()), e);
            } finally {
                s.onInactive();
                edge.unregister(s);
            }
        }
        ctx.fireChannelInactive();
    }

    /** 输出缓冲越过高水位（2 MiB）= 客户端收不动：强关，客户端凭票重连后用 140 补拉全量（基线 {@code edge.cpp:20-30}）。 */
    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) {
        Channel ch = ctx.channel();
        if (!ch.isWritable() && ch.isOpen()) {
            DirectSession s = session;
            edge.rejectLog().record(EdgeRejectReason.WRITE_BUFFER_FULL, s == null ? DirectSession.describe(ch.remoteAddress()) : s.peer());
            if (s != null) {
                s.forceClose(Disconnect.WRITE_BUFFER_FULL);
            } else {
                closePreAuthImmediate(ch, Disconnect.WRITE_BUFFER_FULL);
            }
        }
        ctx.fireChannelWritabilityChanged();
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        DirectSession s = session;
        String peer = s == null ? DirectSession.describe(ctx.channel().remoteAddress()) : s.peer();
        if (cause instanceof IOException) {
            log.debug("battle 直连 I/O 异常，断开 peer={}", peer, cause);
        } else {
            // 房间处理器抛异常是程序缺陷：fail-closed 断开这条连接（客户端凭票重连后用 140 补拉），不回包
            log.error("battle 直连处理异常，断开 peer={} battle_id={} player_id={}", peer,
                    s == null ? "-" : Long.toUnsignedString(s.battleId()), s == null ? "-" : Long.toUnsignedString(s.playerId()), cause);
        }
        if (s != null) {
            s.forceClose(null);
        } else {
            closePreAuthImmediate(ctx.channel(), null);
        }
    }

    /** 解码器拒绝了一帧（长度 / 校验和 / 类型名 / 体解析）；解码器随后关闭连接，不回包。 */
    void onInvalidFrame(Channel ch, ClientFrameException e) {
        metrics.invalidFrame(e.reason());
        DirectSession s = session;
        String peer = s == null ? DirectSession.describe(ch.remoteAddress()) : s.peer();
        edge.rejectLog().record(e.reason() == ClientFrameException.Reason.UNKNOWN_TYPE
                ? EdgeRejectReason.UNKNOWN_FRAME : EdgeRejectReason.INVALID_FRAME, peer);
        if (s != null) {
            s.beginClosing(Disconnect.INVALID_FRAME);
        } else {
            cancelFallbackHandshakeTimer();
            PreAuthEntry<Channel> entry = preAuth;
            if (entry != null && !entry.isClosing()) {
                entry.markClosing();
                metrics.disconnect(Disconnect.INVALID_FRAME);
            } else if (entry == null) {
                metrics.disconnect(Disconnect.INVALID_FRAME);
            }
        }
    }

    /** 生产 1s 节拍从未认证池表头清扫到期连接（记录已由 sweepExpired 先删并置 closing，不重复计次）。 */
    void onSweptHandshakeTimeout(Channel ch, PreAuthEntry<Channel> entry) {
        cancelFallbackHandshakeTimer();
        if (session != null || preAuth != entry) {
            return;
        }
        preAuth = null;
        edge.rejectLog().record(EdgeRejectReason.HANDSHAKE_TIMEOUT, DirectSession.describe(ch.remoteAddress()));
        metrics.disconnect(Disconnect.HANDSHAKE_TIMEOUT);
        ch.close();
    }

    /** 承压期按建连先后淘汰：正常关闭连接（非 RST），记录已由准入控制器先行摘除。 */
    void onEvicted(Channel ch) {
        cancelFallbackHandshakeTimer();
        PreAuthEntry<Channel> entry = preAuth;
        if (entry != null) {
            entry.markClosing();
        }
        ch.close();
    }

    /** 停机排空强关未认证连接。 */
    void onShutdownClosePreAuth(Channel ch) {
        cancelFallbackHandshakeTimer();
        PreAuthEntry<Channel> entry = preAuth;
        if (entry != null) {
            entry.markClosing();
        }
        metrics.disconnect(Disconnect.SHUTDOWN);
        ch.close();
    }

    private void onFallbackHandshakeTimeout(Channel ch, PreAuthEntry<Channel> entry) {
        if (session != null || preAuth != entry || entry.isClosing() || !ch.isActive()) {
            return;
        }
        entry.markClosing();
        edge.releasePreAuth(entry);
        edge.rejectLog().record(EdgeRejectReason.HANDSHAKE_TIMEOUT, DirectSession.describe(ch.remoteAddress()));
        metrics.disconnect(Disconnect.HANDSHAKE_TIMEOUT);
        ch.close();
    }

    private void closePreAuthImmediate(Channel ch, Disconnect reason) {
        cancelFallbackHandshakeTimer();
        PreAuthEntry<Channel> entry = preAuth;
        if (entry != null && !entry.isClosing()) {
            entry.markClosing();
            edge.releasePreAuth(entry);
            if (reason != null) {
                metrics.disconnect(reason);
            }
        }
        ch.close();
    }

    private void cancelFallbackHandshakeTimer() {
        ScheduledFuture<?> t = fallbackHandshakeTimer;
        fallbackHandshakeTimer = null;
        if (t != null) {
            t.cancel(false);
        }
    }

    // ---------------------------------------------------------------- 上行分发

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        try {
            DirectSession s = session;
            if (s == null) {
                PreAuthEntry<Channel> entry = preAuth;
                if (entry == null || entry.isClosing() || !ctx.channel().isActive()) {
                    return;
                }
                if (msg instanceof com.game.proto.match.NetworkProbeStart start) {
                    onPreAuthProbeStart(ctx.channel(), entry, start);
                } else if (msg instanceof BattleTokenVerifyRequest verify) {
                    onPreAuthVerify(ctx.channel(), entry, verify);
                } else if (msg instanceof ClientHeartbeatRequest) {
                    metrics.heartbeat(BattleMetrics.HeartbeatResult.BEFORE_VERIFY);
                    edge.rejectLog().record(EdgeRejectReason.HEARTBEAT_BEFORE_VERIFY,
                            DirectSession.describe(ctx.channel().remoteAddress()));
                    closePreAuthImmediate(ctx.channel(), Disconnect.REQUEST_BEFORE_VERIFY);
                } else if (msg instanceof ClientRequest) {
                    edge.rejectLog().record(EdgeRejectReason.REQUEST_BEFORE_VERIFY,
                            DirectSession.describe(ctx.channel().remoteAddress()));
                    closePreAuthImmediate(ctx.channel(), Disconnect.REQUEST_BEFORE_VERIFY);
                } else if (msg instanceof com.game.proto.match.NetworkProbeEcho) {
                    closePreAuthImmediate(ctx.channel(), null);
                }
                return;
            }
            // 关闭中 / 已断：不再分发任何帧（基线 codec.cpp:158-162、:180-185：同步 shutdown / forceClose 之后同一批 pipeline 的帧全部作废）。
            // 房间发起的优雅关闭还没生效时照常分发（基线只 queueInLoop，本次读里仍是 connected，见 DirectSession 类注释）
            if (!s.acceptsFrames() || !ctx.channel().isActive()) {
                return;
            }
            noteInboundFrame(s);
            if (msg instanceof com.game.proto.match.NetworkProbeStart) {
                s.forceClose(null);
            } else if (msg instanceof com.game.proto.match.NetworkProbeEcho echo) {
                onProbeEcho(s, echo);
            } else if (msg instanceof BattleTokenVerifyRequest) {
                if (probeGrant != null) {
                    s.forceClose(null);
                    return;
                }
                onRepeatedVerify(s);
            } else if (msg instanceof ClientHeartbeatRequest heartbeat) {
                onHeartbeat(s, heartbeat);
            } else if (msg instanceof ClientRequest request) {
                onRequest(s, request);
            }
        } finally {
            ReferenceCountUtil.release(msg);
        }
    }

    // ---------------------------------------------------------------- 握手（§3.4，P2-4 票据先行）

    private void onPreAuthProbeStart(Channel ch, PreAuthEntry<Channel> entry,
                                     com.game.proto.match.NetworkProbeStart start) {
        var deps = edge.dependencies();
        var config = deps.global();
        if (!config.enabled()
                || !com.game.common.token.NetworkProbes.verify(
                        config.probeSecret(), com.game.common.token.NetworkProbes.GRANT, start.getGrant())) {
            closePreAuthImmediate(ch, null);
            return;
        }
        try {
            var g = com.game.proto.match.NetworkProbeGrant.parseFrom(start.getGrant().getPayload());
            if (g.getPlayerId() == 0 || g.getPlanId().isEmpty() || g.getSessionBinding().isEmpty()
                    || g.getPhysicalRegion() != config.physicalRegion()
                    || g.getTargetNodeId() != deps.identity().nodeId()
                    || !g.getTargetInstanceId().equals(deps.identity().instanceId())
                    || g.getExpiresAtMs() <= deps.clock().epochMillis()) {
                closePreAuthImmediate(ch, null);
                return;
            }
            cancelFallbackHandshakeTimer();
            DirectSession s = new DirectSession(ch, metrics);
            this.session = s;
            this.probeGrant = g;
            edge.registerAuthenticated(s, entry);
            this.preAuth = null;
            // 探测连接建会话后另设「建连 + 10 秒」探测期限（P2-4）
            long remainingNanos = Math.max(1L, (entry.acceptedNanos() + PROBE_DEADLINE_NANOS) - edge.nanoTime());
            s.armHandshakeTimer(ch.eventLoop().schedule(
                    () -> s.forceClose(Disconnect.HANDSHAKE_TIMEOUT), remainingNanos, TimeUnit.NANOSECONDS));
            sendProbeChallenge(s);
        } catch (InvalidProtocolBufferException e) {
            closePreAuthImmediate(ch, null);
        }
    }

    private void sendProbeChallenge(DirectSession s) {
        byte[] nonce = new byte[32];
        PROBE_RANDOM.nextBytes(nonce);
        probeNonce = ByteString.copyFrom(nonce);
        probeSent = edge.nanoTime();
        s.writeDirect(com.game.proto.match.NetworkProbeChallenge.newBuilder()
                .setNonce(probeNonce).setSampleIndex(probeSamples).build());
    }

    private void onProbeEcho(DirectSession s, com.game.proto.match.NetworkProbeEcho echo) {
        if (probeGrant == null || s.state() != DirectSession.State.PENDING
                || echo.getSampleIndex() != probeSamples || !echo.getNonce().equals(probeNonce)) {
            s.forceClose(null);
            return;
        }
        long elapsed = edge.nanoTime() - probeSent;
        if (elapsed < 0 || elapsed > TimeUnit.SECONDS.toNanos(3)) {
            s.forceClose(null);
            return;
        }
        probeMaxRtt = Math.max(probeMaxRtt, (int) Math.max(1, (elapsed + 999_999) / 1_000_000));
        probeSamples++;
        if (probeSamples < 3) {
            sendProbeChallenge(s);
            return;
        }
        var deps = edge.dependencies();
        long now = deps.clock().epochMillis();
        if (now >= probeGrant.getExpiresAtMs()) {
            s.forceClose(null);
            return;
        }
        var receipt = com.game.proto.match.NetworkProbeReceipt.newBuilder().setGrant(probeGrant).setRttMs(probeMaxRtt)
                .setSampleCount(3).setMeasuredAtMs(now).setExpiresAtMs(probeGrant.getExpiresAtMs()).build();
        s.writeDirect(com.game.proto.match.NetworkProbeComplete.newBuilder().setReceipt(com.game.common.token.NetworkProbes.sign(
                deps.global().probeSecret(), com.game.common.token.NetworkProbes.RECEIPT, receipt)).build());
        s.gracefulClose(null, HANDSHAKE_REJECT_FORCE_CLOSE_MS);
    }

    /**
     * 第 0 步：重复握手幂等（B1）。回成功与已绑定的 battle_id，新票一个字节都不看、不重新绑定、不计非法包。
     * 「重复验签不回包、计非法包」只适用于 gate：战斗直连只有持有效票据的客户端到得了，应答也小（主仓 gate-connection-admission-control.md P1-6）。
     */
    private void onRepeatedVerify(DirectSession s) {
        if (!rooms.currentDirect(verifiedPayload, s)) {
            s.forceClose(Disconnect.REPLACED);
            return;
        }
        metrics.handshake(HandshakeResult.REPEAT);
        s.writeDirect(BattleFrames.verifyAccepted(s.battleId()));
    }

    private void onPreAuthVerify(Channel ch, PreAuthEntry<Channel> entry, BattleTokenVerifyRequest request) {
        EdgeDependencies deps = edge.dependencies();
        // 第 2 步：用收到的原始 payload 字节验签，通过之后才解析
        ByteString payloadBytes = request.getPayload();
        if (!deps.tickets().signatureMatches(payloadBytes, request.getSignature())) {
            rejectPreAuthHandshake(ch, entry, EdgeRejectReason.TICKET_HMAC_MISMATCH, HandshakeResult.TICKET_HMAC_MISMATCH,
                    BattleFrames.REJECT_INVALID_SIGNATURE);
            return;
        }
        // 第 3 步
        BattleTicketPayload payload;
        try {
            payload = BattleTicketPayload.parseFrom(payloadBytes);
        } catch (InvalidProtocolBufferException e) {
            rejectPreAuthHandshake(ch, entry, EdgeRejectReason.TICKET_PAYLOAD_PARSE_FAILED, HandshakeResult.TICKET_PAYLOAD_PARSE_FAILED,
                    BattleFrames.REJECT_MALFORMED_PAYLOAD);
            return;
        }
        // 第 4 步：字段判定（身份 → 节点 → 实例 → 期限 → 角色）
        BattleIdentity identity = deps.identity();
        BattleTickets.Verdict verdict = BattleTickets.classify(payload, identity.nodeId(), identity.instanceId(), deps.clock().epochMillis());
        if (verdict != BattleTickets.Verdict.OK) {
            rejectPreAuthHandshake(ch, entry, EdgeRejectReason.of(verdict), HandshakeResult.of(verdict), verdict.clientError());
            return;
        }
        // 第 5 步：房间存在、且该玩家按票上的角色在对应名单上；重连时房间顶替旧连接（R7）。挂接期间会话仍是 PENDING，房间写不出帧（R1）
        long battleId = payload.getBattleId();
        long playerId = payload.getPlayerId();
        DirectSession candidate = new DirectSession(ch, metrics);
        OptionalInt gateSession = rooms.attachDirect(payload, candidate);
        if (gateSession.isEmpty()) {
            rejectPreAuthHandshake(ch, entry, EdgeRejectReason.TICKET_NOT_IN_ROSTER, HandshakeResult.TICKET_NOT_IN_ROSTER,
                    BattleFrames.REJECT_NOT_IN_ROSTER);
            return;
        }
        cancelFallbackHandshakeTimer();
        candidate.markVerified(battleId, playerId, payload.getRole(), Integer.toUnsignedLong(gateSession.getAsInt()));
        this.session = candidate;
        edge.registerAuthenticated(candidate, entry);
        this.preAuth = null;
        verifiedPayload = payload;
        metrics.recordHandshakeDurationMs(Math.max(0L, edge.nanoTime() - entry.acceptedNanos()) / 1_000_000.0);
        metrics.handshake(HandshakeResult.OK);
        candidate.writeDirect(BattleFrames.verifyAccepted(battleId));
        startLivenessTracking(candidate);
        log.info("battle 直连握手成功 battle_id={} player_id={} role={} gate_session={} peer={}",
                Long.toUnsignedString(battleId), Long.toUnsignedString(playerId), payload.getRole(),
                Integer.toUnsignedString(gateSession.getAsInt()), candidate.peer());
        // 必须在握手应答之后：客户端握手读到的第一个包必须是应答；只对观众推 161 首帧（edge.cpp:358-361）
        rooms.onDirectVerified(battleId, playerId, payload.getRole());
    }

    /** 未认证连接握手被拒（R4）：不建会话、标记 closing（阻止同批后续帧解析并防淘汰截断应答），回拒绝包后 FIN + 0.1s 强关兜底。 */
    private void rejectPreAuthHandshake(Channel ch, PreAuthEntry<Channel> entry, EdgeRejectReason reason,
                                        HandshakeResult result, String clientError) {
        cancelFallbackHandshakeTimer();
        entry.markClosing();
        edge.rejectLog().record(reason, DirectSession.describe(ch.remoteAddress()));
        metrics.handshake(result);
        metrics.disconnect(Disconnect.HANDSHAKE_REJECTED);
        if (ch.isActive()) {
            ch.writeAndFlush(BattleFrames.verifyRejected(clientError));
        }
        DirectClose.afterCurrentTask(ch, HANDSHAKE_REJECT_FORCE_CLOSE_MS, () -> {
        });
    }

    private void startLivenessTracking(DirectSession s) {
        if (!s.livenessTracked) {
            s.livenessTracked = true;
            s.lastInboundNanos = edge.nanoTime();
            metrics.heartbeat(BattleMetrics.HeartbeatResult.TRACKED);
            scheduleIdleCheck(s, s.lastInboundNanos, HEARTBEAT_TIMEOUT_NANOS);
        }
    }

    private void noteInboundFrame(DirectSession s) {
        if (s.livenessTracked && !s.isClosing()) {
            s.lastInboundNanos = edge.nanoTime();
        }
    }

    /** 验签后按完整入站帧计 30s 读空闲：房间正在优雅排空终局包时不打断；EventLoop 迟到 >2s 推迟 1s 重判。 */
    private void scheduleIdleCheck(DirectSession s, long scheduledAtNanos, long delayNanos) {
        Channel ch = s.channelOrNull();
        if (ch == null || !ch.isActive()) {
            return;
        }
        long due = scheduledAtNanos + delayNanos;
        s.armIdleTimer(ch.eventLoop().schedule(() -> {
            Channel active = s.channelOrNull();
            if (active == null || !active.isActive() || s.state() != DirectSession.State.VERIFIED || s.isClosing()) {
                return;
            }
            long checked = edge.nanoTime();
            if (checked - due > IDLE_DEFER_THRESHOLD_NANOS) {
                metrics.heartbeat(BattleMetrics.HeartbeatResult.DEFERRED);
                scheduleIdleCheck(s, checked, IDLE_DEFER_DELAY_NANOS);
                return;
            }
            long remaining = HEARTBEAT_TIMEOUT_NANOS - (checked - s.lastInboundNanos);
            if (remaining > 0) {
                scheduleIdleCheck(s, checked, remaining);
            } else {
                metrics.heartbeat(BattleMetrics.HeartbeatResult.IDLE_CLOSED);
                edge.rejectLog().record(EdgeRejectReason.CLIENT_IDLE, s.peer());
                s.forceClose(Disconnect.CLIENT_IDLE);
            }
        }, Math.max(1L, delayNanos), TimeUnit.NANOSECONDS));
    }

    private void onHeartbeat(DirectSession s, ClientHeartbeatRequest heartbeat) {
        if (probeGrant != null || s.state() != DirectSession.State.VERIFIED) {
            metrics.heartbeat(BattleMetrics.HeartbeatResult.BEFORE_VERIFY);
            edge.rejectLog().record(EdgeRejectReason.HEARTBEAT_BEFORE_VERIFY, s.peer());
            s.forceClose(Disconnect.REQUEST_BEFORE_VERIFY);
            return;
        }
        if (s.isClosing()) {
            return;
        }
        long now = edge.nanoTime();
        if (s.heartbeatAnswersInWindow == 0 || now - s.heartbeatWindowStartNanos >= HEARTBEAT_INTERVAL_NANOS) {
            s.heartbeatWindowStartNanos = now;
            s.heartbeatAnswersInWindow = 0;
        }
        if (s.heartbeatAnswersInWindow >= MAX_HEARTBEATS_PER_WINDOW) {
            metrics.heartbeat(BattleMetrics.HeartbeatResult.EXCESS);
            edge.rejectLog().record(EdgeRejectReason.HEARTBEAT_OVER_RATE, s.peer());
            registerIllegal(s, EdgeRejectReason.HEARTBEAT_OVER_RATE);
            return;
        }
        s.heartbeatAnswersInWindow++;
        metrics.heartbeat(BattleMetrics.HeartbeatResult.ANSWERED);
        s.writeDirect(ClientHeartbeatResponse.newBuilder().setSeq(heartbeat.getSeq()).build());
    }

    // ---------------------------------------------------------------- 业务请求（§3.5）

    private void onRequest(DirectSession s, ClientRequest request) {
        if (s.state() != DirectSession.State.VERIFIED) {
            // 闸 G4：握手前一切业务消息都是不可信来源，直接关（不回应答，别给探测者放大器；不计非法包，edge.cpp:402-408）
            edge.rejectLog().record(EdgeRejectReason.REQUEST_BEFORE_VERIFY, s.peer());
            s.forceClose(Disconnect.REQUEST_BEFORE_VERIFY);
            return;
        }
        boolean terminalStateReply = terminalStateReplyThisRead && s.roomRequestedTerminalClose();
        if(!terminalStateReply && !rooms.currentDirect(verifiedPayload,s)){
            s.forceClose(Disconnect.REPLACED);
            return;
        }
        EdgeDependencies deps = edge.dependencies();
        int messageId = request.getMessageId();
        Upstream upstream = deps.messageIds().upstream(messageId).orElse(null);
        // ① 体积（edge.cpp:410-416）
        if (request.getSerializedSize() > MAX_CLIENT_REQUEST_BYTES) {
            rejectRequest(s, request, upstream, TIP_MESSAGE_SIZE_EXCEEDED, RequestResult.OVERSIZED, EdgeRejectReason.OVERSIZED);
            return;
        }
        // ② 按消息号限频：白名单外的号也计（B4），被拒的不占额度（edge.cpp:418-425）
        if (!s.rateLimiter().tryAcquire(messageId, deps.messageLimits().limitOf(messageId), edge.nanoTime())) {
            rejectRequest(s, request, upstream, TIP_RATE_LIMIT_EXCEEDED, RequestResult.RATE_LIMITED, EdgeRejectReason.RATE_LIMITED);
            return;
        }
        // ③ 白名单 = BattleClientPlayer 的客户端 RPC（edge.cpp:455-510）
        if (upstream == null) {
            rejectRequest(s, request, null, TIP_INVALID_PARAMETER, RequestResult.NOT_ALLOWED, EdgeRejectReason.MESSAGE_ID_NOT_ALLOWED);
            return;
        }
        if (terminalStateReply && upstream != Upstream.GET_BATTLE_STATE) {
            s.forceClose(Disconnect.REPLACED);
            return;
        }
        // ④ 热关停（mmorpg rpc-kill-switch.md §7）：只判白名单内的号；不解析请求体、不计非法包（合法协议号）
        Optional<KillSwitch> killSwitch = KillSwitch.global();
        if (killSwitch.isPresent() && killSwitch.get().blocked(upstream.rpcPath()).isPresent()) {
            killSwitch.get().recordBlocked(BattleMessageIds.SERVICE + "." + upstream.method());
            s.writeDirect(BattleFrames.envelopeError(request, TIP_SERVICE_UNAVAILABLE));
            metrics.clientRequest(upstream, RequestResult.KILLED);
            return;
        }
        // ⑤ 请求体解析 → 交给房间（按请求里的 battle_id 查，身份只认票据）→ 处理器返回之后写应答
        long playerId = s.playerId();
        ByteString body = request.getBody();
        MessageLite response;
        boolean businessError;
        try {
            switch (upstream) {
                case SUBMIT_BATTLE_ACTION -> {
                    SubmitBattleActionRequest req = SubmitBattleActionRequest.parseFrom(body);
                    SubmitBattleActionResponse resp = rooms.submit(playerId, req);
                    response = resp;
                    businessError = resp.hasErrorMessage();
                }
                case GET_BATTLE_STATE -> {
                    GetBattleStateRequest req = GetBattleStateRequest.parseFrom(body);
                    // 原请求已正常终结且本次read尚未结束：回复空态，不读取后来同player的新连接/观战操作。
                    BattleStateS2C resp = terminalStateReply ? BattleStateS2C.getDefaultInstance() : rooms.getState(playerId, req);
                    response = resp;
                    businessError = false;
                }
                case SET_AUTO_BATTLE -> {
                    SetAutoBattleRequest req = SetAutoBattleRequest.parseFrom(body);
                    SetAutoBattleResponse resp = rooms.setAuto(playerId, req);
                    response = resp;
                    businessError = resp.hasErrorMessage();
                }
                case STOP_WATCH_BATTLE -> {
                    StopWatchBattleRequest req = StopWatchBattleRequest.parseFrom(body);
                    StopWatchBattleResponse resp = rooms.stopWatch(playerId, req);
                    response = resp;
                    businessError = resp.hasErrorMessage();
                }
                case SURRENDER_BATTLE -> {
                    SurrenderBattleRequest req = SurrenderBattleRequest.parseFrom(body);
                    SurrenderBattleResponse resp = rooms.surrender(playerId, req);
                    response = resp;
                    businessError = resp.hasErrorMessage();
                }
                case UPDATE_BATTLE_PREP -> {
                    UpdateBattlePrepRequest req = UpdateBattlePrepRequest.parseFrom(body);
                    UpdateBattlePrepResponse resp = rooms.updateBattlePrep(playerId, req);
                    response = resp;
                    businessError = resp.hasErrorMessage();
                }
                case SEND_BATTLE_PING -> {
                    SendBattlePingRequest req = SendBattlePingRequest.parseFrom(body);
                    SendBattlePingResponse resp = rooms.sendBattlePing(playerId, req);
                    response = resp;
                    businessError = resp.hasErrorMessage();
                }
                default -> throw new IllegalStateException("未处理的上行: " + upstream);
            }
        } catch (InvalidProtocolBufferException e) {
            rejectRequest(s, request, upstream, TIP_INVALID_PARAMETER, RequestResult.BAD_BODY, EdgeRejectReason.BODY_PARSE_FAILED);
            return;
        }
        metrics.clientRequest(upstream, businessError ? RequestResult.BUSINESS_ERROR : RequestResult.OK);
        if (!businessError && s.roomRequestedTerminalClose()) {
            terminalStateReplyThisRead = true;
        }
        // R2：处理器里推出的帧已经先写；房间若在处理器里优雅关闭了这条连接，FIN 排在这条应答之后（R3）
        s.writeDirect(BattleFrames.reply(request, response));
    }

    /** 信封错误（{@code id} / {@code message_id} 回显 + {@code error_message{tip}}）+ 非法包 +1，达阈值强关。 */
    private void rejectRequest(DirectSession s, ClientRequest request, Upstream upstream, int tipId, RequestResult result,
                               EdgeRejectReason reason) {
        s.writeDirect(BattleFrames.envelopeError(request, tipId));
        metrics.clientRequest(upstream, result);
        edge.rejectLog().record(reason, s.peer());
        registerIllegal(s, reason);
    }

    /**
     * 非法包 +1；阈值（缺省 50，0 = 只计不断）达到即强关（基线 {@code IllegalPacketCounter::RegisterAndShouldKill}，{@code counter >= threshold}）。
     * 这时刚写的信封错误可能来不及发出，不保证送达（B5）。
     */
    private void registerIllegal(DirectSession s, EdgeRejectReason why) {
        int count = s.registerIllegal();
        int threshold = edge.dependencies().properties().illegalPacketThreshold();
        if (threshold > 0 && count >= threshold) {
            log.warn("battle 直连非法包达阈值，断连 reason={} battle_id={} player_id={} count={} peer={}", why.wireName(),
                    Long.toUnsignedString(s.battleId()), Long.toUnsignedString(s.playerId()), count, s.peer());
            edge.rejectLog().record(EdgeRejectReason.ILLEGAL_THRESHOLD, s.peer());
            s.forceClose(Disconnect.ILLEGAL_PACKETS);
        }
    }
}
