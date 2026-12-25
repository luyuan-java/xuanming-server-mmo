package com.game.match.activity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.match.feature.MatchFeatureTables;
import com.game.match.feature.pb.MatchBattleReportRow;
import com.game.match.feature.pb.MatchBattleScriptLoadoutRow;
import com.game.match.feature.pb.MatchBattleScriptReviewRow;
import com.game.match.feature.pb.MatchBattleScriptRow;
import com.game.match.feature.pb.MatchGrudgeLogRow;
import com.game.match.feature.pb.MatchGrudgeRelationRow;
import com.game.match.feature.pb.MatchPlayerBattleReportRow;
import com.game.match.feature.pb.MatchRankedFeaturedBuildRow;
import com.game.match.feature.pb.MatchRankedPlayerSeasonRow;
import com.game.match.feature.pb.MatchRankedRivalryRow;
import com.game.match.feature.pb.MatchRankedSeasonRow;
import com.game.match.feature.pb.MatchTournamentMemberRow;
import com.game.match.feature.pb.MatchTournamentRewardRow;
import com.game.match.feature.pb.MatchTournamentSeasonRow;
import com.game.match.global.GlobalMatchStore;
import com.game.match.global.GlobalRankProperties;
import com.game.match.global.RatingRankOutbox;
import com.game.match.global.pb.GlobalJoinIntentRow;
import com.game.match.global.pb.GlobalProfileRow;
import com.game.match.global.pb.GlobalRankSourceRow;
import com.game.match.global.pb.GlobalTicketRow;
import com.game.match.global.pb.GlobalWatchHeadRow;
import com.game.match.global.pb.GlobalWatchingRow;
import com.game.match.ranked.RankedStore;
import com.game.match.ranked.RankedTables;
import com.game.match.rating.FaultyDataSource;
import com.game.match.rating.RatingTestDatabase;
import com.game.match.support.PurgeBatch;
import com.game.pbmysql.PbMysql;
import com.game.proto.TipInfoMessage;
import com.game.proto.rank.RankAdminResponse;
import com.game.proto.rank.RemoveRankEntryRequest;
import com.game.table.ConfigTables;
import com.google.protobuf.Message;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 账号注销删角后匹配域的收尾清理：一次一批，只动他一个人的行，共有的原件与审核流水保留。 */
class MatchRolePurgeH2Test {

    private static final PbMysql GLOBAL = GlobalMatchStore.registry();
    private static final PbMysql FEATURES = MatchFeatureTables.registry();
    private static final long VICTIM = 9001L;
    private static final long OTHER = 9002L;

    @Test
    void 注销删评分与剧本及选用_保留审核流水_登记待摘评级榜并经RemoveRankEntry异步摘除() throws Exception {
        try (RatingTestDatabase db = RatingTestDatabase.h2()) {
            db.putRating(VICTIM, 165_000, 10);
            db.putRating(OTHER, 150_000, 1);
            insert(db, GLOBAL, GlobalRankSourceRow.newBuilder().setSourceEpoch(1).setProducedCursor(5).setCommittedCursor(5).setBoardId(777).build(),
                    GlobalRankSourceRow.newBuilder().setSourceEpoch(10_003).setProducedCursor(2).setCommittedCursor(2).setBoardId(888).build());
            insert(db, FEATURES, MatchRankedSeasonRow.newBuilder().setSeasonId(3).setRankGeneration(33).build(), playerSeason(3, VICTIM), playerSeason(3, OTHER), script(501, VICTIM), script(502, OTHER),
                    loadout(VICTIM, 501), loadout(OTHER, 502),
                    MatchBattleScriptReviewRow.newBuilder().setScriptId(501).setRevision(1).setOwnerPlayerId(VICTIM).setApproved(true).build());
            // 赛事那几张由 TournamentPurge 清，逐表用例在 TournamentSquadTest；这里只看它的两步真的接上了：往季的名单只有逐季那一步清得到
            insert(db, FEATURES, MatchTournamentSeasonRow.newBuilder().setSeasonId(1).build(), MatchTournamentSeasonRow.newBuilder().setSeasonId(2).build(),
                    MatchTournamentMemberRow.newBuilder().setSeasonId(1).setPlayerId(VICTIM).setSquadId(9).setPlayerName("他").build(),
                    MatchTournamentRewardRow.newBuilder().setSeasonId(1).setPlayerId(VICTIM).setTierKind(1).build(),
                    MatchTournamentRewardRow.newBuilder().setSeasonId(1).setPlayerId(OTHER).setTierKind(1).build());

            assertThat(purgeAll(db)).as("逐季那一批单独提交").isEqualTo(2);
            assertThat(text(db, "SELECT player_name FROM match_tournament_member WHERE player_id=?", VICTIM)).isEmpty();
            assertThat(db.count("match_tournament_reward")).isEqualTo(1);

            // 评分、剧本、选用已清，别人的不动；审核流水按审计保留
            assertThat(db.count("match_rating")).isEqualTo(1);
            assertThat(db.count("match_ranked_player_season")).isEqualTo(1);
            assertThat(db.count("match_battle_script")).isEqualTo(1);
            assertThat(db.count("match_battle_script_loadout")).isEqualTo(1);
            assertThat(db.count("match_battle_script_review")).isEqualTo(1);
            // 永久榜 1 与赛季 3 的榜各记一行待摘
            assertThat(db.count("match_rank_removal")).isEqualTo(2);

            // 投榜失败保留待摘行，成功才删
            try (RatingRankOutbox outbox = new RatingRankOutbox(db.dataSource,
                    new GlobalRankProperties("127.0.0.1", 20880, "0123456789abcdef0123456789abcdef"))
                    .withRankedStore(new RankedStore(db.dataSource, RankedTables.from(ConfigTables.load(Path.of("../config-data/tables"))), () -> 0L))) {
                assertThatThrownBy(() -> outbox.publishPendingRankRemovals(req -> RankAdminResponse.newBuilder()
                        .setErrorMessage(TipInfoMessage.newBuilder().setId(1003)).build()))
                        .isInstanceOf(IllegalStateException.class);
                assertThat(db.count("match_rank_removal")).isEqualTo(2);

                List<RemoveRankEntryRequest> sent = new ArrayList<>();
                int processed = outbox.publishPendingRankRemovals(req -> {
                    sent.add(req);
                    return RankAdminResponse.getDefaultInstance();
                });
                assertThat(processed).isEqualTo(2);
                assertThat(sent).extracting(RemoveRankEntryRequest::getBoardId, RemoveRankEntryRequest::getGeneration)
                        .containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple(777L, 1L), org.assertj.core.groups.Tuple.tuple(888L, 33L));
                assertThat(sent).allSatisfy(r -> {
                    assertThat(r.getEntityId()).isEqualTo(VICTIM);
                    assertThat(r.getRequestId()).isNotZero();
                });
                assertThat(db.count("match_rank_removal")).isZero();
            }
        }
    }

    @Test
    void 只等结算的票放掉_走完的意图与观战删掉_没走完的留给后台() throws Exception {
        try (RatingTestDatabase db = RatingTestDatabase.h2()) {
            insert(db, GLOBAL, ticket(VICTIM, 3), ticket(OTHER, 3),
                    GlobalProfileRow.newBuilder().setPlayerId(VICTIM).build(), GlobalProfileRow.newBuilder().setPlayerId(OTHER).build(),
                    join(1).setAdmissionPrepared(true).setAdmissionCompleted(true).build(), join(2).setCancelled(true).build(),
                    join(3).setAdmissionPrepared(true).build(),
                    GlobalWatchingRow.newBuilder().setPlayerId(VICTIM).setState(3).build(),
                    GlobalWatchHeadRow.newBuilder().setPlayerId(VICTIM).setRequestId("r").build());

            purgeAll(db);
            assertThat(number(db, "SELECT state FROM match_global_ticket WHERE player_id=?", VICTIM)).isEqualTo(4);
            assertThat(number(db, "SELECT state FROM match_global_ticket WHERE player_id=?", OTHER)).isEqualTo(3);
            assertThat(db.count("match_global_profile")).isEqualTo(1);
            assertThat(number(db, "SELECT request_low FROM match_global_join_intent WHERE player_id=?", VICTIM)).isEqualTo(3);
            assertThat(db.count("match_global_watching")).isEqualTo(1);
            assertThat(db.count("match_global_watch_head")).isEqualTo(1);

            // 观战关掉之后再清一轮，占用和请求头一起走
            db.update("UPDATE match_global_watching SET state=5 WHERE player_id=?", VICTIM);
            purgeAll(db);
            assertThat(db.count("match_global_watching")).isZero();
            assertThat(db.count("match_global_watch_head")).isZero();
        }
    }

    @Test
    void 越积越多的几种一批清不完先回还有剩_别人那一侧只清名字() throws Exception {
        try (RatingTestDatabase db = RatingTestDatabase.h2()) {
            int perBatch = PurgeBatch.STATEMENTS / 3;
            // 战报 perBatch + 4 局：第一局两人都有列表行，其余只有他有
            insert(db, FEATURES, report(1, 2), listRow(OTHER, 1));
            for (int battle = 1; battle <= perBatch + 4; battle++) {
                insert(db, FEATURES, listRow(VICTIM, battle));
                if (battle > 1) {
                    insert(db, FEATURES, report(battle, 1));
                }
            }
            insert(db, FEATURES, MatchRankedSeasonRow.newBuilder().setSeasonId(3).setChampionPlayerId(VICTIM).setChampionName("他").build(),
                    playerSeason(3, VICTIM), rivalry(VICTIM, OTHER), rivalry(OTHER, VICTIM), rivalry(OTHER, 7L),
                    MatchRankedFeaturedBuildRow.newBuilder().setSeasonId(3).setBuildKey("k").setFeaturedPlayerId(VICTIM).setFeaturedPlayerName("他").build(),
                    // 他自己的恩怨录里早把 OTHER 裁掉了，OTHER 那边还留着他
                    grudge(OTHER, VICTIM), grudge(VICTIM, 7L), grudge(7L, VICTIM), grudge(OTHER, 7L),
                    MatchGrudgeLogRow.newBuilder().setPlayerId(VICTIM).setOwnerRevision(1).setPeerPlayerId(7L).setBattleId(1).build());

            assertThat(RemovedRolePurge.batch(db.dataSource, VICTIM, 1_000L)).isFalse();
            assertThat(number(db, "SELECT COUNT(*) FROM match_player_battle_report WHERE player_id=?", VICTIM)).isEqualTo(4);
            assertThat(purgeAll(db)).isGreaterThan(1);

            assertThat(db.count("match_player_battle_report")).isEqualTo(1);
            assertThat(db.count("match_battle_report")).as("两人共有的那局正文还在，只剩一个引用").isEqualTo(1);
            assertThat(number(db, "SELECT ref_count FROM match_battle_report WHERE battle_id=?", 1)).isEqualTo(1);
            assertThat(text(db, "SELECT opponent_name FROM match_ranked_rivalry WHERE player_id=? AND opponent_id=9001", OTHER)).isEmpty();
            assertThat(number(db, "SELECT wins FROM match_ranked_rivalry WHERE player_id=? AND opponent_id=9001", OTHER)).isEqualTo(2);
            assertThat(text(db, "SELECT opponent_name FROM match_ranked_rivalry WHERE player_id=? AND opponent_id=7", OTHER)).isEqualTo("对手");
            assertThat(db.count("match_ranked_rivalry")).isEqualTo(2);
            assertThat(number(db, "SELECT COUNT(*) FROM match_grudge_relation WHERE peer_player_id=? AND peer_name=''", VICTIM)).isEqualTo(2);
            assertThat(number(db, "SELECT COUNT(*) FROM match_grudge_relation WHERE player_id=?", VICTIM)).isZero();
            assertThat(text(db, "SELECT peer_name FROM match_grudge_relation WHERE player_id=? AND peer_player_id=7", OTHER)).isEqualTo("对手");
            assertThat(db.count("match_grudge_log")).isZero();
            assertThat(text(db, "SELECT featured_player_name FROM match_ranked_featured_build WHERE featured_player_id=?", VICTIM)).isEmpty();
            assertThat(text(db, "SELECT champion_name FROM match_ranked_season WHERE champion_player_id=?", VICTIM)).isEmpty();
        }
    }

    /** 全服的赛季只增不删：哪一步照着赛季行逐季发语句，开服久了就超过一批的期限，这个账号从此注销不掉。 */
    @Test
    void 发几条语句与开过多少赛季无关() throws Exception {
        assertThat(statementsAfter(40)).isEqualTo(statementsAfter(1));
    }

    /** 开过 {@code seasons} 季之后，清一个哪季都没参加过的人要发几条语句。 */
    private static int statementsAfter(int seasons) throws Exception {
        try (RatingTestDatabase db = RatingTestDatabase.h2()) {
            for (int season = 1; season <= seasons; season++) {
                insert(db, FEATURES, MatchTournamentSeasonRow.newBuilder().setSeasonId(season).build(), MatchRankedSeasonRow.newBuilder().setSeasonId(season).build());
            }
            FaultyDataSource recorded = new FaultyDataSource(db.dataSource);
            assertThat(RemovedRolePurge.batch(recorded, VICTIM, 1_000L)).isTrue();
            return recorded.calls.size();
        }
    }

    @Test
    void 角色还在就拒绝_一行也不动() throws Exception {
        try (RatingTestDatabase db = RatingTestDatabase.h2()) {
            db.putRating(VICTIM, 165_000, 10);
            db.update("INSERT INTO player(player_id,name) VALUES(?,'他')", VICTIM);
            assertThatThrownBy(() -> RemovedRolePurge.batch(db.dataSource, VICTIM, 1_000L)).isInstanceOf(IllegalStateException.class);
            assertThat(db.count("match_rating")).isEqualTo(1);
            assertThat(db.count("match_rank_removal")).isZero();
        }
    }

    /** 一批一批清到没有剩，回一共几批。 */
    private static int purgeAll(RatingTestDatabase db) throws SQLException {
        for (int batches = 1; batches <= 50; batches++) {
            if (RemovedRolePurge.batch(db.dataSource, VICTIM, 5_000L)) {
                return batches;
            }
        }
        throw new AssertionError("the purge never finishes");
    }

    private static void insert(RatingTestDatabase db, PbMysql tables, Message... rows) throws SQLException {
        try (Connection c = RatingTestDatabase.h2SchemaDataSource(db.dataSource).getConnection()) {
            for (Message row : rows) {
                tables.insert(c, row);
            }
        }
    }

    private static MatchRankedPlayerSeasonRow playerSeason(int season, long player) {
        return MatchRankedPlayerSeasonRow.newBuilder().setSeasonId(season).setPlayerId(player).build();
    }

    private static MatchBattleScriptRow script(long id, long owner) {
        return MatchBattleScriptRow.newBuilder().setScriptId(id).setOwnerPlayerId(owner).setRevision(1).build();
    }

    private static MatchBattleScriptLoadoutRow loadout(long player, long script) {
        return MatchBattleScriptLoadoutRow.newBuilder().setPlayerId(player).setMatchMode(1).setBattleConfigId(10).setPlayerScriptId(script).build();
    }

    private static GlobalTicketRow ticket(long player, int state) {
        return GlobalTicketRow.newBuilder().setPlayerId(player).setTicket("t" + player).setState(state).setFormationId(77).build();
    }

    private static GlobalJoinIntentRow.Builder join(long request) {
        return GlobalJoinIntentRow.newBuilder().setPlayerId(VICTIM).setRequestLow(request);
    }

    private static MatchBattleReportRow report(long battle, int references) {
        return MatchBattleReportRow.newBuilder().setBattleId(battle).setRefCount(references).build();
    }

    private static MatchPlayerBattleReportRow listRow(long player, long battle) {
        return MatchPlayerBattleReportRow.newBuilder().setPlayerId(player).setCreatedMs(battle).setBattleId(battle).build();
    }

    private static MatchRankedRivalryRow rivalry(long player, long opponent) {
        return MatchRankedRivalryRow.newBuilder().setSeasonId(3).setPlayerId(player).setOpponentId(opponent).setOpponentName("对手").setWins(2).build();
    }

    private static MatchGrudgeRelationRow grudge(long player, long peer) {
        return MatchGrudgeRelationRow.newBuilder().setPlayerId(player).setOwnerRevision(1).setPeerPlayerId(peer).setPeerName("对手").build();
    }

    private static long number(RatingTestDatabase db, String sql, long id) {
        return db.query(sql, rs -> {
            assertThat(rs.next()).as(sql).isTrue();
            return rs.getLong(1);
        }, id);
    }

    private static String text(RatingTestDatabase db, String sql, long id) {
        return db.query(sql, rs -> {
            assertThat(rs.next()).as(sql).isTrue();
            return rs.getString(1);
        }, id);
    }
}
