package com.game.guild.war;

import static com.game.guild.war.GuildWarH2.GUILD_A;
import static com.game.guild.war.GuildWarH2.GUILD_B;
import static com.game.guild.war.GuildWarH2.HOUR_MS;
import static com.game.guild.war.GuildWarH2.NOW;
import static com.game.guild.war.GuildWarH2.WEEK;
import static com.game.guild.war.GuildWarH2.ZONE;
import static com.game.proto.guild.GuildWarBattleKind.GUILD_WAR_BATTLE_KIND_BOUNTY_HUNT;
import static com.game.proto.guild.GuildWarBattleKind.GUILD_WAR_BATTLE_KIND_FIELD_ROAD;
import static com.game.proto.guild.GuildWarBattleKind.GUILD_WAR_BATTLE_KIND_GARRISON_SIEGE;
import static com.game.proto.guild.GuildWarBattleKind.GUILD_WAR_BATTLE_KIND_LEYLINE_PVP;
import static com.game.proto.guild.GuildWarBattleKind.GUILD_WAR_BATTLE_KIND_PANEL_PVP;
import static com.game.proto.guild.GuildWarBountyStatus.GUILD_WAR_BOUNTY_STATUS_ACTIVE;
import static com.game.proto.guild.GuildWarBountyStatus.GUILD_WAR_BOUNTY_STATUS_ESCROW_FAILED;
import static com.game.proto.guild.GuildWarBountyStatus.GUILD_WAR_BOUNTY_STATUS_ESCROW_PENDING;
import static com.game.proto.guild.GuildWarBountyStatus.GUILD_WAR_BOUNTY_STATUS_TORN_BY_TARGET;
import static com.game.proto.guild.GuildWarTargetKind.GUILD_WAR_TARGET_KIND_BOUNTY;
import static com.game.proto.guild.GuildWarTargetKind.GUILD_WAR_TARGET_KIND_FIELD_PLAYER;
import static com.game.proto.guild.GuildWarTargetKind.GUILD_WAR_TARGET_KIND_LEYLINE_GARRISON;
import static com.game.proto.guild.GuildWarTargetKind.GUILD_WAR_TARGET_KIND_QUICK_AUTO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.game.common.deadline.Deadline;
import com.game.common.player.PlayerProfiles.Profile;
import com.game.common.time.GameDay;
import com.game.common.zone.MergedZoneResolver;
import com.game.guild.asset.AssetOp;
import com.game.guild.asset.AssetOpProcessor;
import com.game.guild.asset.AssetOpProcessor.Processed;
import com.game.guild.asset.AssetOpStatus;
import com.game.guild.asset.DeliveryOrigin;
import com.game.guild.rules.GuildRoles;
import com.game.guild.rules.GuildTips;
import com.game.guild.store.GuildData;
import com.game.guild.war.GuildWarH2.Fight;
import com.game.guild.war.GuildWarService.GarrisonSnapshots;
import com.game.guild.war.GuildWarService.GuildLookup;
import com.game.guild.war.GuildWarService.MatchLauncher;
import com.game.guild.war.GuildWarService.Ports;
import com.game.guild.war.GuildWarService.RecommendedChannel;
import com.game.guild.war.GuildWarService.SceneLocation;
import com.game.guild.war.GuildWarService.SceneLocator;
import com.game.guild.war.GuildWarService.Team;
import com.game.guild.war.GuildWarStore.GarrisonRow;
import com.game.guild.war.GuildWarStore.SettleStaleException;
import com.game.proto.BattleActivityContext;
import com.game.proto.BattlePetSnapshot;
import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.BattleSettlementData;
import com.game.proto.CaptureGarrisonSnapshotResponse;
import com.game.proto.GuildWarBattleContext;
import com.game.proto.TipInfoMessage;
import com.game.proto.TransactionType;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.game.proto.contracts.kafka.BattleResultTeam;
import com.game.proto.eBattleActivityKind;
import com.game.proto.eBattleOutcome;
import com.game.proto.guild.*;
import com.game.proto.match.ActivityBattleReject;
import com.game.proto.match.MatchMode;
import com.game.table.ConfigTables;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 帮战服务：真仓储（H2）加真配表，撮合、场景、组队这些外部系统是假的。奖惩数值见 {@code GuildWarRulesTest}，参战名单见 {@code GuildWarRosterTest}。 */
final class GuildWarServiceTest {

    static final ConfigTables TABLES = ConfigTables.load(Files.isDirectory(Path.of("../config-data/tables"))
            ? Path.of("../config-data/tables") : Path.of("config-data/tables"));
    private static final long GUILD_C = 1003L;
    /** 在 2 区，只有帮主 401；库里没有它的行，要用的用例自己插。 */
    private static final long GUILD_OTHER_ZONE = 1004L;
    /** 普通野外图。 */
    private static final int FIELD = 5;
    /** 二号灵脉所在的图；NOW 那个钟点的金脉也是二号。 */
    private static final int LEYLINE_2_SCENE = 34;
    private static final long NEW_BATTLE = 880_001L;
    private static final eBattleOutcome ATTACKER_WINS = eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN;
    private static final eBattleOutcome DEFENDER_WINS = eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN;

    private record Sent(GuildWarAlertS2C alert, List<Long> recipients) {
    }

    private record Delivered(AssetOp op, DeliveryOrigin origin) {
    }

    private final GuildWarH2 war = new GuildWarH2();
    private final AtomicLong now = new AtomicLong(NOW);
    private final AtomicLong lastId = new AtomicLong(50_000);
    private final List<GuildData> guilds = List.of(guildData(GUILD_A, ZONE, 101, 102), guildData(GUILD_B, ZONE, 201, 202),
            guildData(GUILD_C, ZONE, 301, 302), guildData(GUILD_OTHER_ZONE, ZONE + 1, 401));

    /** 此刻读不到的外部系统。 */
    private final Set<String> down = new HashSet<>();
    /** 在线的人各在哪；不在里面就是离线。 */
    private final Map<Long, SceneLocation> scenes = new HashMap<>();
    private final Map<Long, Long> battles = new HashMap<>();
    private final Map<Long, Team> teams = new HashMap<>();
    /** 缺省 30 级；0 = 读不到。 */
    private final Map<Long, Integer> levels = new HashMap<>();
    private final Set<Set<Long>> friends = new HashSet<>();
    private MergedZoneResolver zones = MergedZoneResolver.of(Map.of());
    private com.game.proto.match.StartGuildWarBattleResponse matchReply =
            com.game.proto.match.StartGuildWarBattleResponse.newBuilder().setBattleId(NEW_BATTLE).build();
    private Function<Long, Optional<CaptureGarrisonSnapshotResponse>> capture = id -> Optional.of(captured(snapshotOf(id)));
    private Function<AssetOp, Processed> delivery = op -> new Processed(null, false, AssetOpStatus.PENDING);
    /** 结算里查昵称在读完依据之后、开事务之前：借它插进另一局的写。 */
    private Runnable duringNameLookup = () -> {
    };

    private final List<com.game.proto.match.StartGuildWarBattleRequest> launches = new ArrayList<>();
    private final List<Long> captures = new ArrayList<>();
    private final List<Sent> alerts = new ArrayList<>();
    private final List<Long> updatedGuilds = new ArrayList<>();
    private final List<Long> digests = new ArrayList<>();
    private final List<Delivered> deliveries = new ArrayList<>();

    private final MatchLauncher match = (request, d) -> {
        launches.add(request);
        return matchReply;
    };
    private final GarrisonSnapshots garrison = (player, d) -> {
        captures.add(player);
        return capture.apply(player);
    };
    private final AssetOpProcessor assetLoop = (op, origin, budget) -> {
        deliveries.add(new Delivered(op, origin));
        return CompletableFuture.completedFuture(delivery.apply(op));
    };
    private final GuildWarService service = service(match, garrison, assetLoop);

    @BeforeEach
    void thirdGuild() {
        war.db.guild(GUILD_C, ZONE, 301);
        war.db.member(GUILD_C, 302, GuildRoles.MEMBER, 0, NOW);
    }

    @AfterEach
    void close() throws SQLException {
        war.close();
    }

    private static GuildData guildData(long guildId, int zoneId, long leader, long... members) {
        List<GuildData.Member> all = new ArrayList<>(List.of(new GuildData.Member(leader, GuildRoles.LEADER, 1L, 1L, 400L, 400L)));
        for (long member : members) {
            all.add(new GuildData.Member(member, GuildRoles.MEMBER, 1L, 1L, 0L, 0L));
        }
        return new GuildData(guildId, "guild-" + guildId, leader, 1, "", 1L, 50, zoneId, 0L, 0L, all);
    }

    private GuildWarService service(MatchLauncher launcher, GarrisonSnapshots snapshots, AssetOpProcessor loop) {
        GuildLookup lookup = new GuildLookup() {
            @Override
            public Optional<GuildData> findByPlayer(long playerId, Deadline d) {
                return guilds.stream().filter(guild -> guild.hasMember(playerId)).findFirst();
            }

            @Override
            public Optional<GuildData> findByGuildId(long guildId, Deadline d) {
                return guilds.stream().filter(guild -> guild.guildId() == guildId).findFirst();
            }
        };
        SceneLocator locator = new SceneLocator() {
            @Override
            public Map<Long, SceneLocation> locate(int zoneId, Collection<Long> playerIds, Deadline d) {
                return found("scenes", scenes, playerIds);
            }

            @Override
            public RecommendedChannel recommendedChannel(int zoneId, int sceneConfigId) {
                return new RecommendedChannel(9_000L + sceneConfigId, 2);
            }
        };
        Ports ports = new Ports(lookup, launcher, (players, d) -> found("teams", teams, players),
                (player, other, d) -> {
                    requireUp("friends");
                    return friends.contains(Set.of(player, other));
                },
                (players, d) -> found("battles", battles, players), locator,
                (players, d) -> found("online", scenes, players).keySet(), snapshots, (players, d) -> profiles(players), () -> zones,
                (alert, recipients) -> alerts.add(new Sent(alert, List.copyOf(recipients))),
                (guildId, participants) -> updatedGuilds.add(guildId), digests::addAll, loop);
        return new GuildWarService(war.store, ports, () -> TABLES, () -> {
            requireUp("ids");
            return lastId.incrementAndGet();
        }, now::get, Duration.ofSeconds(10));
    }

    private void requireUp(String port) {
        if (down.contains(port)) {
            throw new IllegalStateException(port + " cannot be read");
        }
    }

    private <V> Map<Long, V> found(String port, Map<Long, V> all, Collection<Long> players) {
        requireUp(port);
        Map<Long, V> found = new HashMap<>(all);
        found.keySet().retainAll(players);
        return found;
    }

    private Map<Long, Profile> profiles(Collection<Long> players) {
        duringNameLookup.run();
        Map<Long, Profile> found = new HashMap<>();
        for (long id : players) {
            int level = levels.getOrDefault(id, 30);
            if (level > 0) {
                found.put(id, new Profile(id, "p" + id, level, 0, 0, "", ZONE));
            }
        }
        return found;
    }

    // ================================================================ 造场面

    private static Deadline d() {
        return Deadline.after(30_000);
    }

    private void standAt(int sceneConfigId, long sceneId, long... players) {
        for (long id : players) {
            scenes.put(id, new SceneLocation(sceneConfigId, 1, sceneId, ZONE));
        }
    }

    private void openChallenge(long playerId) throws SQLException {
        war.store.updateStance(playerId, ZONE, WEEK, false, true, false, NOW, 60);
    }

    /** 201 刚在一局里打赢 101：本帮从此有了过节。 */
    private void beatenBy201() throws SQLException {
        Fight lost = war.fight(6001);
        lost.outcome = DEFENDER_WINS;
        lost.settle();
    }

    private static BattlePlayerSnapshot snapshotOf(long playerId) {
        return BattlePlayerSnapshot.newBuilder().setPlayerId(playerId).setPlayerName("p" + playerId).setLevel(42).setAppearanceId("look")
                .addPets(BattlePetSnapshot.newBuilder().setPetName("pet").setPetTableId(7)).build();
    }

    private static CaptureGarrisonSnapshotResponse captured(BattlePlayerSnapshot snapshot) {
        return CaptureGarrisonSnapshotResponse.newBuilder().setSnapshot(snapshot).build();
    }

    /** 仿照资产指令的终结事务：扣款有了结论，追杀令同时转成对应的状态。 */
    private Function<AssetOp, Processed> escrowEnds(AssetOpStatus result, GuildWarBountyStatus bountyStatus) {
        return op -> {
            war.db.update("UPDATE guild_war_bounty SET status = ? WHERE escrow_op_id = ?", bountyStatus.getNumber(), op.opId());
            return new Processed(null, true, result);
        };
    }

    private static GuildWarBattleContext.Builder fought(GuildWarBattleKind kind, List<Long> attackers, List<Long> defenders) {
        return GuildWarBattleContext.newBuilder().setWarBattleKind(kind.getNumber()).setZoneId(ZONE).setAttackerGuildId(GUILD_A)
                .setDefenderGuildId(GUILD_B).addAllAttackerPlayerIds(attackers).addAllDefenderPlayerIds(defenders);
    }

    /** 一局的结果事件：队伍名单按角色号升序，双方都有效对抗过。 */
    private BattleResultEvent ended(long battleId, eBattleOutcome outcome, GuildWarBattleContext.Builder context, Long... fled) {
        BattleResultEvent.Builder event = BattleResultEvent.newBuilder().setBattleId(battleId).setOutcome(outcome).setTotalRounds(5)
                .setFinishedAtMs(now.get()).addAllFledPlayerIds(List.of(fled))
                .setActivityContext(BattleActivityContext.newBuilder().setKind(eBattleActivityKind.BATTLE_ACTIVITY_KIND_GUILD_WAR).setGuildWar(context));
        List<List<Long>> sides = List.of(context.getAttackerPlayerIdsList(), context.getDefenderPlayerIdsList());
        for (int team = 0; team < sides.size(); team++) {
            event.addTeams(BattleResultTeam.newBuilder().setTeamIndex(team).addAllPlayerIds(sides.get(team).stream().sorted().toList()));
            sides.get(team).forEach(id -> event.addSettlements(BattleSettlementData.newBuilder().setPlayerId(id).setTotalRounds(5)
                    .setManualActionRounds(3).setEffectiveCombatContribution(true)));
        }
        return event.build();
    }

    private BattleResultEvent duel(long battleId, eBattleOutcome outcome) {
        return ended(battleId, outcome, fought(GUILD_WAR_BATTLE_KIND_PANEL_PVP, List.of(101L), List.of(201L)));
    }

    // ================================================================ 请求

    private GetGuildWarOverviewResponse overview(long playerId) {
        return service.getGuildWarOverview(playerId, GetGuildWarOverviewRequest.getDefaultInstance(), d());
    }

    private RegisterGuildWarGarrisonResponse garrison(long playerId, int action, long target) {
        return service.registerGuildWarGarrison(playerId,
                RegisterGuildWarGarrisonRequest.newBuilder().setAction(action).setTargetPlayerId(target).build(), d());
    }

    private StartGuildWarBattleResponse start(long playerId, GuildWarTargetKind kind, Consumer<StartGuildWarBattleRequest.Builder> target) {
        StartGuildWarBattleRequest.Builder request = StartGuildWarBattleRequest.newBuilder().setTargetKind(kind);
        target.accept(request);
        return service.startGuildWarBattle(playerId, request.build(), d());
    }

    private StartGuildWarBattleResponse meet(long playerId, long target) {
        return start(playerId, GUILD_WAR_TARGET_KIND_FIELD_PLAYER, b -> b.setTargetPlayerId(target));
    }

    private static PostGuildWarBountyRequest bountyOn(long target) {
        return PostGuildWarBountyRequest.newBuilder().setTargetPlayerId(target)
                .setTier(GuildWarBountyTier.GUILD_WAR_BOUNTY_TIER_NORMAL_SILVER).build();
    }

    private PostGuildWarBountyResponse post(long playerId, long target) {
        return service.postGuildWarBounty(playerId, bountyOn(target), d());
    }

    private TrackGuildWarBountyResponse track(long playerId, long bountyId) {
        return service.trackGuildWarBounty(playerId, TrackGuildWarBountyRequest.newBuilder().setBountyId(bountyId).build(), d());
    }

    private GetGuildWarBattleResultResponse result(long playerId, long battleId) {
        return service.getGuildWarBattleResult(playerId, GetGuildWarBattleResultRequest.newBuilder().setBattleId(battleId).build(), d());
    }

    private List<FieldWarTargetBrief> inspect(long playerId, Long... nearby) {
        return service.inspectFieldWarTargets(playerId, InspectFieldWarTargetsRequest.newBuilder().addAllPlayerIds(List.of(nearby)).build(), d())
                .getTargetsList();
    }

    private IssueGuildWarFeudResponse issueFeud(long playerId, long targetGuild) {
        return service.issueGuildWarFeud(playerId, IssueGuildWarFeudRequest.newBuilder().setTargetGuildId(targetGuild).build(), d());
    }

    private RespondGuildWarFeudResponse acceptFeud(long playerId, long feudId) {
        return service.respondGuildWarFeud(playerId, RespondGuildWarFeudRequest.newBuilder().setFeudId(feudId).setAccept(true).build(), d());
    }

    private SetGuildWarStanceResponse stance(long playerId, Consumer<SetGuildWarStanceRequest.Builder> change) {
        SetGuildWarStanceRequest.Builder request = SetGuildWarStanceRequest.newBuilder();
        change.accept(request);
        return service.setGuildWarStance(playerId, request.build(), d());
    }

    private List<Sent> alertsOf(GuildWarAlertKind kind) {
        return alerts.stream().filter(sent -> sent.alert().getKind() == kind).toList();
    }

    private Sent onlyAlert(GuildWarAlertKind kind) {
        assertThat(alertsOf(kind)).as(kind.name()).hasSize(1);
        return alertsOf(kind).get(0);
    }

    // ================================================================ 总览

    @Test
    void 总览_灵脉金脉战绩与周重置一页带齐_没帮会的回提示码() throws SQLException {
        war.occupy(2, GUILD_B, 600);
        war.fight(7001).settle();

        GetGuildWarOverviewResponse page = overview(101);

        assertThat(page.getLeylinesList()).extracting(GuildWarLeylineView::getLeylineId, GuildWarLeylineView::getOwnerGuildId,
                GuildWarLeylineView::getOwnerGuildName, GuildWarLeylineView::getIsGoldLeyline, GuildWarLeylineView::getRecommendedChannelNo)
                .containsExactly(tuple(1, 0L, "", false, 2), tuple(2, GUILD_B, "guild-1002", true, 2), tuple(3, 0L, "", false, 2));
        assertThat(page.getGoldLeylineEndsAtMs()).isEqualTo(1_700_002_800_000L);
        assertThat(page.getNextWeeklyResetMs()).isEqualTo(GameDay.nextWeeklyResetMillis(NOW));
        assertThat(page.getMyStance().getMyWeeklyMerit()).isEqualTo(30);
        assertThat(page.getMyStance().getMyBountyPayoutLimit()).isEqualTo(5);
        assertThat(page.getContributionBalance()).isEqualTo(400);
        assertThat(page.getBannerHonor().getWeeklyMvpsList()).containsExactly("p101");
        assertThat(page.getBannerHonor().getFirstWinPlayerIdsList()).containsExactly(101L);
        assertThat(page.getRecentLogsList()).singleElement().satisfies(log -> assertThat(log.getSelfParticipated()).isTrue());
        assertThat(overview(999).getErrorMessage().getId()).isEqualTo(GuildTips.NOT_IN_GUILD);
    }

    @Test
    void 总览_有一处读不到就整页报错_只有挂牌者的队伍人数可以缺() throws SQLException {
        openChallenge(201);
        standAt(FIELD, 7_001, 201);
        teams.put(201L, new Team(201, List.of(201L, 202L)));
        for (String port : List.of("battles", "scenes", "online")) {
            down.add(port);
            assertThatThrownBy(() -> overview(101)).as(port).isInstanceOf(IllegalStateException.class);
            down.clear();
        }
        assertThat(overview(101).getLiveTargetsList()).extracting(GuildWarLiveTargetView::getPlayerId, GuildWarLiveTargetView::getPartySize)
                .containsExactly(tuple(201L, 2));
        down.add("teams");
        assertThat(overview(101).getLiveTargetsList()).extracting(GuildWarLiveTargetView::getPartySize).containsExactly(0);
    }

    @Test
    void 仇敌录_能不能发追杀令事先告诉_不用点了才被拒() throws SQLException {
        beatenBy201();
        assertThat(overview(101).getEnemiesList()).singleElement().satisfies(enemy -> {
            assertThat(List.of(enemy.getPlayerId(), enemy.getVictimPlayerId())).containsExactly(201L, 101L);
            assertThat(enemy.getCanPostBounty()).isTrue();
        });
        assertThat(overview(102).getEnemies(0).getBlockedTipId()).as("没在场的成员").isEqualTo(GuildTips.RANK_TOO_LOW);
        war.activeBounty(601, 101, 201);
        assertThat(overview(101).getEnemies(0).getBlockedTipId()).isEqualTo(GuildTips.WAR_BOUNTY_ALREADY_ACTIVE);
    }

    // ================================================================ 战意与守旗阵

    @Test
    void 切和平_野外正在打的不许_刚打完要等冷却_人在主城立刻生效() throws SQLException {
        standAt(FIELD, 7_001, 101);
        battles.put(101L, 5L);
        assertThat(stance(101, b -> b.setSetPeaceMode(true)).getErrorMessage().getId()).isEqualTo(GuildTips.WAR_PEACE_COOLDOWN);
        battles.clear();
        war.fight(7001).settle();
        assertThat(stance(101, b -> b.setSetPeaceMode(true)).getErrorMessage().getId()).isEqualTo(GuildTips.WAR_PEACE_COOLDOWN);
        assertThat(stance(101, b -> b.setSetOpenChallenge(true)).getMyStance().getOpenChallenge()).isTrue();

        standAt(GuildWarRules.SAFE_ZONE_SCENE_ID, 7_003, 101);
        GuildWarStanceView peace = stance(101, b -> b.setSetPeaceMode(true)).getMyStance();
        assertThat(peace.getPeaceMode()).isTrue();
        assertThat(peace.getOpenChallenge()).as("和平时不挂牌迎战").isFalse();
        assertThat(peace.getMyWeeklyMerit()).as("回包是整块，别的项不能变 0").isEqualTo(30);
        assertThat(peace.getMyBountyPayoutLimit()).isEqualTo(5);
    }

    @Test
    void 守旗阵登记_展示取自场景抓拍_冷却内不再去抓拍_只能登记自己() {
        RegisterGuildWarGarrisonResponse mine = garrison(101, 1, 0);
        assertThat(mine.getGarrisonSlotsList()).extracting(GuildWarGarrisonSlotView::getPlayerId, GuildWarGarrisonSlotView::getPlayerName,
                GuildWarGarrisonSlotView::getLevel, GuildWarGarrisonSlotView::getPetName, GuildWarGarrisonSlotView::getPetTableId)
                .containsExactly(tuple(101L, "p101", 42, "pet", 7));
        assertThat(mine.getNextRefreshAtMs()).isEqualTo(NOW + 60_000);
        assertThat(garrison(101, 1, 0).getErrorMessage().getId()).isEqualTo(GuildTips.WAR_GARRISON_COOLDOWN);
        assertThat(captures).containsExactly(101L);
        assertThat(garrison(101, 1, 102).getErrorMessage().getId()).isEqualTo(GuildTips.NO_PERMISSION);
        assertThat(garrison(101, 9, 0).getErrorMessage().getId()).isEqualTo(GuildTips.NO_PERMISSION);
        assertThat(garrison(101, 2, 0).getGarrisonSlotsList()).isEmpty();
    }

    @Test
    void 守旗阵登记_没拍成的一个都不入库() {
        capture = id -> Optional.empty();
        assertThat(garrison(101, 1, 0).getErrorMessage().getId()).as("此刻没有场景持有他").isEqualTo(GuildTips.BUSY_RETRY);
        capture = id -> Optional.of(CaptureGarrisonSnapshotResponse.newBuilder().setErrorMessage(TipInfoMessage.newBuilder().setId(77)).build());
        assertThat(garrison(101, 1, 0).getErrorMessage().getId()).as("场景自己给的提示码原样转").isEqualTo(77);
        List<Function<Long, Optional<CaptureGarrisonSnapshotResponse>>> broken = List.of(
                id -> {
                    throw new IllegalStateException("scene is down");
                },
                id -> Optional.of(captured(snapshotOf(202))),
                id -> Optional.of(captured(snapshotOf(id).toBuilder().setPlayerName("x".repeat(GuildWarService.MAX_GARRISON_SNAPSHOT_BYTES)).build())));
        for (var failure : broken) {
            capture = failure;
            assertThat(garrison(101, 1, 0).getErrorMessage().getId()).isEqualTo(GuildTips.WAR_SERVICE_BUSY);
        }
        assertThat(war.db.count("guild_war_garrison")).isZero();
    }

    // ================================================================ 开战

    @Test
    void 当面开战_全队一起上_名单与灵脉由服务端定_客户端塞来的灵脉号追杀令号不采信() throws SQLException {
        standAt(FIELD, 7_001, 101, 102, 201);
        teams.put(101L, new Team(101, List.of(101L, 102L)));
        StartGuildWarBattleResponse road = start(101, GUILD_WAR_TARGET_KIND_FIELD_PLAYER,
                b -> b.setTargetPlayerId(201).setLeylineId(1).setBountyId(999).setClientRequestId(66));
        assertThat(road.getBattleId()).isEqualTo(NEW_BATTLE);
        assertThat(road.getWarBattleKind()).isEqualTo(GUILD_WAR_BATTLE_KIND_FIELD_ROAD);
        assertThat(launches.get(0).getMatchMode()).isEqualTo(MatchMode.MATCH_MODE_GUILD_WAR_PVP_VALUE);
        assertThat(launches.get(0).getRequestId()).as("撮合按它判重").isEqualTo(66);
        assertThat(launches.get(0).getAttackerPlayerIdsList()).containsExactly(101L, 102L);
        assertThat(launches.get(0).getDefenderPlayerIdsList()).containsExactly(201L);
        GuildWarBattleContext onRoad = launches.get(0).getActivityContext().getGuildWar();
        assertThat(onRoad.getAttackerPlayerIdsList()).as("次序冻结给结算认首人").containsExactly(101L, 102L);
        assertThat(onRoad.getFrenzyStartRound()).as("决胜煞气的起算回合取自帮战规则表").isPositive()
                .isEqualTo(TABLES.guildWarRule().find(GuildWarRules.RULE_ROW_ID).orElseThrow().getFrenzyStartRound());
        assertThat(onRoad.getLeylineId()).isZero();
        assertThat(onRoad.getBountyId()).isZero();

        war.occupy(2, GUILD_B, 600);
        now.incrementAndGet(); // 占领那一刻的警报说的是上一任主人
        standAt(LEYLINE_2_SCENE, 7_002, 101, 102, 201);
        meet(101, 201);
        GuildWarBattleContext onLeyline = launches.get(1).getActivityContext().getGuildWar();
        assertThat(onLeyline.getWarBattleKind()).isEqualTo(GUILD_WAR_BATTLE_KIND_LEYLINE_PVP.getNumber());
        assertThat(onLeyline.getLeylineId()).isEqualTo(2);
        assertThat(onLeyline.getGoldLeylineBonus()).isTrue();
        meet(101, 201);
        Sent siege = onlyAlert(GuildWarAlertKind.GUILD_WAR_ALERT_KIND_LEYLINE_UNDER_SIEGE);
        assertThat(siege.recipients()).as("一分钟一次，只告诉灵脉的主人").containsExactly(201L, 202L);
        assertThat(siege.alert().getBannerHpPercent()).isEqualTo(60);
        assertThat(overview(201).getLeylines(1).getUnderSiege()).isTrue();
        now.addAndGet(120_000);
        assertThat(overview(201).getLeylines(1).getUnderSiege()).as("两分钟后不再显示正被攻打").isFalse();
    }

    @Test
    void 开战撞上正在打的人_带回那一局的号供观战() {
        standAt(FIELD, 7_001, 101, 201);
        matchReply = com.game.proto.match.StartGuildWarBattleResponse.newBuilder()
                .setReject(ActivityBattleReject.ACTIVITY_BATTLE_REJECT_MEMBER_IN_BATTLE).setOffenderPlayerId(201).setOffenderBattleId(990_777).build();
        StartGuildWarBattleResponse late = meet(101, 201);
        assertThat(late.getErrorMessage().getId()).isEqualTo(GuildTips.WAR_TARGET_IN_BATTLE);
        assertThat(List.of(late.getOffenderPlayerId(), late.getOffenderBattleId())).containsExactly(201L, 990_777L);

        battles.put(101L, 770L);
        StartGuildWarBattleResponse self = meet(101, 201);
        assertThat(List.of(self.getOffenderPlayerId(), self.getOffenderBattleId())).containsExactly(101L, 770L);
        assertThat(launches).hasSize(1);
    }

    @Test
    void 开战要的事实读不到就不开局() {
        standAt(FIELD, 7_001, 101, 201);
        down.add("teams");
        assertThat(meet(101, 201).getErrorMessage().getId()).isEqualTo(GuildTips.WAR_SERVICE_BUSY);
        down.clear();
        for (String port : List.of("battles", "scenes")) {
            down.add(port);
            assertThatThrownBy(() -> meet(101, 201)).as(port).isInstanceOf(IllegalStateException.class);
            down.clear();
        }
        levels.put(201L, 0);
        assertThat(meet(101, 201).getErrorMessage().getId()).as("对方等级读不到").isEqualTo(GuildTips.WAR_SERVICE_BUSY);
        levels.clear();
        StartGuildWarBattleRequest request = StartGuildWarBattleRequest.newBuilder().setTargetKind(GUILD_WAR_TARGET_KIND_FIELD_PLAYER)
                .setTargetPlayerId(201).build();
        assertThat(service(null, garrison, assetLoop).startGuildWarBattle(101, request, d()).getErrorMessage().getId())
                .isEqualTo(GuildTips.WAR_SERVICE_BUSY);
        assertThat(launches).isEmpty();
        matchReply = null;
        assertThat(meet(101, 201).getErrorMessage().getId()).as("撮合没有答复").isEqualTo(GuildTips.WAR_SERVICE_BUSY);
    }

    @Test
    void 一键开战_先找能打的活人_都打不成就去攻旗并绕开自家灵脉() throws SQLException {
        war.occupy(2, GUILD_A, 600);
        openChallenge(201);
        openChallenge(202);
        standAt(FIELD, 7_001, 101, 202); // 201 挂了牌但不在线
        battles.put(202L, 5L);
        start(101, GUILD_WAR_TARGET_KIND_QUICK_AUTO, b -> { });
        com.game.proto.match.StartGuildWarBattleRequest siege = launches.get(0);
        assertThat(siege.getMatchMode()).isEqualTo(MatchMode.MATCH_MODE_GUILD_WAR_SIEGE_VALUE);
        assertThat(siege.getActivityContext().getGuildWar().getLeylineId()).isEqualTo(1);
        assertThat(siege.getBattleConfigId()).as("无主灵脉由守卫副本镇守").isEqualTo(401);
        assertThat(siege.getDefenderPlayerIdsCount() + siege.getAiDefenderSnapshotsCount()).isZero();

        battles.clear();
        war.db.update("UPDATE guild_war_player_state SET protect_until_ms = ? WHERE player_id = 202", NOW + 1);
        start(101, GUILD_WAR_TARGET_KIND_QUICK_AUTO, b -> { });
        assertThat(launches.get(1).getMatchMode()).as("战后保护中的跳过").isEqualTo(MatchMode.MATCH_MODE_GUILD_WAR_SIEGE_VALUE);
        now.set(NOW + 1);
        start(101, GUILD_WAR_TARGET_KIND_QUICK_AUTO, b -> { });
        assertThat(launches.get(2).getDefenderPlayerIdsList()).containsExactly(202L);
        assertThat(launches.get(2).getActivityContext().getGuildWar().getWarBattleKind()).isEqualTo(GUILD_WAR_BATTLE_KIND_PANEL_PVP.getNumber());

        assertThat(start(101, GUILD_WAR_TARGET_KIND_LEYLINE_GARRISON, b -> b.setLeylineId(2)).getErrorMessage().getId())
                .isEqualTo(GuildTips.WAR_SAME_GUILD);
        assertThat(start(101, GUILD_WAR_TARGET_KIND_LEYLINE_GARRISON, b -> b.setLeylineId(9)).getErrorMessage().getId())
                .isEqualTo(GuildTips.WAR_LEYLINE_NOT_FOUND);
    }

    @Test
    void 攻旗_守旗阵按槽位上三名由电脑操作_坏掉的快照让后面的补上() throws SQLException {
        war.occupy(2, GUILD_B, 600);
        war.db.member(GUILD_B, 203, GuildRoles.MEMBER, 0, NOW);
        war.db.member(GUILD_B, 204, GuildRoles.MEMBER, 0, NOW);
        for (long id = 201; id <= 204; id++) {
            byte[] payload = id == 202 ? new byte[] {(byte) 0xff} : snapshotOf(id).toByteArray();
            war.store.registerGarrison(ZONE, WEEK, new GarrisonRow(GUILD_B, 0, id, "p" + id, 42, "", "", 0, payload, NOW), NOW, 5, 60);
        }
        start(101, GUILD_WAR_TARGET_KIND_LEYLINE_GARRISON, b -> b.setLeylineId(2));
        assertThat(launches.get(0).getBattleConfigId()).isEqualTo(1);
        assertThat(launches.get(0).getAiDefenderSnapshotsList()).extracting(BattlePlayerSnapshot::getPlayerId, BattlePlayerSnapshot::getTeamIndex,
                BattlePlayerSnapshot::getAiControlled).containsExactly(tuple(201L, 1, true), tuple(203L, 1, true), tuple(204L, 1, true));
        assertThat(launches.get(0).getActivityContext().getGuildWar().getDefenderGuildId()).isEqualTo(GUILD_B);
    }

    // ================================================================ 追杀令

    @Test
    void 发追杀令_扣款当场到账就转追杀中_追踪只提醒目标本人_读不到位置不花冷却() throws SQLException {
        beatenBy201();
        delivery = escrowEnds(AssetOpStatus.APPLIED, GUILD_WAR_BOUNTY_STATUS_ACTIVE);
        GuildWarBountyView posted = post(101, 201).getBounty();
        assertThat(posted.getStatus()).isEqualTo(GUILD_WAR_BOUNTY_STATUS_ACTIVE);
        assertThat(posted.getRewardSilver()).isEqualTo(GuildWarH2.ESCROW_SILVER);
        assertThat(deliveries).singleElement().satisfies(sent -> {
            assertThat(sent.origin()).isEqualTo(DeliveryOrigin.SYNC);
            assertThat(sent.op().txType()).isEqualTo(TransactionType.TX_GUILD_BOUNTY_ESCROW_VALUE);
        });

        standAt(FIELD, 7_001, 201);
        down.add("scenes");
        assertThatThrownBy(() -> track(102, posted.getBountyId())).isInstanceOf(IllegalStateException.class);
        down.clear();
        TrackGuildWarBountyResponse found = track(102, posted.getBountyId());
        assertThat(List.of(found.getSceneId(), found.getNextTrackAtMs())).containsExactly(7_001L, NOW + 15_000);
        assertThat(onlyAlert(GuildWarAlertKind.GUILD_WAR_ALERT_KIND_PURSUER_ENTERED_MAP).recipients()).containsExactly(201L);
        assertThat(track(102, posted.getBountyId()).getErrorMessage().getId()).isEqualTo(GuildTips.WAR_TRACK_COOLDOWN);

        standAt(GuildWarRules.SAFE_ZONE_SCENE_ID, 7_003, 201);
        TrackGuildWarBountyResponse hidden = track(101, posted.getBountyId());
        assertThat(hidden.getInSafeZone()).isTrue();
        assertThat(hidden.getSceneId()).as("在主城的不给分线号").isZero();
        assertThat(alerts).hasSize(1);
    }

    @Test
    void 发追杀令_扣款被拒当场报作废_资产通道没装配就停在扣款确认中() throws SQLException {
        beatenBy201();
        delivery = escrowEnds(AssetOpStatus.REJECTED, GUILD_WAR_BOUNTY_STATUS_ESCROW_FAILED);
        assertThat(post(101, 201).getBounty().getStatus()).isEqualTo(GUILD_WAR_BOUNTY_STATUS_ESCROW_FAILED);
        assertThat(service(match, garrison, null).postGuildWarBounty(101, bountyOn(201), d()).getBounty().getStatus())
                .isEqualTo(GUILD_WAR_BOUNTY_STATUS_ESCROW_PENDING);
    }

    @Test
    void 发追杀令_只能追近一天打赢过本帮的人_好友与自己的小号不行_没在场的要长老() throws SQLException {
        assertThat(post(101, 201).getErrorMessage().getId()).as("还没有过节").isEqualTo(GuildTips.WAR_BOUNTY_INVALID_TARGET);
        beatenBy201();
        assertThat(post(101, 101).getErrorMessage().getId()).isEqualTo(GuildTips.WAR_BOUNTY_INVALID_TARGET);
        assertThat(post(101, 102).getErrorMessage().getId()).isEqualTo(GuildTips.WAR_SAME_GUILD);
        assertThat(post(102, 201).getErrorMessage().getId()).isEqualTo(GuildTips.RANK_TOO_LOW);

        friends.add(Set.of(101L, 201L));
        assertThat(post(101, 201).getErrorMessage().getId()).isEqualTo(GuildTips.WAR_BOUNTY_INVALID_TARGET);
        down.add("friends");
        assertThat(post(101, 201).getErrorMessage().getId()).as("问不到是不是好友").isEqualTo(GuildTips.WAR_SERVICE_BUSY);
        friends.clear();
        down.clear();
        levels.put(201L, 14);
        assertThat(post(101, 201).getErrorMessage().getId()).as("不到参战等级").isEqualTo(GuildTips.WAR_BOUNTY_INVALID_TARGET);
        levels.put(201L, 0);
        assertThat(post(101, 201).getErrorMessage().getId()).as("等级读不到").isEqualTo(GuildTips.WAR_SERVICE_BUSY);
        levels.clear();
        down.add("ids");
        assertThat(post(101, 201).getErrorMessage().getId()).isEqualTo(GuildTips.ID_GEN_UNAVAILABLE);
        down.clear();
        war.db.update("UPDATE player SET account = 'one-owner' WHERE player_id IN (101, 201)");
        assertThat(post(101, 201).getErrorMessage().getId()).isEqualTo(GuildTips.WAR_BOUNTY_INVALID_TARGET);
        war.db.update("UPDATE player SET account = ''");
        now.set(NOW + 24 * HOUR_MS + 1);
        assertThat(post(101, 201).getErrorMessage().getId()).as("过节过了一天").isEqualTo(GuildTips.WAR_BOUNTY_INVALID_TARGET);
        assertThat(war.db.count("guild_war_bounty")).isZero();
    }

    @Test
    void 只给本帮看的追杀令_别帮点选看不到也接不了_本帮从哪个入口开战都自动挂钩() throws SQLException {
        war.activeBounty(601, 101, 201);
        war.db.update("UPDATE guild_war_bounty SET public_board = 0 WHERE bounty_id = 601");
        war.store.updateStance(202, ZONE, WEEK, true, false, true, NOW, 60);
        levels.put(301L, 14);
        assertThat(inspect(102, 201L, 202L, 301L, 101L)).extracting(FieldWarTargetBrief::getPlayerId, FieldWarTargetBrief::getActiveBountyId,
                FieldWarTargetBrief::getCanAttackNow).containsExactly(tuple(201L, 601L, true), tuple(202L, 0L, false), tuple(301L, 0L, false),
                tuple(101L, 0L, false));
        assertThat(inspect(302, 201L)).extracting(FieldWarTargetBrief::getActiveBountyId, FieldWarTargetBrief::getActiveBountyRewardSilver,
                FieldWarTargetBrief::getCanAttackNow).containsExactly(tuple(0L, 0L, true));

        standAt(FIELD, 7_001, 102, 201, 302);
        assertThat(start(302, GUILD_WAR_TARGET_KIND_BOUNTY, b -> b.setBountyId(601)).getErrorMessage().getId())
                .isEqualTo(GuildTips.WAR_BOUNTY_NOT_FOUND);
        assertThat(meet(102, 201).getWarBattleKind()).isEqualTo(GUILD_WAR_BATTLE_KIND_BOUNTY_HUNT);
        GuildWarBattleContext hunt = launches.get(0).getActivityContext().getGuildWar();
        assertThat(hunt.getBountyId()).isEqualTo(601);
        assertThat(hunt.getRivalryBonus()).as("挂过追杀令就是宿敌").isTrue();
    }

    @Test
    void 追杀局_反杀够数撕单_播给攻守两帮_额外奖励只显示给领到的人() throws SQLException {
        war.activeBounty(601, 101, 201);
        assertThat(service.settleBattleResult(ended(7001, DEFENDER_WINS,
                fought(GUILD_WAR_BATTLE_KIND_BOUNTY_HUNT, List.of(101L), List.of(201L)).setBountyId(601)))).isTrue();
        GuildWarAlertS2C once = onlyAlert(GuildWarAlertKind.GUILD_WAR_ALERT_KIND_BOUNTY_COUNTER_KILL).alert();
        assertThat(List.of(once.getCounterKills(), once.getCounterKillTear())).containsExactly(1, 2);

        service.settleBattleResult(ended(7002, DEFENDER_WINS,
                fought(GUILD_WAR_BATTLE_KIND_BOUNTY_HUNT, List.of(102L), List.of(201L)).setBountyId(601)));
        Sent torn = onlyAlert(GuildWarAlertKind.GUILD_WAR_ALERT_KIND_BOUNTY_RESOLVED);
        assertThat(torn.alert().getBountyStatus()).isEqualTo(GUILD_WAR_BOUNTY_STATUS_TORN_BY_TARGET);
        assertThat(torn.alert().getRewardSilver()).isEqualTo(2_250);
        assertThat(torn.recipients()).containsExactlyInAnyOrder(101L, 102L, 201L, 202L);

        GetGuildWarBattleResultResponse winner = result(201, 7002);
        assertThat(winner.getBountyOutcomeTag()).isEqualTo(GuildWarRules.TAG_TORN);
        assertThat(winner.getBountyJackpotSilver()).as("托管一半 + 反杀赏银").isEqualTo(5_250);
        assertThat(winner.getSilverGain()).isEqualTo(3_000 + 5_250);
        GetGuildWarBattleResultResponse loser = result(102, 7002);
        assertThat(List.of(loser.getBountyJackpotSilver(), loser.getSilverGain())).containsExactly(0L, 1_200L);
        assertThat(loser.getCanPostBounty()).isTrue();
        assertThat(loser.getBountyCandidatePlayerId()).isEqualTo(201);
    }

    @Test
    void 到期收尾_多等一刻钟给晚到的结算_一页一页翻_退款走后台投递() throws SQLException {
        war.activeBounty(601, 102, 201);
        war.activeBounty(602, 101, 202);
        now.set(NOW + 86_400_000L + GuildWarService.BOUNTY_EXPIRY_GRACE_MS - 1);
        assertThat(service.expireDueBounties(1)).isZero();
        now.incrementAndGet();
        assertThat(List.of(service.expireDueBounties(1), service.expireDueBounties(1), service.expireDueBounties(1))).containsExactly(1, 1, 0);
        assertThat(deliveries).extracting(sent -> sent.op().playerId()).containsExactly(102L, 101L);
        assertThat(deliveries).extracting(Delivered::origin).containsOnly(DeliveryOrigin.LOOP);
    }

    // ================================================================ 对局结算

    @Test
    void 同一局重复投递只落一次_没有胜负或不是帮战的不结() throws SQLException {
        assertThat(service.settleBattleResult(duel(7001, ATTACKER_WINS))).isTrue();
        assertThat(service.settleBattleResult(duel(7001, ATTACKER_WINS))).isFalse();
        assertThat(updatedGuilds).as("两帮各提示一次").containsExactly(GUILD_A, GUILD_B);
        assertThat(digests).containsExactlyInAnyOrder(101L, 201L);
        assertThat(service.settleBattleResult(duel(7002, eBattleOutcome.BATTLE_OUTCOME_VOID))).isFalse();
        assertThat(service.settleBattleResult(duel(7003, ATTACKER_WINS).toBuilder().clearActivityContext().build())).isFalse();
        assertThat(war.db.count("guild_war_battle")).isEqualTo(1);
    }

    @Test
    void 结算途中有人的战绩被另一局改了_重读重算_连着三次都撞上才交回去重放() throws SQLException {
        AtomicInteger interfering = new AtomicInteger(1);
        duringNameLookup = () -> {
            if (interfering.getAndDecrement() > 0) {
                war.db.update("INSERT INTO guild_war_player_state(player_id, zone_id, streak_count, streak_distinct_count, updated_ms) VALUES (201, 1, 3, 2, 5) ON DUPLICATE KEY UPDATE updated_ms = updated_ms + 1");
            }
        };
        assertThat(service.settleBattleResult(duel(7001, ATTACKER_WINS))).isTrue();
        assertThat(war.store.getBattle(7001).orElseThrow().jackpotSilver()).as("重算时才看到对方挂着三连胜").isEqualTo(3_000);

        interfering.set(3);
        assertThatThrownBy(() -> service.settleBattleResult(duel(7002, ATTACKER_WINS))).isInstanceOf(SettleStaleException.class);
        assertThat(war.store.getBattle(7002)).isEmpty();
        assertThat(service.settleBattleResult(duel(7002, ATTACKER_WINS))).as("重放时没人再改").isTrue();
    }

    @Test
    void 破旗易主_先给原主人结清守满的分红_首功归发起人_两帮都收到播报() throws SQLException {
        war.occupy(2, GUILD_B, 100);
        now.set(NOW + 3 * HOUR_MS + 5);
        assertThat(service.settleBattleResult(ended(7001, ATTACKER_WINS,
                fought(GUILD_WAR_BATTLE_KIND_LEYLINE_PVP, List.of(102L, 101L), List.of(201L)).setLeylineId(2)))).isTrue();
        assertThat(war.leyline(2).ownerGuildId()).isEqualTo(GUILD_A);
        assertThat(war.funds(GUILD_B)).as("三份分红 + 输方 150").isEqualTo(3 * GuildWarRules.DEFAULT_DIVIDEND_GUILD_FUNDS + 150);
        assertThat(war.funds(GUILD_A)).as("胜方 400 + 首功 800").isEqualTo(1_200);
        assertThat(war.contribution(GUILD_A, 102)).as("首人是发起人，不是号小的那个").isEqualTo(80 + 120);
        assertThat(war.contribution(GUILD_A, 101)).isEqualTo(80);
        assertThat(result(102, 7001).getBountyOutcomeTag()).isEqualTo(GuildWarRules.TAG_BANNER_BREAK);
        Sent captured = onlyAlert(GuildWarAlertKind.GUILD_WAR_ALERT_KIND_LEYLINE_CAPTURED);
        assertThat(captured.recipients()).containsExactlyInAnyOrder(101L, 102L, 201L, 202L);
        assertThat(captured.alert().getDefenderGuildId()).isEqualTo(GUILD_B);
    }

    @Test
    void 在别人的灵脉上打架_不动主人的旗() throws SQLException {
        war.occupy(2, GUILD_C, 100);
        service.settleBattleResult(ended(7001, ATTACKER_WINS,
                fought(GUILD_WAR_BATTLE_KIND_LEYLINE_PVP, List.of(101L), List.of(201L)).setLeylineId(2)));
        assertThat(war.leyline(2).ownerGuildId()).isEqualTo(GUILD_C);
        assertThat(war.leyline(2).bannerHp()).isEqualTo(100);
    }

    @Test
    void 中途逃跑的首人_没有基础奖励也领不到首功_队友照拿() throws SQLException {
        war.occupy(2, GUILD_B, 100);
        service.settleBattleResult(ended(7001, ATTACKER_WINS,
                fought(GUILD_WAR_BATTLE_KIND_LEYLINE_PVP, List.of(101L, 102L), List.of(201L)).setLeylineId(2), 101L));
        GetGuildWarBattleResultResponse runaway = result(101, 7001);
        assertThat(List.of(runaway.getSilverGain(), runaway.getContributionGain(), runaway.getMeritGain())).containsOnly(0L);
        assertThat(result(102, 7001).getSilverGain()).isEqualTo(3_000);
        assertThat(war.funds(GUILD_A)).isEqualTo(400);
    }

    @Test
    void 半小时内反复打同一个人_收益逐场递减到零() throws SQLException {
        List<Integer> percents = new ArrayList<>();
        for (long battleId = 7001; battleId <= 7004; battleId++) {
            service.settleBattleResult(duel(battleId, ATTACKER_WINS));
            percents.add(result(101, battleId).getDiminishPercent());
        }
        assertThat(percents).containsExactly(100, 50, 20, 0);
        assertThat(result(101, 7004).getSilverGain()).isZero();
        assertThat(deliveries).as("第四场没有银两可发").hasSize(6);
        now.addAndGet(1_800_001);
        service.settleBattleResult(duel(7005, ATTACKER_WINS));
        assertThat(result(101, 7005).getDiminishPercent()).isEqualTo(100);
    }

    @Test
    void 攻旗结算_输赢都不动连胜_守住了守方帮没有资金与首胜_第七场起减半() throws SQLException {
        war.occupy(2, GUILD_B, 1_000);
        service.settleBattleResult(duel(7001, ATTACKER_WINS));
        GuildWarBattleContext.Builder siege = fought(GUILD_WAR_BATTLE_KIND_GARRISON_SIEGE, List.of(101L), List.of()).setLeylineId(2);
        service.settleBattleResult(ended(7002, DEFENDER_WINS, siege));
        assertThat(result(101, 7002).getSilverGain()).isZero();
        assertThat(war.funds(GUILD_B)).as("只有真人局输的那 150").isEqualTo(150);
        assertThat(war.store.getOrDefaultWeeklyProgress(GUILD_B, 0).firstWinAtMs()).isZero();

        List<Long> silver = new ArrayList<>();
        for (long battleId = 7003; battleId <= 7008; battleId++) {
            service.settleBattleResult(ended(battleId, ATTACKER_WINS, siege));
            silver.add(result(101, battleId).getSilverGain());
        }
        assertThat(silver).containsExactly(1_500L, 1_500L, 1_500L, 1_500L, 1_500L, 750L);
        assertThat(war.store.getOrDefaultPlayerState(101, ZONE, WEEK).streakCount()).as("只有那一场真人局").isEqualTo(1);
    }

    @Test
    void 终结挂着悬赏的六连胜_首人领赏_两帮收到捷报_悬赏榜随之撤下() throws SQLException {
        war.db.update("INSERT INTO guild_war_player_state(player_id, zone_id, streak_count, streak_distinct_count, updated_ms) VALUES (201, ?, 6, 2, ?)",
                ZONE, NOW);
        assertThat(overview(101).getStreakBountiesList()).singleElement().satisfies(hunted -> {
            assertThat(hunted.getPlayerId()).isEqualTo(201);
            assertThat(hunted.getBonusSilver()).isEqualTo(6_000);
        });
        assertThat(overview(202).getStreakBountiesList()).as("自己帮的人不列").isEmpty();

        service.settleBattleResult(duel(7001, ATTACKER_WINS));
        Sent ended = onlyAlert(GuildWarAlertKind.GUILD_WAR_ALERT_KIND_STREAK_BOUNTY);
        assertThat(ended.recipients()).containsExactlyInAnyOrder(101L, 102L, 201L, 202L);
        assertThat(ended.alert().getStreakCount()).isEqualTo(6);
        assertThat(ended.alert().getRewardSilver()).isEqualTo(6_000);
        assertThat(result(101, 7001).getSilverGain()).isEqualTo(3_000 + 6_000);
        assertThat(overview(101).getStreakBountiesList()).isEmpty();
    }

    // ================================================================ 宝箱与分红

    @Test
    void 领宝箱与分红_回包如实报投递结果_没投成的留给重投循环() throws SQLException {
        war.weeklyMerit(101, 15);
        war.db.update("INSERT INTO guild_war_weekly_progress(guild_id, week_key, guild_merit) VALUES (?, ?, 200)", GUILD_A, WEEK);
        ClaimGuildWarMilestoneRequest first = ClaimGuildWarMilestoneRequest.newBuilder().setMilestoneId(1).build();
        ClaimGuildWarMilestoneResponse chest = service.claimGuildWarMilestone(101, first, d());
        assertThat(chest.getAssetOrderStatus()).isEqualTo(GuildAssetOrderStatus.GUILD_ASSET_ORDER_STATUS_PENDING);
        assertThat(chest.getMilestone().getClaimed()).isTrue();
        assertThat(GuildWarH2.silverOf(deliveries.get(0).op().bundle())).isEqualTo(5_000);
        assertThat(deliveries.get(0).op().bundle().getItemsList()).singleElement().satisfies(item -> assertThat(item.getCount()).isEqualTo(2));
        assertThat(service.claimGuildWarMilestone(101, first, d()).getErrorMessage().getId()).isEqualTo(GuildTips.WAR_MILESTONE_CLAIMED);
        assertThat(service.claimGuildWarMilestone(101, first.toBuilder().setMilestoneId(99).build(), d()).getErrorMessage().getId())
                .isEqualTo(GuildTips.WAR_MILESTONE_LOCKED);

        war.occupy(2, GUILD_A, 600);
        now.set(NOW + 3 * HOUR_MS);
        assertThat(service.accrueDueLeylineDividends(10)).isEqualTo(3);
        delivery = op -> new Processed(null, true, AssetOpStatus.APPLIED);
        ClaimGuildWarDividendResponse dividend = service.claimGuildWarDividend(101, ClaimGuildWarDividendRequest.getDefaultInstance(), d());
        assertThat(dividend.getClaimedCount()).isEqualTo(3);
        assertThat(dividend.getAssetOrderStatus()).isEqualTo(GuildAssetOrderStatus.GUILD_ASSET_ORDER_STATUS_APPLIED);
        assertThat(List.of(dividend.getDividend().getClaimedThisWeek(), dividend.getDividend().getClaimableCount())).containsExactly(3, 0);
        assertThat(digests).as("两次都动了帮贡").containsExactly(101L, 101L);
    }

    @Test
    void 所在的区已经并走的灵脉_结清分红就放掉() throws SQLException {
        war.occupy(2, GUILD_A, 600);
        zones = MergedZoneResolver.of(Map.of(ZONE, 9));
        now.set(NOW + HOUR_MS);
        assertThat(service.accrueDueLeylineDividends(10)).isEqualTo(1);
        assertThat(war.leyline(2).ownerGuildId()).isZero();
    }

    // ================================================================ 约战

    @Test
    void 约战_长老以上才能下_开打计分加收益_过了宽限收官只播一次() throws SQLException {
        assertThat(issueFeud(102, GUILD_B).getErrorMessage().getId()).isEqualTo(GuildTips.RANK_TOO_LOW);
        assertThat(issueFeud(101, GUILD_A).getErrorMessage().getId()).isEqualTo(GuildTips.WAR_FEUD_INVALID_TARGET);
        assertThat(issueFeud(101, 4040).getErrorMessage().getId()).isEqualTo(GuildTips.WAR_FEUD_INVALID_TARGET);
        IssueGuildWarFeudResponse issued = issueFeud(101, GUILD_B);
        assertThat(issued.getNextIssueAtMs()).isEqualTo(NOW + 86_400_000L);
        assertThat(onlyAlert(GuildWarAlertKind.GUILD_WAR_ALERT_KIND_FEUD_CHALLENGE).recipients()).as("只告诉应战方").containsExactly(201L, 202L);
        long feudId = issued.getFeud().getFeudId();
        assertThat(acceptFeud(202, feudId).getErrorMessage().getId()).isEqualTo(GuildTips.RANK_TOO_LOW);
        long endsAt = acceptFeud(201, feudId).getFeud().getEndsAtMs();
        assertThat(onlyAlert(GuildWarAlertKind.GUILD_WAR_ALERT_KIND_FEUD_STARTED).recipients()).containsExactlyInAnyOrder(101L, 102L, 201L, 202L);

        service.settleBattleResult(duel(7001, ATTACKER_WINS));
        assertThat(overview(101).getActiveFeud().getIssuerWins()).isEqualTo(1);
        assertThat(result(101, 7001).getSilverGain()).as("约战期间多两成半").isEqualTo(3_750);

        now.set(endsAt + 1);
        GetGuildWarOverviewResponse inGrace = overview(201);
        assertThat(inGrace.hasActiveFeud()).isFalse();
        assertThat(inGrace.hasLastFinishedFeud()).as("晚到的那一局还能算进来").isFalse();
        assertThat(inGrace.getNextFeudIssueAtMs()).as("收官前发不了新战书").isEqualTo(GuildWarRules.feudSettleAtMs(endsAt));
        assertThat(alertsOf(GuildWarAlertKind.GUILD_WAR_ALERT_KIND_FEUD_ENDED)).isEmpty();

        now.set(GuildWarRules.feudSettleAtMs(endsAt));
        assertThat(overview(201).getLastFinishedFeud().getWinnerGuildId()).isEqualTo(GUILD_A);
        overview(101);
        assertThat(onlyAlert(GuildWarAlertKind.GUILD_WAR_ALERT_KIND_FEUD_ENDED).recipients()).containsExactlyInAnyOrder(101L, 102L, 201L, 202L);
    }

    @Test
    void 下战书_先给到点的旧约收官并播报_别区的帮约不上_合了区才行() throws SQLException {
        war.db.guild(GUILD_OTHER_ZONE, ZONE + 1, 401);
        assertThat(issueFeud(101, GUILD_OTHER_ZONE).getErrorMessage().getId()).isEqualTo(GuildTips.WAR_FEUD_INVALID_TARGET);

        now.set(GuildWarRules.feudSettleAtMs(war.startFeud(8001)));
        zones = MergedZoneResolver.of(Map.of(ZONE + 1, ZONE));
        assertThat(issueFeud(201, GUILD_OTHER_ZONE).hasErrorMessage()).isFalse();
        assertThat(onlyAlert(GuildWarAlertKind.GUILD_WAR_ALERT_KIND_FEUD_ENDED).alert().getFeudId()).isEqualTo(8001);
        assertThat(onlyAlert(GuildWarAlertKind.GUILD_WAR_ALERT_KIND_FEUD_CHALLENGE).recipients()).containsExactly(401L);
    }

    @Test
    void 解散判负的约战_提交之后补播收官() throws SQLException {
        war.startFeud(8001);
        service.announceForfeitedFeud(war.inTx(tx -> GuildWarStore.cleanupDisbandTx(tx, GUILD_A, NOW + 1)));
        assertThat(onlyAlert(GuildWarAlertKind.GUILD_WAR_ALERT_KIND_FEUD_ENDED).recipients()).contains(201L, 202L);
    }
}
