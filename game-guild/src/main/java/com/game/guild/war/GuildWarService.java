package com.game.guild.war;

import com.game.api.proto.AssetBundle;
import com.game.api.proto.AssetCurrency;
import com.game.api.proto.AssetItem;
import com.game.api.proto.SessionContext;
import com.game.common.deadline.Deadline;
import com.game.common.player.PlayerProfiles.Profile;
import com.game.common.time.GameDay;
import com.game.common.zone.MergedZoneResolver;
import com.game.guild.asset.AssetOp;
import com.game.guild.asset.AssetOpDecisions;
import com.game.guild.asset.AssetOpProcessor;
import com.game.guild.asset.AssetOpStatus;
import com.game.guild.asset.DeliveryOrigin;
import com.game.guild.rules.GuildLimits;
import com.game.guild.rules.GuildRoles;
import com.game.guild.rules.GuildTips;
import com.game.guild.service.EconomyViews;
import com.game.guild.store.GuildData;
import com.game.guild.war.GuildWarRoster.Fighter;
import com.game.guild.war.GuildWarRoster.Grievance;
import com.game.guild.war.GuildWarRoster.LevelCheck;
import com.game.guild.war.GuildWarRoster.LostBattle;
import com.game.guild.war.GuildWarRoster.Refused;
import com.game.guild.war.GuildWarRoster.Roster;
import com.game.guild.war.GuildWarRules.BannerDelta;
import com.game.guild.war.GuildWarRules.BonusReward;
import com.game.guild.war.GuildWarRules.BountyFacts;
import com.game.guild.war.GuildWarRules.BountyResolution;
import com.game.guild.war.GuildWarRules.BountyTierSpec;
import com.game.guild.war.GuildWarRules.DividendRule;
import com.game.guild.war.GuildWarRules.GoldLeylineWindow;
import com.game.guild.war.GuildWarRules.LeylineMeta;
import com.game.guild.war.GuildWarRules.SideReward;
import com.game.guild.war.GuildWarRules.StreakAlert;
import com.game.guild.war.GuildWarStore.BattleRow;
import com.game.guild.war.GuildWarStore.BountyDraft;
import com.game.guild.war.GuildWarStore.BountyRow;
import com.game.guild.war.GuildWarStore.BountyTransfer;
import com.game.guild.war.GuildWarStore.DividendClaimResult;
import com.game.guild.war.GuildWarStore.ExpireBountyResult;
import com.game.guild.war.GuildWarStore.FeudLookup;
import com.game.guild.war.GuildWarStore.FeudRow;
import com.game.guild.war.GuildWarStore.GarrisonRegistration;
import com.game.guild.war.GuildWarStore.GarrisonRow;
import com.game.guild.war.GuildWarStore.Lease;
import com.game.guild.war.GuildWarStore.LeylineRow;
import com.game.guild.war.GuildWarStore.MilestoneClaimResult;
import com.game.guild.war.GuildWarStore.PlayerCredit;
import com.game.guild.war.GuildWarStore.PlayerGuild;
import com.game.guild.war.GuildWarStore.PlayerStance;
import com.game.guild.war.GuildWarStore.PlayerStateBasis;
import com.game.guild.war.GuildWarStore.PlayerStateRow;
import com.game.guild.war.GuildWarStore.PostBountyResult;
import com.game.guild.war.GuildWarStore.SettleInput;
import com.game.guild.war.GuildWarStore.SettleResult;
import com.game.guild.war.GuildWarStore.SettleRules;
import com.game.guild.war.GuildWarStore.SettleStaleException;
import com.game.guild.war.GuildWarStore.SideTotals;
import com.game.guild.war.GuildWarStore.WarRuleException;
import com.game.guild.war.GuildWarStore.WeeklyProgressRow;
import com.game.proto.BattleActivityContext;
import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.BattleSettlementData;
import com.game.proto.CaptureGarrisonSnapshotResponse;
import com.game.proto.GuildWarBattleContext;
import com.game.proto.TipInfoMessage;
import com.game.proto.common.base.CurrencyType;
import com.game.proto.contracts.kafka.BattleResultEvent;
import com.game.proto.contracts.kafka.BattleResultTeam;
import com.game.proto.eBattleActivityKind;
import com.game.proto.eBattleOutcome;
import com.game.proto.guild.*;
import com.game.proto.match.ActivityBattleReject;
import com.game.proto.match.MatchMode;
import com.game.table.GuildWarMilestoneTable;
import com.game.table.GuildWarRuleTable;
import com.game.table.ConfigTables;
import com.google.protobuf.InvalidProtocolBufferException;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 帮会全天帮战的服务层：12 个客户端请求、对局结算、后台收尾（规则数值、判定次序与提示码对齐权威仓
 * {@code go/guild/internal/logic/war_logic.go}）。奖惩怎么算在 {@link GuildWarRules}，谁能上场在 {@link GuildWarRoster}，落库与加锁在 {@link GuildWarStore}，
 * 这里把两者和外部系统（撮合、场景、在线目录、推送、资产通道）串起来。
 *
 * <ul>
 *   <li>事务里不调任何远端：要用的快照、指令号都在事务之前备好；</li>
 *   <li>银两与物品一律走资产指令：提交之后当场投一次，投不出去由重投循环接手；</li>
 *   <li>播报与推送只在提交之后发，发不出去不影响结果。</li>
 * </ul>
 * 全部方法阻塞，只在帮会工作线程或对局结果消费线程上调；线程安全。
 */
public final class GuildWarService {

    private static final Logger log = LoggerFactory.getLogger(GuildWarService.class);

    private static final SecureRandom LEASE_TOKENS = new SecureRandom();

    /** 结算依据被并发的另一局改掉时进程内重读重算的次数；仍冲突就抛出去，由消费者退避重放。 */
    private static final int SETTLE_STALE_ATTEMPTS = 3;
    /** 结算与后台收尾里查帮名、昵称、收件人的总预算。 */
    private static final long BACKGROUND_LOOKUP_BUDGET_MS = 5_000;
    /** 找挂牌迎战的人时一次看多少个、总览最多列多少个：挂牌标记下线之后仍然留着，多看一些再筛，离线的才不会占满名单。 */
    private static final int OPEN_CHALLENGER_SCAN = 64;
    private static final int LIVE_TARGET_LIMIT = 24;
    private static final int STREAK_LEADER_LIMIT = 8;
    private static final int RECENT_BATTLE_LIMIT = 30;
    private static final int INSPECT_LIMIT = 30;
    private static final long UNDER_SIEGE_WINDOW_MS = 120_000;
    /** 一键开战最多连试几名挂牌的人，都打不成就去打守旗阵。 */
    private static final int QUICK_AUTO_CANDIDATES = 3;
    /** 问一次队伍、好友、昵称与等级各等多久。 */
    private static final long TEAM_LOOKUP_BUDGET_MS = 1_500;
    private static final long FRIEND_LOOKUP_BUDGET_MS = 1_000;
    private static final long PROFILE_LOOKUP_BUDGET_MS = 1_000;
    /** 野外点选时把在场的人都当成站在同一条野外分线上。 */
    private static final SceneLocation SAME_FIELD = new SceneLocation(Integer.MAX_VALUE, 0, 1L, 0);
    /** 一局攻旗里守旗阵出场的人数上限：按槽号取最前面的几名。 */
    private static final int GARRISON_DEFENDERS_PER_SIEGE = 3;
    /** 一份守旗阵快照的上限（snapshot_payload 是 BLOB）。真实养成快照几 KiB，超出说明 scene 那边数据异常，按故障拒绝。 */
    static final int MAX_GARRISON_SNAPSHOT_BYTES = 65_535;
    /**
     * 追杀令过期多久之后才收尾：结束在到期之前、结算消息晚到的那一局要先落定，否则猎手赢了却被到期退款抢先。多等只推迟退款，不改金额。
     * shortcut: 结果消息堵过一刻钟仍会先退款，真出现时改成先查有没有未结的追杀局。
     */
    static final long BOUNTY_EXPIRY_GRACE_MS = 15 * 60 * 1000L;

    // ================================================================ 外部依赖

    /** zoneId 是那条分线所在的原始区。 */
    public record SceneLocation(int sceneConfigId, int channelNo, long sceneId, int zoneId) {
        public static final SceneLocation NOWHERE = new SceneLocation(0, 0, 0L, 0);
    }

    /** memberIds 是全体成员，含队长，按入队先后。 */
    public record Team(long leaderId, List<Long> memberIds) {
    }

    /** 一张大世界图此刻推荐去的分线；没有已发布的分线时两项都是 0。 */
    public record RecommendedChannel(long sceneId, int channelNo) {
        public static final RecommendedChannel NONE = new RecommendedChannel(0L, 0);
    }

    public interface GuildLookup {
        Optional<GuildData> findByPlayer(long playerId, Deadline d);

        Optional<GuildData> findByGuildId(long guildId, Deadline d);
    }

    @FunctionalInterface
    public interface MatchLauncher {
        /** null = 没拿到撮合的答复。 */
        com.game.proto.match.StartGuildWarBattleResponse launch(com.game.proto.match.StartGuildWarBattleRequest request, Deadline d);
    }

    /** 玩家此刻正在打的那一局；没在打的不在结果里，读不到抛 {@link RuntimeException}。 */
    @FunctionalInterface
    public interface BattleLockLookup {
        Map<Long, Long> battlesOf(Collection<Long> playerIds, Deadline d);
    }

    /** 读不到都抛 {@link RuntimeException}，不当成「不在线」「没有推荐线」。 */
    public interface SceneLocator {
        /** 不在线的玩家不在结果里；位置记录没带区号的按 zoneId 算。 */
        Map<Long, SceneLocation> locate(int zoneId, Collection<Long> playerIds, Deadline d);

        RecommendedChannel recommendedChannel(int zoneId, int sceneConfigId);
    }

    /** 这些玩家里此刻在线的；读不到抛 {@link RuntimeException}。 */
    @FunctionalInterface
    public interface OnlineFilter {
        Set<Long> onlineOf(Collection<Long> playerIds, Deadline d);
    }

    /** 向玩家所在的 scene 抓拍他此刻的养成（守旗阵登记用）。 */
    @FunctionalInterface
    public interface GarrisonSnapshots {
        /** @return scene 的应答；空 = 此刻没有节点持有这名玩家。没拍成的故障抛 {@link RuntimeException} */
        Optional<CaptureGarrisonSnapshotResponse> captureGarrisonSnapshot(long playerId, Deadline d);
    }

    /** 一批玩家此刻各自的队伍。没组队的不在结果里；读不到抛 {@link RuntimeException}，当成没组队就会把一整队人拆开打。 */
    @FunctionalInterface
    public interface TeamLookup {
        Map<Long, Team> teamsOf(Collection<Long> playerIds, Deadline d);
    }

    /** 两人此刻是不是好友。问不到抛 {@link RuntimeException}，当成「不是好友」，好友之间就能互挂追杀令对刷赏金。 */
    @FunctionalInterface
    public interface FriendLookup {
        boolean areFriends(long playerId, long otherPlayerId, Deadline d);
    }

    /** 昵称与最近一次落盘的等级。查不到、读不成的玩家都不在结果里，不抛。 */
    @FunctionalInterface
    public interface ProfileLookup {
        Map<Long, Profile> profilesOf(Collection<Long> playerIds, Deadline d);
    }

    @FunctionalInterface
    public interface AlertSink {
        void send(GuildWarAlertS2C alert, Collection<Long> recipients);
    }

    /** 「帮战有变动，重拉一次」的提示；客户端只认自己帮的那条。 */
    @FunctionalInterface
    public interface WarUpdates {
        void warUpdated(long guildId, Collection<Long> participants);
    }

    /** 这些玩家的帮贡变了，重算他们的落地摘要。 */
    @FunctionalInterface
    public interface GuildDigests {
        void guildChanged(Collection<Long> playerIds);
    }

    /**
     * MySQL 之外的全部依赖。{@code match} / {@code garrison} / {@code assetLoop} 可为 null = 这条通道没有装配：开战与登记守旗阵回「服务繁忙」；
     * 资产指令照常落库，等通道恢复后由重投循环投出。
     */
    public record Ports(GuildLookup guilds, MatchLauncher match, TeamLookup teams, FriendLookup friends, BattleLockLookup battleLocks,
                        SceneLocator scenes, OnlineFilter online, GarrisonSnapshots garrison, ProfileLookup profiles,
                        Supplier<MergedZoneResolver> zones, AlertSink alerts, WarUpdates updates, GuildDigests digests,
                        AssetOpProcessor assetLoop) {
        public Ports {
            Objects.requireNonNull(guilds, "guilds");
            Objects.requireNonNull(teams, "teams");
            Objects.requireNonNull(friends, "friends");
            Objects.requireNonNull(battleLocks, "battleLocks");
            Objects.requireNonNull(scenes, "scenes");
            Objects.requireNonNull(online, "online");
            Objects.requireNonNull(profiles, "profiles");
            Objects.requireNonNull(zones, "zones");
            Objects.requireNonNull(alerts, "alerts");
            Objects.requireNonNull(updates, "updates");
            Objects.requireNonNull(digests, "digests");
        }
    }

    private final GuildWarStore store;
    private final Ports ports;
    private final Supplier<ConfigTables> tables;
    private final LongSupplier ids;
    private final LongSupplier nowMs;
    private final long assetLeaseMs;
    /** 到期收尾翻到哪一张；null = 从头。只由后台那一轮读写。 */
    private volatile BountyRow expiryCursor;

    /**
     * @param ids        永久号发号器（指令号、追杀令号、战书号、开战请求号）；发不出号抛异常
     * @param assetLease 插资产指令时一并占住的投递租约
     */
    public GuildWarService(GuildWarStore store, Ports ports, Supplier<ConfigTables> tables, LongSupplier ids, LongSupplier nowMs,
                           Duration assetLease) {
        this.store = Objects.requireNonNull(store, "store");
        this.ports = Objects.requireNonNull(ports, "ports");
        this.tables = Objects.requireNonNull(tables, "tables");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.nowMs = Objects.requireNonNull(nowMs, "nowMs");
        this.assetLeaseMs = assetLease.toMillis();
    }

    /** 绑定发起请求的会话：它开的每个写事务都先核对这名角色仍归这个会话（{@link GuildWarStore#forActor}）。 */
    public GuildWarService forActor(SessionContext session) {
        return new GuildWarService(store.forActor(session), ports, tables, ids, nowMs, Duration.ofMillis(assetLeaseMs));
    }

    // ================================================================ 公共外壳

    @FunctionalInterface
    private interface MemberCall<R> {
        /** @param zoneId 本帮所在的最终区 */
        R run(GuildData guild, int zoneId) throws SQLException;
    }

    private static Refused refuse(int tipId) {
        return new Refused(tipId);
    }

    /** 先认本人所在帮，再跑业务；读写库故障抛出去，由派发器回信封 1003，不伪装成「没有」。 */
    private <R> R asMember(long playerId, Deadline d, IntFunction<R> refusal, MemberCall<R> call) {
        Optional<GuildData> guild = ports.guilds().findByPlayer(playerId, d);
        if (guild.isEmpty()) {
            return refusal.apply(GuildTips.NOT_IN_GUILD);
        }
        try {
            return call.run(guild.get(), ports.zones().get().resolveFinalZone(guild.get().zoneId()));
        } catch (Refused e) {
            return refusal.apply(e.tipId);
        } catch (WarRuleException e) {
            return refusal.apply(tipOf(e.code));
        } catch (SQLException e) {
            throw new IllegalStateException("guild war request failed on the database", e);
        }
    }

    private static int tipOf(String code) {
        return switch (code) {
            case "guild_gone" -> GuildTips.GUILD_NOT_FOUND;
            case "not_member" -> GuildTips.NOT_IN_GUILD;
            case "target_not_member" -> GuildTips.TARGET_NOT_MEMBER;
            case "rank_too_low" -> GuildTips.RANK_TOO_LOW;
            case "write_conflict" -> GuildTips.BUSY_RETRY;
            case "asset_pending" -> GuildTips.ASSET_PENDING;
            case "funds_insufficient" -> GuildTips.FUNDS_INSUFFICIENT;
            case "peace_cooldown" -> GuildTips.WAR_PEACE_COOLDOWN;
            case "garrison_full" -> GuildTips.WAR_GARRISON_FULL;
            case "garrison_cooldown" -> GuildTips.WAR_GARRISON_COOLDOWN;
            case "milestone_locked" -> GuildTips.WAR_MILESTONE_LOCKED;
            case "milestone_claimed" -> GuildTips.WAR_MILESTONE_CLAIMED;
            case "dividend_empty" -> GuildTips.WAR_DIVIDEND_EMPTY;
            case "bounty_limit" -> GuildTips.WAR_BOUNTY_LIMIT;
            case "bounty_same_account" -> GuildTips.WAR_BOUNTY_INVALID_TARGET;
            case "bounty_active" -> GuildTips.WAR_BOUNTY_ALREADY_ACTIVE;
            case "track_cooldown" -> GuildTips.WAR_TRACK_COOLDOWN;
            case "feud_active" -> GuildTips.WAR_FEUD_ALREADY_ACTIVE;
            case "feud_cooldown" -> GuildTips.WAR_FEUD_COOLDOWN;
            case "feud_not_found" -> GuildTips.WAR_FEUD_NOT_FOUND;
            default -> throw new IllegalStateException("no tip mapped for guild war refusal: " + code);
        };
    }

    private static TipInfoMessage tip(int tipId) {
        return TipInfoMessage.newBuilder().setId(tipId).build();
    }

    /** 缺行按全 0 处理，各项由 {@link #or} 换成内置缺省值。 */
    private GuildWarRuleTable rule() {
        return tables.get().guildWarRule().find(GuildWarRules.RULE_ROW_ID).orElse(GuildWarRuleTable.getDefaultInstance());
    }

    private static int or(int configured, int fallback) {
        return configured > 0 ? configured : fallback;
    }

    /** 发不出永久号就整体失败，不拿时间戳之类的值顶替。 */
    private long mintOrRefuse() {
        try {
            return ids.getAsLong();
        } catch (RuntimeException e) {
            log.warn("[guild-war] minting a permanent id failed: {}", e.toString());
            throw refuse(GuildTips.ID_GEN_UNAVAILABLE);
        }
    }

    private Lease lease() {
        return new Lease(nowMs.getAsLong() + assetLeaseMs, AssetOpDecisions.leaseToken(LEASE_TOKENS));
    }

    static AssetBundle buildRewardBundle(long silver, int item1Id, int item1Count, int item2Id, int item2Count) {
        AssetBundle.Builder b = AssetBundle.newBuilder();
        if (silver > 0) {
            b.addCurrencies(AssetCurrency.newBuilder()
                    .setCurrencyType(CurrencyType.CURRENCY_TYPE_GOLD_VALUE)
                    .setAmount(silver));
        }
        if (item1Id != 0 && item1Count > 0) {
            b.addItems(AssetItem.newBuilder().setConfigId(item1Id).setCount(item1Count));
        }
        if (item2Id != 0 && item2Count > 0) {
            b.addItems(AssetItem.newBuilder().setConfigId(item2Id).setCount(item2Count));
        }
        return (b.getCurrenciesCount() == 0 && b.getItemsCount() == 0) ? null : b.build();
    }

    private static AssetBundle silverBundle(long silver) {
        return buildRewardBundle(silver, 0, 0, 0, 0);
    }

    /**
     * 玩家请求提交之后当场投一次，返回回包该报的状态。只有这一次真的终结了才报终态；被改期（背包满、不在线、scene 忙）、投递出错、
     * 预算不够都报 PENDING：行已提交、带着租约，由重投循环接手并在终结时推送。没有指令（没有银两与物品）按已到账报。
     */
    private GuildAssetOrderStatus deliverNow(AssetOp op, Deadline d) {
        if (op == null) {
            return GuildAssetOrderStatus.GUILD_ASSET_ORDER_STATUS_APPLIED;
        }
        long budget = Math.min(GuildLimits.ASSET_SYNC_BUDGET_MS, d.remainingMillis() - GuildLimits.ASSET_SYNC_TAIL_RESERVE_MS);
        if (ports.assetLoop() == null || budget < GuildLimits.ASSET_SYNC_MIN_BUDGET_MS) {
            return GuildAssetOrderStatus.GUILD_ASSET_ORDER_STATUS_PENDING;
        }
        try {
            AssetOpProcessor.Processed processed = ports.assetLoop().processOne(op, DeliveryOrigin.SYNC, budget)
                    .get(budget + GuildLimits.ASSET_SETTLE_BUDGET_MS, TimeUnit.MILLISECONDS);
            if (processed.finalized()) {
                return EconomyViews.orderViewOf(AssetOpStatus.toRecord(processed.status()), 0, 0).status();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("[guild-war] immediate delivery is inconclusive, left to the redelivery loop op_id={}: {}", Long.toUnsignedString(op.opId()), e.toString());
        }
        return GuildAssetOrderStatus.GUILD_ASSET_ORDER_STATUS_PENDING;
    }

    /** 没有人拿着回包的那几条路（对局结算、到期退款、待入账补发）：投出去就不等，终结时照常推送收款人。 */
    private void deliverInBackground(AssetOp op) {
        if (op != null && ports.assetLoop() != null) {
            ports.assetLoop().processOne(op, DeliveryOrigin.LOOP, GuildLimits.ASSET_SYNC_BUDGET_MS);
        }
    }

    private Map<Long, Profile> profilesOf(Collection<Long> playerIds, Deadline d) {
        Set<Long> wanted = new LinkedHashSet<>(playerIds);
        wanted.remove(0L);
        return wanted.isEmpty() ? Map.of() : ports.profiles().profilesOf(wanted, Deadline.after(PROFILE_LOOKUP_BUDGET_MS).earlierOf(d));
    }

    private Map<Long, String> resolveNames(Collection<Long> playerIds, Deadline d) {
        return namesIn(profilesOf(playerIds, d));
    }

    private static Map<Long, String> namesIn(Map<Long, Profile> profiles) {
        Map<Long, String> names = new HashMap<>();
        profiles.forEach((id, profile) -> names.put(id, profile.name()));
        return names;
    }

    private static String nameIn(Map<Long, String> names, long id) {
        return names.getOrDefault(id, "");
    }

    private static <T> T firstOr(List<T> list, T fallback) {
        return list.isEmpty() ? fallback : list.get(0);
    }

    /**
     * 等级够不够参战门槛。没读到不按 0 级判：开局与发追杀令回「服务繁忙」，面板只把按钮置灰。
     * shortcut: 每次都读库；野外点选把读压推上来时，再把到过门槛的人在本进程里记一阵（权威仓记一小时）。
     */
    private LevelCheck levelOf(Profile profile) {
        if (profile == null) {
            return LevelCheck.UNREAD;
        }
        return profile.level() < or(rule().getMinLevel(), GuildWarRules.DEFAULT_MIN_LEVEL) ? LevelCheck.TOO_LOW : LevelCheck.REACHED;
    }

    private Map<Long, Team> teamsOf(Collection<Long> playerIds, Deadline d) {
        return playerIds.isEmpty() ? Map.of() : ports.teams().teamsOf(playerIds, Deadline.after(TEAM_LOOKUP_BUDGET_MS).earlierOf(d));
    }

    /** 一次读齐一批玩家的参战事实，一人一份。等级读不到只记成 {@link LevelCheck#UNREAD}，由各处按自己的用途处理；别的读不到都报错。 */
    private Map<Long, Fighter> loadFighters(int zoneId, Collection<Long> playerIds, Deadline d) throws SQLException {
        Map<Long, PlayerGuild> guilds = store.guildsOfPlayers(playerIds);
        Map<Long, PlayerStance> stances = store.playerStances(playerIds);
        Map<Long, SceneLocation> scenes = ports.scenes().locate(zoneId, playerIds, d);
        Map<Long, Long> battles = ports.battleLocks().battlesOf(playerIds, d);
        Map<Long, Profile> profiles = profilesOf(playerIds, d);
        MergedZoneResolver zones = ports.zones().get();
        Map<Long, Fighter> fighters = new HashMap<>();
        for (long id : playerIds) {
            PlayerGuild guild = guilds.getOrDefault(id, PlayerGuild.NONE);
            SceneLocation scene = scenes.getOrDefault(id, SceneLocation.NOWHERE);
            int leylineId = zones.sameFinalZone(scene.zoneId(), zoneId)
                    ? GuildWarRules.leylineByScene(scene.sceneConfigId()).map(LeylineMeta::id).orElse(0) : 0;
            fighters.put(id, new Fighter(guild, zones.sameFinalZone(guild.zoneId(), zoneId), levelOf(profiles.get(id)),
                    stances.getOrDefault(id, PlayerStance.DEFAULT), battles.getOrDefault(id, 0L), scene, leylineId));
        }
        return fighters;
    }

    /** 一名挂牌迎战、此刻在线的异帮玩家；battleId 为 0 = 没在打。 */
    private record OpenChallenger(PlayerStateRow state, PlayerGuild guild, long battleId) {
    }

    /** 本区挂牌迎战、此刻在线、到了等级门槛的异帮玩家，最近活动的在前。总览的活人名单与一键开战共用。 */
    private List<OpenChallenger> openChallengers(long playerId, GuildData own, int zoneId, Deadline d) throws SQLException {
        List<PlayerStateRow> open = store.listOpenChallengePlayers(zoneId, OPEN_CHALLENGER_SCAN);
        List<Long> ids = open.stream().map(PlayerStateRow::playerId).toList();
        Map<Long, PlayerGuild> guilds = store.guildsOfPlayers(ids);
        Map<Long, Long> battles = ports.battleLocks().battlesOf(ids, d);
        Set<Long> online = ports.online().onlineOf(ids, d);
        Map<Long, Profile> profiles = profilesOf(ids, d);
        MergedZoneResolver zones = ports.zones().get();
        List<OpenChallenger> challengers = new ArrayList<>();
        for (PlayerStateRow state : open) {
            long id = state.playerId();
            PlayerGuild guild = guilds.getOrDefault(id, PlayerGuild.NONE);
            if (id != playerId && guild.guildId() != 0 && guild.guildId() != own.guildId() && online.contains(id)
                    && zones.sameFinalZone(guild.zoneId(), zoneId) && levelOf(profiles.get(id)) != LevelCheck.TOO_LOW) {
                challengers.add(new OpenChallenger(state, guild, battles.getOrDefault(id, 0L)));
            }
        }
        return challengers;
    }

    // ================================================================ 1. 总览

    public GetGuildWarOverviewResponse getGuildWarOverview(long playerId, GetGuildWarOverviewRequest req, Deadline d) {
        return asMember(playerId, d, t -> GetGuildWarOverviewResponse.newBuilder().setErrorMessage(tip(t)).build(),
                (guild, zoneId) -> new Overview(playerId, guild, zoneId, d).build());
    }

    /**
     * 总览页一次请求的上下文。名单类的数据先读齐，再拼回包；按人、按帮取的都是一次批量读，名单多长往返次数都一样。
     * 除了昵称，哪一处读失败都整页报错，不拿「读不到」当「没有」：玩家会照着缺了一半的面板去开战、悬赏。
     */
    private final class Overview {
        private final long playerId;
        private final GuildData guild;
        private final int zoneId;
        private final Deadline d;
        private final long now = nowMs.getAsLong();
        private final int weekKey = GameDay.weekKey(now);
        private final GuildWarRuleTable rule = rule();
        private final List<LeylineRow> leylines;
        private final PlayerStateRow my;
        private final WeeklyProgressRow progress;
        private final WeeklyProgressRow firstWin;
        private final int bountyPayoutsToday;
        private final int publicBountiesToday;
        private final Set<Long> rivals;
        private final List<OpenChallenger> challengers;
        /** 挂牌的人各自的队伍；null = 没读到。 */
        private final Map<Long, Team> challengerTeams;
        private final List<PlayerStateRow> streakLeaders;
        private final Map<Long, PlayerGuild> leaderGuilds;
        private final Map<Long, Long> leaderBattles;
        private final List<BountyRow> bounties;
        private final Map<Long, Long> bountyByTarget = new HashMap<>();
        private final List<BattleRow> recentBattles;
        /** 近 24 小时的对局，与从中认出来的仇敌。 */
        private final List<BattleRow> inWindow;
        private final List<LostBattle> enemies;
        /** 本人、追杀榜上的目标与仇敌：能不能动手要的是同一批事实。 */
        private final Map<Long, Fighter> fighters;
        /** 帮会号 0（无主灵脉、灵脉守卫）与查不到的帮都下发空串：客户端按帮会号补本地化占位。 */
        private final Map<Long, String> guildNames;
        private final Map<Long, String> names;
        private final GetGuildWarOverviewResponse.Builder page = GetGuildWarOverviewResponse.newBuilder();

        Overview(long playerId, GuildData guild, int zoneId, Deadline d) throws SQLException {
            this.playerId = playerId;
            this.guild = guild;
            this.zoneId = zoneId;
            this.d = d;
            int dayKey = GameDay.dayKey(now);
            leylines = store.ensureZoneLeylines(zoneId, now);
            my = store.getOrDefaultPlayerState(playerId, zoneId, weekKey);
            progress = store.getOrDefaultWeeklyProgress(guild.guildId(), weekKey);
            firstWin = store.getOrDefaultWeeklyProgress(guild.guildId(), 0);
            bountyPayoutsToday = store.bountyPayoutsToday(playerId, dayKey);
            publicBountiesToday = store.publicBountiesToday(guild.guildId(), dayKey);
            rivals = new LinkedHashSet<>(store.listRivals(guild.guildId(), weekKey));
            challengers = openChallengers(playerId, guild, zoneId, d).stream().limit(LIVE_TARGET_LIMIT).toList();
            streakLeaders = store.listStreakLeaders(zoneId, STREAK_LEADER_LIMIT);
            List<Long> leaders = streakLeaders.stream().map(PlayerStateRow::playerId).toList();
            leaderGuilds = store.guildsOfPlayers(leaders);
            leaderBattles = ports.battleLocks().battlesOf(leaders, d);
            bounties = store.listActiveBounties(zoneId, guild.guildId(), now);
            recentBattles = store.listRecentBattles(guild.guildId(), RECENT_BATTLE_LIMIT);
            inWindow = recentBattles.stream().takeWhile(b -> now <= b.finishedAtMs() + GuildWarRoster.GRIEVANCE_WINDOW_MS).toList();
            enemies = GuildWarRoster.recentEnemies(inWindow, guild.guildId());
            Set<Long> subjects = new LinkedHashSet<>(List.of(playerId));
            bounties.forEach(b -> subjects.add(b.targetPlayerId()));
            enemies.forEach(lost -> subjects.add(lost.winner().firstId()));
            fighters = loadFighters(zoneId, subjects, d);
            // 队伍在组队服务那边，读不到不拦整页：面板上大半功能用不着它，人数下发 0
            Map<Long, Team> teams = null;
            try {
                teams = teamsOf(challengers.stream().map(c -> c.state().playerId()).toList(), d);
            } catch (RuntimeException e) {
                log.error("[guild-war] party sizes of open challengers are unknown: {}", e.toString());
            }
            challengerTeams = teams;

            Set<Long> namedGuilds = new LinkedHashSet<>(rivals);
            leylines.forEach(l -> namedGuilds.add(l.ownerGuildId()));
            Set<Long> namedPlayers = new LinkedHashSet<>(List.of(progress.mvp1PlayerId(), progress.mvp2PlayerId()));
            namedPlayers.add(firstWin.firstWinPlayer1Id());
            namedPlayers.add(firstWin.firstWinPlayer2Id());
            for (BountyRow b : bounties) {
                bountyByTarget.put(b.targetPlayerId(), b.bountyId());
                namedGuilds.add(b.targetGuildId());
                namedGuilds.add(b.issuerGuildId());
                namedPlayers.add(b.targetPlayerId());
            }
            for (BattleRow b : recentBattles) {
                namedGuilds.add(b.attackerGuildId());
                namedGuilds.add(b.defenderGuildId());
            }
            guildNames = store.guildNames(namedGuilds);
            challengers.forEach(c -> namedPlayers.add(c.state().playerId()));
            namedPlayers.addAll(leaders);
            names = resolveNames(namedPlayers, d);
        }

        GetGuildWarOverviewResponse build() throws SQLException {
            GoldLeylineWindow gold = GuildWarRules.goldLeylineForHour(now);
            page.setServerTimeMs(now)
                    .setWeekKey(weekKey)
                    .setNextWeeklyResetMs(GameDay.nextWeeklyResetMillis(now))
                    .setGoldLeylineId(gold.leylineId())
                    .setGoldLeylineEndsAtMs(gold.endsAtMs())
                    .setActiveBattleId(fighters.get(playerId).battleId())
                    .setPublicBountyUsedToday(publicBountiesToday)
                    .setPublicBountyDailyLimit(or(rule.getBountyPublicDailyLimit(), GuildWarRules.DEFAULT_BOUNTY_PUBLIC_DAILY_LIMIT))
                    .setMyStance(stanceView(rule, my, bountyPayoutsToday));
            GuildData.Member self = guild.member(playerId);
            if (self != null) {
                page.setContributionBalance(self.contributionBalance());
            }
            addLeylinesAndHonor(gold.leylineId());
            addMilestonesAndDividend();
            addLiveTargets();
            addStreakBounties();
            store.listGarrisonSlots(guild.guildId()).forEach(slot -> page.addGarrisonSlots(garrisonView(slot)));
            addBounties();
            addRecentLogs();
            addEnemies();
            addFeud();
            return page.build();
        }

        private void addLeylinesAndHonor(int goldLeylineId) throws SQLException {
            GuildWarBannerHonorView.Builder honor = GuildWarBannerHonorView.newBuilder();
            for (LeylineRow leyline : leylines) {
                long owner = leyline.ownerGuildId();
                if (owner == guild.guildId()) {
                    honor.setOccupiedLeylineId(leyline.leylineId());
                }
                int sceneConfigId = GuildWarRules.leylineById(leyline.leylineId()).map(LeylineMeta::sceneConfigId).orElse(0);
                RecommendedChannel channel = sceneConfigId == 0 ? RecommendedChannel.NONE
                        : ports.scenes().recommendedChannel(zoneId, sceneConfigId);
                page.addLeylines(GuildWarLeylineView.newBuilder()
                        .setLeylineId(leyline.leylineId())
                        .setSceneConfigId(sceneConfigId)
                        .setOwnerGuildId(owner)
                        .setOwnerGuildName(nameIn(guildNames, owner))
                        .setBannerHp(leyline.bannerHp())
                        .setBannerMaxHp(or(rule.getLeylineMaxBannerHp(), GuildWarRules.DEFAULT_LEYLINE_MAX_HP))
                        .setShieldUntilMs(leyline.shieldUntilMs())
                        // 易主之前响的那次警报是上一个主人的，新主人的灵脉不算正被攻打
                        .setUnderSiege(owner != 0 && leyline.lastSiegeAlertMs() > leyline.capturedAtMs()
                                && now < leyline.lastSiegeAlertMs() + UNDER_SIEGE_WINDOW_MS)
                        .setIsGoldLeyline(leyline.leylineId() == goldLeylineId)
                        .setGarrisonCount(owner == 0 ? 0 : store.listGarrisonSlots(owner).size())
                        .setRecommendedSceneId(channel.sceneId())
                        .setRecommendedChannelNo(channel.channelNo()));
            }
            for (long rival : rivals) {
                honor.addRivalGuildIds(rival).addRivalGuildNames(nameIn(guildNames, rival));
            }
            for (long mvp : new long[] {progress.mvp1PlayerId(), progress.mvp2PlayerId()}) {
                if (mvp != 0) {
                    honor.addWeeklyMvpPlayerIds(mvp).addWeeklyMvps(nameIn(names, mvp));
                }
            }
            if (firstWin.firstWinAtMs() > 0) {
                honor.setFirstWinAtMs(firstWin.firstWinAtMs());
                for (long winner : new long[] {firstWin.firstWinPlayer1Id(), firstWin.firstWinPlayer2Id()}) {
                    if (winner != 0) {
                        honor.addFirstWinPlayerIds(winner).addFirstWinNames(nameIn(names, winner));
                    }
                }
            }
            page.setBannerHonor(honor);
        }

        private void addMilestonesAndDividend() {
            DividendRule dividend = DividendRule.of(rule);
            boolean qualified = my.weeklyMerit() >= dividend.minPersonalMerit();
            for (GuildWarMilestoneTable row : tables.get().guildWarMilestone().all()) {
                boolean claimed = (my.milestoneClaimedMask() & (1 << (row.getId() - 1))) != 0;
                page.addMilestones(milestoneView(row, progress.guildMerit(), claimed,
                        !claimed && qualified && progress.guildMerit() >= row.getRequiredGuildMerit()));
            }
            int claimedShares = my.dividendClaimedCount();
            page.setDividend(dividendView(dividend, dividend.claimable(progress.dividendPoolCount(), claimedShares, my.weeklyMerit()),
                    claimedShares, progress.dividendPoolCount()));
        }

        /** 他那一队的人数，没组队是 1；0 = 没读到。 */
        private int partySizeOf(long challenger) {
            if (challengerTeams == null) {
                return 0;
            }
            Team team = challengerTeams.get(challenger);
            return team == null ? 1 : Math.max(1, team.memberIds().size());
        }

        private void addLiveTargets() {
            for (OpenChallenger c : challengers) {
                long pid = c.state().playerId();
                page.addLiveTargets(GuildWarLiveTargetView.newBuilder()
                        .setPlayerId(pid)
                        .setPlayerName(nameIn(names, pid))
                        .setGuildId(c.guild().guildId())
                        .setGuildName(c.guild().name())
                        .setPartySize(partySizeOf(pid))
                        .setStreak(c.state().streakCount())
                        .setInBattle(c.battleId() != 0)
                        .setBattleId(c.battleId())
                        .setIsRivalGuild(rivals.contains(c.guild().guildId()))
                        .setActiveBountyId(bountyByTarget.getOrDefault(pid, 0L)));
            }
        }

        private void addStreakBounties() {
            for (PlayerStateRow leader : streakLeaders) {
                PlayerGuild leaderGuild = leaderGuilds.getOrDefault(leader.playerId(), PlayerGuild.NONE);
                BonusReward jackpot = GuildWarRules.streakBountyJackpot(leader.streakCount(), leader.streakDistinctCount());
                if (leaderGuild.guildId() == 0 || leaderGuild.guildId() == guild.guildId() || jackpot.isZero()) {
                    continue;
                }
                long battleId = leaderBattles.getOrDefault(leader.playerId(), 0L);
                page.addStreakBounties(GuildWarStreakBountyView.newBuilder()
                        .setPlayerId(leader.playerId())
                        .setPlayerName(nameIn(names, leader.playerId()))
                        .setGuildId(leaderGuild.guildId())
                        .setGuildName(leaderGuild.name())
                        .setStreak(leader.streakCount())
                        .setBonusContribution(jackpot.contribution())
                        .setBonusSilver(jackpot.silver())
                        .setInBattle(battleId != 0)
                        .setBattleId(battleId));
            }
        }

        private void addBounties() {
            int killsToTear = GuildWarRules.counterKillTearOf(rule);
            Fighter self = fighters.get(playerId);
            for (BountyRow b : bounties) {
                Fighter target = fighters.get(b.targetPlayerId());
                page.addBounties(bountyView(b, killsToTear)
                        .setTargetName(nameIn(names, b.targetPlayerId()))
                        .setTargetGuildName(nameIn(guildNames, b.targetGuildId()))
                        .setIssuerGuildName(nameIn(guildNames, b.issuerGuildId()))
                        .setCounterKills(b.counterKills())
                        .setLastSceneConfigId(target.scene().sceneConfigId())
                        .setLastChannelNo(target.scene().channelNo())
                        .setTargetInSafeZone(target.inSafeZone())
                        .setTargetOnline(target.online())
                        .setNextTrackAtMs(my.nextTrackAtMs())
                        .setCanDirectAttack(b.status() == GuildWarBountyStatus.GUILD_WAR_BOUNTY_STATUS_ACTIVE_VALUE
                                && GuildWarRoster.selfTip(self) == 0
                                && GuildWarRoster.targetTip(GuildWarTargetKind.GUILD_WAR_TARGET_KIND_BOUNTY, self, target, now) == 0));
            }
        }

        /** 近 30 场大事记。 */
        private void addRecentLogs() {
            for (BattleRow b : recentBattles) {
                GuildWarBattleSummary sum = GuildWarBattleSummary.decode(b.summaryPayload());
                page.addRecentLogs(GuildWarRecentLogView.newBuilder()
                        .setBattleId(b.battleId())
                        .setWarBattleKindValue(b.warBattleKind())
                        .setLeylineId(b.leylineId())
                        .setAttackerGuildName(sum.attackerGuildName().isEmpty() ? nameIn(guildNames, b.attackerGuildId()) : sum.attackerGuildName())
                        .setDefenderGuildName(sum.defenderGuildName().isEmpty() ? nameIn(guildNames, b.defenderGuildId()) : sum.defenderGuildName())
                        .setOutcome(b.outcome())
                        .setRounds(b.totalRounds())
                        .setBannerHpDelta(b.bannerHpAfter() - b.bannerHpBefore())
                        .setBountyOutcomeTag(b.bountyOutcomeTag())
                        .setSelfParticipated(sum.attackerIds().contains(playerId) || sum.defenderIds().contains(playerId))
                        .setFinishedAtMs(b.finishedAtMs())
                        .setAttackerGuildId(b.attackerGuildId())
                        .setDefenderGuildId(b.defenderGuildId())
                        .addAllAttackerPlayerIds(sum.attackerIds())
                        .addAllAttackerNames(sum.attackerNames())
                        .addAllDefenderPlayerIds(sum.defenderIds())
                        .addAllDefenderNames(sum.defenderNames()));
            }
        }

        /** 近 24 小时仇敌录。能不能发单在这里先告诉玩家：在场的受害者本人或长老以上才行；好友与同账号到发布时才核。 */
        private void addEnemies() {
            boolean officer = isOfficer(guild, playerId);
            for (LostBattle lost : enemies) {
                long enemy = lost.winner().firstId();
                int blockedTip = GuildWarRoster.bountyTargetTip(fighters.get(enemy), guild.guildId());
                if (bountyByTarget.containsKey(enemy)) {
                    blockedTip = GuildTips.WAR_BOUNTY_ALREADY_ACTIVE;
                } else if (blockedTip == 0 && !officer
                        && !GuildWarRoster.grievanceOf(inWindow, guild.guildId(), enemy, playerId).beatViewer()) {
                    blockedTip = GuildTips.RANK_TOO_LOW;
                }
                page.addEnemies(GuildWarEnemyView.newBuilder()
                        .setPlayerId(enemy)
                        .setPlayerName(lost.winner().firstName())
                        .setGuildId(lost.winner().guildId())
                        .setGuildName(nameIn(guildNames, lost.winner().guildId()))
                        .setVictimPlayerId(lost.loser().firstId())
                        .setVictimName(lost.loser().firstName())
                        .setBattleKindValue(lost.battle().warBattleKind())
                        .setOccurredAtMs(lost.battle().finishedAtMs())
                        .setCanPostBounty(blockedTip == 0)
                        .setBlockedTipId(blockedTip));
            }
        }

        /**
         * 约战条、发战书冷却与上一场战报。到点后、结算宽限内的约战还没收官：不再展示为进行中（新开的局不算约战），
         * 但收官前两帮都发不了新战书，所以发战书按钮冷却到收官时刻，免得点了才被拒。
         *
         * <p>收官只有把它写成终局的那一次读知道，所以这一段放在最后、读完紧接着就播报：前面的读失败整页报错时还没有收官，播报不会丢。
         */
        private void addFeud() throws SQLException {
            FeudRow current = currentFeud(guild.guildId(), now, d).orElse(null);
            long nextIssueAt = store.feudCooldownEndsAt(guild.guildId(), GuildWarRules.DEFAULT_FEUD_COOLDOWN_SEC, now);
            if (current != null && current.endsAtMs() > 0 && now >= current.endsAtMs()) {
                nextIssueAt = Math.max(nextIssueAt, GuildWarRules.feudSettleAtMs(current.endsAtMs()));
            } else if (current != null) {
                page.setActiveFeud(feudView(current));
            }
            page.setNextFeudIssueAtMs(nextIssueAt);
            store.getLastFinishedFeud(guild.guildId()).ifPresent(f -> page.setLastFinishedFeud(feudView(f)));
        }
    }

    /** 「我的姿态」，总览与切姿态的回包共用：客户端拿到哪一份都整块替换，少填一项，面板上那一项就变成 0。 */
    private static GuildWarStanceView stanceView(GuildWarRuleTable rule, PlayerStateRow st, int bountyPayoutsToday) {
        return GuildWarStanceView.newBuilder()
                .setPeaceMode(st.peaceMode() != 0)
                .setPeaceReadyAtMs(st.peaceReadyAtMs())
                .setOpenChallenge(st.openChallenge() != 0)
                .setProtectUntilMs(st.protectUntilMs())
                .setMyStreak(st.streakCount())
                .setMyWeeklyMerit(st.weeklyMerit())
                .setMyBountyPayoutsToday(bountyPayoutsToday)
                .setMyBountyPayoutLimit(or(rule.getBountyDailyPayoutLimit(), GuildWarRules.DEFAULT_BOUNTY_DAILY_PAYOUT_CAP))
                .setBountyProtectUntilMs(st.bountyImmunityUntilMs())
                .setNextGarrisonRefreshMs(st.nextGarrisonRefreshMs())
                .setNextTrackAtMs(st.nextTrackAtMs())
                .build();
    }

    /** 分红一栏，总览与领分红的回包共用，客户端同样整块替换。 */
    private static GuildWarDividendView dividendView(DividendRule rule, int claimable, int claimedThisWeek, int producedThisWeek) {
        return GuildWarDividendView.newBuilder()
                .setClaimableCount(claimable)
                .setClaimedThisWeek(claimedThisWeek)
                .setWeeklyCap(rule.playerWeeklyCap())
                .setGuildProducedThisWeek(producedThisWeek)
                .setGuildWeeklyCap(rule.guildWeeklyCap())
                .setMinPersonalMerit(rule.minPersonalMerit())
                .build();
    }

    private static GuildWarGarrisonSlotView garrisonView(GarrisonRow slot) {
        return GuildWarGarrisonSlotView.newBuilder()
                .setSlotIndex(slot.slotIndex())
                .setPlayerId(slot.playerId())
                .setPlayerName(slot.playerName())
                .setLevel(slot.level())
                .setAppearanceId(slot.appearanceId())
                .setPetName(slot.petName())
                .setPetTableId(slot.petTableId())
                .setUpdatedMs(slot.updatedMs())
                .build();
    }

    /** 总览与领取回包共用；奖励只下发物品号与数量。guildMerit 只有总览填，领取回包给 0。 */
    private static GuildWarMilestoneView milestoneView(GuildWarMilestoneTable row, long guildMerit, boolean claimed, boolean claimable) {
        GuildWarMilestoneView.Builder view = GuildWarMilestoneView.newBuilder()
                .setMilestoneId(row.getId())
                .setRequiredMerit(row.getRequiredGuildMerit())
                .setGuildMerit(guildMerit)
                .setClaimed(claimed)
                .setClaimable(claimable)
                .setRewardSilver(row.getRewardSilver())
                .setRewardContribution(row.getRewardContribution());
        if (row.getRewardItem1Id() != 0) {
            view.addRewardItems(GuildRewardItem.newBuilder().setItemId(row.getRewardItem1Id()).setCount(row.getRewardItem1Count()));
        }
        if (row.getRewardItem2Id() != 0) {
            view.addRewardItems(GuildRewardItem.newBuilder().setItemId(row.getRewardItem2Id()).setCount(row.getRewardItem2Count()));
        }
        return view.build();
    }

    /** 总览与发单回包共用的部分。 */
    private static GuildWarBountyView.Builder bountyView(BountyRow b, int killsToTear) {
        return GuildWarBountyView.newBuilder()
                .setBountyId(b.bountyId())
                .setTargetPlayerId(b.targetPlayerId())
                .setTargetGuildId(b.targetGuildId())
                .setIssuerGuildId(b.issuerGuildId())
                .setTierValue(b.tier())
                .setRewardSilver(b.escrowSilver())
                .setPublicBoard(b.publicBoard() != 0)
                .setStatusValue(b.status())
                .setCounterKillsToTear(killsToTear)
                .setExpiresAtMs(b.expiresAtMs());
    }

    private static GuildWarFeudView feudView(FeudRow f) {
        return GuildWarFeudView.newBuilder()
                .setFeudId(f.feudId())
                .setIssuerGuildId(f.issuerGuildId())
                .setIssuerGuildName(f.issuerGuildName())
                .setTargetGuildId(f.targetGuildId())
                .setTargetGuildName(f.targetGuildName())
                .setStatusValue(f.status())
                .setIssuerWins(f.issuerWins())
                .setTargetWins(f.targetWins())
                .setIssuerMerit(f.issuerMerit())
                .setTargetMerit(f.targetMerit())
                .setCreatedAtMs(f.createdAtMs())
                .setAcceptDeadlineMs(f.acceptDeadlineMs())
                .setStartedAtMs(f.startedAtMs())
                .setEndsAtMs(f.endsAtMs())
                .setWinnerGuildId(f.winnerGuildId())
                .build();
    }

    // ================================================================ 2. 战意（和平免战 / 挂牌迎战）

    public SetGuildWarStanceResponse setGuildWarStance(long playerId, SetGuildWarStanceRequest req, Deadline d) {
        return asMember(playerId, d, t -> SetGuildWarStanceResponse.newBuilder().setErrorMessage(tip(t)).build(), (guild, zoneId) -> {
            long now = nowMs.getAsLong();
            int weekKey = GameDay.weekKey(now);
            PlayerStateRow current = store.getOrDefaultPlayerState(playerId, zoneId, weekKey);
            // 回包要用的计数先于改姿态读：改完再读失败，玩家会以为没切成
            int bountyPayoutsToday = store.bountyPayoutsToday(playerId, GameDay.dayKey(now));
            boolean peace = req.hasSetPeaceMode() ? req.getSetPeaceMode() : current.peaceMode() != 0;
            // 从战意切回和平要脱战满冷却，人在主城立刻生效。冷却由结算写下，正在打的这一局还没写，所以另看战斗锁：
            // 不看它，打到一半切成和平，一出战斗就没人能还手
            boolean inSafeZone = false;
            if (peace && current.peaceMode() == 0) {
                SceneLocation at = ports.scenes().locate(zoneId, List.of(playerId), d).get(playerId);
                inSafeZone = at != null && at.sceneConfigId() == GuildWarRules.SAFE_ZONE_SCENE_ID; // 认不出的图不算主城，不然就绕过了冷却
                if (!inSafeZone && ports.battleLocks().battlesOf(List.of(playerId), d).containsKey(playerId)) {
                    throw refuse(GuildTips.WAR_PEACE_COOLDOWN);
                }
            }
            GuildWarRuleTable rule = rule();
            PlayerStateRow updated = store.updateStance(playerId, zoneId, weekKey, peace,
                    req.hasSetOpenChallenge() ? req.getSetOpenChallenge() : current.openChallenge() != 0, inSafeZone, now,
                    or(rule.getPeaceCooldownSec(), GuildWarRules.DEFAULT_PEACE_COOLDOWN_SEC));
            return SetGuildWarStanceResponse.newBuilder().setServerTimeMs(now).setMyStance(stanceView(rule, updated, bountyPayoutsToday)).build();
        });
    }

    // ================================================================ 3. 守旗阵

    /** action：1 登记 / 刷新本人，2 下阵（本人，或帮主 / 长老撤下他人），3 帮主 / 长老把某人的槽位置顶。 */
    public RegisterGuildWarGarrisonResponse registerGuildWarGarrison(long playerId, RegisterGuildWarGarrisonRequest req, Deadline d) {
        return asMember(playerId, d, t -> RegisterGuildWarGarrisonResponse.newBuilder().setErrorMessage(tip(t)).build(), (guild, zoneId) -> {
            long target = req.getTargetPlayerId() == 0 ? playerId : req.getTargetPlayerId();
            RegisterGuildWarGarrisonResponse.Builder reply = RegisterGuildWarGarrisonResponse.newBuilder();
            List<GarrisonRow> slots;
            switch (req.getAction()) {
                case 1 -> {
                    // 只能登记自己：快照是本人此刻的养成
                    if (target != playerId) {
                        throw refuse(GuildTips.NO_PERMISSION);
                    }
                    GarrisonRegistration registered = registerOwnGarrison(playerId, guild, zoneId, d);
                    slots = registered.slots();
                    reply.setNextRefreshAtMs(registered.nextRefreshMs());
                }
                case 2 -> slots = store.withdrawGarrison(guild.guildId(), playerId, target);
                case 3 -> slots = store.promoteGarrison(guild.guildId(), playerId, target);
                default -> throw refuse(GuildTips.NO_PERMISSION);
            }
            slots.forEach(slot -> reply.addGarrisonSlots(garrisonView(slot)));
            return reply.build();
        });
    }

    /** 冷却预读 → 事务之外向 scene 抓拍本人此刻的养成 → 校验快照 → 入库（锁内再判一次冷却，那一次才作数）。 */
    private GarrisonRegistration registerOwnGarrison(long playerId, GuildData guild, int zoneId, Deadline d) throws SQLException {
        long now = nowMs.getAsLong();
        int weekKey = GameDay.weekKey(now);
        if (now < store.getOrDefaultPlayerState(playerId, zoneId, weekKey).nextGarrisonRefreshMs()) {
            throw refuse(GuildTips.WAR_GARRISON_COOLDOWN);
        }
        BattlePlayerSnapshot snapshot = captureOwnSnapshot(playerId, d);
        byte[] payload = snapshot.toByteArray();
        if (snapshot.getPlayerId() != playerId || payload.length > MAX_GARRISON_SNAPSHOT_BYTES) {
            log.error("[guild-war] garrison snapshot from scene is unusable player={} snapshot_player={} bytes={}", Long.toUnsignedString(playerId),
                    Long.toUnsignedString(snapshot.getPlayerId()), payload.length);
            throw refuse(GuildTips.WAR_SERVICE_BUSY);
        }
        GuildWarRuleTable rule = rule();
        // 展示列都取自快照：守旗列表里看到的就是开打时守方的样子
        boolean hasPet = snapshot.getPetsCount() > 0;
        GarrisonRow row = new GarrisonRow(guild.guildId(), 0, playerId, snapshot.getPlayerName(), snapshot.getLevel(),
                snapshot.getAppearanceId(), hasPet ? snapshot.getPets(0).getPetName() : "",
                hasPet ? snapshot.getPets(0).getPetTableId() : 0, payload, now);
        return store.registerGarrison(zoneId, weekKey, row, now,
                or(rule.getGarrisonMaxSlots(), GuildWarRules.DEFAULT_GARRISON_MAX_SLOTS),
                or(rule.getGarrisonRefreshCooldownSec(), GuildWarRules.DEFAULT_GARRISON_REFRESH_COOLDOWN_SEC));
    }

    private BattlePlayerSnapshot captureOwnSnapshot(long playerId, Deadline d) {
        if (ports.garrison() == null) {
            throw refuse(GuildTips.WAR_SERVICE_BUSY);
        }
        Optional<CaptureGarrisonSnapshotResponse> captured;
        try {
            captured = ports.garrison().captureGarrisonSnapshot(playerId, d);
        } catch (RuntimeException e) {
            log.error("[guild-war] garrison snapshot capture failed player={}: {}", Long.toUnsignedString(playerId), e.toString());
            throw refuse(GuildTips.WAR_SERVICE_BUSY);
        }
        // 此刻没有节点持有他（跨区落点在途、断线重连中）：请他稍后再试，不算故障
        CaptureGarrisonSnapshotResponse reply = captured.orElseThrow(() -> refuse(GuildTips.BUSY_RETRY));
        if (reply.getErrorMessage().getId() != 0) {
            throw refuse(reply.getErrorMessage().getId());
        }
        return reply.getSnapshot();
    }

    // ================================================================ 4. 开战

    /** 一次开战定下来的模式与双方。garrison 与 defenders 都为空 = 打 battleConfigId 那份副本模板里的灵脉守卫。 */
    private record BattlePlan(MatchMode mode, GuildWarBattleKind kind, int battleConfigId, int leylineId, long bountyId, long defenderGuildId,
                              List<Long> attackers, List<Long> defenders, List<BattlePlayerSnapshot> garrison) {
    }

    /**
     * 开一局帮战。先把双方和各自队友的事实一次读齐，再按参战名单规则（{@link GuildWarRoster}）定谁上场，规则不许的、读不到的都不开局；
     * 在线、没在打、没在排队由撮合开局前逐人再核一遍。
     */
    public StartGuildWarBattleResponse startGuildWarBattle(long playerId, StartGuildWarBattleRequest req, Deadline d) {
        return asMember(playerId, d, t -> StartGuildWarBattleResponse.newBuilder().setErrorMessage(tip(t)).build(), (guild, zoneId) -> {
            try {
                return startBattle(playerId, guild, zoneId, req, d);
            } catch (Refused e) {
                return StartGuildWarBattleResponse.newBuilder().setErrorMessage(tip(e.tipId))
                        .setOffenderPlayerId(e.offenderId).setOffenderBattleId(e.battleId).build();
            }
        });
    }

    private StartGuildWarBattleResponse startBattle(long playerId, GuildData guild, int zoneId, StartGuildWarBattleRequest req, Deadline d)
            throws SQLException {
        if (ports.match() == null) {
            throw refuse(GuildTips.WAR_SERVICE_BUSY);
        }
        long now = nowMs.getAsLong();
        List<Long> targets = warTargets(playerId, guild, zoneId, req, now, d);
        List<Long> sides = new ArrayList<>(targets);
        sides.add(playerId);
        Map<Long, Team> teams;
        try {
            teams = teamsOf(sides, d);
        } catch (RuntimeException e) {
            // 不知道谁和谁一队就不开局：按单人开，等于把对方一队人拆开打，或让自己的队友被落下
            log.error("[guild-war] player {} cannot start a battle, teams are unreadable: {}", Long.toUnsignedString(playerId), e.toString());
            throw refuse(GuildTips.WAR_SERVICE_BUSY);
        }
        Set<Long> everyone = new LinkedHashSet<>(sides);
        teams.values().forEach(team -> everyone.addAll(team.memberIds()));
        Map<Long, Fighter> fighters = loadFighters(zoneId, everyone, d);
        Fighter self = fighters.get(playerId);
        if (self.guild().guildId() != guild.guildId()) { // 帮会缓存还没追上：刚离帮，或换了帮
            throw refuse(GuildTips.NOT_IN_GUILD);
        }
        if (self.battleId() != 0L) {
            throw new Refused(GuildTips.WAR_TARGET_IN_BATTLE, playerId, self.battleId());
        }
        int selfRefusal = GuildWarRoster.selfTip(self);
        if (selfRefusal != 0) {
            throw refuse(selfRefusal);
        }
        boolean quickAuto = req.getTargetKind() == GuildWarTargetKind.GUILD_WAR_TARGET_KIND_QUICK_AUTO;
        Roster roster = null;
        for (long target : targets) {
            try {
                roster = GuildWarRoster.resolve(req.getTargetKind(), playerId, target, teams, fighters, now);
                break;
            } catch (Refused e) {
                // 一键开战挨个试到能开的为止；指名道姓的只有一个目标，不行就回他为什么不行
                if (!quickAuto) {
                    throw e;
                }
            }
        }
        // 打守旗阵，或一键开战没有能打的活人：采信客户端指定的灵脉，没指定就打当期金脉
        BattlePlan plan = roster != null ? planPvp(roster, zoneId, guild.guildId(), now)
                : planSiege(GuildWarRoster.attackersOf(fighters, teams.get(playerId), playerId, false), req.getLeylineId(), quickAuto, zoneId,
                        guild.guildId(), now);
        return launch(playerId, guild, zoneId, plan, req.getClientRequestId(), now, d);
    }

    /**
     * 这次开战依次要试的目标：一键开战是几名挂牌的人，打守旗阵没有，其余恰好一名。追杀令号只在追杀榜入口采信、也只用来找目标，灵脉号只在打守旗阵时采信；
     * 其余一律由服务端按目标推。这两个号会冻结进开战上下文、决定结算时动哪座灵脉的旗、结哪张追杀令，乱采信就等于让任意一局去削第三方的旗、领别人的赏金。
     */
    private List<Long> warTargets(long playerId, GuildData guild, int zoneId, StartGuildWarBattleRequest req, long now, Deadline d)
            throws SQLException {
        long target;
        switch (req.getTargetKind()) {
            case GUILD_WAR_TARGET_KIND_LEYLINE_GARRISON -> {
                return List.of();
            }
            case GUILD_WAR_TARGET_KIND_QUICK_AUTO -> {
                return openChallengers(playerId, guild, zoneId, d).stream()
                        .filter(c -> c.battleId() == 0L && now >= c.state().protectUntilMs())
                        .map(c -> c.state().playerId()).limit(QUICK_AUTO_CANDIDATES).toList();
            }
            case GUILD_WAR_TARGET_KIND_BOUNTY -> {
                BountyRow bounty = store.getBounty(req.getBountyId()).orElse(null);
                if (!GuildWarRules.bountyHuntable(bounty, zoneId, guild.guildId(), now)) {
                    throw refuse(GuildTips.WAR_BOUNTY_NOT_FOUND);
                }
                target = bounty.targetPlayerId();
            }
            case GUILD_WAR_TARGET_KIND_FIELD_PLAYER, GUILD_WAR_TARGET_KIND_LIVE_PLAYER -> target = req.getTargetPlayerId();
            default -> throw refuse(GuildTips.WAR_TARGET_OFFLINE);
        }
        if (target == 0L || target == playerId) {
            throw refuse(GuildTips.CANNOT_TARGET_SELF);
        }
        return List.of(target);
    }

    private BattlePlan planPvp(Roster roster, int zoneId, long guildId, long now) throws SQLException {
        // 目标身上挂着本帮可接的追杀令（同区、全区榜或本帮发的单）就自动挂钩结单，从哪个入口点的都一样
        long target = roster.defenders().get(0);
        BountyRow bounty = store.activeBountiesByTargets(List.of(target), now).get(target);
        long bountyId = GuildWarRules.bountyHuntable(bounty, zoneId, guildId, now) ? bounty.bountyId() : 0L;
        GuildWarBattleKind kind;
        if (bountyId != 0L) {
            kind = GuildWarBattleKind.GUILD_WAR_BATTLE_KIND_BOUNTY_HUNT;
        } else if (!roster.onSite()) {
            kind = GuildWarBattleKind.GUILD_WAR_BATTLE_KIND_PANEL_PVP;
        } else {
            kind = roster.leylineId() != 0 ? GuildWarBattleKind.GUILD_WAR_BATTLE_KIND_LEYLINE_PVP
                    : GuildWarBattleKind.GUILD_WAR_BATTLE_KIND_FIELD_ROAD;
        }
        return new BattlePlan(MatchMode.MATCH_MODE_GUILD_WAR_PVP, kind, or(rule().getBattleConfigId(), 1), roster.leylineId(), bountyId,
                roster.defenderGuildId(), roster.attackers(), roster.defenders(), List.of());
    }

    /**
     * 攻旗。requestedLeylineId 为 0 时打当期金脉。想打的那座是自家的回「同帮」；一键开战（avoidOwn）只求马上有架打，就换一座，先看金脉：
     * 一个帮最多占一座，总换得到。
     */
    private BattlePlan planSiege(List<Long> attackers, int requestedLeylineId, boolean avoidOwn, int zoneId, long guildId, long now)
            throws SQLException {
        int gold = GuildWarRules.goldLeylineForHour(now).leylineId();
        List<LeylineRow> leylines = store.ensureZoneLeylines(zoneId, now);
        LeylineRow leyline = findLeyline(leylines, requestedLeylineId != 0 ? requestedLeylineId : gold);
        if (leyline != null && leyline.ownerGuildId() == guildId) {
            List<LeylineRow> others = leylines.stream().filter(row -> row.ownerGuildId() != guildId).toList();
            if (!avoidOwn || others.isEmpty()) {
                throw refuse(GuildTips.WAR_SAME_GUILD);
            }
            leyline = Objects.requireNonNullElse(findLeyline(others, gold), others.get(0));
        }
        LeylineMeta meta = leyline == null ? null : GuildWarRules.leylineById(leyline.leylineId()).orElse(null);
        if (meta == null) {
            throw refuse(GuildTips.WAR_LEYLINE_NOT_FOUND);
        }
        long owner = leyline.ownerGuildId();
        List<BattlePlayerSnapshot> garrison = owner == 0L ? List.of() : garrisonDefenders(owner, attackers);
        // 无主灵脉或敌帮没登记守旗阵：换成该灵脉的守卫副本模板开局，守方是模板里的怪物
        int battleConfigId = garrison.isEmpty() ? meta.guardianBattleConfigId() : or(rule().getBattleConfigId(), 1);
        return new BattlePlan(MatchMode.MATCH_MODE_GUILD_WAR_SIEGE, GuildWarBattleKind.GUILD_WAR_BATTLE_KIND_GARRISON_SIEGE, battleConfigId,
                leyline.leylineId(), 0L, owner, attackers, List.of(), garrison);
    }

    private static LeylineRow findLeyline(List<LeylineRow> leylines, int leylineId) {
        return leylines.stream().filter(row -> row.leylineId() == leylineId).findFirst().orElse(null);
    }

    /** 解不开的载荷只记日志、跳过，由后面的槽位补上（那名成员重新登记即可）；读库失败就不开局，不能换成更弱的灵脉守卫。 */
    private List<BattlePlayerSnapshot> garrisonDefenders(long defenderGuildId, List<Long> attackers) {
        List<GarrisonRow> rows;
        try {
            rows = store.listGarrison(defenderGuildId);
        } catch (SQLException e) {
            log.error("[guild-war] read garrison of the defending guild failed, battle not started guild={}", Long.toUnsignedString(defenderGuildId), e);
            throw refuse(GuildTips.WAR_SERVICE_BUSY);
        }
        List<BattlePlayerSnapshot> defenders = new ArrayList<>();
        for (GarrisonRow row : rows) {
            BattlePlayerSnapshot snapshot = null;
            try {
                snapshot = BattlePlayerSnapshot.parseFrom(row.snapshotPayload());
            } catch (InvalidProtocolBufferException e) {
                // 按不可用处理，下面统一记日志
            }
            if (snapshot == null || snapshot.getPlayerId() == 0 || snapshot.getPlayerId() != row.playerId()) {
                log.error("[guild-war] stored garrison snapshot is unusable, slot skipped guild={} slot={} player={}", Long.toUnsignedString(defenderGuildId),
                        row.slotIndex(), Long.toUnsignedString(row.playerId()));
                continue;
            }
            // 攻方的人不当守方：只有守旗槽没随离帮删掉这种不该出现的数据才会撞上
            if (attackers.contains(snapshot.getPlayerId())) {
                continue;
            }
            defenders.add(snapshot.toBuilder().setTeamIndex(1).setAiControlled(true).build());
            if (defenders.size() == GARRISON_DEFENDERS_PER_SIEGE) {
                break;
            }
        }
        return defenders;
    }

    private StartGuildWarBattleResponse launch(long playerId, GuildData guild, int zoneId, BattlePlan plan, long clientRequestId, long now,
                                               Deadline d) throws SQLException {
        long guildId = guild.guildId();
        long defenderGuildId = plan.defenderGuildId();
        // 宿敌加成冻结在开战上下文里，结算按它发奖：读不到就不开局，当成「不是宿敌」会让这一局少发
        boolean rival = defenderGuildId != 0L && store.listRivals(guildId, GameDay.weekKey(now)).contains(defenderGuildId);
        // 撮合按请求号判重：客户端没带就现发一个
        long requestId = clientRequestId != 0 ? clientRequestId : mintOrRefuse();
        com.game.proto.match.StartGuildWarBattleResponse launched = ports.match().launch(com.game.proto.match.StartGuildWarBattleRequest.newBuilder()
                .setBattleConfigId(plan.battleConfigId())
                .setMatchMode(plan.mode().getNumber())
                .addAllAttackerPlayerIds(plan.attackers())
                .addAllDefenderPlayerIds(plan.defenders())
                .addAllAiDefenderSnapshots(plan.garrison())
                .setRequestId(requestId)
                .setActivityContext(BattleActivityContext.newBuilder()
                        .setKind(eBattleActivityKind.BATTLE_ACTIVITY_KIND_GUILD_WAR)
                        .setGuildId(guildId)
                        .setInitiatorPlayerId(playerId)
                        .setLaunchRequestId(requestId)
                        .setGuildWar(GuildWarBattleContext.newBuilder()
                                .setWarBattleKind(plan.kind().getNumber())
                                .setLeylineId(plan.leylineId())
                                .setBountyId(plan.bountyId())
                                .setAttackerGuildId(guildId)
                                .setDefenderGuildId(defenderGuildId)
                                .setZoneId(zoneId)
                                .setGoldLeylineBonus(plan.leylineId() != 0
                                        && plan.leylineId() == GuildWarRules.goldLeylineForHour(now).leylineId())
                                .setRivalryBonus(rival)
                                // 决胜煞气的起算回合随局冻结，battle 只读这一份、自己不读帮战表；0 = 本局不启用
                                .setFrenzyStartRound(rule().getFrenzyStartRound())
                                // 名单连同次序一起冻结：结算按它认双方首人（GuildWarRoster.inFrozenOrder）
                                .addAllAttackerPlayerIds(plan.attackers())
                                .addAllDefenderPlayerIds(plan.defenders())))
                .build(), d);
        if (launched == null) {
            throw refuse(GuildTips.WAR_SERVICE_BUSY);
        }
        if (launched.getReject() != ActivityBattleReject.ACTIVITY_BATTLE_REJECT_NONE) {
            throw GuildWarRoster.startRefusal(launched, plan.attackers());
        }
        if (plan.leylineId() != 0 && defenderGuildId != 0L) {
            alertLeylineSiege(zoneId, plan.leylineId(), guild, defenderGuildId, launched.getBattleId(), now, d);
        }
        return StartGuildWarBattleResponse.newBuilder().setBattleId(launched.getBattleId()).setWarBattleKind(plan.kind()).build();
    }

    /**
     * 告诉占领帮「你们的灵脉正被踢馆」，同一座灵脉一分钟至多一次。灵脉图上的真人局，守方未必就是占领帮：在别人的灵脉上打架不惊动他们自己的帮。
     * 战斗已经开了，推不成只记日志。
     */
    private void alertLeylineSiege(int zoneId, int leylineId, GuildData attacker, long defenderGuildId, long battleId, long now, Deadline d) {
        OptionalInt bannerHp;
        try {
            bannerHp = store.claimSiegeAlert(zoneId, leylineId, defenderGuildId, now);
        } catch (SQLException | RuntimeException e) {
            log.error("[guild-war] siege alert of leyline {} for battle {} is skipped: {}", leylineId, Long.toUnsignedString(battleId), e.toString());
            return;
        }
        if (bannerHp.isEmpty()) {
            return;
        }
        long percent = bannerHp.getAsInt() * 100L / or(rule().getLeylineMaxBannerHp(), GuildWarRules.DEFAULT_LEYLINE_MAX_HP);
        guildForAlert(defenderGuildId, d).ifPresent(defender -> ports.alerts().send(GuildWarAlertS2C.newBuilder()
                .setKind(GuildWarAlertKind.GUILD_WAR_ALERT_KIND_LEYLINE_UNDER_SIEGE)
                .setLeylineId(leylineId)
                .setSceneConfigId(GuildWarRules.leylineById(leylineId).map(LeylineMeta::sceneConfigId).orElse(0))
                .setAttackerGuildId(attacker.guildId())
                .setAttackerGuildName(attacker.name())
                .setDefenderGuildId(defenderGuildId)
                .setDefenderGuildName(defender.name())
                .setBannerHpPercent((int) Math.min(100L, percent))
                .setBattleId(battleId)
                .build(), defender.memberIds()));
    }

    // ================================================================ 5. 战功宝箱与灵脉分红

    public ClaimGuildWarMilestoneResponse claimGuildWarMilestone(long playerId, ClaimGuildWarMilestoneRequest req, Deadline d) {
        return asMember(playerId, d, t -> ClaimGuildWarMilestoneResponse.newBuilder().setErrorMessage(tip(t)).build(), (guild, zoneId) -> {
            GuildWarMilestoneTable row = tables.get().guildWarMilestone().find(req.getMilestoneId())
                    .orElseThrow(() -> refuse(GuildTips.WAR_MILESTONE_LOCKED));
            long now = nowMs.getAsLong();
            AssetBundle bundle = buildRewardBundle(row.getRewardSilver(), row.getRewardItem1Id(), row.getRewardItem1Count(),
                    row.getRewardItem2Id(), row.getRewardItem2Count());
            MilestoneClaimResult claimed = store.claimMilestone(playerId, guild.guildId(), zoneId, GameDay.weekKey(now), row.getId(),
                    row.getRequiredGuildMerit(), DividendRule.of(rule()).minPersonalMerit(), row.getRewardContribution(),
                    bundle == null ? 0L : mintOrRefuse(), bundle, lease(), now);
            if (row.getRewardContribution() > 0) {
                ports.digests().guildChanged(List.of(playerId));
            }
            return ClaimGuildWarMilestoneResponse.newBuilder()
                    .setAssetOrderStatus(deliverNow(claimed.assetOp(), d))
                    .setMilestone(milestoneView(row, 0L, true, false))
                    .build();
        });
    }

    public ClaimGuildWarDividendResponse claimGuildWarDividend(long playerId, ClaimGuildWarDividendRequest req, Deadline d) {
        return asMember(playerId, d, t -> ClaimGuildWarDividendResponse.newBuilder().setErrorMessage(tip(t)).build(), (guild, zoneId) -> {
            long now = nowMs.getAsLong();
            DividendRule dividend = DividendRule.of(rule());
            DividendClaimResult claimed = store.claimDividend(playerId, guild.guildId(), zoneId, GameDay.weekKey(now), dividend,
                    GuildWarRules.DEFAULT_DIVIDEND_SILVER, GuildWarRules.DEFAULT_DIVIDEND_CONTRIBUTION, mintOrRefuse(),
                    GuildWarService::silverBundle, lease(), now);
            ports.digests().guildChanged(List.of(playerId));
            return ClaimGuildWarDividendResponse.newBuilder()
                    .setClaimedCount(claimed.shares())
                    .setAssetOrderStatus(deliverNow(claimed.assetOp(), d))
                    // 能领的一次领完，领完就是 0 份
                    .setDividend(dividendView(dividend, 0, claimed.claimedThisWeek(), claimed.producedThisWeek()))
                    .build();
        });
    }

    // ================================================================ 6. 追杀令

    public PostGuildWarBountyResponse postGuildWarBounty(long playerId, PostGuildWarBountyRequest req, Deadline d) {
        return asMember(playerId, d, t -> PostGuildWarBountyResponse.newBuilder().setErrorMessage(tip(t)).build(), (guild, zoneId) -> {
            long target = req.getTargetPlayerId();
            if (target == 0L || target == playerId) {
                throw refuse(GuildTips.WAR_BOUNTY_INVALID_TARGET);
            }
            GuildWarRuleTable rule = rule();
            BountyTierSpec spec = GuildWarRules.resolveBountyTier(rule, req.getTier())
                    .orElseThrow(() -> refuse(GuildTips.WAR_BOUNTY_INVALID_TARGET));
            long now = nowMs.getAsLong();
            // 目标要同区、异帮、到了等级门槛（只看他此刻的身份，不问他在哪、在不在打），近 24 小时内打赢过本帮，不是发布人的好友；
            // 职位与「不是同一个账号」以事务里锁住的行为准
            PlayerGuild targetGuild = store.guildsOfPlayers(List.of(target)).getOrDefault(target, PlayerGuild.NONE);
            Fighter identity = new Fighter(targetGuild, ports.zones().get().sameFinalZone(targetGuild.zoneId(), zoneId),
                    levelOf(profilesOf(List.of(target), d).get(target)), PlayerStance.DEFAULT, 0L, SceneLocation.NOWHERE, 0);
            int targetRefusal = GuildWarRoster.bountyTargetTip(identity, guild.guildId());
            if (targetRefusal != 0) {
                throw refuse(targetRefusal);
            }
            Grievance grievance = GuildWarRoster.grievanceOf(store.listLostBattles(guild.guildId(), now - GuildWarRoster.GRIEVANCE_WINDOW_MS),
                    guild.guildId(), target, playerId);
            if (!grievance.beatGuild() || areFriends(playerId, target, d)) {
                throw refuse(GuildTips.WAR_BOUNTY_INVALID_TARGET);
            }
            long bountyId = mintOrRefuse();
            long opId = spec.costSilver() > 0 ? mintOrRefuse() : 0L;
            PostBountyResult posted = store.postBounty(
                    new BountyDraft(bountyId, zoneId, playerId, guild.guildId(), target, targetGuild.guildId(), req.getTier(), spec,
                            req.getPublicBoard(), !grievance.beatViewer()),
                    GameDay.weekKey(now), GameDay.dayKey(now),
                    or(rule.getBountyPublicDailyLimit(), GuildWarRules.DEFAULT_BOUNTY_PUBLIC_DAILY_LIMIT),
                    or(rule.getBountyTtlSec(), GuildWarRules.DEFAULT_BOUNTY_TTL_SEC), now, opId, silverBundle(spec.costSilver()), lease());
            BountyRow bounty = posted.bounty();
            if (posted.escrowOp() != null) {
                deliverNow(posted.escrowOp(), d);
                bounty = reloadPosted(bounty);
            }
            return PostGuildWarBountyResponse.newBuilder()
                    .setBounty(bountyView(bounty, GuildWarRules.counterKillTearOf(rule)))
                    .build();
        });
    }

    private boolean areFriends(long playerId, long target, Deadline d) {
        try {
            return ports.friends().areFriends(playerId, target, Deadline.after(FRIEND_LOOKUP_BUDGET_MS).earlierOf(d));
        } catch (RuntimeException e) {
            log.error("[guild-war] player {} cannot post a bounty on {}, friendship is unknown: {}", Long.toUnsignedString(playerId),
                    Long.toUnsignedString(target), e.toString());
            throw refuse(GuildTips.WAR_SERVICE_BUSY);
        }
    }

    /**
     * 当场投递之后回读追杀令给回包定状态：扣到账或判拒时，终结事务已经把它改成「追杀中」或「扣款未成」，而同步投递路径不推送，
     * 回包仍报发单时的状态的话界面会一直停在「扣款确认中」。不按这次投递的结果推算：后台循环可能抢先终结了它。
     * 回读失败按发单时的状态报：行已提交，最坏由后台循环终结并推送给发布人。
     */
    private BountyRow reloadPosted(BountyRow posted) {
        try {
            return store.getBounty(posted.bountyId()).orElse(posted);
        } catch (SQLException e) {
            log.error("[guild-war] re-read of the posted bounty failed, replying with its state at posting time bounty_id={}", Long.toUnsignedString(posted.bountyId()), e);
            return posted;
        }
    }

    public TrackGuildWarBountyResponse trackGuildWarBounty(long playerId, TrackGuildWarBountyRequest req, Deadline d) {
        return asMember(playerId, d, t -> TrackGuildWarBountyResponse.newBuilder().setErrorMessage(tip(t)).build(), (guild, zoneId) -> {
            long now = nowMs.getAsLong();
            BountyRow bounty = store.getBounty(req.getBountyId()).orElse(null);
            if (!GuildWarRules.bountyHuntable(bounty, zoneId, guild.guildId(), now)) {
                throw refuse(GuildTips.WAR_BOUNTY_NOT_FOUND);
            }
            // 先查位置再占冷却：位置读不到时这次追踪没有结果，不该把冷却花掉
            long target = bounty.targetPlayerId();
            Map<Long, SceneLocation> scenes = ports.scenes().locate(zoneId, List.of(target), d);
            boolean online = scenes.containsKey(target);
            SceneLocation at = scenes.getOrDefault(target, SceneLocation.NOWHERE);
            long nextTrackAt = store.markTrackCooldown(playerId, zoneId, GameDay.weekKey(now), now,
                    or(rule().getTrackCooldownSec(), GuildWarRules.DEFAULT_TRACK_COOLDOWN_SEC));
            boolean safe = online && GuildWarRules.isSafeZoneScene(at.sceneConfigId());
            if (online && !safe) {
                // 追兵锁定行踪时给目标提个醒（只告诉他帮名与地图）
                ports.alerts().send(GuildWarAlertS2C.newBuilder()
                        .setKind(GuildWarAlertKind.GUILD_WAR_ALERT_KIND_PURSUER_ENTERED_MAP)
                        .setSceneConfigId(at.sceneConfigId())
                        .setChannelNo(at.channelNo())
                        .setAttackerGuildId(guild.guildId())
                        .setAttackerGuildName(guild.name())
                        .setBountyId(bounty.bountyId())
                        .setRewardSilver(bounty.escrowSilver())
                        .build(), List.of(target));
            }
            return TrackGuildWarBountyResponse.newBuilder()
                    .setTargetOnline(online)
                    .setInSafeZone(safe)
                    .setSceneConfigId(at.sceneConfigId())
                    .setChannelNo(at.channelNo())
                    .setNextTrackAtMs(nextTrackAt)
                    .setSceneId(safe ? 0L : at.sceneId())
                    .build();
        });
    }

    // ================================================================ 7. 结算页

    public GetGuildWarBattleResultResponse getGuildWarBattleResult(long playerId, GetGuildWarBattleResultRequest req, Deadline d) {
        return asMember(playerId, d, t -> GetGuildWarBattleResultResponse.newBuilder().setErrorMessage(tip(t)).build(), (guild, zoneId) -> {
            BattleRow battle = store.getBattle(req.getBattleId()).orElse(null);
            if (battle == null) {
                return GetGuildWarBattleResultResponse.newBuilder().setSettled(false).setBattleId(req.getBattleId()).build();
            }
            long now = nowMs.getAsLong();
            // 「当前连胜」是查看者此刻本周的连胜，不是这一局刚结束时的值
            int streak = store.getOrDefaultPlayerState(playerId, battle.zoneId(), GameDay.weekKey(now)).streakCount();
            GetGuildWarBattleResultResponse.Builder view = resultView(battle, GuildWarBattleSummary.decode(battle.summaryPayload()), playerId,
                    guild.guildId()).setStreakAfter(streak);
            // 本帮输了的一局，战报页可以直接对赢方首人发追杀令，与仇敌录同一口径；他此刻在哪个帮、是不是好友，发布时再核
            LostBattle lost = GuildWarRoster.lostBattle(battle, guild.guildId()).orElse(null);
            if (lost != null && lost.winner().firstId() != 0L) {
                view.setBountyCandidatePlayerId(lost.winner().firstId())
                        .setBountyCandidateName(lost.winner().firstName())
                        .setCanPostBounty(now <= battle.finishedAtMs() + GuildWarRoster.GRIEVANCE_WINDOW_MS
                                && (lost.loser().ids().contains(playerId) || isOfficer(guild, playerId)));
            }
            return view.build();
        });
    }

    /**
     * 按查看者给数：参战者按名单定一方，没参战的按所在帮定一方、只看得到本帮资金。基础奖励只给参战且拿到了的人（不在 noBaseReward 里）；
     * 额外奖励横幅（连胜终结、破旗首功、追杀令）只给领到它的胜方首人，并计进他的实得合计。
     */
    static GetGuildWarBattleResultResponse.Builder resultView(BattleRow b, GuildWarBattleSummary sum, long viewerId, long viewerGuildId) {
        boolean attackerSide = sum.attackerIds().contains(viewerId);
        boolean defenderSide = !attackerSide && sum.defenderIds().contains(viewerId);
        if (!attackerSide && !defenderSide && viewerGuildId != 0) {
            attackerSide = viewerGuildId == b.attackerGuildId();
            defenderSide = !attackerSide && viewerGuildId == b.defenderGuildId();
        }
        boolean attackerWon = b.outcome() == eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN_VALUE;
        boolean defenderWon = b.outcome() == eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN_VALUE;
        GetGuildWarBattleResultResponse.Builder view = GetGuildWarBattleResultResponse.newBuilder()
                .setSettled(true)
                .setBattleId(b.battleId())
                .setWarBattleKindValue(b.warBattleKind())
                .setOutcome(b.outcome())
                .setRounds(b.totalRounds())
                .setDiminishPercent(b.diminishPercent())
                .setLeylineId(b.leylineId())
                .setBannerHpBefore(b.bannerHpBefore())
                .setBannerHpAfter(b.bannerHpAfter())
                .setBannerShielded(b.bannerShielded() != 0)
                .setGoldLeylineBonus(sum.goldLeyline())
                .setRivalryBonus(sum.rivalryBonus())
                .setFeudBonus(sum.feudBonus());
        if (!attackerSide && !defenderSide) {
            return view;
        }
        view.setGuildFundsGain(attackerSide ? b.attackerFunds() : b.defenderFunds());
        List<Long> side = attackerSide ? sum.attackerIds() : sum.defenderIds();
        if (side.contains(viewerId)) {
            long contribution = 0;
            long silver = 0;
            long merit = 0;
            if (!sum.noBaseReward().contains(viewerId)) {
                contribution = attackerSide ? b.attackerContribution() : b.defenderContribution();
                silver = attackerSide ? b.attackerSilver() : b.defenderSilver();
                merit = attackerSide ? b.attackerMerit() : b.defenderMerit();
            }
            if ((attackerSide ? attackerWon : defenderWon) && side.get(0) == viewerId) {
                contribution += b.jackpotContribution();
                silver += b.jackpotSilver();
                merit += b.jackpotMerit();
                view.setBountyJackpotContribution(b.jackpotContribution())
                        .setBountyJackpotSilver(b.jackpotSilver())
                        .setBountyOutcomeTag(b.bountyOutcomeTag());
            }
            view.setContributionGain(contribution).setSilverGain(silver).setMeritGain(merit);
        }
        return view;
    }

    // ================================================================ 8. 野外点选

    public InspectFieldWarTargetsResponse inspectFieldWarTargets(long playerId, InspectFieldWarTargetsRequest req, Deadline d) {
        return asMember(playerId, d, t -> InspectFieldWarTargetsResponse.newBuilder().setErrorMessage(tip(t)).build(), (guild, zoneId) -> {
            long now = nowMs.getAsLong();
            // 站在野外的每个人每隔几秒就来问一次附近的人：不管附近站了多少人，每样都只批量读一次
            List<Long> wanted = req.getPlayerIdsList().subList(0, Math.min(INSPECT_LIMIT, req.getPlayerIdsCount()));
            List<Long> wantedAndSelf = new ArrayList<>(wanted);
            wantedAndSelf.add(playerId);
            Map<Long, PlayerGuild> guilds = store.guildsOfPlayers(wanted);
            Set<Long> rivals = new HashSet<>(store.listRivals(guild.guildId(), GameDay.weekKey(now)));
            Map<Long, PlayerStance> stances = store.playerStances(wantedAndSelf);
            Map<Long, BountyRow> bounties = store.activeBountiesByTargets(wanted, now);
            Map<Long, Long> battles = ports.battleLocks().battlesOf(wanted, d);
            Map<Long, Profile> profiles = profilesOf(wantedAndSelf, d);
            Map<Long, String> names = namesIn(profiles);
            MergedZoneResolver zones = ports.zones().get();
            // 客户端问的就是身边的人，这里按「都在野外同一条分线上」判，不为按钮去读每个人的位置；真点下去时位置和队伍都会再核
            Fighter self = new Fighter(new PlayerGuild(guild.guildId(), zoneId, guild.name()), true, levelOf(profiles.get(playerId)),
                    stances.getOrDefault(playerId, PlayerStance.DEFAULT), 0L, SAME_FIELD, 0);
            boolean selfReady = GuildWarRoster.selfTip(self) == 0;
            InspectFieldWarTargetsResponse.Builder reply = InspectFieldWarTargetsResponse.newBuilder();
            for (long pid : wanted) {
                if (pid == 0 || pid == playerId) {
                    continue;
                }
                PlayerGuild targetGuild = guilds.getOrDefault(pid, PlayerGuild.NONE);
                PlayerStance stance = stances.getOrDefault(pid, PlayerStance.DEFAULT);
                long battleId = battles.getOrDefault(pid, 0L);
                Fighter target = new Fighter(targetGuild, zones.sameFinalZone(targetGuild.zoneId(), zoneId), levelOf(profiles.get(pid)),
                        stance, battleId, SAME_FIELD, 0);
                FieldWarTargetBrief.Builder brief = FieldWarTargetBrief.newBuilder()
                        .setPlayerId(pid)
                        .setPlayerName(nameIn(names, pid))
                        .setGuildId(targetGuild.guildId())
                        .setGuildName(targetGuild.name())
                        .setPeaceMode(stance.peaceMode())
                        .setProtectUntilMs(stance.protectUntilMs())
                        .setStreak(stance.streakCount())
                        .setInBattle(battleId != 0)
                        .setBattleId(battleId)
                        .setIsRivalGuild(rivals.contains(targetGuild.guildId()))
                        .setCanAttackNow(selfReady
                                && GuildWarRoster.targetTip(GuildWarTargetKind.GUILD_WAR_TARGET_KIND_FIELD_PLAYER, self, target, now) == 0);
                // 只露查看者有资格接的单：仅发单帮可见的追杀令，别帮看到的号、赏金与档位一律为空
                BountyRow bounty = bounties.get(pid);
                if (GuildWarRules.bountyHuntable(bounty, zoneId, guild.guildId(), now)) {
                    brief.setActiveBountyId(bounty.bountyId())
                            .setActiveBountyRewardSilver(bounty.escrowSilver())
                            .setActiveBountyTierValue(bounty.tier());
                }
                reply.addTargets(brief);
            }
            return reply.build();
        });
    }

    // ================================================================ 9. 宿敌约战

    public IssueGuildWarFeudResponse issueGuildWarFeud(long playerId, IssueGuildWarFeudRequest req, Deadline d) {
        return asMember(playerId, d, t -> IssueGuildWarFeudResponse.newBuilder().setErrorMessage(tip(t)).build(), (guild, zoneId) -> {
            requireOfficer(guild, playerId);
            long target = req.getTargetGuildId();
            GuildData targetGuild = target == 0 || target == guild.guildId() ? null : ports.guilds().findByGuildId(target, d).orElse(null);
            // 别区的帮碰不上面，约了也打不成一场
            if (targetGuild == null || !ports.zones().get().sameFinalZone(targetGuild.zoneId(), zoneId)) {
                throw refuse(GuildTips.WAR_FEUD_INVALID_TARGET);
            }
            long now = nowMs.getAsLong();
            FeudRow draft = new FeudRow(mintOrRefuse(), zoneId, guild.guildId(), guild.name(), target, targetGuild.name(),
                    GuildWarFeudStatus.GUILD_WAR_FEUD_STATUS_PENDING_VALUE, 0, 0, 0L, 0L, now,
                    now + GuildWarRules.DEFAULT_FEUD_ACCEPT_WINDOW_SEC * 1000L, 0L, 0L, 0L, now);
            // 两帮到点还没收官的旧约战先收官，不然它一直占着「已有约战」
            currentFeud(guild.guildId(), now, d);
            currentFeud(target, now, d);
            FeudRow issued;
            try {
                issued = store.issueFeud(draft, GuildWarRules.DEFAULT_FEUD_COOLDOWN_SEC, now);
            } catch (WarRuleException e) {
                // 两帮之一刚解散：对客户端来说就是约战对象不存在
                throw "guild_gone".equals(e.code) ? refuse(GuildTips.WAR_FEUD_INVALID_TARGET) : e;
            }
            alertFeud(GuildWarAlertKind.GUILD_WAR_ALERT_KIND_FEUD_CHALLENGE, issued, d);
            return IssueGuildWarFeudResponse.newBuilder()
                    .setFeud(feudView(issued))
                    .setNextIssueAtMs(now + GuildWarRules.DEFAULT_FEUD_COOLDOWN_SEC * 1000L)
                    .build();
        });
    }

    public RespondGuildWarFeudResponse respondGuildWarFeud(long playerId, RespondGuildWarFeudRequest req, Deadline d) {
        return asMember(playerId, d, t -> RespondGuildWarFeudResponse.newBuilder().setErrorMessage(tip(t)).build(), (guild, zoneId) -> {
            requireOfficer(guild, playerId);
            FeudRow updated = store.respondFeud(req.getFeudId(), guild.guildId(), req.getAccept(), GuildWarRules.DEFAULT_FEUD_DURATION_SEC,
                    nowMs.getAsLong());
            if (req.getAccept() && updated.status() == GuildWarFeudStatus.GUILD_WAR_FEUD_STATUS_ACTIVE_VALUE) {
                alertFeud(GuildWarAlertKind.GUILD_WAR_ALERT_KIND_FEUD_STARTED, updated, d);
            }
            return RespondGuildWarFeudResponse.newBuilder().setFeud(feudView(updated)).build();
        });
    }

    private static boolean isOfficer(GuildData guild, long playerId) {
        GuildData.Member self = guild.member(playerId);
        return guild.leaderId() == playerId || (self != null && GuildRoles.rank(self.role()).atLeast(GuildRoles.Rank.OFFICER));
    }

    private static void requireOfficer(GuildData guild, long playerId) {
        if (!isOfficer(guild, playerId)) {
            throw refuse(GuildTips.RANK_TOO_LOW);
        }
    }

    /** 某帮还没结束的约战。这次读顺手收了官的那场在这里播报：只有把它写成终局的那一次读知道，漏播就再没有人播了。 */
    private Optional<FeudRow> currentFeud(long guildId, long now, Deadline d) throws SQLException {
        FeudLookup feud = store.getActiveOrPendingFeud(guildId, now);
        feud.justFinished().ifPresent(f -> alertFeud(GuildWarAlertKind.GUILD_WAR_ALERT_KIND_FEUD_ENDED, f, d));
        return feud.activeOrPending();
    }

    /** 帮会解散把正在打的约战判给了对手：解散提交之后播「约战收官」。播报丢了只是少一次提示，不往外抛。 */
    public void announceForfeitedFeud(long feudId) {
        try {
            store.getFeud(feudId).ifPresent(f -> alertFeud(GuildWarAlertKind.GUILD_WAR_ALERT_KIND_FEUD_ENDED, f,
                    Deadline.after(BACKGROUND_LOOKUP_BUDGET_MS)));
        } catch (SQLException | RuntimeException e) {
            log.warn("[guild-war] feud {} is forfeited but its broadcast failed: {}", Long.toUnsignedString(feudId), e.toString());
        }
    }

    /** 收到战书只告诉应战方；开战与收官两帮都播。 */
    private void alertFeud(GuildWarAlertKind kind, FeudRow f, Deadline d) {
        long issuer = kind == GuildWarAlertKind.GUILD_WAR_ALERT_KIND_FEUD_CHALLENGE ? 0L : f.issuerGuildId();
        alertGuilds(GuildWarAlertS2C.newBuilder()
                .setKind(kind)
                .setAttackerGuildId(f.issuerGuildId())
                .setAttackerGuildName(f.issuerGuildName())
                .setDefenderGuildId(f.targetGuildId())
                .setDefenderGuildName(f.targetGuildName())
                .setFeudId(f.feudId())
                .setIssuerWins(f.issuerWins())
                .setTargetWins(f.targetWins())
                .build(), d, f.targetGuildId(), issuer);
    }

    /** 把一条播报推给几个帮此刻的全体成员（0 跳过；去重与离线不推由推送收口处理）。 */
    private void alertGuilds(GuildWarAlertS2C alert, Deadline d, long... guildIds) {
        Set<Long> recipients = new LinkedHashSet<>();
        for (long guildId : guildIds) {
            guildForAlert(guildId, d).ifPresent(g -> recipients.addAll(g.memberIds()));
        }
        if (!recipients.isEmpty()) {
            ports.alerts().send(alert, recipients);
        }
    }

    /** 播报用的查帮（0 为空）。播报只是提示：查不到收件人就少推，不影响已经成了的事。 */
    private Optional<GuildData> guildForAlert(long guildId, Deadline d) {
        try {
            return guildId == 0 ? Optional.empty() : ports.guilds().findByGuildId(guildId, d);
        } catch (RuntimeException e) {
            log.error("[guild-war] read members of guild {} failed, a war alert skips them: {}", Long.toUnsignedString(guildId), e.toString());
            return Optional.empty();
        }
    }

    // ================================================================ 10. 对局结算

    /**
     * 结算一局帮战（对局结果至少投一次，由 {@code guild_war_battle} 主键兜住重复）。同一座灵脉的几局会被不同副本并发结算：
     * 事务在行锁内发现依据已变就整笔回滚，这里从头重读重算。
     *
     * @return true = 这一局由本次调用落定；false = 不是帮战结果、不该结算，或早已落定
     * @throws SQLException     什么都没提交，消费者退避重放
     * @throws RuntimeException 同上（发号失败、依据连续变化）
     */
    public boolean settleBattleResult(BattleResultEvent ev) throws SQLException {
        for (int attempt = 1; ; attempt++) {
            try {
                return settleOnce(ev);
            } catch (SettleStaleException e) {
                if (attempt == SETTLE_STALE_ATTEMPTS) {
                    throw e;
                }
                log.info("[guild-war] settlement basis of battle {} changed concurrently ({}), re-reading and recomputing (attempt {}/{})", Long.toUnsignedString(ev.getBattleId()), e.getMessage(),
                        attempt, SETTLE_STALE_ATTEMPTS);
            }
        }
    }

    /** 一方的结算口径：opponentHead 是对方首人（连胜按首人之间算）。 */
    private record Side(long guildId, int teamIndex, List<Long> ids, boolean won, SideReward base, BonusReward bonus, long opponentHead) {
        long head() {
            return firstOr(ids, 0L);
        }
    }

    private boolean settleOnce(BattleResultEvent ev) throws SQLException {
        if (ev == null || ev.getActivityContext().getKind() != eBattleActivityKind.BATTLE_ACTIVITY_KIND_GUILD_WAR
                || !ev.getActivityContext().hasGuildWar()) {
            return false;
        }
        GuildWarBattleContext gw = ev.getActivityContext().getGuildWar();
        long battleId = ev.getBattleId();
        long attackerGuild = gw.getAttackerGuildId();
        long defenderGuild = gw.getDefenderGuildId();
        if (battleId == 0 || attackerGuild == 0) {
            return false;
        }
        boolean attackerWon = ev.getOutcome() == eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN;
        boolean defenderWon = ev.getOutcome() == eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN;
        boolean draw = ev.getOutcome() == eBattleOutcome.BATTLE_OUTCOME_DRAW;
        if (!attackerWon && !defenderWon && !draw) {
            // 作废（全员没有任何效果）与进行中按约定到不了这里；万一到了也不能当平局发奖，重投也不会变
            log.error("[guild-war] battle {} skipped: outcome {} is not a win, loss or draw", Long.toUnsignedString(battleId), ev.getOutcome());
            return false;
        }
        if (store.getBattle(battleId).isPresent()) {
            return false;
        }

        long now = ev.getFinishedAtMs() > 0 ? ev.getFinishedAtMs() : nowMs.getAsLong();
        int weekKey = GameDay.weekKey(now);
        int zoneId = gw.getZoneId();
        GuildWarRuleTable rule = rule();
        GuildWarBattleKind kind = Objects.requireNonNullElse(GuildWarBattleKind.forNumber(gw.getWarBattleKind()), GuildWarBattleKind.UNRECOGNIZED);
        boolean siege = kind == GuildWarBattleKind.GUILD_WAR_BATTLE_KIND_GARRISON_SIEGE;
        // 按开战时冻结的次序排：首人是发起人 / 被点的那个人
        List<Long> attackerIds = GuildWarRoster.inFrozenOrder(teamOf(ev, 0), gw.getAttackerPlayerIdsList());
        List<Long> defenderIds = GuildWarRoster.inFrozenOrder(teamOf(ev, 1), gw.getDefenderPlayerIdsList());
        long attackerHead = firstOr(attackerIds, 0L);
        long defenderHead = firstOr(defenderIds, 0L);
        Set<Long> fled = new HashSet<>(ev.getFledPlayerIdsList());

        // 两帮进行中的约战：递减从宽、收益加成、计比分。读不到就抛出去不结算：按非约战局发是少发，比分也漏记。
        long feudId = store.getActiveFeudBetween(attackerGuild, defenderGuild, now).map(FeudRow::feudId).orElse(0L);

        // 全部参战者此刻的个人态要先于近期对局读：终结连胜与递减都按它们算，事务锁住他们的行之后逐项比对
        Set<Long> everyone = new LinkedHashSet<>(attackerIds);
        everyone.addAll(defenderIds);
        Map<Long, PlayerStance> stances = store.playerStances(everyone);
        List<PlayerStateBasis> bases = everyone.stream()
                .map(id -> PlayerStateBasis.of(id, stances.getOrDefault(id, PlayerStance.DEFAULT))).toList();

        // 防刷递减：真人局数每一对对手在窗口内交手的场数、取最多的那一对，守旗阵数每名攻方打同一座守旗阵的场数、取最多的那个人
        long since = Math.max(0L, now - 1000L * or(rule.getDiminishWindowSec(), GuildWarRules.DEFAULT_DIMINISH_WINDOW_SEC));
        int diminish = 100;
        boolean repeatOpponent = false;
        if (siege) {
            diminish = GuildWarRules.siegeDiminishPercent(GuildWarRoster.mostSiegesByOneAttacker(
                    store.listRecentSieges(attackerGuild, defenderGuild, gw.getLeylineId(), since), attackerIds));
        } else if (attackerHead != 0 && defenderHead != 0) {
            int prior = GuildWarRoster.mostRepeatedPairing(store.listRecentBattlesBetween(attackerGuild, defenderGuild, since),
                    attackerIds, defenderIds);
            diminish = GuildWarRules.diminishPercent(prior, feudId != 0);
            repeatOpponent = prior > 0;
        }

        BannerDelta banner = bannerDelta(gw, rule, now, attackerWon, siege);

        // 胜方首人的额外奖励：终结敌方连胜与破旗首功，同局两项相加。他中途逃跑就都不发：首功得是本人打下来的。
        // 追杀令的奖励由事务按锁内复核过的去向另加，领赏人同样是胜方首人。
        long winner = attackerWon ? attackerHead : defenderWon ? defenderHead : 0L;
        int endedStreak = 0;
        BonusReward streakBonus = BonusReward.ZERO;
        if (winner != 0 && attackerHead != 0 && defenderHead != 0) {
            PlayerStance loser = stances.getOrDefault(attackerWon ? defenderHead : attackerHead, PlayerStance.DEFAULT);
            endedStreak = loser.streakCount();
            if (!fled.contains(winner)) {
                streakBonus = GuildWarRules.streakBountyJackpot(loser.streakCount(), loser.streakDistinctCount());
            }
        }
        BonusReward winnerBonus = streakBonus;
        int outcomeTag = streakBonus.isZero() ? 0 : GuildWarRules.TAG_STREAK_ENDED;
        if (winner != 0 && !fled.contains(winner) && banner != null && !banner.breakBonus().isZero()) {
            winnerBonus = winnerBonus.plus(banner.breakBonus());
            outcomeTag = GuildWarRules.TAG_BANNER_BREAK;
        }

        SideReward attackerBase = GuildWarRules.computeSideReward(kind, attackerWon, diminish, gw.getGoldLeylineBonus(), gw.getRivalryBonus(),
                feudId != 0, rule);
        SideReward defenderBase = GuildWarRules.computeSideReward(kind, defenderWon, diminish, gw.getGoldLeylineBonus(), gw.getRivalryBonus(),
                feudId != 0, rule);
        Side attacker = new Side(attackerGuild, 0, attackerIds, attackerWon, attackerBase, attackerWon ? winnerBonus : BonusReward.ZERO, defenderHead);
        Side defender = new Side(defenderGuild, 1, defenderIds, defenderWon, defenderBase, defenderWon ? winnerBonus : BonusReward.ZERO, attackerHead);
        List<PlayerCredit> credits = new ArrayList<>();
        List<Long> noBaseReward = new ArrayList<>();
        SideTotals attackerTotals = creditSide(attacker, ev, fled, draw, siege, repeatOpponent, credits, noBaseReward);
        SideTotals defenderTotals = creditSide(defender, ev, fled, draw, siege, repeatOpponent, credits, noBaseReward);

        Map<Long, String> names = resolveNames(everyone, Deadline.after(BACKGROUND_LOOKUP_BUDGET_MS));
        Map<Long, String> guildNames = store.guildNames(List.of(attackerGuild, defenderGuild));
        GuildWarBattleSummary summary = new GuildWarBattleSummary(nameIn(guildNames, attackerGuild), nameIn(guildNames, defenderGuild),
                attackerIds.stream().map(id -> nameIn(names, id)).toList(), defenderIds.stream().map(id -> nameIn(names, id)).toList(),
                attackerIds, defenderIds, gw.getGoldLeylineBonus(), gw.getRivalryBonus(), feudId != 0, noBaseReward);

        BattleRow record = new BattleRow(battleId, zoneId, gw.getWarBattleKind(), gw.getLeylineId(), gw.getBountyId(), attackerGuild,
                defenderGuild, ev.getOutcome().getNumber(), ev.getTotalRounds(), banner == null ? 0 : banner.hpBefore(),
                banner == null ? 0 : banner.hpAfter(), banner != null && !banner.brokeBanner() && now < banner.shieldUntilAfter() ? 1 : 0,
                outcomeTag, winnerBonus.contribution(), winnerBonus.silver(), winnerBonus.merit(), diminish,
                attackerBase.contribution(), attackerBase.silver(), attackerTotals.guildFunds(), attackerBase.merit(),
                defenderBase.contribution(), defenderBase.silver(), defenderTotals.guildFunds(), defenderBase.merit(), summary.encode(), now);

        // 只有开战时服务端挂钩的追杀局才动追杀令；两枚指令号事务前发好，发不出号整笔抛出去重放，不能先结单后补发
        BountyTransfer bounty = null;
        if (kind == GuildWarBattleKind.GUILD_WAR_BATTLE_KIND_BOUNTY_HUNT && gw.getBountyId() != 0) {
            bounty = new BountyTransfer(new BountyFacts(kind, ports.zones().get().resolveFinalZone(zoneId), attackerGuild, attackerHead, defenderHead,
                    attackerWon && !fled.contains(attackerHead), defenderWon && !fled.contains(defenderHead),
                    GuildWarRules.counterKillTearOf(rule), now), ids.getAsLong(), ids.getAsLong(), GuildWarService::silverBundle);
        }
        if (banner != null && banner.ownerBefore() != 0L && banner.ownerAfter() != banner.ownerBefore()) {
            // 易主之后分红时钟归新主人：原主人守满的几份先结给他。结不成就抛出去整笔重放，不能先易主再补
            store.accrueLeylineDividend(zoneId, gw.getLeylineId(), banner.ownerBefore(), weekKey, DividendRule.of(rule), now);
        }
        SettleResult result = store.settleBattle(new SettleInput(record, weekKey, GameDay.dayKey(now), now,
                new SettleRules(or(rule.getPostBattleProtectSec(), GuildWarRules.DEFAULT_POST_BATTLE_PROTECT_SEC),
                        or(rule.getPeaceCooldownSec(), GuildWarRules.DEFAULT_PEACE_COOLDOWN_SEC),
                        or(rule.getBountyProtectSec(), GuildWarRules.DEFAULT_BOUNTY_IMMUNITY_SEC),
                        or(rule.getBountyDailyPayoutLimit(), GuildWarRules.DEFAULT_BOUNTY_DAILY_PAYOUT_CAP)),
                attackerTotals, defenderTotals, banner, bases, feudId, credits, bounty, lease()));
        if (!result.settled()) {
            return false;
        }
        logSettled(gw, battleId, result);
        Set<Long> contributed = new LinkedHashSet<>();
        credits.stream().filter(credit -> credit.contribution() > 0).forEach(credit -> contributed.add(credit.playerId()));
        if (result.bounty().bonus().contribution() > 0) {
            contributed.add(result.bounty().rewardRecipientId());
        }
        result.createdOps().forEach(this::deliverInBackground);
        try {
            ports.digests().guildChanged(contributed);
            announce(gw, battleId, attacker, defender, summary, names, banner, bounty, result, endedStreak, streakBonus.silver());
        } catch (RuntimeException e) {
            // 已经提交：播报丢了只是少一次提示，不能抛出去让消费者以为没结算
            log.warn("[guild-war] battle {} is settled but its broadcasts are incomplete: {}", Long.toUnsignedString(battleId), e.toString());
        }
        return true;
    }

    private static List<Long> teamOf(BattleResultEvent ev, int teamIndex) {
        return ev.getTeamsList().stream().filter(team -> team.getTeamIndex() == teamIndex)
                .map(BattleResultTeam::getPlayerIdsList).flatMap(List::stream).toList();
    }

    /**
     * 本局对灵脉旗势的影响；null = 不动灵脉。只在本局防守帮就是灵脉此刻的主人时才动（无主灵脉打的是灵脉守卫，防守帮为 0）：
     * 两个外帮在别人的灵脉上打架、或灵脉在开战之后已易主，都不动第三方的旗。读不到快照抛出去不结算。
     */
    private BannerDelta bannerDelta(GuildWarBattleContext gw, GuildWarRuleTable rule, long now, boolean attackerWon, boolean siege)
            throws SQLException {
        if (gw.getLeylineId() == 0) {
            return null;
        }
        List<LeylineRow> leylines = store.ensureZoneLeylines(gw.getZoneId(), now);
        LeylineRow current = findLeyline(leylines, gw.getLeylineId());
        if (current == null || current.ownerGuildId() != gw.getDefenderGuildId()) {
            return null;
        }
        return GuildWarRules.applyBannerImpact(rule, now, current, gw.getAttackerGuildId(),
                GuildWarRules.attackerOwnsOther(leylines, gw.getLeylineId(), gw.getAttackerGuildId()),
                !store.guildExists(gw.getAttackerGuildId()), attackerWon, !siege, gw.getGoldLeylineBonus());
    }

    /**
     * 把一方每个人的入账追加进 credits，返回这一方帮会的合计。基础奖励逐人判（逃跑的不拿，负 / 平要过防挂机门槛），首人另加额外奖励；
     * 帮会战功 = 每人实得战功之和，帮会资金的基础份一方一份、有人拿到基础奖励才入账。
     */
    private SideTotals creditSide(Side side, BattleResultEvent ev, Set<Long> fled, boolean draw, boolean siege, boolean repeatOpponent,
                                  List<PlayerCredit> credits, List<Long> noBaseReward) {
        long sideMerit = 0;
        boolean anyEarned = false;
        for (int i = 0; i < side.ids().size(); i++) {
            long pid = side.ids().get(i);
            boolean ranAway = fled.contains(pid);
            boolean earned = GuildWarRules.earnsBaseReward(side.won(), ranAway, settlementOf(ev, pid));
            SideReward base = earned ? side.base() : SideReward.ZERO;
            BonusReward bonus = i == 0 ? side.bonus() : BonusReward.ZERO;
            if (!earned) {
                noBaseReward.add(pid);
            }
            anyEarned |= earned;
            long silver = base.silver() + bonus.silver();
            long merit = base.merit() + bonus.merit();
            sideMerit += merit;
            credits.add(new PlayerCredit(pid, side.guildId(), side.teamIndex(), side.won() && !ranAway, draw,
                    base.contribution() + bonus.contribution(), merit, silver > 0 ? ids.getAsLong() : 0L, silverBundle(silver),
                    side.opponentHead(), repeatOpponent, siege));
        }
        return new SideTotals(side.bonus().guildFunds() + (anyEarned ? side.base().guildFunds() : 0L), sideMerit);
    }

    private static BattleSettlementData settlementOf(BattleResultEvent ev, long playerId) {
        return ev.getSettlementsList().stream().filter(s -> s.getPlayerId() == playerId).findFirst().orElse(null);
    }

    private static void logSettled(GuildWarBattleContext gw, long battleId, SettleResult result) {
        String battle = Long.toUnsignedString(battleId);
        String bounty = Long.toUnsignedString(gw.getBountyId());
        switch (result.held()) {
            case NONE -> {
            }
            case DAILY_LIMIT -> log.info("[guild-war] bounty {} kept active: reward recipient {} reached the daily bounty payout limit, battle {} is settled as usual", bounty,
                    Long.toUnsignedString(result.heldPlayerId()), battle);
            case RECIPIENT_REMOVED -> log.info("[guild-war] bounty {} kept active: reward recipient {} has been removed, battle {} is settled as usual", bounty,
                    Long.toUnsignedString(result.heldPlayerId()), battle);
        }
        if (result.owedCredits() > 0) {
            log.info("[guild-war] battle {} left {} silver credits in the owed queue (credit window full or role fence frozen {})", battle, result.owedCredits(), result.frozenPlayers());
        }
        if (!result.removedPlayers().isEmpty()) {
            log.error("[guild-war] battle {}: players {} have been removed, nothing of this battle is written for them", battle, result.removedPlayers());
        }
        if (result.issuerGuildGone()) {
            log.error("[guild-war] bounty {} torn but its issuer guild no longer exists; the issuer half of the public-funds stake is not refunded (battle {})", bounty, battle);
        }
    }

    /**
     * 提交之后的播报。判据只取这一次提交的结果，而同一局只会提交成功一次，所以重放与多副本都不会重复播。
     *
     * @param streakBonusSilver 终结连胜的悬赏银两；连胜捷报只报这一项，不含破旗首功
     */
    private void announce(GuildWarBattleContext gw, long battleId, Side attacker, Side defender, GuildWarBattleSummary summary,
                          Map<Long, String> names, BannerDelta banner, BountyTransfer bounty, SettleResult result, int endedStreak,
                          long streakBonusSilver) {
        Deadline d = Deadline.after(BACKGROUND_LOOKUP_BUDGET_MS);
        // 按攻守两方各推一条、各填自己的帮：客户端只认本帮的变动
        ports.updates().warUpdated(attacker.guildId(), attacker.ids());
        ports.updates().warUpdated(defender.guildId(), defender.ids());

        if (banner != null && banner.ownerAfter() != banner.ownerBefore()) {
            long before = banner.ownerBefore();
            alertGuilds(GuildWarAlertS2C.newBuilder()
                    .setKind(banner.capturedByWinner() ? GuildWarAlertKind.GUILD_WAR_ALERT_KIND_LEYLINE_CAPTURED
                            : GuildWarAlertKind.GUILD_WAR_ALERT_KIND_LEYLINE_RETURNED_UNOWNED)
                    .setLeylineId(gw.getLeylineId())
                    .setSceneConfigId(GuildWarRules.leylineById(gw.getLeylineId()).map(LeylineMeta::sceneConfigId).orElse(0))
                    .setAttackerGuildId(attacker.guildId())
                    .setAttackerGuildName(summary.attackerGuildName())
                    .setDefenderGuildId(before)
                    .setDefenderGuildName(before == 0 ? "" : summary.defenderGuildName())
                    .setBattleId(battleId)
                    .build(), d, attacker.guildId(), before);
        }
        if (bounty != null) {
            alertBounty(gw, battleId, summary, names, bounty.facts(), result, d);
        }
        if ((attacker.won() || defender.won()) && attacker.head() != 0 && defender.head() != 0) {
            Side winner = attacker.won() ? attacker : defender;
            Side loser = attacker.won() ? defender : attacker;
            StreakAlert streak = GuildWarRules.streakAlert(result.grownStreaks().getOrDefault(winner.head(), 0), endedStreak, streakBonusSilver);
            if (streak.count() > 0) {
                alertGuilds(GuildWarAlertS2C.newBuilder()
                        .setKind(GuildWarAlertKind.GUILD_WAR_ALERT_KIND_STREAK_BOUNTY)
                        .setAttackerGuildId(winner.guildId())
                        .setAttackerGuildName(attacker.won() ? summary.attackerGuildName() : summary.defenderGuildName())
                        .setDefenderGuildId(loser.guildId())
                        .setDefenderGuildName(attacker.won() ? summary.defenderGuildName() : summary.attackerGuildName())
                        .setActorPlayerId(winner.head())
                        .setActorName(nameIn(names, winner.head()))
                        .setTargetPlayerId(loser.head())
                        .setTargetName(nameIn(names, loser.head()))
                        .setBattleId(battleId)
                        .setRewardSilver(streak.silver())
                        .setStreakCount(streak.count())
                        .build(), d, attacker.guildId(), defender.guildId());
            }
        }
    }

    /**
     * 追杀令结案（追杀成功销单 / 反杀够数撕单）或反杀一名追兵但还没到撕单数。同一名追兵再被反杀（反杀数不加）、领赏人收不了而整笔不转移
     * 都不播。actor 恒为追兵、target 恒为目标；发单帮与攻守两帮都收得到。
     */
    private void alertBounty(GuildWarBattleContext gw, long battleId, GuildWarBattleSummary summary, Map<Long, String> names,
                             BountyFacts facts, SettleResult result, Deadline d) {
        BountyResolution bounty = result.bounty();
        GuildWarAlertS2C.Builder alert = GuildWarAlertS2C.newBuilder()
                .setBountyId(gw.getBountyId())
                .setBattleId(battleId)
                .setAttackerGuildId(gw.getAttackerGuildId())
                .setAttackerGuildName(summary.attackerGuildName())
                .setDefenderGuildId(gw.getDefenderGuildId())
                .setDefenderGuildName(summary.defenderGuildName())
                .setActorPlayerId(facts.hunterId())
                .setActorName(nameIn(names, facts.hunterId()))
                .setTargetPlayerId(facts.targetId())
                .setTargetName(nameIn(names, facts.targetId()));
        if (bounty.status() == GuildWarBountyStatus.GUILD_WAR_BOUNTY_STATUS_COMPLETED_VALUE
                || bounty.status() == GuildWarBountyStatus.GUILD_WAR_BOUNTY_STATUS_TORN_BY_TARGET_VALUE) {
            alert.setKind(GuildWarAlertKind.GUILD_WAR_ALERT_KIND_BOUNTY_RESOLVED)
                    .setBountyStatusValue(bounty.status())
                    .setRewardSilver(bounty.rewardSilver());
        } else if (bounty.outcomeTag() == GuildWarRules.TAG_COUNTER_KILL) {
            alert.setKind(GuildWarAlertKind.GUILD_WAR_ALERT_KIND_BOUNTY_COUNTER_KILL)
                    .setCounterKills(bounty.counterKills())
                    .setCounterKillTear(facts.counterKillTear());
        } else {
            return;
        }
        alertGuilds(alert.build(), d, result.bountyIssuerGuildId(), gw.getAttackerGuildId(), gw.getDefenderGuildId());
    }

    // ================================================================ 11. 后台收尾

    /**
     * 一轮追杀令到期收尾：从上一轮停下的地方翻一页，逐张置过期并原路退回托管（多副本同时跑也只退一次）。某张这一轮退不成就跳过，
     * 等游标转回来再试，不挡后面的；发不出号则本轮到此为止，游标停在这一张之前。
     *
     * @return 这一轮收尾了几张
     */
    public int expireDueBounties(int limit) throws SQLException {
        long now = nowMs.getAsLong();
        List<BountyRow> page = store.listDueBounties(now - BOUNTY_EXPIRY_GRACE_MS, expiryCursor, limit);
        int expired = 0;
        for (BountyRow b : page) {
            long refundOpId = GuildWarRules.bountyExpiryRefundSilver(b) > 0 ? ids.getAsLong() : 0L;
            try {
                ExpireBountyResult result = store.expireBounty(b, refundOpId, GuildWarService::silverBundle, lease(), now);
                expired += result.expired() ? 1 : 0;
                deliverInBackground(result.refundOp());
                if (result.issuerGuildGone()) {
                    log.error("[guild-war] bounty {} expired but its issuer guild {} no longer exists; the public-funds stake is not refunded", Long.toUnsignedString(b.bountyId()),
                            Long.toUnsignedString(b.issuerGuildId()));
                }
                if (result.refundAbandoned()) {
                    log.error("[guild-war] bounty {} expired but its issuer {} has been removed; the silver refund is abandoned",
                            Long.toUnsignedString(b.bountyId()), Long.toUnsignedString(b.issuerPlayerId()));
                }
            } catch (SQLException | RuntimeException e) {
                log.error("[guild-war] expire bounty {} failed, will retry when the cursor comes back: {}", Long.toUnsignedString(b.bountyId()), e.toString());
            }
            expiryCursor = b;
        }
        if (page.size() < limit) {
            expiryCursor = null;
        }
        return expired;
    }

    /**
     * 一轮灵脉分红：给守满了整份的占领帮结账。灵脉所在的区已经并走的，结完就放掉：并区之后没有人再能去打那座灵脉，不能让它一直产出。
     *
     * @return 这一轮产出了几份
     */
    public int accrueDueLeylineDividends(int limit) throws SQLException {
        long now = nowMs.getAsLong();
        DividendRule dividend = DividendRule.of(rule());
        MergedZoneResolver zones = ports.zones().get();
        int shares = 0;
        for (LeylineRow row : store.listDueDividendLeylines(now - dividend.intervalMs(), limit)) {
            try {
                shares += store.accrueLeylineDividend(row.zoneId(), row.leylineId(), row.ownerGuildId(), GameDay.weekKey(now), dividend, now);
                if (zones.resolveFinalZone(row.zoneId()) != row.zoneId()) {
                    store.releaseLeyline(row.zoneId(), row.leylineId(), row.ownerGuildId(), now);
                }
            } catch (SQLException | RuntimeException e) {
                log.error("[guild-war] dividend of leyline {} in zone {} failed, will retry next round: {}", row.leylineId(), row.zoneId(), e.toString());
            }
        }
        return shares;
    }

    /** 把待入账的银两转成资产指令并当场投一次；仍满、仍冻结的留到下一轮。 */
    public int convertOwedCredits(int limit) throws SQLException {
        long now = nowMs.getAsLong();
        List<AssetOp> ops = store.convertCreditOwed(limit, now, now + assetLeaseMs, () -> AssetOpDecisions.leaseToken(LEASE_TOKENS));
        ops.forEach(this::deliverInBackground);
        return ops.size();
    }

    /** 清理过了保留期的终态追杀令与对局去重行（每张表至多 limit 行，没删完的下一轮接着删）。 */
    public int purgeExpiredRows(int limit) throws SQLException {
        long now = nowMs.getAsLong();
        return store.purgeTerminalBounties(now, limit) + store.purgeSettledRows(now, limit);
    }
}
