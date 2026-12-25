package com.game.match.feature;

import com.game.api.ChatInternalService;
import com.game.api.ContentGuardService;
import com.game.api.DubboGroups;
import com.game.api.FriendInternalService;
import com.game.api.MailAdminService;
import com.game.api.rpc.NodeRpcClients;
import com.game.common.RunMode;
import com.game.common.deadline.Deadline;
import com.game.common.player.PlayerProfiles;
import com.game.common.workshard.LoopLiveness;
import com.game.contract.MessageIdRegistry;
import com.game.discovery.RedisKeys;
import com.game.discovery.serviceauth.ServiceCallSignatures;
import com.game.discovery.workshard.LoopLivenessMeters;
import com.game.discovery.workshard.RedisWorkShardMembership;
import com.game.match.dispatch.MatchMethodHandler;
import com.game.match.dispatch.MatchMethods;
import com.game.match.gather.ScenePreparer;
import com.game.match.global.DirectIntentKinds;
import com.game.match.global.GlobalMatchProperties;
import com.game.match.global.GlobalMatchService;
import com.game.match.global.GlobalMatchStore;
import com.game.match.global.RatingRankOutbox;
import com.game.match.global.pb.GlobalDirectIntentRow;
import com.game.match.global.pb.GlobalFormationRow;
import com.game.match.id.MatchIds;
import com.game.match.jianghu.JdbcJianghuDuelStore;
import com.game.match.jianghu.JianghuDuelService;
import com.game.match.jianghu.JianghuDuelStore;
import com.game.match.jianghu.SceneDuelEligibility;
import com.game.match.port.PlayerPusher;
import com.game.match.port.PlayerStatusReader;
import com.game.match.ranked.RankedRollover;
import com.game.match.ranked.RankedSeasonDriver;
import com.game.match.ranked.RankedService;
import com.game.match.ranked.RankedStore;
import com.game.match.ranked.RankedTables;
import com.game.match.rating.RatingConfiguration.SchemaReady;
import com.game.match.report.BattleReportHandlers;
import com.game.match.report.BattleReportStore;
import com.game.match.report.TrialChallengeCardHandlers;
import com.game.match.report.TrialChallengeCardStore;
import com.game.match.script.BattleScriptCatalog;
import com.game.match.script.BattleScriptResolver;
import com.game.match.script.BattleScriptService;
import com.game.match.script.BattleScriptStore;
import com.game.match.script.BattleScriptValidator;
import com.game.match.spectate.SpectateChatHub;
import com.game.match.spectate.SpectateChatService;
import com.game.match.spectate.SpectateRooms;
import com.game.match.tournament.RedissonSpectateCheerStore;
import com.game.match.tournament.TournamentFighters;
import com.game.match.tournament.TournamentSeasonDriver;
import com.game.match.tournament.TournamentService;
import com.game.match.tournament.TournamentSpectateCheerHub;
import com.game.match.tournament.TournamentStore;
import com.game.match.tournament.TournamentTables;
import com.game.proto.JianghuDuelBattleContext;
import com.game.proto.MessageContent;
import com.game.proto.content_guard.CheckTextRequest;
import com.game.proto.mail.SendMailRequest;
import com.game.proto.mail.SendMailResponse;
import com.game.proto.match.JianghuDuelInviteView;
import com.game.proto.match.JianghuDuelMemberView;
import com.game.proto.match.JianghuWritTier;
import com.game.proto.match.MatchMode;
import com.game.table.ConfigTables;
import com.google.protobuf.ByteString;
import com.google.protobuf.MessageLite;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.ToDoubleFunction;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 战报回放（379/380）、战斗剧本与审核（387–392）、论剑排位预设档案（448–451）统一装配。 */
@Configuration(proxyBeanMethods = false)
public class MatchFeatureConfiguration {

    private static final Logger log = LoggerFactory.getLogger(MatchFeatureConfiguration.class);

    // ---- 战报回放（379/380） ----

    @Bean
    public BattleReportStore battleReportStore(DataSource dataSource, TournamentStore tournamentStore,
                                               RankedStore rankedStore,
                                               SchemaReady schemaReady) {
        return new BattleReportStore(dataSource,
                battleId -> tournamentStore.isPublicKnockoutReplayAllowed(battleId)
                        || rankedStore.isFeaturedRankedReplayAllowed(battleId));
    }

    @Bean
    public MatchMethodHandler listBattleReportsHandler(BattleReportStore store, DataSource dataSource) {
        return BattleReportHandlers.listHandler(store,
                com.game.common.player.PlayerSessionAuthority.readOnlyChecker(dataSource, 2));
    }

    @Bean
    public MatchMethodHandler getBattleReportHandler(BattleReportStore store, DataSource dataSource) {
        return BattleReportHandlers.getHandler(store,
                com.game.common.player.PlayerSessionAuthority.readOnlyChecker(dataSource, 2));
    }

    // ---- 五行试炼志 V3 好友约战帖与受控 PVE 录像播放（570–572） ----

    @Bean
    public TrialChallengeCardStore trialChallengeCardStore(DataSource dataSource, SchemaReady schemaReady) {
        return new TrialChallengeCardStore(dataSource, System::currentTimeMillis);
    }

    @Bean
    public MatchMethodHandler createTrialChallengeCardHandler(TrialChallengeCardStore store, MatchIds matchIds) {
        return TrialChallengeCardHandlers.createHandler(store, () -> matchIds.nextBattleId().orElse(0L));
    }

    @Bean
    public MatchMethodHandler getTrialChallengeCardHandler(TrialChallengeCardStore store) {
        return TrialChallengeCardHandlers.getHandler(store);
    }

    @Bean
    public MatchMethodHandler getSharedTrialReplayHandler(TrialChallengeCardStore store) {
        return TrialChallengeCardHandlers.sharedReplayHandler(store);
    }

    // ---- 战斗剧本与运营审核（387–392） ----

    @Bean
    public BattleScriptValidator.Tables battleScriptTables(ConfigTables config) {
        return BattleScriptValidator.tablesFrom(config);
    }

    @Bean
    public BattleScriptCatalog battleScriptCatalog(BattleScriptValidator.Tables tables) {
        BattleScriptCatalog catalog = BattleScriptCatalog.loadOfficial(tables);
        log.info("official battle scripts loaded scripts={}", catalog.officialScripts().size());
        return catalog;
    }

    @Bean
    public BattleScriptStore battleScriptStore(DataSource dataSource, SchemaReady schemaReady) {
        return new BattleScriptStore(dataSource, System::currentTimeMillis);
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    public com.game.match.script.BattleScriptReviewCleanup battleScriptReviewCleanup(
            BattleScriptStore store,
            org.springframework.beans.factory.ObjectProvider<com.game.match.MatchProperties> propsProvider,
            org.springframework.beans.factory.ObjectProvider<com.game.match.metrics.MatchMetrics> metricsProvider,
            ObjectProvider<MeterRegistry> meters) {
        com.game.match.MatchProperties props = propsProvider.getIfAvailable();
        int retentionDays = props == null
                ? com.game.match.MatchProperties.DEFAULT_SCRIPT_REVIEW_RETENTION_DAYS
                : props.scriptReviewRetentionDays();
        var cleanup = new com.game.match.script.BattleScriptReviewCleanup(
                store, retentionDays, metricsProvider.getIfAvailable(), System::currentTimeMillis);
        meters.ifAvailable(registry -> LoopLivenessMeters.bind(registry, cleanup.liveness()));
        return cleanup;
    }

    @Bean
    public BattleScriptResolver battleScriptResolver(BattleScriptCatalog catalog,
                                                     BattleScriptValidator.Tables tables,
                                                     BattleScriptStore store) {
        return new BattleScriptResolver(catalog, tables, store);
    }

    @Bean
    public BattleScriptService battleScriptService(BattleScriptStore store, BattleScriptCatalog catalog,
                                                   BattleScriptValidator.Tables tables, MatchIds matchIds,
                                                   DataSource dataSource) {
        return new BattleScriptService(store, catalog, tables, () -> matchIds.nextBattleId().orElse(0L))
                .withReadOnlyOwnerCheck(com.game.common.player.PlayerSessionAuthority.readOnlyChecker(dataSource, 2));
    }

    @Bean
    public MatchMethodHandler listBattleScriptsHandler(BattleScriptService service) {
        return service.clientHandlers().get(0);
    }

    @Bean
    public MatchMethodHandler submitBattleScriptHandler(BattleScriptService service) {
        return service.clientHandlers().get(1);
    }

    @Bean
    public MatchMethodHandler deleteBattleScriptHandler(BattleScriptService service) {
        return service.clientHandlers().get(2);
    }

    @Bean
    public MatchMethodHandler setBattleScriptLoadoutHandler(BattleScriptService service) {
        return service.clientHandlers().get(3);
    }

    // ---- 论剑排位首发 V1（448–451） ----

    @Bean
    public RankedTables rankedTables(ConfigTables config) {
        return RankedTables.from(config);
    }

    @Bean
    public RankedStore rankedStore(DataSource dataSource, RankedTables tables, SchemaReady schemaReady) {
        return new RankedStore(dataSource, tables, System::currentTimeMillis);
    }

    @Bean
    public RankedService rankedService(RankedStore store, RankedTables tables) {
        return new RankedService(store, tables, System::currentTimeMillis);
    }

    /** 论剑的赛季后台。 */
    @Bean(destroyMethod = "close")
    public RankedSeasonDriver rankedSeasonDriver(DataSource dataSource, RankedTables tables, RankedStore rankedStore,
                                                 RatingRankOutbox rankBoard, GlobalMatchStore globalStore,
                                                 ObjectProvider<RedisWorkShardMembership> workShard, ObjectProvider<MeterRegistry> meters) {
        PlayerProfiles profiles = playerProfiles(dataSource);
        RankedRollover rollover = new RankedRollover(dataSource, tables, rankedStore, playerId -> {
            PlayerProfiles.Profile profile = profiles.loadStrict(List.of(playerId), Deadline.after(2_000)).get(playerId);
            return profile == null ? "" : profile.name();
        }, rankBoard, globalStore, System::currentTimeMillis);
        LoopLiveness liveness = new LoopLiveness("match", "ranked_season", 60L, System::currentTimeMillis);
        RedisWorkShardMembership shards = workShard.getIfAvailable();
        RankedSeasonDriver driver = new RankedSeasonDriver(rollover,
                () -> shards == null || shards.membership().owns("ranked:season"), liveness);
        MeterRegistry registry = meters.getIfAvailable();
        if (registry != null) {
            LoopLivenessMeters.bind(registry, liveness);
            rankedSeasonDue(registry, "open_next_season", rollover, RankedRollover::openNextDueEpochSeconds);
            rankedSeasonDue(registry, "finish_old_season", rollover, RankedRollover::finishOldDueEpochSeconds);
        }
        return driver;
    }

    private static void rankedSeasonDue(MeterRegistry registry, String part, RankedRollover rollover, ToDoubleFunction<RankedRollover> due) {
        Gauge.builder("game.match.ranked.season.due.epoch_seconds", rollover, due)
                .tag("part", part)
                .description("Unix time at which this part of the ranked season rollover fell due, absent when nothing is due, aggregate with max, far in the past means the rollover is stuck")
                .register(registry);
    }

    @Bean
    public MatchMethodHandler getRankedProfileHandler(RankedService service) {
        return service.clientHandlers().get(0);
    }

    @Bean
    public MatchMethodHandler saveRankedPresetHandler(RankedService service) {
        return service.clientHandlers().get(1);
    }

    @Bean
    public MatchMethodHandler updateRankedCosmeticHandler(RankedService service) {
        return service.clientHandlers().get(2);
    }

    @Bean
    public MatchMethodHandler getRankedBattleResultHandler(RankedService service) {
        return service.clientHandlers().get(3);
    }

    // ---- 全服赛季战队锦标赛《群仙问道赛》（465–475、523–525、527、563–566、605） ----

    private static final int TOURNAMENT_MAIL_SENDER_KIND = 6; // 对应 game-mail SenderKind("match") = 6
    private static final String TOURNAMENT_MAIL_CALLER = "match";

    @Bean
    public TournamentTables tournamentTables(ConfigTables config) {
        return TournamentTables.from(config);
    }

    @Bean
    public TournamentStore tournamentStore(DataSource dataSource, TournamentTables tables, SchemaReady schemaReady,
                                           GlobalMatchProperties global) {
        return new TournamentStore(dataSource, tables, TournamentFighters.global(global.hardLatencyMs()), System::currentTimeMillis);
    }

    /** 意图键就是「哪一场、第几局、哪次就绪」：同一次就绪重复来认得出是同一次，换了一次就绪就是新的意图。 */
    @Bean
    public TournamentService.MatchLauncher tournamentMatchLauncher(GlobalMatchService global, TournamentStore store) {
        return spec -> {
            List<Long> roster = new ArrayList<>(spec.teamA());
            roster.addAll(spec.teamB()); // 座次先 A 后 B，分队按它对半
            GlobalDirectIntentRow key = GlobalDirectIntentRow.newBuilder().setKind(DirectIntentKinds.TOURNAMENT)
                    .setOwnerId(spec.matchId()).setRequestLow(spec.readyMs()).setRequestHigh(spec.gameIndex()).build();
            return launched(global, global.reserveDirect(key, tournamentLaunchPayload(spec), MatchMode.MATCH_MODE_SEASON_TOURNAMENT_VALUE,
                    spec.battleConfigId(), roster, Map.of(), 0L, null, spec.toBattleContext(store.tables().rule().getSkillBanSlotsPerTeam())));
        };
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "game.match.content-guard-enabled", havingValue = "true")
    public NodeRpcClients<ContentGuardService> tournamentContentGuardClients() {
        return new NodeRpcClients<>("match-content-guard", ContentGuardService.class,
                DubboGroups.CONTENT_GUARD, Duration.ofMillis(1500), "match-content-guard-connect");
    }

    @Bean
    @ConditionalOnProperty(name = "game.match.content-guard-enabled", havingValue = "true")
    public TournamentService.TextGuard tournamentTextGuard(
            @Qualifier("tournamentContentGuardClients") NodeRpcClients<ContentGuardService> clients,
            @Value("${game.dubbo.content-guard-url:tri://127.0.0.1:20919}") String url) {
        NodeRpcClients.Target target = parseTriTarget("game.dubbo.content-guard-url", url);
        Duration timeout = Duration.ofMillis(1500);
        return (scene, playerId, text) -> {
            CheckTextRequest req = CheckTextRequest.newBuilder()
                    .setScene(scene).setPlayerId(playerId).setText(text).build();
            try {
                return clients.call(target, timeout, svc -> CompletableFuture.completedFuture(svc.checkText(req)))
                        .get(timeout.toMillis() + 300L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("tournament content guard interrupted", e);
            } catch (Exception e) {
                throw new IllegalStateException("tournament content guard failed: " + e.getMessage(), e);
            }
        };
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "game.match.mail.enabled", havingValue = "true")
    public NodeRpcClients<MailAdminService> tournamentMailClients() {
        return new NodeRpcClients<>("match-mail-admin", MailAdminService.class,
                DubboGroups.MAIL, Duration.ofMillis(2000), "match-mail-connect");
    }

    @Bean
    @ConditionalOnProperty(name = "game.match.mail.enabled", havingValue = "true")
    public TournamentService.RewardMailSender tournamentRewardMailSender(
            @Qualifier("tournamentMailClients") NodeRpcClients<MailAdminService> clients,
            @Value("${game.match.mail-url:tri://127.0.0.1:20916}") String url,
            @Value("${game.match.mail-producer-secret:${MAIL_PRODUCER_SECRET_MATCH:}}") String secret) {
        String trimmedSecret = secret == null ? "" : secret.strip();
        if (trimmedSecret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalArgumentException("MAIL_PRODUCER_SECRET_MATCH must hold at least 32 bytes when game.match.mail.enabled is true");
        }
        NodeRpcClients.Target target = parseTriTarget("game.match.mail-url", url);
        Duration timeout = Duration.ofMillis(2000);
        return (playerId, reward, attachments) -> {
            // expire_ms 置 0 由 game-mail 缺省补 30 天，保证重试摘要确定性且不受跨节点时钟偏移影响。
            long nowMs = System.currentTimeMillis();
            SendMailRequest request = SendMailRequest.newBuilder()
                    .setSenderKind(TOURNAMENT_MAIL_SENDER_KIND)
                    .setRequestId(reward.rewardId())
                    .setRecipientPlayerId(playerId)
                    .setTitle(reward.mailTitle())
                    .setBody(reward.mailBody())
                    .setAttachments(attachments)
                    .setExpireMs(0L)
                    .build();
            SendMailRequest signed = ServiceCallSignatures.sign(
                    MailAdminService.PERSONAL_METHOD, request, TOURNAMENT_MAIL_CALLER, trimmedSecret, nowMs);
            SendMailResponse response = clients.call(target, timeout, svc -> svc.sendPersonalMail(signed))
                    .get(timeout.toMillis() + 300L, TimeUnit.MILLISECONDS);
            if (response == null || response.getErrorMessage().getId() != 0 || response.getMailId() == 0L) {
                int tipId = response == null ? -1 : response.getErrorMessage().getId();
                if (tipId > 0) {
                    throw new TournamentService.MailRejectedException(tipId);
                }
                throw new IllegalStateException("mail admin rejected tip=" + tipId);
            }
            return response.getMailId();
        };
    }

    /** 观战交流与赛事喝彩共用同一份房间事实。 */
    @Bean
    public SpectateRooms spectateRooms(GlobalMatchStore formations) {
        return new SpectateRooms(SpectateRooms.global(formations), System::currentTimeMillis);
    }

    @Bean
    public TournamentSpectateCheerHub tournamentSpectateCheerHub(RedissonClient redis, RedisKeys redisKeys, DataSource dataSource) {
        PlayerProfiles profiles = playerProfiles(dataSource);
        return new TournamentSpectateCheerHub(new RedissonSpectateCheerStore(redis, redisKeys),
                players -> profiles.load(players, Deadline.after(3_000)).entrySet().stream()
                        .collect(Collectors.toMap(Map.Entry::getKey, profile -> profile.getValue().name())),
                System::currentTimeMillis);
    }

    @Bean
    public TournamentService tournamentService(TournamentStore store, MatchIds matchIds, TournamentService.MatchLauncher launcher,
                                               ObjectProvider<TournamentService.TextGuard> textGuard,
                                               ObjectProvider<TournamentService.RewardMailSender> mailSender,
                                               DataSource dataSource, SpectateRooms rooms, TournamentSpectateCheerHub cheers,
                                               ObjectProvider<RunMode> runModeProvider) {
        RunMode runMode = runModeProvider.getIfAvailable(() -> RunMode.PROD);
        return new TournamentService(store, () -> matchIds.nextBattleId().orElse(0L), launcher, textGuardOrClosed(textGuard, runMode, "tournament"),
                mailSender.getIfAvailable(), playerProfiles(dataSource), rooms, cheers, runMode.allowsGmCommands());
    }

    @Bean(destroyMethod = "close")
    public TournamentSeasonDriver tournamentSeasonDriver(TournamentStore store, MatchIds matchIds, TournamentService service,
                                                         ObjectProvider<RedisWorkShardMembership> workShard, ObjectProvider<MeterRegistry> meters) {
        LoopLiveness liveness = new LoopLiveness("match", "tournament_driver", 60L, System::currentTimeMillis);
        RedisWorkShardMembership shards = workShard.getIfAvailable();
        TournamentSeasonDriver driver = new TournamentSeasonDriver(store, () -> matchIds.nextBattleId().orElse(0L),
                () -> shards == null || shards.membership().owns("tournament:driver"), service::launch, liveness);
        MeterRegistry registry = meters.getIfAvailable();
        if (registry != null) {
            LoopLivenessMeters.bind(registry, liveness);
            Gauge.builder("game.match.tournament.stage.end.epoch_seconds", driver, TournamentSeasonDriver::stageEndEpochSeconds)
                    .description("Unix time at which the current tournament stage is due to end, aggregate with max, far in the past means the season is stuck")
                    .register(registry);
        }
        return driver;
    }

    /** 这次开局的全部参数：同一个意图键带着不同的参数来，成局侧会拒掉。 */
    private static ByteString tournamentLaunchPayload(TournamentStore.LaunchSpec spec) {
        ByteBuffer buf = ByteBuffer.allocate(24 + 8 * (spec.teamA().size() + spec.teamB().size())).order(ByteOrder.LITTLE_ENDIAN)
                .putLong(spec.matchId()).putInt(spec.view().getSeasonId()).putInt(spec.battleConfigId())
                .putInt(spec.gameIndex()).putInt(spec.view().getCurrentLeylineElementValue());
        spec.teamA().forEach(buf::putLong);
        spec.teamB().forEach(buf::putLong);
        return ByteString.copyFrom(buf.array());
    }

    /** 没启用内容审核时：开发与测试模式不审（null），生产一律当审核不可用，自由文本全部发不出去。 */
    private static TournamentService.TextGuard textGuardOrClosed(ObjectProvider<TournamentService.TextGuard> configured, RunMode runMode, String feature) {
        TournamentService.TextGuard guard = configured.getIfAvailable();
        if (guard != null || runMode != RunMode.PROD) {
            return guard;
        }
        log.warn("[{}] game.match.content-guard-enabled is off in prod mode, all player text will be refused", feature);
        return (scene, playerId, text) -> {
            throw new IllegalStateException("content guard is not enabled");
        };
    }

    private static PlayerProfiles playerProfiles(DataSource dataSource) {
        return new PlayerProfiles(dataSource instanceof com.alibaba.druid.pool.DruidDataSource pool
                ? pool::getConnection : wait -> dataSource.getConnection(), 1);
    }

    private static NodeRpcClients.Target parseTriTarget(String propName, String url) {
        URI uri = URI.create(url == null ? "" : url.trim());
        if (!"tri".equals(uri.getScheme()) || uri.getHost() == null || uri.getPort() < 1) {
            throw new IllegalArgumentException(propName + " must look like tri://host:port: " + url);
        }
        return new NodeRpcClients.Target(uri.getHost(), uri.getPort(), "");
    }

    @Bean
    public MatchMethodHandler getTournamentOverviewHandler(TournamentService service) {
        return service.clientHandlers().get(0);
    }

    @Bean
    public MatchMethodHandler createTournamentSquadHandler(TournamentService service) {
        return service.clientHandlers().get(1);
    }

    @Bean
    public MatchMethodHandler inviteTournamentMemberHandler(TournamentService service) {
        return service.clientHandlers().get(2);
    }

    @Bean
    public MatchMethodHandler respondTournamentInviteHandler(TournamentService service) {
        return service.clientHandlers().get(3);
    }

    @Bean
    public MatchMethodHandler leaveTournamentSquadHandler(TournamentService service) {
        return service.clientHandlers().get(4);
    }

    @Bean
    public MatchMethodHandler updateTournamentLineupHandler(TournamentService service) {
        return service.clientHandlers().get(5);
    }

    @Bean
    public MatchMethodHandler registerTournamentSquadHandler(TournamentService service) {
        return service.clientHandlers().get(6);
    }

    @Bean
    public MatchMethodHandler listTournamentStandingsHandler(TournamentService service) {
        return service.clientHandlers().get(7);
    }

    @Bean
    public MatchMethodHandler startTournamentMatchHandler(TournamentService service) {
        return service.clientHandlers().get(8);
    }

    @Bean
    public MatchMethodHandler cheerTournamentSquadHandler(TournamentService service) {
        return service.clientHandlers().get(9);
    }

    @Bean
    public MatchMethodHandler claimTournamentRewardHandler(TournamentService service) {
        return service.clientHandlers().get(10);
    }

    @Bean
    public MatchMethodHandler sendTournamentSpectateCheerHandler(TournamentService service) {
        return service.clientHandlers().get(11);
    }

    @Bean
    public MatchMethodHandler getTournamentSpectateCheerHandler(TournamentService service) {
        return service.clientHandlers().get(12);
    }

    @Bean
    public MatchMethodHandler updateTournamentSquadEmblemHandler(TournamentService service) {
        return service.clientHandlers().get(13);
    }

    @Bean
    public MatchMethodHandler startTournamentWarmupHandler(TournamentService service) {
        return service.clientHandlers().get(14);
    }

    @Bean
    public MatchMethodHandler predictTournamentMatchHandler(TournamentService service) {
        return service.clientHandlers().get(15);
    }

    @Bean
    public MatchMethodHandler getTournamentPredictionBoardHandler(TournamentService service) {
        return service.clientHandlers().get(16);
    }

    @Bean
    public MatchMethodHandler banTournamentLeylineHandler(TournamentService service) {
        return service.clientHandlers().get(17);
    }

    @Bean
    public MatchMethodHandler getTournamentHighlightsHandler(TournamentService service) {
        return service.clientHandlers().get(18);
    }

    @Bean
    public MatchMethodHandler gmAdvanceTournamentStageHandler(TournamentService service) {
        return service.clientHandlers().get(19);
    }

    // ---- 江湖恩怨与天墉生死状一期(548..554) ----

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "game.match.friend-enabled", havingValue = "true")
    public NodeRpcClients<FriendInternalService> matchFriendClients() {
        return new NodeRpcClients<>("match-friend-internal", FriendInternalService.class,
                DubboGroups.FRIEND, Duration.ofMillis(1500), "match-friend-connect");
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "game.match.chat-enabled", havingValue = "true")
    public NodeRpcClients<ChatInternalService> matchChatClients() {
        return new NodeRpcClients<>("match-chat-internal", ChatInternalService.class,
                DubboGroups.CHAT, Duration.ofMillis(1200), "match-chat-connect");
    }

    @Bean
    public JianghuDuelStore jianghuDuelStore(DataSource dataSource, SchemaReady schemaReady) {
        return new JdbcJianghuDuelStore(dataSource);
    }

    @Bean
    public JianghuDuelService jianghuDuelService(
            ConfigTables config, MatchIds matchIds, JianghuDuelStore store, DataSource dataSource,
            PlayerStatusReader players, ScenePreparer scenes, PlayerPusher pusher, MessageIdRegistry registry,
            ObjectProvider<GlobalMatchService> globalMatch,
            ObjectProvider<NodeRpcClients<FriendInternalService>> friendClientsProvider,
            @Value("${game.dubbo.friend-url:tri://127.0.0.1:20883}") String friendUrl,
            ObjectProvider<NodeRpcClients<ChatInternalService>> chatClientsProvider,
            @Value("${game.dubbo.chat-url:tri://127.0.0.1:20884}") String chatUrl) {
        NodeRpcClients<FriendInternalService> friendClients = friendClientsProvider.getIfAvailable();
        NodeRpcClients.Target friendTarget = friendClients == null ? null : parseTriTarget("game.dubbo.friend-url", friendUrl);
        NodeRpcClients<ChatInternalService> chatClients = chatClientsProvider.getIfAvailable();
        NodeRpcClients.Target chatTarget = chatClients == null ? null : parseTriTarget("game.dubbo.chat-url", chatUrl);
        PlayerProfiles profiles = playerProfiles(dataSource);
        // 读不到一律抛：把读失败当成「没拉黑」「不在战斗」会放过本该拦下的一战
        JianghuDuelService.Ports ports = new JianghuDuelService.Ports() {
            @Override
            public boolean isPlayerOnline(long playerId) {
                return players.presence(playerId, Deadline.after(800)).isPresent();
            }

            @Override
            public boolean isPlayerInBattle(long playerId) {
                return players.inBattle(playerId, Deadline.after(800));
            }

            @Override
            public JianghuDuelService.SocialRelationCheck checkSocialRelations(List<Long> sideA, List<Long> sideB) {
                if (friendTarget == null) {
                    throw new IllegalStateException("friend service is not configured, see game.match.friend-enabled");
                }
                var request = com.game.proto.friend.BatchCheckSocialRelationsRequest.newBuilder()
                        .addAllSideAPlayerIds(sideA).addAllSideBPlayerIds(sideB).build();
                var reply = Deadline.after(1_800).await(friendClients.call(friendTarget, Duration.ofMillis(1500),
                        friend -> friend.batchCheckSocialRelations(request)), "friend relations");
                if (reply.getErrorMessage().getId() != 0) {
                    throw new IllegalStateException("friend relations were refused tip=" + Integer.toUnsignedString(reply.getErrorMessage().getId()));
                }
                return new JianghuDuelService.SocialRelationCheck(reply.getHasAnyBlock(), reply.getAllAreFriends());
            }

            @Override
            public JianghuDuelService.EligibilityCheck checkSceneEligibility(List<Long> sideA, List<Long> sideB, long payerId, JianghuWritTier tier) {
                return SceneDuelEligibility.check(scenes, sideA, sideB, payerId, JianghuDuelService.prepareFee(
                        config.jianghuRule().find(1).orElse(null), JianghuDuelBattleContext.newBuilder().setWritTier(tier.getNumber()).build()));
            }

            @Override
            public Map<Long, String> displayNames(List<Long> playerIds) {
                return profiles.load(playerIds, Deadline.after(1_000)).values().stream()
                        .collect(Collectors.toMap(PlayerProfiles.Profile::playerId, PlayerProfiles.Profile::name));
            }

            /** 帮会冻结在战书里，帮派恩怨只按它记：查不出来就不让下战书，当成「不是同帮小队」这一局就永远算不到两帮头上。 */
            @Override
            public JianghuDuelService.GuildSummary pureGuildOf(List<Long> members) {
                try (java.sql.Connection c = dataSource.getConnection()) {
                    long common = 0L;
                    try (java.sql.PreparedStatement ps = c.prepareStatement("SELECT guild_id FROM guild_member WHERE player_id=?")) {
                        ps.setQueryTimeout(1);
                        for (long playerId : members) {
                            ps.setObject(1, com.game.pbmysql.PbMysql.uint64(playerId));
                            try (java.sql.ResultSet rs = ps.executeQuery()) {
                                long guildId = rs.next() ? Long.parseUnsignedLong(rs.getString(1)) : 0L;
                                if (guildId == 0L || (common != 0L && common != guildId)) {
                                    return JianghuDuelService.GuildSummary.NONE;
                                }
                                common = guildId;
                            }
                        }
                    }
                    try (java.sql.PreparedStatement ps = c.prepareStatement("SELECT name FROM guild WHERE guild_id=?")) {
                        ps.setQueryTimeout(1);
                        ps.setObject(1, com.game.pbmysql.PbMysql.uint64(common));
                        try (java.sql.ResultSet rs = ps.executeQuery()) {
                            return new JianghuDuelService.GuildSummary(common, rs.next() ? rs.getString(1) : "");
                        }
                    }
                } catch (SQLException e) {
                    throw new IllegalStateException("reading the guild of a duel side failed", e);
                }
            }

            @Override
            public long launchBattle(JianghuDuelInviteView invite, JianghuDuelBattleContext duel) {
                List<Long> sideA = invite.getChallengerMembersList().stream().map(JianghuDuelMemberView::getPlayerId).toList();
                List<Long> sideB = invite.getTargetMembersList().stream().map(JianghuDuelMemberView::getPlayerId).toList();
                // 开战时才取：评分入账依赖本服务，装配期就取开局管线会绕成环
                GlobalMatchService global = globalMatch.getObject();
                return launched(global, global.reserveDirectJianghuDuel(duel, sideA, sideB));
            }

            @Override
            public void push(long playerId, String method, MessageLite body) {
                pusher.push(playerId, MessageContent.newBuilder().setMessageId(registry.requireId(MatchMethods.SERVICE, method))
                        .setSerializedMessage(body.toByteString()).build()).whenComplete((outcome, failure) -> {
                            if (failure != null) {
                                log.warn("[jianghu] pushing {} failed player={}: {}", method, Long.toUnsignedString(playerId), failure.toString());
                            }
                        });
            }

            @Override
            public void publishWorldNotice(com.game.proto.chat.PublishSystemWorldNoticeRequest request) {
                if (chatTarget == null) {
                    return;
                }
                try {
                    chatClients.call(chatTarget, Duration.ofMillis(1200),
                                    svc -> svc.publishSystemWorldNotice(request))
                            .whenComplete((resp, err) -> {
                                if (err != null) {
                                    log.warn("[jianghu] world notice rpc failed notice_id={}: {}",
                                            request.getNoticeId(), err.toString());
                                } else if (resp != null && resp.hasErrorMessage() && resp.getErrorMessage().getId() != 0) {
                                    log.warn("[jianghu] world notice rejected notice_id={} tip={}",
                                            request.getNoticeId(), resp.getErrorMessage().getId());
                                }
                            });
                } catch (RuntimeException e) {
                    log.warn("[jianghu] world notice dispatch failed notice_id={}: {}",
                            request.getNoticeId(), e.getMessage());
                }
            }
        };
        return new JianghuDuelService(() -> config.jianghuRule().find(1).orElse(null), ports, store, System::currentTimeMillis,
                () -> matchIds.nextBattleId().orElse(0L));
    }

    /** 成局已提交，去建房；同一个意图重来时拿到的是原来那一局，已经作废的按没开起来算。 */
    private static long launched(GlobalMatchService global, GlobalFormationRow formation) {
        if (formation == null || formation.getBattleId() == 0L || formation.getState() == 5) {
            throw new IllegalStateException("the launch intent is already closed");
        }
        if (formation.getState() < 4) {
            global.launchCommitted(formation);
        }
        return formation.getBattleId();
    }

    @Bean
    public MatchMethodHandler createJianghuDuelInviteHandler(JianghuDuelService service) {
        return service.clientHandlers().get(0);
    }

    @Bean
    public MatchMethodHandler confirmJianghuDuelMemberHandler(JianghuDuelService service) {
        return service.clientHandlers().get(1);
    }

    @Bean
    public MatchMethodHandler respondJianghuDuelInviteHandler(JianghuDuelService service) {
        return service.clientHandlers().get(2);
    }

    @Bean
    public MatchMethodHandler listJianghuGrudgesHandler(JianghuDuelService service) {
        return service.clientHandlers().get(3);
    }

    @Bean
    public MatchMethodHandler dismissJianghuGrudgeHandler(JianghuDuelService service) {
        return service.clientHandlers().get(4);
    }

    @Bean
    public MatchMethodHandler notifyJianghuDuelInviteHandler(JianghuDuelService service) {
        return service.clientHandlers().get(5);
    }

    @Bean
    public MatchMethodHandler notifyJianghuDuelStatusHandler(JianghuDuelService service) {
        return service.clientHandlers().get(6);
    }

    // ---- 万象残局坊 V1（575..581） ----

    @Bean
    public com.game.match.puzzle.TacticalPuzzleStore tacticalPuzzleStore(
            DataSource dataSource, RankedTables rankedTables, SchemaReady schemaReady) {
        return new com.game.match.puzzle.TacticalPuzzleStore(dataSource, System::currentTimeMillis, rankedTables);
    }

    @Bean
    public com.game.match.puzzle.TacticalPuzzleService tacticalPuzzleService(
            com.game.match.puzzle.TacticalPuzzleStore store,
            MatchIds matchIds,
            ObjectProvider<TournamentService.TextGuard> textGuard,
            GlobalMatchService global,
            RankedTables rankedTables,
            ObjectProvider<RunMode> runModeProvider,
            DataSource dataSource) {
        TournamentService.TextGuard guard = textGuardOrClosed(textGuard, runModeProvider.getIfAvailable(() -> RunMode.PROD), "tactical_puzzle");
        com.game.match.puzzle.TacticalPuzzleService.TextGuard puzzleGuard = guard == null ? null : (playerId, text) -> {
            try {
                var resp = guard.check(com.game.proto.content_guard.TextScene.TEXT_SCENE_GUILD_NAME, playerId, text);
                if (resp == null) {
                    return com.game.match.puzzle.TacticalPuzzleService.TextVerdict.UNAVAILABLE;
                }
                return resp.getVerdict() == com.game.proto.content_guard.TextVerdict.TEXT_VERDICT_PASS
                        ? com.game.match.puzzle.TacticalPuzzleService.TextVerdict.PASS
                        : com.game.match.puzzle.TacticalPuzzleService.TextVerdict.REJECT;
            } catch (RuntimeException e) {
                return com.game.match.puzzle.TacticalPuzzleService.TextVerdict.UNAVAILABLE;
            }
        };
        int dungeon = com.game.match.puzzle.TacticalPuzzleService.workshopDungeonId();
        com.game.match.puzzle.TacticalPuzzleService.BattleLauncher launcher = (actor, request, puzzle, presets) -> {
            try {
                return launched(global, global.reserveDirectTacticalPuzzle(actor, request, dungeon, puzzle, presets));
            } catch (RuntimeException e) {
                int refusal = GlobalMatchService.refusalTip(e);
                if (refusal != 0) {
                    throw new com.game.match.puzzle.TacticalPuzzleStore.StoreException(refusal, "launch refused");
                }
                throw e;
            }
        };
        PlayerProfiles profiles = playerProfiles(dataSource);
        return new com.game.match.puzzle.TacticalPuzzleService(
                store, () -> matchIds.nextBattleId().orElse(0L), puzzleGuard, launcher, rankedTables)
                .withPublicNames((playerId, deadline) -> {
                    var profile = profiles.load(List.of(playerId), deadline).get(playerId);
                    return profile == null ? "" : profile.name();
                });
    }

    @Bean
    public MatchMethodHandler listTacticalPuzzlesHandler(com.game.match.puzzle.TacticalPuzzleService service) {
        return service.clientHandlers().get(0);
    }

    @Bean
    public MatchMethodHandler getTacticalPuzzleHandler(com.game.match.puzzle.TacticalPuzzleService service) {
        return service.clientHandlers().get(1);
    }

    @Bean
    public MatchMethodHandler saveTacticalPuzzleDraftHandler(com.game.match.puzzle.TacticalPuzzleService service) {
        return service.clientHandlers().get(2);
    }

    @Bean
    public MatchMethodHandler deleteTacticalPuzzleHandler(com.game.match.puzzle.TacticalPuzzleService service) {
        return service.clientHandlers().get(3);
    }

    @Bean
    public MatchMethodHandler startTacticalPuzzleBattleHandler(com.game.match.puzzle.TacticalPuzzleService service) {
        return service.clientHandlers().get(4);
    }

    @Bean
    public MatchMethodHandler likeTacticalPuzzleHandler(com.game.match.puzzle.TacticalPuzzleService service) {
        return service.clientHandlers().get(5);
    }

    @Bean
    public MatchMethodHandler getTacticalPuzzleSolutionReplayHandler(com.game.match.puzzle.TacticalPuzzleService service) {
        return service.clientHandlers().get(6);
    }

    // ---- 局外人观战交流 ----

    @Bean
    public SpectateChatHub spectateChatHub(RedissonClient redis, RedisKeys redisKeys) {
        return new SpectateChatHub(SpectateChatHub.Config.DEFAULT, redis, redisKeys);
    }

    @Bean
    public SpectateChatService spectateChatService(SpectateRooms rooms, SpectateChatHub hub, ObjectProvider<TournamentService.TextGuard> textGuard,
                                                   DataSource dataSource, ObjectProvider<RunMode> runModeProvider) {
        TournamentService.TextGuard guard = textGuardOrClosed(textGuard, runModeProvider.getIfAvailable(() -> RunMode.PROD), "spectate-chat");
        PlayerProfiles profiles = playerProfiles(dataSource);
        return new SpectateChatService(rooms, hub, guard == null ? null : guard::check, (playerId, deadline) -> {
            PlayerProfiles.Profile profile = profiles.load(List.of(playerId), deadline).get(playerId);
            return profile == null ? "" : profile.name();
        }, System::currentTimeMillis);
    }

    @Bean
    public MatchMethodHandler sendBattleSpectateChatHandler(com.game.match.spectate.SpectateChatService service) {
        return service.clientHandlers().get(0);
    }

    @Bean
    public MatchMethodHandler pullBattleSpectateChatHandler(com.game.match.spectate.SpectateChatService service) {
        return service.clientHandlers().get(1);
    }
}
