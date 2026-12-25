package com.game.match.tournament;

import static com.game.match.tournament.TournamentSql.BYE;
import static com.game.match.tournament.TournamentSql.DB;
import static com.game.match.tournament.TournamentSql.DISBANDED;
import static com.game.match.tournament.TournamentSql.DRAFT;
import static com.game.match.tournament.TournamentSql.ELIMINATED;
import static com.game.match.tournament.TournamentSql.FINISHED;
import static com.game.match.tournament.TournamentSql.FORFEIT;
import static com.game.match.tournament.TournamentSql.GATE_PAIRING;
import static com.game.match.tournament.TournamentSql.GATE_SPECTATOR;
import static com.game.match.tournament.TournamentSql.INTERMISSION;
import static com.game.match.tournament.TournamentSql.IN_BATTLE;
import static com.game.match.tournament.TournamentSql.KNOCKOUT;
import static com.game.match.tournament.TournamentSql.PHASE_KNOCKOUT;
import static com.game.match.tournament.TournamentSql.PHASE_QUALIFIER;
import static com.game.match.tournament.TournamentSql.PHASE_WARMUP;
import static com.game.match.tournament.TournamentSql.QUALIFIER;
import static com.game.match.tournament.TournamentSql.READY;
import static com.game.match.tournament.TournamentSql.REGISTERED;
import static com.game.match.tournament.TournamentSql.REGISTRATION;
import static com.game.match.tournament.TournamentSql.SETTLED;
import static com.game.match.tournament.TournamentSql.TALLY_REGISTERED;
import static com.game.match.tournament.TournamentSql.WAITING;
import static com.game.match.tournament.TournamentSql.addTally;
import static com.game.match.tournament.TournamentSql.exec;
import static com.game.match.tournament.TournamentSql.expireInvites;
import static com.game.match.tournament.TournamentSql.latestSeason;
import static com.game.match.tournament.TournamentSql.list;
import static com.game.match.tournament.TournamentSql.lockAllGates;
import static com.game.match.tournament.TournamentSql.lockSeason;
import static com.game.match.tournament.TournamentSql.marks;
import static com.game.match.tournament.TournamentSql.numbers;
import static com.game.match.tournament.TournamentSql.rowMarks;
import static com.game.match.tournament.TournamentSql.season;
import static com.game.match.tournament.TournamentSql.squadsById;

import com.game.match.feature.pb.MatchTournamentCheerRow;
import com.game.match.feature.pb.MatchTournamentMatchRow;
import com.game.match.feature.pb.MatchTournamentMemberRow;
import com.game.match.feature.pb.MatchTournamentPredictionRow;
import com.game.match.feature.pb.MatchTournamentPredictorRow;
import com.game.match.feature.pb.MatchTournamentSeasonRow;
import com.game.match.feature.pb.MatchTournamentSquadRow;
import com.game.match.rating.RatingSqlErrors;
import com.game.proto.match.TournamentRewardDeliveryState;
import com.game.table.TournamentRewardTable;
import com.game.table.TournamentRuleTable;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

/**
 * 赛季推进：报名 → 海选 → 淘汰赛 → 结算 → 下一届。切阶段只做有界的事；整季的扫尾与结算（草稿队转正或作废、给对阵树以外的队定名次、
 * 结算预测、发奖）分批做，每批一笔短事务，进度记在库里，换了负责推进的副本接着做。小赛季一拍做完，大赛季几拍做完。
 */
final class TournamentSeasons {

    /** 对外按 {@code kMatchTournamentMatchNotReady} 说；驱动下一拍再试。 */
    static final class GamesInFlightException extends RuntimeException {
        GamesInFlightException() {
            super("tournament games are still in flight", null, false, false);
        }
    }

    static final long DAY_MS = Duration.ofDays(1).toMillis();
    /** 一笔扫尾事务处理多少行。 */
    static final int SWEEP_BATCH = 500;
    /** 一次推进每种扫尾至多几批（一批都没做时至少做一批）。 */
    private static final int SWEEP_BATCHES_PER_CALL = 20;
    /** 一次推进各种扫尾合计的时间：驱动一拍还要放回超时的开局、接回局间开局、海选配对，淘汰赛期的发奖不能占满一拍。 */
    private static final long SWEEP_BUDGET_NS = Duration.ofSeconds(4).toNanos();
    /** 对阵树至多 16 强正赛 15 场加季军战 1 场。 */
    private static final int MAX_BRACKET_MATCHES = 16;

    private final TournamentSql sql;
    private final TournamentTables tables;
    private final TournamentResults results;

    TournamentSeasons(TournamentSql sql, TournamentTables tables, TournamentResults results) {
        this.sql = sql;
        this.tables = tables;
        this.results = results;
    }

    private MatchTournamentSeasonRow fresh(int seasonId, long startMs) {
        TournamentRuleTable rule = tables.rule();
        long qualifier = startMs + rule.getRegistrationDays() * DAY_MS;
        long knockout = qualifier + rule.getQualifierDays() * DAY_MS;
        long settle = knockout + rule.getKnockoutDays() * DAY_MS;
        return MatchTournamentSeasonRow.newBuilder()
                .setSeasonId(seasonId).setSeasonKey("ts" + seasonId).setRuleVersion(rule.getRuleVersion()).setStage(REGISTRATION)
                .setRegistrationStartMs(startMs).setQualifierStartMs(qualifier).setKnockoutStartMs(knockout)
                .setSettleStartMs(settle).setEndMs(settle + rule.getSettleDisplayDays() * DAY_MS)
                .setBattleTeamSize(rule.getBattleTeamSize()).setRosterMaxSize(rule.getRosterMaxSize()).setUpdatedMs(startMs)
                .build();
    }

    /** 当前赛季；一届都没有就开第一届。 */
    MatchTournamentSeasonRow ensure(Connection c, long stamp) throws SQLException {
        MatchTournamentSeasonRow latest = latestSeason(c);
        if (latest != null) {
            return latest;
        }
        MatchTournamentSeasonRow first = fresh(1, stamp);
        try {
            DB.insert(c, first);
            return first;
        } catch (SQLException e) {
            if (!RatingSqlErrors.isDuplicateKey(e)) {
                throw e;
            }
            return season(c, 1);
        }
    }

    /**
     * 本季现在收不收免费助威，助威入口与下发给客户端的 {@code cheer_window_open} 是同一个判定：报名期、海选期收；淘汰赛期只在办了淘汰赛、
     * 结算没开工、对阵树没有一局开打时收（排对阵树时定下的轮空不算）。助威猜的是谁进四强，开打以后结果渐渐明朗，再收就成了白拿纪念礼。
     */
    boolean cheerWindowOpen(Connection c, MatchTournamentSeasonRow season) throws SQLException {
        if (!tables.rule().getEnabled()) {
            return false;
        }
        return switch (season.getStage()) {
            case REGISTRATION, QUALIFIER -> true;
            case KNOCKOUT -> season.getSettleStep() == 0 && season.getKnockoutTeamCount() > 0
                    && numbers(c, "SELECT match_id FROM match_tournament_match WHERE season_id=? AND phase=? AND state IN(?,?,?,?,?) LIMIT 1",
                            season.getSeasonId(), PHASE_KNOCKOUT, READY, IN_BATTLE, FINISHED, FORFEIT, INTERMISSION).isEmpty();
            default -> false;
        };
    }

    /** 往前推进一步。{@code nowOverrideMs} 非零按那一刻推进（GM）；{@code ids} 是永久号发号器，只在事务外取。 */
    void advance(long nowOverrideMs, LongSupplier ids) throws SQLException {
        long stamp = nowOverrideMs != 0L ? nowOverrideMs : sql.now();
        MatchTournamentSeasonRow cur = sql.inTx(c -> ensure(c, stamp));
        int id = cur.getSeasonId();
        long until = System.nanoTime() + SWEEP_BUDGET_NS;
        switch (cur.getStage()) {
            case REGISTRATION -> {
                if (stamp >= cur.getQualifierStartMs()) {
                    toQualifier(id, stamp);
                    sweepDraftSquads(id, stamp, until);
                }
            }
            case QUALIFIER -> {
                // 报名截止时的草稿队都处理完（转已报名或作废）才能切淘汰赛
                if (sweepDraftSquads(id, stamp, until) && stamp >= cur.getKnockoutStartMs()) {
                    toKnockout(id, stamp, take(ids, MAX_BRACKET_MATCHES));
                    sweepKnockoutRanks(id, stamp, until);
                }
            }
            case KNOCKOUT -> {
                boolean ranked = sweepKnockoutRanks(id, stamp, until);
                results.resolveOverdue(cur, stamp);
                if (settlePredictions(cur, stamp, until) && ranked && readyToSettle(cur, stamp)) {
                    settle(cur, stamp, ids, until);
                }
            }
            case SETTLED -> {
                if (stamp >= cur.getEndMs()) {
                    openNext(id, stamp);
                }
            }
            default -> {
            }
        }
    }

    private void settle(MatchTournamentSeasonRow cur, long stamp, LongSupplier ids, long until) throws SQLException {
        if (cur.getSettleStep() == 0) {
            beginSettlement(cur.getSeasonId(), stamp);
            // 开工以后不再有新的预测落库；上一次结算预测之后、开工之前落库的在这里结完，神机竞猜礼才按全集发
            if (!settlePredictions(cur, stamp, until)) {
                return;
            }
        }
        drain(until, () -> settleBatch(cur.getSeasonId(), stamp, take(ids, SWEEP_BATCH)));
    }

    private static long[] take(LongSupplier ids, int count) {
        return LongStream.generate(ids).limit(count).toArray();
    }

    @FunctionalInterface
    private interface Batch {
        /** 做一批；都做完了返回真。 */
        boolean run() throws SQLException;
    }

    /** 一批批做到做完为止；到了批数或时间上限先停，下一拍接着做。返回是否都做完了。 */
    private static boolean drain(long until, Batch batch) throws SQLException {
        for (int done = 0; done < SWEEP_BATCHES_PER_CALL && (done == 0 || System.nanoTime() < until); done++) {
            if (batch.run()) {
                return true;
            }
        }
        return false;
    }

    // ---- 切阶段 ----

    private void toQualifier(int seasonId, long stamp) throws SQLException {
        sql.inTx(c -> {
            MatchTournamentSeasonRow cur = lockSeason(c, seasonId);
            if (cur.getStage() == REGISTRATION && stamp >= cur.getQualifierStartMs()) {
                exec(c, "UPDATE match_tournament_season SET stage=?,updated_ms=? WHERE season_id=?", QUALIFIER, stamp, seasonId);
            }
            return null;
        });
    }

    private void toKnockout(int seasonId, long stamp, long[] ids) throws SQLException {
        sql.inTx(c -> {
            MatchTournamentSeasonRow cur = lockSeason(c, seasonId);
            if (cur.getStage() != QUALIFIER || stamp < cur.getKnockoutStartMs()) {
                return null;
            }
            // 锁住全部配对闸：在配对、挂单的都已提交，之后来的读到淘汰赛就不做。报名的队可能上百万支，一笔事务锁不下
            lockAllGates(c, seasonId, GATE_PAIRING);
            // 海选对局的结果要计入积分与种子，等它们落定；热身不计积分，不等
            if (!numbers(c, "SELECT match_id FROM match_tournament_match WHERE season_id=? AND phase=? AND state IN(2,3) LIMIT 1 FOR UPDATE",
                    seasonId, PHASE_QUALIFIER).isEmpty()) {
                throw new GamesInFlightException();
            }
            // 只有打满保底场次的队排种子：否则一场不打也能靠对手缺席判负拿名次奖。规模至多 16 强，取前 16 支就定得下
            TournamentRuleTable rule = tables.rule();
            List<MatchTournamentSquadRow> entries = list(c, MatchTournamentSquadRow.class,
                    "season_id=? AND state=? AND qualifier_played>=? ORDER BY standings_key, squad_id LIMIT 16 FOR UPDATE",
                    seasonId, REGISTERED, rule.getParticipationMinMatches());
            int bracket = TournamentRules.knockoutBracketSize(entries.size(), rule.getKnockoutMaxTeams());
            entries = entries.subList(0, Math.min(bracket, entries.size()));
            for (int i = 0; i < entries.size(); i++) {
                exec(c, "UPDATE match_tournament_squad SET seed_rank=?,updated_ms=? WHERE squad_id=?", i + 1, stamp, entries.get(i).getSquadId());
            }
            // 达标队不足两支不办淘汰赛：谁都不定名次，扫尾把队都收成出局后随即结算，打满场次的照发参与奖
            if (bracket > 0) {
                for (MatchTournamentMatchRow match : bracket(cur, stamp, bracket, entries, ids)) {
                    DB.insert(c, match);
                }
            }
            exec(c, "UPDATE match_tournament_season SET stage=?,knockout_team_count=?,knockout_ranked_count=?,updated_ms=? WHERE season_id=?",
                    KNOCKOUT, bracket, entries.size(), stamp, seasonId);
            return null;
        });
    }

    /** 整棵对阵树：第一轮按种子对位（一方空缺就轮空，胜者直接填进第二轮），后面各轮预建空槽，四强及以上末轮追加季军战。 */
    private List<MatchTournamentMatchRow> bracket(MatchTournamentSeasonRow season, long stamp, int bracket,
            List<MatchTournamentSquadRow> entries, long[] ids) throws SQLException {
        TournamentRuleTable rule = tables.rule();
        int rounds = TournamentRules.totalKnockoutRounds(bracket);
        long windowMs = rule.getKnockoutRoundTimeoutSeconds() == 0 ? 14_400_000L : rule.getKnockoutRoundTimeoutSeconds() * 1000L;
        int[][] pairs = TournamentRules.seedPairs(bracket);
        List<MatchTournamentMatchRow.Builder> all = new ArrayList<>();
        for (int round = 1; round <= rounds; round++) {
            for (int slot = 0; slot < bracket >> round; slot++) {
                all.add(slot(season, stamp, bracket, round, slot, windowMs, ids, all.size()));
            }
        }
        for (int slot = 0; slot < pairs.length; slot++) {
            MatchTournamentMatchRow.Builder match = all.get(slot);
            long a = pairs[slot][0] <= entries.size() ? entries.get(pairs[slot][0] - 1).getSquadId() : 0L;
            long b = pairs[slot][1] <= entries.size() ? entries.get(pairs[slot][1] - 1).getSquadId() : 0L;
            match.setSquadAId(a).setSquadBId(b);
            if ((a == 0L) != (b == 0L)) {
                long winner = a + b;
                match.setState(BYE).setWinnerSquadId(winner).setFinishedMs(stamp);
                if (rounds >= 2) {
                    MatchTournamentMatchRow.Builder next = all.get(pairs.length + slot / 2);
                    if (slot % 2 == 0) {
                        next.setSquadAId(winner);
                    } else {
                        next.setSquadBId(winner);
                    }
                }
            }
        }
        if (bracket >= 4 && rule.getThirdPlaceMatchEnabled()) {
            all.add(slot(season, stamp, bracket, rounds, 1, windowMs, ids, all.size()).setIsThirdPlace(true));
        }
        return all.stream().map(MatchTournamentMatchRow.Builder::build).toList();
    }

    private MatchTournamentMatchRow.Builder slot(MatchTournamentSeasonRow season, long stamp, int bracket, int round, int slot,
            long windowMs, long[] ids, int idIndex) throws SQLException {
        long id = idIndex < ids.length ? ids[idIndex] : 0L;
        if (id == 0L) {
            throw new SQLException("not enough preallocated tournament match ids season=" + season.getSeasonId());
        }
        long start = stamp + (round - 1) * windowMs;
        int bestOf = TournamentRules.bestOfForKnockout(bracket, round, tables.rule().getBo3Top4Enabled());
        var leylines = TournamentRules.drawLeylines(season.getSeasonId(), id, bestOf);
        return MatchTournamentMatchRow.newBuilder()
                .setMatchId(id).setSeasonId(season.getSeasonId()).setPhase(PHASE_KNOCKOUT).setRoundIndex(round).setSlotIndex(slot)
                .setState(WAITING).setFeaturedSpectate(true).setScheduledStartMs(start)
                // 截止不晚于结算时刻：到了结算时刻所有没打完的对局都已到期，裁决完才能结算
                .setDeadlineMs(Math.min(start + windowMs, season.getSettleStartMs()))
                // 行版本兼就绪时刻取真实时钟：GM 推进把 stamp 拨到将来，写进去以后按就绪时刻判超时的兜底就永远等不到
                .setUpdatedMs(sql.now())
                .setBestOf(bestOf).setCurrentGameIndex(1)
                .setCurrentLeylineElement(TournamentRules.leylineForGame(leylines, 1).getNumber())
                .setLeylineSequence(TournamentRules.encodeLeylineSequence(leylines));
    }

    private void openNext(int seasonId, long stamp) throws SQLException {
        sql.inTx(c -> {
            MatchTournamentSeasonRow cur = lockSeason(c, seasonId);
            if (cur.getStage() == SETTLED && stamp >= cur.getEndMs() && season(c, seasonId + 1) == null) {
                DB.insert(c, fresh(seasonId + 1, stamp));
            }
            return null;
        });
    }

    // ---- 扫尾 ----

    /** 报名截止：人数够的草稿队补成已报名（报名时刻取海选开始，排在手动报名的队之后），不够的作废；待应答的邀请一并作废。 */
    private boolean sweepDraftSquads(int seasonId, long stamp, long until) throws SQLException {
        return drain(until, () -> sql.inTx(c -> {
            MatchTournamentSeasonRow season = lockSeason(c, seasonId);
            if (season.getStage() != QUALIFIER) {
                return season.getStage() > QUALIFIER;
            }
            List<MatchTournamentSquadRow> drafts = list(c, MatchTournamentSquadRow.class,
                    "season_id=? AND state=? LIMIT ? FOR UPDATE", seasonId, DRAFT, SWEEP_BATCH);
            if (drafts.isEmpty()) {
                return true;
            }
            Map<Boolean, List<Long>> byEnough = drafts.stream().collect(Collectors.partitioningBy(
                    s -> s.getMemberCount() >= season.getBattleTeamSize(),
                    Collectors.mapping(MatchTournamentSquadRow::getSquadId, Collectors.toList())));
            List<Long> registered = byEnough.get(true);
            List<Long> dropped = byEnough.get(false);
            if (!registered.isEmpty()) {
                long registeredMs = season.getQualifierStartMs();
                exec(c, "UPDATE match_tournament_squad SET state=?,registered_ms=?,standings_key=?,updated_ms=? WHERE squad_id IN("
                                + marks(registered.size()) + ")", REGISTERED, registeredMs,
                        TournamentRules.standingsKey(0, 0, 0, registeredMs, season.getRegistrationStartMs()), stamp, registered);
            }
            if (!dropped.isEmpty()) {
                exec(c, "UPDATE match_tournament_squad SET state=?,updated_ms=? WHERE squad_id IN(" + marks(dropped.size()) + ")",
                        DISBANDED, stamp, dropped);
            }
            expireInvites(c, drafts.stream().map(MatchTournamentSquadRow::getSquadId).toList());
            if (!registered.isEmpty()) {
                addTally(c, seasonId, TALLY_REGISTERED, seasonId, 0L, registered.size(), stamp);
            }
            return drafts.size() < SWEEP_BATCH;
        }));
    }

    /**
     * 切淘汰赛以后：关掉没成局的等待单，再按名次序给对阵树以外的队定名次。没打满保底场次的出局、不定名次。
     * 已排到第几名记在赛季行上，每批接着往后排。
     */
    private boolean sweepKnockoutRanks(int seasonId, long stamp, long until) throws SQLException {
        return drain(until, () -> sql.inTx(c -> {
            MatchTournamentSeasonRow season = lockSeason(c, seasonId);
            if (season.getStage() != KNOCKOUT) {
                return season.getStage() > KNOCKOUT;
            }
            // 锁序：战队在对局之前
            List<MatchTournamentSquadRow> pending = list(c, MatchTournamentSquadRow.class,
                    "season_id=? AND state=? AND seed_rank=0 ORDER BY standings_key, squad_id LIMIT ? FOR UPDATE", seasonId, REGISTERED, SWEEP_BATCH);
            int closed = exec(c, "UPDATE match_tournament_match SET state=?,finished_ms=?,updated_ms=GREATEST(?,updated_ms+1)"
                            + " WHERE season_id=? AND phase IN(?,?) AND state=? LIMIT ?",
                    FORFEIT, stamp, stamp, seasonId, PHASE_QUALIFIER, PHASE_WARMUP, WAITING, SWEEP_BATCH);
            if (!pending.isEmpty()) {
                rank(c, season, pending, stamp);
            }
            return closed < SWEEP_BATCH && pending.size() < SWEEP_BATCH;
        }));
    }

    private void rank(Connection c, MatchTournamentSeasonRow season, List<MatchTournamentSquadRow> pending, long stamp) throws SQLException {
        int minPlayed = tables.rule().getParticipationMinMatches();
        List<Long> eligible = pending.stream().filter(s -> s.getQualifierPlayed() >= minPlayed).map(MatchTournamentSquadRow::getSquadId).toList();
        List<Long> others = pending.stream().filter(s -> s.getQualifierPlayed() < minPlayed).map(MatchTournamentSquadRow::getSquadId).toList();
        int ranked = season.getKnockoutRankedCount();
        if (!eligible.isEmpty()) {
            // 一条语句改完一批：每队一条的话一批五百次往返要一两秒，一拍做不了几批
            StringBuilder seed = new StringBuilder("CASE squad_id");
            StringBuilder place = new StringBuilder("CASE squad_id");
            for (int i = 0; i < eligible.size(); i++) {
                ranked++;
                seed.append(" WHEN ? THEN ").append(ranked);
                place.append(" WHEN ? THEN ").append(TournamentRules.finalRankWithoutKnockout(season.getKnockoutTeamCount(), ranked));
            }
            exec(c, "UPDATE match_tournament_squad SET state=?,seed_rank=" + seed + " END,final_rank=" + place
                    + " END,updated_ms=? WHERE squad_id IN(" + marks(eligible.size()) + ")", ELIMINATED, eligible, eligible, stamp, eligible);
            exec(c, "UPDATE match_tournament_season SET knockout_ranked_count=?,updated_ms=? WHERE season_id=?", ranked, stamp, season.getSeasonId());
        }
        if (!others.isEmpty()) {
            exec(c, "UPDATE match_tournament_squad SET state=?,seed_rank=0,final_rank=0,updated_ms=? WHERE squad_id IN("
                    + marks(others.size()) + ")", ELIMINATED, stamp, others);
        }
    }

    /** 给分出胜负的淘汰赛结算预测：中的加分记进竞猜者行，没中的只标记。返回是否都结完了。 */
    private boolean settlePredictions(MatchTournamentSeasonRow season, long stamp, long until) throws SQLException {
        if (season.getKnockoutTeamCount() == 0) {
            return true;
        }
        List<MatchTournamentMatchRow> decided = sql.read(c -> list(c, MatchTournamentMatchRow.class,
                "season_id=? AND phase=? AND state IN(?,?) AND winner_squad_id>0 ORDER BY round_index, slot_index",
                season.getSeasonId(), PHASE_KNOCKOUT, FINISHED, FORFEIT));
        boolean all = true;
        for (MatchTournamentMatchRow match : decided) {
            all &= drain(until, () -> settlePredictionBatch(season, match, stamp));
        }
        return all;
    }

    private boolean settlePredictionBatch(MatchTournamentSeasonRow season, MatchTournamentMatchRow match, long stamp) throws SQLException {
        int seasonId = season.getSeasonId();
        return sql.inTx(c -> {
            List<MatchTournamentPredictionRow> open = list(c, MatchTournamentPredictionRow.class,
                    "season_id=? AND match_id=? AND result_state=0 LIMIT ? FOR UPDATE", seasonId, match.getMatchId(), SWEEP_BATCH);
            Map<Boolean, List<Long>> byHit = open.stream().collect(Collectors.partitioningBy(
                    p -> p.getPredictedSquadId() == match.getWinnerSquadId(),
                    Collectors.mapping(MatchTournamentPredictionRow::getPlayerId, Collectors.toList())));
            List<Long> hits = byHit.get(true);
            int weight = TournamentRules.predictionWeightForRound(season.getKnockoutTeamCount(), match.getRoundIndex(), match.getIsThirdPlace());
            markPredictions(c, seasonId, match.getMatchId(), hits, 1, weight, stamp);
            markPredictions(c, seasonId, match.getMatchId(), byHit.get(false), 2, 0, stamp);
            if (!hits.isEmpty()) {
                List<Object> rows = new ArrayList<>();
                List<MatchTournamentPredictorRow> predictors = list(c, MatchTournamentPredictorRow.class,
                        "season_id=? AND player_id IN(" + marks(hits.size()) + ") ORDER BY player_id FOR UPDATE", seasonId, hits);
                for (MatchTournamentPredictorRow p : predictors) {
                    int hit = p.getHitCount() + 1;
                    int points = p.getTotalPoints() + weight;
                    // 命中时刻取对局落定的时刻：同一场猜中的人不论分到哪一批，同分同场次时排位都一样
                    long lastHitMs = Math.max(p.getLastHitMs(), match.getFinishedMs());
                    rows.addAll(List.of(seasonId, p.getPlayerId(), "", 0, hit, points, lastHitMs,
                            TournamentRules.predictionBoardKey(points, hit, lastHitMs, season.getRegistrationStartMs()), stamp));
                }
                if (!predictors.isEmpty()) {
                    // 这些行上面都锁住了，只会走改的那一半；写成多行 INSERT 是为了一条语句改完一批
                    exec(c, "INSERT INTO match_tournament_predictor(season_id,player_id,player_name,total_predictions,hit_count,total_points,last_hit_ms,board_key,updated_ms) VALUES"
                            + rowMarks(predictors.size(), 9) + " ON DUPLICATE KEY UPDATE hit_count=VALUES(hit_count),total_points=VALUES(total_points),"
                            + "last_hit_ms=VALUES(last_hit_ms),board_key=VALUES(board_key),updated_ms=VALUES(updated_ms)", rows);
                }
            }
            return open.size() < SWEEP_BATCH;
        });
    }

    private static void markPredictions(Connection c, int seasonId, long matchId, List<Long> players, int result, int points, long stamp)
            throws SQLException {
        if (!players.isEmpty()) {
            exec(c, "UPDATE match_tournament_prediction SET result_state=?,earned_points=?,updated_ms=? WHERE season_id=? AND match_id=? AND player_id IN("
                    + marks(players.size()) + ")", result, points, stamp, seasonId, matchId, players);
        }
    }

    // ---- 结算 ----

    /** 能不能开始结算：已经开工、没办淘汰赛、到了结算时刻，或者冠军已出且季军战打完了。 */
    private boolean readyToSettle(MatchTournamentSeasonRow listed, long stamp) throws SQLException {
        // 冠军在上一步裁决里才产生，重读一遍
        return sql.read(c -> {
            MatchTournamentSeasonRow cur = season(c, listed.getSeasonId());
            if (cur.getSettleStep() > 0 || cur.getKnockoutTeamCount() == 0 || stamp >= cur.getSettleStartMs()) {
                return true;
            }
            return cur.getChampionSquadId() != 0L && numbers(c, "SELECT match_id FROM match_tournament_match WHERE season_id=? AND phase=?"
                    + " AND is_third_place=1 AND state NOT IN(4,5,6) LIMIT 1", cur.getSeasonId(), PHASE_KNOCKOUT).isEmpty();
        });
    }

    /** 开工：锁住全部观赛闸，正在写的助威、预测都已提交，之后来的读到已开工就不收；对阵树必须全部落定。 */
    private void beginSettlement(int seasonId, long stamp) throws SQLException {
        sql.inTx(c -> {
            MatchTournamentSeasonRow cur = lockSeason(c, seasonId);
            if (cur.getStage() != KNOCKOUT || cur.getSettleStep() != 0) {
                return null;
            }
            lockAllGates(c, seasonId, GATE_SPECTATOR);
            if (!numbers(c, "SELECT match_id FROM match_tournament_match WHERE season_id=? AND phase=? AND state NOT IN(4,5,6) LIMIT 1 FOR UPDATE",
                    seasonId, PHASE_KNOCKOUT).isEmpty()) {
                throw new GamesInFlightException();
            }
            exec(c, "UPDATE match_tournament_season SET settle_step=1,settle_cursor_player_id=0,updated_ms=? WHERE season_id=?", stamp, seasonId);
            return null;
        });
    }

    private static final int STEP_MEMBERS = 1;
    private static final int STEP_CHEERS = 2;
    private static final int STEP_PREDICTORS = 3;

    private record Award(long playerId, TournamentRewardTable tier, long squadId, int finalRank) {
    }

    /**
     * 发一批奖：成员名次奖 → 助威纪念礼 → 神机竞猜礼，按玩家号顺序，进度（第几步、做到谁）与奖励行同一笔事务。
     * 奖励主键 (赛季, 玩家, 档类) 判重。最后一步做完翻成已结算，返回真。
     */
    private boolean settleBatch(int seasonId, long stamp, long[] ids) throws SQLException {
        return sql.inTx(c -> {
            MatchTournamentSeasonRow cur = lockSeason(c, seasonId);
            if (cur.getStage() != KNOCKOUT) {
                return cur.getStage() == SETTLED;
            }
            int step = cur.getSettleStep();
            long cursor = cur.getSettleCursorPlayerId();
            List<Award> awards = new ArrayList<>();
            List<Long> scanned = switch (step) {
                case STEP_MEMBERS -> memberAwards(c, seasonId, cursor, awards);
                case STEP_CHEERS -> cheerAwards(c, seasonId, cursor, awards);
                case STEP_PREDICTORS -> predictorAwards(c, seasonId, cursor, awards);
                default -> throw new SQLException("tournament settlement step is out of range season=" + seasonId + " step=" + step);
            };
            insertRewards(c, seasonId, awards, ids, stamp);
            if (scanned.size() == SWEEP_BATCH) {
                exec(c, "UPDATE match_tournament_season SET settle_cursor_player_id=?,updated_ms=? WHERE season_id=?", scanned.getLast(), stamp, seasonId);
                return false;
            }
            if (step < STEP_PREDICTORS) {
                exec(c, "UPDATE match_tournament_season SET settle_step=?,settle_cursor_player_id=0,updated_ms=? WHERE season_id=?", step + 1, stamp, seasonId);
                return false;
            }
            exec(c, "UPDATE match_tournament_season SET stage=?,settle_cursor_player_id=0,settled_ms=?,updated_ms=? WHERE season_id=?", SETTLED, stamp, stamp, seasonId);
            return true;
        });
    }

    private List<Long> memberAwards(Connection c, int seasonId, long cursor, List<Award> out) throws SQLException {
        List<MatchTournamentMemberRow> members = list(c, MatchTournamentMemberRow.class,
                "season_id=? AND player_id>? ORDER BY player_id LIMIT ?", seasonId, cursor, SWEEP_BATCH);
        Map<Long, MatchTournamentSquadRow> squads = squadsById(c, members.stream().map(MatchTournamentMemberRow::getSquadId).distinct().toList());
        for (MatchTournamentMemberRow m : members) {
            MatchTournamentSquadRow squad = squads.get(m.getSquadId());
            if (squad != null && squad.getState() >= REGISTERED && squad.getState() < DISBANDED) {
                tables.rewardForPlacement(squad.getFinalRank(), squad.getQualifierPlayed())
                        .ifPresent(tier -> out.add(new Award(m.getPlayerId(), tier, squad.getSquadId(), squad.getFinalRank())));
            }
        }
        return members.stream().map(MatchTournamentMemberRow::getPlayerId).toList();
    }

    private List<Long> cheerAwards(Connection c, int seasonId, long cursor, List<Award> out) throws SQLException {
        Optional<TournamentRewardTable> tier = tables.cheerReward();
        List<Long> top4 = tier.isEmpty() ? List.of()
                : numbers(c, "SELECT squad_id FROM match_tournament_squad WHERE season_id=? AND final_rank BETWEEN 1 AND 4", seasonId);
        if (top4.isEmpty()) {
            return List.of();
        }
        List<MatchTournamentCheerRow> cheers = list(c, MatchTournamentCheerRow.class,
                "season_id=? AND player_id>? ORDER BY player_id LIMIT ?", seasonId, cursor, SWEEP_BATCH);
        List<Long> won = new ArrayList<>();
        for (MatchTournamentCheerRow cheer : cheers) {
            if (top4.contains(cheer.getSquadId())) {
                out.add(new Award(cheer.getPlayerId(), tier.get(), cheer.getSquadId(), 0));
                won.add(cheer.getPlayerId());
            }
        }
        if (!won.isEmpty()) {
            exec(c, "UPDATE match_tournament_cheer SET rewarded=1 WHERE season_id=? AND player_id IN(" + marks(won.size()) + ")", seasonId, won);
        }
        return cheers.stream().map(MatchTournamentCheerRow::getPlayerId).toList();
    }

    private List<Long> predictorAwards(Connection c, int seasonId, long cursor, List<Award> out) throws SQLException {
        Optional<TournamentRewardTable> tier = tables.rule().getPredictionEnabled() ? tables.predictionReward() : Optional.empty();
        if (tier.isEmpty()) {
            return List.of();
        }
        List<MatchTournamentPredictorRow> predictors = list(c, MatchTournamentPredictorRow.class,
                "season_id=? AND player_id>? ORDER BY player_id LIMIT ?", seasonId, cursor, SWEEP_BATCH);
        for (MatchTournamentPredictorRow p : predictors) {
            if (p.getHitCount() >= tables.predictionMinHits()) {
                out.add(new Award(p.getPlayerId(), tier.get(), 0L, 0));
            }
        }
        return predictors.stream().map(MatchTournamentPredictorRow::getPlayerId).toList();
    }

    /** 奖励行：附件、金额与邮件的文本令牌都在结算这一刻冻结，重领逐字节同一封邮件。 */
    private static void insertRewards(Connection c, int seasonId, List<Award> awards, long[] ids, long stamp) throws SQLException {
        if (awards.isEmpty()) {
            return;
        }
        if (ids.length < awards.size() || Arrays.stream(ids).limit(awards.size()).anyMatch(id -> id == 0L)) {
            throw new SQLException("not enough preallocated tournament reward ids season=" + seasonId);
        }
        Map<Integer, byte[]> attachments = new HashMap<>();
        List<Object> args = new ArrayList<>();
        for (int i = 0; i < awards.size(); i++) {
            Award a = awards.get(i);
            TournamentRewardTable tier = a.tier();
            args.addAll(List.of(seasonId, a.playerId(), tier.getTierKind(), ids[i], a.squadId(), a.finalRank(), tier.getId(), (long) tier.getGoldAmount(),
                    attachments.computeIfAbsent(tier.getId(), id -> TournamentTables.buildMailAttachments(tier).toByteArray()),
                    tier.getTitleCode(), tier.getBadgeCode(), TournamentRewardDeliveryState.TOURNAMENT_REWARD_DELIVERY_CLAIMABLE_VALUE, 0L, 0L, stamp,
                    TournamentTables.mailTitleToken(tier), TournamentTables.mailBodyToken(tier)));
        }
        exec(c, "INSERT IGNORE INTO match_tournament_reward(season_id,player_id,tier_kind,reward_id,squad_id,final_rank,tier_id,gold_amount,attachments,"
                + "title_code,badge_code,delivery_state,mail_id,claimed_ms,updated_ms,mail_title,mail_body) VALUES" + rowMarks(awards.size(), 17), args);
    }
}
