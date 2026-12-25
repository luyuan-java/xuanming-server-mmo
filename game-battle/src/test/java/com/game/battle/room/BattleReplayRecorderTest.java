package com.game.battle.room;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.proto.BaseAttributesComp;
import com.game.proto.BattleActorBuildSummary;
import com.game.proto.BattleActorState;
import com.game.proto.BattleItemEntry;
import com.game.proto.BattleReplay;
import com.game.proto.BattleReplayEnvelope;
import com.game.proto.BattleStateS2C;
import com.game.proto.CreateBattleRequest;
import com.game.proto.TurnResultS2C;
import com.game.proto.eBattleEventType;
import com.game.proto.eBattleOutcome;
import com.game.proto.eBattleReplayCodec;
import com.game.proto.eBattleReplayEndReason;
import com.google.protobuf.CodedOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** {@link BattleReplayRecorder} 往返、跨语言确定性字节对齐、截断、判平与超限丢弃。 */
class BattleReplayRecorderTest {

    private static CreateBattleRequest sampleRequest() {
        return CreateBattleRequest.newBuilder()
                .setBattleId(9001L)
                .setMatchMode(3)
                .setBattleConfigId(17)
                .setCreatedAtMs(1_700_000_000_000L)
                .setRecordReplay(true)
                .build();
    }

    private static BattleStateS2C sampleState(int roundIndex) {
        return BattleStateS2C.newBuilder()
                .setBattleId(9001L)
                .setRoundIndex(roundIndex)
                .setRoundEndStartMs(1_700_000_000_500L)
                .setActionWindowStartMs(1_700_000_003_000L)
                .setActionDeadlineMs(1_700_000_006_000L)
                .setServerTimeMs(1_700_000_000_001L)
                .addPendingActorIds(11L)
                .addActors(BattleActorState.newBuilder()
                        .setActorId(11L)
                        .setName("甲")
                        .setTeamIndex(0)
                        .setMaxHealth(1000)
                        .setAttributes(BaseAttributesComp.newBuilder().setHealth(1000 - roundIndex * 10)))
                .addActors(BattleActorState.newBuilder()
                        .setActorId(22L)
                        .setName("乙")
                        .setTeamIndex(1)
                        .setMaxHealth(1000)
                        .setAttributes(BaseAttributesComp.newBuilder().setHealth(1000 - roundIndex * 10)))
                .build();
    }

    /** 只在实时对局里有意义的字段（四个时刻与待出手名单）不进录像。 */
    private static void assertLiveFieldsStripped(BattleStateS2C state) {
        assertThat(state.getRoundEndStartMs()).isZero();
        assertThat(state.getActionWindowStartMs()).isZero();
        assertThat(state.getActionDeadlineMs()).isZero();
        assertThat(state.getServerTimeMs()).isZero();
        assertThat(state.getPendingActorIdsList()).isEmpty();
    }

    private static TurnResultS2C sampleRound(int roundIndex) {
        TurnResultS2C.Builder builder = TurnResultS2C.newBuilder()
                .setBattleId(9001L)
                .setRoundIndex(roundIndex)
                .addActionOrder(11L)
                .addActionOrder(22L)
                .setState(sampleState(roundIndex));
        builder.addEventsBuilder()
                .setEventType(eBattleEventType.forNumber(3))
                .setSourceId(11L)
                .setTargetId(22L)
                .setValue(10)
                .setTargetHealthAfter(1000 - roundIndex * 10);
        return builder.build();
    }

    @Test
    void 录制与解压往返_剥离私有与实时字段_且与CPP和Python确定性字节同源() throws Exception {
        BattleStateS2C.Builder pollutedStart = sampleState(1).toBuilder()
                .addSelfItems(BattleItemEntry.newBuilder().setItemTableId(13).setCount(1));
        pollutedStart.getActorsBuilder(0).getCombatBuilder().setPhysicalCritRate(10);
        pollutedStart.getActorsBuilder(0).putSkillCooldownRounds(15, 2);

        BattleReplayRecorder recorder = new BattleReplayRecorder(
                sampleRequest(), "fingerprint-v1", List.of(), BattleViews.forObserver(pollutedStart.build()));
        TurnResultS2C r1 = sampleRound(1);
        TurnResultS2C r2 = sampleRound(2);
        recorder.addRound(r1, BattleViews.forObserver(r1.getState()));
        recorder.addRound(r2, BattleViews.forObserver(r2.getState()));

        Optional<BattleReplayEnvelope> frozen = recorder.freeze(
                eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 2, 1_700_000_012_000L);
        assertThat(frozen).isPresent();
        BattleReplayEnvelope env = frozen.orElseThrow();
        assertThat(env.getFormatVersion()).isEqualTo(BattleReplayRecorder.FORMAT_VERSION);
        assertThat(env.getCodec()).isEqualTo(eBattleReplayCodec.BATTLE_REPLAY_CODEC_GZIP);
        assertThat(env.getPayload().size()).isPositive().isLessThanOrEqualTo(BattleReplayRecorder.MAX_PAYLOAD_BYTES);

        BattleReplay replay = RoomHarness.decodeReplay(env);
        assertThat(replay.getBattleId()).isEqualTo(9001L);
        assertThat(replay.getEndReason()).isEqualTo(eBattleReplayEndReason.BATTLE_REPLAY_END_FINISHED);
        assertThat(replay.hasFinalState()).isFalse();
        assertThat(replay.getRoundsList()).hasSize(2);
        assertThat(replay.getRounds(1).getActionOrderList()).containsExactly(11L, 22L);
        assertLiveFieldsStripped(replay.getStartState());
        assertThat(replay.getStartState().getSelfItemsList()).isEmpty();
        assertThat(replay.getStartState().getActors(0).hasCombat()).isFalse();
        assertThat(replay.getStartState().getActors(0).getSkillCooldownRoundsMap()).isEmpty();
        assertThat(replay.getRoundsList()).allSatisfy(frame -> assertLiveFieldsStripped(frame.getState()));

        byte[] deterministic = new byte[replay.getSerializedSize()];
        CodedOutputStream out = CodedOutputStream.newInstance(deterministic);
        out.useDeterministicSerialization();
        replay.writeTo(out);
        out.checkNoSpaceLeft();
        String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(deterministic));
        assertThat(sha256)
                .as("与 C++ / Python BattleReplayRecorder 相同夹具的未压缩确定性字节 SHA-256 一致")
                .isEqualTo("1674bfae1c65ac49d2c67348a26362225378dce8964ae96bde187a764e453fac");

        assertThat(recorder.freeze(eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 2, 1_700_000_012_000L))
                .as("最多只冻结一次")
                .isEmpty();
    }

    @Test
    void 超过预算触发截断并保留真实total_rounds_强制判平写入final_state() throws Exception {
        BattleReplayRecorder recorder = new BattleReplayRecorder(
                sampleRequest(), "fingerprint-v1", List.of(), BattleViews.forObserver(sampleState(1)), 120);
        TurnResultS2C r1 = sampleRound(1);
        TurnResultS2C r2 = sampleRound(2);
        recorder.addRound(r1, BattleViews.forObserver(r1.getState()));
        recorder.addRound(r2, BattleViews.forObserver(r2.getState()));
        recorder.markDeadlineDraw(BattleViews.forObserver(sampleState(3)));

        BattleReplayEnvelope env = recorder.freeze(
                eBattleOutcome.BATTLE_OUTCOME_DRAW, 2, 1_700_000_300_000L).orElseThrow();
        BattleReplay replay = RoomHarness.decodeReplay(env);
        assertThat(replay.getTruncated()).isTrue();
        assertThat(replay.getTotalRounds()).isEqualTo(2);
        assertThat(replay.getRoundsCount()).isLessThan(2);
        assertThat(replay.getEndReason()).isEqualTo(eBattleReplayEndReason.BATTLE_REPLAY_END_DEADLINE_DRAW);
        assertThat(replay.hasFinalState()).isTrue();
        assertThat(replay.getFinalState().getRoundIndex()).isEqualTo(3);
        assertLiveFieldsStripped(replay.getFinalState());
    }

    @Test
    void 压缩后超过512KiB上限时安全丢弃回放() {
        // 高熵多字节 UTF-8 字符（~840 KiB < 1 MiB 原始上限，gzip 后 > 512 KiB）
        StringBuilder noisy = new StringBuilder(280_000);
        Random rng = new Random(7L);
        for (int i = 0; i < 280_000; i++) {
            noisy.append((char) (0x4E00 + rng.nextInt(0x5000)));
        }
        BattleStateS2C overCompressed = BattleStateS2C.newBuilder()
                .setBattleId(9001L)
                .setRoundIndex(1)
                .addActors(BattleActorState.newBuilder().setActorId(11L).setName(noisy.toString()))
                .build();
        BattleReplayRecorder overRecorder = new BattleReplayRecorder(
                sampleRequest(), "fp", List.of(), BattleViews.forObserver(overCompressed));
        assertThat(overRecorder.freeze(eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 0, 1_700_000_010_000L))
                .as("原始 < 1 MiB 但 gzip > 512 KiB 时应返回 empty 而非抛出异常")
                .isEmpty();
    }

    @Test
    void 配装摘要原样写进战报_并计入录制预算() throws Exception {
        List<BattleActorBuildSummary> builds = List.of(
                BattleActorBuildSummary.newBuilder().setPlayerId(11L).setName("青云剑客").setSeasonSealId(104).build(),
                BattleActorBuildSummary.newBuilder().setPlayerId(22L).setActivePetTableId(18).build());
        BattleReplay full = recordOneRound(builds, BattleReplayRecorder.RECORD_BUDGET_BYTES);
        assertThat(full.getActorBuildsList()).isEqualTo(builds);

        int counted = full.getStartState().getSerializedSize() + full.getRounds(0).getSerializedSize()
                + builds.stream().mapToInt(BattleActorBuildSummary::getSerializedSize).sum();
        assertThat(recordOneRound(builds, counted).getTruncated()).isFalse();
        assertThat(recordOneRound(builds, counted - 1).getTruncated()).isTrue();
    }

    private static BattleReplay recordOneRound(List<BattleActorBuildSummary> builds, int budgetBytes) throws IOException {
        TurnResultS2C round = sampleRound(1);
        BattleReplayRecorder recorder = new BattleReplayRecorder(
                sampleRequest(), "fingerprint-v1", builds, BattleViews.forObserver(sampleState(1)), budgetBytes);
        recorder.addRound(round, BattleViews.forObserver(round.getState()));
        return RoomHarness.decodeReplay(
                recorder.freeze(eBattleOutcome.BATTLE_OUTCOME_DRAW, 1, 1_700_000_010_000L).orElseThrow());
    }
}
