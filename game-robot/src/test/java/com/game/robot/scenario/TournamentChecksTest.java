package com.game.robot.scenario;

import static com.game.proto.match.TournamentMatchState.TOURNAMENT_MATCH_STATE_BYE;
import static com.game.proto.match.TournamentMatchState.TOURNAMENT_MATCH_STATE_READY;
import static com.game.proto.match.TournamentMatchState.TOURNAMENT_MATCH_STATE_WAITING_OPPONENT;
import static com.game.proto.match.TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_CHAMPION;
import static com.game.proto.match.TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_CHEER;
import static com.game.proto.match.TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_PREDICTION;
import static com.game.proto.match.TournamentStage.TOURNAMENT_STAGE_KNOCKOUT;
import static com.game.proto.match.TournamentStage.TOURNAMENT_STAGE_QUALIFIER;
import static com.game.proto.match.TournamentStage.TOURNAMENT_STAGE_REGISTRATION;
import static com.game.proto.match.TournamentStage.TOURNAMENT_STAGE_SETTLED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.proto.TipInfoMessage;
import com.game.proto.match.GetTournamentPredictionBoardResponse;
import com.game.proto.match.GmAdvanceTournamentStageResponse;
import com.game.proto.match.TournamentMatchState;
import com.game.proto.match.TournamentMatchView;
import com.game.proto.match.TournamentPlayerRewardView;
import com.game.proto.match.TournamentPredictionEntryView;
import com.game.proto.match.TournamentRewardDeliveryState;
import com.game.proto.match.TournamentRewardItem;
import com.game.proto.match.TournamentRewardTierKind;
import com.game.proto.match.TournamentSeasonView;
import com.game.proto.match.TournamentSquadView;
import com.game.proto.match.TournamentStage;
import com.game.robot.client.RobotException;
import com.game.robot.scenario.TournamentChecks.Prediction;
import com.game.robot.scenario.TournamentChecks.Rolled;
import com.game.table.MatchErrorTip;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

/** 赛事场景的纯判据：每条判据都要在服务端答错时真的报出来（对应 Go robot 的 tournament_*_smoke_scenario_test.go）。 */
class TournamentChecksTest {

    private static final int INTERNAL = MatchErrorTip.match_error.kMatchInternal_VALUE;
    /** 1–5 号种子依次是战队 11–15。 */
    private static final List<Long> BY_SEED = List.of(11L, 12L, 13L, 14L, 15L);
    private static final List<Integer> RANKS = List.of(1, 2, 3, 5, 4);

    private static TournamentSeasonView season(int seasonId, TournamentStage stage) {
        return TournamentSeasonView.newBuilder().setSeasonId(seasonId).setStage(stage).build();
    }

    private static GmAdvanceTournamentStageResponse reply(int tip, TournamentSeasonView season) {
        GmAdvanceTournamentStageResponse.Builder out = GmAdvanceTournamentStageResponse.newBuilder().setSeason(season);
        if (tip != 0) {
            out.setErrorMessage(TipInfoMessage.newBuilder().setId(tip));
        }
        return out.build();
    }

    // ---- GM 推进 ----

    @Test
    void 推进_赛季往前走了就采用_定时推进抢先走过也一样() throws Exception {
        TournamentSeasonView from = season(3, TOURNAMENT_STAGE_QUALIFIER);
        TournamentSeasonView knockout = season(3, TOURNAMENT_STAGE_KNOCKOUT);
        TournamentSeasonView settled = season(3, TOURNAMENT_STAGE_SETTLED);
        assertThat(TournamentChecks.advanced(from, reply(0, knockout))).isEqualTo(knockout);
        assertThat(TournamentChecks.advanced(from, reply(TournamentChecks.STAGE_CLOSED, settled))).isEqualTo(settled);
        TournamentSeasonView next = season(4, TOURNAMENT_STAGE_REGISTRATION);
        assertThat(TournamentChecks.advanced(settled, reply(0, next))).as("换季之后阶段回到报名期").isEqualTo(next);
    }

    @Test
    void 推进_赛季没动就失败_说清是哪一种() {
        TournamentSeasonView from = season(3, TOURNAMENT_STAGE_QUALIFIER);
        assertRefused(from, reply(0, from), "回包里是第 3 季");
        assertRefused(from, reply(0, TournamentSeasonView.getDefaultInstance()), "回包里是第 0 季");
        assertRefused(from, reply(TournamentChecks.STAGE_CLOSED, from), "tip=" + TournamentChecks.STAGE_CLOSED);
        assertRefused(from, reply(TournamentChecks.FEATURE_UNAVAILABLE, TournamentSeasonView.getDefaultInstance()), "GAME_RUN_MODE");
        assertRefused(from, reply(TournamentChecks.MATCH_NOT_READY, from), "本季还有对局");
        assertRefused(from, reply(INTERNAL, season(3, TOURNAMENT_STAGE_KNOCKOUT)), "tip=" + INTERNAL);
    }

    private static void assertRefused(TournamentSeasonView from, GmAdvanceTournamentStageResponse response, String why) {
        assertThatThrownBy(() -> TournamentChecks.advanced(from, response)).isInstanceOf(RobotException.class).hasMessageContaining(why);
    }

    /** 每次 GM 走一个阶段的服务端。 */
    private static TournamentSeasonView oneStage(TournamentSeasonView from) {
        return switch (from.getStage()) {
            case TOURNAMENT_STAGE_REGISTRATION -> season(from.getSeasonId(), TOURNAMENT_STAGE_QUALIFIER);
            case TOURNAMENT_STAGE_QUALIFIER -> season(from.getSeasonId(), TOURNAMENT_STAGE_KNOCKOUT);
            case TOURNAMENT_STAGE_KNOCKOUT -> season(from.getSeasonId(), TOURNAMENT_STAGE_SETTLED);
            default -> season(from.getSeasonId() + 1, TOURNAMENT_STAGE_REGISTRATION);
        };
    }

    @Test
    void 推到报名期_不要新赛季时在报名期就不动_否则一直推到下一季() throws Exception {
        TournamentSeasonView third = season(3, TOURNAMENT_STAGE_REGISTRATION);
        TournamentSeasonView fourth = season(4, TOURNAMENT_STAGE_REGISTRATION);
        assertThat(TournamentChecks.rollToRegistration(third, false, TournamentChecksTest::oneStage)).isEqualTo(new Rolled(third, 0));
        assertThat(TournamentChecks.rollToRegistration(third, true, TournamentChecksTest::oneStage)).isEqualTo(new Rolled(fourth, 4));
        assertThat(TournamentChecks.rollToRegistration(season(3, TOURNAMENT_STAGE_KNOCKOUT), false, TournamentChecksTest::oneStage))
                .isEqualTo(new Rolled(fourth, 2));
        assertThat(TournamentChecks.rollToRegistration(season(3, TOURNAMENT_STAGE_SETTLED), true, TournamentChecksTest::oneStage))
                .isEqualTo(new Rolled(fourth, 1));
        // 没有淘汰赛的赛季：海选推出去就被定时推进结算掉
        assertThat(TournamentChecks.rollToRegistration(season(3, TOURNAMENT_STAGE_QUALIFIER), true,
                from -> from.getStage() == TOURNAMENT_STAGE_QUALIFIER ? season(3, TOURNAMENT_STAGE_SETTLED) : oneStage(from))).isEqualTo(new Rolled(fourth, 2));
    }

    @Test
    void 推到报名期_推满八步还不到就停下() {
        AtomicInteger steps = new AtomicInteger();
        assertThatThrownBy(() -> TournamentChecks.rollToRegistration(season(3, TOURNAMENT_STAGE_QUALIFIER), true, from -> {
            steps.incrementAndGet();
            return season(3, from.getStage() == TOURNAMENT_STAGE_QUALIFIER ? TOURNAMENT_STAGE_KNOCKOUT : TOURNAMENT_STAGE_QUALIFIER);
        })).isInstanceOf(RobotException.class).hasMessageContaining("推了 8 步");
        assertThat(steps).hasValue(TournamentChecks.MAX_GM_STEPS);
    }

    // ---- 领奖 ----

    private static TournamentPlayerRewardView.Builder reward(TournamentRewardTierKind tier) {
        return TournamentPlayerRewardView.newBuilder().setSeasonId(3).setTierKind(tier).setGoldAmount(100).setMailId(9)
                .setDeliveryState(TournamentRewardDeliveryState.TOURNAMENT_REWARD_DELIVERY_CLAIMED);
    }

    @Test
    void 领奖_恰好要的几档各一条() {
        TournamentPlayerRewardView cheer = reward(TOURNAMENT_REWARD_TIER_CHEER).build();
        TournamentPlayerRewardView prediction = reward(TOURNAMENT_REWARD_TIER_PREDICTION).build();
        assertThat(TournamentChecks.claimProblem(List.of(prediction, cheer), 3, TOURNAMENT_REWARD_TIER_CHEER, TOURNAMENT_REWARD_TIER_PREDICTION)).isNull();
        assertThat(TournamentChecks.claimProblem(List.of(cheer), 3, TOURNAMENT_REWARD_TIER_CHEER, TOURNAMENT_REWARD_TIER_PREDICTION)).contains("没有领到");
        assertThat(TournamentChecks.claimProblem(List.of(), 3, TOURNAMENT_REWARD_TIER_CHEER)).contains("没有领到");
        assertThat(TournamentChecks.claimProblem(List.of(cheer, cheer), 3, TOURNAMENT_REWARD_TIER_CHEER)).as("同一档发了两份").contains("应该恰好");
        assertThat(TournamentChecks.claimProblem(List.of(cheer), 3, TOURNAMENT_REWARD_TIER_CHAMPION)).contains("应该恰好");
        assertThat(TournamentChecks.claimProblem(List.of(cheer), 4, TOURNAMENT_REWARD_TIER_CHEER)).as("别季的奖").contains("应该恰好");
    }

    @Test
    void 领奖_必须已领取_带附件的必须有邮件号() {
        assertThat(claimOf(reward(TOURNAMENT_REWARD_TIER_CHAMPION)
                .setDeliveryState(TournamentRewardDeliveryState.TOURNAMENT_REWARD_DELIVERY_CLAIMABLE))).contains("领完之后还是");
        assertThat(claimOf(reward(TOURNAMENT_REWARD_TIER_CHAMPION).setMailId(0))).contains("邮件号");
        assertThat(claimOf(reward(TOURNAMENT_REWARD_TIER_CHAMPION).setMailId(0).setGoldAmount(0)
                .addItems(TournamentRewardItem.getDefaultInstance()))).contains("邮件号");
        assertThat(claimOf(reward(TOURNAMENT_REWARD_TIER_CHAMPION).setMailId(0).setGoldAmount(0))).as("纯称号没有邮件").isNull();
    }

    private static String claimOf(TournamentPlayerRewardView.Builder reward) {
        return TournamentChecks.claimProblem(List.of(reward.build()), 3, TOURNAMENT_REWARD_TIER_CHAMPION);
    }

    // ---- 预测 ----

    private static TournamentPredictionEntryView entry(long matchId, long predicted, long winner, int state) {
        return TournamentPredictionEntryView.newBuilder().setMatchId(matchId).setPredictedSquadId(predicted).setWinnerSquadId(winner)
                .setResultState(state).build();
    }

    @Test
    void 预测榜_按实际胜者核对押注_结算与命中场数() {
        List<Prediction> made = List.of(new Prediction(1, 11, 11), new Prediction(2, 12, 13));
        GetTournamentPredictionBoardResponse good = GetTournamentPredictionBoardResponse.newBuilder().setMyHitCount(1)
                .addMyPredictions(entry(2, 12, 13, 2)).addMyPredictions(entry(1, 11, 11, 1)).build();
        assertThat(TournamentChecks.predictionProblem(good, made)).isNull();
        assertThat(TournamentChecks.predictionProblem(good.toBuilder().setMyHitCount(2).build(), made)).contains("命中场数 2");
        assertThat(TournamentChecks.predictionProblem(good.toBuilder().removeMyPredictions(1).build(), made)).contains("没有 match_id=1");
        for (TournamentPredictionEntryView wrong : List.of(entry(1, 12, 11, 1), entry(1, 11, 12, 1), entry(1, 11, 11, 2), entry(1, 11, 11, 0))) {
            assertThat(TournamentChecks.predictionProblem(good.toBuilder().setMyPredictions(1, wrong).build(), made)).contains("match_id=1 押");
        }
    }

    // ---- 种子与对阵树 ----

    private static TournamentSquadView squad(long squadId, int seed, int finalRank) {
        return TournamentSquadView.newBuilder().setSquadId(squadId).setSeedRank(seed).setFinalRank(finalRank).build();
    }

    @Test
    void 种子_恰好是报名的几支队占满一号起() throws Exception {
        assertThat(TournamentChecks.squadsBySeed(List.of(squad(12, 2, 0), squad(11, 1, 0)), List.of(11L, 12L))).containsExactly(11L, 12L);
        for (List<TournamentSquadView> wrong : List.of(List.of(squad(11, 1, 0)), List.of(squad(11, 1, 0), squad(12, 0, 0)),
                List.of(squad(11, 1, 0), squad(12, 1, 0)), List.of(squad(11, 1, 0), squad(12, 3, 0)), List.of(squad(11, 1, 0), squad(99, 2, 0)))) {
            assertThatThrownBy(() -> TournamentChecks.squadsBySeed(wrong, List.of(11L, 12L))).isInstanceOf(RobotException.class).hasMessageContaining("积分榜");
        }
    }

    private static TournamentMatchView match(int round, int slot, long squadA, long squadB, TournamentMatchState state) {
        return TournamentMatchView.newBuilder().setMatchId(round * 10L + slot).setRoundIndex(round).setSlotIndex(slot).setSquadAId(squadA).setSquadBId(squadB)
                .setState(state).setIsThirdPlace(round == 3 && slot == 1).build();
    }

    private static List<TournamentMatchView> drawn() {
        return List.of(match(1, 0, 11, 0, TOURNAMENT_MATCH_STATE_BYE), match(1, 1, 14, 15, TOURNAMENT_MATCH_STATE_WAITING_OPPONENT),
                match(1, 2, 12, 0, TOURNAMENT_MATCH_STATE_BYE), match(1, 3, 13, 0, TOURNAMENT_MATCH_STATE_BYE),
                match(2, 0, 11, 0, TOURNAMENT_MATCH_STATE_WAITING_OPPONENT), match(2, 1, 12, 13, TOURNAMENT_MATCH_STATE_WAITING_OPPONENT),
                match(3, 0, 0, 0, TOURNAMENT_MATCH_STATE_WAITING_OPPONENT), match(3, 1, 0, 0, TOURNAMENT_MATCH_STATE_WAITING_OPPONENT));
    }

    private static String drawnWith(int index, UnaryOperator<TournamentMatchView.Builder> change) {
        List<TournamentMatchView> bracket = new ArrayList<>(drawn());
        bracket.set(index, change.apply(bracket.get(index).toBuilder()).build());
        return TournamentChecks.bracketProblem(bracket, BY_SEED);
    }

    @Test
    void 对阵树_任何一处与五支队的八强不符都报出来() {
        assertThat(TournamentChecks.bracketProblem(drawn(), BY_SEED)).isNull();
        assertThat(TournamentChecks.matchAt(drawn(), 2, 1).getMatchId()).isEqualTo(21);
        assertThat(TournamentChecks.matchAt(drawn(), 4, 0)).isNull();

        assertThat(TournamentChecks.bracketProblem(drawn().subList(0, 7), BY_SEED)).as("没有预建季军战").contains("7 场，应为 8 场");
        assertThat(drawnWith(7, m -> m.setSlotIndex(2))).contains("没有第 3 轮第 1 槽");
        assertThat(drawnWith(7, m -> m.setIsThirdPlace(false))).as("季军战没有标记").contains("thirdPlace=false");
        assertThat(drawnWith(1, m -> m.setSquadAId(15).setSquadBId(14))).as("高种子应该在 A 方").contains("squadA=15");
        assertThat(drawnWith(0, m -> m.setSquadAId(12))).as("1 号种子该在第一个槽").contains("squadA=12");
        assertThat(drawnWith(2, m -> m.setState(TOURNAMENT_MATCH_STATE_WAITING_OPPONENT))).as("轮空没有落定").contains("应为");
        assertThat(drawnWith(5, m -> m.setSquadBId(0))).as("轮空的队没有填进半决赛").contains("squadB=0");
        assertThat(drawnWith(1, m -> m.setState(TOURNAMENT_MATCH_STATE_READY))).contains("应为");
    }

    @Test
    void 最终榜单_名次_次序与队数() {
        List<TournamentSquadView> good = List.of(squad(11, 1, 1), squad(12, 2, 2), squad(13, 3, 3), squad(15, 5, 4), squad(14, 4, 5));
        assertThat(TournamentChecks.finalStandingsProblem(good, BY_SEED, RANKS)).isNull();
        assertThat(TournamentChecks.finalStandingsProblem(good.subList(0, 4), BY_SEED, RANKS)).contains("4 支队");
        List<TournamentSquadView> bySeedOrder = List.of(good.get(0), good.get(1), good.get(2), good.get(4), good.get(3));
        assertThat(TournamentChecks.finalStandingsProblem(bySeedOrder, BY_SEED, RANKS)).as("名次对、次序仍按积分").contains("第 4 行");
        List<TournamentSquadView> swapped = new ArrayList<>(good);
        swapped.set(3, squad(14, 4, 4));
        swapped.set(4, squad(15, 5, 5));
        assertThat(TournamentChecks.finalStandingsProblem(swapped, BY_SEED, RANKS)).as("就绪的 5 号种子应当晋级四强").contains("应为战队 15、第 4 名");
        List<TournamentSquadView> unranked = new ArrayList<>(good);
        unranked.set(0, squad(11, 1, 0));
        assertThat(TournamentChecks.finalStandingsProblem(unranked, BY_SEED, RANKS)).contains("最终名次 0");
    }
}
