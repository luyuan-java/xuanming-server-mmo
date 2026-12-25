package com.game.robot.scenario;

import com.game.proto.match.GetTournamentPredictionBoardResponse;
import com.game.proto.match.GmAdvanceTournamentStageResponse;
import com.game.proto.match.TournamentMatchState;
import com.game.proto.match.TournamentMatchView;
import com.game.proto.match.TournamentPlayerRewardView;
import com.game.proto.match.TournamentPredictionEntryView;
import com.game.proto.match.TournamentRewardDeliveryState;
import com.game.proto.match.TournamentRewardTierKind;
import com.game.proto.match.TournamentSeasonView;
import com.game.proto.match.TournamentSquadView;
import com.game.proto.match.TournamentStage;
import com.game.robot.client.RobotException;
import com.game.table.CommonErrorTip;
import com.game.table.MatchErrorTip;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

/** 群仙问道赛三个场景（{@link TournamentScenario}）的纯判据：不碰网络。名为 {@code …Problem} 的返回 null 表示没有问题。 */
final class TournamentChecks {

    static final int FEATURE_UNAVAILABLE = CommonErrorTip.common_error.kFeatureUnavailable_VALUE;
    static final int STAGE_CLOSED = MatchErrorTip.match_error.kMatchTournamentStageClosed_VALUE;
    static final int MATCH_NOT_READY = MatchErrorTip.match_error.kMatchTournamentMatchNotReady_VALUE;
    /** GM 推一整圈（报名 → 海选 → 淘汰 → 结算 → 下季报名）是 4 步；定时推进抢先走过的也算一步。8 步还没到就是推不动。 */
    static final int MAX_GM_STEPS = 8;
    /** {@code TournamentPredictionEntryView.result_state}：0 未结算、1 命中、2 未中。 */
    private static final int HIT = 1;
    private static final int MISS = 2;

    private TournamentChecks() {
    }

    // ---- 赛季推进 ----

    /**
     * 一次 GmAdvanceTournamentStage 之后的赛季；没推动就抛出。期望的阶段已被 match 的定时推进走过时（例如没有淘汰赛的赛季，
     * 几秒内自己结算）服务端回 StageClosed 并带上当前赛季：只要赛季确实往前走了就照单采用，不算失败。
     */
    static TournamentSeasonView advanced(TournamentSeasonView from, GmAdvanceTournamentStageResponse response) throws RobotException {
        int tip = response.getErrorMessage().getId();
        TournamentSeasonView now = response.getSeason();
        boolean moved = now.getSeasonId() != 0 && (now.getSeasonId() != from.getSeasonId() || now.getStage() != from.getStage());
        if (moved && (tip == 0 || tip == STAGE_CLOSED)) {
            return now;
        }
        throw new RobotException("GmAdvanceTournamentStage 没有把" + describe(from) + "往前推：tip=" + tip + "，" + switch (tip) {
            case FEATURE_UNAVAILABLE -> "game-match 只在 dev / test 运行模式放行 GM 指令（GAME_RUN_MODE）";
            case MATCH_NOT_READY -> "本季还有对局已就绪或在打，落定之前阶段不动。上一轮留下的对局等它打完或到期限作废再跑，或清空本机库";
            default -> "回包里是" + describe(now) + "；原因看 game-match 日志里的 [tournament] GmAdvanceTournamentStage";
        });
    }

    /** 发一次 GM 指令，返回推进之后的赛季。 */
    interface StageAdvance {

        TournamentSeasonView from(TournamentSeasonView season) throws RobotException;
    }

    /** @param steps 用了几步 GM */
    record Rolled(TournamentSeasonView season, int steps) {
    }

    /**
     * 用 GM 把赛季推到报名期。
     *
     * @param fresh true：一定推到下一个新赛季（已报名的战队随本季结算掉，新赛季一支队都没有）；false：已在报名期就原样返回
     */
    static Rolled rollToRegistration(TournamentSeasonView start, boolean fresh, StageAdvance advance) throws RobotException {
        TournamentSeasonView season = start;
        for (int steps = 0; ; steps++) {
            if (season.getStage() == TournamentStage.TOURNAMENT_STAGE_REGISTRATION && (!fresh || season.getSeasonId() > start.getSeasonId())) {
                return new Rolled(season, steps);
            }
            if (steps == MAX_GM_STEPS) {
                throw new RobotException("从" + describe(start) + "起推了 " + steps + " 步 GM，还停在" + describe(season));
            }
            season = advance.from(season);
        }
    }

    static String describe(TournamentSeasonView season) {
        return "第 " + season.getSeasonId() + " 季 " + season.getStage();
    }

    static String describe(TournamentMatchView match) {
        return "match_id=" + uid(match.getMatchId()) + " state=" + match.getState() + " 局=" + match.getCurrentGameIndex() + " 比分="
                + match.getWinsA() + ":" + match.getWinsB() + " battle_id=" + uid(match.getBattleId());
    }

    // ---- 领奖与预测 ----

    /** 一次领奖的回包：恰好是本季 {@code want} 这几档各一条、都已领取；带银两或物品的必须已发成邮件。 */
    static String claimProblem(List<TournamentPlayerRewardView> rewards, int seasonId, TournamentRewardTierKind... want) {
        List<TournamentRewardTierKind> missing = new ArrayList<>(List.of(want));
        for (TournamentPlayerRewardView reward : rewards) {
            if (reward.getSeasonId() != seasonId || !missing.remove(reward.getTierKind())) {
                return "领到第 " + reward.getSeasonId() + " 季的 " + reward.getTierKind() + "，应该恰好是第 " + seasonId + " 季的 " + Arrays.toString(want);
            }
            if (reward.getDeliveryState() != TournamentRewardDeliveryState.TOURNAMENT_REWARD_DELIVERY_CLAIMED) {
                return reward.getTierKind() + " 领完之后还是 " + reward.getDeliveryState();
            }
            if ((reward.getGoldAmount() != 0 || reward.getItemsCount() > 0) && reward.getMailId() == 0) {
                return reward.getTierKind() + " 有银两 " + uid(reward.getGoldAmount()) + "、物品 " + reward.getItemsCount() + " 种，却没有邮件号：附件只经邮件发";
            }
        }
        return missing.isEmpty() ? null : "没有领到 " + missing;
    }

    /** 观众押的一场：押 {@code predicted} 赢，实际是 {@code winner} 赢。 */
    record Prediction(long matchId, long predicted, long winner) {
    }

    /** 观众的神机问道榜：每条预测都按实际胜者结算了，命中场数与之一致（观众只押了这几场）。 */
    static String predictionProblem(GetTournamentPredictionBoardResponse board, List<Prediction> predictions) {
        int hits = 0;
        for (Prediction want : predictions) {
            int state = want.predicted() == want.winner() ? HIT : MISS;
            hits += state == HIT ? 1 : 0;
            TournamentPredictionEntryView entry = board.getMyPredictionsList().stream().filter(e -> e.getMatchId() == want.matchId()).findFirst().orElse(null);
            if (entry == null) {
                return "榜上没有 match_id=" + uid(want.matchId()) + " 这一场（共 " + board.getMyPredictionsCount() + " 场）";
            }
            if (entry.getPredictedSquadId() != want.predicted() || entry.getWinnerSquadId() != want.winner() || entry.getResultState() != state) {
                return "match_id=" + uid(want.matchId()) + " 押 " + uid(entry.getPredictedSquadId()) + "、胜者 " + uid(entry.getWinnerSquadId()) + "、结算 "
                        + entry.getResultState() + "，应为押 " + uid(want.predicted()) + "、胜者 " + uid(want.winner()) + "、结算 " + state;
            }
        }
        return board.getMyHitCount() == hits ? null : "命中场数 " + board.getMyHitCount() + "，应为 " + hits;
    }

    // ---- 对阵树 ----

    /**
     * 从积分榜读出海选种子：第 {@code n} 个就是 {@code n + 1} 号种子的战队。新赛季里只有 {@code squadIds} 这几支队、都打满了保底场次，
     * 所以它们必须恰好占满 1 号起的种子。
     */
    static List<Long> squadsBySeed(List<TournamentSquadView> standings, Collection<Long> squadIds) throws RobotException {
        if (standings.size() != squadIds.size()) {
            throw new RobotException("积分榜上有 " + standings.size() + " 支队，应为本场景报名的 " + squadIds.size() + " 支");
        }
        Long[] bySeed = new Long[standings.size()];
        for (TournamentSquadView squad : standings) {
            int seed = squad.getSeedRank();
            if (!squadIds.contains(squad.getSquadId())) {
                throw new RobotException("积分榜上的战队 " + uid(squad.getSquadId()) + " 不是本场景报名的");
            }
            if (seed < 1 || seed > bySeed.length || bySeed[seed - 1] != null) {
                throw new RobotException("战队 " + uid(squad.getSquadId()) + " 的种子号是 " + seed + "，1–" + bySeed.length + " 号应该各出现一次");
            }
            bySeed[seed - 1] = squad.getSquadId();
        }
        return List.of(bySeed);
    }

    /** 第 {@code round} 轮第 {@code slot} 个槽位的对局，没有为 null。季军战与决赛同轮，槽位是 1。 */
    static TournamentMatchView matchAt(List<TournamentMatchView> bracket, int round, int slot) {
        return bracket.stream().filter(m -> m.getRoundIndex() == round && m.getSlotIndex() == slot).findFirst().orElse(null);
    }

    private record Slot(int round, int slot, long squadA, long squadB, TournamentMatchState state, boolean thirdPlace) {
    }

    /** 5 支队的 8 强对阵树刚生成时的样子：1、2、3 号种子首轮轮空并已填进半决赛，八进四 4 号对 5 号，决赛与季军战双方待定。 */
    static String bracketProblem(List<TournamentMatchView> bracket, List<Long> bySeed) {
        TournamentMatchState bye = TournamentMatchState.TOURNAMENT_MATCH_STATE_BYE;
        TournamentMatchState waiting = TournamentMatchState.TOURNAMENT_MATCH_STATE_WAITING_OPPONENT;
        List<Slot> want = List.of(
                new Slot(1, 0, bySeed.get(0), 0, bye, false),
                new Slot(1, 1, bySeed.get(3), bySeed.get(4), waiting, false),
                new Slot(1, 2, bySeed.get(1), 0, bye, false),
                new Slot(1, 3, bySeed.get(2), 0, bye, false),
                new Slot(2, 0, bySeed.get(0), 0, waiting, false),
                new Slot(2, 1, bySeed.get(1), bySeed.get(2), waiting, false),
                new Slot(3, 0, 0, 0, waiting, false),
                new Slot(3, 1, 0, 0, waiting, true));
        if (bracket.size() != want.size()) {
            return "对阵树有 " + bracket.size() + " 场，应为 " + want.size() + " 场（7 场加季军战）";
        }
        for (Slot slot : want) {
            TournamentMatchView match = matchAt(bracket, slot.round(), slot.slot());
            if (match == null) {
                return "对阵树里没有第 " + slot.round() + " 轮第 " + slot.slot() + " 槽";
            }
            Slot now = new Slot(slot.round(), slot.slot(), match.getSquadAId(), match.getSquadBId(), match.getState(), match.getIsThirdPlace());
            if (!now.equals(slot)) {
                return "对阵树里是 " + now + "，应为 " + slot;
            }
        }
        return null;
    }

    /**
     * 结算后的积分榜：{@code n + 1} 号种子的最终名次是 {@code ranks[n]}，榜单从第 1 名往下排。
     *
     * @param ranks 1 到队数的一个排列
     */
    static String finalStandingsProblem(List<TournamentSquadView> standings, List<Long> bySeed, List<Integer> ranks) {
        if (standings.size() != bySeed.size()) {
            return "积分榜上有 " + standings.size() + " 支队，应为 " + bySeed.size() + " 支";
        }
        for (int i = 0; i < standings.size(); i++) {
            TournamentSquadView squad = standings.get(i);
            long want = bySeed.get(ranks.indexOf(i + 1));
            if (squad.getSquadId() != want || squad.getFinalRank() != i + 1) {
                return "榜单第 " + (i + 1) + " 行是战队 " + uid(squad.getSquadId()) + "、最终名次 " + squad.getFinalRank() + "，应为战队 " + uid(want) + "、第 " + (i + 1) + " 名";
            }
        }
        return null;
    }

    private static String uid(long id) {
        return Long.toUnsignedString(id);
    }
}
