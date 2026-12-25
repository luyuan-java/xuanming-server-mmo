package com.game.match.tournament;

import static com.game.match.tournament.TournamentFixture.ROUND_LIMIT;
import static com.game.match.tournament.TournamentFixture.fighter;
import static com.game.match.tournament.TournamentFixture.name;
import static com.game.match.tournament.TournamentFixture.result;
import static com.game.match.tournament.TournamentFixture.tip;
import static com.game.match.tournament.TournamentSql.BYE;
import static com.game.match.tournament.TournamentSql.CAPTAIN;
import static com.game.match.tournament.TournamentSql.DRAFT;
import static com.game.match.tournament.TournamentSql.ELIMINATED;
import static com.game.match.tournament.TournamentSql.INTERMISSION;
import static com.game.match.tournament.TournamentSql.KNOCKOUT;
import static com.game.match.tournament.TournamentSql.QUALIFIER;
import static com.game.match.tournament.TournamentSql.REGISTERED;
import static com.game.match.tournament.TournamentSql.REGISTRATION;
import static com.game.match.tournament.TournamentSql.SETTLED;
import static com.game.match.tournament.TournamentSql.WAITING;
import static com.game.proto.eBattleOutcome.BATTLE_OUTCOME_DRAW_VALUE;
import static com.game.proto.eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN;
import static com.game.proto.eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN;
import static com.game.proto.match.TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_CHAMPION_VALUE;
import static com.game.proto.match.TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_CHEER_VALUE;
import static com.game.proto.match.TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_PARTICIPANT_VALUE;
import static com.game.proto.match.TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_RUNNER_UP_VALUE;
import static com.game.proto.match.TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_THIRD_PLACE_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentAlreadyCheered_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentPredictionClosed_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentPredictionTargetInvalid_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentSquadNotFound_VALUE;
import static com.game.table.MatchErrorTip.match_error.kMatchTournamentStageClosed_VALUE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.match.feature.pb.MatchTournamentMatchRow;
import com.game.match.feature.pb.MatchTournamentMemberRow;
import com.game.match.feature.pb.MatchTournamentPredictionRow;
import com.game.match.feature.pb.MatchTournamentPredictorRow;
import com.game.match.feature.pb.MatchTournamentRewardRow;
import com.game.match.feature.pb.MatchTournamentSeasonRow;
import com.game.match.feature.pb.MatchTournamentSquadRow;
import com.game.match.tournament.TournamentStore.PredictOutcome;
import com.game.proto.BattleSettlementData;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.game.proto.match.GetTournamentPredictionBoardResponse;
import com.game.proto.match.ListTournamentStandingsResponse;
import com.game.proto.match.TournamentHighlightTag;
import com.game.proto.match.TournamentMatchView;
import com.game.proto.match.TournamentPredictionRankEntry;
import com.game.proto.match.TournamentSeasonView;
import com.game.proto.match.TournamentSquadState;
import com.game.proto.match.TournamentSquadView;
import com.game.table.TournamentRuleTable;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 赛季推进、战果落定、到期裁决、结算发奖与只读页面；场景与 Go 版 {@code authority/tournament*_test.go} 相同。 */
class TournamentSeasonTest {

    private static final long DAY_MS = 86_400_000L;

    private final TournamentFixture f = new TournamentFixture();

    @AfterEach
    void close() {
        f.close();
    }

    /** 玩家号 → 奖励档类；一人两份奖就报错。 */
    private Map<Long, Integer> rewards() throws SQLException {
        Map<Long, Integer> kinds = new TreeMap<>();
        for (MatchTournamentRewardRow r : f.sql.read(c -> TournamentSql.list(c, MatchTournamentRewardRow.class, "season_id=?", 1))) {
            assertThat(kinds.put(r.getPlayerId(), r.getTierKind())).as("player " + r.getPlayerId()).isNull();
        }
        return kinds;
    }

    // ---- 切阶段与名次 ----

    @Test
    void 第一次读就开出赛季_窗口按配表天数排_没到时刻不推进() throws Exception {
        TournamentSeasonView season = f.store.currentSeason();
        long start = season.getRegistrationStartMs();
        assertThat(start).isEqualTo(f.now.get());
        assertThat(season.getSeasonKey()).isEqualTo("ts1");
        assertThat(List.of(season.getQualifierStartMs(), season.getKnockoutStartMs(), season.getSettleStartMs(), season.getEndMs()))
                .containsExactly(start + 42 * DAY_MS, start + 49 * DAY_MS, start + 51 * DAY_MS, start + 56 * DAY_MS);
        f.advance(season.getQualifierStartMs() - 1);
        assertThat(f.season().getStage()).isEqualTo(REGISTRATION);
        f.advance(season.getQualifierStartMs());
        assertThat(f.season().getStage()).isEqualTo(QUALIFIER);
    }

    @Test
    void 只有打满保底场次的队进对阵树_不够格的出局_不上榜也没有奖() throws Exception {
        for (int i = 0; i < 4; i++) {
            f.register(101 + i, 1 + 10L * i);
        }
        f.toQualifier();
        f.qualifierRecord(101, 1, 0, 1);
        f.qualifierRecord(102, 0, 0, 2);
        f.qualifierRecord(103, 1, 0, 0);
        f.toKnockout();
        assertThat(f.season().getKnockoutTeamCount()).isEqualTo(2);
        ListTournamentStandingsResponse standings = f.store.listStandings(1, 0, 1, 20);
        assertThat(standings.getTotalSquads()).isEqualTo(2);
        assertThat(standings.getStandingsList()).extracting(TournamentSquadView::getSquadId).containsExactly(101L, 102L);
        for (long out : new long[] {103, 104}) {
            assertThat(f.squad(out).getState()).isEqualTo(ELIMINATED);
            assertThat(f.squad(out).getSeedRank() + f.squad(out).getFinalRank()).isZero();
        }

        f.advance(f.season().getSettleStartMs());
        assertThat(f.season().getStage()).isEqualTo(SETTLED);
        int first = TOURNAMENT_REWARD_TIER_CHAMPION_VALUE;
        int second = TOURNAMENT_REWARD_TIER_RUNNER_UP_VALUE;
        assertThat(rewards()).isEqualTo(Map.of(1L, first, 2L, first, 3L, first, 11L, second, 12L, second, 13L, second));
    }

    @Test
    void 三支队一场没打全部到期_按种子定名次_轮空的直接进决赛_发奖后开下一届() throws Exception {
        f.player(9, 1);
        f.register(100, 41);
        f.store.cheerSquad(9, 100);
        List<MatchTournamentMatchRow> bracket = f.bracketOf(3); // 100 号队一场没打，不进对阵树
        assertThat(bracket.getFirst().getState()).isEqualTo(BYE);
        assertThat(bracket.get(2).getSquadAId()).as("轮空的直接填进决赛").isEqualTo(101);
        f.player(10, 1);
        f.store.cheerSquad(10, 103);

        f.advance(f.season().getSettleStartMs());
        MatchTournamentSeasonRow settled = f.season();
        assertThat(settled.getStage()).isEqualTo(SETTLED);
        assertThat(settled.getChampionSquadId()).isEqualTo(101);
        assertThat(settled.getThirdPlaceSquadId()).as("另一场半决赛轮空，败者没有对手").isEqualTo(103);
        assertThat(List.of(f.squad(101).getFinalRank(), f.squad(102).getFinalRank(), f.squad(103).getFinalRank())).containsExactly(1, 2, 3);
        assertThat(rewards()).containsEntry(1L, TOURNAMENT_REWARD_TIER_CHAMPION_VALUE).containsEntry(12L, TOURNAMENT_REWARD_TIER_RUNNER_UP_VALUE)
                .containsEntry(23L, TOURNAMENT_REWARD_TIER_THIRD_PLACE_VALUE).containsEntry(10L, TOURNAMENT_REWARD_TIER_CHEER_VALUE)
                .hasSize(10).doesNotContainKey(9L);
        MatchTournamentRewardRow frozen = f.sql.read(c -> TournamentSql.one(c, MatchTournamentRewardRow.class, "player_id=?", 1L));
        assertThat(frozen.getMailTitle()).isEqualTo("@@i18n:tbl:TournamentReward:" + frozen.getTierId() + ":mail_title");
        assertThat(frozen.getAttachments().isEmpty()).isFalse();

        f.advance(settled.getEndMs() - 1);
        assertThat(f.season().getSeasonId()).isEqualTo(1);
        f.advance(settled.getEndMs());
        assertThat(f.season().getSeasonId()).isEqualTo(2);
        assertThat(f.season().getStage()).isEqualTo(REGISTRATION);
        assertThat(f.season().getRegistrationStartMs()).isEqualTo(settled.getEndMs());
        assertThat(f.store.loadOverview(1, true).getHallOfFameList()).extracting(TournamentSeasonView::getChampionSquadId).containsExactly(101L);
    }

    @Test
    void 达标的只有一支队_不办淘汰赛_没有冠军只发参与奖() throws Exception {
        f.register(101, 1);
        f.player(9, 1);
        f.toQualifier();
        f.qualifierRecord(101, 2, 0, 0);
        f.toKnockout();
        assertThat(f.season().getKnockoutTeamCount()).isZero();
        assertThat(f.store.currentSeason().getCheerWindowOpen()).isFalse();
        assertThat(tip(() -> f.store.cheerSquad(9, 101))).isEqualTo(kMatchTournamentStageClosed_VALUE);
        f.advance(0);
        assertThat(f.season().getStage()).isEqualTo(SETTLED);
        assertThat(f.season().getChampionSquadId()).isZero();
        assertThat(f.squad(101).getFinalRank()).isZero();
        int participant = TOURNAMENT_REWARD_TIER_PARTICIPANT_VALUE;
        assertThat(rewards()).isEqualTo(Map.of(1L, participant, 2L, participant, 3L, participant));
        assertThat(f.store.loadOverview(1, true).getHallOfFameList()).isEmpty();
    }

    /** 扫尾有时间上限，慢机器上一拍做不完就接着推，与驱动每拍来一次相同。 */
    private void advanceTo(int stage, long atMs) throws SQLException {
        f.now.set(atMs);
        for (int beat = 0; beat < 200 && f.season().getStage() != stage; beat++) {
            f.store.advanceSeason(0L, f.ids::incrementAndGet);
        }
        assertThat(f.season().getStage()).isEqualTo(stage);
    }

    @Test
    void 大赛季分批扫尾与结算_名次连号_一人一份奖_同场猜中的都记上() throws Exception {
        int squads = 2 * TournamentSeasons.SWEEP_BATCH + 40;
        int fans = TournamentSeasons.SWEEP_BATCH + 100;
        f.store.currentSeason();
        MatchTournamentSeasonRow season = f.season();
        f.sql.inTx(c -> {
            for (int i = 0; i < squads; i++) {
                TournamentSql.DB.insert(c, MatchTournamentSquadRow.newBuilder().setSquadId(10_000 + i).setSeasonId(1).setName("队" + i).setNameNorm("队" + i)
                        .setCaptainPlayerId(20_000 + i).setState(DRAFT).setMemberCount(TournamentFixture.SIZE).setQualifierPlayed(2).build());
                TournamentSql.DB.insert(c, MatchTournamentMemberRow.newBuilder().setSeasonId(1).setPlayerId(20_000 + i).setSquadId(10_000 + i)
                        .setRole(CAPTAIN).setStarterSlot(1).build());
            }
            return null;
        });
        advanceTo(QUALIFIER, season.getQualifierStartMs());
        advanceTo(KNOCKOUT, season.getKnockoutStartMs());
        MatchTournamentMatchRow opening = f.bracket().getFirst(); // 头号对十六号种子
        f.sql.inTx(c -> {
            for (int i = 0; i < fans; i++) {
                TournamentSql.DB.insert(c, MatchTournamentPredictionRow.newBuilder().setSeasonId(1).setPlayerId(40_000 + i)
                        .setMatchId(opening.getMatchId()).setPredictedSquadId(opening.getSquadAId()).setRoundIndex(1).build());
                TournamentSql.DB.insert(c, MatchTournamentPredictorRow.newBuilder().setSeasonId(1).setPlayerId(40_000 + i).setTotalPredictions(1).build());
            }
            return null;
        });
        advanceTo(SETTLED, season.getSettleStartMs());

        Map<Long, Integer> registered = f.sql.read(c -> TournamentSql.tallySums(c, 1, TournamentSql.TALLY_REGISTERED, List.of(1L)));
        assertThat(registered).containsEntry(1L, squads);
        assertThat(f.season().getKnockoutRankedCount()).isEqualTo(squads);
        assertThat(f.numbers("SELECT final_rank FROM match_tournament_squad WHERE season_id=1 AND final_rank>16 ORDER BY squad_id"))
                .as("战绩相同按报名先后、队号排").isEqualTo(LongStream.rangeClosed(17, squads).boxed().toList());
        assertThat(rewards()).hasSize(squads);
        assertThat(f.number("SELECT COUNT(*) FROM match_tournament_predictor WHERE hit_count=1 AND total_points=?",
                TournamentRules.predictionWeightForRound(16, 1, false))).isEqualTo(fans);
        ListTournamentStandingsResponse second = f.store.listStandings(1, 0, 2, 20);
        assertThat(second.getTotalSquads()).isEqualTo(squads);
        assertThat(second.getStandingsList()).extracting(TournamentSquadView::getFinalRank).isEqualTo(IntStream.rangeClosed(21, 40).boxed().toList());
    }

    // ---- 到期裁决 ----

    @Test
    void 到了结算时刻还有一局在打就等它_打完按已打的比分判_不按种子() throws Exception {
        long id = f.bracketOf(2).getFirst().getMatchId();
        f.start(1, id);
        long battleId = f.start(11, id).getBattleId();
        long settleMs = f.season().getSettleStartMs();
        assertThatThrownBy(() -> f.advance(settleMs)).isInstanceOf(TournamentSeasons.GamesInFlightException.class);
        assertThat(f.season().getStage()).isEqualTo(KNOCKOUT);
        f.finish(battleId, false);
        f.advance(0);
        assertThat(f.season().getStage()).isEqualTo(SETTLED);
        assertThat(f.season().getChampionSquadId()).isEqualTo(102);
    }

    @Test
    void 决赛到期时上一轮还在打_先不判_等人来齐() throws Exception {
        List<MatchTournamentMatchRow> bracket = f.bracketOf(3);
        long semi = bracket.get(1).getMatchId();
        long fin = bracket.get(2).getMatchId();
        f.start(11, semi);
        long battleId = f.start(21, semi).getBattleId();
        f.advance(bracket.get(2).getDeadlineMs());
        assertThat(f.match(fin).getState()).isEqualTo(WAITING);
        f.finish(battleId, false);
        f.advance(0);
        assertThat(f.match(semi).getWinnerSquadId()).as("一局领先的一方").isEqualTo(103);
        assertThat(f.season().getChampionSquadId()).isEqualTo(101);
        assertThat(f.season().getThirdPlaceSquadId()).isEqualTo(102);
    }

    @Test
    void 双方都没打完_胜场多的先_再看谁按了开始_最后看种子() {
        assertThat(overdue(0, 1, true, false, 1, 2)).isFalse();
        assertThat(overdue(1, 1, false, true, 1, 2)).isFalse();
        assertThat(overdue(0, 0, false, false, 2, 1)).isFalse();
        assertThat(overdue(0, 0, true, true, 1, 3)).isTrue();
        assertThat(overdue(0, 0, false, false, 0, 4)).as("没有种子的排后面").isFalse();
        assertThat(overdue(0, 0, false, false, 4, 0)).isTrue();
    }

    private static boolean overdue(int winsA, int winsB, boolean readyA, boolean readyB, int seedA, int seedB) {
        return TournamentResults.sideAWinsOverdue(MatchTournamentMatchRow.newBuilder().setWinsA(winsA).setWinsB(winsB)
                .setReadyA(readyA).setReadyB(readyB).build(), seedA, seedB);
    }

    @Test
    void 赛季拨到将来_就绪超时仍按真实时钟算() throws Exception {
        f.register(101, 1);
        f.register(102, 11);
        MatchTournamentSeasonRow season = f.season();
        f.store.advanceSeason(season.getQualifierStartMs(), f.ids::incrementAndGet);
        f.qualifierRecord(101, 2, 0, 0);
        f.qualifierRecord(102, 1, 0, 1);
        f.store.advanceSeason(season.getKnockoutStartMs(), f.ids::incrementAndGet);
        long id = f.bracket().getFirst().getMatchId();
        f.store.prepareMatch(1, id, List.of(), 0);
        assertThat(f.store.prepareMatch(11, id, List.of(), 0).launch()).isNotNull();
        f.now.addAndGet(2 * TournamentLaunches.STALE_READY_MS);
        f.store.releaseStale();
        assertThat(f.match(id).getState()).isEqualTo(WAITING);
    }

    // ---- 战果 ----

    /** 101 做主、对 102 的一场海选，返回战斗号。 */
    private long qualifierGame() throws Exception {
        f.start(1, 0);
        f.now.incrementAndGet();
        return f.start(11, 0).getBattleId();
    }

    @Test
    void 打满回合上限_攻方还有人站着是平局_全灭了才算守方胜() throws Exception {
        f.register(101, 1);
        f.register(102, 11);
        f.toQualifier();
        // 引擎打满二十回合一律报守方胜
        assertThat(f.apply(result(qualifierGame(), BATTLE_OUTCOME_SIDE_B_WIN, ROUND_LIMIT, fighter(1, 0, 500), fighter(2, 0, 0), fighter(11, 1, 800)))).isTrue();
        assertThat(List.of(f.squad(101).getQualifierDraws(), f.squad(102).getQualifierDraws())).containsExactly(1, 1);
        assertThat(f.squad(102).getQualifierPoints()).isEqualTo(TournamentFixture.TABLES.rule().getQualifierDrawPoints());

        assertThat(f.apply(result(qualifierGame(), BATTLE_OUTCOME_SIDE_B_WIN, ROUND_LIMIT, fighter(1, 0, 0), fighter(2, 0, 0), fighter(11, 1, 800)))).isTrue();
        assertThat(f.squad(101).getQualifierLosses()).isEqualTo(1);
        assertThat(f.squad(102).getQualifierWins()).isEqualTo(1);
    }

    @Test
    void 淘汰赛打满回合_按存活与气血定胜者_没打满的照引擎的胜负() throws Exception {
        MatchTournamentMatchRow semi = f.bracketOf(4).getFirst();
        long id = semi.getMatchId();
        f.start(1, id);
        long first = f.start(31, id).getBattleId();
        f.apply(result(first, BATTLE_OUTCOME_SIDE_B_WIN, ROUND_LIMIT, fighter(1, 0, 900), fighter(2, 0, 900), fighter(31, 1, 1_000)));
        assertThat(f.match(id).getOutcome()).isEqualTo(BATTLE_OUTCOME_DRAW_VALUE);
        assertThat(f.match(id).getWinsA()).as("攻方活着的多").isEqualTo(1);
        f.nextGame(id);
        f.apply(result(f.match(id).getBattleId(), BATTLE_OUTCOME_SIDE_B_WIN, ROUND_LIMIT - 1, fighter(1, 0, 900), fighter(2, 0, 900), fighter(31, 1, 1)));
        assertThat(f.match(id).getState()).isEqualTo(INTERMISSION);
        assertThat(f.match(id).getWinsB()).isEqualTo(1);
    }

    private static BattleResultEvent damage(long battleId, long playerId, int team, long amount) {
        return result(battleId, BATTLE_OUTCOME_SIDE_A_WIN, 6,
                BattleSettlementData.newBuilder().setPlayerId(playerId).setPlayerTeamIndex(team).setTotalDamageDealt(amount).build());
    }

    @Test
    void 最有价值道友取各局评分最高的一次_决赛的记进赛季() throws Exception {
        long id = f.bracketOf(2).getFirst().getMatchId();
        f.start(1, id);
        f.apply(damage(f.start(11, id).getBattleId(), 2, 0, 30_000));
        f.nextGame(id);
        f.apply(damage(f.match(id).getBattleId(), 3, 0, 10_000));
        MatchTournamentMatchRow done = f.match(id);
        assertThat(done.getMvpPlayerId()).isEqualTo(2);
        assertThat(done.getMvpPlayerName()).isEqualTo(name(2));
        assertThat(done.getMvpSquadId()).isEqualTo(101);
        assertThat(f.season().getFinalMvpPlayerName()).isEqualTo(name(2));
        assertThat(f.season().getFinalMvpScore()).isEqualTo(done.getMvpScore());
        assertThat(f.season().getChampionHonorBits() & TournamentRules.HONOR_BIT_SWEEP).isNotZero();
    }

    /** 另起一个事务做一件事：握着锁的那一笔提交之前它应当一直等着。 */
    private static <T> CompletableFuture<T> blocked(Callable<T> work) {
        CompletableFuture<T> done = new CompletableFuture<>();
        Thread.startVirtualThread(() -> {
            try {
                done.complete(work.call());
            } catch (Throwable e) {
                done.completeExceptionally(e);
            }
        });
        assertThatThrownBy(() -> done.get(300, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
        return done;
    }

    @Test
    void 注销清理还没提交时落战果_等它提交_不把名字写回来() throws Exception {
        f.register(101, 1);
        f.register(102, 11);
        f.register(103, 21); // 不在场上的一队，清理锁的是他们的队：挡住战果的只有成员行
        f.toQualifier();
        long battleId = qualifierGame();
        long matchId = f.sql.read(c -> TournamentSql.number(c, "SELECT match_id FROM match_tournament_match WHERE battle_id=?", battleId));
        f.deletePlayer(21);
        CompletableFuture<Boolean> applied = f.sql.inTx(c -> {
            assertThat(TournamentPurge.purgeSeasonsTx(c, 21)).isTrue();
            return blocked(() -> f.apply(damage(battleId, 21, 0, 30_000)));
        });
        assertThat(applied.get(10, TimeUnit.SECONDS)).isTrue();
        assertThat(f.match(matchId).getMvpPlayerName()).isEqualTo("#21");
    }

    @Test
    void 注销清理先锁赛季再动对局_与结算中的事务不互等() throws Exception {
        long id = f.bracketOf(2).getFirst().getMatchId();
        f.start(1, id);
        f.apply(damage(f.start(11, id).getBattleId(), 2, 0, 30_000));
        f.deletePlayer(2);
        CompletableFuture<Boolean> purged = f.sql.inTx(c -> {
            TournamentSql.lockSeason(c, 1);
            CompletableFuture<Boolean> waiting = blocked(() -> f.sql.inTx(other -> TournamentPurge.purgeTx(other, 2)));
            TournamentSql.lockMatch(c, id); // 清理若先锁了对局，这里就死锁
            return waiting;
        });
        assertThat(purged.get(10, TimeUnit.SECONDS)).as("没有剩").isFalse();
        assertThat(f.match(id).getMvpPlayerName()).isEmpty();
    }

    // ---- 助威与预测 ----

    /** 总览与积分榜两页上「现在收不收助威」。 */
    private List<Boolean> cheerWindows() throws SQLException {
        return List.of(f.store.loadOverview(0, false).getCurrentSeason().getCheerWindowOpen(),
                f.store.listStandings(1, 0, 1, 20).getSeason().getCheerWindowOpen());
    }

    @Test
    void 助威一人一票_对阵树有一场就绪就关_两页同一个判定() throws Exception {
        long semi = f.bracketOf(4).getFirst().getMatchId();
        f.player(9, 1);
        f.player(10, 1);
        assertThat(f.store.cheerSquad(9, 101)).isEqualTo(1);
        assertThat(tip(() -> f.store.cheerSquad(9, 102))).isEqualTo(kMatchTournamentAlreadyCheered_VALUE);
        assertThat(tip(() -> f.store.cheerSquad(10, 999))).isEqualTo(kMatchTournamentSquadNotFound_VALUE);
        f.store.prepareMatch(1, semi, List.of(), 0);
        assertThat(cheerWindows()).as("只有一方按了开始").containsExactly(true, true);
        f.store.prepareMatch(31, semi, List.of(), 0);
        assertThat(cheerWindows()).containsExactly(false, false);
        assertThat(tip(() -> f.store.cheerSquad(10, 101))).isEqualTo(kMatchTournamentStageClosed_VALUE);
    }

    @Test
    void 结算开工以后_助威与预测都不收() throws Exception {
        long id = f.bracketOf(2).getFirst().getMatchId();
        f.player(9, 1);
        f.sql.inTx(c -> TournamentSql.exec(c, "UPDATE match_tournament_season SET settle_step=1 WHERE season_id=1"));
        assertThat(tip(() -> f.store.cheerSquad(9, 101))).isEqualTo(kMatchTournamentStageClosed_VALUE);
        assertThat(tip(() -> f.store.predictMatch(9, name(9), id, 101))).isEqualTo(kMatchTournamentStageClosed_VALUE);
    }

    @Test
    void 神机问道_开打前可以改选_系列赛开打就锁_猜中的上榜() throws Exception {
        MatchTournamentMatchRow fin = f.bracketOf(2).getFirst();
        long id = fin.getMatchId();
        for (long fan : new long[] {9_001, 9_002, 9_003}) {
            f.player(fan, 1);
        }
        assertThat(f.store.predictMatch(9_001, "", id, 101)).isEqualTo(new PredictOutcome(1, 0));
        f.store.predictMatch(9_002, name(9_002), id, 101);
        assertThat(f.store.predictMatch(9_002, name(9_002), id, 102)).isEqualTo(new PredictOutcome(1, 1));
        assertThat(f.store.predictMatch(9_003, name(9_003), id, 102)).isEqualTo(new PredictOutcome(1, 2));
        assertThat(tip(() -> f.store.predictMatch(9_003, name(9_003), id, 999))).isEqualTo(kMatchTournamentPredictionTargetInvalid_VALUE);

        f.play(fin, false);
        assertThat(tip(() -> f.store.predictMatch(9_001, "", id, 102))).as("打过一局，局间也不收").isEqualTo(kMatchTournamentPredictionClosed_VALUE);
        f.nextGame(id);
        f.finish(f.match(id).getBattleId(), false);
        f.advance(0);

        GetTournamentPredictionBoardResponse board = f.store.loadPredictionBoard(1, 9_003);
        assertThat(board.getTopPredictorsList()).extracting(TournamentPredictionRankEntry::getPlayerId).containsExactly(9_002L, 9_003L, 9_001L);
        assertThat(board.getTopPredictors(0).getTotalPredictions()).as("改选不算第二次").isEqualTo(1);
        assertThat(board.getTopPredictors(2).getPlayerName()).as("没名字的显示编号").isEqualTo("#9001");
        assertThat(board.getMyRank()).isEqualTo(2);
        assertThat(board.getMyHitCount()).isEqualTo(1);
        assertThat(board.getMyTotalPoints()).isEqualTo(TournamentRules.predictionWeightForRound(2, 1, false));
        assertThat(board.getMyPredictions(0).getWinnerSquadId()).isEqualTo(102);
        assertThat(board.getMyPredictions(0).getResultState()).isEqualTo(1);
        TournamentMatchView shown = f.store.listStandings(1, 9_003, 1, 20).getKnockoutBracket(0);
        assertThat(List.of(shown.getPredictCountA(), shown.getPredictCountB())).containsExactly(1, 2);
        assertThat(shown.getMyPredictedSquadId()).isEqualTo(102);
    }

    @Test
    void 规则开关_各关各的_关了就拒_总开关关着也不收助威() throws Exception {
        List<Consumer<TournamentRuleTable.Builder>> switches = List.of(rule -> rule.setWarmupSparEnabled(false),
                rule -> rule.setPredictionEnabled(false), rule -> rule.setLeylineBanEnabled(false));
        for (int i = 0; i < switches.size(); i++) {
            try (TournamentFixture one = new TournamentFixture(TournamentFixture.tables(switches.get(i)))) {
                TournamentSeasonView season = one.store.currentSeason();
                assertThat(List.of(season.getWarmupSparEnabled(), season.getPredictionEnabled(), season.getLeylineBanEnabled()))
                        .containsExactly(i != 0, i != 1, i != 2);
                assertThat(List.of(season.getEnabled(), season.getCheerWindowOpen())).containsOnly(true);
            }
        }
        try (TournamentFixture off = new TournamentFixture(TournamentFixture.tables(rule -> rule.setPredictionEnabled(false).setLeylineBanEnabled(false)))) {
            long id = off.bracketOf(2).getFirst().getMatchId();
            off.player(9, 1);
            assertThat(tip(() -> off.store.predictMatch(9, name(9), id, 101))).isEqualTo(kMatchTournamentStageClosed_VALUE);
            assertThat(tip(() -> off.store.banLeyline(1, id, 1))).isEqualTo(kMatchTournamentStageClosed_VALUE);
        }
        try (TournamentFixture closed = new TournamentFixture(TournamentFixture.tables(rule -> rule.setEnabled(false)))) {
            TournamentSeasonView season = closed.store.currentSeason();
            assertThat(List.of(season.getEnabled(), season.getCheerWindowOpen())).containsOnly(false);
        }
    }

    // ---- 只读页面 ----

    @Test
    void 海选期积分榜按名次序分页_作废的队不上榜_页码再大也不溢出() throws Exception {
        f.register(101, 1);
        f.register(102, 11);
        f.register(103, 21);
        f.player(31, 20);
        f.store.createSquad(31, name(31), 1, "孤云", 0, 104);
        f.toQualifier();
        f.qualifierRecord(101, 1, 0, 0);
        f.qualifierRecord(102, 3, 0, 0);
        f.qualifierRecord(103, 2, 0, 0);
        ListTournamentStandingsResponse first = f.store.listStandings(0, 1, 1, 2);
        assertThat(first.getStandingsList()).extracting(TournamentSquadView::getSquadId).containsExactly(102L, 103L);
        assertThat(first.getTotalSquads()).isEqualTo(3);
        assertThat(first.getMySquad().getSquadId()).isEqualTo(101);
        assertThat(f.store.listStandings(0, 0, 2, 2).getStandingsList()).extracting(TournamentSquadView::getSquadId).containsExactly(101L);
        assertThat(f.store.listStandings(0, 0, 0x1000_0000, 16).getStandingsList()).isEmpty();
        assertThat(tip(() -> f.store.listStandings(9, 0, 1, 20))).as("没有这一届").isEqualTo(kMatchTournamentSquadNotFound_VALUE);
    }

    @Test
    void 切淘汰赛后扫尾还没排到的队_对外一律按出局() throws Exception {
        for (int i = 0; i < 3; i++) {
            f.register(101 + i, 1 + 10L * i);
        }
        f.player(9, 1);
        f.toQualifier();
        f.qualifierRecord(101, 2, 0, 0);
        f.qualifierRecord(102, 1, 0, 1);
        f.toKnockout();
        f.sql.inTx(c -> TournamentSql.exec(c, "UPDATE match_tournament_squad SET state=? WHERE squad_id=103", REGISTERED));
        assertThat(f.store.loadOverview(21, false).getMySquad().getState()).isEqualTo(TournamentSquadState.TOURNAMENT_SQUAD_STATE_ELIMINATED);
        assertThat(tip(() -> f.store.cheerSquad(9, 103))).isEqualTo(kMatchTournamentSquadNotFound_VALUE);
        assertThat(tip(() -> f.store.prepareMatch(21, 0, List.of(), 0))).isEqualTo(kMatchTournamentStageClosed_VALUE);
    }

    @Test
    void 总览_只列还有效的邀请_海选对局排在热身之前_助威的队带名字() throws Exception {
        f.draft(101, 1);
        f.draft(102, 11);
        f.player(9, 20);
        f.store.inviteMember(1, 9, name(1));
        f.store.inviteMember(11, 9, name(11));
        f.store.registerSquad(11); // 报名锁定，那张邀请作废
        assertThat(f.store.loadOverview(9, false).getPendingInvitesList()).singleElement().satisfies(invite -> {
            assertThat(invite.getSquadId()).isEqualTo(101);
            assertThat(invite.getInviterName()).isEqualTo(name(1));
            assertThat(invite.getCurrentMemberCount()).isEqualTo(TournamentFixture.SIZE);
        });
        f.store.cheerSquad(9, 102);
        assertThat(f.store.loadOverview(9, false).getMyCheeredSquadName()).isEqualTo("战队102");

        long warmup = f.store.prepareWarmup(11, 0, 0, List.of(), 5_001).getMatchId();
        assertThat(f.store.loadOverview(12, false).getMyActiveMatch().getMatchId()).isEqualTo(warmup);
        assertThat(f.store.loadOverview(12, false).getMySquad().getCheerCount()).isEqualTo(1);
        f.toQualifier();
        long qualifier = f.start(11, 0).getMatchId();
        assertThat(f.store.loadOverview(12, false).getMyActiveMatch().getMatchId()).isEqualTo(qualifier);
    }

    @Test
    void 名局录_决赛没打时半决赛不冒充决赛_淘汰赛回放全服可看() throws Exception {
        long id = f.bracketOf(4).getFirst().getMatchId();
        f.playSeries(id, true);
        assertThat(f.store.loadHighlights(1).getHighlightsList()).singleElement()
                .satisfies(shown -> assertThat(shown.getTag()).isEqualTo(TournamentHighlightTag.TOURNAMENT_HIGHLIGHT_TAG_HIGH_MVP));
        long battleId = f.sql.read(c -> TournamentSql.gameBattleIds(c, id)).getFirst();
        assertThat(f.store.isPublicKnockoutReplayAllowed(battleId)).isTrue();
        assertThat(f.store.isPublicKnockoutReplayAllowed(404)).isFalse();

        try (TournamentFixture off = new TournamentFixture(TournamentFixture.tables(rule -> rule.setPublicKnockoutReplay(false)))) {
            long hidden = off.bracketOf(4).getFirst().getMatchId();
            off.playSeries(hidden, true);
            assertThat(off.store.loadHighlights(1).getHighlightsList()).isEmpty();
            assertThat(off.store.isPublicKnockoutReplayAllowed(off.sql.read(c -> TournamentSql.gameBattleIds(c, hidden)).getFirst())).isFalse();
        }
    }
}
