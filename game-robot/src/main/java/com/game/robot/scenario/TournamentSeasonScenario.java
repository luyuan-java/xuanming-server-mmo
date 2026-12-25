package com.game.robot.scenario;

import com.game.contract.MessageIdRegistry;
import com.game.proto.match.GetTournamentOverviewResponse;
import com.game.proto.match.GetTournamentSpectateCheerRequest;
import com.game.proto.match.GetTournamentSpectateCheerResponse;
import com.game.proto.match.PullBattleSpectateChatRequest;
import com.game.proto.match.PullBattleSpectateChatResponse;
import com.game.proto.match.SendBattleSpectateChatRequest;
import com.game.proto.match.SendBattleSpectateChatResponse;
import com.game.proto.match.SendTournamentSpectateCheerRequest;
import com.game.proto.match.SendTournamentSpectateCheerResponse;
import com.game.proto.match.TournamentMatchPhase;
import com.game.proto.match.TournamentMatchState;
import com.game.proto.match.TournamentMatchView;
import com.game.proto.match.TournamentRewardTierKind;
import com.game.proto.match.TournamentSeasonView;
import com.game.proto.match.TournamentSquadView;
import com.game.proto.match.TournamentStage;
import com.game.robot.client.RobotClient;
import com.game.robot.client.RobotException;
import com.game.robot.flow.PlayerFlow;
import com.game.robot.scenario.MatchSupport.Bot;
import com.game.table.MatchErrorTip;
import java.time.Duration;
import java.util.List;
import java.util.Set;

/**
 * 群仙问道赛报名之后的整季流程，战斗在 battle 上真打（对应 mmorpg robot 的 {@code mode: tournament-season-smoke}）。
 * <ol>
 *   <li>观众登录，GM 把赛季推到一个全新赛季的报名期：只有两支队，淘汰赛正好是两强决赛；</li>
 *   <li>两队队员登录、GM 升到参赛等级、各自建队并锁定报名；</li>
 *   <li>总览说还收助威，观众给甲队助威；GM 推进到海选，两队打满保底完赛场次；</li>
 *   <li>GM 推进到淘汰赛，还没开打仍收助威；观众预测甲队赢决赛；</li>
 *   <li>逐局打决赛直到决出胜负，三条开局的路各走一遍：第 1 局两队队长就绪开打，第 2 局谁都不点、等局间换阵到点由 match 自动开，
 *       第 3 局两队队长在局间提前就绪。第 1 局打完之前观众喝彩、说一句话、各拉一次，冷却里的第二次喝彩被拒；</li>
 *   <li>决赛开打以后不再收助威；match 的赛季驱动自己结算，冠军名次 1、亚军名次 2；</li>
 *   <li>队员领冠军 / 亚军档，观众领助威档，带附件的都发成邮件；预测按冠军结算；</li>
 *   <li>GM 推进到下一赛季的报名期，下一次报名场景照常能跑。</li>
 * </ol>
 * 约 6–12 分钟，大头是 4–5 局战斗与第 2 局之前的局间换阵。除共用前提外还要 game-battle、Kafka、观战助威用的 Redis，以及能发奖励邮件。
 * 结果行 {@code TOURNAMENT_SEASON_SMOKE_OK season=… champion_squad=… qualifier_battles=… final_games=… auto_launched_games=…
 * rewards_claimed=… next_season=… elapsed=…s}。
 */
public final class TournamentSeasonScenario extends TournamentScenario {

    private static final int CHEER_COOLDOWN = MatchErrorTip.match_error.kMatchTournamentSpectateCheerCooldown_VALUE;

    public TournamentSeasonScenario(RobotClient client, PlayerFlow flow, MessageIdRegistry registry, String accountPrefix, String runTag,
                                    Duration requestTimeout) {
        super("TOURNAMENT_SEASON_SMOKE", "ts", client, flow, registry, accountPrefix, runTag, requestTimeout);
    }

    @Override
    String play() throws RobotException {
        // ---- 第 1 步：观众登录，推到一个全新赛季的报名期 ----
        step("s1-login");
        Bot fan = login("F");
        step("s1-roll");
        TournamentSeasonView registration = freshSeason(fan);
        int seasonId = registration.getSeasonId();

        // ---- 第 2–4 步：两队登录、升级、报名 ----
        step("s2-login");
        List<Bot> squadA = loginSquad("A", registration.getBattleTeamSize());
        List<Bot> squadB = loginSquad("B", registration.getBattleTeamSize());
        Bot captainA = squadA.getFirst();
        step("s3-gm-level");
        raiseToLevel(squadA, registration.getMinLevel());
        raiseToLevel(squadB, registration.getMinLevel());
        step("s4-squad-a");
        long squadAId = buildSquad("问道甲", squadA);
        step("s4-squad-b");
        long squadBId = buildSquad("问道乙", squadB);

        // ---- 第 5 步：助威。客户端只按总览的 cheer_window_open 显示按钮，第 5、8、10 步各核一次 ----
        step("s5-cheer");
        cheerWindow(overview(fan), true, "报名期");
        cheer(fan, squadAId);

        // ---- 第 6、7 步：海选 ----
        step("s6-qualifier");
        TournamentSeasonView qualifier = advanceTo(fan, registration, TournamentStage.TOURNAMENT_STAGE_QUALIFIER);
        int qualifierMatches = qualifier.getParticipationMinMatches();
        for (int played = 1; played <= qualifierMatches; played++) {
            step("s7-qualifier-" + played);
            playQualifier(squadA, squadB, played);
        }
        step("s7-qualifier");
        for (Bot captain : List.of(captainA, squadB.getFirst())) {
            int played = overview(captain).getMySquad().getQualifierPlayed();
            must(played == qualifierMatches, captain.name() + " 队的海选场次是 " + qualifierMatches, "总览里是 " + played);
        }

        // ---- 第 8 步：淘汰赛，两强决赛 ----
        step("s8-knockout");
        TournamentSeasonView knockout = advanceTo(fan, qualifier, TournamentStage.TOURNAMENT_STAGE_KNOCKOUT);
        GetTournamentOverviewResponse drawn = overview(captainA);
        TournamentMatchView last = drawn.getMyActiveMatch();
        long finalId = last.getMatchId();
        must(knockout.getKnockoutTeamCount() == 2 && finalId != 0 && last.getPhase() == TournamentMatchPhase.TOURNAMENT_MATCH_PHASE_KNOCKOUT
                        && last.getSquadAId() != last.getSquadBId() && Set.of(squadAId, squadBId).containsAll(List.of(last.getSquadAId(), last.getSquadBId())),
                "两强决赛：甲队对乙队", "淘汰赛 " + knockout.getKnockoutTeamCount() + " 强，" + TournamentChecks.describe(last) + " " + uid(last.getSquadAId())
                        + " 对 " + uid(last.getSquadBId()));
        cheerWindow(drawn, true, "淘汰赛还没开打");

        // ---- 第 9 步：预测（开打之前才收） ----
        step("s9-predict");
        predict(fan, finalId, squadAId);

        // ---- 第 10 步：逐局打决赛 ----
        int bestOf = Math.max(last.getBestOf(), 1);
        int games = 0;
        int autoLaunched = 0;
        boolean decided = false;
        while (!decided && games < bestOf) {
            int game = ++games;
            step("s10-final-game-" + game);
            Launched launched;
            if (game == 2) {
                launched = awaitAutoLaunch(finalId, squadA, squadB);
                autoLaunched++;
            } else {
                launched = launch(finalId, squadA, squadB);
            }
            if (game == 1) {
                step("s10-spectate");
                spectate(fan, launched.battleId()); // 打完以后喝彩与观战交流就关了
                step("s10-final-game-1");
            }
            fight(launched);
            // 记进比分以后要么进入下一局的局间换阵，要么决出胜负、不再是甲队当前的对局
            TournamentMatchView active = awaitOverview(captainA, RESULT_TIMEOUT, "决赛第 " + game + " 局记进比分", now -> {
                TournamentMatchView match = now.getMyActiveMatch();
                return match.getMatchId() != finalId || match.getState() == TournamentMatchState.TOURNAMENT_MATCH_STATE_INTERMISSION
                        && match.getCurrentGameIndex() == game + 1;
            }).getMyActiveMatch();
            decided = active.getMatchId() != finalId;
            pass("决赛第 " + game + " 局记进比分", decided ? "胜负已分" : TournamentChecks.describe(active));
        }
        must(decided, "决赛决出胜负", bestOf + " 局决胜打了 " + games + " 局");
        cheerWindow(overview(fan), false, "决赛打过以后");

        // ---- 第 11 步：等赛季驱动结算 ----
        step("s11-settle");
        TournamentSeasonView settled = awaitOverview(fan, RESULT_TIMEOUT, "赛季结算",
                now -> now.getCurrentSeason().getStage() == TournamentStage.TOURNAMENT_STAGE_SETTLED).getCurrentSeason();
        long champion = settled.getChampionSquadId();
        boolean aWon = champion == squadAId;
        must(settled.getSeasonId() == seasonId && (aWon || champion == squadBId), "赛季由 match 自己结算，冠军是两队之一",
                TournamentChecks.describe(settled) + " 冠军 " + uid(champion));
        finalRank(captainA, squadAId, aWon ? 1 : 2);
        finalRank(squadB.getFirst(), squadBId, aWon ? 2 : 1);

        // ---- 第 12 步：领奖 ----
        step("s12-claim");
        for (Bot bot : aWon ? squadA : squadB) {
            claim(bot, seasonId, TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_CHAMPION);
        }
        for (Bot bot : aWon ? squadB : squadA) {
            claim(bot, seasonId, TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_RUNNER_UP);
        }
        claim(fan, seasonId, TournamentRewardTierKind.TOURNAMENT_REWARD_TIER_CHEER);

        // ---- 第 13 步：神机问道榜。只有一场可猜，到不了竞猜纪念礼的命中门槛，不看那一档 ----
        step("s13-prediction-board");
        checkPredictions(fan, seasonId, List.of(new TournamentChecks.Prediction(finalId, squadAId, champion)));

        // ---- 第 14 步：下一赛季 ----
        step("s14-next-season");
        TournamentSeasonView next = advanceTo(fan, settled, TournamentStage.TOURNAMENT_STAGE_REGISTRATION);
        return "season=" + seasonId + " champion_squad=" + uid(champion) + " qualifier_battles=" + qualifierMatches + " final_games=" + games
                + " auto_launched_games=" + autoLaunched + " rewards_claimed=" + (squadA.size() + squadB.size() + 1) + " next_season=" + next.getSeasonId();
    }

    private void cheerWindow(GetTournamentOverviewResponse overview, boolean open, String when) throws RobotException {
        boolean now = overview.getCurrentSeason().getCheerWindowOpen();
        must(now == open, when + (open ? "还收助威" : "不再收助威"), "cheer_window_open=" + now);
    }

    private void finalRank(Bot captain, long squadId, int want) throws RobotException {
        TournamentSquadView squad = overview(captain).getMySquad();
        must(squad.getSquadId() == squadId && squad.getFinalRank() == want, captain.name() + " 队最终第 " + want + " 名", describe(squad));
    }

    /** 观众在还没打完的这一局里喝一次彩、说一句话，再各拉一次：两条路的状态都在 Redis，单测碰不到真集群上的脚本与分片。 */
    private void spectate(Bot fan, long battleId) throws RobotException {
        SendTournamentSpectateCheerRequest cheer = SendTournamentSpectateCheerRequest.newBuilder().setBattleId(battleId).setPhraseId(1).build();
        SendTournamentSpectateCheerResponse first = callOk(fan, "SendTournamentSpectateCheer", cheer, SendTournamentSpectateCheerResponse.parser());
        SendTournamentSpectateCheerResponse second = call(fan, "SendTournamentSpectateCheer", cheer, SendTournamentSpectateCheerResponse.parser());
        GetTournamentSpectateCheerResponse pulled = callOk(fan, "GetTournamentSpectateCheer",
                GetTournamentSpectateCheerRequest.newBuilder().setBattleId(battleId).build(), GetTournamentSpectateCheerResponse.parser());
        must(first.getCountA() == 1 && first.getRecentCheersCount() == 1 && GuildScenario.tipOf(second) == CHEER_COOLDOWN
                        && pulled.getCountA() == 1 && pulled.getRecentCheersCount() == 1,
                "喝彩：头一次计 1，冷却里的第二次被拒、不计数，拉到的还是 1", "头一次 " + first.getCountA() + "（" + first.getRecentCheersCount() + " 条），第二次 "
                        + GuildScenario.describeTip(second) + "，拉到 " + pulled.getCountA() + "（" + pulled.getRecentCheersCount() + " 条）");
        SendBattleSpectateChatResponse said = callOk(fan, "SendBattleSpectateChat",
                SendBattleSpectateChatRequest.newBuilder().setBattleId(battleId).setContent("甲队加油").build(), SendBattleSpectateChatResponse.parser());
        PullBattleSpectateChatResponse heard = callOk(fan, "PullBattleSpectateChat",
                PullBattleSpectateChatRequest.newBuilder().setBattleId(battleId).build(), PullBattleSpectateChatResponse.parser());
        long seq = said.getMessage().getSeq();
        must(seq != 0 && heard.getMessagesCount() == 1 && heard.getMessages(0).getSeq() == seq, "观战交流：拉到的恰好是刚说的那一句",
                "说的 seq=" + uid(seq) + "，拉到 " + heard.getMessagesCount() + " 条 enabled=" + heard.getEnabled());
    }
}
