package com.game.login.handler;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.proto.ClientCall;
import com.game.api.proto.GateNodeInfo;
import com.game.api.proto.SessionContext;
import com.game.common.token.GateTokenIssuer;
import com.game.common.token.GateTokens;
import com.game.contract.MessageIdRegistry;
import com.game.discovery.drain.GateDrainMarks;
import com.game.login.dispatch.ClientMessageDispatcher;
import com.game.login.metrics.LoginMetrics;
import com.game.proto.GateTokenPayload;
import com.game.proto.login.GateMigrationRequest;
import com.game.proto.login.GateMigrationResponse;
import com.game.proto.login.GateMigrationResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** gate 排空迁移签票：从 login 的消息分发入口调，签出的票用 gate 的验票规则验。 */
class GateMigrationHandlerTest {

    private static final long NOW = 1_800_000_000L;
    private static final int ZONE = 3;
    private static final GateTokens TOKENS = GateTokens.ofUtf8("0123456789abcdef0123456789abcdef");
    private static final GateTokenIssuer ISSUER = new GateTokenIssuer(TOKENS,
            Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC), new SecureRandom());
    private static final MessageIdRegistry REGISTRY = MessageIdRegistry.loadFromClasspath();

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final LoginMetrics metrics = new LoginMetrics(meters);
    private final List<GateNodeInfo> directory = new ArrayList<>(List.of(
            gate(1, 100, "v1"), gate(2, 100, "v1"), gate(3, 120, "v2")));
    private final Map<Integer, GateDrainMarks.Mark> marks = Map.of(1, mark("inst-1"));

    private static GateNodeInfo gate(int nodeId, int players, String build) {
        return GateNodeInfo.newBuilder().setZoneId(ZONE).setNodeId(nodeId).setInstanceId("inst-" + nodeId)
                .setClientHost("10.0.0." + nodeId).setClientPort(7000 + nodeId).setClientWsUrl("wss://ws/" + nodeId)
                .setPlayerCount(players).setMaxConnections(1000).setDeploymentBuildId(build).build();
    }

    private static GateDrainMarks.Mark mark(String instanceId) {
        return new GateDrainMarks.Mark(NOW - 100, instanceId, (NOW - 100) + ":" + instanceId);
    }

    private static SessionContext session(String instanceId, String account, long playerId) {
        return SessionContext.newBuilder().setZoneId(ZONE).setGateNodeId(1).setGateInstanceId(instanceId)
                .setAccount(account).setPlayerId(playerId).build();
    }

    private GateMigrationHandler handler() {
        return new GateMigrationHandler(true, zone -> directory, (zone, ids) -> marks, ISSUER, metrics);
    }

    private GateMigrationResponse request(GateMigrationHandler handler, SessionContext session) throws Exception {
        ClientMessageDispatcher dispatcher = new ClientMessageDispatcher(REGISTRY, List.of(handler), Runnable::run, metrics);
        var reply = dispatcher.dispatch(ClientCall.newBuilder().setSession(session)
                .setMessageId(REGISTRY.requireId("ClientPlayerLogin", "RequestGateMigration"))
                .setBody(GateMigrationRequest.getDefaultInstance().toByteString()).build()).join();
        assertThat(reply.getTipId()).isZero();
        assertThat(reply.getDirectivesList()).isEmpty();
        return GateMigrationResponse.parseFrom(reply.getBody());
    }

    private double signs(String result) {
        return meters.get("game.login.gate.migration.signs").tag("result", result).counter().count();
    }

    @Test
    void 游戏中的连接_优先新构建的gate_票绑玩家且不钉目标区_有效五分钟() throws Exception {
        GateMigrationResponse response = request(handler(), session("inst-1", "acc", 500L));

        assertThat(response.getResult()).isEqualTo(GateMigrationResult.GATE_MIGRATION_RESULT_OK);
        assertThat(response.getTargetGateIp()).isEqualTo("10.0.0.3");
        assertThat(response.getTargetGatePort()).isEqualTo(7003);
        assertThat(response.getTargetGateWsUrl()).isEqualTo("wss://ws/3");
        assertThat(response.getTokenDeadline()).isEqualTo(NOW + 300);
        var verdict = TOKENS.verify(response.getTokenPayload(), response.getTokenSignature(), 3, ZONE, NOW + 299);
        assertThat(verdict.ok()).isTrue();
        GateTokenPayload ticket = verdict.payload();
        assertThat(ticket.getPlayerId()).isEqualTo(500L);
        assertThat(ticket.getTargetZoneId()).as("钉了本区就回不到原场景").isZero();
        assertThat(ticket.getAccountDigest().isEmpty()).isTrue();
        assertThat(ticket.getHmacSessionKey().size()).isEqualTo(32);
        assertThat(signs("ok")).isEqualTo(1);
    }

    @Test
    void 选角界面的连接_票绑账号_没登录的不签() throws Exception {
        GateMigrationResponse response = request(handler(), session("inst-1", "acc", 0L));
        GateTokenPayload ticket = GateTokenPayload.parseFrom(response.getTokenPayload());
        assertThat(ticket.getPlayerId()).isZero();
        assertThat(GateTokenIssuer.ticketIssuedTo(ticket.getAccountDigest(), "acc")).isTrue();
        assertThat(GateTokenIssuer.ticketIssuedTo(ticket.getAccountDigest(), "other")).isFalse();

        assertThat(request(handler(), session("inst-1", "", 0L)))
                .isEqualTo(GateMigrationResponse.getDefaultInstance());
        assertThat(signs("not_logged_in")).isEqualTo(1);
    }

    @Test
    void 调用方没在排空_或实例对不上_或不在本区目录里_回NOT_DRAINING() throws Exception {
        GateMigrationHandler notMarked =
                new GateMigrationHandler(true, zone -> directory, (zone, ids) -> Map.of(), ISSUER, metrics);
        assertThat(request(notMarked, session("inst-1", "acc", 500L)).getResult())
                .isEqualTo(GateMigrationResult.GATE_MIGRATION_RESULT_NOT_DRAINING);
        // 节点号被新实例复用：旧实例迟到的请求不能替新实例迁人
        assertThat(request(handler(), session("inst-old", "acc", 500L)).getResult())
                .isEqualTo(GateMigrationResult.GATE_MIGRATION_RESULT_NOT_DRAINING);
        directory.remove(0);
        assertThat(request(handler(), session("inst-1", "acc", 500L)).getResult())
                .isEqualTo(GateMigrationResult.GATE_MIGRATION_RESULT_NOT_DRAINING);
        assertThat(signs("not_draining")).isEqualTo(3);
    }

    @Test
    void 其余gate都在排空或满载_回NO_TARGET_不回落() throws Exception {
        directory.set(1, gate(2, 900, "v1"));
        GateMigrationHandler handler = new GateMigrationHandler(true, zone -> directory,
                (zone, ids) -> Map.of(1, mark("inst-1"), 3, mark("inst-3")), ISSUER, metrics);
        assertThat(request(handler, session("inst-1", "acc", 500L)).getResult())
                .isEqualTo(GateMigrationResult.GATE_MIGRATION_RESULT_NO_TARGET);
        assertThat(signs("no_target")).isEqualTo(1);
    }

    @Test
    void 目录或排空标记读不到_不签票() throws Exception {
        GateMigrationHandler noMarks = new GateMigrationHandler(true, zone -> directory, (zone, ids) -> {
            throw new IllegalStateException("redis timeout");
        }, ISSUER, metrics);
        GateMigrationHandler noDirectory = new GateMigrationHandler(true, zone -> {
            throw new IllegalStateException("redis timeout");
        }, (zone, ids) -> marks, ISSUER, metrics);
        assertThat(request(noMarks, session("inst-1", "acc", 500L))).isEqualTo(GateMigrationResponse.getDefaultInstance());
        assertThat(request(noDirectory, session("inst-1", "acc", 500L)))
                .isEqualTo(GateMigrationResponse.getDefaultInstance());
        assertThat(signs("failed")).isEqualTo(2);
    }

    @Test
    void 开关关着_没配密钥_缺gate身份() throws Exception {
        assertThat(request(new GateMigrationHandler(false, zone -> directory, (zone, ids) -> marks, ISSUER, metrics),
                session("inst-1", "acc", 500L)).getResult())
                .isEqualTo(GateMigrationResult.GATE_MIGRATION_RESULT_DISABLED);
        assertThat(request(new GateMigrationHandler(true, zone -> directory, (zone, ids) -> marks, null, metrics),
                session("inst-1", "acc", 500L))).isEqualTo(GateMigrationResponse.getDefaultInstance());
        assertThat(request(handler(), session("", "acc", 500L))).isEqualTo(GateMigrationResponse.getDefaultInstance());
        assertThat(signs("disabled")).isEqualTo(1);
        assertThat(signs("no_secret")).isEqualTo(1);
        assertThat(signs("no_identity")).isEqualTo(1);
    }
}
