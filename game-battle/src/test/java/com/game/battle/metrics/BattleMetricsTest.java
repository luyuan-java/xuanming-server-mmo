package com.game.battle.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.battle.admission.AdmissionGate;
import com.game.battle.metrics.BattleMetrics.CreateResult;
import com.game.battle.metrics.BattleMetrics.Disconnect;
import com.game.battle.metrics.BattleMetrics.HandshakeResult;
import com.game.battle.metrics.BattleMetrics.RequestResult;
import com.game.battle.metrics.BattleMetrics.RpcMethod;
import com.game.battle.metrics.BattleMetrics.RpcResult;
import com.game.battle.protocol.BattleMessageIds.Notify;
import com.game.battle.protocol.BattleMessageIds.Upstream;
import com.game.battle.push.PushCategory;
import com.game.battle.push.PushRoute;
import com.game.battle.room.FingerprintMode;
import com.game.common.token.BattleTickets;
import com.game.discovery.presence.PlayerPushes;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** 指标名、标签与预建（battle-node-spec §9）：按 Prometheus 导出格式核对。 */
class BattleMetricsTest {

    private final PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    private final BattleMetrics metrics = new BattleMetrics(registry);

    @Test
    void 全部指标在构造时注册_名字同规格() {
        String scrape = registry.scrape();
        assertThat(scrape).contains(
                "game_battle_rooms ",
                "game_battle_room_creates_total{result=\"not_allocatable\"}",
                "game_battle_room_ends_total{reason=\"deadline\"}",
                "game_battle_room_ends_total{reason=\"outcome_abandoned\"} 0.0",
                "game_battle_sql_outcome_stuck_rooms 0.0",
                "game_battle_settlement_source_failures_total{kind=\"invalid\"} 0.0",
                "game_battle_fingerprint_mismatch_total{mode=\"enforce\"}",
                "game_battle_rounds_total{trigger=\"all_ready\"}",
                "game_battle_rounds_total{trigger=\"timeout\"}",
                "game_battle_round_resolve_seconds_bucket",
                "game_battle_direct_connections ",
                "game_battle_handshakes_total{result=\"ticket_not_in_roster\"}",
                "game_battle_client_requests_total{method=\"SubmitBattleAction\",result=\"rate_limited\"}",
                "game_battle_client_requests_total{method=\"other\",result=\"not_allowed\"}",
                "game_battle_invalid_frames_total{reason=\"checksum\"}",
                "game_battle_disconnects_total{reason=\"write_buffer_full\"}",
                "game_battle_pushes_total{category=\"lobby\",message=\"NotifyBattleAssigned\",route=\"via_gate\"}",
                "game_battle_pushes_total{category=\"battle_frame\",message=\"NotifyTurnResult\",route=\"dropped\"}",
                "game_battle_lobby_push_outcomes_total{outcome=\"gate_unreachable\"}",
                "game_battle_tickets_total{path=\"reissue\",result=\"failed\"}",
                "game_battle_scene_events_total{kind=\"confirm\",result=\"rerouted\"}",
                "game_battle_results_total{channel=\"activity\",result=\"sent\"}",
                "game_battle_rpc_seconds_bucket",
                "game_battle_logic_pending_tasks ",
                "game_battle_admission_phase ",
                "game_battle_lease_lost_total ",
                "game_battle_pve_llm_requests_total{result=\"concurrency_full\"} 0.0",
                "game_battle_pve_llm_inflight 0.0",
                "game_battle_pve_llm_circuit_open 0.0");
        assertThat(scrape).doesNotContain("fingerprint_mismatch_total{mode=\"off\"}");
    }

    @Test
    void 对局结果的Kafka传输指标预建_三个取值同规格_每种结局各计各的() {
        // match-spec §11：game_battle_result_events_total{result = sent / fallback / not_verified}；通道计数另有 sent / error
        assertThat(registry.scrape()).contains(
                "game_battle_result_events_total{result=\"sent\"} 0.0",
                "game_battle_result_events_total{result=\"fallback\"} 0.0",
                "game_battle_result_events_total{result=\"not_verified\"} 0.0",
                "game_battle_results_total{channel=\"plain\",result=\"sent\"} 0.0",
                "game_battle_results_total{channel=\"activity\",result=\"error\"} 0.0");
        assertThat(BattleMetrics.ResultEvent.values()).as("规格只有这三个取值").hasSize(3);

        metrics.resultEvent(BattleMetrics.ResultEvent.SENT);
        metrics.resultEvent(BattleMetrics.ResultEvent.SENT);
        metrics.resultEvent(BattleMetrics.ResultEvent.FALLBACK);
        metrics.resultEvent(BattleMetrics.ResultEvent.NOT_VERIFIED);

        assertThat(registry.scrape()).contains(
                "game_battle_result_events_total{result=\"sent\"} 2.0",
                "game_battle_result_events_total{result=\"fallback\"} 1.0",
                "game_battle_result_events_total{result=\"not_verified\"} 1.0");
    }

    @Test
    void dev_gather指标预建且按模式与结局计数() {
        assertThat(registry.scrape()).contains("game_battle_dev_gather_total{mode=\"prepare_only\",result=\"ok\"} 0.0",
                "game_battle_dev_gather_total{mode=\"create\",result=\"create_failed\"} 0.0",
                "game_battle_dev_gather_total{mode=\"unknown\",result=\"forbidden\"} 0.0");

        metrics.devGather(BattleMetrics.DevGatherMode.CREATE, BattleMetrics.DevGatherResult.PREPARE_FAILED);

        assertThat(registry.scrape()).contains("game_battle_dev_gather_total{mode=\"create\",result=\"prepare_failed\"} 1.0");
    }

    @Test
    void 计数与Gauge绑定() {
        metrics.roomCreate(CreateResult.OK);
        metrics.handshake(HandshakeResult.of(BattleTickets.Verdict.EXPIRED));
        metrics.clientRequest(Upstream.GET_BATTLE_STATE, RequestResult.OK);
        metrics.clientRequest(null, RequestResult.NOT_ALLOWED);
        metrics.disconnect(Disconnect.REPLACED);
        metrics.push(PushCategory.BATTLE_FRAME, PushRoute.DIRECT, Notify.SPECTATE_END);
        metrics.push(PushCategory.LOBBY_ANNOUNCEMENT, PushRoute.DROP, Notify.BATTLE_START);
        metrics.fingerprintMismatch(FingerprintMode.OFF);
        metrics.lobbyPushOutcome(BattleMetrics.LobbyOutcome.of(PlayerPushes.Outcome.OFFLINE));
        metrics.rpc(RpcMethod.CREATE_BATTLE, RpcResult.NOT_ALLOCATABLE, 2_000_000);

        AtomicInteger rooms = new AtomicInteger(3);
        AdmissionGate gate = new AdmissionGate();
        gate.open();
        metrics.bindRooms(rooms::get);
        metrics.bindAdmissionPhase(gate::phase);

        String scrape = registry.scrape();
        assertThat(scrape).contains(
                "game_battle_room_creates_total{result=\"ok\"} 1.0",
                "game_battle_handshakes_total{result=\"expired\"} 1.0",
                "game_battle_client_requests_total{method=\"GetBattleState\",result=\"ok\"} 1.0",
                "game_battle_client_requests_total{method=\"other\",result=\"not_allowed\"} 1.0",
                "game_battle_disconnects_total{reason=\"replaced\"} 1.0",
                "game_battle_pushes_total{category=\"battle_frame\",message=\"NotifySpectateEnd\",route=\"direct\"} 1.0",
                "game_battle_pushes_total{category=\"lobby\",message=\"NotifyBattleStart\",route=\"dropped\"} 1.0",
                "game_battle_lobby_push_outcomes_total{outcome=\"offline\"} 1.0",
                "game_battle_rpc_seconds_count{method=\"createBattle\",result=\"not_allocatable\"} 1",
                "game_battle_rooms 3.0",
                "game_battle_admission_phase 1.0");
    }

    @Test
    void 标签里没有高基数维度() {
        String scrape = registry.scrape();
        assertThat(scrape).doesNotContain("player_id", "battle_id", "session", "peer", "node_id");
    }
}
