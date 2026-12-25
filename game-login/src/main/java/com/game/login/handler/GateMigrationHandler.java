package com.game.login.handler;

import com.game.api.proto.GateNodeInfo;
import com.game.api.proto.SessionContext;
import com.game.common.token.GateTokenIssuer;
import com.game.discovery.drain.GateDrainMarks;
import com.game.discovery.gate.GateInflight;
import com.game.discovery.gate.GatePicker;
import com.game.discovery.gate.GateSource;
import com.game.login.dispatch.ClientMessageHandler;
import com.game.login.dispatch.HandlerReply;
import com.game.login.metrics.LoginMetrics;
import com.game.login.metrics.LoginMetrics.GateMigrationSign;
import com.game.proto.TipInfoMessage;
import com.game.proto.login.GateMigrationRequest;
import com.game.proto.login.GateMigrationResponse;
import com.game.proto.login.GateMigrationResult;
import com.google.protobuf.Message;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code ClientPlayerLogin.RequestGateMigration}（只有 gate 发，客户端直发由 gate 按非法包拒收）：排空中的 gate 为一条在线连接要一张去
 * 同区另一台 gate 的票，拿到后推 124 让客户端自己换过去（C++ {@code docs/design/gate-drain-session-migration.md} §4.4，同 Go
 * {@code signGateMigration}）。
 *
 * <p>请求体为空，区、gate 与玩家都取 gate 填的会话上下文。不写 Redis、不改会话：重复请求只多签一张没人用的票。判定次序：
 * <ol>
 *   <li>开关关着 → {@code DISABLED}（gate 停止本轮迁移）；没配签票密钥、会话缺 gate 身份、选角界面的连接没登录 → {@code UNSPECIFIED}
 *       （没登录的不签：迁移不能变成一条绕过排队拿票的路）；</li>
 *   <li>本区 gate 目录与<b>全部</b> gate 的排空标记现读，任一读不到就不签（{@code UNSPECIFIED}）：不知道谁在排空时，不能把人迁过去；</li>
 *   <li>调用方不在本区目录里（节点号与实例都要对上），或没在排空 → {@code NOT_DRAINING}（gate 停止本轮迁移）；</li>
 *   <li>剔除调用方、排空中与满载的，优先不在换下来的构建上的，随机二选一，<b>不回落</b>；没有合格的 → {@code NO_TARGET}（这个人稍后再试）；</li>
 *   <li>签票：游戏中的连接绑这名玩家，选角界面的连接绑账号。</li>
 * </ol>
 */
public final class GateMigrationHandler implements ClientMessageHandler<GateMigrationRequest> {

    private static final Logger log = LoggerFactory.getLogger(GateMigrationHandler.class);

    /** 排空标记的现读（{@link GateDrainMarks#draining}）；读不到要抛，不能当成没人在排空。 */
    @FunctionalInterface
    public interface DrainMarkReader {
        Map<Integer, GateDrainMarks.Mark> draining(int zoneId, List<Integer> nodeIds);
    }

    private final boolean enabled;
    private final GateSource gates;
    private final DrainMarkReader drainMarks;
    /** null = 没配 gate 令牌密钥。 */
    private final GateTokenIssuer issuer;
    private final GateInflight inflight = new GateInflight();
    private final LoginMetrics metrics;

    public GateMigrationHandler(boolean enabled, GateSource gates, DrainMarkReader drainMarks, GateTokenIssuer issuer,
                                LoginMetrics metrics) {
        this.enabled = enabled;
        this.gates = Objects.requireNonNull(gates, "gates");
        this.drainMarks = Objects.requireNonNull(drainMarks, "drainMarks");
        this.issuer = issuer;
        this.metrics = Objects.requireNonNull(metrics, "metrics");
    }

    @Override
    public String methodName() {
        return "RequestGateMigration";
    }

    @Override
    public Class<GateMigrationRequest> requestType() {
        return GateMigrationRequest.class;
    }

    @Override
    public Class<GateMigrationResponse> responseType() {
        return GateMigrationResponse.class;
    }

    @Override
    public CompletableFuture<HandlerReply> handle(SessionContext session, GateMigrationRequest request) {
        return CompletableFuture.completedFuture(HandlerReply.of(sign(session)));
    }

    /** 处理器出错时 gate 按「没要到票」退避这条会话。 */
    @Override
    public Optional<Message> failureBody(TipInfoMessage tip) {
        return Optional.of(GateMigrationResponse.getDefaultInstance());
    }

    private GateMigrationResponse sign(SessionContext session) {
        if (!enabled) {
            return refused(GateMigrationResult.GATE_MIGRATION_RESULT_DISABLED, GateMigrationSign.DISABLED);
        }
        if (issuer == null) {
            log.error("cannot sign gate migration tickets: gate token secret is not configured");
            return unspecified(GateMigrationSign.NO_SECRET);
        }
        int zoneId = session.getZoneId();
        int callerNodeId = session.getGateNodeId();
        String callerInstanceId = session.getGateInstanceId();
        if (zoneId == 0 || callerNodeId == 0 || callerInstanceId.isBlank()) {
            log.error("gate migration refused, incomplete gate identity zone={} gate={} instance={}", zoneId, callerNodeId,
                    callerInstanceId);
            return unspecified(GateMigrationSign.NO_IDENTITY);
        }
        long playerId = session.getPlayerId();
        if (playerId == 0 && session.getAccount().isBlank()) {
            return unspecified(GateMigrationSign.NOT_LOGGED_IN);
        }

        List<GateNodeInfo> zoneGates;
        try {
            List<GateNodeInfo> directory = gates.listGates(zoneId);
            Map<Integer, GateDrainMarks.Mark> marks =
                    drainMarks.draining(zoneId, directory.stream().map(GateNodeInfo::getNodeId).distinct().toList());
            zoneGates = directory.stream().map(gate -> {
                GateDrainMarks.Mark mark = marks.get(gate.getNodeId());
                return gate.toBuilder().setDraining(mark != null && mark.appliesTo(gate.getInstanceId())).build();
            }).toList();
        } catch (RuntimeException e) {
            log.error("gate migration refused, cannot read gate directory or draining marks zone={}", zoneId, e);
            return unspecified(GateMigrationSign.FAILED);
        }
        if (zoneGates.stream().noneMatch(gate -> gate.getNodeId() == callerNodeId
                && gate.getInstanceId().equals(callerInstanceId) && gate.getDraining())) {
            return refused(GateMigrationResult.GATE_MIGRATION_RESULT_NOT_DRAINING, GateMigrationSign.NOT_DRAINING);
        }
        Optional<GateNodeInfo> picked = GatePicker.pickForMigration(zoneId, callerNodeId, zoneGates, inflight);
        if (picked.isEmpty()) {
            return refused(GateMigrationResult.GATE_MIGRATION_RESULT_NO_TARGET, GateMigrationSign.NO_TARGET);
        }
        GateNodeInfo target = picked.get();
        GateTokenIssuer.IssuedGateToken ticket =
                issuer.issueMigration(target.getNodeId(), zoneId, playerId, session.getAccount());
        inflight.record(target.getNodeId());
        metrics.gateMigrationSigned(GateMigrationSign.OK);
        return GateMigrationResponse.newBuilder()
                .setResult(GateMigrationResult.GATE_MIGRATION_RESULT_OK)
                .setTargetGateIp(target.getClientHost())
                .setTargetGatePort(target.getClientPort())
                .setTargetGateWsUrl(target.getClientWsUrl())
                .setTokenPayload(ticket.payload())
                .setTokenSignature(ticket.signature())
                .setTokenDeadline(ticket.deadlineEpochSec())
                .build();
    }

    private GateMigrationResponse unspecified(GateMigrationSign outcome) {
        return refused(GateMigrationResult.GATE_MIGRATION_RESULT_UNSPECIFIED, outcome);
    }

    private GateMigrationResponse refused(GateMigrationResult result, GateMigrationSign outcome) {
        metrics.gateMigrationSigned(outcome);
        return GateMigrationResponse.newBuilder().setResult(result).build();
    }
}
