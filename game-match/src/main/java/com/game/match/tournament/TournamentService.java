package com.game.match.tournament;

import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.common.player.PlayerProfiles;
import com.game.match.dispatch.MatchMethodHandler;
import com.game.match.dispatch.MatchMethods;
import com.game.match.spectate.SpectateExecutor;
import com.game.match.spectate.SpectateRooms;
import com.game.match.tournament.TournamentStore.ClaimableReward;
import com.game.match.tournament.TournamentStore.DomainException;
import com.game.match.tournament.TournamentStore.LaunchSpec;
import com.game.proto.TipInfoMessage;
import com.game.proto.content_guard.CheckTextResponse;
import com.game.proto.content_guard.TextScene;
import com.game.proto.content_guard.TextVerdict;
import com.game.proto.mail.MailAttachments;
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
import com.game.proto.match.GetTournamentSpectateCheerRequest;
import com.game.proto.match.GetTournamentSpectateCheerResponse;
import com.game.proto.match.GmAdvanceTournamentStageRequest;
import com.game.proto.match.GmAdvanceTournamentStageResponse;
import com.game.proto.match.InviteTournamentMemberRequest;
import com.game.proto.match.InviteTournamentMemberResponse;
import com.game.proto.match.LeaveTournamentSquadRequest;
import com.game.proto.match.LeaveTournamentSquadResponse;
import com.game.proto.match.ListTournamentStandingsRequest;
import com.game.proto.match.ListTournamentStandingsResponse;
import com.game.proto.match.PredictTournamentMatchRequest;
import com.game.proto.match.PredictTournamentMatchResponse;
import com.game.proto.match.RegisterTournamentSquadRequest;
import com.game.proto.match.RegisterTournamentSquadResponse;
import com.game.proto.match.RespondTournamentInviteRequest;
import com.game.proto.match.RespondTournamentInviteResponse;
import com.game.proto.match.SendTournamentSpectateCheerRequest;
import com.game.proto.match.SendTournamentSpectateCheerResponse;
import com.game.proto.match.StartTournamentMatchRequest;
import com.game.proto.match.StartTournamentMatchResponse;
import com.game.proto.match.StartTournamentWarmupRequest;
import com.game.proto.match.StartTournamentWarmupResponse;
import com.game.proto.match.TournamentMatchPhase;
import com.game.proto.match.TournamentMatchState;
import com.game.proto.match.TournamentMatchView;
import com.game.proto.match.TournamentPlayerRewardView;
import com.game.proto.match.TournamentSeasonView;
import com.game.proto.match.TournamentSquadView;
import com.game.proto.match.UpdateTournamentLineupRequest;
import com.game.proto.match.UpdateTournamentLineupResponse;
import com.game.proto.match.UpdateTournamentSquadEmblemRequest;
import com.game.proto.match.UpdateTournamentSquadEmblemResponse;
import com.game.table.CommonErrorTip;
import com.game.table.MailErrorTip;
import com.game.table.MatchErrorTip;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.MessageLite;
import com.google.protobuf.Parser;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 群仙问道赛的 20 条客户端协议（判定次序与 Go 版 {@code tournamentlogic.go} 逐条对齐）。身份只取会话。规则不允许的回它自己的提示码；
 * 读写出错一律记日志并回「服务器繁忙」，不当成「没有」（{@link #rpc}）。
 */
public final class TournamentService {

    private static final Logger log = LoggerFactory.getLogger(TournamentService.class);
    private static final int ERR_INTERNAL = MatchErrorTip.match_error.kMatchInternal_VALUE;
    private static final TipInfoMessage OK = tip(0);
    /** 查本人的名字与等级至多等多久。 */
    private static final long PROFILE_BUDGET_MS = 1_000;
    /** 同时在途的喝彩发送上限；一条在途约 100 毫秒，超过就按过载应答。 */
    private static final int MAX_INFLIGHT_CHEERS = 2_048;

    /** 为双方已就绪的对局建房。@return 战斗号；没开成抛异常 */
    @FunctionalInterface
    public interface MatchLauncher {
        long launch(LaunchSpec spec) throws Exception;
    }

    /** 自由文本的内容审核；审核不可用抛异常。 */
    @FunctionalInterface
    public interface TextGuard {
        CheckTextResponse check(TextScene scene, long playerId, String text);
    }

    /** 发奖励邮件，以奖励号为幂等键。@return 邮件号；没确认建好就抛异常，被邮件服拒收抛 {@link MailRejectedException} */
    @FunctionalInterface
    public interface RewardMailSender {
        long send(long playerId, ClaimableReward reward, MailAttachments attachments) throws Exception;
    }

    public static final class MailRejectedException extends RuntimeException {
        private final int tipId;

        public MailRejectedException(int tipId) {
            super("mail rejected tip=" + tipId);
            this.tipId = tipId;
        }

        public int tipId() {
            return tipId;
        }
    }

    private final TournamentStore store;
    private final LongSupplier ids;
    private final MatchLauncher launcher;
    private final TextGuard textGuard;
    private final RewardMailSender mailSender;
    private final PlayerProfiles profiles;
    private final SpectateRooms rooms;
    private final TournamentSpectateCheerHub cheers;
    private final boolean gmAllowed;
    /** 发喝彩要等自己那一批写完，不占公用的 16 条工作线程。 */
    private final SpectateExecutor cheerSenders = new SpectateExecutor(MAX_INFLIGHT_CHEERS);

    /**
     * @param ids        永久号发号器，0 表示没发出来
     * @param textGuard  队名审核；null 只许出现在没启用审核的开发环境
     * @param mailSender null 表示没接邮件：带附件的奖励保持可领取
     * @param gmAllowed  只有开发与测试运行模式为真
     */
    public TournamentService(TournamentStore store, LongSupplier ids, MatchLauncher launcher, TextGuard textGuard, RewardMailSender mailSender,
                             PlayerProfiles profiles, SpectateRooms rooms, TournamentSpectateCheerHub cheers, boolean gmAllowed) {
        this.store = store;
        this.ids = ids;
        this.launcher = launcher;
        this.textGuard = textGuard;
        this.mailSender = mailSender;
        this.profiles = profiles;
        this.rooms = rooms;
        this.cheers = cheers;
        this.gmAllowed = gmAllowed;
    }

    // ---- 建队、邀请、进出 ----

    private CreateTournamentSquadResponse createSquad(SessionContext session, CreateTournamentSquadRequest req, Deadline deadline) throws SQLException {
        long playerId = player(session);
        String playerName = requireLevel(playerId);
        requireCleanName(playerId, req.getSquadName());
        TournamentSquadView squad = store.createSquad(playerId, playerName, session.getZoneId(), req.getSquadName(), req.getEmblemId(), nextId());
        return CreateTournamentSquadResponse.newBuilder().setErrorMessage(OK).setSquad(squad).build();
    }

    private RespondTournamentInviteResponse respondInvite(SessionContext session, RespondTournamentInviteRequest req, Deadline deadline) throws SQLException {
        long playerId = player(session);
        // 拒绝邀请不入队，不看等级，也用不着名字
        String playerName = req.getAccept() ? requireLevel(playerId) : "";
        TournamentSquadView squad = store.respondInvite(playerId, playerName, session.getZoneId(), req.getSquadId(), req.getAccept());
        RespondTournamentInviteResponse.Builder reply = RespondTournamentInviteResponse.newBuilder().setErrorMessage(OK);
        return squad == null ? reply.build() : reply.setSquad(squad).build();
    }

    private LeaveTournamentSquadResponse leaveSquad(SessionContext session, LeaveTournamentSquadRequest req, Deadline deadline) throws SQLException {
        TournamentStore.LeaveOutcome left = store.leaveSquad(player(session), req.getTargetPlayerId());
        LeaveTournamentSquadResponse.Builder reply = LeaveTournamentSquadResponse.newBuilder().setErrorMessage(OK).setSquadDisbanded(left.disbanded());
        return left.squad() == null ? reply.build() : reply.setSquad(left.squad()).build();
    }

    /** 进战队的两处入口（建队、接受邀请）的等级门槛，按落盘的角色等级判；读不到就拒，不当成够级。返回角色名。 */
    private String requireLevel(long playerId) {
        PlayerProfiles.Profile me = profiles.loadStrict(List.of(playerId), Deadline.after(PROFILE_BUDGET_MS)).get(playerId);
        if (me == null) {
            throw TournamentStore.reject(ERR_INTERNAL);
        }
        int minLevel = store.tables().rule().getMinLevel();
        if (minLevel > 1 && Integer.compareUnsigned(me.level(), minLevel) < 0) {
            throw TournamentStore.reject(MatchErrorTip.match_error.kMatchTournamentLevelTooLow_VALUE);
        }
        return me.name();
    }

    /** 队名先过内容审核，在事务外。审核不可用不是名字的问题，按服务器故障回，让玩家稍后再试。 */
    private void requireCleanName(long playerId, String squadName) {
        if (textGuard == null) {
            return;
        }
        TextVerdict verdict = textGuard.check(TextScene.TEXT_SCENE_GUILD_NAME, playerId, squadName).getVerdict();
        if (verdict == TextVerdict.TEXT_VERDICT_UNSPECIFIED) {
            throw new IllegalStateException("content guard returned no verdict");
        }
        if (verdict != TextVerdict.TEXT_VERDICT_PASS) {
            throw TournamentStore.reject(MatchErrorTip.match_error.kMatchTournamentSquadNameInvalid_VALUE);
        }
    }

    /** 本人的展示名；查不到是空串，客户端显示占位。 */
    private String publicName(long playerId) {
        PlayerProfiles.Profile me = profiles.load(List.of(playerId), Deadline.after(PROFILE_BUDGET_MS)).get(playerId);
        return me == null ? "" : me.name();
    }

    // ---- 开打 ----

    private record Started(int tipId, TournamentMatchView match, long battleId) {
    }

    private StartTournamentMatchResponse startMatch(SessionContext session, StartTournamentMatchRequest req, Deadline deadline) throws SQLException {
        long captainId = player(session);
        // 海选可能新建等待单，号在事务外取好
        long newMatchId = req.getMatchId() == 0L ? nextId() : 0L;
        TournamentStore.PrepareMatchOutcome prepared = store.prepareMatch(captainId, req.getMatchId(), req.getLineupPlayerIdsList(), newMatchId);
        Started started = start(prepared.match(), prepared.launch());
        return StartTournamentMatchResponse.newBuilder().setErrorMessage(tip(started.tipId())).setMatch(started.match()).setBattleId(started.battleId()).build();
    }

    private StartTournamentWarmupResponse startWarmup(SessionContext session, StartTournamentWarmupRequest req, Deadline deadline) throws SQLException {
        TournamentMatchView entry = store.prepareWarmup(player(session), req.getTargetSquadId(), req.getLeylineElementValue(),
                req.getLineupPlayerIdsList(), nextId());
        Started started = start(entry, null);
        return StartTournamentWarmupResponse.newBuilder().setErrorMessage(tip(started.tipId())).setMatch(started.match()).setBattleId(started.battleId()).build();
    }

    /** @param ready 已就绪的开局规格；null 时先为刚登记的等待单当场配一次，还没有就继续等 */
    private Started start(TournamentMatchView prepared, LaunchSpec ready) {
        LaunchSpec spec = ready != null ? ready : pairNow(prepared);
        if (spec == null) {
            return new Started(0, prepared, 0L);
        }
        long battleId = launch(spec);
        return battleId == 0L ? new Started(MatchErrorTip.match_error.kMatchTournamentMatchNotReady_VALUE, prepared, 0L)
                : new Started(0, spec.launched(battleId), battleId);
    }

    /** 没配上或出错都只是继续等：驱动每一拍还会整池配一次。 */
    private LaunchSpec pairNow(TournamentMatchView entry) {
        if (entry.getState() != TournamentMatchState.TOURNAMENT_MATCH_STATE_WAITING_OPPONENT
                || entry.getPhase() == TournamentMatchPhase.TOURNAMENT_MATCH_PHASE_KNOCKOUT) {
            return null;
        }
        List<LaunchSpec> paired = new ArrayList<>();
        try {
            store.pair(entry.getPhaseValue(), entry.getSquadAId(), paired);
        } catch (SQLException | RuntimeException e) {
            log.error("[tournament] pair entry failed squad={} phase={}", Long.toUnsignedString(entry.getSquadAId()), entry.getPhase(), e);
        }
        return paired.isEmpty() ? null : paired.getFirst(); // 只给本队配，至多一对
    }

    /** 为一次就绪开局，没开成就放掉这次就绪、返回 0。玩家按下开始与后台驱动共用。 */
    public long launch(LaunchSpec spec) {
        try {
            return launcher.launch(spec);
        } catch (Exception e) {
            log.error("[tournament] launch failed match={} game={}", Long.toUnsignedString(spec.matchId()), spec.gameIndex(), e);
        }
        try {
            store.release(spec);
        } catch (SQLException | RuntimeException e) {
            log.error("[tournament] release after a failed launch failed, the driver frees it once it is stale match={}",
                    Long.toUnsignedString(spec.matchId()), e);
        }
        return 0L;
    }

    private BanTournamentLeylineResponse banLeyline(SessionContext session, BanTournamentLeylineRequest req, Deadline deadline) throws SQLException {
        long captainId = player(session);
        if (req.getMatchId() == 0L || !TournamentRules.isValidLeylineElement(req.getLeylineElement())) {
            throw TournamentStore.reject(MatchErrorTip.match_error.kMatchTournamentMatchNotReady_VALUE);
        }
        return BanTournamentLeylineResponse.newBuilder().setErrorMessage(OK)
                .setMatch(store.banLeyline(captainId, req.getMatchId(), req.getLeylineElementValue())).build();
    }

    // ---- 助威、预测、领奖 ----

    private CheerTournamentSquadResponse cheerSquad(SessionContext session, CheerTournamentSquadRequest req, Deadline deadline) throws SQLException {
        int count = store.cheerSquad(player(session), req.getSquadId());
        return CheerTournamentSquadResponse.newBuilder().setErrorMessage(OK).setSquadId(req.getSquadId()).setSquadCheerCount(count).build();
    }

    private PredictTournamentMatchResponse predictMatch(SessionContext session, PredictTournamentMatchRequest req, Deadline deadline) throws SQLException {
        long playerId = player(session);
        TournamentStore.PredictOutcome counts = store.predictMatch(playerId, publicName(playerId), req.getMatchId(), req.getPredictedSquadId());
        return PredictTournamentMatchResponse.newBuilder().setErrorMessage(OK).setMatchId(req.getMatchId()).setPredictedSquadId(req.getPredictedSquadId())
                .setPredictCountA(counts.countA()).setPredictCountB(counts.countB()).build();
    }

    /** 逐条领取，一条失败不挡其余：成功的照常落已领取，应答带回已领取的部分与第一条失败的提示。 */
    private ClaimTournamentRewardResponse claimReward(SessionContext session, ClaimTournamentRewardRequest req, Deadline deadline) throws SQLException {
        long playerId = player(session);
        List<ClaimableReward> pending = store.claimableRewards(playerId, req.getSeasonId());
        if (pending.isEmpty()) {
            throw TournamentStore.reject(MatchErrorTip.match_error.kMatchTournamentRewardUnavailable_VALUE);
        }
        ClaimTournamentRewardResponse.Builder reply = ClaimTournamentRewardResponse.newBuilder();
        int failedTip = 0;
        for (ClaimableReward reward : pending) {
            int failure = ERR_INTERNAL;
            try {
                reply.addClaimedRewards(claimOne(playerId, reward));
                continue;
            } catch (MailRejectedException e) {
                // 收件箱满是玩家自己能处理的，原样回邮件服的提示；别的拒收都是服务端的问题
                if (e.tipId() == MailErrorTip.mail_error.kMailRecipientBoxFull_VALUE) {
                    failure = e.tipId();
                    log.info("[tournament] recipient mailbox is full, the reward stays claimable reward={}", Long.toUnsignedString(reward.rewardId()));
                } else {
                    log.error("[tournament] reward mail rejected, the reward stays claimable reward={} tip={}", Long.toUnsignedString(reward.rewardId()), e.tipId());
                }
            } catch (Exception e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                log.error("[tournament] reward claim failed, the reward stays claimable reward={}", Long.toUnsignedString(reward.rewardId()), e);
            }
            failedTip = failedTip == 0 ? failure : failedTip;
        }
        return reply.setErrorMessage(tip(failedTip)).build();
    }

    /** 只有确认邮件已建才落已领取：超时、断连、被拒一律不落，玩家重领即补，邮件服按奖励号判重。不带附件的荣誉奖励直接落。 */
    private TournamentPlayerRewardView claimOne(long playerId, ClaimableReward reward) throws Exception {
        MailAttachments attachments = MailAttachments.parseFrom(reward.attachments());
        long mailId = 0L;
        if (attachments.getCurrenciesCount() + attachments.getItemsCount() > 0) {
            if (mailSender == null) {
                throw new IllegalStateException("reward mail delivery is not configured");
            }
            mailId = mailSender.send(playerId, reward, attachments);
        }
        return store.markRewardClaimed(reward.seasonId(), playerId, reward.tierKind(), mailId);
    }

    // ---- 观战喝彩 ----

    private SendTournamentSpectateCheerResponse sendSpectateCheer(SessionContext session, SendTournamentSpectateCheerRequest req, Deadline deadline) {
        long playerId = player(session);
        long battleId = req.getBattleId();
        SpectateRooms.Room room = battleId == 0L || !TournamentRules.isValidSpectateCheerPhrase(req.getPhraseId())
                || !TournamentRules.isValidSpectateCheerSide(req.getSide()) ? null : rooms.load(battleId);
        // 场上的人不能给这一场喝彩：人气条是观众的声音。只拦发、不拦拉，人气数与预设短语本来就向全体观众公开
        if (room == null || !room.tournament() || room.participants().contains(playerId)) {
            throw TournamentStore.reject(MatchErrorTip.match_error.kMatchTournamentSpectateCheerInvalid_VALUE);
        }
        long nowMs = store.nowMs();
        TournamentSpectateCheerHub.SendOutcome sent = cheers.send(battleId, playerId, req.getPhraseId(), req.getSide(), nowMs, deadline);
        boolean cooling = sent.room() == null;
        TournamentSpectateCheerHub.Room feed = cooling ? cheers.feed(battleId) : sent.room();
        return SendTournamentSpectateCheerResponse.newBuilder()
                .setErrorMessage(cooling ? tip(MatchErrorTip.match_error.kMatchTournamentSpectateCheerCooldown_VALUE) : OK)
                .setBattleId(battleId).setCountA(feed.countA()).setCountB(feed.countB()).setCooldownUntilMs(sent.cooldownUntilMs())
                .addAllRecentCheers(feed.after(0L)).setServerTimeMs(nowMs).build();
    }

    private GetTournamentSpectateCheerResponse getSpectateCheer(SessionContext session, GetTournamentSpectateCheerRequest req, Deadline deadline) {
        long battleId = req.getBattleId();
        if (battleId == 0L) {
            throw TournamentStore.reject(MatchErrorTip.match_error.kMatchTournamentSpectateCheerInvalid_VALUE);
        }
        TournamentSpectateCheerHub.Room feed = cheers.feed(battleId);
        // 本人的冷却只在刚进场时读：之后每次发送的应答都带着它，客户端自己倒数；还没人喝过彩，就没有人在冷却
        long cooldownUntilMs = session.getPlayerId() != 0L && req.getAfterSeq() == 0L && !feed.recent().isEmpty()
                ? cheers.cooldown(battleId, session.getPlayerId()) : 0L;
        return GetTournamentSpectateCheerResponse.newBuilder().setErrorMessage(OK)
                .setBattleId(battleId).setCountA(feed.countA()).setCountB(feed.countB()).setCooldownUntilMs(cooldownUntilMs)
                .addAllRecentCheers(feed.after(req.getAfterSeq())).setServerTimeMs(store.nowMs()).build();
    }

    // ---- 开发期 GM ----

    /**
     * 把赛季时钟拨到当前阶段的结束时刻推进一步，走的是定时推进同一个入口。调用方看到的赛季与阶段和现状一致才推，不一致回现状：
     * 重发不会连推两步，定时推进先走了一步也不会被跳过。
     */
    private GmAdvanceTournamentStageResponse gmAdvanceStage(SessionContext session, GmAdvanceTournamentStageRequest req, Deadline deadline) throws SQLException {
        if (!gmAllowed) {
            log.error("[tournament] GmAdvanceTournamentStage refused player={}: GM client RPCs are open only in the dev or test run mode",
                    Long.toUnsignedString(session.getPlayerId()));
            throw TournamentStore.reject(CommonErrorTip.common_error.kFeatureUnavailable_VALUE);
        }
        long playerId = player(session);
        TournamentSeasonView season = store.currentSeason();
        long stageEndMs = TournamentViews.stageEndMs(season);
        if (season.getSeasonId() != req.getSeasonId() || season.getStage() != req.getExpectedStage() || stageEndMs == 0L) {
            return gmReply(MatchErrorTip.match_error.kMatchTournamentStageClosed_VALUE, season);
        }
        try {
            store.advanceSeason(stageEndMs, ids);
        } catch (TournamentSeasons.GamesInFlightException e) {
            return gmReply(MatchErrorTip.match_error.kMatchTournamentMatchNotReady_VALUE, season);
        } catch (SQLException | RuntimeException e) {
            log.error("[tournament] GmAdvanceTournamentStage advance failed player={} season={} stage={}",
                    Long.toUnsignedString(playerId), season.getSeasonId(), season.getStage(), e);
            return gmReply(ERR_INTERNAL, season);
        }
        TournamentSeasonView next = store.currentSeason();
        if (next.getSeasonId() == season.getSeasonId() && next.getStage() == season.getStage()) {
            // 时钟已拨到阶段结束却没走动：推进条件与这里对不上了，别让调用方以为推进了
            log.error("[tournament] GmAdvanceTournamentStage did not move season={} stage={} at now={}", season.getSeasonId(), season.getStage(), stageEndMs);
            return gmReply(ERR_INTERNAL, next);
        }
        log.info("[tournament] GmAdvanceTournamentStage player={} season={} {} -> season={} {}", Long.toUnsignedString(playerId),
                season.getSeasonId(), season.getStage(), next.getSeasonId(), next.getStage());
        return gmReply(0, next);
    }

    private static GmAdvanceTournamentStageResponse gmReply(int tipId, TournamentSeasonView season) {
        return GmAdvanceTournamentStageResponse.newBuilder().setErrorMessage(tip(tipId)).setSeason(season).build();
    }

    // ---- 协议表 ----

    /** 次序与 {@code MatchFeatureConfiguration} 按下标登记的 bean 对应，只在末尾追加。 */
    public List<MatchMethodHandler> clientHandlers() {
        return List.of(
                rpc(MatchMethods.GET_TOURNAMENT_OVERVIEW, GetTournamentOverviewRequest.parser(),
                        tip -> GetTournamentOverviewResponse.newBuilder().setErrorMessage(tip).build(),
                        (s, req, d) -> store.loadOverview(player(s), req.getIncludeHistory()).toBuilder().setErrorMessage(OK).build()),
                rpc(MatchMethods.CREATE_TOURNAMENT_SQUAD, CreateTournamentSquadRequest.parser(),
                        tip -> CreateTournamentSquadResponse.newBuilder().setErrorMessage(tip).build(), this::createSquad),
                rpc(MatchMethods.INVITE_TOURNAMENT_MEMBER, InviteTournamentMemberRequest.parser(),
                        tip -> InviteTournamentMemberResponse.newBuilder().setErrorMessage(tip).build(),
                        (s, req, d) -> InviteTournamentMemberResponse.newBuilder().setErrorMessage(OK)
                                .setInvite(store.inviteMember(player(s), req.getTargetPlayerId(), publicName(player(s)))).build()),
                rpc(MatchMethods.RESPOND_TOURNAMENT_INVITE, RespondTournamentInviteRequest.parser(),
                        tip -> RespondTournamentInviteResponse.newBuilder().setErrorMessage(tip).build(), this::respondInvite),
                rpc(MatchMethods.LEAVE_TOURNAMENT_SQUAD, LeaveTournamentSquadRequest.parser(),
                        tip -> LeaveTournamentSquadResponse.newBuilder().setErrorMessage(tip).build(), this::leaveSquad),
                rpc(MatchMethods.UPDATE_TOURNAMENT_LINEUP, UpdateTournamentLineupRequest.parser(),
                        tip -> UpdateTournamentLineupResponse.newBuilder().setErrorMessage(tip).build(),
                        (s, req, d) -> UpdateTournamentLineupResponse.newBuilder().setErrorMessage(OK)
                                .setSquad(store.updateLineup(player(s), req.getStarterPlayerIdsList())).build()),
                rpc(MatchMethods.REGISTER_TOURNAMENT_SQUAD, RegisterTournamentSquadRequest.parser(),
                        tip -> RegisterTournamentSquadResponse.newBuilder().setErrorMessage(tip).build(),
                        (s, req, d) -> RegisterTournamentSquadResponse.newBuilder().setErrorMessage(OK).setSquad(store.registerSquad(player(s))).build()),
                rpc(MatchMethods.LIST_TOURNAMENT_STANDINGS, ListTournamentStandingsRequest.parser(),
                        tip -> ListTournamentStandingsResponse.newBuilder().setErrorMessage(tip).build(),
                        (s, req, d) -> store.listStandings(req.getSeasonId(), s.getPlayerId(), req.getPage(), req.getPageSize())
                                .toBuilder().setErrorMessage(OK).build()),
                rpc(MatchMethods.START_TOURNAMENT_MATCH, StartTournamentMatchRequest.parser(),
                        tip -> StartTournamentMatchResponse.newBuilder().setErrorMessage(tip).build(), this::startMatch),
                rpc(MatchMethods.CHEER_TOURNAMENT_SQUAD, CheerTournamentSquadRequest.parser(),
                        tip -> CheerTournamentSquadResponse.newBuilder().setErrorMessage(tip).build(), this::cheerSquad),
                rpc(MatchMethods.CLAIM_TOURNAMENT_REWARD, ClaimTournamentRewardRequest.parser(),
                        tip -> ClaimTournamentRewardResponse.newBuilder().setErrorMessage(tip).build(), this::claimReward),
                rpc(MatchMethods.SEND_TOURNAMENT_SPECTATE_CHEER, SendTournamentSpectateCheerRequest.parser(),
                        tip -> SendTournamentSpectateCheerResponse.newBuilder().setErrorMessage(tip).build(), this::sendSpectateCheer, cheerSenders),
                rpc(MatchMethods.GET_TOURNAMENT_SPECTATE_CHEER, GetTournamentSpectateCheerRequest.parser(),
                        tip -> GetTournamentSpectateCheerResponse.newBuilder().setErrorMessage(tip).build(), this::getSpectateCheer),
                rpc(MatchMethods.UPDATE_TOURNAMENT_SQUAD_EMBLEM, UpdateTournamentSquadEmblemRequest.parser(),
                        tip -> UpdateTournamentSquadEmblemResponse.newBuilder().setErrorMessage(tip).build(),
                        (s, req, d) -> UpdateTournamentSquadEmblemResponse.newBuilder().setErrorMessage(OK)
                                .setSquad(store.updateSquadEmblem(player(s), req.getEmblemId())).build()),
                rpc(MatchMethods.START_TOURNAMENT_WARMUP, StartTournamentWarmupRequest.parser(),
                        tip -> StartTournamentWarmupResponse.newBuilder().setErrorMessage(tip).build(), this::startWarmup),
                rpc(MatchMethods.PREDICT_TOURNAMENT_MATCH, PredictTournamentMatchRequest.parser(),
                        tip -> PredictTournamentMatchResponse.newBuilder().setErrorMessage(tip).build(), this::predictMatch),
                rpc(MatchMethods.GET_TOURNAMENT_PREDICTION_BOARD, GetTournamentPredictionBoardRequest.parser(),
                        tip -> GetTournamentPredictionBoardResponse.newBuilder().setErrorMessage(tip).build(),
                        (s, req, d) -> store.loadPredictionBoard(req.getSeasonId(), s.getPlayerId()).toBuilder().setErrorMessage(OK).build()),
                rpc(MatchMethods.BAN_TOURNAMENT_LEYLINE, BanTournamentLeylineRequest.parser(),
                        tip -> BanTournamentLeylineResponse.newBuilder().setErrorMessage(tip).build(), this::banLeyline),
                rpc(MatchMethods.GET_TOURNAMENT_HIGHLIGHTS, GetTournamentHighlightsRequest.parser(),
                        tip -> GetTournamentHighlightsResponse.newBuilder().setErrorMessage(tip).build(),
                        (s, req, d) -> store.loadHighlights(req.getSeasonId()).toBuilder().setErrorMessage(OK).build()),
                rpc(MatchMethods.GM_ADVANCE_TOURNAMENT_STAGE, GmAdvanceTournamentStageRequest.parser(),
                        tip -> GmAdvanceTournamentStageResponse.newBuilder().setErrorMessage(tip).build(), this::gmAdvanceStage));
    }

    /** 一条协议的正常路径；规则不允许抛 {@link DomainException}，别的异常都是故障。 */
    @FunctionalInterface
    private interface Call<Q> {
        MessageLite answer(SessionContext session, Q request, Deadline deadline) throws SQLException;
    }

    private static <Q> MatchMethodHandler rpc(String method, Parser<Q> request, Function<TipInfoMessage, MessageLite> refused, Call<Q> call) {
        return rpc(method, request, refused, call, null);
    }

    /** @param refused 只带提示码的应答；{@code executor} 为 null 用公用的工作线程 */
    private static <Q> MatchMethodHandler rpc(String method, Parser<Q> request, Function<TipInfoMessage, MessageLite> refused, Call<Q> call, Executor executor) {
        return new MatchMethodHandler() {
            @Override
            public String method() {
                return method;
            }

            @Override
            public Executor executor() {
                return executor;
            }

            @Override
            public Reply handle(SessionContext session, ByteString body, Deadline deadline) throws InvalidProtocolBufferException {
                Q parsed = request.parseFrom(body);
                int tipId = ERR_INTERNAL;
                try {
                    return Reply.body(call.answer(session, parsed, deadline));
                } catch (DomainException e) {
                    tipId = e.tipId();
                    if (tipId == ERR_INTERNAL) {
                        log.error("[tournament] {} refused by an internal check player={}", method, Long.toUnsignedString(session.getPlayerId()));
                    }
                } catch (SQLException | RuntimeException e) {
                    log.error("[tournament] {} failed player={}", method, Long.toUnsignedString(session.getPlayerId()), e);
                }
                return Reply.body(refused.apply(tip(tipId)));
            }

            @Override
            public Reply onOverload() {
                return Reply.body(refused.apply(tip(ERR_INTERNAL)));
            }
        };
    }

    /** 本人；会话还没进游戏就拒。 */
    private static long player(SessionContext session) {
        if (session.getPlayerId() == 0L) {
            throw TournamentStore.reject(ERR_INTERNAL);
        }
        return session.getPlayerId();
    }

    private long nextId() {
        long id = ids.getAsLong();
        if (id == 0L) {
            throw new IllegalStateException("permanent id allocation failed");
        }
        return id;
    }

    private static TipInfoMessage tip(int id) {
        return TipInfoMessage.newBuilder().setId(id).build();
    }
}
