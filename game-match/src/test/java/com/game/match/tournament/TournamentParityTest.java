package com.game.match.tournament;

import static com.game.proto.eBattleOutcome.BATTLE_OUTCOME_DRAW;
import static com.game.proto.eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN;
import static com.game.proto.eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN;
import static org.assertj.core.api.Assertions.assertThat;

import com.game.common.workshard.LoopLiveness;
import com.game.match.dispatch.MatchMethods;
import com.game.match.metrics.MatchMetrics;
import com.game.match.metrics.MetricLabels;
import com.game.match.rating.RatingStore;
import com.game.match.report.BattleReportStore;
import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.BattleReplayEnvelope;
import com.game.proto.BattleSettlementData;
import com.game.proto.CreateBattleRequest;
import com.game.proto.TipInfoMessage;
import com.game.proto.TournamentLeylineElement;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.game.proto.eBattleOutcome;
import com.game.proto.eBattleReplayCodec;
import com.game.proto.match.BanTournamentLeylineRequest;
import com.game.proto.match.BanTournamentLeylineResponse;
import com.game.proto.match.CheerTournamentSquadRequest;
import com.game.proto.match.CheerTournamentSquadResponse;
import com.game.proto.match.ClaimTournamentRewardRequest;
import com.game.proto.match.ClaimTournamentRewardResponse;
import com.game.proto.match.CreateTournamentSquadRequest;
import com.game.proto.match.CreateTournamentSquadResponse;
import com.game.proto.match.GetTournamentHighlightsRequest;
import com.game.proto.match.GetTournamentHighlightsResponse;
import com.game.proto.match.GetTournamentOverviewRequest;
import com.game.proto.match.GetTournamentOverviewResponse;
import com.game.proto.match.GetTournamentPredictionBoardRequest;
import com.game.proto.match.GetTournamentPredictionBoardResponse;
import com.game.proto.match.InviteTournamentMemberRequest;
import com.game.proto.match.InviteTournamentMemberResponse;
import com.game.proto.match.ListTournamentStandingsRequest;
import com.game.proto.match.ListTournamentStandingsResponse;
import com.game.proto.match.MatchMode;
import com.game.proto.match.PredictTournamentMatchRequest;
import com.game.proto.match.PredictTournamentMatchResponse;
import com.game.proto.match.RegisterTournamentSquadRequest;
import com.game.proto.match.RegisterTournamentSquadResponse;
import com.game.proto.match.RespondTournamentInviteRequest;
import com.game.proto.match.RespondTournamentInviteResponse;
import com.game.proto.match.StartTournamentMatchRequest;
import com.game.proto.match.StartTournamentMatchResponse;
import com.game.proto.match.StartTournamentWarmupRequest;
import com.game.proto.match.StartTournamentWarmupResponse;
import com.game.proto.match.TournamentHighlightEntry;
import com.game.proto.match.TournamentHighlightTag;
import com.game.proto.match.TournamentMatchState;
import com.game.proto.match.TournamentMatchView;
import com.game.proto.match.TournamentPlayerRewardView;
import com.game.proto.match.TournamentRewardTierKind;
import com.game.proto.match.TournamentSeasonView;
import com.game.proto.match.TournamentStage;
import com.game.proto.match.UpdateTournamentLineupRequest;
import com.game.proto.match.UpdateTournamentLineupResponse;
import com.game.proto.match.UpdateTournamentSquadEmblemRequest;
import com.game.proto.match.UpdateTournamentSquadEmblemResponse;
import com.game.table.MatchErrorTip;
import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import com.google.protobuf.MessageLite;
import com.google.protobuf.Parser;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * 一届群仙问道赛从报名走到下一届：全程走客户端协议、后台驱动的节拍与战果入账口（{@link RatingStore}），钉住各段之间接得上。
 * 每条规则自己的边角在同包的其它用例里。
 */
class TournamentParityTest {

    private static final long[][] ROSTERS = {{1001, 1002, 1003, 1004}, {2001, 2002, 2003}, {3001, 3002, 3003}, {4001, 4002, 4003}};
    private static final List<String> NAMES = List.of("太玄剑阁", "青云仙宗", "昆仑道盟", "天衍古派");
    private static final long CHEERER = 9001;
    private static final long PREDICTOR = 9601;
    private static final long STRANGER = 9999;

    private final TournamentFixture f = new TournamentFixture();
    private final TournamentService service = f.service(f.launcher, null, (playerId, reward, attachments) -> 600_000 + reward.tierKind(), false);
    private final TournamentSeasonDriver driver = new TournamentSeasonDriver(f.store, f.ids::incrementAndGet, () -> true, service::launch,
            true, new LoopLiveness("match", "tournament_driver"));
    private final RatingStore ratings = new RatingStore(RatingStore.connections(f.db.dataSource), dungeonId -> TournamentFixture.ROUND_LIMIT,
            new MatchMetrics(new SimpleMeterRegistry(), new MetricLabels(id -> true)), f.now::get).withTournamentStore(f.store);
    private final long[] squads = new long[ROSTERS.length];

    @AfterEach
    void close() {
        driver.close();
        f.close();
    }

    @Test
    void 一届赛事_报名热身海选淘汰赛结算领奖_接着开下一届() throws Exception {
        signUp();
        warmUp();
        // 开战时场景快照带回真名与外观，冠军名册用的就是它
        f.store.syncMemberProfiles(1, List.of(
                BattlePlayerSnapshot.newBuilder().setPlayerId(1001).setPlayerName("姜太公").setClassId(1).setGender(1).setAppearanceId("jiangziya").build(),
                BattlePlayerSnapshot.newBuilder().setPlayerId(1002).setPlayerName("吕纯阳").setClassId(2).setGender(1).setAppearanceId("ludongbin").build()));

        // 海选：每队两场，1 队全胜，2、3 队各一胜，4 队全负
        tickAt(f.season().getQualifierStartMs());
        assertThat(currentSeason().getStage()).isEqualTo(TournamentStage.TOURNAMENT_STAGE_QUALIFIER);
        long qualifierBattle = qualifier(0, 1);
        qualifier(2, 3);
        qualifier(0, 2);
        qualifier(1, 3);

        // 淘汰赛：种子 1 对 4、2 对 3，四强起三局两胜，另有一场季军战
        tickAt(f.season().getKnockoutStartMs());
        List<TournamentMatchView> bracket = bracket();
        assertThat(currentSeason().getStage()).isEqualTo(TournamentStage.TOURNAMENT_STAGE_KNOCKOUT);
        assertThat(bracket).hasSize(4).allSatisfy(m -> assertThat(m.getBestOf()).isEqualTo(3));
        assertSides(bracket.get(0), squads[0], squads[3]);
        assertSides(bracket.get(1), squads[1], squads[2]);
        assertThat(bracket.get(3).getIsThirdPlace()).isTrue();
        f.player(PREDICTOR, 1);
        assertThat(predict(bracket.get(0), squads[0]).getPredictCountA()).isEqualTo(1);
        assertThat(tip(predict(bracket.get(1), squads[1]))).isZero();
        firstSemifinal(bracket.get(0));
        series(bracket.get(1), 0, BATTLE_OUTCOME_SIDE_B_WIN, BATTLE_OUTCOME_SIDE_A_WIN, BATTLE_OUTCOME_SIDE_A_WIN);

        // 决赛与季军战的对阵由半决赛推出来；打过的那场不再收预测
        bracket = bracket();
        assertThat(bracket.get(0).getGameBattleIdsCount()).isEqualTo(2);
        assertThat(bracket.get(0).getPublicReplayAvailable()).isTrue();
        assertSides(bracket.get(2), squads[0], squads[1]);
        assertSides(bracket.get(3), squads[3], squads[2]);
        assertThat(tip(predict(bracket.get(0), squads[0]))).isEqualTo(MatchErrorTip.match_error.kMatchTournamentPredictionClosed_VALUE);
        assertThat(tip(predict(bracket.get(2), squads[0]))).isZero();
        long finalBattle = series(bracket.get(2), 1001, BATTLE_OUTCOME_SIDE_A_WIN, BATTLE_OUTCOME_SIDE_A_WIN);
        driver.tick();
        assertThat(currentSeason().getStage()).as("季军战没打完不封榜").isEqualTo(TournamentStage.TOURNAMENT_STAGE_KNOCKOUT);
        series(bracket.get(3), 0, BATTLE_OUTCOME_SIDE_A_WIN, BATTLE_OUTCOME_SIDE_A_WIN);
        assertPublicReplay(finalBattle, qualifierBattle);

        // 结算：封冠军殿堂、名局录与问道榜，奖励能领一次
        driver.tick();
        assertHall();
        assertHighlights(finalBattle);
        assertThat(claimed(4001)).containsExactly(TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_THIRD_PLACE);
        assertThat(claimed(1004)).as("冠军队的替补同样有奖").containsExactly(TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_CHAMPION);
        assertThat(claimed(CHEERER)).containsExactly(TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_CHEER);
        GetTournamentPredictionBoardResponse board = ok(MatchMethods.GET_TOURNAMENT_PREDICTION_BOARD, PREDICTOR,
                GetTournamentPredictionBoardRequest.newBuilder().setSeasonId(1).build(), GetTournamentPredictionBoardResponse.parser());
        assertThat(board.getMyHitCount()).isEqualTo(3);
        assertThat(board.getMyTotalPoints()).as("半决赛两场各 3 分，决赛 5 分").isEqualTo(11);
        assertThat(board.getMyRank()).isEqualTo(1);
        assertThat(claimed(PREDICTOR)).containsExactly(TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_PREDICTION);
        assertThat(tip(claim(1004))).isEqualTo(MatchErrorTip.match_error.kMatchTournamentRewardUnavailable_VALUE);

        // 到期开下一届，上一届的冠军留在殿堂里
        tickAt(f.season().getEndMs());
        GetTournamentOverviewResponse next = overview(1001);
        assertThat(next.getCurrentSeason().getSeasonId()).isEqualTo(2);
        assertThat(next.getCurrentSeason().getStage()).isEqualTo(TournamentStage.TOURNAMENT_STAGE_REGISTRATION);
        assertThat(next.hasMySquad()).isFalse();
        assertThat(next.getHallOfFameList()).extracting(TournamentSeasonView::getChampionSquadName).containsExactly("太玄剑阁");
    }

    // ---- 各段 ----

    /** 四支队从建队走到报名；第一支多带一名替补，换了首发与队徽。 */
    private void signUp() throws Exception {
        for (int i = 0; i < ROSTERS.length; i++) {
            long captain = ROSTERS[i][0];
            for (long playerId : ROSTERS[i]) {
                f.player(playerId, 20);
            }
            squads[i] = ok(MatchMethods.CREATE_TOURNAMENT_SQUAD, captain, CreateTournamentSquadRequest.newBuilder().setSquadName(NAMES.get(i)).build(),
                    CreateTournamentSquadResponse.parser()).getSquad().getSquadId();
            for (int j = 1; j < ROSTERS[i].length; j++) {
                ok(MatchMethods.INVITE_TOURNAMENT_MEMBER, captain, InviteTournamentMemberRequest.newBuilder().setTargetPlayerId(ROSTERS[i][j]).build(),
                        InviteTournamentMemberResponse.parser());
                ok(MatchMethods.RESPOND_TOURNAMENT_INVITE, ROSTERS[i][j], RespondTournamentInviteRequest.newBuilder().setSquadId(squads[i]).setAccept(true).build(),
                        RespondTournamentInviteResponse.parser());
            }
        }
        ok(MatchMethods.UPDATE_TOURNAMENT_LINEUP, 1001, UpdateTournamentLineupRequest.newBuilder().addAllStarterPlayerIds(List.of(1001L, 1002L, 1004L)).build(),
                UpdateTournamentLineupResponse.parser());
        ok(MatchMethods.UPDATE_TOURNAMENT_SQUAD_EMBLEM, 1001, UpdateTournamentSquadEmblemRequest.newBuilder().setEmblemId(6).build(),
                UpdateTournamentSquadEmblemResponse.parser());
        for (long[] roster : ROSTERS) {
            ok(MatchMethods.REGISTER_TOURNAMENT_SQUAD, roster[0], RegisterTournamentSquadRequest.getDefaultInstance(), RegisterTournamentSquadResponse.parser());
        }
        f.player(CHEERER, 1);
        assertThat(ok(MatchMethods.CHEER_TOURNAMENT_SQUAD, CHEERER, CheerTournamentSquadRequest.newBuilder().setSquadId(squads[0]).build(),
                CheerTournamentSquadResponse.parser()).getSquadCheerCount()).isEqualTo(1);
    }

    /** 1 队点名约 2 队热身，打完不留战绩。 */
    private void warmUp() throws Exception {
        assertThat(warmUp(1001, squads[1], TournamentLeylineElement.TOURNAMENT_LEYLINE_FIRE).getBattleId()).isZero();
        f.now.incrementAndGet();
        StartTournamentWarmupResponse started = warmUp(2001, squads[0], TournamentLeylineElement.TOURNAMENT_LEYLINE_UNSPECIFIED);
        assertThat(started.getMatch().getCurrentLeylineElement()).isEqualTo(TournamentLeylineElement.TOURNAMENT_LEYLINE_FIRE);
        settle(started.getBattleId(), BATTLE_OUTCOME_SIDE_A_WIN, 4);
        assertThat(overview(1001).getMySquad().getQualifierPlayed()).isZero();
    }

    private StartTournamentWarmupResponse warmUp(long captain, long target, TournamentLeylineElement leyline) throws Exception {
        return ok(MatchMethods.START_TOURNAMENT_WARMUP, captain, StartTournamentWarmupRequest.newBuilder().setTargetSquadId(target).setLeylineElement(leyline).build(),
                StartTournamentWarmupResponse.parser());
    }

    /** 海选一局：先按开始的做 A 方，也由它赢。 */
    private long qualifier(int winner, int loser) throws Exception {
        assertThat(start(ROSTERS[winner][0], 0)).isZero();
        f.now.incrementAndGet();
        return settle(start(ROSTERS[loser][0], 0), BATTLE_OUTCOME_SIDE_A_WIN, 6);
    }

    /** 半决赛第一场：双方各禁一条灵脉；首局打满回合判平，按存活人数给 A；第二局局间到点由驱动开。 */
    private void firstSemifinal(TournamentMatchView match) throws Exception {
        ban(1001, match, TournamentLeylineElement.TOURNAMENT_LEYLINE_METAL);
        assertThat(ban(4001, match, TournamentLeylineElement.TOURNAMENT_LEYLINE_FIRE).getLeylineSequenceList()).hasSize(3).doesNotHaveDuplicates()
                .doesNotContain(TournamentLeylineElement.TOURNAMENT_LEYLINE_METAL, TournamentLeylineElement.TOURNAMENT_LEYLINE_FIRE);
        assertThat(start(1001, match.getMatchId())).isZero();
        settle(start(4001, match.getMatchId()), BATTLE_OUTCOME_DRAW, TournamentFixture.ROUND_LIMIT,
                TournamentFixture.fighter(1001, 0, 500), TournamentFixture.fighter(1002, 0, 300),
                TournamentFixture.fighter(4001, 1, 400), TournamentFixture.fighter(4002, 1, 0));
        TournamentMatchView intermission = overview(1001).getMyActiveMatch();
        assertThat(intermission.getState()).isEqualTo(TournamentMatchState.TOURNAMENT_MATCH_STATE_INTERMISSION);
        assertThat(List.of(intermission.getWinsA(), intermission.getWinsB(), intermission.getCurrentGameIndex())).containsExactly(1, 0, 2);
        tickAt(intermission.getIntermissionDeadlineMs());
        settle(f.match(match.getMatchId()).getBattleId(), BATTLE_OUTCOME_SIDE_A_WIN, 6);
    }

    /** 系列赛每一局都由双方队长当场按开始。{@code mvp} 非零时他是每一局 A 方输出最高的。返回首局的战斗号。 */
    private long series(TournamentMatchView match, long mvp, eBattleOutcome... outcomes) throws Exception {
        long captainA = f.squad(match.getSquadAId()).getCaptainPlayerId();
        long captainB = f.squad(match.getSquadBId()).getCaptainPlayerId();
        BattleSettlementData[] settlements = mvp == 0 ? new BattleSettlementData[0] : new BattleSettlementData[] {
                TournamentFixture.fighter(mvp, 0, 800).toBuilder().setTotalDamageDealt(18_000).setTotalHealingDone(2_400).setTotalControlsLanded(2).build(),
                TournamentFixture.fighter(captainB, 1, 0).toBuilder().setTotalDamageDealt(5_000).build()};
        long first = 0;
        for (eBattleOutcome outcome : outcomes) {
            assertThat(start(captainA, match.getMatchId())).isZero();
            long battleId = settle(start(captainB, match.getMatchId()), outcome, 6, settlements);
            first = first == 0 ? battleId : first;
        }
        return first;
    }

    /** 淘汰赛的战报谁都能看，海选的只有参战的人能看。 */
    private void assertPublicReplay(long knockoutBattle, long qualifierBattle) throws Exception {
        BattleReplayEnvelope replay = BattleReplayEnvelope.newBuilder().setFormatVersion(1).setCodec(eBattleReplayCodec.BATTLE_REPLAY_CODEC_GZIP)
                .setRawBytes(64).setPayload(ByteString.copyFromUtf8("tournament-replay")).build();
        try (Connection c = f.db.dataSource.getConnection()) {
            c.setAutoCommit(false);
            for (long battleId : new long[] {knockoutBattle, qualifierBattle}) {
                BattleReportStore.writeInTransaction(c, CreateBattleRequest.newBuilder().setBattleId(battleId)
                                .setMatchMode(MatchMode.MATCH_MODE_SEASON_TOURNAMENT_VALUE).setBattleConfigId(5).setRecordReplay(true)
                                .addPlayers(BattlePlayerSnapshot.newBuilder().setPlayerId(1001).setTeamIndex(0).setPlayerName("姜太公"))
                                .addPlayers(BattlePlayerSnapshot.newBuilder().setPlayerId(2001).setTeamIndex(1).setPlayerName("乙")).build(),
                        TournamentFixture.result(battleId, BATTLE_OUTCOME_SIDE_A_WIN, 6, TournamentFixture.fighter(1001, 0, 800),
                                TournamentFixture.fighter(2001, 1, 0)).toBuilder().setFinishedAtMs(f.now.get()).build(), replay, f.now.get());
            }
            c.commit();
        }
        BattleReportStore reports = new BattleReportStore(f.db.dataSource, f.store::isPublicKnockoutReplayAllowed);
        assertThat(reports.getReport(STRANGER, knockoutBattle)).isPresent();
        assertThat(reports.getReport(STRANGER, qualifierBattle)).isEmpty();
    }

    private void assertHall() throws Exception {
        GetTournamentOverviewResponse settled = overview(1004);
        TournamentSeasonView season = settled.getCurrentSeason();
        assertThat(season.getStage()).isEqualTo(TournamentStage.TOURNAMENT_STAGE_SETTLED);
        assertThat(season.getChampionSquadId()).isEqualTo(squads[0]);
        assertThat(season.getChampionEmblemId()).isEqualTo(6);
        assertThat(season.getThirdPlaceSquadId()).isEqualTo(squads[3]);
        assertThat(season.getFinalMvpPlayerId()).isEqualTo(1001);
        assertThat(season.getFinalMvpPlayerName()).isEqualTo("姜太公");
        assertThat(season.getChampionMembersList()).hasSize(4).first().satisfies(m -> assertThat(m.getAppearanceId()).isEqualTo("jiangziya"));
        assertThat(season.getChampionHonorBits() & (TournamentRules.HONOR_BIT_SWEEP | TournamentRules.HONOR_BIT_CHAMPION))
                .isEqualTo(TournamentRules.HONOR_BIT_SWEEP | TournamentRules.HONOR_BIT_CHAMPION);
        assertThat(settled.getMySquad().getHonorBits()).isEqualTo(season.getChampionHonorBits());
        assertThat(settled.getHallOfFameCount()).isEqualTo(1);
        assertThat(settled.getMyRewardsList()).extracting(TournamentPlayerRewardView::getTierKind)
                .containsExactly(TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_CHAMPION);
    }

    private void assertHighlights(long finalBattle) throws Exception {
        List<TournamentHighlightEntry> highlights = ok(MatchMethods.GET_TOURNAMENT_HIGHLIGHTS, STRANGER,
                GetTournamentHighlightsRequest.newBuilder().setSeasonId(1).build(), GetTournamentHighlightsResponse.parser()).getHighlightsList();
        assertThat(highlights).extracting(TournamentHighlightEntry::getTag).containsExactly(TournamentHighlightTag.TOURNAMENT_HIGHLIGHT_TAG_FINAL,
                TournamentHighlightTag.TOURNAMENT_HIGHLIGHT_TAG_BO3_THRILLER, TournamentHighlightTag.TOURNAMENT_HIGHLIGHT_TAG_THIRD_PLACE,
                TournamentHighlightTag.TOURNAMENT_HIGHLIGHT_TAG_HIGH_MVP);
        assertThat(highlights.getFirst().getMatch().getGameBattleIdsList()).contains(finalBattle);
    }

    // ---- 协议 ----

    private <R extends Message> R call(String method, long playerId, MessageLite request, Parser<R> response) throws Exception {
        return TournamentFixture.call(service, method, playerId, request, response);
    }

    private <R extends Message> R ok(String method, long playerId, MessageLite request, Parser<R> response) throws Exception {
        R reply = call(method, playerId, request, response);
        assertThat(tip(reply)).as(method).isZero();
        return reply;
    }

    private static int tip(Message reply) {
        return ((TipInfoMessage) reply.getField(reply.getDescriptorForType().findFieldByName("error_message"))).getId();
    }

    private GetTournamentOverviewResponse overview(long playerId) throws Exception {
        return ok(MatchMethods.GET_TOURNAMENT_OVERVIEW, playerId, GetTournamentOverviewRequest.newBuilder().setIncludeHistory(true).build(),
                GetTournamentOverviewResponse.parser());
    }

    private TournamentSeasonView currentSeason() throws Exception {
        return overview(STRANGER).getCurrentSeason();
    }

    private List<TournamentMatchView> bracket() throws Exception {
        return ok(MatchMethods.LIST_TOURNAMENT_STANDINGS, STRANGER, ListTournamentStandingsRequest.getDefaultInstance(),
                ListTournamentStandingsResponse.parser()).getKnockoutBracketList();
    }

    private static void assertSides(TournamentMatchView match, long squadA, long squadB) {
        assertThat(List.of(match.getSquadAId(), match.getSquadBId())).containsExactly(squadA, squadB);
    }

    /** 队长按开始；返回战斗号，还在等对面是 0。 */
    private long start(long captain, long matchId) throws Exception {
        return ok(MatchMethods.START_TOURNAMENT_MATCH, captain, StartTournamentMatchRequest.newBuilder().setMatchId(matchId).build(),
                StartTournamentMatchResponse.parser()).getBattleId();
    }

    private TournamentMatchView ban(long captain, TournamentMatchView match, TournamentLeylineElement leyline) throws Exception {
        return ok(MatchMethods.BAN_TOURNAMENT_LEYLINE, captain, BanTournamentLeylineRequest.newBuilder().setMatchId(match.getMatchId()).setLeylineElement(leyline).build(),
                BanTournamentLeylineResponse.parser()).getMatch();
    }

    private PredictTournamentMatchResponse predict(TournamentMatchView match, long squadId) throws Exception {
        return call(MatchMethods.PREDICT_TOURNAMENT_MATCH, PREDICTOR, PredictTournamentMatchRequest.newBuilder().setMatchId(match.getMatchId())
                .setPredictedSquadId(squadId).build(), PredictTournamentMatchResponse.parser());
    }

    private ClaimTournamentRewardResponse claim(long playerId) throws Exception {
        return call(MatchMethods.CLAIM_TOURNAMENT_REWARD, playerId, ClaimTournamentRewardRequest.newBuilder().setSeasonId(1).build(),
                ClaimTournamentRewardResponse.parser());
    }

    /** 领一次，返回领到的档；每份都记着自己那封信。 */
    private List<TournamentRewardTierKind> claimed(long playerId) throws Exception {
        ClaimTournamentRewardResponse reply = claim(playerId);
        assertThat(tip(reply)).isZero();
        assertThat(reply.getClaimedRewardsList()).allSatisfy(r -> assertThat(r.getMailId()).isEqualTo(600_000L + r.getTierKindValue()));
        return reply.getClaimedRewardsList().stream().map(TournamentPlayerRewardView::getTierKind).toList();
    }

    private void tickAt(long atMs) {
        f.now.set(atMs);
        driver.tick();
    }

    /** 战果入账，重复投递的第二次不再算。返回这一局的战斗号。 */
    private long settle(long battleId, eBattleOutcome outcome, int rounds, BattleSettlementData... settlements) throws Exception {
        assertThat(battleId).isPositive();
        BattleResultEvent event = TournamentFixture.result(battleId, outcome, rounds, settlements);
        assertThat(ratings.apply(event).outcome()).isEqualTo(RatingStore.Outcome.APPLIED);
        assertThat(ratings.apply(event).outcome()).as("重复投递").isEqualTo(RatingStore.Outcome.DUPLICATE);
        return battleId;
    }
}
