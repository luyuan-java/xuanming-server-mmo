package com.game.match.ranked;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.common.deadline.Deadline;
import com.game.match.feature.MatchFeatureTables;
import com.game.match.feature.pb.MatchBattleReportRow;
import com.game.match.feature.pb.MatchRankedFeaturedBuildList;
import com.game.match.feature.pb.MatchRankedFeaturedBuildRow;
import com.game.match.feature.pb.MatchRankedPlayerSeasonRow;
import com.game.match.feature.pb.MatchRankedSeasonRow;
import com.game.match.feature.pb.MatchRankedUnsettledRow;
import com.game.match.rating.RatingTestDatabase;
import com.game.match.support.MatchModes;
import com.game.pbmysql.PbMysql;
import com.game.proto.RankedMatchContext;
import com.game.proto.match.RankedMatchRatingStatus;
import com.game.proto.match.RankedSeasonState;
import com.game.table.ConfigTables;
import com.google.protobuf.Message;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 换季引擎：每一步要等什么、断在半路怎么接着做、名次与榜首、流派汇总；另有成局上下文的头一局与战果的保留期。 */
class RankedRolloverTest {

    private static final RankedTables TABLES = RankedTables.from(ConfigTables.load(Path.of("../config-data/tables")));
    private static final long DAY_MS = 86_400_000L;

    private final RatingTestDatabase db = RatingTestDatabase.h2();
    private final PbMysql rows = MatchFeatureTables.registry();
    private final AtomicLong now = new AtomicLong(1_730_000_000_000L);
    private final RankedStore store = new RankedStore(db.dataSource, TABLES, now::get);
    private final Board board = new Board();
    private final Queue queue = new Queue();
    private LongFunction<String> names = id -> "名" + id;
    private final RankedRollover rollover = new RankedRollover(db.dataSource, TABLES, store, id -> names.apply(id), board, queue, now::get);

    /** 投榜侧：停源回 7 批，投没投完由用例定。 */
    static final class Board implements RankedRollover.RankBoard {
        boolean drained;
        final List<Long> sealedCursors = new ArrayList<>();

        @Override
        public long stopRankedSeasonSource(int seasonId) {
            return 7L;
        }

        @Override
        public boolean rankedSeasonDrained(int seasonId) {
            return drained;
        }

        @Override
        public void sealRankedSeason(MatchRankedSeasonRow season) {
            sealedCursors.add(season.getExpectedRankCursor());
        }
    }

    /** 不关心榜与排队单的用例拿它换季：榜早就投完，也没有还排着的单。 */
    static RankedRollover rolloverWithDrainedBoard(RatingTestDatabase db, RankedStore store, LongFunction<String> names, LongSupplier clockMs) {
        Board board = new Board();
        board.drained = true;
        return new RankedRollover(db.dataSource, TABLES, store, names, board, new Queue(), clockMs);
    }

    /** 排队单：还有没有旧季的单由用例定。 */
    static final class Queue implements RankedRollover.SeasonQueue {
        boolean waiting;
        final Set<Long> closedBefore = new HashSet<>();

        @Override
        public void closeRankedQueuedBefore(long endMs, Deadline budget) {
            closedBefore.add(endMs);
        }

        @Override
        public boolean rankedQueuedBefore(long endMs, Deadline budget) {
            return waiting;
        }
    }

    @AfterEach
    void close() {
        db.close();
    }

    // ================================================================ 排位关着的这一段

    @Test
    void 局没了结_单没关完_榜没投完_都开不了新赛季() throws Exception {
        store.ensureActiveSeason();
        assertThat(track(901, 1)).isTrue();
        queue.waiting = true;
        rollover.rollCurrentSeason(budget());
        assertThat(season(1).getRolloverStage()).as("没到期什么都不做").isEqualTo(RankedRollover.NONE);

        long end = reachEnd();
        rollover.rollCurrentSeason(budget());
        assertThat(season(1).getRolloverStage()).as("901 还没了结").isEqualTo(RankedRollover.ADMISSION_STOPPED);
        assertThat(season(1).getState()).isEqualTo(RankedSeasonState.RANKED_SEASON_STATE_SETTLING_VALUE);
        assertThat(queue.closedBefore).as("旧季的单从停招起就开始关").containsExactly(end);
        assertThat(track(902, 1)).as("停招以后不再收旧季的局").isFalse();
        assertThat(store.buildRankedContext(List.of(1L, 2L), new int[]{0, 1})).isEmpty();

        store.forget(901);
        rollover.rollCurrentSeason(budget());
        assertThat(season(1).getRolloverStage()).as("还有旧季的单排着").isEqualTo(RankedRollover.ADMISSION_STOPPED);

        queue.waiting = false;
        rollover.rollCurrentSeason(budget());
        assertThat(season(1).getRolloverStage()).as("榜还没投完").isEqualTo(RankedRollover.RANK_STOPPED);
        assertThat(board.sealedCursors).isEmpty();

        board.drained = true;
        rollover.rollCurrentSeason(budget());
        assertThat(board.sealedCursors).as("封一次，带着停源那一刻的批次总数").containsExactly(7L);
        assertThat(season(1).getRolloverStage()).isEqualTo(RankedRollover.NEXT_SEASON_OPENED);
        assertThat(season(2).getState()).isEqualTo(RankedSeasonState.RANKED_SEASON_STATE_ACTIVE_VALUE);
        assertThat(season(2).getStartMs()).as("新赛季接着旧季的截止时刻").isEqualTo(end);
        assertThat(track(903, 2)).isTrue();
    }

    @Test
    void 两段的到期时刻_卡住就停在过去_没有要做的是NaN() throws Exception {
        rollover.readDue(budget());
        assertThat(rollover.openNextDueEpochSeconds()).isNaN();

        store.ensureActiveSeason();
        double end = reachEnd() / 1000.0;
        board.drained = true;
        rollover.readDue(budget());
        assertThat(rollover.openNextDueEpochSeconds()).isEqualTo(end);
        assertThat(rollover.finishOldDueEpochSeconds()).isNaN();

        rollover.rollCurrentSeason(budget());
        rollover.readDue(budget());
        assertThat(rollover.openNextDueEpochSeconds()).isEqualTo(season(2).getEndMs() / 1000.0);
        assertThat(rollover.finishOldDueEpochSeconds()).isEqualTo(end);

        rollover.finishPreviousSeasons(budget());
        rollover.readDue(budget());
        assertThat(season(1).getState()).isEqualTo(RankedSeasonState.RANKED_SEASON_STATE_CLOSED_VALUE);
        assertThat(rollover.finishOldDueEpochSeconds()).isNaN();
    }

    // ================================================================ 名次与荣誉

    /** 一页 500 人：1100 人分三页，第二页写到一半进程没了，下一轮从第 501 名接着排，不重发也不漏。 */
    @Test
    void 名次分页发_断在第二页接着做_同分先到的在前_榜首只题一次() throws Exception {
        record Standing(long playerId, long rating, long achieved) {
        }
        store.ensureActiveSeason();
        List<Standing> players = new ArrayList<>();
        for (int i = 0; i < 1_100; i++) {
            // 一半的玩家号过了 2^63：按有符号排会全跑到前面去
            long playerId = i % 2 == 0 ? 1_000L + i : Long.MIN_VALUE + i;
            players.add(new Standing(playerId, 186_000L - i / 5 * 100L, 5_000L - i % 3));
        }
        for (Standing p : players) {
            qualified(p.playerId(), p.rating(), p.achieved());
        }
        insert(MatchRankedPlayerSeasonRow.newBuilder().setSeasonId(1).setPlayerId(7).setRatingCenti(190_000).setPeakRatingCenti(190_000).build());
        endSeason();

        AtomicInteger pages = new AtomicInteger();
        RankedRollover killed = new RankedRollover(db.dataSource, TABLES, store, id -> names.apply(id), board, queue, () -> {
            if (pages.incrementAndGet() == 2) {
                throw new IllegalStateException("killed on the second page");
            }
            return now.get();
        });
        assertThatThrownBy(() -> killed.finishPreviousSeasons(budget())).hasStackTraceContaining("killed on the second page");
        assertThat(season(1).getRolloverStage()).isEqualTo(RankedRollover.STANDINGS_KEYED);
        assertThat(season(1).getRankedPlayerCount()).as("第一页已经落库").isEqualTo(500L);

        rollover.finishPreviousSeasons(budget());
        players.sort(Comparator.comparingLong(Standing::rating).reversed()
                .thenComparingLong(Standing::achieved)
                .thenComparing(Standing::playerId, Long::compareUnsigned));
        List<Long> ranked = db.query("SELECT player_id,final_rank FROM match_ranked_player_season WHERE final_rank>0 ORDER BY final_rank", rs -> {
            List<Long> out = new ArrayList<>();
            while (rs.next()) {
                assertThat(rs.getLong(2)).as("名次连着数").isEqualTo(out.size() + 1L);
                out.add(rs.getBigDecimal(1).longValue());
            }
            return out;
        });
        assertThat(ranked).containsExactlyElementsOf(players.stream().map(Standing::playerId).toList());
        assertThat(season(1).getState()).isEqualTo(RankedSeasonState.RANKED_SEASON_STATE_CLOSED_VALUE);
        assertThat(season(1).getChampionPlayerId()).isEqualTo(players.getFirst().playerId());
        assertThat(season(1).getChampionName()).isEqualTo("名" + players.getFirst().playerId());
        assertThat(db.count("match_ranked_reward")).as("人人都过了云章，徽章称号各一件，榜首多一件题名；没亮段的那位没有").isEqualTo(2_201L);
    }

    @Test
    void 查不成榜首的名字就下一轮再来_查名期间他删了角就换下一名() throws Exception {
        store.ensureActiveSeason();
        qualified(11, 186_000, 1);
        qualified(12, 185_500, 1);
        endSeason();

        names = id -> {
            throw new IllegalStateException("profile store is down");
        };
        assertThatThrownBy(() -> rollover.finishPreviousSeasons(budget())).hasStackTraceContaining("profile store is down");
        assertThat(season(1).getRolloverStage()).isEqualTo(RankedRollover.NEXT_SEASON_OPENED);
        assertThat(season(1).getChampionPlayerId()).isZero();

        names = id -> {
            db.update("DELETE FROM match_ranked_player_season WHERE player_id=11");
            return "名" + id;
        };
        rollover.finishPreviousSeasons(budget());
        assertThat(season(1).getChampionPlayerId()).isEqualTo(12L);
        assertThat(season(1).getChampionName()).isEqualTo("名12");
    }

    @Test
    void 名次键_分高在前_同分先到在前_永远不是0() {
        assertThat(Long.compareUnsigned(RankedRollover.standingKey(160_000, 9), RankedRollover.standingKey(159_999, 1))).isNegative();
        assertThat(Long.compareUnsigned(RankedRollover.standingKey(160_000, 8), RankedRollover.standingKey(160_000, 9))).isNegative();
        assertThat(RankedRollover.standingKey(Long.MAX_VALUE, 0)).as("0 留给没亮过段的").isNotZero();
    }

    // ================================================================ 流派汇总

    @Test
    void 流派增量并进汇总_代表局要有战报正文_注销的人不留名() throws Exception {
        store.ensureActiveSeason();
        db.update("INSERT INTO player(player_id,name) VALUES(11,'甲'),(13,'丙')"); // 12 已经注销
        insert(report(71), report(72), report(75),
                unsettled(71, 11, "甲", 160_000, 1), unsettled(72, 12, "乙", 165_000, 1), unsettled(73, 13, "丙", 170_000, 0),
                MatchRankedUnsettledRow.newBuilder().setBattleId(74).setSeasonId(1).build());

        rollover.mergeFeaturedBuilds(budget());
        assertThat(db.query("SELECT battle_id FROM match_ranked_unsettled", rs -> {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        })).as("还没打完的那一局不动").isEqualTo(74L);
        assertThat(build().getAppearances()).isEqualTo(3);
        assertThat(build().getWins()).isEqualTo(2);
        assertThat(build().getFeaturedBattleId()).as("73 分最高，可是没有战报正文").isEqualTo(72L);
        assertThat(build().getFeaturedPlayerName()).isEmpty();
        assertThat(refCount(71)).isEqualTo(1L);
        assertThat(refCount(72)).isEqualTo(2L);

        insert(unsettled(75, 13, "丙", 165_000, 1));
        rollover.mergeFeaturedBuilds(budget());
        assertThat(build().getAppearances()).isEqualTo(4);
        assertThat(build().getFeaturedBattleId()).as("同分换成新的一局").isEqualTo(75L);
        assertThat(build().getFeaturedPlayerName()).isEqualTo("丙");
        assertThat(refCount(72)).as("换下来的放掉引用").isEqualTo(1L);
        assertThat(refCount(75)).isEqualTo(2L);
    }

    // ================================================================ 成局上下文与战果

    /** 谁都还没有本季战绩行：照战绩行取分人人都是 1500，高分段的头一局就没有禁招、也不能观摩。 */
    @Test
    void 新赛季头一局_禁招与观摩按入队时的评分快照_没带快照读永久评分() throws Exception {
        store.ensureActiveSeason();
        int slots = TABLES.rule().getSkillBanSlotsPerTeam();
        assertThat(slots).isPositive();

        RankedMatchContext both = context(165_000, 160_000);
        assertThat(both.getSkillBanSlotsPerTeam()).isEqualTo(slots);
        assertThat(both.getAllowPublicSpectate()).isTrue();
        assertThat(both.getPeakRatingCenti()).isEqualTo(165_000L);

        RankedMatchContext oneShort = context(165_000, 159_999);
        assertThat(oneShort.getSkillBanSlotsPerTeam()).isZero();
        assertThat(oneShort.getAllowPublicSpectate()).isTrue();

        RankedMatchContext low = context(151_999, 151_000);
        assertThat(low.getSkillBanSlotsPerTeam()).isZero();
        assertThat(low.getAllowPublicSpectate()).isFalse();

        db.putRating(MatchModes.PVP_TEAM, 1, 165_000, 9);
        db.putRating(MatchModes.PVP_TEAM, 2, 160_000, 9);
        assertThat(store.buildRankedContext(List.of(1L, 2L), new int[]{0, 1})).contains(both);
    }

    @Test
    void 作废的局给每人留一行_自己的战果只留三十天() throws Exception {
        store.ensureActiveSeason();
        RankedMatchContext season = RankedMatchContext.newBuilder().setSeasonId(1).setTeamSize(1).build();
        for (int day : new int[]{0, 2, 31}) {
            try (Connection c = db.dataSource.getConnection()) {
                c.setAutoCommit(false);
                store.recordVoid(c, 8_000L + day, season, Map.of(11L, 0, 12L, 1), now.get() + day * DAY_MS);
                c.commit();
            }
        }
        assertThat(store.getBattleResult(11, 8_000)).as("31 天前的删了").isEmpty();
        assertThat(store.getBattleResult(11, 8_002).orElseThrow().getStatus()).as("29 天前的还在").isEqualTo(RankedMatchRatingStatus.RANKED_MATCH_RATING_VOID);
        assertThat(store.getBattleResult(12, 8_031).orElseThrow().getPlayerTeamIndex()).isEqualTo(1);
    }

    // ================================================================ 夹具

    private static Deadline budget() {
        return Deadline.after(10_000);
    }

    private MatchRankedSeasonRow season(int seasonId) throws SQLException {
        return store.findSeason(seasonId).orElseThrow();
    }

    /** 钟走到当前赛季的截止时刻。 */
    private long reachEnd() throws SQLException {
        now.set(store.ensureActiveSeason().getEndMs());
        return now.get();
    }

    /** 到期、没有要等的：直接让位给新赛季，剩下的是后台收尾。 */
    private void endSeason() throws Exception {
        reachEnd();
        board.drained = true;
        rollover.rollCurrentSeason(budget());
    }

    private boolean track(long battleId, int seasonId) throws SQLException {
        try (Connection c = db.dataSource.getConnection()) {
            c.setAutoCommit(false);
            boolean tracked = store.track(c, battleId, seasonId);
            c.commit();
            return tracked;
        }
    }

    private RankedMatchContext context(long ratingA, long ratingB) throws SQLException {
        try (Connection c = db.dataSource.getConnection()) {
            return store.buildRankedContext(c, List.of(1L, 2L), new int[]{0, 1}, Map.of(1L, ratingA, 2L, ratingB), now.get()).orElseThrow();
        }
    }

    private void insert(Message... values) throws SQLException {
        try (Connection c = RatingTestDatabase.h2SchemaDataSource(db.dataSource).getConnection()) {
            for (Message value : values) {
                rows.insert(c, value);
            }
        }
    }

    private void qualified(long playerId, long ratingCenti, long achievedMs) throws SQLException {
        insert(MatchRankedPlayerSeasonRow.newBuilder().setSeasonId(1).setPlayerId(playerId).setQualified(true)
                .setRatingCenti(ratingCenti).setPeakRatingCenti(ratingCenti).setRankAchievedMs(achievedMs).build());
    }

    private static MatchBattleReportRow report(long battleId) {
        return MatchBattleReportRow.newBuilder().setBattleId(battleId).setRefCount(1).build();
    }

    private static MatchRankedUnsettledRow unsettled(long battleId, long playerId, String name, long ratingCenti, int wins) {
        return MatchRankedUnsettledRow.newBuilder().setBattleId(battleId).setSeasonId(1)
                .setFeaturedBuilds(MatchRankedFeaturedBuildList.newBuilder().addBuilds(MatchRankedFeaturedBuildRow.newBuilder()
                        .setSeasonId(1).setBuildKey("k").setAppearances(1).setWins(wins).setFeaturedBattleId(battleId)
                        .setFeaturedPlayerId(playerId).setFeaturedPlayerName(name).setFeaturedRatingCenti(ratingCenti)).build().toByteString())
                .build();
    }

    private MatchRankedFeaturedBuildRow build() throws SQLException {
        try (Connection c = db.dataSource.getConnection()) {
            return rows.findOneByPk(c, MatchRankedFeaturedBuildRow.newBuilder().setSeasonId(1).setBuildKey("k").build()).orElseThrow();
        }
    }

    private long refCount(long battleId) {
        return db.query("SELECT ref_count FROM match_battle_report WHERE battle_id=?", rs -> {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        }, battleId);
    }
}
