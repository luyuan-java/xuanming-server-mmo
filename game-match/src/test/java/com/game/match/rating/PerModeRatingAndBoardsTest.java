package com.game.match.rating;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.match.global.GlobalRankProperties;
import com.game.match.global.RatingRankOutbox;
import com.game.match.global.pb.GlobalRankOutboxRow;
import com.game.match.metrics.MatchMetrics;
import com.game.match.metrics.MetricLabels;
import com.game.match.ranked.RankedStore;
import com.game.match.ranked.RankedTables;
import com.game.match.support.MatchModes;
import com.game.pbmysql.PbMysql;
import com.game.proto.BattleParticipationFact;
import com.game.proto.BattlePetSettlementData;
import com.game.proto.BattleSettlementData;
import com.game.proto.RankedMatchContext;
import com.game.proto.TipInfoMessage;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.game.proto.contracts.kafka.BattleResultTeam;
import com.game.proto.eBattleOutcome;
import com.game.proto.rank.RankBoardType;
import com.game.proto.rank.RankAdminResponse;
import com.game.proto.rank.SubmitRankScoresRequest;
import com.game.table.ConfigTables;
import com.game.table.RankErrorTip;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 评分按模式分开、榜按模式（RankBoardType 1/2/3）、投榜按来源片、版本号与达成时刻、论剑停源、已注销的人不入账、回合打满判平。 */
class PerModeRatingAndBoardsTest {

    private static final GlobalRankProperties RANK = new GlobalRankProperties("127.0.0.1", 20917, "fixture-only-rank-producer-key-0000");
    private static final PbMysql OUTBOX = new PbMysql();

    static {
        OUTBOX.register(GlobalRankOutboxRow.getDefaultInstance());
    }

    private final RatingTestDatabase db = RatingTestDatabase.h2();
    private final AtomicLong now = new AtomicLong(1_730_000_000_000L);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final MatchMetrics metrics = new MatchMetrics(meters, new MetricLabels(id -> false));
    private final RankedStore ranked = new RankedStore(db.dataSource, RankedTables.from(ConfigTables.load(Path.of("../config-data/tables"))), now::get);
    private final RatingRankOutbox outbox = new RatingRankOutbox(db.dataSource, RANK).withMetrics(metrics).withRankedStore(ranked);
    private final RatingStore store = new RatingStore(RatingStore.connections(db.dataSource), id -> 30, metrics, now::get)
            .withCommitHook(outbox).withRankedStore(ranked);

    @AfterEach
    void close() {
        outbox.close();
        meters.close();
        db.close();
    }

    /** 一局投出去的那一批：来源片号是对局号模 64，游标在片内从 1 起。 */
    private SubmitRankScoresRequest batch(long epoch, long battleId, long cursor) throws Exception {
        try (Connection c = db.dataSource.getConnection()) {
            GlobalRankOutboxRow row = OUTBOX.findOneByPk(c, GlobalRankOutboxRow.newBuilder()
                    .setSourceEpoch(epoch).setShard((int) (battleId % 64)).setSourceCursor(cursor).build()).orElseThrow();
            assertThat(row.getRequestId()).isEqualTo(battleId);
            SubmitRankScoresRequest request = SubmitRankScoresRequest.parseFrom(row.getEntries());
            assertThat(request.getSourceShard()).isEqualTo((int) (battleId % 64));
            assertThat(request.getSourceCursor()).isEqualTo(cursor);
            return request;
        }
    }

    private long number(String sql, Object... args) {
        return db.query(sql, rs -> {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        }, args);
    }

    private static BattleResultEvent ranked(long battleId, eBattleOutcome outcome, long pA, long pB) {
        return battle(battleId, MatchModes.PVP_TEAM, outcome, pA, pB).toBuilder().setTotalRounds(4)
                .addParticipationFacts(BattleParticipationFact.newBuilder().setPlayerId(pA).setEnteredRoom(true).setManualActionAccepted(true))
                .addParticipationFacts(BattleParticipationFact.newBuilder().setPlayerId(pB).setEnteredRoom(true).setManualActionAccepted(true))
                .setRankedContext(RankedMatchContext.newBuilder().setSeasonId(1).setTeamSize(1)).build();
    }

    @Test
    void 评分与榜源按模式隔离_带scoreVersion_不计分模式拒绝() throws Exception {
        assertThat(RatingRankOutbox.boardTypeForMode(MatchModes.ONE_V_ONE))
                .isEqualTo(RankBoardType.RANK_BOARD_TYPE_MATCH_1V1_VALUE);
        assertThat(RatingRankOutbox.boardTypeForMode(MatchModes.FIVE_V_FIVE))
                .isEqualTo(RankBoardType.RANK_BOARD_TYPE_MATCH_5V5_VALUE);
        assertThat(RatingRankOutbox.boardTypeForMode(MatchModes.PVP_TEAM))
                .isEqualTo(RankBoardType.RANK_BOARD_TYPE_MATCH_PVP_TEAM_VALUE);
        assertThatThrownBy(() -> RatingRankOutbox.boardTypeForMode(MatchModes.PVE_TEAM))
                .isInstanceOf(IllegalArgumentException.class);
        // 不计分模式读分直接拒绝
        assertThatThrownBy(() -> store.find(MatchModes.PVE_TEAM, List.of(1L)))
                .isInstanceOf(IllegalArgumentException.class);

        // 同一名玩家 1001 分别打 1V1 胜、5V5 负、PVP_TEAM 胜 -> 三条轨道完全独立
        store.apply(battle(5001L, MatchModes.ONE_V_ONE, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1001L, 1002L));
        store.apply(battle(5002L, MatchModes.FIVE_V_FIVE, eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN, 1001L, 1002L));
        store.apply(battle(5003L, MatchModes.PVP_TEAM, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1001L, 1002L));
        store.apply(battle(5004L, MatchModes.ONE_V_ONE, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1001L, 1002L));

        assertThat(store.findOrFresh(MatchModes.ONE_V_ONE, 1001L).games()).isEqualTo(2L);
        assertThat(store.findOrFresh(MatchModes.ONE_V_ONE, 1001L).ratingCenti()).isGreaterThan(151_600L);
        assertThat(store.findOrFresh(MatchModes.FIVE_V_FIVE, 1001L).games()).isEqualTo(1L);
        assertThat(store.findOrFresh(MatchModes.FIVE_V_FIVE, 1001L).ratingCenti()).isEqualTo(148_400L);
        assertThat(store.findOrFresh(MatchModes.PVP_TEAM, 1001L).games()).isEqualTo(1L);
        assertThat(store.findOrFresh(MatchModes.PVP_TEAM, 1001L).ratingCenti()).isEqualTo(151_600L);

        // 版本号是本人本模式打到第几局，不是批次号：1V1 第二局落在另一片，游标从 1 起，版本是 2
        assertThat(batch(1L, 5004L, 1L).getEntriesList()).hasSize(2).allSatisfy(e -> assertThat(e.getScoreVersion()).isEqualTo(2L));
        assertThat(batch(2L, 5002L, 1L).getEntriesList()).hasSize(2).allSatisfy(e -> assertThat(e.getScoreVersion()).isEqualTo(1L));
        // 同一片的第二局接着数
        store.apply(battle(5004L + 64, MatchModes.ONE_V_ONE, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1001L, 1002L));
        assertThat(batch(1L, 5004L + 64, 2L).getEntriesList()).allSatisfy(e -> assertThat(e.getScoreVersion()).isEqualTo(3L));
    }

    @Test
    void 分没变的一局不动达成时刻_榜上同分先到的在前() throws Exception {
        long first = now.get();
        store.apply(battle(5101L, MatchModes.ONE_V_ONE, eBattleOutcome.BATTLE_OUTCOME_DRAW, 1001L, 1002L));
        now.addAndGet(60_000L);
        store.apply(battle(5102L, MatchModes.ONE_V_ONE, eBattleOutcome.BATTLE_OUTCOME_DRAW, 1001L, 1002L));
        assertThat(batch(1L, 5102L, 1L).getEntriesList()).hasSize(2).allSatisfy(e -> {
            assertThat(e.getAchievedMs()).isEqualTo(first);
            assertThat(e.getScoreVersion()).isEqualTo(2L);
        });
        now.addAndGet(60_000L);
        store.apply(battle(5103L, MatchModes.ONE_V_ONE, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1001L, 1002L));
        assertThat(batch(1L, 5103L, 1L).getEntriesList()).allSatisfy(e -> assertThat(e.getAchievedMs()).isEqualTo(now.get()));
    }

    @Test
    void 论剑停源_每一片都停_回各片批次之和_以后的局照常计分只是不上榜() throws Exception {
        ranked.ensureActiveSeason();
        for (long battleId : List.of(6401L, 6465L, 6402L)) {
            store.apply(ranked(battleId, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1001L, 1002L));
        }
        assertThat(outbox.stopRankedSeasonSource(1)).isEqualTo(3L);
        assertThat(number("SELECT COUNT(*) FROM match_global_rank_source WHERE source_epoch=10001 AND stopped=1")).isEqualTo(64L);
        assertThat(outbox.rankedSeasonDrained(1)).isFalse();
        db.update("UPDATE match_global_rank_source SET committed_cursor=produced_cursor");
        assertThat(outbox.rankedSeasonDrained(1)).isTrue();

        // 6403 所在的那一片停源以前一局都没有
        assertThat(store.apply(ranked(6403L, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1001L, 1002L)).outcome()).isEqualTo(RatingStore.Outcome.APPLIED);
        assertThat(store.findOrFresh(MatchModes.PVP_TEAM, 1001L).games()).isEqualTo(4L);
        assertThat(db.count("match_global_rank_outbox")).isEqualTo(3L);
        assertThat(meters.get("game.match.rating.unpublished").tag("mode", "MATCH_MODE_PVP_TEAM").counter().count()).isEqualTo(1.0);
        assertThat(outbox.stopRankedSeasonSource(1)).as("重复停源不改批次之和").isEqualTo(3L);

        // 只停这一季，别的榜照投
        store.apply(battle(6404L, MatchModes.ONE_V_ONE, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1001L, 1002L));
        assertThat(batch(1L, 6404L, 1L).getEntriesCount()).isEqualTo(2);
    }

    @Test
    void 已经注销的人不再入账_对手照常加减分_对手的宿敌行也不留他的名字() throws Exception {
        ranked.ensureActiveSeason();
        db.update("INSERT INTO player(player_id,name) VALUES(?,?)", 1001L, "甲"); // 1002 没有角色行：结算到达之前已经注销
        store.withRoleLock(RatingStore::lockRoles);
        BattleResultEvent event = ranked(6500L, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1001L, 1002L).toBuilder()
                .addSettlements(BattleSettlementData.newBuilder().setPlayerId(1001L).setPlayerTeamIndex(0).setParticipated(true)
                        .setManualActionRounds(4).setEffectiveCombatContribution(true).setPlayerDisplayName("甲"))
                .addSettlements(BattleSettlementData.newBuilder().setPlayerId(1002L).setPlayerTeamIndex(1).setParticipated(true)
                        .setManualActionRounds(4).setEffectiveCombatContribution(true).setPlayerDisplayName("乙"))
                .build();
        assertThat(store.apply(event).outcome()).isEqualTo(RatingStore.Outcome.APPLIED);

        assertThat(store.findOrFresh(MatchModes.PVP_TEAM, 1001L).ratingCenti()).as("对手按缺省分算").isEqualTo(151_600L);
        for (String table : List.of("match_rating", "match_ranked_player_season", "match_ranked_battle", "match_ranked_rivalry")) {
            assertThat(number("SELECT COUNT(*) FROM " + table + " WHERE player_id=1002")).as(table).isZero();
            assertThat(number("SELECT COUNT(*) FROM " + table + " WHERE player_id=1001")).as(table).isEqualTo(1L);
        }
        assertThat(number("SELECT COUNT(*) FROM match_ranked_rivalry WHERE opponent_id=1002 AND opponent_name=''")).isEqualTo(1L);
        assertThat(batch(10_001L, 6500L, 1L).getEntriesList()).singleElement().satisfies(e -> assertThat(e.getEntityId()).isEqualTo(1001L));
    }

    @Test
    void 注销摘榜_有批次没投就等榜开出来_封了的榜算办完() throws Exception {
        db.update("INSERT INTO match_rank_removal(player_id,source_epoch,created_ms) VALUES(1001,1,1),(1001,2,2)");
        db.update("INSERT INTO match_global_rank_source(source_epoch,shard,produced_cursor) VALUES(1,5,1)");
        // 1v1 的榜还没开：现在算办完，迟到的批次会把他再投上去；5v5 一局都没有，榜上不会有他
        assertThat(outbox.publishPendingRankRemovals(request -> {
            throw new AssertionError("no board to remove him from yet");
        })).isEqualTo(1);
        assertThat(number("SELECT source_epoch FROM match_rank_removal")).isEqualTo(1L);

        db.update("UPDATE match_global_rank_source SET board_id=777");
        assertThat(outbox.publishPendingRankRemovals(request -> RankAdminResponse.newBuilder()
                .setErrorMessage(TipInfoMessage.newBuilder().setId(RankErrorTip.rank_error.kRankGenerationClosed_VALUE)).build())).isEqualTo(1);
        assertThat(db.count("match_rank_removal")).isZero();
    }

    @Test
    void 不计分的论剑局也了结_换季不会一直等它() throws Exception {
        ranked.ensureActiveSeason();
        db.update("INSERT INTO match_ranked_unsettled(battle_id,season_id,featured_builds) VALUES(6600,1,?)", (Object) new byte[0]);
        assertThat(store.apply(ranked(6600L, eBattleOutcome.BATTLE_OUTCOME_VOID, 1001L, 1002L)).outcome()).isEqualTo(RatingStore.Outcome.IGNORED);
        assertThat(db.count("match_ranked_unsettled")).isZero();
    }

    @Test
    void 回合打满判平_有个人原件时SIDE_A_WIN不改平_SIDE_B_WIN看0队存活玩家或宝宝() {
        // 1. SIDE_A_WIN 带完整 v1 个人原件即使 total_rounds 很高也必为真胜（不改平）
        BattleResultEvent aWin = battle(6001L, MatchModes.ONE_V_ONE, eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN, 1L, 2L)
                .toBuilder().setSettlementFormatVersion(1).setTotalRounds(99)
                .addSettlements(BattleSettlementData.newBuilder().setPlayerId(1L).setPlayerTeamIndex(0).setIsDead(false))
                .addSettlements(BattleSettlementData.newBuilder().setPlayerId(2L).setPlayerTeamIndex(1).setIsDead(true))
                .build();
        EloRules.Verdict.Scored vA = (EloRules.Verdict.Scored) EloRules.judge(aWin, id -> 30);
        assertThat(vA.scoreA()).isEqualTo(1.0);
        assertThat(vA.roundCapDraw()).isFalse();

        // 2. SIDE_B_WIN 但 0 队玩家仍存活未逃跑 -> 打满改判平局
        BattleResultEvent bWinAlive = battle(6002L, MatchModes.ONE_V_ONE, eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN, 1L, 2L)
                .toBuilder().setSettlementFormatVersion(1).setTotalRounds(10)
                .addSettlements(BattleSettlementData.newBuilder().setPlayerId(1L).setPlayerTeamIndex(0).setIsDead(false).setFled(false))
                .addSettlements(BattleSettlementData.newBuilder().setPlayerId(2L).setPlayerTeamIndex(1).setIsDead(false))
                .build();
        EloRules.Verdict.Scored vCapPlayer = (EloRules.Verdict.Scored) EloRules.judge(bWinAlive, id -> 30);
        assertThat(vCapPlayer.scoreA()).isEqualTo(0.5);
        assertThat(vCapPlayer.roundCapDraw()).isTrue();

        // 3. SIDE_B_WIN 且 0 队玩家已阵亡但宝宝未阵亡 -> 仍有可行动单位 -> 打满改判平局
        BattleResultEvent bWinPetAlive = battle(6003L, MatchModes.ONE_V_ONE, eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN, 1L, 2L)
                .toBuilder().setSettlementFormatVersion(1).setTotalRounds(10)
                .addSettlements(BattleSettlementData.newBuilder().setPlayerId(1L).setPlayerTeamIndex(0).setIsDead(true)
                        .addPets(BattlePetSettlementData.newBuilder().setPetId(77L).setIsDead(false)))
                .addSettlements(BattleSettlementData.newBuilder().setPlayerId(2L).setPlayerTeamIndex(1).setIsDead(false))
                .build();
        EloRules.Verdict.Scored vCapPet = (EloRules.Verdict.Scored) EloRules.judge(bWinPetAlive, id -> 30);
        assertThat(vCapPet.scoreA()).isEqualTo(0.5);
        assertThat(vCapPet.roundCapDraw()).isTrue();

        // 4. SIDE_B_WIN 且 0 队玩家阵亡/逃跑且宝宝全阵亡 -> 真输
        BattleResultEvent bWinRealLoss = battle(6004L, MatchModes.ONE_V_ONE, eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN, 1L, 2L)
                .toBuilder().setSettlementFormatVersion(1).setTotalRounds(50)
                .addSettlements(BattleSettlementData.newBuilder().setPlayerId(1L).setPlayerTeamIndex(0).setIsDead(true)
                        .addPets(BattlePetSettlementData.newBuilder().setPetId(77L).setIsDead(true)))
                .addSettlements(BattleSettlementData.newBuilder().setPlayerId(2L).setPlayerTeamIndex(1).setIsDead(false))
                .build();
        EloRules.Verdict.Scored vRealLoss = (EloRules.Verdict.Scored) EloRules.judge(bWinRealLoss, id -> 30);
        assertThat(vRealLoss.scoreA()).isEqualTo(0.0);
        assertThat(vRealLoss.roundCapDraw()).isFalse();
    }

    private static BattleResultEvent battle(long id, int mode, eBattleOutcome outcome, long pA, long pB) {
        return BattleResultEvent.newBuilder()
                .setBattleId(id).setMatchMode(mode).setOutcome(outcome)
                .addTeams(BattleResultTeam.newBuilder().setTeamIndex(0).addPlayerIds(pA))
                .addTeams(BattleResultTeam.newBuilder().setTeamIndex(1).addPlayerIds(pB))
                .build();
    }
}
