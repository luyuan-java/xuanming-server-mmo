package com.game.scene.battle;

import static org.assertj.core.api.Assertions.assertThat;

import com.game.api.proto.ClientForward;
import com.game.api.proto.PlayerEnter;
import com.game.api.proto.SceneBattleReply;
import com.game.common.RunMode;
import com.game.player.store.state.PlayerState;
import com.game.proto.BattleConfirmedEvent;
import com.game.proto.BattleEndS2C;
import com.game.proto.BattleReconnectS2C;
import com.game.proto.BattleRouting;
import com.game.proto.BattleSettlementData;
import com.game.proto.CancelBattlePrepareRequest;
import com.game.proto.EnterSceneC2SRequest;
import com.game.proto.MessageContent;
import com.game.proto.PrepareBattleRequest;
import com.game.proto.PrepareBattleResponse;
import com.game.proto.SceneInfoComp;
import com.game.proto.TipInfoMessage;
import com.game.proto.eBattleOutcome;
import com.game.scene.asset.AssetOpService;
import com.game.scene.attribute.AttributeFeature;
import com.game.scene.attribute.AttributeService;
import com.game.scene.attribute.AttributeTables;
import com.game.scene.audit.GainAnomalyDetector;
import com.game.scene.bag.BagFeature;
import com.game.scene.bag.BagService;
import com.game.scene.bag.BagTables;
import com.game.scene.currency.CurrencyFeature;
import com.game.scene.currency.CurrencyService;
import com.game.scene.metrics.SceneBattleMetrics;
import com.game.scene.metrics.SceneMetrics;
import com.game.scene.mission.ActivityFeature;
import com.game.scene.mission.MissionFeature;
import com.game.scene.mission.MissionService;
import com.game.scene.mission.MissionTables;
import com.game.scene.pet.PetFeature;
import com.game.scene.pet.PetService;
import com.game.scene.pet.PetTables;
import com.game.scene.player.ItemGuids;
import com.game.scene.player.Wallet;
import com.game.scene.skill.SkillFeature;
import com.game.scene.skill.SkillService;
import com.game.scene.skill.SkillTables;
import com.game.scene.team.TeamFollow;
import com.game.scene.testing.Contracts;
import com.game.scene.testing.FakeBattleLocks;
import com.game.scene.testing.FakeCosmeticGiftRemote;
import com.game.scene.testing.FakePlayerRepository;
import com.game.scene.testing.FakePlayerRepository.PendingHandOff;
import com.game.scene.testing.FakeProxyStallStore;
import com.game.scene.testing.FakeSceneTables;
import com.game.scene.testing.FakeSwitchTargets;
import com.game.scene.testing.FakeTeamChecks;
import com.game.scene.testing.FakeTravelTargets;
import com.game.scene.testing.ManualClock;
import com.game.scene.testing.ManualExecutor;
import com.game.scene.testing.RecordingAssetAudit;
import com.game.scene.testing.RecordingSink;
import com.game.scene.testing.RecordingTeamFollow;
import com.game.scene.world.ClientRequestHandler;
import com.game.scene.world.CrossNodeSwitch;
import com.game.scene.world.PlayerData;
import com.game.scene.world.PlayerLocations;
import com.game.scene.world.PlayerRepository.ProgressResult;
import com.game.scene.world.PlayerSnapshots;
import com.game.scene.world.Scene;
import com.game.scene.world.SceneClock;
import com.game.scene.world.SceneFeature;
import com.game.scene.world.SceneInstances;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.SceneWorld;
import com.game.scene.world.SwitchPhase;
import com.game.scene.world.TeamChecks.TeamCheck;
import com.game.scene.world.Vec3;
import com.game.scene.world.WorldTestAccess;
import com.game.scene.world.ZoneTravel;
import com.game.table.ConfigTables;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * 回合制战斗（批次 6.3）组件测试的共用装配：与 {@code SceneNode} 同形的一整套——真 {@link SceneWorld}（15 参构造，跨 zone 传送开着，战斗钩子 = 真
 * {@link PlayerBattleService}）、真 {@link BattleSettlementService} 与全部玩法服务（货币 / 背包 / 属性 / 宝宝 / 任务 / 技能，<b>正式配表</b>）、
 * 全功能的 {@link ClientRequestHandler}（DEV 运行模式），外部依赖全是假的：
 * <ul>
 *   <li>{@link #locks}：内存版 Redis（{@link FakeBattleLocks}，按真值表执行；可挂起、乱序完成、注入失败与重放）；</li>
 *   <li>{@link #logic}：手动驱动的逻辑线程（{@link ManualExecutor}）——Redis 结局的回调只入队，{@link #drain()} 才跑；</li>
 *   <li>{@link #repo}：假仓库（加载、在线存盘、交出都挂起，测试决定结局；durable 由 {@code repo.takeProgress().complete(SAVED)} 控制）；</li>
 *   <li>{@link #sink}：记录全部出站；{@link #clock}：手动时钟（Redis 的 TTL 也按它走）；{@link #targets}：假的跨节点选目标（开了 5.2）；
 *       {@link #travelTargets} / {@link #teamChecks}：跨 zone 传送（5.4）的假选目标与假在队检查；</li>
 *   <li>{@link #follows}：记录型组队跟随（要换成别的实现用带工厂的构造）。</li>
 * </ul>
 * 两张主世界地图各一个场景（{@link #scene1}、{@link #scene2}）。全部调用都在测试线程上（它就是逻辑线程）。
 *
 * <p><b>典型写法</b>：
 * <pre>{@code
 * BattleFixture f = new BattleFixture();
 * ScenePlayer p = f.enter(11, 1001);                       // 新号进场，恢复读已处理（recovery = READY），出站记录已清
 * var reply = f.prepare(1001, 7);                          // 发备战；写锁已在假 Redis 上执行，回调还在队列里
 * f.drain();                                               // 逻辑线程处理写锁结局
 * assertThat(BattleFixture.tipOf(BattleFixture.done(reply))).isZero();   // 不要直接 reply.join()：见 done()
 * f.locks.hold(Op.CONFIRM);                                // 之后的 CONFIRM 挂起，由测试决定何时、怎样完成
 * f.confirm(1001, 7, f.deadline());
 * f.locks.take(Op.CONFIRM).fail(new RuntimeException("超时"));
 * f.drain();
 * }</pre>
 * 包内可见的运行态（{@code lockPending} / {@code lockExtended} / {@code rescuing} / {@code cancelRequested} / 恢复状态）本包的测试直接用；
 * 别的包（{@code world}、{@code team}）的测试用本类末尾的静态访问器。
 */
public final class BattleFixture {

    public static final long LINK = 1;
    /** 本节点号（跨节点换图判「选中的是不是自己」）。 */
    public static final int LOCAL_NODE = 3;
    public static final int TARGET_NODE = 4;
    /** 别的节点上的场景号（本节点没有）。 */
    public static final long REMOTE_SCENE = 900_001;
    public static final int ZONE = 1;
    public static final int GATE_NODE = 7;
    public static final String GATE_INSTANCE = "gate-instance-test";
    public static final String SCENE_INSTANCE = "scene-instance-test";
    /** 备战请求里的 battle 节点号（写进冻结与锁的 n）。 */
    public static final int BATTLE_NODE = 21;
    /** 缺省的战斗时长与备战时长（{@link #deadline()} / {@link #prepareDeadline()}）。 */
    public static final long BATTLE_MILLIS = 300_000;
    public static final long PREPARE_MILLIS = 60_000;
    /**
     * FIGHTING 冻结在战斗期限之后还要保持的窗口 = Match 终局宽限 + 收件箱投递余量（{@link BattleFreeze#fightingReleaseAtMs}）：
     * 有效期限 = 期限 + 它，reaper 到了有效期限才复核；FIGHTING 锁还要再多活一个续冻上限。
     */
    public static final long OUTCOME_WINDOW_MILLIS = com.game.api.match.MatchBudgets.TERMINAL_OUTCOME_GRACE_MS
            + BattleFreeze.INBOX_DELIVERY_MARGIN_MS;
    /**
     * 进战斗那一刻（期限 = 现在 + {@link #BATTLE_MILLIS}）确认续出的 FIGHTING 锁 TTL（秒）= 续冻上限
     * （{@link BattleFreeze#fightingHoldDeadlineMs}）的剩余 + 60 s。
     */
    public static final long FIGHTING_LOCK_TTL_SEC = (BATTLE_MILLIS + OUTCOME_WINDOW_MILLIS + BattleFreeze.MAX_FIGHTING_EXTEND_MS) / 1000
            + com.game.discovery.battle.BattleRedis.LOCK_EXTRA_TTL_SEC;
    public static final int TIP = 23;

    /** 正式配表（与 mmorpg 逐字节一致），全部测试共用一份。 */
    public static final ConfigTables CONFIG = loadConfig();

    /** 给组队跟随工厂的装配件（{@code new TeamFollowService(reads, probe, w.logic(), w.metrics())}）。 */
    public record Wiring(Executor logic, SceneMetrics metrics, SceneClock clock) {
    }

    public final ManualClock clock = new ManualClock();
    public final ManualExecutor logic = new ManualExecutor();
    public final RecordingSink sink = new RecordingSink();
    public final FakePlayerRepository repo = new FakePlayerRepository();
    public final FakeSwitchTargets targets = new FakeSwitchTargets();
    /** 跨 zone 传送（批次 5.4）的假选目标（缺省挂起）与假在队检查（缺省经 {@link #logic} 回「不在队」）。 */
    public final FakeTravelTargets travelTargets = new FakeTravelTargets();
    public final FakeTeamChecks teamChecks = new FakeTeamChecks();
    public final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    public final RecordingAssetAudit audit = new RecordingAssetAudit();
    public final FakeBattleLocks locks = new FakeBattleLocks(clock::epochMillis);
    /** 缺省的记录型组队跟随；用带工厂的构造换掉时为 null。 */
    public final RecordingTeamFollow follows;
    public final TeamFollow teamFollow;
    public final SceneMetrics sceneMetrics = new SceneMetrics(meters);
    public final SceneBattleMetrics battleMetrics = new SceneBattleMetrics(meters);
    public final CurrencyService currency;
    public final BagService bags;
    public final com.game.scene.appearance.AppearanceTables appearanceTables = com.game.scene.appearance.AppearanceTables.from(CONFIG);
    public final com.game.scene.appearance.AppearanceService appearance;
    /** 赠礼的好友核对与投递，每次都挂起，由用例决定结局。 */
    public final FakeCosmeticGiftRemote giftRemote = new FakeCosmeticGiftRemote();
    /** 礼单号序列；置为 -1 = 下一次取号取不到（回 0）。 */
    public final AtomicLong giftOrderIdSeq = new AtomicLong(3_000_000);
    /** 好友赠礼；本夹具里区服开关是开的（生产缺省关），要测关闸自己关 {@link #appearance} 的。 */
    public final com.game.scene.appearance.CosmeticGiftService gifts;
    final com.game.scene.rename.PlayerRenameTables renameTables = com.game.scene.rename.PlayerRenameTables.from(CONFIG);
    final com.game.scene.rename.PlayerRenameService renameService;
    final com.game.scene.afkpass.AfkPassTables afkPassTables = com.game.scene.afkpass.AfkPassTables.from(CONFIG);
    final com.game.scene.afkpass.AfkPassService afkPassService;
    public final com.game.scene.merchant.MysteryMerchantTables merchantTables = com.game.scene.merchant.MysteryMerchantTables.from(CONFIG);
    public final com.game.scene.merchant.MysteryMerchantService merchant;
    public final com.game.scene.spiritshop.SpiritShopTables spiritShopTables = com.game.scene.spiritshop.SpiritShopTables.from(CONFIG);
    public final com.game.scene.spiritshop.SpiritShopService spiritShop;
    public final com.game.scene.travelpass.TravelPassTables travelPassTables = com.game.scene.travelpass.TravelPassTables.from(CONFIG);
    public final com.game.scene.travelpass.TravelPassService travelPass;
    public final com.game.scene.rewardedad.RewardedAdTables rewardedAdTables = com.game.scene.rewardedad.RewardedAdTables.from(CONFIG);
    public final com.game.scene.rewardedad.RewardedAdService rewardedAd;
    public final com.game.scene.season.SeasonTables seasonTables = com.game.scene.season.SeasonTables.from(CONFIG);
    public final com.game.scene.season.SeasonService season;
    public final com.game.scene.trial.TrialJournalTables trialJournalTables = com.game.scene.trial.TrialJournalTables.from(CONFIG);
    public final com.game.scene.trial.TrialJournalService trialJournal;
    public final com.game.scene.craft.SkillCraftTables skillCraftTables = com.game.scene.craft.SkillCraftTables.from(CONFIG);
    /** 代打摊位目录（假 Redis Hash）；点名宗师的请求与摊位列表先现读再派发，应答在 {@link #drain()} 之后。 */
    public final FakeProxyStallStore stallStore = new FakeProxyStallStore();
    public final com.game.scene.craft.CraftProxyStallDirectory proxyDirectory =
            new com.game.scene.craft.CraftProxyStallDirectory(stallStore, Runnable::run);
    /** 代工请求派发前读买家队伍名单的口；缺省人人不在队伍里。 */
    public com.game.scene.team.TravelTeamChecks.MembershipReads proxyTeams =
            playerId -> CompletableFuture.completedFuture(com.game.discovery.team.TeamMembership.KEY_MISSING);
    public final java.util.List<com.game.proto.mail.SendMailRequest> sentOutboxMails = new java.util.ArrayList<>();
    public int nextOutboxReplyTip;
    private final AtomicLong outboxMailIdSeq = new AtomicLong(7000);
    /** 待寄邮件的请求号序列；置为 -1 = 下一次取号取不到（回 0）。 */
    public final AtomicLong outboxReqIdSeq = new AtomicLong(900_000);
    public final com.game.scene.mail.PlayerMailOutboxService mailOutbox;
    public final com.game.scene.craft.SkillCraftService skillCraft;
    public final com.game.scene.festivalbeast.FestivalBeastTables festivalBeastTables = com.game.scene.festivalbeast.FestivalBeastTables.from(CONFIG);
    public final com.game.scene.festivalbeast.FestivalBeastService festivalBeast;
    /** 江湖规则行（缺省 = 正式表第 1 行）；要测关闭 / 缺行时直接换掉。 */
    public com.game.table.JianghuRuleTable jianghuRule = CONFIG.jianghuRule().find(1).orElseThrow();
    public final com.game.scene.jianghu.JianghuService jianghu;
    public final com.game.scene.skill.ClassSkillService classSkill;
    public final com.game.scene.equip.EquipmentService equipment;
    public final com.game.scene.equip.EquipmentCraftService craft;
    public final AttributeService attributes;
    public final PetService pets;
    public final PetFeature petFeature;
    public final AttributeFeature attributeFeature;
    public final MissionService missions;
    public final SkillService skills;
    public final SceneBattleTables tables = SceneBattleTables.from(CONFIG);
    public final BattleSettlementService settlements;
    public final PlayerBattleService battle;
    public final SceneWorld world;
    /** 注册进 {@link #handler} 的全部玩法功能；在途闸矩阵据此核对「主代码里的功能类都在夹具里」。 */
    public final List<SceneFeature> features;
    public final ClientRequestHandler handler;
    public final Scene scene1;
    public final Scene scene2;
    /** 144 / 150 / 184 的消息号。 */
    public final int reconnectHintId = Contracts.REGISTRY.requireId("BattleClientPlayer", "NotifyBattleReconnect");
    public final int battleEndId = Contracts.REGISTRY.requireId("BattleClientPlayer", "NotifyBattleEnd");
    public final int petListChangedId = Contracts.REGISTRY.requireId("ScenePetClientPlayer", "NotifyPetListChanged");
    /** false = 快照路由取不到（会话链路不在登记表里，备战回 1003）。 */
    public boolean routingAvailable = true;
    /**
     * 每次铸物品 / 宝宝 guid 之前跑一遍（null = 不跑）。背包入包在「规划完成、还没改状态」的那一刻铸号，所以它是结算应用 i 步（掉落）中途的一个注入点：
     * 让它抛异常 = 「某一步抛异常」；在里面再调一次 {@code settlements.apply} = 同一玩家的重入。
     */
    public Runnable beforeItemMint;

    private final AtomicLong guidSeq = new AtomicLong(1L << 60);
    private long requestIds = 1000;

    public BattleFixture() {
        this(null);
    }

    /** @param teamFollowFactory 用别的组队跟随实现（如真的 {@code TeamFollowService}）；null = 记录型 {@link #follows} */
    public BattleFixture(Function<Wiring, TeamFollow> teamFollowFactory) {
        this(teamFollowFactory, SceneInstances.DISABLED);
    }

    /** 镜像取号与战斗恢复的竞态使用同一个世界；默认装配仍不启用实例取号。 */
    public BattleFixture(Function<Wiring, TeamFollow> teamFollowFactory, SceneInstances instances) {
        ItemGuids guids = count -> {
            Runnable hook = beforeItemMint;
            if (hook != null) {
                hook.run();
            }
            long[] out = new long[count];
            for (int i = 0; i < count; i++) {
                out[i] = guidSeq.incrementAndGet();
            }
            return out;
        };
        if (teamFollowFactory == null) {
            follows = new RecordingTeamFollow();
            teamFollow = follows;
        } else {
            follows = null;
            teamFollow = teamFollowFactory.apply(new Wiring(logic, sceneMetrics, clock));
        }
        currency = new CurrencyService(audit, GainAnomalyDetector.off(), sceneMetrics, clock);
        // 与 SceneNode 共享同一装备规则；固定随机源使矩阵双方完全可比较。
        var equipmentRules = new com.game.scene.equip.EquipmentRules(com.game.scene.equip.EquipmentTables.from(CONFIG), bound -> 0);
        bags = new BagService(BagTables.from(CONFIG, equipmentRules), guids, audit, GainAnomalyDetector.off(), sceneMetrics);
        attributes = new AttributeService(AttributeTables.from(CONFIG), clock, currency, sceneMetrics, equipmentRules);
        equipment = new com.game.scene.equip.EquipmentService(equipmentRules, bags, currency, attributes, sceneMetrics);
        mailOutbox = new com.game.scene.mail.PlayerMailOutboxService(
                request -> {
                    sentOutboxMails.add(request);
                    int tip = nextOutboxReplyTip;
                    var resp = com.game.proto.mail.SendMailResponse.newBuilder()
                            .setErrorMessage(TipInfoMessage.newBuilder().setId(tip))
                            .setMailId(tip == 0 ? outboxMailIdSeq.incrementAndGet() : 0L)
                            .build();
                    return CompletableFuture.completedFuture(resp);
                }, outboxReqIdSeq::incrementAndGet, clock, logic, sceneMetrics);
        craft = new com.game.scene.equip.EquipmentCraftService(equipmentRules, bags, currency, attributes, sceneMetrics, clock)
                .withProxyInfrastructure(proxyDirectory, mailOutbox);
        merchant = new com.game.scene.merchant.MysteryMerchantService(merchantTables, bags, currency, clock, sceneMetrics);
        spiritShop = new com.game.scene.spiritshop.SpiritShopService(spiritShopTables, bags, currency, clock, sceneMetrics);
        travelPass = new com.game.scene.travelpass.TravelPassService(travelPassTables, bags, currency, clock, sceneMetrics);
        rewardedAd = new com.game.scene.rewardedad.RewardedAdService(rewardedAdTables, currency, clock, sceneMetrics);
        season = new com.game.scene.season.SeasonService(seasonTables, currency, attributes, clock, sceneMetrics);
        attributes.withSeason((p, out) -> season.collectEffects(p, clock.epochMillis(), out), season::activeSeasonId);
        missions = new MissionService(MissionTables.from(CONFIG), bags, clock);
        skills = new SkillService(SkillTables.from(CONFIG), clock, sceneMetrics, Contracts.IDS);
        pets = new PetService(PetTables.from(CONFIG), currency, guids, clock, new SplittableRandom(7), sceneMetrics)
                .withBags(bags);
        petFeature = new PetFeature(pets, Contracts.REGISTRY);
        attributeFeature = new AttributeFeature(attributes, Contracts.REGISTRY, (w, player) -> {
            petFeature.onOwnerLevelChanged(w, player);
            missions.onLevelChanged(player);
        });
        appearance = new com.game.scene.appearance.AppearanceService(appearanceTables, bags, clock, Contracts.REGISTRY)
                .withCurrency(currency)
                .withCosmeticGiftSendEnabled(true);
        gifts = new com.game.scene.appearance.CosmeticGiftService(appearance, appearanceTables, travelPass, currency, mailOutbox,
                giftRemote, giftOrderIdSeq::incrementAndGet, clock, logic, Contracts.REGISTRY);
        rewardedAd.withServices(season, appearance, merchant);
        trialJournal = new com.game.scene.trial.TrialJournalService(trialJournalTables, bags, appearance, clock, sceneMetrics,
                season::activeSeasonId);
        skillCraft = new com.game.scene.craft.SkillCraftService(skillCraftTables, bags, currency, attributes, pets, clock, sceneMetrics)
                .withProxyInfrastructure(proxyDirectory, mailOutbox);
        festivalBeast = new com.game.scene.festivalbeast.FestivalBeastService(festivalBeastTables, pets, clock, petListChangedId);
        jianghu = new com.game.scene.jianghu.JianghuService(currency, bags, () -> jianghuRule, clock::epochMillis, sceneMetrics);
        classSkill = new com.game.scene.skill.ClassSkillService(currency, attributes, pets)
                .withMetrics(sceneMetrics)
                .withActiveSeason(season::activeSeasonId)
                .withCraftUnlockGate(skillCraft::isCraftUnlockGateEnabled);
        settlements = new BattleSettlementService(currency, bags, pets, missions, tables, battleMetrics, clock, petListChangedId)
                .withSeasonService(season)
                .withTrialJournalService(trialJournal)
                .withFestivalBeastService(festivalBeast)
                .withTravelPassService(travelPass)
                .withJianghuService(jianghu);
        battle = new PlayerBattleService(locks, settlements, tables, pets, this::routing, teamFollow, battleMetrics, clock, logic,
                reconnectHintId, battleEndId)
                .withTrialJournalService(trialJournal)
                .withFestivalBeastService(festivalBeast)
                .withSeasonService(season)
                .withJianghuService(jianghu);
        // 进场规整同 SceneNode：背包 → 属性 → 宝宝 → 任务 → 两本账本的加载检查
        world = new SceneWorld(new FakeSceneTables(), Contracts.IDS, sink, repo, new AtomicLong(5000)::incrementAndGet, clock,
                sceneMetrics, player -> {
                    bags.initializeOnLoad(player);
                    attributes.initializeOnLoad(player);
                    pets.initializeOnLoad(player);
                    missions.initializeOnLoad(player);
                    proxyDirectory.drainPendingReputation(player);
                    if (player.craft().state().getProxyStallOpen()) {
                        proxyDirectory.syncPlayer(player);
                    }
                    AssetOpService.checkLedgerOnLoad(player);
                    PlayerBattleService.checkLedgerOnLoad(player);
                }, PlayerSnapshots.NONE, PlayerLocations.NONE, teamFollow,
                new CrossNodeSwitch(LOCAL_NODE, targets, owned -> { }, Duration.ofSeconds(4), Duration.ofSeconds(30)),
                instances, battle,
                new ZoneTravel(ZONE, travelTargets, teamChecks, Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(30)));
        // 绑定单测逻辑线程守卫，确保全部基于 BattleFixture 的用例在越线程断言下运行。
        Thread fixtureLogicThread = Thread.currentThread();
        world.withLogicThreadGuard(() -> Thread.currentThread() == fixtureLogicThread);
        // 226 的在队检查缺省经逻辑线程回「不在队」（drain 之后才回，同真实现的投递）；选目标缺省挂起
        teamChecks.replyWith(logic, call -> TeamCheck.NOT_IN_TEAM);
        battle.attach(world);
        gifts.attach(world);
        BagFeature bagFeature = new BagFeature(bags, currency);
        repo.setRenameClock(clock::epochMillis);
        renameService = new com.game.scene.rename.PlayerRenameService(renameTables, bags, clock, Contracts.REGISTRY);
        afkPassService = new com.game.scene.afkpass.AfkPassService(afkPassTables, currency, clock,
                com.game.scene.afkpass.AfkPassService.ProjectionSink.NOOP, logic)
                .withBags(bags);
        world.withAfkPassService(afkPassService);
        world.withActiveSeason(season::activeSeasonId)
                .withCraftUnlockGate(skillCraft::isCraftUnlockGateEnabled);
        var proxyReads = new com.game.scene.craft.ProxyOrderReader(playerId -> proxyTeams.readAsync(playerId), proxyDirectory, logic);
        features = List.of(
                new com.game.scene.appearance.AppearanceFeature(appearance, gifts),
                new com.game.scene.rename.PlayerRenameFeature(renameService),
                new com.game.scene.afkpass.AfkPassFeature(afkPassService, attributes, Contracts.REGISTRY, bagFeature),
                new CurrencyFeature(currency),
                attributeFeature,
                bagFeature, new com.game.scene.equip.EquipmentFeature(equipment, craft, bagFeature, attributes, proxyReads, Contracts.REGISTRY),
                new com.game.scene.equip.EquipLoadoutFeature(new com.game.scene.equip.EquipLoadoutService(equipment, bags, bagFeature,
                        attributes, pets, season, clock), attributes, pets, Contracts.REGISTRY),
                new com.game.scene.merchant.MysteryMerchantFeature(merchant, bagFeature),
                new com.game.scene.spiritshop.SpiritShopFeature(spiritShop, bagFeature),
                new com.game.scene.rewardedad.RewardedAdFeature(rewardedAd),
                new com.game.scene.season.SeasonFeature(season, attributes, Contracts.REGISTRY),
                new com.game.scene.trial.TrialJournalFeature(trialJournal),
                new BattleResultFeature(),
                new MissionFeature(missions), new ActivityFeature(missions)
                        .withFestivalBeastService(festivalBeast)
                        .withTravelPassCatalog(travelPass, appearance, spiritShop),
                new com.game.scene.festivalbeast.FestivalBeastFeature(festivalBeast),
                new com.game.scene.travelpass.TravelPassFeature(travelPass, bagFeature),
                new com.game.scene.jianghu.JianghuFeature(jianghu, bagFeature),
                new SkillFeature(skills),
                new com.game.scene.skill.ClassSkillFeature(classSkill, attributes, Contracts.REGISTRY, pets),
                new com.game.scene.craft.SkillCraftFeature(skillCraft, attributes, pets, proxyReads, Contracts.REGISTRY),
                petFeature);
        handler = new ClientRequestHandler(world, Contracts.REGISTRY, Contracts.IDS, RunMode.DEV, features);
        scene1 = world.createScene(1);
        scene2 = world.createScene(2);
    }

    private static ConfigTables loadConfig() {
        Path dir = Files.isDirectory(Path.of("../config-data/tables")) ? Path.of("../config-data/tables")
                : Path.of("config-data/tables");
        return ConfigTables.load(dir);
    }

    private BattleRouting routing(ScenePlayer player) {
        if (!routingAvailable) {
            return null;
        }
        BattleRouting.Builder route = BattleRouting.newBuilder()
                .setSceneNodeId(LOCAL_NODE)
                .setSceneInstanceId(SCENE_INSTANCE)
                .setZoneId(ZONE);
        var session = player.session();
        // 同 SceneNode：托管中没有会话，会话与网关三个字段留空
        return session == null ? route.build()
                : route.setSessionId(session.sessionId()).setGateNodeId(GATE_NODE).setGateInstanceId(GATE_INSTANCE).build();
    }

    // ================================================================== 驱动：逻辑线程、时间

    /** 让逻辑线程把队列里的任务（Redis 结局的回调等）全部跑完；返回跑了几个。 */
    public int drain() {
        return logic.runAll();
    }

    /** 跑一轮 reaper 并处理它当场完成的 Redis 结局（挂起的脚本要测试自己完成后再 {@link #drain()}）。 */
    public void reap() {
        battle.reap();
        drain();
    }

    /** 时钟前进（Redis 的 TTL 跟着走）。 */
    public void advance(long millis) {
        clock.advanceMillis(millis);
    }

    /** 缺省的战斗期限：现在 + {@value #BATTLE_MILLIS} ms。 */
    public long deadline() {
        return clock.epochMillis() + BATTLE_MILLIS;
    }

    /** 缺省的备战期限：现在 + {@value #PREPARE_MILLIS} ms。 */
    public long prepareDeadline() {
        return clock.epochMillis() + PREPARE_MILLIS;
    }

    // ================================================================== 玩家进场

    /**
     * 新号（等级 1、epoch 1、没有玩法数据）进 {@link #scene1}，并把进场恢复读处理完（{@code recovery = READY}），
     * 最后清掉出站记录与已回复的 Redis 调用记录——返回的是一名「干净在线」的玩家。{@code ENTER_READ} 被挂起 / 注入了失败时恢复不会就绪
     * （PENDING / RETRY），挂起的那次调用仍留在 {@code locks} 的记录里。
     */
    public ScenePlayer enter(int sessionId, long playerId) {
        return enter(sessionId, playerId, 1, scene1, PlayerState.getDefaultInstance());
    }

    /** 带存档进场（账本、货币等放在 {@code state} 里；库里这份就是落库快照，其中的账本条目天然 durable），其余同 {@link #enter(int, long)}。 */
    public ScenePlayer enter(int sessionId, long playerId, PlayerState state) {
        return enter(sessionId, playerId, 1, scene1, state);
    }

    public ScenePlayer enter(int sessionId, long playerId, long epoch, Scene scene, PlayerState state) {
        ScenePlayer player = load(sessionId, playerId, epoch, scene, state);
        drain();
        sink.clear();
        locks.clearCalls();
        if (follows != null) {
            follows.clear();
        }
        return player;
    }

    /**
     * 进场但<b>不</b>驱动逻辑线程、不清记录：加载已完成、玩家已在场景里，进场恢复读已经发出（自动模式下已在假 Redis 上执行，回调在队列里；
     * {@code ENTER_READ} 被挂起时还没执行）。用来测进场恢复本身与「恢复读在途」期间的行为。先写库里那一行再进场。
     */
    public ScenePlayer load(int sessionId, long playerId, long epoch, Scene scene, PlayerState state) {
        repo.put(new PlayerData(playerId, epoch, 3, 1, "look-" + playerId, 1, scene.configId(), new Vec3(5, 5, 0), state,
                "玩家" + playerId));
        return reenter(sessionId, playerId, epoch, scene);
    }

    /** 用库里现有的那一行再进一次场（重连 / 顶号 / 同 epoch 重复进场；不驱动逻辑线程、不清记录）。 */
    public ScenePlayer reenter(int sessionId, long playerId, long epoch, Scene scene) {
        world.onPlayerEnter(LINK, PlayerEnter.newBuilder().setSessionId(sessionId).setPlayerId(playerId)
                .setSceneId(scene.sceneId()).setOwnerEpoch(epoch).build());
        repo.completeAll();
        ScenePlayer player = world.playerById(playerId);
        assertThat(player).as("玩家 %s 应已进场", playerId).isNotNull();
        return player;
    }

    /** 把挂起的在线存盘全部按同一个结局完成（SAVED → 落库快照更新、触发快路径销账），并处理随之完成的 Redis 结局；返回完成了几笔。 */
    public int completeSaves(ProgressResult result) {
        int n = 0;
        while (repo.pendingProgress() > 0) {
            repo.takeProgress().complete(result);
            n++;
        }
        drain();
        return n;
    }

    // ================================================================== 战斗入口（都不自动 drain，除非写明）

    public PrepareBattleRequest prepareRequest(long playerId, long battleId) {
        return prepareRequest(playerId, battleId, deadline(), prepareDeadline());
    }

    public PrepareBattleRequest prepareRequest(long playerId, long battleId, long deadlineMs, long prepareDeadlineMs) {
        return PrepareBattleRequest.newBuilder().setPlayerId(playerId).setBattleId(battleId).setBattleNodeId(BATTLE_NODE)
                .setDeadlineMs(deadlineMs).setPrepareDeadlineMs(prepareDeadlineMs).build();
    }

    /** 发备战（缺省期限）。写锁在自动模式下已经在假 Redis 上执行，但回调还在逻辑队列里：{@link #drain()} 之后应答才完成。 */
    public CompletableFuture<PrepareBattleResponse> prepare(long playerId, long battleId) {
        return battle.prepare(prepareRequest(playerId, battleId));
    }

    /** 备战并处理完写锁结局，断言成功（冻结 PREPARING、锁已写）；返回应答。 */
    public PrepareBattleResponse prepared(long playerId, long battleId) {
        CompletableFuture<PrepareBattleResponse> reply = prepare(playerId, battleId);
        drain();
        assertThat(reply).isCompleted();
        PrepareBattleResponse response = reply.join();
        assertThat(tipOf(response)).as("备战应成功").isZero();
        return response;
    }

    /** 备战成功并确认开战（冻结 FIGHTING、锁已标 F 并续到正式期限）。在本实例备战的冻结不推 144。 */
    public void fighting(long playerId, long battleId) {
        long deadline = deadline();
        battle.prepare(prepareRequest(playerId, battleId, deadline, prepareDeadline()));
        drain();
        confirm(playerId, battleId, deadline);
        drain();
        while (repo.pendingProgress() > 0) {
            repo.takeProgress().complete(ProgressResult.SAVED);
        }
        ScenePlayer player = world.playerById(playerId);
        assertThat(player.battle().freeze()).isNotNull();
        assertThat(player.battle().freeze().phase()).isEqualTo(BattleFreeze.Phase.FIGHTING);
    }

    /** 开局确认（不 drain）。 */
    public void confirm(long playerId, long battleId, long deadlineMs) {
        battle.confirm(BattleConfirmedEvent.newBuilder().setPlayerId(playerId).setBattleId(battleId).setDeadlineMs(deadlineMs)
                .build());
    }

    /** 取消备战（不 drain）。 */
    public CompletableFuture<Void> cancel(long playerId, long battleId) {
        return battle.cancel(CancelBattlePrepareRequest.newBuilder().setPlayerId(playerId).setBattleId(battleId).build());
    }

    /** 结算投递（信封 player_id 取结算里的；不 drain）。 */
    public CompletableFuture<SceneBattleReply> deliver(BattleSettlementData settlement) {
        return battle.deliver(settlement.getPlayerId(), settlement);
    }

    /**
     * 一份最朴素的结算：胜利、金币 {@code gold}、气血 / 法力给一个很大的值（应用时夹到上限 = 满血满蓝，不改 vitals）。
     * 要掉落、消耗、宝宝、击杀的在返回的 builder 上接着加。
     */
    public static BattleSettlementData.Builder settlement(long playerId, long battleId, long gold) {
        return BattleSettlementData.newBuilder().setPlayerId(playerId).setBattleId(battleId)
                .setOutcome(eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN).setHealth(Long.MAX_VALUE).setMana(Long.MAX_VALUE).setGoldGain(gold);
    }

    /** battle 把这份结算落库（写进假 Redis 的待结算记录；已销账的局回 -1、不写）。 */
    public long store(BattleSettlementData settlement) {
        return locks.storeSettlement(settlement);
    }

    // ================================================================== 读结果：推送、指标、资产

    /** 这名玩家的会话按顺序收到的全部下行的消息号。 */
    public List<Integer> messageIds(ScenePlayer player) {
        return sink.messageIdsTo(player.session().linkId(), player.session().sessionId());
    }

    /** 这名玩家收到的 144 重连提示里的 battle_id，按顺序。 */
    public List<Long> reconnectHints(ScenePlayer player) {
        List<Long> out = new ArrayList<>();
        for (MessageContent m : pushes(player, reconnectHintId)) {
            out.add(parse(() -> BattleReconnectS2C.parseFrom(m.getSerializedMessage()).getBattleId()));
        }
        return out;
    }

    /** 这名玩家收到的 150 战斗结束，按顺序。 */
    public List<BattleEndS2C> battleEnds(ScenePlayer player) {
        List<BattleEndS2C> out = new ArrayList<>();
        for (MessageContent m : pushes(player, battleEndId)) {
            out.add(parse(() -> BattleEndS2C.parseFrom(m.getSerializedMessage())));
        }
        return out;
    }

    /** 这名玩家收到的 23 推送的 tip 序列。 */
    public List<Integer> pushedTips(ScenePlayer player) {
        List<Integer> out = new ArrayList<>();
        for (MessageContent m : pushes(player, TIP)) {
            out.add(parse(() -> TipInfoMessage.parseFrom(m.getSerializedMessage()).getId()));
        }
        return out;
    }

    /** 这名玩家收到的某个消息号的全部下行，按顺序。 */
    public List<MessageContent> pushes(ScenePlayer player, int messageId) {
        return sink.to(player.session().linkId(), player.session().sessionId()).stream()
                .filter(m -> m.getMessageId() == messageId).toList();
    }

    /**
     * 取一个<b>此刻应当已经有结局</b>的应答（异常完成的照常抛出）。不要对可能还没完成的 future 直接 {@code join()}：主代码回归把某条同步分支变成了
     * 「等 Redis」时，{@code join()} 会把整个测试进程挂死（{@code CompletableFuture.join} 不响应中断），而不是判这条用例失败。
     */
    public static <T> T done(CompletableFuture<T> future) {
        assertThat(future).as("应答此刻应当已经有结局（没有 = 还在等某个没被驱动的异步结果）").isDone();
        return future.join();
    }

    /** 备战应答的拒绝码；成功（不带 error_message）为 0。 */
    public static int tipOf(PrepareBattleResponse response) {
        return response.hasErrorMessage() ? response.getErrorMessage().getId() : 0;
    }

    /**
     * 读一个计数器：{@code count("game.scene.battle.prepares", "result", "ok")}；标签成对给，取值用小写（同导出口径）。
     * 指标名见 {@code SceneBattleMetrics} / {@code SceneMetrics}（点分形式）。
     */
    public double count(String meter, String... tags) {
        Counter counter = meters.find(meter).tags(tags).counter();
        assertThat(counter).as("计数器 %s%s 应已预建", meter, List.of(tags)).isNotNull();
        return counter.count();
    }

    public double prepares(String result) {
        return count("game.scene.battle.prepares", "result", lower(result));
    }

    public double cancels(String result) {
        return count("game.scene.battle.cancels", "result", lower(result));
    }

    public double confirms(String result) {
        return count("game.scene.battle.confirms", "result", lower(result));
    }

    public double rebuilds(String reason, String result) {
        return count("game.scene.battle.rebuilds", "reason", lower(reason), "result", lower(result));
    }

    public double recoveries(String result) {
        return count("game.scene.battle.recovery", "result", lower(result));
    }

    public double settlementsCounted(String path, String result) {
        return count("game.scene.battle.settlements", "path", lower(path), "result", lower(result));
    }

    public double acks(String trigger, String result) {
        return count("game.scene.battle.acks", "trigger", lower(trigger), "result", lower(result));
    }

    public double rescues(String result) {
        return count("game.scene.battle.rescues", "result", lower(result));
    }

    public double hints(String trigger) {
        return count("game.scene.battle.reconnect.hints", "trigger", lower(trigger));
    }

    /** 金币余额。 */
    public long gold(ScenePlayer player) {
        return player.wallet().balance(Wallet.GOLD);
    }

    // ================================================================== 客户端请求与跨节点换图（5.2）

    /** 以这名玩家的会话发一条客户端请求（经真的分发与各闸）；应答 / 推送去 {@link #sink} 里看。返回这次请求的 request_id。 */
    public long request(ScenePlayer player, String service, String method, Message body) {
        return request(player, Contracts.REGISTRY.requireId(service, method), body);
    }

    public long request(ScenePlayer player, int messageId, Message body) {
        long requestId = ++requestIds;
        handler.onClientForward(player.session().linkId(), ClientForward.newBuilder()
                .setSessionId(player.session().sessionId())
                .setPlayerId(player.playerId())
                .setMessageId(messageId)
                .setBody(body.toByteString())
                .setRequestId(requestId)
                .build());
        return requestId;
    }

    /** 63：指定场景号（本节点的就同步换，别的节点的进 RESOLVING）。 */
    public long enterScene(ScenePlayer player, long sceneId, int configId) {
        return request(player, Contracts.IDS.enterScene(), EnterSceneC2SRequest.newBuilder()
                .setSceneInfo(SceneInfoComp.newBuilder().setSceneConfigId(configId).setSceneId(sceneId)).build());
    }

    /** 让玩家进 RESOLVING（63 指向别的节点上的场景；槽在 4 s 兜底超时 + 1 s 后过期），返回挂起的选目标请求。 */
    public FakeSwitchTargets.PendingSelect resolveRemote(ScenePlayer player) {
        enterScene(player, REMOTE_SCENE, 0);
        assertThat(player.switchPhase()).isEqualTo(SwitchPhase.RESOLVING);
        return targets.take();
    }

    /** 让玩家进 FREEZING（选目标回「别的节点」），返回挂起的交出。 */
    public PendingHandOff freezeForHandOff(ScenePlayer player) {
        resolveRemote(player).chosen(TARGET_NODE, REMOTE_SCENE, 2);
        assertThat(player.frozen()).isTrue();
        return repo.takeHandOff();
    }

    // ================================================================== 包内运行态的访问器（给别的包的测试）

    public static BattleFreeze freeze(ScenePlayer player) {
        return player.battle().freeze();
    }

    public static boolean lockPending(BattleFreeze freeze) {
        return freeze.lockPending();
    }

    public static boolean cancelRequested(BattleFreeze freeze) {
        return freeze.cancelRequested();
    }

    public static boolean lockExtended(BattleFreeze freeze) {
        return freeze.lockExtended();
    }

    public static boolean rescuing(BattleFreeze freeze) {
        return freeze.rescuing();
    }

    /** 直接摆一个冻结（不写锁；要锁自己用 {@code locks.putLock} 摆）。null = 摘掉。 */
    public static void setFreeze(ScenePlayer player, BattleFreeze freeze) {
        player.battle().setFreeze(freeze);
    }

    public static void setRecovery(ScenePlayer player, PlayerBattle.Recovery recovery) {
        player.battle().setRecovery(recovery);
    }

    /** 本实例是否已为这一局发出过销账（过期读的兜底集合）。 */
    public static boolean writtenOff(ScenePlayer player, long battleId) {
        return player.battle().writtenOff(battleId);
    }

    /** 此刻内存状态里要持久化的玩法数据（world 包内可见入口的转手；断言账本进没进写回内容用。落库快照看 {@code player.persistedState()}）。 */
    public static PlayerState persistentState(ScenePlayer player) {
        return WorldTestAccess.persistentState(player);
    }

    private static String lower(String value) {
        return value.toLowerCase(Locale.ROOT);
    }

    private interface Parse<T> {
        T get() throws InvalidProtocolBufferException;
    }

    private static <T> T parse(Parse<T> call) {
        try {
            return call.get();
        } catch (InvalidProtocolBufferException e) {
            throw new AssertionError(e);
        }
    }
}
