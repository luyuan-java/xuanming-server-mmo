package com.game.robot.scenario;

import com.game.contract.MessageIdRegistry;
import com.game.proto.match.ListTournamentStandingsRequest;
import com.game.proto.match.ListTournamentStandingsResponse;
import com.game.proto.match.StartTournamentMatchResponse;
import com.game.proto.match.TournamentRewardTierKind;
import com.game.proto.match.TournamentSeasonView;
import com.game.proto.match.TournamentStage;
import com.game.robot.client.RobotClient;
import com.game.robot.client.RobotException;
import com.game.robot.flow.PlayerFlow;
import com.game.robot.scenario.MatchSupport.Bot;
import com.game.robot.scenario.TournamentChecks.Prediction;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 群仙问道赛淘汰赛对阵树（对应 mmorpg robot 的 {@code mode: tournament-bracket-smoke}）。整季场景只有两支队，碰不到轮空、八进四、
 * 半决赛败者进季军战与到期裁决。这里报名 5 支队，海选真打，淘汰赛是 8 强但一局都不打：GM 把时钟拨到结算时刻，各轮同一批到期裁决
 * （就绪的一方胜，双方都没就绪按海选种子高者胜）。结果只取决于种子号，每个名次、每档奖励、每条预测都能事先断言。
 * <ol>
 *   <li>观众登录，GM 推到一个全新赛季的报名期；5 支队登录、升级、报名；</li>
 *   <li>海选打一个环：甲乙、乙丙、丙丁、丁戊、戊甲，每队恰好 2 场、每对只交手一场；</li>
 *   <li>GM 推进到淘汰赛：核对种子 1–5 与对阵树（1、2、3 号轮空并已填进半决赛，八进四 4 号对 5 号，季军战已预建）；</li>
 *   <li>观众助威 1 号种子，预测八进四 5 号赢、第二个半决赛 2 号赢；5 号的队长在八进四就绪，4 号不就绪；</li>
 *   <li>GM 推进到结算：名次按种子号是 1、2、3、5、4，积分榜按名次排；</li>
 *   <li>各队按名次领冠军 / 亚军 / 季军 / 八强 / 四强档，观众领助威档与竞猜纪念礼；两条预测都命中；</li>
 *   <li>GM 推进到下一赛季的报名期。</li>
 * </ol>
 * 约 6–12 分钟，大头是 5 局海选；单场 3 人时要 16 个账号。前提同整季场景（不用观战助威的 Redis）。
 * 结果行 {@code TOURNAMENT_BRACKET_SMOKE_OK season=… champion_squad=… qualifier_battles=5 bracket=8 rewards_claimed=… next_season=… elapsed=…s}。
 */
public final class TournamentBracketScenario extends TournamentScenario {

    private static final String INFIX = "tb";
    private static final List<String> SIDES = List.of("A", "B", "C", "D", "E");
    private static final List<String> STEMS = List.of("对阵甲", "对阵乙", "对阵丙", "对阵丁", "对阵戊");
    private static final int BRACKET_SIZE = 8;
    /** 按种子号的预期（第 n 个是 n + 1 号种子）：最终名次与奖励档。 */
    private static final List<Integer> FINAL_RANKS = List.of(1, 2, 3, 5, 4);
    private static final List<TournamentRewardTierKind> TIERS = List.of(
            TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_CHAMPION,
            TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_RUNNER_UP,
            TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_THIRD_PLACE,
            TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_TOP8,
            TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_TOP4);

    public TournamentBracketScenario(RobotClient client, PlayerFlow flow, MessageIdRegistry registry, String accountPrefix, String runTag,
                                     Duration requestTimeout) {
        super("TOURNAMENT_BRACKET_SMOKE", INFIX, client, flow, registry, accountPrefix, runTag, requestTimeout);
    }

    /** 三个赛事场景里最长的账号：本场景人最多，观众一人加 5 队、每队至多 5 人，序号到 25。 */
    public static String longestAccount(String accountPrefix, String runTag) {
        return accountPrefix + INFIX + runTag + "_25";
    }

    @Override
    String play() throws RobotException {
        // ---- 第 1 步：观众登录，推到一个全新赛季的报名期 ----
        step("b1-login");
        Bot fan = login("F");
        step("b1-roll");
        TournamentSeasonView registration = freshSeason(fan);
        int seasonId = registration.getSeasonId();

        // ---- 第 2–4 步：5 支队登录、升级、报名 ----
        step("b2-login");
        List<List<Bot>> squads = new ArrayList<>();
        for (String side : SIDES) {
            squads.add(loginSquad(side, registration.getBattleTeamSize()));
        }
        step("b3-gm-level");
        for (List<Bot> members : squads) {
            raiseToLevel(members, registration.getMinLevel());
        }
        step("b4-squads");
        Map<Long, List<Bot>> membersOf = new LinkedHashMap<>();
        for (int i = 0; i < squads.size(); i++) {
            membersOf.put(buildSquad(STEMS.get(i), squads.get(i)), squads.get(i));
        }

        // ---- 第 5、6 步：海选环。先手队到这一场为止打了几场：甲队是第一场，别的队都先当过一次后手 ----
        step("b5-qualifier");
        TournamentSeasonView qualifier = advanceTo(fan, registration, TournamentStage.TOURNAMENT_STAGE_QUALIFIER);
        for (int i = 0; i < squads.size(); i++) {
            step("b6-qualifier-" + (i + 1));
            playQualifier(squads.get(i), squads.get((i + 1) % squads.size()), i == 0 ? 1 : 2);
        }

        // ---- 第 7 步：种子与对阵树 ----
        step("b7-knockout");
        TournamentSeasonView knockout = advanceTo(fan, qualifier, TournamentStage.TOURNAMENT_STAGE_KNOCKOUT);
        must(knockout.getKnockoutTeamCount() == BRACKET_SIZE, "5 支达标队排出 " + BRACKET_SIZE + " 强", "是 " + knockout.getKnockoutTeamCount() + " 强");
        ListTournamentStandingsResponse seeded = standings(fan, seasonId);
        List<Long> bySeed = TournamentChecks.squadsBySeed(seeded.getStandingsList(), membersOf.keySet());
        String drawn = TournamentChecks.bracketProblem(seeded.getKnockoutBracketList(), bySeed);
        must(drawn == null, "对阵树：前三号种子轮空、八进四 4 号对 5 号、季军战已预建", drawn == null ? "种子次序 " + bySeed : drawn);
        long quarterFinal = TournamentChecks.matchAt(seeded.getKnockoutBracketList(), 1, 1).getMatchId();
        long secondSemiFinal = TournamentChecks.matchAt(seeded.getKnockoutBracketList(), 2, 1).getMatchId();

        // ---- 第 8 步：助威 1 号种子，预测八进四与第二个半决赛 ----
        step("b8-cheer-predict");
        cheer(fan, bySeed.get(0));
        List<Prediction> predictions = List.of(new Prediction(quarterFinal, bySeed.get(4), bySeed.get(4)),
                new Prediction(secondSemiFinal, bySeed.get(1), bySeed.get(1)));
        for (Prediction prediction : predictions) {
            predict(fan, prediction.matchId(), prediction.predicted());
        }

        // ---- 第 9 步：5 号种子（八进四的 B 方）就绪，4 号不就绪 ----
        step("b9-ready");
        List<Bot> fifth = membersOf.get(bySeed.get(4));
        refreshProbes(fifth);
        StartTournamentMatchResponse ready = start(fifth.getFirst(), quarterFinal);
        must(GuildScenario.tipOf(ready) == 0 && ready.getBattleId() == 0 && ready.getMatch().getReadyB() && !ready.getMatch().getReadyA(),
                "5 号种子在八进四就绪、对手没有就绪：不开打", GuildScenario.describeTip(ready) + " " + TournamentChecks.describe(ready.getMatch()) + " ready_a="
                        + ready.getMatch().getReadyA() + " ready_b=" + ready.getMatch().getReadyB());

        // ---- 第 10 步：推进到结算，各轮同一批到期裁决 ----
        step("b10-settle");
        TournamentSeasonView settled = advanceTo(fan, knockout, TournamentStage.TOURNAMENT_STAGE_SETTLED);
        must(settled.getChampionSquadId() == bySeed.get(0) && settled.getThirdPlaceSquadId() == bySeed.get(2), "冠军是 1 号种子，季军是 3 号种子",
                "冠军 " + uid(settled.getChampionSquadId()) + "，季军 " + uid(settled.getThirdPlaceSquadId()));
        String ranked = TournamentChecks.finalStandingsProblem(standings(fan, seasonId).getStandingsList(), bySeed, FINAL_RANKS);
        must(ranked == null, "最终名次按种子号是 " + FINAL_RANKS + "，积分榜按名次排", ranked == null ? "" : ranked);

        // ---- 第 11、12 步：领奖，神机问道榜 ----
        step("b11-claim");
        int claimed = 0;
        for (int i = 0; i < bySeed.size(); i++) {
            for (Bot bot : membersOf.get(bySeed.get(i))) {
                claim(bot, seasonId, TIERS.get(i));
                claimed++;
            }
        }
        claim(fan, seasonId, TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_CHEER, TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_PREDICTION);
        claimed += 2;
        step("b12-prediction-board");
        checkPredictions(fan, seasonId, predictions);

        // ---- 第 13 步：下一赛季 ----
        step("b13-next-season");
        TournamentSeasonView next = advanceTo(fan, settled, TournamentStage.TOURNAMENT_STAGE_REGISTRATION);
        return "season=" + seasonId + " champion_squad=" + uid(bySeed.get(0)) + " qualifier_battles=" + squads.size() + " bracket=" + BRACKET_SIZE
                + " rewards_claimed=" + claimed + " next_season=" + next.getSeasonId();
    }

    private ListTournamentStandingsResponse standings(Bot bot, int seasonId) throws RobotException {
        return callOk(bot, "ListTournamentStandings", ListTournamentStandingsRequest.newBuilder().setSeasonId(seasonId).setPage(1).build(),
                ListTournamentStandingsResponse.parser());
    }
}
