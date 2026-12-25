package com.game.match.ranked;

import com.game.common.deadline.Deadline;
import com.game.common.player.PlayerRouteAuthority;
import com.game.discovery.sql.AuthorityJdbc;
import com.game.match.feature.MatchFeatureTables;
import com.game.match.feature.pb.MatchRankedFeaturedBuildList;
import com.game.match.feature.pb.MatchRankedFeaturedBuildRow;
import com.game.match.feature.pb.MatchRankedPlayerSeasonRow;
import com.game.match.feature.pb.MatchRankedSeasonRow;
import com.game.match.feature.pb.MatchRankedUnsettledRow;
import com.game.match.report.BattleReportStore;
import com.game.pbmysql.PbMysql;
import com.game.proto.match.RankedRewardKind;
import com.game.proto.match.RankedSeasonState;
import com.game.proto.match.RankedTier;
import com.google.protobuf.InvalidProtocolBufferException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 论剑换季，与流派汇总的后台合并（同 mmorpg {@code go/match/internal/authority/ranked_rollover.go}）。
 *
 * <p>排位只关一小段：到期停招，等本季的局全部了结、榜投完封好，马上开新赛季。排名次、发荣誉、放战报引用要翻遍全季玩家，旧季让位以后
 * 在后台一页一页做。走到哪一步、翻到哪一页都写在赛季行上，与那一页的改动同一个事务，所以随时可以停，换哪个副本接着做都一样。
 */
public final class RankedRollover {

    private static final Logger log = LoggerFactory.getLogger(RankedRollover.class);

    // 赛季行 rollover_stage 的取值：刚做完哪一步
    static final int NONE = 0;
    static final int ADMISSION_STOPPED = 1;
    static final int BATTLES_SETTLED = 2;
    static final int RANK_STOPPED = 3;
    static final int RANK_DRAINED = 4;
    static final int BOARD_SEALED = 5;
    /** 新赛季已经开着，本季剩下的在后台做。 */
    static final int NEXT_SEASON_OPENED = 6;
    static final int STANDINGS_KEYED = 7;
    static final int HONORS_GRANTED = 8;
    static final int DONE = 9;

    private static final int PLAYER_PAGE = 500;
    /** 一页多少局（合并）或多少个流派（放引用）：每一条都要单独改战报正文的引用数。 */
    private static final int BUILD_PAGE = 100;
    /** 剩不到这么久就不再开新的一页，留给下一轮。 */
    private static final long PAGE_RESERVE_MS = 5_000L;
    private static final int LOOKUP_TIMEOUT_SECONDS = 3;
    private static final long STANDING_RATING_MAX = (1L << 20) - 1;
    private static final long STANDING_TIME_MAX = (1L << 44) - 1;

    /** 换季要动的投榜侧。 */
    public interface RankBoard {
        /** 停掉本季的来源，回它一共产了多少批。 */
        long stopRankedSeasonSource(int seasonId) throws SQLException;

        /** 产出的批次是不是都投完了。 */
        boolean rankedSeasonDrained(int seasonId) throws SQLException;

        /** 封本季的榜，一局没打也封一张空榜；已经封过算成功。 */
        void sealRankedSeason(MatchRankedSeasonRow season) throws Exception;
    }

    /** 停招以后还排着队的旧季单。旧季的单就是在赛季截止以前入队的：不会关到新赛季的单。 */
    public interface SeasonQueue {
        /** 关掉归本副本那几片的。 */
        void closeRankedQueuedBefore(long endMs, Deadline budget) throws SQLException;

        /** 全服还有没有。 */
        boolean rankedQueuedBefore(long endMs, Deadline budget) throws SQLException;
    }

    private record BuildId(int seasonId, String buildKey) {
    }

    /** 处理一页，把进度改到这一页的最后一行；读到空页回 false，这一步就做完了。不看一页够不够数：中间有人删角会让一页变短。 */
    @FunctionalInterface
    private interface PageWork {
        boolean run(AuthorityJdbc.Session s, MatchRankedSeasonRow.Builder season) throws SQLException;
    }

    private final AuthorityJdbc jdbc;
    private final PbMysql db = MatchFeatureTables.registry();
    private final RankedTables tables;
    private final RankedStore store;
    private final LongFunction<String> playerName;
    private final RankBoard board;
    private final SeasonQueue queue;
    private final LongSupplier clockMs;
    private volatile double openNextDue = Double.NaN;
    private volatile double finishOldDue = Double.NaN;

    /**
     * @param playerName 查榜首的名字；查不成要抛异常，不能当成没有名字
     */
    public RankedRollover(DataSource source, RankedTables tables, RankedStore store, LongFunction<String> playerName,
                          RankBoard board, SeasonQueue queue, LongSupplier clockMs) {
        this.jdbc = new AuthorityJdbc(source);
        this.tables = tables;
        this.store = store;
        this.playerName = playerName;
        this.board = board;
        this.queue = queue;
        this.clockMs = clockMs;
    }

    /** 当前赛季该在什么时刻让位（Unix 秒）；还没读到是 NaN。过了很久还停在过去，就是换季卡住了。 */
    public double openNextDueEpochSeconds() {
        return openNextDue;
    }

    /** 还在后台收尾的旧季是什么时刻到期的（Unix 秒），有几季取最早的；没有在收尾的是 NaN。 */
    public double finishOldDueEpochSeconds() {
        return finishOldDue;
    }

    /** 读上面两个时刻。每个副本都读，不看归谁推进：没有副本在推进时，它们照样停在过去。 */
    void readDue(Deadline budget) throws SQLException {
        double open = Double.NaN;
        double finish = Double.NaN;
        for (MatchRankedSeasonRow season : jdbc.read(budget, s -> db.findAll(s.connection(), MatchRankedSeasonRow.class,
                "state IN(?,?) AND end_ms>0", RankedSeasonState.RANKED_SEASON_STATE_ACTIVE_VALUE,
                RankedSeasonState.RANKED_SEASON_STATE_SETTLING_VALUE))) {
            double due = season.getEndMs() / 1000.0;
            if (season.getRolloverStage() < NEXT_SEASON_OPENED) {
                open = due;
            } else {
                finish = Double.isNaN(finish) ? due : Math.min(finish, due);
            }
        }
        openNextDue = open;
        finishOldDue = finish;
    }

    /** 停招以后关掉还排着队的旧季单：成局闸已经不收旧季，留着也成不了局。每个副本每一轮都做，只关自己那几片。 */
    void closeEndedQueue(Deadline budget) throws SQLException {
        MatchRankedSeasonRow season = store.ensureActiveSeason();
        if (season.getRolloverStage() == ADMISSION_STOPPED) {
            queue.closeRankedQueuedBefore(season.getEndMs(), budget);
        }
    }

    // ================================================================ 排位关着的这一段

    /** 推进最新一季。没到期什么都不做；到期以后一轮里能走几步走几步，碰到要等的（还有局没了结、榜还没投完）就等下一轮。 */
    void rollCurrentSeason(Deadline budget) throws Exception {
        while (left(budget)) {
            MatchRankedSeasonRow season = store.ensureActiveSeason();
            int seasonId = season.getSeasonId();
            boolean advanced = switch (season.getRolloverStage()) {
                case NONE -> !RankedStore.open(season, clockMs.getAsLong()) && stopAdmission(seasonId, budget);
                case ADMISSION_STOPPED -> battlesSettled(season, budget) && finish(seasonId, ADMISSION_STOPPED, BATTLES_SETTLED, budget);
                case BATTLES_SETTLED -> stopRankSource(seasonId, budget);
                case RANK_STOPPED -> board.rankedSeasonDrained(seasonId) && finish(seasonId, RANK_STOPPED, RANK_DRAINED, budget);
                case RANK_DRAINED -> {
                    board.sealRankedSeason(season);
                    yield finish(seasonId, RANK_DRAINED, BOARD_SEALED, budget);
                }
                case BOARD_SEALED -> openNextSeason(seasonId, budget);
                default -> false;
            };
            if (!advanced) {
                return;
            }
        }
    }

    /**
     * 到期停招：锁住赛季行复核，改全部成局闸，翻赛季状态，三件事同一个事务。改闸要等还没提交的成局，等到以后它们的待了结行都已经看得见。
     */
    private boolean stopAdmission(int seasonId, Deadline budget) throws SQLException {
        boolean stopped = jdbc.tx(budget, s -> {
            MatchRankedSeasonRow season = lock(s.connection(), seasonId);
            if (season.getRolloverStage() != NONE || RankedStore.open(season, clockMs.getAsLong())) {
                return false;
            }
            List<Object> gates = new ArrayList<>(2 * MatchFeatureTables.RANKED_ADMISSION_STRIPES);
            for (int stripe = 0; stripe < MatchFeatureTables.RANKED_ADMISSION_STRIPES; stripe++) {
                Collections.addAll(gates, stripe, seasonId);
            }
            s.update("INSERT INTO match_ranked_admission_gate(stripe_id,closed_season_id) VALUES" + rows(gates.size() / 2, 2)
                    + " ON DUPLICATE KEY UPDATE closed_season_id=VALUES(closed_season_id)", gates.toArray());
            db.updateFieldsByPk(s.connection(), season.toBuilder()
                    .setState(RankedSeasonState.RANKED_SEASON_STATE_SETTLING_VALUE)
                    .setRolloverStage(ADMISSION_STOPPED)
                    .build(), "state", "rollover_stage");
            return true;
        });
        if (stopped) {
            log.info("[ranked] season {} reached its end and stopped forming battles", seasonId);
        }
        return stopped;
    }

    /**
     * 本季的局全部了结、旧季的单全部关掉了没有；自己那几片的单也在这里关。先看局再看单：发房前失败的局会把人退回队里，局都没有了，
     * 才不会再有单冒出来。单没关完就开新赛季，它们会带着旧季的分去成新季的局。
     */
    private boolean battlesSettled(MatchRankedSeasonRow season, Deadline budget) throws SQLException {
        queue.closeRankedQueuedBefore(season.getEndMs(), budget);
        boolean playing = jdbc.read(budget, s -> s.one("SELECT battle_id FROM match_ranked_unsettled WHERE season_id=? LIMIT 1",
                row -> 1, season.getSeasonId())) != null;
        return !playing && !queue.rankedQueuedBefore(season.getEndMs(), budget);
    }

    private boolean stopRankSource(int seasonId, Deadline budget) throws SQLException {
        long expected = board.stopRankedSeasonSource(seasonId);
        jdbc.tx(budget, s -> s.update("UPDATE match_ranked_season SET expected_rank_cursor=? WHERE season_id=? AND rollover_stage=?",
                PbMysql.uint64(expected), seasonId, BATTLES_SETTLED));
        return finish(seasonId, BATTLES_SETTLED, RANK_STOPPED, budget);
    }

    /** 开新赛季。旧季留在「结算中」，名次与荣誉在后台发，发完才关季。评分跨季沿用，新季的进度行随各人第一局才建。 */
    private boolean openNextSeason(int seasonId, Deadline budget) throws SQLException {
        boolean opened = jdbc.tx(budget, s -> {
            MatchRankedSeasonRow old = lock(s.connection(), seasonId);
            if (old.getRolloverStage() != BOARD_SEALED) {
                return false;
            }
            advance(s, seasonId, BOARD_SEALED, NEXT_SEASON_OPENED);
            db.insertIgnore(s.connection(), store.newSeason(seasonId + 1, old.getEndMs() == 0L ? clockMs.getAsLong() : old.getEndMs()));
            return true;
        });
        if (opened) {
            log.info("[ranked] season {} is sealed and season {} is open; standings and honors of season {} follow in the background",
                    seasonId, seasonId + 1, seasonId);
        }
        return opened;
    }

    // ================================================================ 旧季在后台收尾

    /** 给让位的旧季收尾，先到期的先做。 */
    void finishPreviousSeasons(Deadline budget) throws SQLException {
        while (left(budget)) {
            MatchRankedSeasonRow season = jdbc.read(budget, s -> db.findOne(s.connection(), MatchRankedSeasonRow.class,
                    "state=? AND rollover_stage>=? ORDER BY season_id LIMIT 1", RankedSeasonState.RANKED_SEASON_STATE_SETTLING_VALUE,
                    NEXT_SEASON_OPENED)).orElse(null);
            if (season == null) {
                return;
            }
            int seasonId = season.getSeasonId();
            boolean advanced = switch (season.getRolloverStage()) {
                case NEXT_SEASON_OPENED -> page(seasonId, NEXT_SEASON_OPENED, budget, this::keyStandings) || crownChampion(seasonId, budget);
                case STANDINGS_KEYED -> page(seasonId, STANDINGS_KEYED, budget, this::grantHonors)
                        || finish(seasonId, STANDINGS_KEYED, HONORS_GRANTED, budget);
                case HONORS_GRANTED -> page(seasonId, HONORS_GRANTED, budget, this::releaseReplays) || close(seasonId, budget);
                default -> false;
            };
            if (!advanced) {
                return;
            }
        }
    }

    /** 给亮过段的人算名次键。键在索引里，下一步顺着索引就是名次，不必把整季读进内存排序。 */
    private boolean keyStandings(AuthorityJdbc.Session s, MatchRankedSeasonRow.Builder season) throws SQLException {
        List<MatchRankedPlayerSeasonRow> players = db.findAll(s.connection(), MatchRankedPlayerSeasonRow.class,
                "season_id=? AND player_id>? ORDER BY player_id LIMIT ? FOR UPDATE",
                season.getSeasonId(), PbMysql.uint64(season.getRolloverCursorLow()), PLAYER_PAGE);
        if (players.isEmpty()) {
            return false;
        }
        season.setRolloverCursorLow(players.getLast().getPlayerId());
        List<Object> keys = new ArrayList<>();
        for (MatchRankedPlayerSeasonRow player : players) {
            if (player.getQualified()) {
                long achieved = player.getRankAchievedMs() == 0L ? player.getQualifiedAtMs() : player.getRankAchievedMs();
                Collections.addAll(keys, season.getSeasonId(), PbMysql.uint64(player.getPlayerId()),
                        PbMysql.uint64(standingKey(player.getRatingCenti(), achieved)));
            }
        }
        if (!keys.isEmpty()) {
            s.update("INSERT INTO match_ranked_player_season(season_id,player_id,standing_key) VALUES" + rows(keys.size() / 3, 3)
                    + " ON DUPLICATE KEY UPDATE standing_key=VALUES(standing_key)", keys.toArray());
        }
        return true;
    }

    /**
     * 「分高的在前，同分先达到的在前」压成一个升序的无符号整数：高 20 位是上限减评分，低 44 位是达成时刻（毫秒），同键再按玩家号。
     * 口径与榜相同。结果恒大于 0，0 留给没亮过段的。
     */
    static long standingKey(long ratingCenti, long achievedMs) {
        long rating = Math.min(Math.max(ratingCenti, 0L), STANDING_RATING_MAX);
        return (STANDING_RATING_MAX - rating) << 44 | Math.min(Math.max(achievedMs, 1L), STANDING_TIME_MAX);
    }

    /**
     * 名次排完定榜首：第一名到了无双才题名，没到就空缺。查名放在事务外；事务里锁住他的赛季行再写：他正好在这时被删了角色，就回去重选；
     * 我们先写，删角等这一行放开以后会清掉他的名字。
     */
    private boolean crownChampion(int seasonId, Deadline budget) throws SQLException {
        MatchRankedPlayerSeasonRow first = jdbc.read(budget, s -> db.findOne(s.connection(), MatchRankedPlayerSeasonRow.class,
                        "season_id=? AND standing_key>0 ORDER BY standing_key,player_id LIMIT 1", seasonId))
                .filter(row -> row.getRatingCenti() >= Integer.toUnsignedLong(tables.rule().getTierWushuangCenti()))
                .orElse(null);
        String name = first == null ? "" : playerName.apply(first.getPlayerId());
        jdbc.tx(budget, s -> {
            MatchRankedSeasonRow season = lock(s.connection(), seasonId);
            if (season.getRolloverStage() != NEXT_SEASON_OPENED
                    || (first != null && db.findOneByPkForUpdate(s.connection(), first).isEmpty())) {
                return false;
            }
            if (first != null) {
                db.updateFieldsByPk(s.connection(), season.toBuilder()
                        .setChampionPlayerId(first.getPlayerId())
                        .setChampionName(name)
                        .setChampionRatingCenti(first.getRatingCenti())
                        .build(), "champion_player_id", "champion_name", "champion_rating_centi");
            }
            return advance(s, seasonId, NEXT_SEASON_OPENED, STANDINGS_KEYED);
        });
        return true;
    }

    /** 按名次写最终名次、发荣誉：最高段位到云章的发徽章与称号，榜首再加题名。名次接着上一页往下数。 */
    private boolean grantHonors(AuthorityJdbc.Session s, MatchRankedSeasonRow.Builder season) throws SQLException {
        int seasonId = season.getSeasonId();
        // 0 是没亮过段的，不排名次
        Object from = PbMysql.uint64(season.getRolloverCursorHigh() == 0L ? 1L : season.getRolloverCursorHigh());
        List<MatchRankedPlayerSeasonRow> players = db.findAll(s.connection(), MatchRankedPlayerSeasonRow.class,
                "season_id=? AND standing_key>=? AND (standing_key>? OR player_id>?) ORDER BY standing_key,player_id LIMIT ? FOR UPDATE",
                seasonId, from, from, PbMysql.uint64(season.getRolloverCursorLow()), PLAYER_PAGE);
        if (players.isEmpty()) {
            return false;
        }
        long now = clockMs.getAsLong();
        List<Object> standings = new ArrayList<>(5 * players.size());
        List<Object> rewards = new ArrayList<>();
        for (MatchRankedPlayerSeasonRow player : players) {
            season.setRankedPlayerCount(season.getRankedPlayerCount() + 1);
            Object playerId = PbMysql.uint64(player.getPlayerId());
            boolean champion = player.getPlayerId() == season.getChampionPlayerId();
            RankedTier peak = tables.tierFor(player.getPeakRatingCenti(), true);
            String honor = switch (peak) {
                case RANKED_TIER_YUNZHANG -> "yunzhang";
                case RANKED_TIER_TIANSHU -> "tianshu";
                case RANKED_TIER_WUSHUANG -> "wushuang";
                default -> "";
            };
            if (!honor.isEmpty()) {
                Collections.addAll(rewards, playerId, seasonId, RankedRewardKind.RANKED_REWARD_TIER_BADGE_VALUE, peak.getNumber(),
                        season.getSeasonKey() + "_tier_badge_" + honor, now);
                Collections.addAll(rewards, playerId, seasonId, RankedRewardKind.RANKED_REWARD_TIER_TITLE_VALUE, peak.getNumber(),
                        season.getSeasonKey() + "_tier_title_" + honor, now);
            }
            if (champion) {
                Collections.addAll(rewards, playerId, seasonId, RankedRewardKind.RANKED_REWARD_CHAMPION_INSCRIPTION_VALUE,
                        RankedTier.RANKED_TIER_WUSHUANG_VALUE, season.getSeasonKey() + "_champion_inscription", now);
            }
            Collections.addAll(standings, seasonId, playerId, season.getRankedPlayerCount(), champion, now);
        }
        MatchRankedPlayerSeasonRow last = players.getLast();
        season.setRolloverCursorHigh(last.getStandingKey()).setRolloverCursorLow(last.getPlayerId());
        if (!rewards.isEmpty()) {
            s.update("INSERT INTO match_ranked_reward(player_id,season_id,kind,tier_value,item_code,granted_at_ms) VALUES"
                    + rows(rewards.size() / 6, 6) + " ON DUPLICATE KEY UPDATE player_id=player_id", rewards.toArray());
        }
        s.update("INSERT INTO match_ranked_player_season(season_id,player_id,final_rank,champion_awarded,updated_ms) VALUES"
                + rows(standings.size() / 5, 5) + " ON DUPLICATE KEY UPDATE final_rank=VALUES(final_rank),"
                + "champion_awarded=VALUES(champion_awarded),updated_ms=VALUES(updated_ms)", standings.toArray());
        return true;
    }

    /** 放掉问道名局给代表战报加的引用，没有别人引用的正文随之删除。放过的行归 0，不再读到，所以不用游标。 */
    private boolean releaseReplays(AuthorityJdbc.Session s, MatchRankedSeasonRow.Builder season) throws SQLException {
        List<MatchRankedFeaturedBuildRow> builds = db.findAll(s.connection(), MatchRankedFeaturedBuildRow.class,
                "season_id=? AND featured_battle_id>0 ORDER BY build_key LIMIT ? FOR UPDATE", season.getSeasonId(), BUILD_PAGE);
        if (builds.isEmpty()) {
            return false;
        }
        Map<Long, Integer> released = new TreeMap<>(Long::compareUnsigned);
        List<Object> args = new ArrayList<>(List.of(season.getSeasonId()));
        for (MatchRankedFeaturedBuildRow build : builds) {
            released.merge(build.getFeaturedBattleId(), 1, Integer::sum);
            args.add(build.getBuildKey());
        }
        s.update("UPDATE match_ranked_featured_build SET featured_battle_id=0 WHERE season_id=? AND build_key IN" + rows(1, builds.size()),
                args.toArray());
        BattleReportStore.releaseBodies(s.connection(), released);
        return true;
    }

    private boolean close(int seasonId, Deadline budget) throws SQLException {
        boolean closed = jdbc.tx(budget, s -> s.update("UPDATE match_ranked_season SET state=?,rollover_stage=? WHERE season_id=? AND rollover_stage=?",
                RankedSeasonState.RANKED_SEASON_STATE_CLOSED_VALUE, DONE, seasonId, HONORS_GRANTED)) == 1;
        if (closed) {
            log.info("[ranked] season {} is closed", seasonId);
        }
        return closed;
    }

    /** 在一个事务里做收尾的一页：锁住赛季行，核对还在这一步，这一页的改动与进度一起提交。 */
    private boolean page(int seasonId, int stage, Deadline budget, PageWork work) throws SQLException {
        return jdbc.tx(budget, s -> {
            MatchRankedSeasonRow.Builder season = lock(s.connection(), seasonId).toBuilder();
            if (season.getRolloverStage() != stage) {
                return true; // 别的副本已经走到后面的步骤，回去重读赛季行
            }
            if (!work.run(s, season)) {
                return false;
            }
            db.updateFieldsByPk(s.connection(), season.build(), "rollover_cursor_high", "rollover_cursor_low", "ranked_player_count");
            return true;
        });
    }

    // ================================================================ 流派汇总

    /** 把入账时留在待了结行上的流派增量并进汇总，并完这一局才算彻底了结。从头到尾走一遍，中途新来的下一轮再并。 */
    void mergeFeaturedBuilds(Deadline budget) throws SQLException {
        long after = 0L;
        do {
            after = mergeFeaturedPage(after, budget);
        } while (after != 0L && left(budget));
    }

    /**
     * 并 {@code after} 之后的一页局，回这一页的最后一局；没有要并的回 0。
     *
     * <p>先锁最新的赛季行，同一时刻就只有一个副本在并：归属换手那一刻两个副本可能同时进来，一个还没有汇总行的流派，两边都会当成第一次
     * 出现，后写的盖掉先写的。锁序：赛季行 → 待了结行 → 汇总行 → 战报正文。
     */
    private long mergeFeaturedPage(long after, Deadline budget) throws SQLException {
        return jdbc.tx(budget, s -> {
            Connection c = s.connection();
            if (!RankedStore.lockLatestSeason(c)) {
                return 0L;
            }
            List<MatchRankedUnsettledRow> battles = db.findAll(c, MatchRankedUnsettledRow.class,
                    "battle_id>? AND OCTET_LENGTH(featured_builds)>0 ORDER BY battle_id LIMIT ? FOR UPDATE", PbMysql.uint64(after), BUILD_PAGE);
            if (battles.isEmpty()) {
                return 0L;
            }
            List<MatchRankedFeaturedBuildRow> deltas = new ArrayList<>();
            for (MatchRankedUnsettledRow battle : battles) {
                try {
                    deltas.addAll(MatchRankedFeaturedBuildList.parseFrom(battle.getFeaturedBuilds()).getBuildsList());
                } catch (InvalidProtocolBufferException e) {
                    throw new SQLException("corrupt featured builds of ranked battle " + Long.toUnsignedString(battle.getBattleId()), e);
                }
            }
            Map<BuildId, MatchRankedFeaturedBuildRow.Builder> totals = lockTotals(c, deltas);
            Set<BuildId> stored = Set.copyOf(totals.keySet());
            Object[] battleIds = battles.stream().map(battle -> PbMysql.uint64(battle.getBattleId())).toArray();
            Set<Long> reports = new HashSet<>(s.list("SELECT battle_id FROM match_battle_report WHERE battle_id IN" + rows(1, battleIds.length),
                    row -> AuthorityJdbc.u64(row, 1), battleIds));
            Map<Long, Long> reportRefs = fold(totals, deltas, reports);
            clearRemovedNames(c, totals);
            for (Map.Entry<BuildId, MatchRankedFeaturedBuildRow.Builder> total : totals.entrySet()) {
                if (stored.contains(total.getKey())) {
                    db.updateByPk(c, total.getValue().build());
                } else {
                    db.insert(c, total.getValue().build());
                }
            }
            s.update("DELETE FROM match_ranked_unsettled WHERE battle_id IN" + rows(1, battleIds.length), battleIds);
            BattleReportStore.adjustRefCounts(c, reportRefs);
            return battles.getLast().getBattleId();
        });
    }

    /** 锁住并读出这一页涉及的汇总行；还没有汇总行的流派不在里面。 */
    private Map<BuildId, MatchRankedFeaturedBuildRow.Builder> lockTotals(Connection c, List<MatchRankedFeaturedBuildRow> deltas) throws SQLException {
        List<Object> keys = new ArrayList<>();
        for (BuildId id : deltas.stream().map(RankedRollover::idOf).collect(Collectors.toCollection(java.util.LinkedHashSet::new))) {
            Collections.addAll(keys, id.seasonId(), id.buildKey());
        }
        Map<BuildId, MatchRankedFeaturedBuildRow.Builder> totals = new LinkedHashMap<>();
        for (MatchRankedFeaturedBuildRow total : db.findAll(c, MatchRankedFeaturedBuildRow.class,
                "(season_id,build_key) IN(" + rows(keys.size() / 2, 2) + ") FOR UPDATE", keys.toArray())) {
            totals.put(idOf(total), total.toBuilder());
        }
        return totals;
    }

    private static BuildId idOf(MatchRankedFeaturedBuildRow build) {
        return new BuildId(build.getSeasonId(), build.getBuildKey());
    }

    /**
     * 把一页局的增量加进汇总，还没有汇总行的流派就地补一条；返回战报正文引用数的增减。本局确有战报正文、代表玩家的分又不低于现任时
     * 才换代表战报：新的加一份引用护住正文，被换下的减一份。
     */
    private static Map<Long, Long> fold(Map<BuildId, MatchRankedFeaturedBuildRow.Builder> totals,
                                        List<MatchRankedFeaturedBuildRow> deltas, Set<Long> reports) {
        Map<Long, Long> reportRefs = new TreeMap<>(Long::compareUnsigned);
        for (MatchRankedFeaturedBuildRow delta : deltas) {
            MatchRankedFeaturedBuildRow.Builder total = totals.computeIfAbsent(idOf(delta), id -> MatchRankedFeaturedBuildRow.newBuilder()
                    .setSeasonId(id.seasonId())
                    .setBuildKey(id.buildKey())
                    .setSeasonSealId(delta.getSeasonSealId())
                    .setStarterPetTableId(delta.getStarterPetTableId())
                    .setCoreSkillIds(delta.getCoreSkillIds()));
            total.setAppearances(total.getAppearances() + delta.getAppearances())
                    .setWins(total.getWins() + delta.getWins())
                    .setHighTierWins(total.getHighTierWins() + delta.getHighTierWins())
                    .setUpdatedMs(Math.max(total.getUpdatedMs(), delta.getUpdatedMs()));
            if (delta.getFeaturedPlayerId() == 0L || !reports.contains(delta.getFeaturedBattleId())
                    || (total.getFeaturedBattleId() != 0L && delta.getFeaturedRatingCenti() < total.getFeaturedRatingCenti())) {
                continue;
            }
            reportRefs.merge(delta.getFeaturedBattleId(), 1L, Long::sum);
            if (total.getFeaturedBattleId() != 0L) {
                reportRefs.merge(total.getFeaturedBattleId(), -1L, Long::sum);
            }
            total.setFeaturedBattleId(delta.getFeaturedBattleId())
                    .setFeaturedPlayerId(delta.getFeaturedPlayerId())
                    .setFeaturedPlayerName(delta.getFeaturedPlayerName())
                    .setFeaturedRatingCenti(delta.getFeaturedRatingCenti())
                    .setFeaturedTeamSize(delta.getFeaturedTeamSize())
                    .setFeaturedTotalRounds(delta.getFeaturedTotalRounds());
        }
        return reportRefs;
    }

    /**
     * 去掉已经注销的代表玩家的名字：入账到合并平时隔几秒，合并停过就可能隔到他注销以后，增量里还带着他的名字。他的收尾清汇总表之前
     * 也先锁最新赛季行，本事务已经持有，所以普通读就够：谁先提交，后面的都看得见。
     */
    private static void clearRemovedNames(Connection c, Map<BuildId, MatchRankedFeaturedBuildRow.Builder> totals) throws SQLException {
        Set<Long> featured = totals.values().stream().map(MatchRankedFeaturedBuildRow.Builder::getFeaturedPlayerId)
                .filter(playerId -> playerId != 0L).collect(Collectors.toSet());
        if (featured.isEmpty()) {
            return;
        }
        Set<Long> present = PlayerRouteAuthority.readCurrentHomes(c, featured, LOOKUP_TIMEOUT_SECONDS).keySet();
        for (MatchRankedFeaturedBuildRow.Builder total : totals.values()) {
            if (!present.contains(total.getFeaturedPlayerId())) {
                total.setFeaturedPlayerName("");
            }
        }
    }

    // ================================================================ 公用

    private static boolean left(Deadline budget) {
        return budget.remainingMillis() >= PAGE_RESERVE_MS;
    }

    private MatchRankedSeasonRow lock(Connection c, int seasonId) throws SQLException {
        return db.findOneByPkForUpdate(c, MatchRankedSeasonRow.newBuilder().setSeasonId(seasonId).build())
                .orElseThrow(() -> new SQLException("ranked season row is missing: " + seasonId));
    }

    /** 从一步推进到下一步，翻页进度清零给下一步用；已经被别的副本推进过就什么都不改，回 false。 */
    private static boolean advance(AuthorityJdbc.Session s, int seasonId, int from, int to) throws SQLException {
        return s.update("UPDATE match_ranked_season SET rollover_stage=?,rollover_cursor_high=0,rollover_cursor_low=0 WHERE season_id=? AND rollover_stage=?",
                to, seasonId, from) == 1;
    }

    private boolean finish(int seasonId, int from, int to, Deadline budget) throws SQLException {
        boolean advanced = jdbc.tx(budget, s -> advance(s, seasonId, from, to));
        if (advanced) {
            log.info("[ranked] season {} finished rollover stage {}", seasonId, to);
        }
        return advanced;
    }

    /** {@code rows(2, 3)} = {@code (?,?,?),(?,?,?)}。 */
    private static String rows(int count, int columns) {
        return String.join(",", Collections.nCopies(count, "(" + String.join(",", Collections.nCopies(columns, "?")) + ")"));
    }
}
