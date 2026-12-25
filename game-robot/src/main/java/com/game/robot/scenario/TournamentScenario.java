package com.game.robot.scenario;

import com.game.contract.MessageIdRegistry;
import com.game.proto.BattleStartS2C;
import com.game.proto.GmSetPlayerLevelRequest;
import com.game.proto.GmSetPlayerLevelResponse;
import com.game.proto.UpdateBattlePrepRequest;
import com.game.proto.match.CheerTournamentSquadRequest;
import com.game.proto.match.CheerTournamentSquadResponse;
import com.game.proto.match.ClaimTournamentRewardRequest;
import com.game.proto.match.ClaimTournamentRewardResponse;
import com.game.proto.match.CreateTournamentSquadRequest;
import com.game.proto.match.CreateTournamentSquadResponse;
import com.game.proto.match.GetTournamentOverviewRequest;
import com.game.proto.match.GetTournamentOverviewResponse;
import com.game.proto.match.GetTournamentPredictionBoardRequest;
import com.game.proto.match.GetTournamentPredictionBoardResponse;
import com.game.proto.match.GmAdvanceTournamentStageRequest;
import com.game.proto.match.GmAdvanceTournamentStageResponse;
import com.game.proto.match.InviteTournamentMemberRequest;
import com.game.proto.match.InviteTournamentMemberResponse;
import com.game.proto.match.PredictTournamentMatchRequest;
import com.game.proto.match.PredictTournamentMatchResponse;
import com.game.proto.match.RegisterTournamentSquadRequest;
import com.game.proto.match.RegisterTournamentSquadResponse;
import com.game.proto.match.RespondTournamentInviteRequest;
import com.game.proto.match.RespondTournamentInviteResponse;
import com.game.proto.match.StartTournamentMatchRequest;
import com.game.proto.match.StartTournamentMatchResponse;
import com.game.proto.match.TournamentMatchState;
import com.game.proto.match.TournamentMatchView;
import com.game.proto.match.TournamentMemberView;
import com.game.proto.match.TournamentRewardTierKind;
import com.game.proto.match.TournamentSeasonView;
import com.game.proto.match.TournamentSquadState;
import com.game.proto.match.TournamentSquadView;
import com.game.proto.match.TournamentStage;
import com.game.proto.match.UpdateTournamentLineupRequest;
import com.game.proto.match.UpdateTournamentLineupResponse;
import com.game.robot.client.BattleFrame;
import com.game.robot.client.BattleIds;
import com.game.robot.client.RobotClient;
import com.game.robot.client.RobotException;
import com.game.robot.flow.PlayerFlow;
import com.game.robot.flow.Timings;
import com.game.robot.scenario.BattleSupport.Direct;
import com.game.robot.scenario.MatchSupport.AutoRequest;
import com.game.robot.scenario.MatchSupport.Bot;
import com.game.robot.scenario.MatchSupport.Finished;
import com.game.robot.scenario.MatchSupport.Started;
import com.game.robot.scenario.MatchSupport.Tempo;
import com.game.table.MatchErrorTip;
import com.google.protobuf.Message;
import com.google.protobuf.Parser;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 群仙问道赛三个场景共用的一次运行（对应 mmorpg robot 的 tournament_smoke_run.go）：登录与收尾、GM 推进赛季与升级、建队报名、
 * 开局并打完一局、助威、预测、领奖。场景只写自己的步骤（{@link #play}）；任一项不符就停，后面的步骤都依赖前面的。
 *
 * <p>一局由场景线程依次驱动全部参战者，不另开线程：各自直连，一起锁定战前变阵，亮牌后一起开自动战斗，再逐个等终局。
 *
 * <p>每次运行用一组新账号（报名锁定后不能退队）。需要 dev 运行模式：GM 升级与 GM 推进赛季只在 dev / test 放行。
 */
public abstract class TournamentScenario {

    static final String REF = "mmorpg docs/planning/season-team-tournament-v1.md §9";
    static final int LEVEL_TOO_LOW = MatchErrorTip.match_error.kMatchTournamentLevelTooLow_VALUE;
    /** 海选每队打的场数：报名的队不多时同一对至多交手两场，保底完赛场次超过它就凑不齐，场景要跟着改。 */
    static final int QUALIFIER_MATCHES = 2;
    /** 规则表的单场出战人数超过它，账号数与各步的时限都要重看。 */
    private static final int MAX_TEAM_SIZE = 5;
    /** 队名至多 12 个字。 */
    private static final int SQUAD_NAME_CHARS = 12;

    /** 等 match 把一局记进战绩或局分（battle → Kafka → match，本机是秒级）、等赛季驱动（5 秒一拍）结算。 */
    static final Duration RESULT_TIMEOUT = Duration.ofSeconds(30);
    /** 一局的上限：赛事用的副本限时 720 秒（Dungeon 表 5 号）。 */
    private static final Duration FIGHT_TIMEOUT = Duration.ofSeconds(720);
    /** 等战前变阵结束：开了禁选时是 25 秒，全员锁定就提前开打。 */
    private static final Duration PREP_TIMEOUT = Duration.ofSeconds(40);
    /** 局间换阵到点之后再等自动开局多久：驱动 5 秒一拍，建房失败 15 秒后再试。 */
    private static final Duration AUTO_LAUNCH_SLACK = Duration.ofSeconds(60);
    /** 地域探测多久续一次：成局要全员都没过期（match 缺省 120 秒有效，最短可配 30 秒）。 */
    private static final Duration PROBE_REFRESH = Duration.ofSeconds(20);
    /** 等 GM 改的等级落盘：match 看的是 scene 存过盘的等级。改等级当场请求存盘，正常几秒内落下。 */
    private static final Duration LEVEL_SAVE_TIMEOUT = Duration.ofSeconds(90);
    private static final Duration LEVEL_SAVE_POLL = Duration.ofSeconds(3);

    private final RobotClient client;
    private final PlayerFlow flow;
    private final MessageIdRegistry registry;
    private final BattleIds battleIds;
    private final int updateBattlePrep;
    private final int gmSetPlayerLevel;
    private final String accountStem;
    private final Duration requestTimeout;
    private final CheckReport report = new CheckReport();
    private final StepTrack steps;
    private final List<Bot> bots = new ArrayList<>();
    /** 每人上次探测完的时刻（单调钟）。 */
    private final Map<Bot, Long> probedAt = new HashMap<>();
    private String okFields = "";

    /**
     * @param marker 结果行的前缀
     * @param infix  账号里区分场景的两个字母
     */
    TournamentScenario(String marker, String infix, RobotClient client, PlayerFlow flow, MessageIdRegistry registry, String accountPrefix,
                       String runTag, Duration requestTimeout) {
        this.steps = new StepTrack(marker);
        this.accountStem = accountPrefix + infix + runTag + "_";
        this.client = client;
        this.flow = flow;
        this.registry = registry;
        this.requestTimeout = requestTimeout;
        this.battleIds = BattleIds.resolve(registry);
        this.updateBattlePrep = registry.requireId("BattleClientPlayer", "UpdateBattlePrep");
        this.gmSetPlayerLevel = registry.requireId("SceneAttributeClientPlayer", "GmSetPlayerLevel");
    }

    public String firstAccount() {
        return accountStem + 0;
    }

    /** 场景自己的步骤；返回结果行里 {@code _OK} 之后的字段。 */
    abstract String play() throws RobotException;

    public CheckReport run() {
        long startedAt = System.nanoTime();
        try {
            String fields = play();
            okFields = fields + " elapsed=" + Duration.ofNanos(System.nanoTime() - startedAt).toSeconds() + "s";
        } catch (RobotException | RuntimeException e) {
            report.fail("流程中断", e.getMessage() == null ? e.toString() : e.getMessage(), REF);
        } finally {
            bots.forEach(bot -> bot.connection().close());
        }
        return report;
    }

    /** 结果行（跑完 {@link #run} 之后取）。 */
    public String resultLine() {
        return steps.line(report, okFields);
    }

    // ---- 记账 ----

    final void step(String step) {
        steps.step(step, report);
    }

    final void pass(String name, String detail) {
        report.pass(name, detail, REF);
    }

    /** 记一项检查；没过就停。 */
    final void must(boolean passed, String name, String detail) throws RobotException {
        report.check(passed, name, detail, REF);
        if (!passed) {
            throw new RobotException("「" + name + "」没过，后面的步骤依赖它，停在这里");
        }
    }

    // ---- 登录与请求 ----

    /** 登录下一个账号，序号按登录先后从 0 起。 */
    final Bot login(String name) throws RobotException {
        Bot bot = new Bot(name, flow.enter(accountStem + bots.size(), new Timings()), requestTimeout, Tempo.STANDARD);
        bots.add(bot);
        return bot;
    }

    /** 登录一支队的 {@code size} 个账号，第一个是队长。 */
    final List<Bot> loginSquad(String side, int size) throws RobotException {
        List<Bot> members = new ArrayList<>();
        for (int i = 1; i <= size; i++) {
            members.add(login(side + i));
        }
        return members;
    }

    /** 发一个 MatchService 请求，业务码由调用方看。 */
    final <T extends Message> T call(Bot bot, String method, Message body, Parser<T> parser) throws RobotException {
        return bot.call(registry.requireId(MatchSupport.SERVICE, method), body, parser);
    }

    /** 发一个 MatchService 请求，必须成功。 */
    final <T extends Message> T callOk(Bot bot, String method, Message body, Parser<T> parser) throws RobotException {
        return ok(bot, method, call(bot, method, body, parser));
    }

    private static <T extends Message> T ok(Bot bot, String method, T response) throws RobotException {
        if (GuildScenario.tipOf(response) != 0) {
            throw new RobotException(bot.name() + " 发 " + method + " 被拒：" + GuildScenario.describeTip(response) + "（原因看服务端日志）");
        }
        return response;
    }

    final GetTournamentOverviewResponse overview(Bot bot) throws RobotException {
        return callOk(bot, "GetTournamentOverview", GetTournamentOverviewRequest.getDefaultInstance(), GetTournamentOverviewResponse.parser());
    }

    interface Condition {

        boolean met(GetTournamentOverviewResponse overview) throws RobotException;
    }

    /** 反复读 {@code bot} 的总览直到 {@code condition} 成立，到期抛出。请求自带节拍，不另外睡。 */
    final GetTournamentOverviewResponse awaitOverview(Bot bot, Duration timeout, String what, Condition condition) throws RobotException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            GetTournamentOverviewResponse now = overview(bot);
            if (condition.met(now)) {
                return now;
            }
            if (System.nanoTime() - deadline >= 0) {
                throw new RobotException(timeout.toSeconds() + " 秒内没有等到" + what + "：" + TournamentChecks.describe(now.getCurrentSeason()) + "，本队海选 "
                        + now.getMySquad().getQualifierPlayed() + " 场，当前对局 " + TournamentChecks.describe(now.getMyActiveMatch())
                        + "（看 game-match 日志里的 [tournament]）");
            }
        }
    }

    // ---- 赛季 ----

    /** 用 GM 把赛季推到报名期（{@code fresh} 见 {@link TournamentChecks#rollToRegistration}），核对规则在场景能处理的范围里。 */
    final TournamentSeasonView rollToRegistration(Bot gm, boolean fresh) throws RobotException {
        TournamentSeasonView start = overview(gm).getCurrentSeason();
        TournamentChecks.Rolled rolled = TournamentChecks.rollToRegistration(start, fresh, from -> advance(gm, from));
        TournamentSeasonView season = rolled.season();
        int size = season.getBattleTeamSize();
        must(size >= 2 && size <= MAX_TEAM_SIZE && season.getRosterMaxSize() >= size, "赛季在报名期，单场 2–" + MAX_TEAM_SIZE + " 人、名额够",
                "从" + TournamentChecks.describe(start) + "推了 " + rolled.steps() + " 步 → " + TournamentChecks.describe(season) + "，参赛等级 "
                        + season.getMinLevel() + "，单场 " + size + " 人，名额 " + season.getRosterMaxSize());
        return season;
    }

    /** 一支队都没有的新赛季；海选场次的规则要凑得齐（每队打 {@value #QUALIFIER_MATCHES} 场以内就达标）。 */
    final TournamentSeasonView freshSeason(Bot gm) throws RobotException {
        TournamentSeasonView season = rollToRegistration(gm, true);
        must(season.getParticipationMinMatches() >= 1 && season.getParticipationMinMatches() <= QUALIFIER_MATCHES
                        && season.getQualifierMaxMatches() >= QUALIFIER_MATCHES,
                "海选打 " + QUALIFIER_MATCHES + " 场就达标、也打得到", "保底 " + season.getParticipationMinMatches() + " 场，至多 "
                        + season.getQualifierMaxMatches() + " 场");
        return season;
    }

    private TournamentSeasonView advance(Bot gm, TournamentSeasonView from) throws RobotException {
        return TournamentChecks.advanced(from, call(gm, "GmAdvanceTournamentStage", GmAdvanceTournamentStageRequest.newBuilder()
                .setSeasonId(from.getSeasonId()).setExpectedStage(from.getStage()).build(), GmAdvanceTournamentStageResponse.parser()));
    }

    /** GM 推进一个阶段，必须到 {@code want}；推进到报名期就是下一季。 */
    final TournamentSeasonView advanceTo(Bot gm, TournamentSeasonView from, TournamentStage want) throws RobotException {
        int seasonId = from.getSeasonId() + (want == TournamentStage.TOURNAMENT_STAGE_REGISTRATION ? 1 : 0);
        TournamentSeasonView next = advance(gm, from);
        must(next.getSeasonId() == seasonId && next.getStage() == want, "GM 推进到第 " + seasonId + " 季 " + want,
                "现在是" + TournamentChecks.describe(next));
        return next;
    }

    // ---- 报名 ----

    /** GM 升到参赛等级；不等落盘，由 {@link #callOnceLevelSaved} 重发。 */
    final void raiseToLevel(List<Bot> members, int level) throws RobotException {
        if (level <= 1) {
            return;
        }
        for (Bot bot : members) {
            GmSetPlayerLevelResponse raised = ok(bot, "GmSetPlayerLevel", bot.call(gmSetPlayerLevel,
                    GmSetPlayerLevelRequest.newBuilder().setLevel(level).build(), GmSetPlayerLevelResponse.parser()));
            must(raised.getPanel().getLevel() == level, bot.name() + " 由 GM 升到参赛等级 " + level, "面板上是 " + raised.getPanel().getLevel() + " 级");
        }
    }

    /** 发一个查参赛等级的请求；还回等级不足就隔几秒重发（那时服务端什么都没写）。 */
    private <T extends Message> T callOnceLevelSaved(Bot bot, String method, Message body, Parser<T> parser) throws RobotException {
        long deadline = System.nanoTime() + LEVEL_SAVE_TIMEOUT.toNanos();
        while (true) {
            T response = call(bot, method, body, parser);
            if (GuildScenario.tipOf(response) != LEVEL_TOO_LOW) {
                return ok(bot, method, response);
            }
            if (System.nanoTime() - deadline >= 0) {
                throw new RobotException(bot.name() + " 升级 " + LEVEL_SAVE_TIMEOUT.toSeconds() + " 秒之后 " + method
                        + " 仍回等级不足：match 看的是 scene 存过盘的等级，看 scene 日志里这个玩家有没有存盘失败");
            }
            BattleSupport.sleep(LEVEL_SAVE_POLL);
        }
    }

    /** 同季不重名：前缀之后用毫秒时间戳的低位补满 {@value #SQUAD_NAME_CHARS} 个字。 */
    static String squadName(String stem) {
        String stamp = Long.toString(System.currentTimeMillis());
        return stem + stamp.substring(stamp.length() - (SQUAD_NAME_CHARS - stem.length()));
    }

    static CreateTournamentSquadRequest createRequest(String name) {
        return CreateTournamentSquadRequest.newBuilder().setSquadName(name).build();
    }

    static RespondTournamentInviteRequest acceptRequest(long squadId) {
        return RespondTournamentInviteRequest.newBuilder().setSquadId(squadId).setAccept(true).build();
    }

    /** 队长建队，返回战队号。 */
    final long createSquad(String name, Bot captain) throws RobotException {
        TournamentSquadView squad = callOnceLevelSaved(captain, "CreateTournamentSquad", createRequest(name), CreateTournamentSquadResponse.parser()).getSquad();
        must(squad.getSquadId() != 0 && squad.getCaptainPlayerId() == captain.id() && squad.getMemberCount() == 1
                && squad.getState() == TournamentSquadState.TOURNAMENT_SQUAD_STATE_DRAFT, captain.name() + " 建队「" + name + "」", describe(squad));
        return squad.getSquadId();
    }

    final void invite(Bot captain, Bot target) throws RobotException {
        callOk(captain, "InviteTournamentMember", InviteTournamentMemberRequest.newBuilder().setTargetPlayerId(target.id()).build(),
                InviteTournamentMemberResponse.parser());
    }

    /** {@code members} 的第一个是已建好队的队长：其余人入队、全员按次序排进首发、锁定报名。 */
    final void fillAndRegister(long squadId, List<Bot> members) throws RobotException {
        Bot captain = members.getFirst();
        for (int i = 1; i < members.size(); i++) {
            Bot member = members.get(i);
            invite(captain, member);
            TournamentSquadView joined = callOnceLevelSaved(member, "RespondTournamentInvite", acceptRequest(squadId),
                    RespondTournamentInviteResponse.parser()).getSquad();
            must(joined.getSquadId() == squadId && joined.getMemberCount() == i + 1, member.name() + " 接受邀请入队", describe(joined));
        }
        List<Long> starters = members.stream().map(Bot::id).toList();
        TournamentSquadView lineup = callOk(captain, "UpdateTournamentLineup", UpdateTournamentLineupRequest.newBuilder().addAllStarterPlayerIds(starters).build(),
                UpdateTournamentLineupResponse.parser()).getSquad();
        Map<Long, Integer> slots = new HashMap<>();
        for (TournamentMemberView member : lineup.getMembersList()) {
            slots.put(member.getPlayerId(), member.getStarterSlot());
        }
        for (int i = 0; i < members.size(); i++) {
            Integer slot = slots.get(starters.get(i));
            must(slot != null && slot == i + 1, members.get(i).name() + " 首发第 " + (i + 1) + " 位", "starter_slot=" + slot);
        }
        TournamentSquadView registered = callOk(captain, "RegisterTournamentSquad", RegisterTournamentSquadRequest.getDefaultInstance(),
                RegisterTournamentSquadResponse.parser()).getSquad();
        must(registered.getSquadId() == squadId && registered.getMemberCount() == members.size()
                && registered.getState() == TournamentSquadState.TOURNAMENT_SQUAD_STATE_REGISTERED, captain.name() + " 锁定报名", describe(registered));
    }

    final long buildSquad(String stem, List<Bot> members) throws RobotException {
        long squadId = createSquad(squadName(stem), members.getFirst());
        fillAndRegister(squadId, members);
        return squadId;
    }

    static String describe(TournamentSquadView squad) {
        return "squad_id=" + uid(squad.getSquadId()) + " state=" + squad.getState() + " 队长=" + uid(squad.getCaptainPlayerId()) + " 人数="
                + squad.getMemberCount() + " 最终名次=" + squad.getFinalRank();
    }

    // ---- 开局与对局 ----

    /**
     * 一局开出来了。
     *
     * @param fighters 双方参战者
     * @param marks    开局之前每人大厅收件箱的位置（与 fighters 同下标）：开局公告可能先于回包到达
     */
    record Launched(long battleId, List<Bot> fighters, List<Integer> marks) {
    }

    private static List<Bot> both(List<Bot> first, List<Bot> second) {
        List<Bot> fighters = new ArrayList<>(first);
        fighters.addAll(second);
        return fighters;
    }

    /** 成局要每名成员都有没过期的地域探测：离上次超过 {@link #PROBE_REFRESH} 的重测。单机模式不要求探测，问一声就回来。 */
    final void refreshProbes(List<Bot> members) throws RobotException {
        for (Bot bot : members) {
            Long last = probedAt.get(bot);
            if (last == null || System.nanoTime() - last >= PROBE_REFRESH.toNanos()) {
                PveNetworkProbe.probe(bot, registry, requestTimeout);
                probedAt.put(bot, System.nanoTime());
            }
        }
    }

    final StartTournamentMatchResponse start(Bot captain, long matchId) throws RobotException {
        return call(captain, "StartTournamentMatch", StartTournamentMatchRequest.newBuilder().setMatchId(matchId).build(), StartTournamentMatchResponse.parser());
    }

    /**
     * 两名队长先后按开始（{@code matchId} 为 0 是海选：先按的挂单，后按的配对成局）。两种回码是过渡态，两人整轮重发：
     * 有人暂时不能开战（多半是上一局的占用还没随终局释放），或这次没开成、对局已退回可以重开。别的结局立即失败。
     */
    final Launched launch(long matchId, List<Bot> first, List<Bot> second) throws RobotException {
        List<Bot> fighters = both(first, second);
        long deadline = System.nanoTime() + Tempo.STANDARD.settleTimeout().toNanos();
        while (true) {
            refreshProbes(fighters);
            List<Integer> marks = fighters.stream().map(Bot::mark).toList();
            List<String> replies = new ArrayList<>();
            int tip = 0;
            for (Bot captain : List.of(first.getFirst(), second.getFirst())) {
                StartTournamentMatchResponse response = start(captain, matchId);
                tip = GuildScenario.tipOf(response);
                replies.add(captain.name() + " " + GuildScenario.describeTip(response) + " " + TournamentChecks.describe(response.getMatch()));
                if (tip == 0 && response.getBattleId() != 0) {
                    pass("两队队长按下开始后成局", "battle_id=" + uid(response.getBattleId()));
                    return new Launched(response.getBattleId(), fighters, marks);
                }
                if (tip != 0) {
                    break;
                }
            }
            boolean transientTip = tip == TournamentChecks.MATCH_NOT_READY || tip == TeamMatchSteps.TIP_MEMBER_NOT_READY;
            if (!transientTip || System.nanoTime() - deadline >= 0) {
                throw new RobotException("两队没有开成局：" + replies + "（看 game-match 日志里的 [tournament]）");
            }
            BattleSupport.sleep(Tempo.STANDARD.retryInterval());
        }
    }

    /** 谁都不点就绪，等局间换阵到点由 match 的驱动自动开下一局；等的时候给全员续探测。 */
    final Launched awaitAutoLaunch(long matchId, List<Bot> first, List<Bot> second) throws RobotException {
        List<Bot> fighters = both(first, second);
        List<Integer> marks = fighters.stream().map(Bot::mark).toList();
        refreshProbes(fighters);
        GetTournamentOverviewResponse before = overview(first.getFirst());
        long waitMs = Math.max(0, before.getMyActiveMatch().getIntermissionDeadlineMs() - before.getServerTimeMs());
        TournamentMatchView opened = awaitOverview(first.getFirst(), AUTO_LAUNCH_SLACK.plusMillis(waitMs), "局间换阵到点自动开下一局", now -> {
            refreshProbes(fighters);
            TournamentMatchView active = now.getMyActiveMatch();
            return active.getMatchId() == matchId && active.getState() == TournamentMatchState.TOURNAMENT_MATCH_STATE_IN_BATTLE && active.getBattleId() != 0;
        }).getMyActiveMatch();
        pass("局间换阵到点，match 自动开出第 " + opened.getCurrentGameIndex() + " 局", "battle_id=" + uid(opened.getBattleId()));
        return new Launched(opened.getBattleId(), fighters, marks);
    }

    /**
     * 全员打完这一局。开了技能禁选的局先进战前变阵：变阵里开自动战斗会被拒，所以先全员锁定，等战斗再推一次不在变阵里的 143。
     */
    final void fight(Launched game) throws RobotException {
        long battleId = game.battleId();
        List<Direct> directs = new ArrayList<>();
        try {
            boolean prep = false;
            for (int i = 0; i < game.fighters().size(); i++) {
                Bot bot = game.fighters().get(i);
                Started started = MatchSupport.awaitBattle(bot.name(), bot.connection(), game.marks().get(i), battleId, battleIds,
                        Tempo.STANDARD.battleStartTimeout());
                directs.add(MatchSupport.connect(client, bot.name(), started.assigned(), battleIds, requestTimeout));
                prep |= started.start().getState().getPrepState().getActive();
            }
            if (prep) {
                for (Direct direct : directs) {
                    direct.request(updateBattlePrep, UpdateBattlePrepRequest.newBuilder().setBattleId(battleId).setReady(true).build());
                }
                for (Direct direct : directs) {
                    if (direct.await(0, frame -> opened(frame, battleId), PREP_TIMEOUT).isEmpty()) {
                        throw new RobotException(direct.name + "：全员锁定变阵 " + PREP_TIMEOUT.toSeconds() + " 秒后还没有开打；直连上收到 " + direct.labelsSince(0));
                    }
                }
            }
            List<AutoRequest> autos = new ArrayList<>();
            for (Direct direct : directs) {
                autos.add(MatchSupport.enableAuto(direct, battleId, battleIds));
            }
            List<String> problems = new ArrayList<>();
            for (int i = 0; i < directs.size(); i++) {
                Finished end = MatchSupport.awaitEnd(directs.get(i), battleId, battleIds, FIGHT_TIMEOUT, autos.get(i));
                if (!end.autoAccepted()) {
                    problems.add(directs.get(i).name + end.autoNote());
                }
            }
            must(problems.isEmpty(), directs.size() + " 人自动战斗打到终局", "battle_id=" + uid(battleId) + (problems.isEmpty() ? "" : problems.toString()));
        } finally {
            directs.forEach(Direct::close);
        }
    }

    /** 战斗开打的那条 143：不在变阵里。 */
    private boolean opened(BattleFrame frame, long battleId) {
        if (!frame.isPush(battleIds.battleStart())) {
            return false;
        }
        BattleStartS2C start = frame.parseOrNull(BattleStartS2C.parser());
        return start != null && start.getBattleId() == battleId && !start.getState().getPrepState().getActive();
    }

    /** 两队打一场海选，等它记进战绩：两队的战绩在同一个事务里改，看先手队的就够。 */
    final void playQualifier(List<Bot> first, List<Bot> second, int playedAfter) throws RobotException {
        Launched game = launch(0, first, second);
        fight(game);
        TournamentSquadView squad = awaitOverview(first.getFirst(), RESULT_TIMEOUT, "这一场海选记进战绩",
                now -> now.getMySquad().getQualifierPlayed() >= playedAfter).getMySquad();
        pass("海选记进战绩", first.getFirst().name() + " 队打了 " + squad.getQualifierPlayed() + " 场，积 " + squad.getQualifierPoints() + " 分");
    }

    // ---- 观众与领奖 ----

    final void cheer(Bot fan, long squadId) throws RobotException {
        CheerTournamentSquadResponse cheered = callOk(fan, "CheerTournamentSquad", CheerTournamentSquadRequest.newBuilder().setSquadId(squadId).build(),
                CheerTournamentSquadResponse.parser());
        must(cheered.getSquadId() == squadId && cheered.getSquadCheerCount() >= 1, "观众给战队 " + uid(squadId) + " 助威",
                "squad_id=" + uid(cheered.getSquadId()) + " 人气=" + cheered.getSquadCheerCount());
    }

    final void predict(Bot fan, long matchId, long squadId) throws RobotException {
        PredictTournamentMatchResponse predicted = callOk(fan, "PredictTournamentMatch", PredictTournamentMatchRequest.newBuilder().setMatchId(matchId)
                .setPredictedSquadId(squadId).build(), PredictTournamentMatchResponse.parser());
        must(predicted.getMatchId() == matchId && predicted.getPredictedSquadId() == squadId, "观众预测战队 " + uid(squadId) + " 赢 match_id=" + uid(matchId),
                "match_id=" + uid(predicted.getMatchId()) + " 押 " + uid(predicted.getPredictedSquadId()));
    }

    final void claim(Bot bot, int seasonId, TournamentRewardTierKind... want) throws RobotException {
        String problem = TournamentChecks.claimProblem(callOk(bot, "ClaimTournamentReward", ClaimTournamentRewardRequest.newBuilder()
                .setSeasonId(seasonId).build(), ClaimTournamentRewardResponse.parser()).getClaimedRewardsList(), seasonId, want);
        must(problem == null, bot.name() + " 领到 " + List.of(want), problem == null ? "" : problem);
    }

    final void checkPredictions(Bot fan, int seasonId, List<TournamentChecks.Prediction> predictions) throws RobotException {
        GetTournamentPredictionBoardResponse board = callOk(fan, "GetTournamentPredictionBoard", GetTournamentPredictionBoardRequest.newBuilder()
                .setSeasonId(seasonId).build(), GetTournamentPredictionBoardResponse.parser());
        String problem = TournamentChecks.predictionProblem(board, predictions);
        must(problem == null, "神机问道榜上 " + predictions.size() + " 条预测都结算了", problem == null ? "命中 " + board.getMyHitCount() + " 场" : problem);
    }

    static String uid(long id) {
        return Long.toUnsignedString(id);
    }
}
