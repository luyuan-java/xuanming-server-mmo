package com.game.match.global;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.match.completion.pb.BattleCompletionRow;
import com.game.match.global.pb.GlobalFormationRow;
import com.game.match.global.pb.GlobalMember;
import com.game.proto.BattleActivityContext;
import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.CreateBattleRequest;
import com.game.proto.match.MatchMode;
import com.game.proto.match.StrandedFormationClass;
import com.google.protobuf.ByteString;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** 一局能不能人工作废：每一项核对点得出名字、归类分得清、拒绝原因的先后、租约与巡检推后的区别、摘要只跟核对的内容变。不碰库。 */
class StrandedCaseTest {

    private static final long NOW = 1_800_000_000_000L;
    /** 到 NOW 刚好满终局宽限的截止。 */
    private static final long DEADLINE = NOW - GlobalMatchStore.TERMINAL_OUTCOME_GRACE_MS;

    /** 一局已落建房原件的 1v1，三份原件都对得上。 */
    static GlobalFormationRow formation(long battleId, long first, long second, long deadlineMs) {
        GlobalFormationRow f = GlobalFormationRow.newBuilder().setBattleId(battleId).setOperationId("operation-" + battleId).setState(2)
                .setRegion(1).setNodeId(1).setInstanceId("instance-a").setHost("127.0.0.1").setPort(21200)
                .setMode(MatchMode.MATCH_MODE_1V1_VALUE).setConfigId(1001)
                .setCreatedMs(deadlineMs - 600_000).setDeadlineMs(deadlineMs).setRetryMs(deadlineMs)
                .addMembers(GlobalMember.newBuilder().setPlayerId(first).setTicket("ticket-" + first).setTeamIndex(0))
                .addMembers(GlobalMember.newBuilder().setPlayerId(second).setTicket("ticket-" + second).setTeamIndex(1)).build();
        CreateBattleRequest.Builder create = CreateBattleRequest.newBuilder().setBattleId(battleId).setPlacementOperationId(f.getOperationId())
                .setTargetInstanceId(f.getInstanceId()).setBattleConfigId(f.getConfigId()).setMatchMode(f.getMode())
                .setCreatedAtMs(f.getCreatedMs()).setRequiredPhysicalRegion(f.getRegion()).setDeadlineMs(deadlineMs).setOutcomeProtocolVersion(1);
        for (GlobalMember member : f.getMembersList()) {
            create.addPlayers(BattlePlayerSnapshot.newBuilder().setPlayerId(member.getPlayerId()).setTeamIndex(member.getTeamIndex()));
        }
        return f.toBuilder().setCreateRequest(create.build().toByteString()).build();
    }

    /** 只改建房原件，成局行别的字段不动。 */
    static GlobalFormationRow edited(GlobalFormationRow f, Consumer<CreateBattleRequest.Builder> change) {
        CreateBattleRequest.Builder create = FormationOriginal.decode(f).toBuilder();
        change.accept(create);
        return f.toBuilder().setCreateRequest(create.build().toByteString()).build();
    }

    /** 建房前就插好的围栏行：身份与能力证据齐全，还没有终局。 */
    static BattleCompletionRow fence(GlobalFormationRow f) {
        return BattleCompletionRow.newBuilder().setBattleId(f.getBattleId()).setPlacementOperationId(f.getOperationId())
                .setTargetInstanceId(f.getInstanceId()).setOutcomeProtocolVersion(1).setPreflightSupportedVersion(1)
                .setPreflightInstanceId(f.getInstanceId()).build();
    }

    private static void shape(String code, GlobalFormationRow f, BattleCompletionRow fence) {
        problem(code, StrandedFormationClass.STRANDED_FORMATION_CLASS_SHAPE_INVALID, f, fence);
    }

    private static void original(String code, GlobalFormationRow f) {
        problem(code, StrandedFormationClass.STRANDED_FORMATION_CLASS_ORIGINAL_MISMATCH, f, fence(f));
    }

    private static void problem(String code, StrandedFormationClass kind, GlobalFormationRow f, BattleCompletionRow fence) {
        StrandedCase seen = StrandedCase.assess(f, fence, NOW);
        assertThat(seen.failedCheck()).isEqualTo(code);
        assertThat(seen.kind()).as(code).isEqualTo(kind);
        assertThat(GlobalMatchStore.adjudicable(f, fence)).as("人工碰得到的局，自动路径一定不认：%s", code).isFalse();
    }

    private static String refusal(GlobalFormationRow f, BattleCompletionRow fence, long nowMs) {
        return StrandedCase.assess(f, fence, nowMs).refusal();
    }

    @Test
    void 三份原件都对得上的归自动恢复_过了多久人工都不碰() {
        GlobalFormationRow f = formation(7, 1, 2, DEADLINE);
        for (int state = 2; state <= 4; state++) {
            GlobalFormationRow inFlight = f.toBuilder().setState(state).build();
            StrandedCase seen = StrandedCase.assess(inFlight, fence(f), NOW + 86_400_000);
            assertThat(seen.kind()).isEqualTo(StrandedFormationClass.STRANDED_FORMATION_CLASS_AUTO);
            assertThat(seen.failedCheck()).isEmpty();
            assertThat(seen.refusal()).isEqualTo("auto_recoverable");
            assertThat(GlobalMatchStore.adjudicable(inFlight, fence(f))).isTrue();
        }
    }

    @Test
    void 围栏行每一项不合格都点得出名字() {
        GlobalFormationRow f = formation(7, 1, 2, DEADLINE);
        BattleCompletionRow fence = fence(f);
        shape("outcome_fence_missing", f, null);
        shape("outcome_protocol", f, fence.toBuilder().setOutcomeProtocolVersion(0).build());
        shape("preflight_version", f, fence.toBuilder().setPreflightSupportedVersion(0).build());
        shape("target_instance_missing", f.toBuilder().setInstanceId("").build(), fence);
        shape("operation_missing", f.toBuilder().setOperationId("").build(), fence);
        shape("outcome_fence_mismatch", f, fence.toBuilder().setPlacementOperationId("operation-other").build());
        shape("outcome_fence_mismatch", f, fence.toBuilder().setTargetInstanceId("instance-b").build());
        shape("preflight_instance_mismatch", f, fence.toBuilder().setPreflightInstanceId("instance-b").build());
        shape("adopted_legacy", f, fence.toBuilder().setAdoptedOutcomeObserved(true).build());
    }

    @Test
    void 建房原件每一项对不上都点得出名字() {
        GlobalFormationRow f = formation(7, 1, 2, DEADLINE);
        original("create_undecodable", f.toBuilder().setCreateRequest(ByteString.copyFrom(new byte[] {(byte) 0xff})).build());
        original("create_protocol", edited(f, create -> create.setOutcomeProtocolVersion(0)));
        original("mode_unsupported", f.toBuilder().setMode(MatchMode.MATCH_MODE_3V3_VALUE).build());
        original("battle_id_mismatch", edited(f, create -> create.setBattleId(8)));
        original("operation_mismatch", edited(f, create -> create.setPlacementOperationId("operation-other")));
        original("target_instance_mismatch", edited(f, create -> create.setTargetInstanceId("instance-b")));
        original("config_mismatch", edited(f, create -> create.setBattleConfigId(9)));
        original("mode_mismatch", edited(f, create -> create.setMatchMode(MatchMode.MATCH_MODE_5V5_VALUE)));
        original("region_mismatch", edited(f, create -> create.setRequiredPhysicalRegion(2)));
        original("deadline_missing", edited(f, create -> create.setDeadlineMs(0)));
        original("deadline_mismatch", edited(f, create -> create.setDeadlineMs(DEADLINE - 1)));
        original("created_before_formation", edited(f, create -> create.setCreatedAtMs(f.getCreatedMs() - 1)));
        original("created_after_deadline", edited(f, create -> create.setCreatedAtMs(DEADLINE)));
        original("activity_mismatch", edited(f, create -> create.setActivityContext(BattleActivityContext.newBuilder().setGuildId(5))));
        original("players_count_mismatch", edited(f, create -> create.removePlayers(1)));
        original("roster_mismatch", edited(f, create -> create.getPlayersBuilder(1).setPlayerId(3)));
        original("team_mismatch", edited(f, create -> create.getPlayersBuilder(1).setTeamIndex(0)));
    }

    @Test
    void 拒绝原因只报先碰到的那一条() {
        GlobalFormationRow f = edited(formation(7, 1, 2, DEADLINE), create -> create.setBattleConfigId(9));
        BattleCompletionRow fence = fence(f);
        assertThat(refusal(f, fence, NOW)).as("截止加宽限刚满，可以处置").isEmpty();
        assertThat(refusal(f, fence, NOW - 1)).isEqualTo("deadline_not_due");

        assertThat(refusal(f.toBuilder().setState(1).build(), fence, NOW)).isEqualTo("not_started");
        assertThat(refusal(f.toBuilder().setState(5).build(), fence, NOW)).isEqualTo("state_released");
        assertThat(refusal(f.toBuilder().setState(0).build(), fence, NOW)).isEqualTo("state_invalid");
        assertThat(refusal(f.toBuilder().setState(6).build(), fence, NOW)).isEqualTo("state_invalid");
        assertThat(refusal(f.toBuilder().clearCreateRequest().build(), fence, NOW)).isEqualTo("create_missing");
        assertThat(refusal(edited(f, create -> create.setDeadlineMs(0)).toBuilder().setDeadlineMs(0).build(), fence, NOW)).isEqualTo("deadline_missing");

        BattleCompletionRow aborted = fence.toBuilder().setTerminalDecision(2).build();
        assertThat(StrandedCase.assess(f, aborted, NOW).resolved()).isTrue();
        assertThat(refusal(f, aborted, NOW)).isEqualTo("resolved");
        assertThat(refusal(f, aborted.toBuilder().setPlacementOperationId("operation-other").build(), NOW)).as("不是这一局的终局").isEqualTo("has_terminal_row");
        assertThat(refusal(f, fence.toBuilder().setOriginal(ByteString.copyFromUtf8("archived")).build(), NOW)).as("只有归档").isEqualTo("has_terminal_row");
    }

    @Test
    void 截止取三个里最晚的一个() {
        GlobalFormationRow f = formation(7, 1, 2, DEADLINE);
        GlobalFormationRow admitted = edited(f, create -> create.setBattleConfigId(9).setAdmitBeforeMs(DEADLINE + 1));
        assertThat(StrandedCase.assess(admitted, fence(f), NOW).effectiveDeadlineMs()).isEqualTo(DEADLINE + 1);
        assertThat(refusal(admitted, fence(f), NOW)).as("准入期限没过，执行端还可能接这份请求").isEqualTo("deadline_not_due");
        assertThat(refusal(admitted, fence(f), NOW + 1)).isEmpty();
        assertThat(refusal(edited(f, create -> create.setDeadlineMs(DEADLINE + 1)), fence(f), NOW)).as("原件里的截止更晚，房间按它结束").isEqualTo("deadline_not_due");
    }

    /** 到期恢复每分钟把对不上原件的局推后一次：只看排期的话，人工处置几乎永远等不到它「到期」。 */
    @Test
    void 截止后一个租期内排期在将来算有人在推进_过了就只是巡检推后() {
        GlobalFormationRow f = edited(formation(7, 1, 2, DEADLINE), create -> create.setBattleConfigId(9));
        assertThat(refusal(f.toBuilder().setRetryMs(NOW + 1).build(), fence(f), NOW)).isEqualTo("work_lease_active");
        assertThat(refusal(f.toBuilder().setRetryMs(NOW).build(), fence(f), NOW)).isEmpty();
        long leaseEnd = DEADLINE + GlobalMatchStore.WORK_LEASE_MS;
        assertThat(refusal(f.toBuilder().setRetryMs(leaseEnd + 60_000).build(), fence(f), leaseEnd - 1)).isEqualTo("work_lease_active");
        assertThat(refusal(f.toBuilder().setRetryMs(leaseEnd + 60_000).build(), fence(f), leaseEnd)).isEmpty();
    }

    @Test
    void 摘要不随排期变_成局行和围栏行任一处变了就变() {
        GlobalFormationRow f = formation(7, 1, 2, DEADLINE);
        String digest = StrandedCase.assess(f, fence(f), NOW).digest();
        assertThat(StrandedCase.assess(f.toBuilder().setRetryMs(NOW + 60_000).build(), fence(f), NOW).digest()).isEqualTo(digest);
        assertThat(StrandedCase.assess(f.toBuilder().setState(4).build(), fence(f), NOW).digest()).isNotEqualTo(digest);
        assertThat(StrandedCase.assess(edited(f, create -> create.setBattleConfigId(9)), fence(f), NOW).digest()).isNotEqualTo(digest);
        assertThat(StrandedCase.assess(f, fence(f).toBuilder().setAdoptedOutcomeObserved(true).build(), NOW).digest())
                .as("核对之后才到的采用回执").isNotEqualTo(digest);
        assertThat(StrandedCase.assess(f, null, NOW).digest()).isNotEqualTo(digest);
    }
}
