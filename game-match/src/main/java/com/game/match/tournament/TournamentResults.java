package com.game.match.tournament;

import static com.game.match.tournament.TournamentSql.BYE;
import static com.game.match.tournament.TournamentSql.CHAMPION;
import static com.game.match.tournament.TournamentSql.DB;
import static com.game.match.tournament.TournamentSql.ELIMINATED;
import static com.game.match.tournament.TournamentSql.FINISHED;
import static com.game.match.tournament.TournamentSql.FORFEIT;
import static com.game.match.tournament.TournamentSql.INTERMISSION;
import static com.game.match.tournament.TournamentSql.IN_BATTLE;
import static com.game.match.tournament.TournamentSql.KNOCKOUT;
import static com.game.match.tournament.TournamentSql.PHASE_KNOCKOUT;
import static com.game.match.tournament.TournamentSql.PHASE_QUALIFIER;
import static com.game.match.tournament.TournamentSql.REGISTERED;
import static com.game.match.tournament.TournamentSql.WAITING;
import static com.game.match.tournament.TournamentSql.bracketSquadIds;
import static com.game.match.tournament.TournamentSql.exec;
import static com.game.match.tournament.TournamentSql.list;
import static com.game.match.tournament.TournamentSql.lockMatch;
import static com.game.match.tournament.TournamentSql.lockSeason;
import static com.game.match.tournament.TournamentSql.lockSides;
import static com.game.match.tournament.TournamentSql.marks;
import static com.game.match.tournament.TournamentSql.members;
import static com.game.match.tournament.TournamentSql.nextStamp;
import static com.game.match.tournament.TournamentSql.number;
import static com.game.match.tournament.TournamentSql.numbers;
import static com.game.match.tournament.TournamentSql.one;
import static com.game.match.tournament.TournamentSql.season;
import static com.game.match.tournament.TournamentSql.squad;

import com.game.match.feature.pb.MatchTournamentChampionMembersBlob;
import com.game.match.feature.pb.MatchTournamentMatchRow;
import com.game.match.feature.pb.MatchTournamentMemberRow;
import com.game.match.feature.pb.MatchTournamentSeasonRow;
import com.game.match.feature.pb.MatchTournamentSquadRow;
import com.game.proto.BattlePetSettlementData;
import com.game.proto.BattleSettlementData;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.game.proto.eBattleOutcome;
import com.game.table.TournamentRuleTable;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** 一局打完以后的事：海选计分，淘汰赛记胜场、进局间换阵或晋级定名次，到了本场截止还没打完的裁决。 */
final class TournamentResults {

    private final TournamentSql sql;
    private final TournamentTables tables;

    TournamentResults(TournamentSql sql, TournamentTables tables) {
        this.sql = sql;
        this.tables = tables;
    }

    /**
     * 幂等消费一局的终局结果，返回这次有没有落账。只认仍在打这一局的对局：重投的、已作废退回的局与迟到的结果都放弃
     *（局号与「在打」是绑定时一起写的，离开以后不会带着同一局号回来）。
     */
    boolean apply(BattleResultEvent event, int roundLimit) throws SQLException {
        long battleId = event.getBattleId();
        if (battleId == 0L) {
            return false;
        }
        return sql.inTx(c -> {
            long stamp = sql.now();
            MatchTournamentMatchRow probe = one(c, MatchTournamentMatchRow.class, "battle_id=?", battleId);
            if (probe == null || probe.getState() != IN_BATTLE) {
                return false;
            }
            // 淘汰赛结果会改对阵树、名次与赛季荣誉，和切阶段、超时裁决、局间开局一样先锁赛季
            MatchTournamentSeasonRow season = probe.getPhase() == PHASE_KNOCKOUT ? lockSeason(c, probe.getSeasonId()) : null;
            MatchTournamentSquadRow[] sides = lockSides(c, probe.getPhase(), probe.getSquadAId(), probe.getSquadBId());
            MatchTournamentMatchRow locked = lockMatch(c, probe.getMatchId());
            if (locked == null || locked.getState() != IN_BATTLE || locked.getBattleId() != battleId || sides[0] == null || sides[1] == null
                    || locked.getSquadAId() != probe.getSquadAId() || locked.getSquadBId() != probe.getSquadBId()) {
                return false;
            }
            settle(c, season, locked.toBuilder(), sides[0], sides[1], event, roundLimit, stamp);
            return true;
        });
    }

    private void settle(Connection c, MatchTournamentSeasonRow season, MatchTournamentMatchRow.Builder m,
            MatchTournamentSquadRow a, MatchTournamentSquadRow b, BattleResultEvent event, int roundLimit, long stamp) throws SQLException {
        int outcome = event.getOutcomeValue();
        // 打满回合上限时引擎按守方胜收场，攻方还有人站着就是平局
        if (outcome == eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN_VALUE && roundLimit > 0 && event.getTotalRounds() >= roundLimit
                && tieMetrics(event, 0, a).survivingUnits() > 0) {
            outcome = eBattleOutcome.BATTLE_OUTCOME_DRAW_VALUE;
        }
        long winner = switch (outcome) {
            case eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN_VALUE -> a.getSquadId();
            case eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN_VALUE -> b.getSquadId();
            // 淘汰赛每局必出胜者：平局按存活数、剩余气血百分比、海选种子、战队号依次判
            default -> season == null ? 0L
                    : TournamentRules.resolveKnockoutDrawWinner(tieMetrics(event, 0, a), tieMetrics(event, 1, b)) == 0 ? a.getSquadId() : b.getSquadId();
        };
        applyMvp(c, m, event, winner);
        exec(c, "INSERT INTO match_tournament_match_game(match_id,game_index,season_id,phase,battle_id,leyline_element,winner_squad_id,outcome,finished_ms)"
                        + " VALUES(?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE winner_squad_id=VALUES(winner_squad_id),outcome=VALUES(outcome),finished_ms=VALUES(finished_ms)",
                m.getMatchId(), Math.max(1, m.getCurrentGameIndex()), m.getSeasonId(), m.getPhase(), m.getBattleId(), m.getCurrentLeylineElement(),
                winner, outcome, stamp);
        if (season != null) {
            finishKnockoutGame(c, season, m, a, b, winner, outcome, false, stamp);
            return;
        }
        if (m.getPhase() == PHASE_QUALIFIER) {
            // 报名开始时刻建季后不变，不锁赛季
            long registrationStartMs = season(c, m.getSeasonId()).getRegistrationStartMs();
            DB.updateByPk(c, qualified(a, winner, registrationStartMs, stamp));
            DB.updateByPk(c, qualified(b, winner, registrationStartMs, stamp));
        }
        DB.updateByPk(c, m.setState(FINISHED).setWinnerSquadId(winner).setOutcome(outcome).setFinishedMs(stamp)
                .setUpdatedMs(nextStamp(stamp, m.getUpdatedMs())).build());
    }

    /** 海选一局计入一支队：场次、胜负平、积分、荣誉与名次序键。{@code winner} 为 0 是平局。 */
    private MatchTournamentSquadRow qualified(MatchTournamentSquadRow squad, long winner, long registrationStartMs, long stamp) {
        TournamentRuleTable rule = tables.rule();
        MatchTournamentSquadRow.Builder s = squad.toBuilder().setQualifierPlayed(squad.getQualifierPlayed() + 1).setUpdatedMs(stamp);
        if (winner == 0L) {
            s.setQualifierDraws(s.getQualifierDraws() + 1).setQualifierPoints(s.getQualifierPoints() + rule.getQualifierDrawPoints());
        } else if (winner == squad.getSquadId()) {
            s.setQualifierWins(s.getQualifierWins() + 1).setQualifierPoints(s.getQualifierPoints() + rule.getQualifierWinPoints());
        } else {
            s.setQualifierLosses(s.getQualifierLosses() + 1).setQualifierPoints(s.getQualifierPoints() + rule.getQualifierLossPoints());
        }
        return s.setHonorBits(TournamentRules.computeQualifierHonorBits(s.getHonorBits(), s.getQualifierPlayed(), s.getQualifierWins(),
                        s.getQualifierLosses(), rule.getParticipationMinMatches()))
                .setStandingsKey(TournamentRules.standingsKey(s.getQualifierPoints(), s.getQualifierWins(), s.getQualifierDraws(),
                        s.getRegisteredMs(), registrationStartMs))
                .build();
    }

    /** 整场对局的 MVP 取各局里评分最高的一次。 */
    private static void applyMvp(Connection c, MatchTournamentMatchRow.Builder m, BattleResultEvent event, long winner) throws SQLException {
        int winnerTeam = winner == 0L ? -1 : winner == m.getSquadAId() ? 0 : 1;
        TournamentRules.MatchMvpResult mvp = TournamentRules.computeMatchMvp(event.getSettlementsList(), winnerTeam).orElse(null);
        if (mvp == null || m.getMvpPlayerId() != 0L && mvp.score() <= m.getMvpScore()) {
            return;
        }
        // 锁住成员行再读名字：注销清理先清成员行上的名字、再清对局行上的。不锁的话两边互相看不见，已注销的人的名字就留在对局上了
        MatchTournamentMemberRow member = one(c, MatchTournamentMemberRow.class, "season_id=? AND player_id=? FOR UPDATE", m.getSeasonId(), mvp.playerId());
        m.setMvpPlayerId(mvp.playerId()).setMvpPlayerName(nameOr(member == null ? "" : member.getPlayerName(), mvp.playerId()))
                .setMvpSquadId(mvp.teamIndex() == 0 ? m.getSquadAId() : m.getSquadBId()).setMvpScore(mvp.score())
                .setMvpDamage(mvp.damage()).setMvpHealing(mvp.healing()).setMvpControls(mvp.controls());
    }

    static String nameOr(String name, long playerId) {
        return name.isEmpty() ? "#" + Long.toUnsignedString(playerId) : name;
    }

    /** 一方还站着的人与宠，各剩几成气血之和：比百分比，不比气血数，否则上限高的一方天生占便宜。 */
    static TournamentRules.KnockoutTieMetrics tieMetrics(BattleResultEvent event, int team, MatchTournamentSquadRow squad) {
        int units = 0;
        long bps = 0;
        for (BattleSettlementData s : event.getSettlementsList()) {
            if (s.getPlayerTeamIndex() != team) {
                continue;
            }
            if (!s.getIsDead() && !s.getFled()) {
                units++;
                bps += healthBps(s.getHealth(), s.getMaxHealth());
            }
            for (BattlePetSettlementData pet : s.getPetsList()) {
                if (!pet.getIsDead()) {
                    units++;
                    bps += healthBps(pet.getHealth(), pet.getMaxHealth());
                }
            }
        }
        return new TournamentRules.KnockoutTieMetrics(squad.getSquadId(), squad.getSeedRank(), units, bps);
    }

    private static long healthBps(long health, long max) {
        return max <= 0 ? 0 : Math.min(health, max) * 10_000 / max;
    }

    /**
     * 淘汰赛一局分出胜者以后推进这场对局：够胜场就晋级、收场，否则进局间换阵，下一局的开局时刻记在 {@code scheduled_start_ms}。
     * {@code noShow} 是到点凑不齐阵容判负的那一局（没开打、没有小局行）：以它收场的系列赛记判负，只发冠军荣誉，不发零封与逆转。
     * 调用方已按锁序锁住赛季、两队与对局行。
     */
    void finishKnockoutGame(Connection c, MatchTournamentSeasonRow season, MatchTournamentMatchRow.Builder m,
            MatchTournamentSquadRow a, MatchTournamentSquadRow b, long gameWinner, int outcome, boolean noShow, long stamp) throws SQLException {
        boolean aWonGame = gameWinner == a.getSquadId();
        int winsA = m.getWinsA() + (aWonGame ? 1 : 0);
        int winsB = m.getWinsB() + (aWonGame ? 0 : 1);
        int bestOf = Math.max(1, m.getBestOf());
        int need = bestOf / 2 + 1;
        m.setWinsA(winsA).setWinsB(winsB).setOutcome(outcome).setUpdatedMs(nextStamp(stamp, m.getUpdatedMs()));
        if (winsA < need && winsB < need) {
            int nextGame = Math.max(1, m.getCurrentGameIndex()) + 1;
            long nextStart = stamp + tables.intermissionMs();
            m.setState(INTERMISSION).setCurrentGameIndex(nextGame).setReadyA(false).setReadyB(false)
                    .setCurrentLeylineElement(TournamentRules.leylineForGame(
                            TournamentRules.decodeLeylineSequence(m.getLeylineSequence()), nextGame).getNumber())
                    .setScheduledStartMs(nextStart).setIntermissionDeadlineMs(nextStart);
            DB.updateByPk(c, m.build());
            return;
        }
        boolean aWon = winsB < need;
        MatchTournamentSquadRow winner = aWon ? a : b;
        MatchTournamentSquadRow loser = aWon ? b : a;
        boolean champion = !m.getIsThirdPlace() && m.getRoundIndex() >= TournamentRules.totalKnockoutRounds(season.getKnockoutTeamCount());
        int honor = TournamentRules.computeKnockoutSeriesHonorBits(winner.getHonorBits(), noShow ? 1 : bestOf,
                Math.max(winsA, winsB), Math.min(winsA, winsB), champion);
        if (honor != winner.getHonorBits()) {
            exec(c, "UPDATE match_tournament_squad SET honor_bits=?,updated_ms=? WHERE squad_id=?", honor, stamp, winner.getSquadId());
        }
        m.setState(noShow ? FORFEIT : FINISHED).setWinnerSquadId(winner.getSquadId()).setIntermissionDeadlineMs(0L).setFinishedMs(stamp);
        advanceWinner(c, season, m.build(), winner.getSquadId(), loser.getSquadId(), stamp);
        DB.updateByPk(c, m.build());
    }

    /**
     * 按一场淘汰赛的胜负定名次、把胜者（半决赛还有败者）填进下一轮，决赛写冠军荣誉与名册。败者号为 0 表示没有。
     * 调用方（战果、局间判负、到期裁决）都已锁住赛季行与两队。
     */
    private static void advanceWinner(Connection c, MatchTournamentSeasonRow season, MatchTournamentMatchRow m, long winner, long loser, long stamp)
            throws SQLException {
        int seasonId = season.getSeasonId();
        int rounds = TournamentRules.totalKnockoutRounds(season.getKnockoutTeamCount());
        if (m.getIsThirdPlace()) {
            eliminate(c, loser, 4, stamp);
            thirdPlace(c, seasonId, winner, stamp);
            return;
        }
        if (m.getRoundIndex() >= rounds) {
            eliminate(c, loser, 2, stamp);
            crown(c, seasonId, m, winner, stamp);
            return;
        }
        String side = m.getSlotIndex() % 2 == 0 ? "squad_a_id" : "squad_b_id";
        long third = m.getRoundIndex() == rounds - 1 && loser != 0L ? number(c, "SELECT match_id FROM match_tournament_match"
                + " WHERE season_id=? AND phase=? AND round_index=? AND slot_index=1 AND is_third_place=1", seasonId, PHASE_KNOCKOUT, rounds) : 0L;
        if (third == 0L) {
            eliminate(c, loser, TournamentRules.rankForEliminatedRound(season.getKnockoutTeamCount(), m.getRoundIndex()), stamp);
        } else {
            // 半决赛败者进季军战；另一场半决赛轮空（只有三支队）就没有对手，直接第三
            exec(c, "UPDATE match_tournament_match SET " + side + "=?,updated_ms=GREATEST(?,updated_ms+1) WHERE match_id=?", loser, stamp, third);
            if (number(c, "SELECT state FROM match_tournament_match WHERE season_id=? AND phase=? AND round_index=? AND slot_index=? AND is_third_place=0",
                    seasonId, PHASE_KNOCKOUT, m.getRoundIndex(), m.getSlotIndex() ^ 1) == BYE) {
                exec(c, "UPDATE match_tournament_match SET state=?,winner_squad_id=?,finished_ms=?,updated_ms=GREATEST(?,updated_ms+1) WHERE match_id=?",
                        BYE, loser, stamp, stamp, third);
                thirdPlace(c, seasonId, loser, stamp);
            }
        }
        exec(c, "UPDATE match_tournament_match SET " + side + "=?,updated_ms=GREATEST(?,updated_ms+1)"
                        + " WHERE season_id=? AND phase=? AND round_index=? AND slot_index=? AND is_third_place=0",
                winner, stamp, seasonId, PHASE_KNOCKOUT, m.getRoundIndex() + 1, m.getSlotIndex() / 2);
    }

    private static void eliminate(Connection c, long squadId, int finalRank, long stamp) throws SQLException {
        if (squadId != 0L) {
            exec(c, "UPDATE match_tournament_squad SET state=?,final_rank=?,updated_ms=? WHERE squad_id=?", ELIMINATED, finalRank, stamp, squadId);
        }
    }

    private static void thirdPlace(Connection c, int seasonId, long squadId, long stamp) throws SQLException {
        MatchTournamentSquadRow third = squad(c, squadId);
        eliminate(c, squadId, 3, stamp);
        exec(c, "UPDATE match_tournament_season SET third_place_squad_id=?,third_place_squad_name=?,third_place_emblem_id=?,updated_ms=? WHERE season_id=?",
                squadId, third.getName(), TournamentViews.emblemOrDefault(third.getEmblemId()), stamp, seasonId);
    }

    private static void crown(Connection c, int seasonId, MatchTournamentMatchRow finals, long squadId, long stamp) throws SQLException {
        MatchTournamentSquadRow champion = squad(c, squadId);
        int honor = champion.getHonorBits() | TournamentRules.HONOR_BIT_CHAMPION;
        // 赛季行已经锁着：注销清理也先锁它再清名字，谁先谁后名册里都不会留下已注销的人
        List<MatchTournamentMemberRow> roster = members(c, squadId);
        exec(c, "UPDATE match_tournament_squad SET state=?,final_rank=1,honor_bits=?,updated_ms=? WHERE squad_id=?", CHAMPION, honor, stamp, squadId);
        exec(c, "UPDATE match_tournament_season SET champion_squad_id=?,champion_squad_name=?,champion_emblem_id=?,champion_member_summary=?,champion_members_blob=?,"
                        + "final_mvp_player_id=?,final_mvp_player_name=?,final_mvp_score=?,champion_honor_bits=?,updated_ms=? WHERE season_id=?",
                squadId, champion.getName(), TournamentViews.emblemOrDefault(champion.getEmblemId()), rosterSummary(roster), rosterBlob(roster),
                finals.getMvpPlayerId(), finals.getMvpPlayerName(), finals.getMvpScore(), honor, stamp, seasonId);
    }

    static String rosterSummary(List<MatchTournamentMemberRow> roster) {
        return roster.stream().map(m -> nameOr(m.getPlayerName(), m.getPlayerId())).collect(Collectors.joining(" / "));
    }

    static byte[] rosterBlob(List<MatchTournamentMemberRow> roster) {
        return MatchTournamentChampionMembersBlob.newBuilder().addAllMembers(roster).build().toByteArray();
    }

    // ---- 到期裁决 ----

    /**
     * 到了本场截止还没打完的淘汰赛对局按规则裁决、推进对阵树，对阵树不会卡死：两方都在，按 {@link #sideAWinsOverdue}；一方空槽，
     * 送人来的上一轮对局都落定了才判在场的一方晋级；两方都空且上游都落定就收场、无胜者。
     *
     * <p>到了结算时刻还有淘汰赛对局已就绪或在打，整批先不裁：裁了的话依赖它的下一轮会按缺席判掉，它的结果晚到又会改写已经结算的名次。
     */
    void resolveOverdue(MatchTournamentSeasonRow listed, long stamp) throws SQLException {
        int seasonId = listed.getSeasonId();
        if (listed.getKnockoutTeamCount() == 0) {
            return;
        }
        // 平时每拍先不加锁看一眼，没有到期的就不锁赛季
        if (stamp < listed.getSettleStartMs() && sql.read(c -> numbers(c, "SELECT match_id FROM match_tournament_match WHERE season_id=? AND phase=?"
                + " AND state IN(1,7) AND deadline_ms>0 AND deadline_ms<=? LIMIT 1", seasonId, PHASE_KNOCKOUT, stamp)).isEmpty()) {
            return;
        }
        sql.inTx(c -> {
            MatchTournamentSeasonRow season = lockSeason(c, seasonId);
            if (season.getStage() != KNOCKOUT || season.getKnockoutTeamCount() == 0) {
                return null;
            }
            // 裁决会改两队的名次与状态。只锁对阵树里还在比的队：扫尾没做完时，还没定名次的已报名队可能有上百万支
            List<Long> bracket = bracketSquadIds(c, seasonId);
            Map<Long, Integer> seeds = bracket.isEmpty() ? Map.of() : list(c, MatchTournamentSquadRow.class,
                    "squad_id IN(" + marks(bracket.size()) + ") AND state=? ORDER BY squad_id FOR UPDATE", bracket, REGISTERED).stream()
                    .collect(Collectors.toMap(MatchTournamentSquadRow::getSquadId, MatchTournamentSquadRow::getSeedRank));
            // 锁住全部还在比的队以后再看：备战要锁本队才能把对局转就绪，之后就不会再冒出新的
            if (stamp >= season.getSettleStartMs() && !numbers(c, "SELECT match_id FROM match_tournament_match WHERE season_id=? AND phase=?"
                    + " AND state IN(2,3) LIMIT 1 FOR UPDATE", seasonId, PHASE_KNOCKOUT).isEmpty()) {
                throw new TournamentSeasons.GamesInFlightException();
            }
            int rounds = TournamentRules.totalKnockoutRounds(season.getKnockoutTeamCount());
            for (long id : numbers(c, "SELECT match_id FROM match_tournament_match WHERE season_id=? AND phase=? AND state IN(1,7)"
                    + " AND deadline_ms>0 AND deadline_ms<=? ORDER BY round_index, slot_index", seasonId, PHASE_KNOCKOUT, stamp)) {
                // 逐行重读：前面刚裁完的对局把胜者填进了后面轮次的槽位
                resolveOverdue(c, season, lockMatch(c, id), rounds, seeds, stamp);
            }
            return null;
        });
    }

    private static void resolveOverdue(Connection c, MatchTournamentSeasonRow season, MatchTournamentMatchRow m, int rounds,
            Map<Long, Integer> seeds, long stamp) throws SQLException {
        if (m.getState() != WAITING && m.getState() != INTERMISSION) {
            return;
        }
        long a = m.getSquadAId();
        long b = m.getSquadBId();
        if (a == 0L && !feederDone(c, m, rounds, 0) || b == 0L && !feederDone(c, m, rounds, 1)) {
            return;
        }
        long winner;
        long loser = 0L;
        if (a == 0L || b == 0L) {
            winner = a + b;
        } else {
            boolean aWins = sideAWinsOverdue(m, seeds.getOrDefault(a, 0), seeds.getOrDefault(b, 0));
            winner = aWins ? a : b;
            loser = aWins ? b : a;
        }
        if (winner != 0L) {
            advanceWinner(c, season, m, winner, loser, stamp);
        }
        exec(c, "UPDATE match_tournament_match SET state=?,winner_squad_id=?,intermission_deadline_ms=0,finished_ms=?,updated_ms=? WHERE match_id=?",
                FORFEIT, winner, stamp, nextStamp(stamp, m.getUpdatedMs()), m.getMatchId());
    }

    /**
     * 给这场对局的一个槽位（0 是 A，1 是 B）送人的上一轮对局落定了没有：普通对局是上一轮的 2s 与 2s+1 号（胜者进来），
     * 季军战是两场半决赛（败者进来）。没有上游、或上游行不存在，按落定处理：没有人会从那里来。
     */
    private static boolean feederDone(Connection c, MatchTournamentMatchRow m, int rounds, int side) throws SQLException {
        int round = m.getIsThirdPlace() ? rounds - 1 : m.getRoundIndex() - 1;
        int slot = m.getIsThirdPlace() ? side : m.getSlotIndex() * 2 + side;
        return round < 1 || List.of(0L, (long) FINISHED, (long) BYE, (long) FORFEIT).contains(number(c,
                "SELECT state FROM match_tournament_match WHERE season_id=? AND phase=? AND round_index=? AND slot_index=? AND is_third_place=0 FOR UPDATE",
                m.getSeasonId(), PHASE_KNOCKOUT, round, slot));
    }

    /** 截止时双方都在却没打完：系列赛胜场多的 → 只有一方按了就绪的那一方 → 海选种子靠前的（没有种子的排后面）。不按种子推翻比分。 */
    static boolean sideAWinsOverdue(MatchTournamentMatchRow m, int seedA, int seedB) {
        if (m.getWinsA() != m.getWinsB()) {
            return m.getWinsA() > m.getWinsB();
        }
        if (m.getReadyA() != m.getReadyB()) {
            return m.getReadyA();
        }
        return seedB == 0 || seedA != 0 && seedA <= seedB;
    }
}
