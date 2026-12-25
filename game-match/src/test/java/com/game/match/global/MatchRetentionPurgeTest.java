package com.game.match.global;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.workshard.WorkShard;
import com.game.match.completion.pb.BattleCompletionRow;
import com.game.match.global.pb.GlobalDirectIntentRow;
import com.game.match.global.pb.GlobalFormationRow;
import com.game.match.global.pb.GlobalJoinIntentRow;
import com.game.match.metrics.MatchMetrics;
import com.game.match.metrics.MetricLabels;
import com.game.match.rating.RatingTestDatabase;
import com.game.pbmysql.PbMysql;
import com.game.proto.BattleSettlementData;
import com.game.proto.BattleTrialJournalFacts;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.game.proto.eBattleOutcome;
import com.game.proto.match.MatchMode;
import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 请求回执与终局原件的 30 天清理。 */
class MatchRetentionPurgeTest {

    private static final long NOW = System.currentTimeMillis();
    private static final long EXPIRED = NOW - MatchRetentionPurge.RETENTION.toMillis() - 7_200_000L;
    private static final long FRESH = NOW - MatchRetentionPurge.RETENTION.toMillis() + 7_200_000L;
    private static final ByteString DIGEST = ByteString.copyFromUtf8("digest");

    private final RatingTestDatabase db = RatingTestDatabase.h2();
    private final PbMysql tables = GlobalMatchStore.registry();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final MatchRetentionPurge purge = new MatchRetentionPurge(db.dataSource, new WorkShard.Membership(), new MatchMetrics(meters, new MetricLabels(id -> false)));

    @AfterEach
    void 关闭() {
        purge.close();
        db.close();
    }

    @Test
    void 办完满30天的请求回执才删_没办完的与别的业务持有的多久都留() throws Exception {
        insert(join(1, EXPIRED).setAdmissionPrepared(true).setAdmissionCompleted(true).build(), join(2, EXPIRED).setCancelled(true).build(),
                join(3, EXPIRED).setAdmissionPrepared(true).build(), join(4, FRESH).setAdmissionCompleted(true).build(),
                join(5, 0).setAdmissionCompleted(true).build(),
                direct(DirectIntentKinds.TACTICAL_PUZZLE, 1).setBattleId(9).build(), direct(DirectIntentKinds.TACTICAL_PUZZLE, 2).setCancelled(true).build(),
                direct(DirectIntentKinds.TACTICAL_PUZZLE, 3).setAdmissionPrepared(true).build(),
                direct(DirectIntentKinds.PLAYER_LAUNCH, 1).setBattleId(9).build(), direct(DirectIntentKinds.TOURNAMENT, 1).setBattleId(9).build());

        purge.round();

        assertThat(numbers("SELECT request_low FROM match_global_join_intent ORDER BY request_low")).containsExactly(3L, 4L, 5L);
        assertThat(numbers("SELECT kind*10+request_low FROM match_global_direct_intent ORDER BY 1")).containsExactly(11L, 41L, 83L);
    }

    @Test
    void 落定满30天清空两份原件_行与摘要留着_能签约战帖的整份留下() throws Exception {
        insert(formation(1), completion(1, 1, true, EXPIRED, result(false)), formation(2), completion(2, 1, false, EXPIRED, result(false)),
                formation(3), completion(3, 1, true, FRESH, result(false)), formation(4), completion(4, 1, true, EXPIRED, result(true)),
                formation(5), completion(5, 2, true, EXPIRED, ByteString.EMPTY));

        purge.round();

        assertThat(numbers("SELECT battle_id FROM match_global_formation WHERE OCTET_LENGTH(create_request)=0 ORDER BY battle_id"))
                .as("没投出去的、没到期的、能签帖的都留着").containsExactly(1L, 5L);
        assertThat(numbers("SELECT battle_id FROM match_battle_completion WHERE OCTET_LENGTH(original)=0 ORDER BY battle_id")).containsExactly(1L, 5L);
        assertThat(numbers("SELECT battle_id FROM match_battle_completion WHERE retry_ms=0 ORDER BY battle_id")).as("处置过的不再扫到").containsExactly(1L, 4L, 5L);
        assertThat(numbers("SELECT COUNT(*) FROM match_battle_completion WHERE OCTET_LENGTH(original_digest)=6")).containsExactly(5L);
        assertThat(overdueSeconds()).isZero();
        assertThat(failures()).isZero();
    }

    @Test
    void 结果原件坏了一页都不动_计失败并报超期多久() throws Exception {
        insert(formation(1), completion(1, 1, true, EXPIRED, result(false)),
                formation(2), completion(2, 1, true, EXPIRED + 1, ByteString.copyFrom(new byte[] {(byte) 0xFF})));

        purge.round();

        assertThat(numbers("SELECT COUNT(*) FROM match_battle_completion WHERE retry_ms>0 AND OCTET_LENGTH(original)>0")).containsExactly(2L);
        assertThat(numbers("SELECT COUNT(*) FROM match_global_formation WHERE OCTET_LENGTH(create_request)>0")).containsExactly(2L);
        assertThat(failures()).isEqualTo(1);
        assertThat(overdueSeconds()).isBetween(7_190.0, 7_400.0);
    }

    private double failures() {
        return meters.get("game.match.retention.purge.failures").tag("kind", "completion_payload").counter().count();
    }

    private double overdueSeconds() {
        return meters.get("game.match.retention.overdue.age").tag("kind", "completion_payload").gauge().value();
    }

    private static GlobalJoinIntentRow.Builder join(long request, long createdMs) {
        return GlobalJoinIntentRow.newBuilder().setPlayerId(7).setRequestLow(request).setCreatedMs(createdMs);
    }

    private static GlobalDirectIntentRow.Builder direct(int kind, long request) {
        return GlobalDirectIntentRow.newBuilder().setKind(kind).setOwnerId(7).setRequestLow(request).setCreatedMs(EXPIRED);
    }

    private static GlobalFormationRow formation(long battle) {
        return GlobalFormationRow.newBuilder().setBattleId(battle).setState(battle == 5 ? 5 : 4).setCreateRequest(ByteString.copyFromUtf8("create")).build();
    }

    private static BattleCompletionRow completion(long battle, int decision, boolean published, long settledMs, ByteString original) {
        return BattleCompletionRow.newBuilder().setBattleId(battle).setTerminalDecision(decision).setResultPublished(published)
                .setRetryMs(settledMs).setOriginal(original).setOriginalDigest(DIGEST).build();
    }

    private static ByteString result(boolean trialWin) {
        BattleSettlementData.Builder member = BattleSettlementData.newBuilder().setPlayerId(7);
        if (trialWin) {
            member.setTrialFacts(BattleTrialJournalFacts.newBuilder().setJournalEntryId(3));
        }
        return BattleResultEvent.newBuilder().setMatchMode(MatchMode.MATCH_MODE_PVE_SOLO_VALUE).setTotalRounds(4)
                .setOutcome(eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN).addSettlements(member).build().toByteString();
    }

    private void insert(Message... rows) throws SQLException {
        try (Connection c = RatingTestDatabase.h2SchemaDataSource(db.dataSource).getConnection()) {
            for (Message row : rows) {
                tables.insert(c, row);
            }
        }
    }

    private List<Long> numbers(String sql) {
        return db.query(sql, rs -> {
            List<Long> out = new ArrayList<>();
            while (rs.next()) {
                out.add(rs.getLong(1));
            }
            return out;
        });
    }
}
