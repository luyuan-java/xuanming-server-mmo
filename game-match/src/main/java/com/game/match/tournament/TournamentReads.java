package com.game.match.tournament;

import static com.game.match.tournament.TournamentSql.DISBANDED;
import static com.game.match.tournament.TournamentSql.DRAFT;
import static com.game.match.tournament.TournamentSql.FINISHED;
import static com.game.match.tournament.TournamentSql.INVITE_PENDING;
import static com.game.match.tournament.TournamentSql.IN_BATTLE;
import static com.game.match.tournament.TournamentSql.PHASE_KNOCKOUT;
import static com.game.match.tournament.TournamentSql.PHASE_QUALIFIER;
import static com.game.match.tournament.TournamentSql.QUALIFIER;
import static com.game.match.tournament.TournamentSql.REGISTERED;
import static com.game.match.tournament.TournamentSql.SETTLED;
import static com.game.match.tournament.TournamentSql.TALLY_CHEER;
import static com.game.match.tournament.TournamentSql.TALLY_PREDICT_A;
import static com.game.match.tournament.TournamentSql.TALLY_PREDICT_B;
import static com.game.match.tournament.TournamentSql.TALLY_REGISTERED;
import static com.game.match.tournament.TournamentSql.bracketSquadIds;
import static com.game.match.tournament.TournamentSql.gameBattleIds;
import static com.game.match.tournament.TournamentSql.list;
import static com.game.match.tournament.TournamentSql.marks;
import static com.game.match.tournament.TournamentSql.members;
import static com.game.match.tournament.TournamentSql.number;
import static com.game.match.tournament.TournamentSql.one;
import static com.game.match.tournament.TournamentSql.squad;
import static com.game.match.tournament.TournamentSql.squadIdOf;
import static com.game.match.tournament.TournamentSql.squadsById;
import static com.game.match.tournament.TournamentSql.tallySums;

import com.game.match.feature.pb.MatchTournamentInviteRow;
import com.game.match.feature.pb.MatchTournamentMatchRow;
import com.game.match.feature.pb.MatchTournamentMemberRow;
import com.game.match.feature.pb.MatchTournamentPredictionRow;
import com.game.match.feature.pb.MatchTournamentPredictorRow;
import com.game.match.feature.pb.MatchTournamentRewardRow;
import com.game.match.feature.pb.MatchTournamentSeasonRow;
import com.game.match.feature.pb.MatchTournamentSquadRow;
import com.game.match.spectate.ShortCache;
import com.game.proto.match.GetTournamentHighlightsResponse;
import com.game.proto.match.GetTournamentOverviewResponse;
import com.game.proto.match.GetTournamentPredictionBoardResponse;
import com.game.proto.match.ListTournamentStandingsResponse;
import com.game.proto.match.TournamentHighlightEntry;
import com.game.proto.match.TournamentInviteView;
import com.game.proto.match.TournamentMatchView;
import com.game.proto.match.TournamentPredictionEntryView;
import com.game.proto.match.TournamentPredictionRankEntry;
import com.game.proto.match.TournamentSeasonView;
import com.game.proto.match.TournamentSquadView;
import com.game.table.MatchErrorTip;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 群仙问道赛的只读页面：总览、积分榜与对阵树、问道榜、名局录。读库出错一律报错，不把半截数据当完整的回给客户端。
 *
 * <p>助威数、预测人数、已报名队数走副本内一秒缓存：热门的一页同一瞬间有几千人在看，每个副本每秒至多为它回库一次，
 * 同时来的请求等同一次回库；回库失败一起报错。
 */
final class TournamentReads {

    /** 报名期与海选期的积分榜最多列到第几名。 */
    private static final int STANDINGS_CAP = 10_000;
    private static final int STANDINGS_PAGE = 20;
    private static final int STANDINGS_PAGE_MAX = 50;
    private static final int FEATURED_MATCHES = 10;
    private static final int REWARD_HISTORY = 50;
    private static final int HALL_OF_FAME = 20;
    static final int BOARD_SIZE = 50;
    private static final int HIGHLIGHTS = 10;

    private record TallyKey(int seasonId, int kind, List<Long> subjects) {
    }

    private final TournamentSql sql;
    private final TournamentTables tables;
    private final TournamentViews views;
    private final TournamentSeasons seasons;
    private final ShortCache<TallyKey, Map<Long, Integer>> tallies;

    TournamentReads(TournamentSql sql, TournamentTables tables, TournamentViews views, TournamentSeasons seasons) {
        this.sql = sql;
        this.tables = tables;
        this.views = views;
        this.seasons = seasons;
        this.tallies = new ShortCache<>(1_000, 20_000, sql::now);
    }

    /** 一批对象的计数，没有计数的不在结果里。回源要另借一条连接，所以只在主查询的连接还掉以后调：一人占两条会把连接池互相等死。 */
    private Map<Long, Integer> tallies(int seasonId, int kind, List<Long> subjects) throws SQLException {
        if (subjects.isEmpty()) {
            return Map.of();
        }
        try {
            return tallies.get(new TallyKey(seasonId, kind, subjects), () -> sql.read(c -> tallySums(c, seasonId, kind, subjects)));
        } catch (ExecutionException e) {
            throw e.getCause() instanceof SQLException sqlError ? sqlError : new SQLException(e.getCause());
        }
    }

    private int registered(int seasonId) throws SQLException {
        return tallies(seasonId, TALLY_REGISTERED, List.of((long) seasonId)).getOrDefault((long) seasonId, 0);
    }

    /** 指定的一届，0 是当前赛季。 */
    private MatchTournamentSeasonRow season(Connection c, int seasonId, long now) throws SQLException {
        MatchTournamentSeasonRow season = seasonId == 0 ? seasons.ensure(c, now) : TournamentSql.season(c, seasonId);
        if (season == null) {
            throw TournamentStore.reject(MatchErrorTip.match_error.kMatchTournamentSquadNotFound_VALUE);
        }
        return season;
    }

    /** 已报名队数由调用方读完再填。 */
    private TournamentSeasonView seasonView(Connection c, MatchTournamentSeasonRow season) throws SQLException {
        return views.season(season, 0).setCheerWindowOpen(seasons.cheerWindowOpen(c, season)).build();
    }

    TournamentSeasonView currentSeason() throws SQLException {
        TournamentSeasonView view = sql.read(c -> seasonView(c, seasons.ensure(c, sql.now())));
        return view.toBuilder().setRegisteredSquadCount(registered(view.getSeasonId())).build();
    }

    // ---- 总览 ----

    GetTournamentOverviewResponse overview(long playerId, boolean includeHistory) throws SQLException {
        long now = sql.now();
        GetTournamentOverviewResponse.Builder resp = GetTournamentOverviewResponse.newBuilder()
                .addAllRewardTiers(tables.rewardTierViews()).setServerTimeMs(now);
        sql.read(c -> {
            MatchTournamentSeasonRow season = seasons.ensure(c, now);
            int seasonId = season.getSeasonId();
            resp.setCurrentSeason(seasonView(c, season));
            long mySquadId = squadIdOf(c, seasonId, playerId);
            List<MatchTournamentInviteRow> invites = list(c, MatchTournamentInviteRow.class,
                    "invitee_player_id=? AND state=? AND expires_ms>? ORDER BY created_ms DESC LIMIT ?", playerId, INVITE_PENDING, now,
                    TournamentStore.PENDING_INVITE_CAP).stream().filter(i -> i.getSeasonId() == seasonId).toList();
            MatchTournamentMatchRow active = mySquadId == 0L ? null : activeMatch(c, seasonId, mySquadId);
            List<MatchTournamentMatchRow> featured = featuredMatches(c, seasonId);
            long cheered = number(c, "SELECT squad_id FROM match_tournament_cheer WHERE season_id=? AND player_id=?", seasonId, playerId);
            Map<Long, MatchTournamentSquadRow> squads = squadsById(c, Stream.of(Stream.of(mySquadId, cheered),
                            invites.stream().map(MatchTournamentInviteRow::getSquadId),
                            Stream.concat(Stream.ofNullable(active), featured.stream()).flatMap(m -> Stream.of(m.getSquadAId(), m.getSquadBId())))
                    .flatMap(ids -> ids).filter(id -> id != 0L).collect(Collectors.toSet()));

            MatchTournamentSquadRow mine = squads.get(mySquadId);
            if (mine != null) {
                resp.setMySquad(TournamentViews.squadInStage(season.getStage(), mine, members(c, mySquadId)));
            }
            Map<Long, String> inviters = names(c, seasonId, invites.stream().map(MatchTournamentInviteRow::getInviterPlayerId).distinct().toList());
            for (MatchTournamentInviteRow invite : invites) {
                MatchTournamentSquadRow squad = squads.get(invite.getSquadId());
                if (squad != null && squad.getState() == DRAFT) {
                    resp.addPendingInvites(TournamentInviteView.newBuilder().setSquadId(invite.getSquadId()).setSeasonId(seasonId)
                            .setSquadName(squad.getName()).setInviterPlayerId(invite.getInviterPlayerId())
                            .setInviterName(inviters.getOrDefault(invite.getInviterPlayerId(), "")).setCurrentMemberCount(squad.getMemberCount())
                            .setRosterMaxSize(season.getRosterMaxSize()).setCreatedMs(invite.getCreatedMs()).setExpiresMs(invite.getExpiresMs()));
                }
            }
            if (active != null) {
                resp.setMyActiveMatch(views.match(active, squads, gameBattleIds(c, active.getMatchId())));
            }
            for (MatchTournamentMatchRow m : featured) {
                resp.addFeaturedMatches(views.match(m, squads, gameBattleIds(c, m.getMatchId())));
            }
            if (cheered != 0L) {
                resp.setMyCheeredSquadId(cheered);
                if (squads.containsKey(cheered)) {
                    resp.setMyCheeredSquadName(squads.get(cheered).getName());
                }
            }
            for (MatchTournamentRewardRow reward : includeHistory
                    ? list(c, MatchTournamentRewardRow.class, "player_id=? ORDER BY season_id DESC, tier_kind LIMIT ?", playerId, REWARD_HISTORY)
                    : list(c, MatchTournamentRewardRow.class, "player_id=? AND season_id=? ORDER BY tier_kind", playerId, seasonId)) {
                resp.addMyRewards(TournamentViews.reward(reward));
            }
            if (includeHistory) {
                for (MatchTournamentSeasonRow past : list(c, MatchTournamentSeasonRow.class,
                        "stage=? AND champion_squad_id>0 ORDER BY season_id DESC LIMIT ?", SETTLED, HALL_OF_FAME)) {
                    resp.addHallOfFame(views.season(past, 0));
                }
            }
            return null;
        });
        int seasonId = resp.getCurrentSeason().getSeasonId();
        resp.getCurrentSeasonBuilder().setRegisteredSquadCount(registered(seasonId));
        if (resp.hasMySquad()) {
            resp.setMySquad(withCheers(resp.getMySquad(), tallies(seasonId, TALLY_CHEER, List.of(resp.getMySquad().getSquadId()))));
        }
        return resp.build();
    }

    private static TournamentSquadView withCheers(TournamentSquadView squad, Map<Long, Integer> cheers) {
        return squad.toBuilder().setCheerCount(cheers.getOrDefault(squad.getSquadId(), 0)).build();
    }

    private static Map<Long, String> names(Connection c, int seasonId, List<Long> players) throws SQLException {
        return players.isEmpty() ? Map.of() : list(c, MatchTournamentMemberRow.class, "season_id=? AND player_id IN(" + marks(players.size()) + ")", seasonId, players)
                .stream().collect(Collectors.toMap(MatchTournamentMemberRow::getPlayerId, MatchTournamentMemberRow::getPlayerName));
    }

    /** 本队此刻的对局：淘汰赛先于海选、海选先于热身，同阶段取轮次靠后的。本队可能在 A 位也可能在 B 位，两边各走一条索引，各取一场再比。 */
    private static MatchTournamentMatchRow activeMatch(Connection c, int seasonId, long squadId) throws SQLException {
        String order = " AND state IN(1,2,3,7) ORDER BY CASE phase WHEN 2 THEN 3 WHEN 1 THEN 2 ELSE 1 END DESC, round_index DESC, match_id DESC LIMIT 1";
        return Stream.of(one(c, MatchTournamentMatchRow.class, "season_id=? AND squad_a_id=?" + order, seasonId, squadId),
                        one(c, MatchTournamentMatchRow.class, "season_id=? AND squad_b_id=?" + order, seasonId, squadId))
                .filter(m -> m != null)
                .max(Comparator.comparingInt((MatchTournamentMatchRow m) -> m.getPhase() == PHASE_KNOCKOUT ? 3 : m.getPhase() == PHASE_QUALIFIER ? 2 : 1)
                        .thenComparingInt(MatchTournamentMatchRow::getRoundIndex)
                        .thenComparing(MatchTournamentMatchRow::getMatchId, Long::compareUnsigned))
                .orElse(null);
    }

    /**
     * 正在打的精选观战局：淘汰赛按轮次从后往前，不足 {@value #FEATURED_MATCHES} 场再从在打的海选局里补，热身不算。分两条有界查询：海选同时在打的可能上万场，
     * 不能整片排序；海选的对局号是打散的，按号倒序取等于随取几场。
     */
    private static List<MatchTournamentMatchRow> featuredMatches(Connection c, int seasonId) throws SQLException {
        List<MatchTournamentMatchRow> out = new ArrayList<>(list(c, MatchTournamentMatchRow.class,
                "season_id=? AND phase=? AND state=? ORDER BY round_index DESC, slot_index LIMIT ?", seasonId, PHASE_KNOCKOUT, IN_BATTLE, FEATURED_MATCHES));
        if (out.size() < FEATURED_MATCHES) {
            out.addAll(list(c, MatchTournamentMatchRow.class, "season_id=? AND phase=? AND state=? ORDER BY match_id DESC LIMIT ?",
                    seasonId, PHASE_QUALIFIER, IN_BATTLE, FEATURED_MATCHES - out.size()));
        }
        return out;
    }

    // ---- 积分榜与对阵树 ----

    /**
     * 淘汰赛期以后榜首那几支（对阵树里的队）的次序：已定冠亚军 → 还在打的按种子 → 已出局的按名次。还在打的队名次只会比已出局的好；唯一例外是决赛先于
     * 季军战打完，这时还在打的只剩季军战双方，排在冠亚军之后。进了对阵树的队因此总在榜首连成一片，客户端把晋级线画在最后一支之后。
     */
    static final Comparator<MatchTournamentSquadRow> BRACKET_ORDER = Comparator.comparingInt(TournamentReads::band)
            .thenComparingInt(s -> band(s) == 1 ? s.getSeedRank() : 0)
            .thenComparingInt(MatchTournamentSquadRow::getFinalRank)
            .thenComparing(MatchTournamentSquadRow::getStandingsKey, Long::compareUnsigned)
            .thenComparing(MatchTournamentSquadRow::getSquadId, Long::compareUnsigned);

    private static int band(MatchTournamentSquadRow s) {
        if (s.getFinalRank() == 1 || s.getFinalRank() == 2) {
            return 0;
        }
        if (s.getFinalRank() == 0) {
            return s.getSeedRank() > 0 && s.getState() == REGISTERED ? 1 : 3;
        }
        return 2;
    }

    ListTournamentStandingsResponse standings(int requestedSeason, long playerId, int requestedPage, int requestedSize) throws SQLException {
        long page = Math.max(1L, Integer.toUnsignedLong(requestedPage));
        int size = requestedSize == 0 ? STANDINGS_PAGE : (int) Math.min(STANDINGS_PAGE_MAX, Integer.toUnsignedLong(requestedSize));
        long offset = (page - 1) * size;
        long now = sql.now();
        // 名次序的总数要先知道已报名队数，它走缓存、要在借主连接之前读
        int seasonId = requestedSeason != 0 ? requestedSeason : sql.read(c -> seasons.ensure(c, now)).getSeasonId();
        int registered = registered(seasonId);
        ListTournamentStandingsResponse.Builder resp = ListTournamentStandingsResponse.newBuilder().setServerTimeMs(now);
        sql.read(c -> {
            MatchTournamentSeasonRow season = season(c, seasonId, now);
            resp.setSeason(seasonView(c, season).toBuilder().setRegisteredSquadCount(registered));
            List<MatchTournamentMatchRow> knockout = list(c, MatchTournamentMatchRow.class,
                    "season_id=? AND phase=? ORDER BY round_index, slot_index", seasonId, PHASE_KNOCKOUT);
            Map<Long, MatchTournamentSquadRow> bracket = squadsById(c, bracketSquadIds(c, seasonId));
            for (MatchTournamentSquadRow s : page(c, season, registered, bracket.values(), offset, size, resp)) {
                resp.addStandings(TournamentViews.squad(s, members(c, s.getSquadId())));
            }
            Map<Long, Long> picks = new HashMap<>();
            if (playerId != 0L) {
                MatchTournamentSquadRow mine = squad(c, squadIdOf(c, seasonId, playerId));
                if (mine != null && mine.getState() != DRAFT && mine.getState() != DISBANDED) {
                    resp.setMySquad(TournamentViews.squadInStage(season.getStage(), mine, members(c, mine.getSquadId())));
                }
                for (MatchTournamentPredictionRow p : list(c, MatchTournamentPredictionRow.class, "season_id=? AND player_id=?", seasonId, playerId)) {
                    picks.put(p.getMatchId(), p.getPredictedSquadId());
                }
            }
            for (MatchTournamentMatchRow m : knockout) {
                resp.addKnockoutBracket(views.match(m, bracket, gameBattleIds(c, m.getMatchId())).toBuilder()
                        .setMyPredictedSquadId(picks.getOrDefault(m.getMatchId(), 0L)));
            }
            return null;
        });
        fillTallies(seasonId, resp);
        return resp.build();
    }

    private void fillTallies(int seasonId, ListTournamentStandingsResponse.Builder resp) throws SQLException {
        Map<Long, Integer> cheers = tallies(seasonId, TALLY_CHEER, resp.getStandingsList().stream().map(TournamentSquadView::getSquadId).toList());
        resp.getStandingsBuilderList().forEach(s -> s.setCheerCount(cheers.getOrDefault(s.getSquadId(), 0)));
        if (resp.hasMySquad()) {
            resp.setMySquad(withCheers(resp.getMySquad(), tallies(seasonId, TALLY_CHEER, List.of(resp.getMySquad().getSquadId()))));
        }
        List<Long> matches = resp.getKnockoutBracketList().stream().map(TournamentMatchView::getMatchId).toList();
        Map<Long, Integer> forA = tallies(seasonId, TALLY_PREDICT_A, matches);
        Map<Long, Integer> forB = tallies(seasonId, TALLY_PREDICT_B, matches);
        resp.getKnockoutBracketBuilderList().forEach(m -> m.setPredictCountA(forA.getOrDefault(m.getMatchId(), 0))
                .setPredictCountB(forB.getOrDefault(m.getMatchId(), 0)));
    }

    /** 这一页的队，并填上总数。每页顺着按名次排的索引读，不读整季再排序（整季可能上百万支队）。 */
    private static List<MatchTournamentSquadRow> page(Connection c, MatchTournamentSeasonRow season, int registered,
                                                      Collection<MatchTournamentSquadRow> bracket, long offset, int size,
                                                      ListTournamentStandingsResponse.Builder resp) throws SQLException {
        int seasonId = season.getSeasonId();
        if (season.getStage() <= QUALIFIER) {
            int total = Math.min(registered, STANDINGS_CAP);
            resp.setTotalSquads(total);
            return offset >= total ? List.of() : list(c, MatchTournamentSquadRow.class,
                    "season_id=? AND state=? ORDER BY standings_key, squad_id LIMIT ? OFFSET ?", seasonId, REGISTERED, (int) Math.min(size, total - offset), (int) offset);
        }
        // 先是对阵树里的队，再是对阵树以外定了名次的队：后者的名次从对阵树规模往下连号，按名次区间直接取，不用 OFFSET。
        // 没打满保底场次的队、没办成淘汰赛的赛季都没有名次，不上榜
        int total = season.getKnockoutTeamCount() > 0 ? Math.max(season.getKnockoutRankedCount(), bracket.size()) : bracket.size();
        resp.setTotalSquads(total);
        long end = Math.min(offset + size, total);
        List<MatchTournamentSquadRow> out = new ArrayList<>(bracket.stream().sorted(BRACKET_ORDER).skip(offset).limit(Math.max(0L, end - offset)).toList());
        long from = Math.max(offset, bracket.size()) + 1;
        if (from <= end) {
            out.addAll(list(c, MatchTournamentSquadRow.class, "season_id=? AND final_rank BETWEEN ? AND ? ORDER BY final_rank, squad_id", seasonId, from, end));
        }
        return out;
    }

    // ---- 问道榜 ----

    /** 问道榜前 {@value #BOARD_SIZE} 名与本人的预测明细。本人不在前 {@value #BOARD_SIZE} 名里名次记 0，不为一个名次去数前面的上百万人。 */
    GetTournamentPredictionBoardResponse predictionBoard(int requestedSeason, long playerId) throws SQLException {
        long now = sql.now();
        return sql.read(c -> {
            int seasonId = season(c, requestedSeason, now).getSeasonId();
            GetTournamentPredictionBoardResponse.Builder resp = GetTournamentPredictionBoardResponse.newBuilder()
                    .setSeasonId(seasonId).setMinHitsForReward(tables.predictionMinHits()).setServerTimeMs(now);
            for (MatchTournamentPredictorRow p : list(c, MatchTournamentPredictorRow.class,
                    "season_id=? ORDER BY board_key, player_id LIMIT ?", seasonId, BOARD_SIZE)) {
                int rank = resp.getTopPredictorsCount() + 1;
                resp.addTopPredictors(TournamentPredictionRankEntry.newBuilder().setRank(rank).setPlayerId(p.getPlayerId()).setPlayerName(p.getPlayerName())
                        .setTotalPredictions(p.getTotalPredictions()).setHitCount(p.getHitCount()).setTotalPoints(p.getTotalPoints()));
                if (p.getPlayerId() == playerId) {
                    resp.setMyRank(rank);
                }
            }
            if (playerId != 0L) {
                myPredictions(c, seasonId, playerId, resp);
            }
            return resp.build();
        });
    }

    private static void myPredictions(Connection c, int seasonId, long playerId, GetTournamentPredictionBoardResponse.Builder resp) throws SQLException {
        MatchTournamentPredictorRow me = one(c, MatchTournamentPredictorRow.class, "season_id=? AND player_id=?", seasonId, playerId);
        if (me == null) {
            return;
        }
        resp.setMyHitCount(me.getHitCount()).setMyTotalPoints(me.getTotalPoints());
        Map<Long, MatchTournamentMatchRow> matches = list(c, MatchTournamentMatchRow.class, "season_id=? AND phase=?", seasonId, PHASE_KNOCKOUT)
                .stream().collect(Collectors.toMap(MatchTournamentMatchRow::getMatchId, m -> m));
        Map<Long, MatchTournamentSquadRow> bracket = squadsById(c, bracketSquadIds(c, seasonId));
        for (MatchTournamentPredictionRow p : list(c, MatchTournamentPredictionRow.class,
                "season_id=? AND player_id=? ORDER BY round_index, match_id", seasonId, playerId)) {
            TournamentPredictionEntryView.Builder entry = TournamentPredictionEntryView.newBuilder().setMatchId(p.getMatchId()).setRoundIndex(p.getRoundIndex())
                    .setIsThirdPlace(p.getIsThirdPlace()).setPredictedSquadId(p.getPredictedSquadId()).setResultState(p.getResultState())
                    .setEarnedPoints(p.getEarnedPoints()).setUpdatedMs(p.getUpdatedMs());
            MatchTournamentMatchRow m = matches.get(p.getMatchId());
            if (m != null) {
                entry.setSlotIndex(m.getSlotIndex()).setSquadAId(m.getSquadAId()).setSquadAName(name(bracket, m.getSquadAId()))
                        .setSquadBId(m.getSquadBId()).setSquadBName(name(bracket, m.getSquadBId())).setWinnerSquadId(m.getWinnerSquadId());
            }
            resp.addMyPredictions(entry);
        }
    }

    private static String name(Map<Long, MatchTournamentSquadRow> squads, long squadId) {
        MatchTournamentSquadRow squad = squads.get(squadId);
        return squad == null ? "" : squad.getName();
    }

    // ---- 名局录 ----

    private record Highlight(MatchTournamentMatchRow match, TournamentRules.HighlightClass kind, List<Long> gameIds) {
    }

    /** 本季打完的淘汰赛里挑出的名局，按看点、最有价值分、完赛时刻排，至多 {@value #HIGHLIGHTS} 场。没开公开回放就是空的。 */
    GetTournamentHighlightsResponse highlights(int requestedSeason) throws SQLException {
        long now = sql.now();
        return sql.read(c -> {
            MatchTournamentSeasonRow season = season(c, requestedSeason, now);
            GetTournamentHighlightsResponse.Builder resp = GetTournamentHighlightsResponse.newBuilder().setSeasonId(season.getSeasonId()).setServerTimeMs(now);
            if (!tables.rule().getPublicKnockoutReplay()) {
                return resp.build();
            }
            // 决赛轮按对阵树规模定：按已打完的最大轮次算的话，打到一半时刚打完的半决赛会被标成决赛
            int finalRound = TournamentRules.totalKnockoutRounds(season.getKnockoutTeamCount());
            List<Highlight> found = new ArrayList<>();
            for (MatchTournamentMatchRow m : list(c, MatchTournamentMatchRow.class, "season_id=? AND phase=? AND state=?",
                    season.getSeasonId(), PHASE_KNOCKOUT, FINISHED)) {
                List<Long> gameIds = gameBattleIds(c, m.getMatchId());
                if (m.getBattleId() != 0L || !gameIds.isEmpty()) {
                    found.add(new Highlight(m, TournamentRules.classifyHighlightTag(m.getIsThirdPlace(), m.getRoundIndex(), finalRound,
                            m.getBestOf(), m.getWinsA(), m.getWinsB()), gameIds));
                }
            }
            Map<Long, MatchTournamentSquadRow> bracket = squadsById(c, bracketSquadIds(c, season.getSeasonId()));
            found.stream().sorted(Comparator.comparingInt((Highlight h) -> h.kind().priority())
                            .thenComparing(h -> h.match().getMvpScore(), Comparator.reverseOrder())
                            .thenComparing(h -> h.match().getFinishedMs(), Comparator.reverseOrder())
                            .thenComparing(h -> h.match().getMatchId(), Long::compareUnsigned))
                    .limit(HIGHLIGHTS)
                    .forEach(h -> resp.addHighlights(TournamentHighlightEntry.newBuilder().setTagValue(h.kind().tag())
                            .setMatch(views.match(h.match(), bracket, h.gameIds()))));
            return resp.build();
        });
    }
}
