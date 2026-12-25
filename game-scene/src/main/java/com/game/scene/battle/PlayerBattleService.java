package com.game.scene.battle;

import static com.game.scene.world.SceneMessageIds.push;
import static com.game.scene.world.SceneMessageIds.tip;

import com.game.api.proto.SceneBattleReply;
import com.game.api.proto.SceneBattleStatus;
import com.game.api.proto.SettlementDisposition;
import com.game.discovery.battle.BattleRedis;
import com.game.discovery.battle.BattleRedis.EnterRead;
import com.game.proto.BattleConfirmedEvent;
import com.game.proto.BattleEndS2C;
import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.BattleReconnectS2C;
import com.game.proto.BattleRouting;
import com.game.proto.BattleSettlementData;
import com.game.api.battle.LegacyBattleSettlementCodec;
import com.game.proto.CancelBattlePrepareRequest;
import com.game.proto.CaptureGarrisonSnapshotRequest;
import com.game.proto.CaptureGarrisonSnapshotResponse;
import com.game.proto.CheckJianghuDuelEligibilityRequest;
import com.game.proto.CheckJianghuDuelEligibilityResponse;
import com.game.proto.PrepareBattleRequest;
import com.game.proto.PrepareBattleResponse;
import com.game.scene.battle.BattleFreeze.Phase;
import com.game.scene.battle.BattleSettlementService.Outcome;
import com.game.scene.battle.BattleSettlementService.Result;
import com.game.scene.battle.PlayerBattle.Recovery;
import com.game.scene.jianghu.JianghuService;
import com.game.scene.metrics.SceneBattleMetrics;
import com.game.scene.metrics.SceneBattleMetrics.AckResult;
import com.game.scene.metrics.SceneBattleMetrics.AckTrigger;
import com.game.scene.metrics.SceneBattleMetrics.Cancel;
import com.game.scene.metrics.SceneBattleMetrics.Confirm;
import com.game.scene.metrics.SceneBattleMetrics.FreezeEvent;
import com.game.scene.metrics.SceneBattleMetrics.HintTrigger;
import com.game.scene.metrics.SceneBattleMetrics.Prepare;
import com.game.scene.metrics.SceneBattleMetrics.RebuildReason;
import com.game.scene.metrics.SceneBattleMetrics.RebuildResult;
import com.game.scene.metrics.SceneBattleMetrics.Rescue;
import com.game.scene.metrics.SceneBattleMetrics.SettlementPath;
import com.game.scene.metrics.SceneBattleMetrics.SettlementResult;
import com.game.scene.pet.PetService;
import com.game.scene.team.TeamFollow;
import com.game.scene.world.BattleHooks;
import com.game.scene.world.SceneClock;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.SceneWorld;
import com.game.table.CommonErrorTip;
import com.google.protobuf.InvalidProtocolBufferException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * scene 侧回合制战斗冻结与结算的全部流程（scene-battle-spec §7.4–§7.12；基线 {@code player_battle.cpp}）：备战 / 取消 / 确认 / 进场恢复 /
 * reaper / 结算到达 / 销账。冻结状态的唯一改写方（{@link #clearFreeze} 是解冻的唯一入口）。
 *
 * <p><b>线程</b>：全部方法只在场景逻辑线程上调用；Redis 脚本一律异步，结果经 {@code logic} 投递回逻辑线程后先核对
 * 「{@code world.playerById(pid) == player}，且冻结对象没变」再动状态（比基线 {@code GuidForLog} 更强，与 5.2 的 {@code switching() == sw} 同一纪律）。
 * 次序不靠连接 FIFO（§1.8）：要么同一段 Lua，要么 future 链。<b>两条各自发出的脚本，Redis 上谁先执行、回调谁先回到逻辑线程都没有保证</b>，
 * 所以读到的快照可能早于本实例已经完成的销账——由 {@link PlayerBattle} 的恢复代际与已销账集合兜住（审计 FRZ-1）：
 * 进场恢复只认最新一代的读；凡是本实例已发出过销账的局，不管哪条读把它带回来，一律按「已应用」处理，不再应用、不再按锁重建（{@link #applyAndFinish}）。
 *
 * <p><b>回调不许把状态卡住</b>（审计 FRZ-2 / STL-8）：回调里的意外异常、或逻辑线程拒绝投递，都不得让进场恢复停在 PENDING（置 RETRY、
 * 计 {@code recovery{error}}，由 reaper 重跑），也不得让应答 future 永不完成（备战 / 结算的应答异常完成 = 结局未知，调用方按传输失败处理；
 * 取消 / 解冻的应答正常完成——效果在应答前已经生效）。
 *
 * <p><b>与 5.2 互斥</b>（§7.13）：备战拒绝在途的换图（{@link SceneWorld#switchInFlight}，过期的 RESOLVING 槽就地作废）；挂冻结的路径（迟到确认、进场恢复）
 * 先看 FREEZING；结算在 FREEZING 时回 DEFERRED。
 */
public final class PlayerBattleService implements BattleHooks {

    private static final Logger log = LoggerFactory.getLogger(PlayerBattleService.class);

    static final int OK = 0;
    static final int SERVICE_UNAVAILABLE = CommonErrorTip.common_error.kServiceUnavailable_VALUE;
    static final int ENTITY_NULL = CommonErrorTip.common_error.kEntityIsNull_VALUE;
    static final int INVALID_PARAMETER = CommonErrorTip.common_error.kInvalidParameter_VALUE;
    static final int FEATURE_UNAVAILABLE = CommonErrorTip.common_error.kFeatureUnavailable_VALUE;

    /**
     * 备战请求里的期限（{@code deadline_ms} / {@code prepare_deadline_ms}）最多比现在晚这么久：7 天，取待结算记录的保留期
     * （{@link BattleRedis#SETTLEMENT_TTL_SEC}）——一局的期限晚于它自己结算记录的保留期没有意义。超出即按参数非法拒绝（1005）。
     *
     * <p>为什么要有上界：{@code PREPARE_LOCK} 先 HSET 后 EXPIRE，期限是天文数字时算出的 TTL 超出 Redis 的上限，EXPIRE 报错、脚本中止，
     * 已执行的 HSET 不回滚——留下一把<b>没有 TTL</b> 的锁（之后这名玩家每次备战都「被占」，直到人工删键）；内存里的冻结也会以一个永远到不了的期限挂着。
     * 正常对局远小于它：战斗期限 = 集合起点 + 300 s，备战期限 = 集合起点 + 42 ~ 96 s（scene-battle-spec §1 的常量表）；
     * 7 天对应的锁 TTL 是 604 860 s，EXPIRE 不会报错。期限按无符号比较（契约是 uint64）：≥ 2^63 的垃圾值同样超界。只设上界——
     * 已经过去的期限照旧放行（锁 TTL 取下限 60 s，冻结由下一轮 reaper 摘掉）。
     */
    static final long MAX_DEADLINE_AHEAD_MS = BattleRedis.SETTLEMENT_TTL_SEC * 1000;

    /**
     * 三段删锁脚本（{@code deletePreparingIfMatch} / {@code CANCEL_OFFLINE} / {@code DELETE_IF_MATCH}）共同的「这一次把锁删掉了」的返回值
     * （前两段即 {@link BattleRedis#PREPARING_DELETE_DONE}）。
     */
    private static final long LOCK_DELETED = BattleRedis.PREPARING_DELETE_DONE;

    /** 解冻时对锁的处置（§7.4）。 */
    enum LockAction {
        /**
         * 只删备战锁（{@code b == X 且 s ≠ F} 才删，{@link BattleLocks#deletePreparingIfMatch}）：取消备战、备战失败这些「只该删 P 锁」的路径。
         * 删除被 Redisson 排到确认之后时锁已标 F、迟到确认可能已重建 FIGHTING 冻结——这把锁不能再删（审计 FRZ-7）。删完再补一次组队跟随
         * （实例已换时见 {@link #DELETE_IF_MATCH}）；删除在途期间现任实例（多半是同 epoch 重进的新实例）按这把锁重建出来的备战冻结也在这时摘掉。
         */
        DELETE_PREPARING,
        /**
         * 条件删锁、不看 s（reaper 判废专用）：删完（回到逻辑线程）再补一次组队跟随。解冻的实例还在就补给它（不看删没删到）；
         * 实例已换时，锁确实是这一次删掉的（返回 1）才补给现任实例。
         */
        DELETE_IF_MATCH,
        /** 锁留着（reaper 备战到期、结算应用后由 ACK 放锁）；立即补跟随（跟随链读到锁会放弃）。 */
        KEEP_LOCK
    }

    /** 快照路由的来源：会话、gate 节点与实例（链路登记表）、scene 节点 / 实例 / zone。会话链路不在时为 null。 */
    @FunctionalInterface
    public interface Routing {
        BattleRouting of(ScenePlayer player);
    }

    /** 一局的 SQL 终局（判定表同基线 {@code battle_freeze_hold_rules.h}）。没问到不在此列：查询以异常完成或给 null。 */
    public enum BattleTerminalVerdict {
        /** 还没有终局决定，但有可裁决的原件：COMPLETE 仍可能先落库。 */
        PENDING,
        /** 已 COMPLETE：个人结算迟早投到。 */
        COMPLETE,
        /** 已 ABORT：不会再有结算。 */
        ABORTED,
        /** 没有终局决定，也没有可裁决的原件：永远不会有结算。 */
        NOT_FOUND;

        /** 不会再有结算：可以解冻、放掉道具预留、退还预扣的银两。 */
        boolean noSettlementWillCome() {
            return this == ABORTED || this == NOT_FOUND;
        }
    }

    /** 向 match 只读查一局的 SQL 终局；异步返回，单次期限 {@link #TERMINAL_QUERY_TIMEOUT}。 */
    @FunctionalInterface
    public interface BattleTerminalReviewer {
        CompletableFuture<BattleTerminalVerdict> queryTerminalVerdict(long battleId);
    }

    /** 查 SQL 终局的单次调用期限（基线 {@code kTerminalQueryDeadlineMs}）。 */
    public static final Duration TERMINAL_QUERY_TIMEOUT = Duration.ofSeconds(6);
    /** 查询在途超过一拍加一次调用期限还没回就当作丢了：丢一次回调不能把玩家一直冻在这一局。 */
    private static final long TERMINAL_QUERY_LOST_AFTER_NANOS = BattleRedis.REAPER_INTERVAL.plus(TERMINAL_QUERY_TIMEOUT).toNanos();
    /** 预留 / 待退银两超期未收尾的 ERROR 间隔。 */
    private static final long OVERDUE_LOG_EVERY_MS = Duration.ofMinutes(10).toMillis();

    private record TerminalQueryKey(long playerId, long battleId) {
    }

    /** @param sentAtNanos 单调钟，只用来判这次查询是不是丢了 */
    private record TerminalQueryInFlight(long queryId, long sentAtNanos) {
    }

    private final BattleLocks locks;
    private final BattleSettlementService settlements;
    private final SceneBattleTables tables;
    private final PetService pets;
    private final Routing routing;
    private final TeamFollow teamFollow;
    private final SceneBattleMetrics metrics;
    private final SceneClock clock;
    private final Executor logic;
    private final int reconnectHintId;
    private final int battleEndId;
    /** 装配时绑定一次（世界由同一个组合根建，钩子先于世界存在）。 */
    private SceneWorld world;
    private com.game.scene.trial.TrialJournalService trialJournalService;
    private com.game.scene.festivalbeast.FestivalBeastService festivalBeastService;
    private com.game.scene.season.SeasonService seasonService;
    private JianghuService jianghuService;
    private BattleTerminalReviewer terminalReviewer;
    /** 在途的终局查询：同一名玩家的同一局至多一条，冻结到期与预留 / 待退银两复核共用。 */
    private final Map<TerminalQueryKey, TerminalQueryInFlight> terminalQueries = new HashMap<>();
    private long terminalQuerySeq;
    private com.game.scene.attribute.AttributeService attributeService;
    private int notifyAttributePanelChanged;
    private int notifyPetListChanged;
    private java.util.function.BiConsumer<ScenePlayer,RuntimeException> inboxFailure;
    /** 仅通知缓存，不参与授权/去重；永久依据仍为Inbox SQL原收据和存档域水位。 */
    private final Map<ScenePlayer,BattleSettlementData> inboxNotifications=new java.util.WeakHashMap<>();

    public PlayerBattleService withTrialJournalService(com.game.scene.trial.TrialJournalService service) {
        this.trialJournalService = service;
        return this;
    }

    public PlayerBattleService withFestivalBeastService(com.game.scene.festivalbeast.FestivalBeastService service) {
        this.festivalBeastService = service;
        return this;
    }

    public PlayerBattleService withSeasonService(com.game.scene.season.SeasonService service) {
        this.seasonService = service;
        return this;
    }

    public PlayerBattleService withJianghuService(JianghuService service) {
        this.jianghuService = service;
        return this;
    }

    public PlayerBattleService withBattleTerminalReviewer(BattleTerminalReviewer reviewer) {
        this.terminalReviewer = reviewer;
        return this;
    }

    public PlayerBattleService withProgressionPush(com.game.scene.attribute.AttributeService attributeService,
                                                   int notifyAttributePanelChanged,
                                                   int notifyPetListChanged) {
        this.attributeService = attributeService;
        this.notifyAttributePanelChanged = notifyAttributePanelChanged;
        this.notifyPetListChanged = notifyPetListChanged;
        return this;
    }

    public PlayerBattleService withInboxFailureHandler(java.util.function.BiConsumer<ScenePlayer,RuntimeException> failure) {
        this.inboxFailure=Objects.requireNonNull(failure);return this;
    }

    public BattleSettlementService.Result applyInbox(ScenePlayer player,BattleSettlementData settlement) {
        if(world==null||inboxFailure==null||world.playerById(player.playerId())!=player)
            return new Result(Outcome.DEFERRED,SettlementResult.DEFERRED_FROZEN);
        try{
            var result=settlements.applyInbox(world,player,settlement);
            if(result.outcome()==Outcome.APPLIED)inboxNotifications.put(player,settlement);
            return result;
        }catch(RuntimeException failure){
            // 禁止正常离场保存部分效果；在同逻辑任务内废黜该实例，从SQL原快照重载后重投。
            inboxFailure.accept(player,failure);
            return new Result(Outcome.DEFERRED,SettlementResult.DEFERRED_LEDGER);
        }
    }

    /**
     * @param logic           投递回场景逻辑线程（停服后可能拒绝，拒绝时丢弃这次结果）
     * @param reconnectHintId 144 {@code BattleClientPlayer.NotifyBattleReconnect}
     * @param battleEndId     150 {@code BattleClientPlayer.NotifyBattleEnd}
     */
    public PlayerBattleService(BattleLocks locks, BattleSettlementService settlements, SceneBattleTables tables, PetService pets,
                               Routing routing, TeamFollow teamFollow, SceneBattleMetrics metrics, SceneClock clock, Executor logic,
                               int reconnectHintId, int battleEndId) {
        this.locks = Objects.requireNonNull(locks, "locks");
        this.settlements = Objects.requireNonNull(settlements, "settlements");
        this.tables = Objects.requireNonNull(tables, "tables");
        this.pets = Objects.requireNonNull(pets, "pets");
        this.routing = Objects.requireNonNull(routing, "routing");
        this.teamFollow = Objects.requireNonNull(teamFollow, "teamFollow");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logic = Objects.requireNonNull(logic, "logic");
        this.reconnectHintId = reconnectHintId;
        this.battleEndId = battleEndId;
    }

    /** 绑定世界（装配时一次；世界的钩子就是本对象）。 */
    public void attach(SceneWorld world) {
        if (this.world != null && this.world != world) {
            throw new IllegalStateException("PlayerBattleService 已绑定了另一个世界");
        }
        this.world = Objects.requireNonNull(world, "world");
    }

    // ================================================================== 备战（§7.5）

    /** 备战（逻辑线程）；应答在写锁结局回来后完成（仍在逻辑线程上）。 */
    public CompletableFuture<PrepareBattleResponse> prepare(PrepareBattleRequest request) {
        long playerId = request.getPlayerId();
        long battleId = request.getBattleId();
        long deadline = request.getDeadlineMs();
        long prepareDeadline = request.getPrepareDeadlineMs() != 0 ? request.getPrepareDeadlineMs() : deadline;
        if (playerId == 0 || battleId == 0 || deadline == 0 || Long.compareUnsigned(prepareDeadline,clock.epochMillis())<=0) {
            return prepareRejected(INVALID_PARAMETER, Prepare.INVALID);
        }
        long latest = clock.epochMillis() + MAX_DEADLINE_AHEAD_MS;
        if (Long.compareUnsigned(deadline, latest) > 0 || Long.compareUnsigned(request.getPrepareDeadlineMs(), latest) > 0) {
            // 与上面同码同序（参数非法，先于一切玩家状态判断；零冻结、零 Redis 调用）：期限离谱到 EXPIRE 会报错（见 MAX_DEADLINE_AHEAD_MS）
            log.warn("备战被拒：期限比现在晚了超过 {} ms，按参数非法 player={} battle_id={} deadline={} prepare_deadline={}",
                    MAX_DEADLINE_AHEAD_MS, Long.toUnsignedString(playerId), Long.toUnsignedString(battleId),
                    Long.toUnsignedString(deadline), Long.toUnsignedString(request.getPrepareDeadlineMs()));
            return prepareRejected(INVALID_PARAMETER, Prepare.INVALID);
        }
        ScenePlayer player = world.playerById(playerId);
        if (player == null) {
            return prepareRejected(ENTITY_NULL, Prepare.NOT_HERE);
        }
        int leavingTip = leavingTip(player);
        if (leavingTip != OK) {
            log.warn("battle prepare rejected: player is leaving this node player={} battle_id={} tip={}", Long.toUnsignedString(playerId),
                    Long.toUnsignedString(battleId), leavingTip);
            return prepareRejected(leavingTip, Prepare.NOT_HERE);
        }
        if (world.switchInFlight(player)) {
            // FREEZING 对应基线 PlayerFrozenComp；RESOLVING 是 D4（与 5.2 互斥）。经世界的「在途」判定而不是直接看 switchPhase：
            // 过了期限的 RESOLVING 槽（结果回调丢了）在这里就地作废，不会一直把备战挡成 1006（D4 只允许 ≤ 4 s 的竞态，审计 GAT-14）
            return prepareRejected(FEATURE_UNAVAILABLE, Prepare.SWITCHING);
        }
        if (player.inBattle()) {
            return prepareRejected(FEATURE_UNAVAILABLE, Prepare.IN_BATTLE);
        }
        if (!readyForNextBattle(player, battleId)) {
            return prepareRejected(FEATURE_UNAVAILABLE, Prepare.NOT_READY);
        }
        boolean useFreePreset = request.hasRankedContext() && request.getRankedContext().getUseFreePreset();
        boolean isFormalRanked = request.hasRankedContext() && request.getRankedContext().getSeasonId() != 0;
        var dungeonRow = request.getBattleConfigId() != 0 ? tables.dungeon(request.getBattleConfigId()) : null;
        // 野外灵宠栖息地场景权威校验（world-map-play-v2 §10，与 C++ PlayerBattleSystem::PrepareBattle 同口径）：
        // 允许捕宠且绑定了野外地图（scene_id > 1）的栖息地副本，必须身处对应野外地图才能备战，防原地跨图遇敌。
        if (dungeonRow != null && dungeonRow.getAllowPetCapture() == 1 && dungeonRow.getSceneId() > 1) {
            int currentSceneConfigId = player.scene() != null ? player.scene().configId() : 0;
            if (currentSceneConfigId != dungeonRow.getSceneId()) {
                log.warn("备战被拒：野外灵宠栖息地场景不匹配 player={} battle_id={} battle_config_id={} required_scene={} current_scene={}",
                        Long.toUnsignedString(playerId), Long.toUnsignedString(battleId),
                        Integer.toUnsignedString(request.getBattleConfigId()),
                        Integer.toUnsignedString(dungeonRow.getSceneId()),
                        Integer.toUnsignedString(currentSceneConfigId));
                return prepareRejected(FEATURE_UNAVAILABLE, Prepare.INVALID);
            }
            // 灵潮珍兽潮专属副本（ID 210..219）：除身处对应野外图外，还必须处于该图灵潮激活窗口。
            int dungeonId = dungeonRow.getId();
            if (dungeonId >= 210 && dungeonId <= 219
                    && !isWorldTideActiveOnScene(clock.epochMillis() / 1000L, dungeonRow.getSceneId())) {
                log.warn("备战被拒：野外灵潮珍兽潮未激活 player={} battle_id={} battle_config_id={} required_scene={}",
                        Long.toUnsignedString(playerId), Long.toUnsignedString(battleId),
                        Integer.toUnsignedString(request.getBattleConfigId()),
                        Integer.toUnsignedString(dungeonRow.getSceneId()));
                return prepareRejected(FEATURE_UNAVAILABLE, Prepare.INVALID);
            }
        }
        int bossTrialKind = dungeonRow != null ? dungeonRow.getBossTrialKind() : 0;
        boolean isBossTrial = com.game.battle.engine.BattleConstants.isBossTrialKind(bossTrialKind);
        boolean isNpcIsolatedEncounter = com.game.battle.engine.BattleConstants.isNpcIsolatedEncounterKind(bossTrialKind);
        if (isNpcIsolatedEncounter && dungeonRow != null) {
            if (dungeonRow.getSceneId() != 0
                    && request.getBattleConfigId() != com.game.battle.engine.TacticalPuzzleRules.WORKSHOP_DUNGEON_ID) {
                int currentSceneConfigId = player.scene() != null ? player.scene().configId() : 0;
                if (currentSceneConfigId != dungeonRow.getSceneId()) {
                    log.warn("备战被拒：归元城NPC玩法场景不匹配 player={} battle_id={} battle_config_id={} required_scene={} current_scene={}",
                            Long.toUnsignedString(playerId), Long.toUnsignedString(battleId),
                            Integer.toUnsignedString(request.getBattleConfigId()),
                            Integer.toUnsignedString(dungeonRow.getSceneId()),
                            Integer.toUnsignedString(currentSceneConfigId));
                    return prepareRejected(FEATURE_UNAVAILABLE, Prepare.INVALID);
                }
            }
            if (com.game.battle.engine.BattleConstants.isPracticeDummyKind(bossTrialKind) && useFreePreset) {
                log.warn("备战被拒：演武试招木桩禁止挂载免费预设 player={} battle_id={} battle_config_id={}",
                        Long.toUnsignedString(playerId), Long.toUnsignedString(battleId),
                        Integer.toUnsignedString(request.getBattleConfigId()));
                return prepareRejected(FEATURE_UNAVAILABLE, Prepare.INVALID);
            }
        }
        // 卷四·三境明雷野外首领试炼（boss_trial_kind 12..14）：玩家必须身处对应野外图（观海长堤9000 / 瀑布镇34 / 古庙庭院30），防原地跨图偷开。
        if (com.game.battle.engine.BattleConstants.isWildBossTrialKind(bossTrialKind)
                && dungeonRow != null && dungeonRow.getSceneId() > 1) {
            int currentSceneConfigId = player.scene() != null ? player.scene().configId() : 0;
            if (currentSceneConfigId != dungeonRow.getSceneId()) {
                log.warn("备战被拒：卷四三境明雷野外首领场景不匹配 player={} battle_id={} battle_config_id={} required_scene={} current_scene={}",
                        Long.toUnsignedString(playerId), Long.toUnsignedString(battleId),
                        Integer.toUnsignedString(request.getBattleConfigId()),
                        Integer.toUnsignedString(dungeonRow.getSceneId()),
                        Integer.toUnsignedString(currentSceneConfigId));
                return prepareRejected(FEATURE_UNAVAILABLE, Prepare.INVALID);
            }
        }
        boolean isFestivalBeast = request.hasActivityContext()
                && request.getActivityContext().getKind() == com.game.proto.eBattleActivityKind.BATTLE_ACTIVITY_KIND_FESTIVAL_BEAST
                && request.getActivityContext().hasFestivalBeast();
        // 五行幻境：仅允许单人打怪局、非瑞兽，并按存档里在途的这一轮核对关卡与副本。
        boolean isWuxingTower = request.getIsWuxingTower();
        com.game.proto.WuxingTowerBattleContext towerContext = null;
        if (isWuxingTower) {
            if (request.getMatchMode() != com.game.battle.engine.BattleConstants.MATCH_MODE_PVE_SOLO
                    || isFestivalBeast || seasonService == null) {
                return prepareRejected(INVALID_PARAMETER, Prepare.INVALID);
            }
            com.game.proto.WuxingTowerBattleContext.Builder towerBuilder = com.game.proto.WuxingTowerBattleContext.newBuilder();
            int towerTip = seasonService.prepareWuxingTowerContext(player, request.getBattleConfigId(), towerBuilder);
            if (towerTip != OK) {
                log.warn("备战被拒：五行幻境轮次或层数副本校验未通过 player={} battle_id={} battle_config_id={} tip={}",
                        Long.toUnsignedString(playerId), Long.toUnsignedString(battleId),
                        Integer.toUnsignedString(request.getBattleConfigId()), towerTip);
                return prepareRejected(towerTip, Prepare.INVALID);
            }
            towerContext = towerBuilder.build();
        }
        // 瑞兽迎春准入硬隔离：瑞兽副本必须带合法的瑞兽上下文，带了上下文的也必须是瑞兽副本，防普通开局入口绕过。
        if ((bossTrialKind == com.game.scene.festivalbeast.FestivalBeastRules.BOSS_TRIAL_KIND_FESTIVAL_BEAST) != isFestivalBeast) {
            log.warn("battle prepare rejected: festival beast context mismatch player={} battle_id={} battle_config_id={}",
                    Long.toUnsignedString(playerId), Long.toUnsignedString(battleId),
                    Integer.toUnsignedString(request.getBattleConfigId()));
            return prepareRejected(FEATURE_UNAVAILABLE, Prepare.INVALID);
        }
        if (isFestivalBeast) {
            if (festivalBeastService == null) {
                return prepareRejected(SERVICE_UNAVAILABLE, Prepare.INVALID);
            }
            int petTip = festivalBeastService.verifyPrepareBattlePet(
                    world, player, request.getActivityContext().getFestivalBeast());
            if (petTip != 0) {
                log.warn("备战被拒：瑞兽迎春锁定出战宝宝复核失败 player={} battle_id={} tip={}",
                        Long.toUnsignedString(playerId), Long.toUnsignedString(battleId), petTip);
                return prepareRejected(petTip, Prepare.INVALID);
            }
        }
        // 困难首领试炼准入硬校验（core-gameplay-loop.md §1）：任意普通首领首通后持久解锁，组队困难全员各校一次。
        boolean hardUnlocked = trialJournalService != null
                ? trialJournalService.hasClearedAnyNormalBossTrial(player)
                : player.trialJournal().normalBossTrialCleared();
        if (isBossTrial && dungeonRow.getDifficulty() >= 2 && !hardUnlocked) {
            log.warn("备战被拒：困难首领试炼尚未通关任意普通首领试炼 player={} battle_id={} battle_config_id={}",
                    Long.toUnsignedString(playerId), Long.toUnsignedString(battleId),
                    Integer.toUnsignedString(request.getBattleConfigId()));
            return prepareRejected(FEATURE_UNAVAILABLE, Prepare.INVALID);
        }
        // 免费预设娱乐场、正式人宠会武、首领试炼、切磋、天墉生死状、帮战、瑞兽迎春、五行幻境与归元城演武/残局/奇谈均以局内满血蓝无耗材快照入场，不受场外残血或 0 血阻断。
        boolean isGuildWar = com.game.battle.engine.BattleConstants.isGuildWarMatchMode(request.getMatchMode());
        boolean isJianghuDuel = request.getMatchMode() == com.game.battle.engine.BattleConstants.MATCH_MODE_JIANGHU_DUEL;
        boolean isolateBattleTempState = useFreePreset || isFormalRanked || isGuildWar || isJianghuDuel
                || BattleSettlementService.leavesFieldVitalsAlone(request.getMatchMode(), bossTrialKind)
                || isFestivalBeast || isNpcIsolatedEncounter || isWuxingTower;
        if (!isolateBattleTempState && player.attributes().health() == 0) {
            return prepareRejected(FEATURE_UNAVAILABLE, Prepare.DEAD);
        }
        boolean offlineHosted = player.offlineHosted(clock.epochMillis());
        if (player.session() == null && !offlineHosted) {
            // 普通断线保留（未确认挂机月卡托管）：没有活客户端 = 他自己不在，回业务码（主仓 turn-based-battle-server.md §23.5）
            log.warn("battle prepare rejected: no live client session player={} battle_id={}", Long.toUnsignedString(playerId),
                    Long.toUnsignedString(battleId));
            return prepareRejected(FEATURE_UNAVAILABLE, Prepare.NOT_HERE);
        }
        BattleRouting route = routing.of(player);
        if (route == null || !offlineHosted && route.getGateInstanceId().isEmpty()) {
            // 会话还活着、不知道它在哪个 gate 进程上：本节点一时接不住，回故障码，谁也不怪。离线托管中的人本来就没有大厅连接，
            // gate 路由三项留空照常备战，battle 只对 offline_hosted 的快照放行空路由
            log.error("battle prepare rejected: gate instance of the session is unknown player={} battle_id={}", Long.toUnsignedString(playerId),
                    Long.toUnsignedString(battleId));
            return prepareRejected(SERVICE_UNAVAILABLE, Prepare.NOT_HERE);
        }
        BattlePlayerSnapshot snapshot;
        // 幻境公平试炼：同论剑免费预设一样只用官方 3×3 配装，本人的装备、技能、宝宝数值一概不进这一局
        boolean towerFairPreset = towerContext != null && towerContext.getUseFreePreset();
        if (useFreePreset || towerFairPreset) {
            com.game.proto.RankedMatchContext rankedContext = request.getRankedContext();
            if (towerFairPreset) {
                // 配装是这一轮开局时存进本人存档的那两套，规则版本与指纹就取本地这份
                RankedPresetRules.Tables ranked = tables.ranked();
                if (ranked == null || !ranked.isValid()) {
                    return prepareRejected(CommonErrorTip.common_error.kInvalidTableData_VALUE, Prepare.INVALID);
                }
                rankedContext = com.game.proto.RankedMatchContext.newBuilder()
                        .setUseFreePreset(true)
                        .setTeamSize(1)
                        .setRuleVersion(ranked.rule().getRuleVersion())
                        .setConfigFingerprint(ranked.configFingerprint())
                        .addMembers(com.game.proto.RankedMemberLoadout.newBuilder()
                                .setPlayerId(playerId)
                                .setPresets(seasonService.wuxingRealmFairPresets(player)))
                        .build();
            }
            boolean isSkillClone = request.getMatchMode() == com.game.battle.engine.BattleConstants.MATCH_MODE_SKILL_CLONE
                    || com.game.battle.engine.BattleConstants.isSkillCloneBossTrialKind(bossTrialKind)
                    || request.getRankedContext().getSkillCloneRule() != com.game.proto.SkillCloneRuleKind.SKILL_CLONE_NONE
                    || request.getCustomDuelRules().getSkillCloneRule() != com.game.proto.SkillCloneRuleKind.SKILL_CLONE_NONE;
            // 打怪（首领试炼、五行幻境、战术推演、护卫救援）不按人数限预设；对人局没填每侧人数时按 1 人算
            boolean isPveMatch = request.getMatchMode() == com.game.battle.engine.BattleConstants.MATCH_MODE_PVE_SOLO
                    || request.getMatchMode() == com.game.battle.engine.BattleConstants.MATCH_MODE_PVE_TEAM;
            var rankedSnap = RankedPresetRules.buildCompetitiveSnapshot(
                    player, tables, rankedContext,
                    isPveMatch ? 0 : Math.max(1, rankedContext.getTeamSize()),
                    route, clock.epochMillis() / 1000L,
                    bossTrialKind == com.game.battle.engine.BattleConstants.BOSS_TRIAL_KIND_TACTICAL_PUZZLE || isSkillClone);
            if (rankedSnap.tip() != OK) {
                return prepareRejected(rankedSnap.tip(), Prepare.INVALID);
            }
            int formationId = isSkillClone ? 0 : (seasonService != null
                    ? seasonService.equippedFormationId(player)
                    : player.season().equippedFormationId());
            BattlePlayerSnapshot.Builder presetSnapshot = rankedSnap.snapshot().toBuilder().setFormationId(formationId);
            if (towerContext != null) {
                presetSnapshot.setTowerContext(towerContext);
            }
            snapshot = presetSnapshot.build();
        } else {
            BattlePlayerSnapshot.Builder snapBuilder = currentSnapshot(player, route, battleId);
            if (towerContext != null) {
                snapBuilder.setTowerContext(towerContext);
            }
            if (isolateBattleTempState) {
                isolateFromFieldState(snapBuilder);
            }
            // 论剑 V3 战前 15 秒明牌变阵：仅正式自养论剑与赛季锦标赛打包备选灵宠（至多 5 只）与当季全部赛季印。
            if (isFormalRanked
                    || request.getMatchMode() == com.game.battle.engine.BattleConstants.MATCH_MODE_SEASON_TOURNAMENT) {
                long activePetId = snapBuilder.getPetsCount() > 0 ? snapBuilder.getPets(0).getPetId() : 0L;
                snapBuilder.addAllStandbyPets(
                        pets.buildStandbyBattleSnapshots(player, activePetId, 5, isolateBattleTempState));
                if (seasonService != null) {
                    snapBuilder.addAllAvailableSeasonSeals(
                            seasonService.collectAvailableSeals(clock.epochMillis()));
                }
            }
            snapshot = snapBuilder.build();
        }
        // 挂机月卡离线托管参战（afk-offline-hosted-battle.md）：放不放行只由 match 判，这里按托管状态如实标记；
        // 未成年人防沉迷截止时刻（real-name-anti-addiction.md §5.4）：透传进参战快照供 battle 封顶票据并到点断直连。
        BattlePlayerSnapshot preparedSnapshot = snapshot;
        if (offlineHosted || player.minorPlayDeadlineMs() > 0L) {
            BattlePlayerSnapshot.Builder snapOut = snapshot.toBuilder();
            if (offlineHosted) {
                snapOut.setOfflineHosted(true);
            }
            if (player.minorPlayDeadlineMs() > 0L) {
                snapOut.setMinorPlayDeadlineMs(player.minorPlayDeadlineMs());
            }
            preparedSnapshot = snapOut.build();
        }
        final BattlePlayerSnapshot finalPreparedSnapshot = preparedSnapshot;
        // 快照构建后，在冻结提交点再次校验原工作代次截止。
        if(Long.compareUnsigned(prepareDeadline,clock.epochMillis())<=0)return prepareRejected(INVALID_PARAMETER,Prepare.INVALID);
        // 生死状战书资费预检（只读）：付不起、价目对不上、别的局预扣的银两还没结清，都在挂冻结之前拒掉
        final JianghuService.PrepareFee jianghuFee;
        if (isJianghuDuel && request.hasJianghuDuelFee()) {
            if (jianghuService == null) {
                return prepareRejected(SERVICE_UNAVAILABLE, Prepare.INVALID);
            }
            jianghuFee = jianghuService.validatePrepareFee(player, battleId, request.getJianghuDuelFee());
            if (jianghuFee.tip() != OK) {
                return prepareRejected(jianghuFee.tip(), Prepare.INVALID);
            }
        } else {
            jianghuFee = JianghuService.PrepareFee.NONE;
        }
        BattleFreeze freeze = new BattleFreeze(battleId, request.getBattleNodeId(), Phase.PREPARING, deadline, prepareDeadline, true);
        freeze.setLockPending(true);
        player.battle().setFreeze(freeze);
        // D5：备战即停步，原本在动时旁观者当场收到零速133，66仍在下个同步帧兑现。
        world.haltForBattle(player);
        CompletableFuture<PrepareBattleResponse> reply = new CompletableFuture<>();
        long ttl = BattleRedis.lockTtlSec(prepareDeadline, clock.epochMillis());
        long playerInstanceId = player.instanceId();
        long ownerEpoch = player.ownerEpoch();
        long freezeId = freeze.freezeId();
        onLogic(locks.prepareLock(playerId, battleId, request.getBattleNodeId(), deadline, prepareDeadline, ttl), (held, error) -> {
            try {
                onPrepareLocked(playerId, playerInstanceId, ownerEpoch, battleId, freezeId, finalPreparedSnapshot, jianghuFee, held, error, reply);
            } catch (RuntimeException e) {
                abandonPrepare(playerId, playerInstanceId, ownerEpoch, battleId, freezeId);
                throw e;
            }
        }, reply::completeExceptionally);
        return reply;
    }

    /**
     * 备战写锁的回调中途抛了意外异常（应答随后异常完成 = 结局未知，调用方按「可能已冻结」补发取消）：把状态收拾成「没有这个冻结、没有这一局的备战锁」
     * （审计 FRZ-2）。冻结若还挂着就摘掉；再尽力只删一次备战锁——正常流程里紧随其后的那次尽力删锁可能正是被这个异常跳过的
     * （例如写锁超时、解冻那一步抛出），不补的话孤儿锁留到备战 TTL。删的是 {@code b == X 且 s ≠ F} 的锁，对别的局、对已确认的局都无害。
     */
    private void abandonPrepare(long playerId, long playerInstanceId, long ownerEpoch, long battleId, long freezeId) {
        try {
            ScenePlayer player = world.playerById(playerId);
            BattleFreeze freeze = player == null ? null : player.battle().freeze();
            if (player != null && player.instanceId() == playerInstanceId && player.ownerEpoch() == ownerEpoch
                    && freeze != null && freeze.freezeId() == freezeId) {
                freeze.setLockPending(false);
                clearFreeze(player, LockAction.KEEP_LOCK);
            }
            deletePreparingLock(playerId, battleId, "备战回调出错后尽力删锁");
        } catch (RuntimeException suppressed) {
            log.error("备战回调出错后的收尾也出错 player={} battle_id={}", Long.toUnsignedString(playerId),
                    Long.toUnsignedString(battleId), suppressed);
        }
    }

    /** 进场规整时（{@code PlayerInitializer}）：战斗结算账本加载时判了损坏就大声报一次（做法同 {@code AssetOpService.checkLedgerOnLoad}，审计 STL-11）。 */
    public static void checkLedgerOnLoad(ScenePlayer player) {
        String reason = player.battleLedger().invalidReason();
        if (reason != null) {
            log.error("战斗结算账本损坏：该玩家的结算一律延后、备战一律 1006（原样保留，等人工排查） player={} 原因={}",
                    Long.toUnsignedString(player.playerId()), reason);
        }
    }

    /**
     * 正在离开本节点的玩家该回的码（主仓 turn-based-battle-server.md §23.5）：他自己走了回业务码，match 判他出局；
     * 服务器在搬他回故障码，谁也不怪；没在离开回 {@link #OK}。
     */
    private int leavingTip(ScenePlayer player) {
        return switch (world.departure(player)) {
            case STAYING -> OK;
            case CLIENT_GONE -> FEATURE_UNAVAILABLE;
            case SERVER_MOVING -> ENTITY_NULL;
        };
    }

    /** 他此刻的完整快照（基线 {@code BuildBattleSnapshot}）：真实血蓝，扣掉别的局预留后的道具，参战 buff，路由与配表指纹都在。 */
    private BattlePlayerSnapshot.Builder currentSnapshot(ScenePlayer player, BattleRouting route, long battleId) {
        BattlePlayerSnapshot.Builder snapshot = BattleSnapshots.build(player, tables, pets.buildBattleSnapshot(player), route,
                        world.activeSeasonId(), clock.epochMillis(), battleId).toBuilder()
                .setPetCaptureSlots(pets.availableCaptureSlots(player));
        int formationId = seasonService != null
                ? seasonService.equippedFormationId(player)
                : player.season().equippedFormationId();
        if (formationId != 0) {
            snapshot.setFormationId(formationId);
        }
        if (seasonService != null) {
            int weeklyAffix = seasonService.activeWeeklyAffixId(clock.epochMillis());
            if (weeklyAffix != 0) {
                snapshot.setSeasonWeeklyAffixId(weeklyAffix);
            }
        }
        return snapshot;
    }

    /** 与场外状态隔离（基线 {@code IsolateSnapshotFromFieldState}）：本人与出战宝宝满血满蓝，不带道具与捕捉格。 */
    private static void isolateFromFieldState(BattlePlayerSnapshot.Builder snapshot) {
        snapshot.getBaseAttributesBuilder()
                .setHealth(snapshot.getMaxHealth())
                .setMana(snapshot.getMaxMana());
        for (var pet : snapshot.getPetsBuilderList()) {
            pet.getBaseAttributesBuilder()
                    .setHealth(pet.getMaxHealth())
                    .setMana(pet.getMaxMana());
        }
        snapshot.clearItems().setPetCaptureSlots(0);
    }

    /** 恢复已就绪、账本完好、账本里没有未落盘的条目（D4；已落盘未销账的不挡，§7.5 第 1.5 步）。 */
    private static boolean readyForNextBattle(ScenePlayer player, long wantedBattleId) {
        if (player.battle().recovery() != Recovery.READY) {
            return false;
        }
        BattleLedger ledger = player.battleLedger();
        if (ledger.invalidReason() != null) {
            // 与「恢复中 / 未落盘」同一个计数取值，靠这条日志区分（审计 STL-11）
            log.warn("备战被拒：战斗结算账本损坏（{}），等人工修复 player={} battle_id={}", ledger.invalidReason(),
                    Long.toUnsignedString(player.playerId()), Long.toUnsignedString(wantedBattleId));
            return false;
        }
        for (long battleId : ledger.battleIds()) {
            if (!BattleLedger.persistedHas(player.persistedState(), battleId)) {
                return false;
            }
        }
        return true;
    }

    private void onPrepareLocked(long playerId, long playerInstanceId, long ownerEpoch, long battleId, long freezeId,
                                 BattlePlayerSnapshot snapshot, JianghuService.PrepareFee jianghuFee, String held, Throwable error,
                                 CompletableFuture<PrepareBattleResponse> reply) {
        ScenePlayer player = world.playerById(playerId);
        BattleFreeze freeze = player == null ? null : player.battle().freeze();
        boolean current = player != null && player.instanceId() == playerInstanceId && player.ownerEpoch() == ownerEpoch
                && freeze != null && freeze.freezeId() == freezeId;
        if (!current) {
            // 实例已换或冻结已不是这个：占到了、或结局不明（出错 / 超时：脚本可能已执行、只是回复丢了）都尽力删一次
            // （match 认为这人没冻结成功，不会对他发取消；审计 FRZ-6 / RDS-10）。只删备战锁：这把锁若已被确认标成 F 就不是我们能删的。
            // 这把刚写上的锁可能已被现任实例（同 epoch 重进的新实例）的恢复读看到并据此重建了备战冻结：删锁有了结局后一并摘掉
            if (error != null || "0".equals(held)) {
                deletePreparingLock(playerId, battleId, "删过期备战锁");
            }
            metrics.prepare(Prepare.STALE);
            log.info("备战写锁回来时实例已换 / 冻结已不是这个，回 1004 player={} battle_id={} 写锁结局={}", Long.toUnsignedString(playerId),
                    Long.toUnsignedString(battleId), error != null ? error.toString() : held);
            reply.complete(prepareResponse(ENTITY_NULL));
            return;
        }
        freeze.setLockPending(false);
        if (error != null) {
            // Redis 出错 / 超时：解冻，再尽力删一次（脚本可能已执行、只是回复丢了；只删备战锁，审计 FRZ-7）；残余见 §10.5
            clearFreeze(player, LockAction.KEEP_LOCK);
            deletePreparingLock(playerId, battleId, "备战失败后尽力删锁");
            metrics.prepare(Prepare.REDIS_ERROR);
            log.warn("备战写锁失败，回 1003 player={} battle_id={}: {}", Long.toUnsignedString(playerId), Long.toUnsignedString(battleId),
                    error.toString());
            reply.complete(prepareResponse(SERVICE_UNAVAILABLE));
            return;
        }
        if (!"0".equals(held)) {
            // 被别的局（或同局已 F）占着：独占（D3），锁不动
            clearFreeze(player, LockAction.KEEP_LOCK);
            metrics.prepare(Prepare.LOCK_HELD);
            log.info("备战被拒：战斗锁被占 player={} battle_id={} 锁上={}", Long.toUnsignedString(playerId), Long.toUnsignedString(battleId),
                    held);
            reply.complete(prepareResponse(FEATURE_UNAVAILABLE));
            return;
        }
        if (freeze.cancelRequested() || Long.compareUnsigned(freeze.prepareDeadlineMs(),clock.epochMillis())<=0) {
            // 写锁在途时收到的取消：写锁完成后才删（Redisson 可能把删锁排到 SET 之前，§7.6）
            clearFreeze(player, LockAction.DELETE_PREPARING);
            metrics.prepare(Prepare.CANCELLED);
            reply.complete(prepareResponse(FEATURE_UNAVAILABLE));
            return;
        }
        int holdTip = holdItemsAndChargeFee(player, freeze, snapshot, jianghuFee);
        if (holdTip != OK) {
            clearFreeze(player, LockAction.DELETE_PREPARING);
            metrics.prepare(Prepare.INVALID);
            reply.complete(prepareResponse(holdTip));
            return;
        }
        metrics.prepare(Prepare.OK);
        log.info("备战冻结 player={} battle_id={} node={} deadline={} prepare_deadline={}", Long.toUnsignedString(playerId),
                Long.toUnsignedString(battleId), freeze.battleNodeId(), freeze.deadlineMs(), freeze.prepareDeadlineMs());
        // 成功不带 error_message（有它 = 备战被拒；dev gather / robot 按「没有 error_message 且带快照」判成功）
        reply.complete(PrepareBattleResponse.newBuilder()
                .setSnapshot(snapshot)
                .setTableFingerprint(tables.fingerprint())
                .setJianghuSilverFeeCharged(jianghuFee.silverToDeduct() > 0)
                .build());
    }

    /**
     * 占住这一局带进战斗的道具（发起方的金帖也只占住、正常结算才扣），再预扣普通战书的银两。返回非 0 = 没办成、什么都没留下。
     * 两样共用一个复核时刻（FIGHTING 的到期时刻）：冻结不在而它们还在时，reaper 过了这个时刻对这一局只查一次 SQL 终局、同时收尾两样。
     */
    private int holdItemsAndChargeFee(ScenePlayer player, BattleFreeze freeze, BattlePlayerSnapshot snapshot,
                                      JianghuService.PrepareFee jianghuFee) {
        long battleId = freeze.battleId();
        long reviewAfterMs = BattleFreeze.fightingReleaseAtMs(freeze.deadlineMs());
        Map<Integer, Long> heldItems = new TreeMap<>(Integer::compareUnsigned);
        for (com.game.proto.BattleItemEntry item : snapshot.getItemsList()) {
            heldItems.merge(item.getItemTableId(), item.getCount(), Long::sum);
        }
        if (jianghuFee.goldWritItemId() != 0) {
            heldItems.merge(jianghuFee.goldWritItemId(), 1L, Long::sum);
        }
        // 同号已有预留 = 过期的重复备战；占不够 = 写锁在途期间被拿走了
        if (!heldItems.isEmpty() && (player.battleReservations().has(battleId) || !player.battleReservations().reserve(battleId,
                reviewAfterMs, heldItems, player.bags().bag(com.game.scene.player.BagType.INVENTORY)))) {
            return FEATURE_UNAVAILABLE;
        }
        if (jianghuFee.silverToDeduct() > 0) {
            int debitTip = jianghuService.commitPrepareSilverFee(player, battleId, jianghuFee.silverToDeduct(), reviewAfterMs);
            if (debitTip != OK) {
                if (!heldItems.isEmpty()) {
                    player.battleReservations().release(battleId);
                }
                return debitTip;
            }
        }
        if (!heldItems.isEmpty() || jianghuFee.silverToDeduct() > 0) {
            // 都是存档资产：立即存盘，本节点随后崩溃时重登后它们已在盘上
            world.requestKeyProgressSave(player);
        }
        return OK;
    }

    /** 释放这一局的道具预留；只在「不会再有结算从预留里扣」时调用。 */
    private void releaseItemHold(ScenePlayer player, long battleId, String reason) {
        if (player.battleReservations().release(battleId)) {
            log.info("battle item hold released player={} battle_id={} reason={}", Long.toUnsignedString(player.playerId()),
                    Long.toUnsignedString(battleId), reason);
            world.requestKeyProgressSave(player);
        }
    }

    /** 退还这一局预扣的战书银两（只动这一局的标记，幂等）；退不成时标记留着，由 reaper 的终局复核接着退。 */
    private void refundDuelFee(ScenePlayer player, long battleId, String reason) {
        if (jianghuService != null && jianghuService.refundPendingSilverFee(player, battleId, reason)) {
            world.requestKeyProgressSave(player);
        }
    }

    private CompletableFuture<PrepareBattleResponse> prepareRejected(int tipId, Prepare result) {
        metrics.prepare(result);
        return CompletableFuture.completedFuture(prepareResponse(tipId));
    }

    private static PrepareBattleResponse prepareResponse(int tipId) {
        return PrepareBattleResponse.newBuilder().setErrorMessage(tip(tipId)).build();
    }

    // ================================================================== 守旗阵抓拍

    /**
     * 帮战守旗阵抓拍（基线 {@code PlayerBattleSystem::CaptureGarrisonSnapshot}；逻辑线程）。只读：不挂冻结、不占道具、不动实体上的血蓝与 buff，
     * 所以战斗中、换图途中照样给。快照只留养成；路由与配表指纹只对此刻的真人局有意义，存下来的旧指纹会让配表更新之后的每一局攻旗都被拒开。
     */
    public CaptureGarrisonSnapshotResponse captureGarrisonSnapshot(CaptureGarrisonSnapshotRequest request) {
        long playerId = request.getPlayerId();
        if (playerId == 0) {
            return garrisonRefused(playerId, INVALID_PARAMETER, "player id is 0");
        }
        ScenePlayer player = world.playerById(playerId);
        if (player == null) {
            return garrisonRefused(playerId, ENTITY_NULL, "not on this node");
        }
        int leavingTip = leavingTip(player);
        if (leavingTip != OK) {
            return garrisonRefused(playerId, leavingTip, "leaving this node");
        }
        if (player.session() == null) {
            return garrisonRefused(playerId, FEATURE_UNAVAILABLE, "no live client session");
        }
        BattleRouting route = routing.of(player);
        if (route == null || route.getGateInstanceId().isEmpty()) {
            return garrisonRefused(playerId, SERVICE_UNAVAILABLE, "gate instance of the session is unknown");
        }
        BattlePlayerSnapshot.Builder snapshot = currentSnapshot(player, route, 0L);
        isolateFromFieldState(snapshot);
        snapshot.clearBuffs().clearRouting().clearTableFingerprint().setAiControlled(true).setTeamIndex(1);
        CaptureGarrisonSnapshotResponse response = CaptureGarrisonSnapshotResponse.newBuilder().setSnapshot(snapshot).build();
        log.info("garrison snapshot captured player={} level={} pets={} bytes={}", Long.toUnsignedString(playerId), snapshot.getLevel(),
                snapshot.getPetsCount(), response.getSnapshot().getSerializedSize());
        return response;
    }

    private static CaptureGarrisonSnapshotResponse garrisonRefused(long playerId, int tipId, String reason) {
        log.warn("garrison snapshot refused: {} player={} tip={}", reason, Long.toUnsignedString(playerId), tipId);
        return CaptureGarrisonSnapshotResponse.newBuilder().setErrorMessage(tip(tipId)).build();
    }

    /** 江湖战书发出前的资格复核（逻辑线程，只读）。 */
    public CheckJianghuDuelEligibilityResponse checkJianghuDuelEligibility(CheckJianghuDuelEligibilityRequest request) {
        return jianghuService == null
                ? CheckJianghuDuelEligibilityResponse.newBuilder().setErrorMessage(tip(SERVICE_UNAVAILABLE)).build()
                : jianghuService.checkEligibility(world, request);
    }

    // ================================================================== 取消（§7.6）

    /** 取消备战（逻辑线程）；需要删锁的分支等脚本结局回来再完成（取消的效果在应答时已生效）。 */
    public CompletableFuture<Void> cancel(CancelBattlePrepareRequest request) {
        long playerId = request.getPlayerId();
        long battleId = request.getBattleId();
        if (playerId == 0 || battleId == 0) {
            metrics.cancel(Cancel.MISMATCH);
            return CompletableFuture.completedFuture(null);
        }
        ScenePlayer player = world.playerById(playerId);
        if (player == null) {
            // 离线：一段 CANCEL_OFFLINE（基线两次往返）
            // 应答等脚本结局；回调出错 / 逻辑线程已停也照常完成（取消只管尽力，调用方不按传输失败重试，审计 STL-8）
            CompletableFuture<Void> done = new CompletableFuture<>();
            onLogic(locks.cancelOffline(playerId, battleId), (result, error) -> {
                try {
                    if (error != null) {
                        metrics.cancel(Cancel.OFFLINE_ERROR);
                        log.warn("离线取消备战的脚本失败 player={} battle_id={}: {}", Long.toUnsignedString(playerId),
                                Long.toUnsignedString(battleId), error.toString());
                    } else if (result != null && result == BattleRedis.PREPARING_DELETE_DONE) {
                        metrics.cancel(Cancel.OFFLINE_DELETED);
                    } else if (result != null && result == BattleRedis.PREPARING_DELETE_FIGHTING) {
                        metrics.cancel(Cancel.OFFLINE_REJECTED_FIGHTING);
                        log.info("离线取消被拒：这一局已确认开战 player={} battle_id={}", Long.toUnsignedString(playerId),
                                Long.toUnsignedString(battleId));
                    } else {
                        metrics.cancel(Cancel.OFFLINE_ABSENT);
                    }
                    // 脚本在途期间这名玩家可能已经进场，并按这把还没删掉的备战锁重建了冻结：这一局已被取消，一并摘掉；
                    // 没有重建（他的恢复读排在删除之后）而锁确实是这一次删掉的：他进场那次跟随检查可能正是被这把锁挡下的，补一次
                    if (!dropPreparingRebuiltFromLock(playerId, battleId, result, error)) {
                        followCurrentIfLockDeleted(playerId, result, error);
                    }
                } finally {
                    done.complete(null);
                }
            }, aborted -> done.complete(null));
            return done;
        }
        BattleFreeze freeze = player.battle().freeze();
        if (freeze == null) {
            // 在线、没有冻结：不碰锁（B2）。备战冻结可能已先被 reaper 回收，这一局预扣的战书银两照退；道具预留由终局复核收尾
            metrics.cancel(Cancel.IDEMPOTENT);
            refundDuelFee(player, battleId, "prepare_cancelled");
            return CompletableFuture.completedFuture(null);
        }
        if (freeze.battleId() != battleId) {
            metrics.cancel(Cancel.MISMATCH);
            return CompletableFuture.completedFuture(null);
        }
        if (freeze.phase() == Phase.FIGHTING) {
            // B1：确认已到 = 房间建成过，这时的取消是建房超时后的过期回滚
            metrics.cancel(Cancel.REJECTED_FIGHTING);
            log.info("取消备战被拒：已确认开战 player={} battle_id={}", Long.toUnsignedString(playerId), Long.toUnsignedString(battleId));
            return CompletableFuture.completedFuture(null);
        }
        if (freeze.lockPending()) {
            freeze.requestCancel();
            metrics.cancel(Cancel.DEFERRED);
            return CompletableFuture.completedFuture(null);
        }
        metrics.cancel(Cancel.CLEARED);
        log.info("取消备战，解冻 player={} battle_id={}", Long.toUnsignedString(playerId), Long.toUnsignedString(battleId));
        if (festivalBeastService != null) {
            festivalBeastService.onBattlePrepareCancelledOrVoid(world, player, battleId);
        }
        // 取消 = 这一局不会开打、也不会有结算。退银两只走 scene 这一条通道，不看已废弃的 skip_jianghu_silver_refund
        refundDuelFee(player, battleId, "prepare_cancelled");
        releaseItemHold(player, battleId, "prepare_cancelled");
        // 只删备战锁：这条删除若被排到紧随其后的确认之后，锁已标 F、迟到确认已重建 FIGHTING，不能再删（审计 FRZ-7）
        return clearFreeze(player, LockAction.DELETE_PREPARING);
    }

    // ================================================================== 确认（§7.7）

    /** 开局确认（逻辑线程）；只计数，不回结论。 */
    public void confirm(BattleConfirmedEvent event) {
        long playerId = event.getPlayerId();
        long battleId = event.getBattleId();
        long deadline = event.getDeadlineMs();
        if (playerId == 0 || battleId == 0) {
            metrics.confirm(Confirm.INVALID);
            log.error("确认事件参数非法，丢弃 player={} battle_id={}", Long.toUnsignedString(playerId), Long.toUnsignedString(battleId));
            return;
        }
        ScenePlayer player = world.playerById(playerId);
        // FIGHTING 锁从确认那一刻起就按续冻上限续（BattleFreeze#fightingHoldDeadlineMs）：离线 / 交出期间只续锁的这几条路径同样要覆盖到上限，
        // 期间重登才能按锁重建冻结。锁里的 d 仍写原始战斗期限
        long ttl = deadline == 0 ? 0 : BattleRedis.lockTtlSec(BattleFreeze.fightingHoldDeadlineMs(deadline), clock.epochMillis());
        if (player == null) {
            if (deadline == 0) {
                metrics.confirm(Confirm.OFFLINE_MISS);
                return;
            }
            onLogic(locks.confirm(playerId, battleId, deadline, ttl), (fields, error) ->
                    metrics.confirm(error != null ? Confirm.ERROR : fields == null ? Confirm.OFFLINE_MISS : Confirm.OFFLINE_EXTENDED));
            return;
        }
        if(inboxPersistedApplied(player,battleId)){
            onLogic(locks.deleteIfMatch(playerId,battleId),(ignored,error)->logScriptError("已持久Inbox结算清旧确认锁",playerId,battleId,error));
            return;
        }
        if (player.frozen()) {
            // 交出在途：只续锁、不挂冻结；目标节点进场恢复时据锁重建 FIGHTING 并推 144（两种冻结互斥）
            onLogic(locks.confirm(playerId, battleId, deadline, ttl), (fields, error) ->
                    metrics.confirm(error != null ? Confirm.ERROR : fields == null ? Confirm.OFFLINE_MISS : Confirm.FROZEN_EXTENDED));
            return;
        }
        BattleFreeze freeze = player.battle().freeze();
        if (freeze != null) {
            if (freeze.battleId() != battleId) {
                metrics.confirm(Confirm.MISMATCH);
                return;
            }
            if (freeze.phase() == Phase.FIGHTING) {
                if (freeze.lockExtended()) {
                    metrics.confirm(Confirm.IDEMPOTENT);
                } else {
                    // D9：之前的续期没成功才再发
                    metrics.confirm(Confirm.REEXTENDED);
                    extendFighting(player, freeze);
                }
                return;
            }
            freeze.upgrade(deadline);
            metrics.confirm(Confirm.UPGRADED);
            log.info("确认开战：冻结升级 FIGHTING player={} battle_id={} deadline={}", Long.toUnsignedString(playerId),
                    Long.toUnsignedString(battleId), freeze.deadlineMs());
            extendFighting(player, freeze);
            // 冻结是在别的实例上建的（D7：按锁重建 / 沿用旧实例）：推 144，之后不再推
            pushReconnectOnce(player, freeze, HintTrigger.CONFIRM);
            return;
        }
        BattleLedger ledger = player.battleLedger();
        if (ledger.invalidReason() == null && ledger.has(battleId)) {
            // 这一局已应用、待销账：不重建，推进销账
            metrics.confirm(Confirm.LEDGER_HIT);
            writeOff(player, battleId, AckTrigger.APPLY);
            return;
        }
        long playerInstanceId = player.instanceId();
        long ownerEpoch = player.ownerEpoch();
        onLogic(locks.confirm(playerId, battleId, deadline, ttl), (fields, error) -> onLateConfirm(playerId, playerInstanceId, ownerEpoch,
                battleId, deadline, fields, error));
    }

    /**
     * FIGHTING 的条件续期（标 F、写正式期限、续 TTL）；成功置 {@code lockExtended}。TTL 按续冻上限（{@link BattleFreeze#lockDeadlineMs}）算，
     * {@code d} 写原始战斗期限。
     */
    private void extendFighting(ScenePlayer player, BattleFreeze freeze) {
        long playerId = player.playerId();
        long playerInstanceId = player.instanceId();
        long ownerEpoch = player.ownerEpoch();
        long battleId = freeze.battleId();
        long freezeId = freeze.freezeId();
        long deadline = freeze.deadlineMs();
        onLogic(locks.confirm(playerId, battleId, deadline, BattleRedis.lockTtlSec(freeze.lockDeadlineMs(), clock.epochMillis())),
                (fields, error) -> {
                    if (error != null) {
                        metrics.confirm(Confirm.ERROR);
                        log.warn("确认续锁失败（下一次补发确认再续） player={} battle_id={}: {}", Long.toUnsignedString(playerId),
                                Long.toUnsignedString(battleId), error.toString());
                        return;
                    }
                    if (fields == null) {
                        log.warn("确认续锁时锁已不是本局 player={} battle_id={}", Long.toUnsignedString(playerId),
                                Long.toUnsignedString(battleId));
                        return;
                    }
                    ScenePlayer current = world.playerById(playerId);
                    BattleFreeze currentFreeze = current == null ? null : current.battle().freeze();
                    if (current != null && current.instanceId() == playerInstanceId && current.ownerEpoch() == ownerEpoch
                            && currentFreeze != null && currentFreeze.freezeId() == freezeId) {
                        currentFreeze.setLockExtended(true);
                    }
                });
    }

    /**
     * 迟到确认（发出时在线、没有冻结）：一段 CONFIRM 已核对锁并标 F；回来后核对实例、不在交出冻结、账本没有这一局 → 挂 FIGHTING 并推 144（D10）。
     *
     * <p>回调时已经有了<b>同一局的 PREPARING 冻结</b>（确认在途期间，进场恢复按更早的快照重建出来的，审计 FRZ-5）→ 按正常确认升级，不丢弃：
     * 否则锁已是 F、内存却停在 PREPARING，要等下一次补发确认才追上（这一次可能已是最后一次补发）。
     *
     * <p>{@code deadline == 0}（事件没带期限）时这段 CONFIRM 只标了 F、没续期（脚本对 0 不写 d、不 EXPIRE）：{@code lockExtended} 不得置真，
     * 当场按锁里的期限补一次续期（审计 RDS-9；否则之后的补发全走零 Redis 的幂等分支，锁停在备战 TTL 提前过期）。
     */
    private void onLateConfirm(long playerId, long playerInstanceId, long ownerEpoch, long battleId, long deadline,
                               Map<String, String> fields, Throwable error) {
        ScenePlayer player = world.playerById(playerId);
        if (player != null && inboxPersistedApplied(player, battleId)) {
            onLogic(locks.deleteIfMatch(playerId, battleId), (ignored, failed) -> logScriptError("已持久Inbox结算清迟到确认锁", playerId, battleId, failed));
            return;
        }
        if (error != null) {
            metrics.confirm(Confirm.ERROR);
            metrics.rebuild(RebuildReason.LATE_CONFIRM, RebuildResult.ERROR);
            log.warn("迟到确认的脚本失败 player={} battle_id={}: {}", Long.toUnsignedString(playerId), Long.toUnsignedString(battleId),
                    error.toString());
            return;
        }
        if (fields == null) {
            metrics.confirm(Confirm.MISMATCH);
            metrics.rebuild(RebuildReason.LATE_CONFIRM, RebuildResult.MISS);
            return;
        }
        if (player == null || player.instanceId() != playerInstanceId || player.ownerEpoch() != ownerEpoch || player.frozen()) {
            metrics.confirm(Confirm.IDEMPOTENT);
            metrics.rebuild(RebuildReason.LATE_CONFIRM, RebuildResult.MISS);
            return;
        }
        long lockDeadline = BattleRedis.parseUnsigned(fields.get(BattleRedis.FIELD_DEADLINE));
        BattleFreeze existing = player.battle().freeze();
        if (existing != null) {
            if (existing.battleId() == battleId && existing.phase() == Phase.PREPARING && !existing.lockPending()) {
                existing.upgrade(deadline != 0 ? deadline : lockDeadline);
                metrics.confirm(Confirm.UPGRADED);
                log.info("迟到确认回来时已有同局的备战冻结：升级 FIGHTING player={} battle_id={} deadline={}",
                        Long.toUnsignedString(playerId), Long.toUnsignedString(battleId), existing.deadlineMs());
                markExtendedByConfirm(player, existing, deadline);
                pushReconnectOnce(player, existing, HintTrigger.CONFIRM);
                return;
            }
            // 别的局的冻结，或同局已是 FIGHTING / 写锁在途：这条确认没有可做的事
            metrics.confirm(Confirm.IDEMPOTENT);
            metrics.rebuild(RebuildReason.LATE_CONFIRM, RebuildResult.MISS);
            return;
        }
        BattleLedger ledger = player.battleLedger();
        if ((ledger.invalidReason() == null && ledger.has(battleId)) || player.battle().writtenOff(battleId)) {
            // 这一局已应用（待销账），或本实例已为它发出过销账（这条 CONFIRM 的回复早于那次销账，是过期结果）：不重建，推进销账
            metrics.confirm(Confirm.LEDGER_HIT);
            metrics.rebuild(RebuildReason.LATE_CONFIRM, RebuildResult.LEDGER_HIT);
            writeOff(player, battleId, AckTrigger.APPLY);
            return;
        }
        BattleFreeze freeze = new BattleFreeze(battleId, (int) BattleRedis.parseUnsigned(fields.get(BattleRedis.FIELD_NODE)),
                Phase.FIGHTING, deadline != 0 ? deadline : lockDeadline,
                BattleRedis.parseUnsigned(fields.get(BattleRedis.FIELD_PREPARE_DEADLINE)), false);
        attachFreeze(player, freeze);
        metrics.confirm(Confirm.REBUILT);
        metrics.rebuild(RebuildReason.LATE_CONFIRM, RebuildResult.REBUILT);
        log.info("迟到确认按锁重建 FIGHTING 冻结 player={} battle_id={} deadline={}", Long.toUnsignedString(playerId),
                Long.toUnsignedString(battleId), freeze.deadlineMs());
        markExtendedByConfirm(player, freeze, deadline);
        pushReconnectOnce(player, freeze, HintTrigger.LATE_CONFIRM);
    }

    /**
     * 一段带事件期限的 CONFIRM 刚刚成功（锁已标 F、写了 d、续了 TTL）→ 续期已确认；事件期限为 0 时那段脚本没有续期，
     * 立即按冻结里的期限（= 锁的 d）补一次，成功才置 {@code lockExtended}（审计 RDS-9）。
     */
    private void markExtendedByConfirm(ScenePlayer player, BattleFreeze freeze, long eventDeadline) {
        if (eventDeadline != 0) {
            freeze.setLockExtended(true);
        } else {
            freeze.setLockExtended(false);
            extendFighting(player, freeze);
        }
    }

    // ================================================================== 进场恢复（§7.8）

    @Override
    public void onEntered(SceneWorld w, ScenePlayer player, ScenePlayer carried) {
        if (carried != null) {
            BattleFreeze old = carried.battle().freeze();
            if (old != null && !old.lockPending()) {
                // 第 0 步：同 epoch 沿用旧实例——复制成新对象（复位运行态标记）；写锁在途的不沿用（§7.8 第 0 步）。
                // 「144 不必再推」这份认识跟着会话走：会话没变照抄旧值（之后的确认升级不多推一条，同基线按会话号比较），会话变了才清掉
                BattleFreeze copy = old.carriedCopy(Objects.equals(carried.session(), player.session()));
                player.battle().setFreeze(copy);
                metrics.rebuild(RebuildReason.CARRIED, RebuildResult.REBUILT);
                // 推不推只看沿用过来的 preparedHere，不再另判会话（PREPARING 永不推，B5，等确认升级时推）：
                //  - 会话换了（重连 / 顶号）：副本为假，FIGHTING 当场推；
                //  - 会话没变、旧值为真（在这个会话上备战的，或已经推过）：不推；
                //  - 会话没变、旧值为假的 FIGHTING：只有一种来路——旧实例按 F 锁重建后复核（TOUCH）还在途、144 还没推。那次复核的回调认的是旧实例，
                //    回来即被丢弃；新实例已有冻结、恢复的锁步骤不再重建；补发的确认走续期已确认的幂等分支。这里不推，这个会话就永远收不到这一局的 144
                //    （基线重建时不等复核就推，player_battle.cpp 的 RestoreBattleFreezeOnLogin）
                pushReconnectOnce(player, copy, HintTrigger.CARRIED);
            }
            // 旧实例的内存整个被沿用（账本随 persistentState 过来）：它「已为哪些局发出过销账」这份认识也一并沿用
            player.battle().inheritWrittenOff(carried.battle());
        }
        startRecovery(player);
    }

    /**
     * 交出没提交、原地解冻之后：<b>重跑一次完整的进场恢复</b>（第 1 步起；同规格 §7.8 末段、§10.5，有意差异 D34），不是只补「锁步骤」
     * （冻结期间到达的确认只续了锁、没挂冻结；审计 FRZ-9 / GAT-13）：锁步骤本身就需要 ENTER_READ 的结果，那次读失败时若不落到 RETRY 就没有任何东西重试；
     * 重跑全流程还能把冻结期间被 DEFERRED 的结算当场补上、把冻结期间没 forget 的账本条目销掉。代价：一次往返内 {@code recovery = PENDING}
     * （备战 1006、结算 DEFERRED），读失败转 RETRY 由 reaper 重读。与还在途的更早一次恢复读靠代际号区分，只认最新一代。
     */
    @Override
    public void onUnfrozenInPlace(SceneWorld w, ScenePlayer player) {
        startRecovery(player);
    }


    /**
     * 第 1 步：恢复读（ENTER_READ），回来后在逻辑线程上处理。每次调用开新一代：更早发出、还没回来的那次读作废（回调按代际号丢弃），
     * 同一实例上不会有两份快照各跑一遍第 2–4 步（审计 FRZ-9）。
     */
    private void startRecovery(ScenePlayer player) {
        PlayerBattle battle = player.battle();
        battle.setRecovery(Recovery.PENDING);
        long generation = battle.nextRecoveryGeneration();
        long playerId = player.playerId();
        long playerInstanceId = player.instanceId();
        long ownerEpoch = player.ownerEpoch();
        CompletableFuture<EnterRead> read;
        try {
            read = locks.enterRead(playerId);
        } catch (RuntimeException e) {
            // 端口约定出错以异常完成；同步抛出只做防御（钩子不得抛异常，也不得把恢复卡在 PENDING）
            read = CompletableFuture.failedFuture(e);
        }
        onLogic(read, (snapshot, error) -> onEnterRead(playerId, playerInstanceId, ownerEpoch, generation, snapshot, error));
    }

    private void onEnterRead(long playerId, long playerInstanceId, long ownerEpoch, long generation, EnterRead read, Throwable error) {
        ScenePlayer player = world.playerById(playerId);
        if (player == null || player.instanceId() != playerInstanceId || player.ownerEpoch() != ownerEpoch) {
            return;
        }
        PlayerBattle battle = player.battle();
        if (battle.recoveryGeneration() != generation) {
            // 之后又发起过恢复读（原地解冻 / reaper 重试）：这份快照更旧，交给最新一代裁决
            log.debug("进场恢复读回来时已有更新的一代在途，丢弃这份快照 player={} 代际 {} / {}", Long.toUnsignedString(playerId), generation,
                    battle.recoveryGeneration());
            return;
        }
        if (error != null) {
            // D20：读失败 → RETRY，由 reaper 重读；期间结算 DEFERRED、备战 1006
            battle.setRecovery(Recovery.RETRY);
            metrics.recovery(SceneBattleMetrics.Recovery.RETRY);
            log.warn("进场恢复读失败，等 reaper 重读 player={}: {}", Long.toUnsignedString(playerId), error.toString());
            return;
        }
        boolean deferred;
        try {
            deferred = recoverFrom(player, read);
        } catch (RuntimeException e) {
            // 第 2–4 步中途的意外异常：不能停在 PENDING（reaper 只重跑 RETRY，否则本实例备战一律 1006、结算一律 DEFERRED 直到重登）。
            // 已应用的局有账本兜着，重跑是幂等的；确定性的异常会让 reaper 每轮重跑并刷这条 ERROR，比永久 PENDING 可观测（审计 FRZ-2）
            battle.setRecovery(Recovery.RETRY);
            metrics.recovery(SceneBattleMetrics.Recovery.ERROR);
            log.error("进场恢复处理快照时出错，置 RETRY 等 reaper 重跑 player={}", Long.toUnsignedString(playerId), e);
            return;
        }
        // 第 5 步
        if (deferred) {
            battle.setRecovery(Recovery.RETRY);
            metrics.recovery(SceneBattleMetrics.Recovery.RETRY);
        } else {
            battle.setRecovery(Recovery.READY);
            metrics.recovery(SceneBattleMetrics.Recovery.READY);
        }
        finishPersistedInbox(player);
    }

    /**
     * 进场恢复的第 2–4 步（拿到快照之后）。
     *
     * @return 有延后的待结算记录（第 5 步据此置 RETRY）
     */
    private boolean recoverFrom(ScenePlayer player, EnterRead read) {
        long playerId = player.playerId();
        // 第 2 步：待结算记录按结束时刻升序逐个应用；坏字段只删该字段；遇延后即停（不能越过它应用更新的局）
        Set<Long> recordIds = new HashSet<>();
        Set<Long> corruptIds = new HashSet<>();
        List<BattleSettlementData> valid = new ArrayList<>();
        for (BattleRedis.SettlementField field : read.settlements()) {
            // 字段名只认规范的无符号十进制（否则 0 = 坏字段）；删坏字段用字段名的原始字节，不经 String 往返
            long fieldId = field.battleId();
            if (fieldId != 0) {
                recordIds.add(fieldId);
            }
            BattleSettlementData settlement = parseRecord(field.value());
            if (fieldId == 0 || settlement == null || settlement.getBattleId() != fieldId || settlement.getPlayerId() != playerId) {
                if (fieldId != 0) {
                    corruptIds.add(fieldId);
                }
                metrics.pendingCorrupt();
                log.error("待结算记录有坏字段，只删这一个字段 player={} field={}", Long.toUnsignedString(playerId), field.name());
                onLogic(locks.deleteSettlementField(playerId, field.rawName()),
                        (r, e) -> logScriptError("删坏的待结算字段", playerId, fieldId, e));
                continue;
            }
            valid.add(settlement);
        }
        // battle_id 是打散过的号，大小不代表先后；同一玩家两局至少隔一整局，battle 节点之间的时钟差翻不了这个次序。按号只为同时刻时次序确定
        valid.sort(Comparator.comparing(BattleSettlementData::getFinishedAtMs, Long::compareUnsigned)
                .thenComparing(BattleSettlementData::getBattleId, Long::compareUnsigned));
        boolean deferred = false;
        // 本轮已经走过「应用并收尾」的局（APPLIED / ALREADY_APPLIED 都已销账或已压存盘；DEFERRED 的不销账）
        Set<Long> handled = new HashSet<>();
        Set<Long> concluded = new HashSet<>();
        for (BattleSettlementData settlement : valid) {
            Result result = applyAndFinish(player, settlement, SettlementPath.LOGIN, AckTrigger.LOGIN);
            handled.add(settlement.getBattleId());
            if (result.outcome() == Outcome.DEFERRED) {
                deferred = true;
                log.warn("进场恢复：待结算记录延后（{}），停在这一局、不越过它应用更新的局 player={} battle_id={}", result.reason(),
                        Long.toUnsignedString(playerId), Long.toUnsignedString(settlement.getBattleId()));
                break;
            }
            concluded.add(settlement.getBattleId());
        }
        // 第 3 步：锁（没有冻结时；第 2 步中途停下也照做）
        if (!player.inBattle()) {
            long lockBattle = read.lockBattleId();
            if (lockBattle != 0) {
                BattleLedger ledger = player.battleLedger();
                if (recordIds.contains(lockBattle)) {
                    // 这一局已经结束（结算记录就是证据）：不重建，否则把玩家冻进一场打完的战斗。三种情形分开计（审计 OPS-13）：
                    // 坏字段 → skipped_corrupt；本轮刚应用 / 账本命中（离线结算后登录的常态，已在第 2 步销账）→ ledger_hit；
                    // 延后或还没轮到 → skipped_pending
                    metrics.rebuild(RebuildReason.LOGIN, corruptIds.contains(lockBattle) ? RebuildResult.SKIPPED_CORRUPT
                            : concluded.contains(lockBattle) ? RebuildResult.LEDGER_HIT : RebuildResult.SKIPPED_PENDING);
                } else if(inboxPersistedApplied(player,lockBattle)){
                    onLogic(locks.deleteIfMatch(playerId,lockBattle),(ignored,error)->logScriptError("登录清已持久Inbox旧战斗锁",playerId,lockBattle,error));
                    handled.add(lockBattle);
                } else if ((ledger.invalidReason() == null && ledger.has(lockBattle)) || player.battle().writtenOff(lockBattle)) {
                    // 已应用待销账；或本实例已为它发出过销账（这份快照早于那次销账，锁其实已放）：不重建，再推一次销账
                    metrics.rebuild(RebuildReason.LOGIN, RebuildResult.LEDGER_HIT);
                    writeOff(player, lockBattle, AckTrigger.LOGIN);
                    handled.add(lockBattle);
                } else {
                    rebuildFromLock(player, lockBattle, read.lock(), read.lockTtlSec());
                }
            }
        }
        // 第 4 步：账本里其余条目逐个销账（加载自库的天然 durable）
        BattleLedger ledger = player.battleLedger();
        if (ledger.invalidReason() == null) {
            for (long battleId : ledger.battleIds()) {
                if (!handled.contains(battleId)) {
                    writeOff(player, battleId, AckTrigger.LOGIN);
                }
            }
        }
        return deferred;
    }

    /**
     * 按锁重建冻结（§1.2 的取值规则，{@link BattleFreeze#fromLock}），再 TOUCH 复核。是否推 144 <b>按重建那一刻的阶段</b>决定，
     * 不看回调时刻的阶段（审计 FRZ-4 / RDS-8：重建出 PREPARING、复核在途时确认到达，升级那一下已经推过，这里不得再推）：
     * <ul>
     *   <li>没命中 → 撤销（锁留着）；</li>
     *   <li>命中（含「锁上已是 F、入参是 P、什么都没改」的返回 2：按命中保留这个 PREPARING 冻结，不升级、不推，等下一次补发确认升级）→
     *       重建时是 FIGHTING 的推 144；</li>
     *   <li>复核出错 → 保守保留冻结；重建时是 FIGHTING 的<b>照样推 144</b>（冻结既然留着，重连提示就该给，同基线不等复核结果就推，审计 FRZ-3），
     *       并把 {@code lockExtended} 置回假，让下一次补发确认再续一次锁。</li>
     * </ul>
     * 同一个冻结对象上 144 至多一条（{@link #pushReconnectOnce}）。
     */
    private void rebuildFromLock(ScenePlayer player, long battleId, Map<String, String> lock, long ttlSec) {
        long playerId = player.playerId();
        if (player.frozen()) {
            // 进场后马上发的 63 已进入交出：不挂冻结（两种冻结互斥）；交出提交后目标节点重建，没提交则原地解冻后重跑进场恢复
            metrics.rebuild(RebuildReason.LOGIN, RebuildResult.MISS);
            return;
        }
        long now = clock.epochMillis();
        BattleFreeze freeze = BattleFreeze.fromLock(battleId, lock, ttlSec, now);
        boolean fighting = freeze.phase() == Phase.FIGHTING;
        attachFreeze(player, freeze);
        long touchTtl = BattleRedis.lockTtlSec(freeze.lockDeadlineMs(), now);
        onLogic(locks.touch(playerId, battleId, touchTtl, fighting ? BattleRedis.STATE_FIGHTING : BattleRedis.STATE_PREPARING,
                freeze.deadlineMs(), freeze.prepareDeadlineMs()), (hit, error) -> {
            if (world.playerById(playerId) != player || player.battle().freeze() != freeze) {
                return;
            }
            if (error != null) {
                // 复核失败：保守冻结（锁很可能还在），到期由 reaper 处理
                metrics.rebuild(RebuildReason.LOGIN, RebuildResult.ERROR);
                log.warn("进场按锁重建的复核脚本失败，保守保留冻结 player={} battle_id={}: {}", Long.toUnsignedString(playerId),
                        Long.toUnsignedString(battleId), error.toString());
                if (fighting) {
                    freeze.setLockExtended(false);
                    pushReconnectOnce(player, freeze, HintTrigger.LOGIN);
                }
                return;
            }
            if (hit == null || hit == BattleRedis.TOUCH_MISS) {
                clearFreeze(player, LockAction.KEEP_LOCK);
                metrics.rebuild(RebuildReason.LOGIN, RebuildResult.REVERTED);
                return;
            }
            metrics.rebuild(RebuildReason.LOGIN, RebuildResult.REBUILT);
            log.info("进场按锁重建冻结 player={} battle_id={} phase={} deadline={} 复核={}", Long.toUnsignedString(playerId),
                    Long.toUnsignedString(battleId), freeze.phase(), freeze.deadlineMs(), hit);
            if (fighting) {
                // PREPARING 永不推（房间还没建，补签会被判 BattleGone，B5）
                pushReconnectOnce(player, freeze, HintTrigger.LOGIN);
            }
        });
    }

    // ================================================================== reaper（§7.9）

    /** 每 reaper 间隔一次（逻辑线程）：备战 / 战斗到期、账本排空、恢复重试、没收尾的道具预留与待退银两复核；顺带推冻结人数。 */
    public void reap() {
        long now = clock.epochMillis();
        int preparing = 0;
        int fighting = 0;
        for (ScenePlayer player : world.playersSnapshot()) {
            if (world.playerById(player.playerId()) != player) {
                continue;
            }
            try {
                BattleFreeze freeze = player.battle().freeze();
                if (freeze != null && freeze.phase() == Phase.PREPARING) {
                    if (now > freeze.effectiveDeadlineMs()) {
                        // 只摘冻结、锁留到 TTL（给迟到的确认留重建余地）
                        clearFreeze(player, LockAction.KEEP_LOCK);
                        if (festivalBeastService != null) {
                            festivalBeastService.onBattlePrepareCancelledOrVoid(world, player, freeze.battleId());
                        }
                        metrics.freezeExpired(SceneBattleMetrics.Phase.PREPARING);
                        log.info("备战到期，解冻（锁保留到 TTL） player={} battle_id={}", Long.toUnsignedString(player.playerId()),
                                Long.toUnsignedString(freeze.battleId()));
                    } else {
                        preparing++;
                    }
                } else if (freeze != null) {
                    fighting++;
                    reapFighting(player, freeze, now);
                }
                Recovery recovery = player.battle().recovery();
                if (recovery == Recovery.RETRY) {
                    // 只重启恢复、本轮不排空账本（审计 FRZ-1）：销账与恢复读背靠背发出时，两条脚本在 Redis 上的次序、两个回调的次序都没有保证，
                    // 快照早于销账而回调晚于 forget 就会把已销账的局再应用一遍。恢复读回来后第 2、4 步自己会销账
                    startRecovery(player);
                } else if (recovery == Recovery.READY) {
                    BattleLedger ledger = player.battleLedger();
                    if (ledger.invalidReason() == null) {
                        for (long battleId : ledger.battleIds()) {
                            writeOff(player, battleId, AckTrigger.REAPER);
                        }
                    }
                    // 排在冻结处置之后：这一拍刚按上限解开的局，同一拍就接手
                    reviewHoldsAndFee(player, now);
                }
                // PENDING：恢复读在途，账本由它回来后的第 4 步销
            } catch (RuntimeException e) {
                log.error("reaper 处理一名玩家出错（继续下一个） player={}", Long.toUnsignedString(player.playerId()), e);
            }
        }
        metrics.frozen(preparing, fighting);
    }

    /**
     * 只读查一局的 SQL 终局。同一名玩家的同一局同时至多一条在途，冻结到期与预留 / 待退银两复核共用；回答在逻辑线程上恰好交给发起的那一方一次
     * （null = 没问到）。
     *
     * @return false = 这一拍没有可等的查询（没发出去，或上一次迟迟没回、已按丢失摘掉登记），调用方按「没问到」处理、下一拍再问；
     *         上一次还在途也回 true，什么都不用做
     */
    private boolean queryTerminal(long playerId, long battleId, Consumer<BattleTerminalVerdict> onAnswer) {
        TerminalQueryKey key = new TerminalQueryKey(playerId, battleId);
        long nowNanos = clock.nanoTime();
        TerminalQueryInFlight previous = terminalQueries.get(key);
        if (previous != null) {
            if (nowNanos - previous.sentAtNanos() <= TERMINAL_QUERY_LOST_AFTER_NANOS) {
                return true;
            }
            terminalQueries.remove(key);
            metrics.freezeEvent(FreezeEvent.QUERY_LOST);
            log.error("battle terminal query never completed, treated as unknown player={} battle_id={}", Long.toUnsignedString(playerId),
                    Long.toUnsignedString(battleId));
            return false;
        }
        TerminalQueryInFlight query = new TerminalQueryInFlight(++terminalQuerySeq, nowNanos);
        terminalQueries.put(key, query);
        CompletableFuture<BattleTerminalVerdict> answer;
        try {
            answer = terminalReviewer.queryTerminalVerdict(battleId);
        } catch (RuntimeException e) {
            terminalQueries.remove(key, query);
            log.warn("battle terminal query not sent player={} battle_id={}", Long.toUnsignedString(playerId),
                    Long.toUnsignedString(battleId), e);
            return false;
        }
        onLogic(answer, (verdict, error) -> {
            // 只摘自己那条登记：判丢失之后可能已经发了新的一次
            terminalQueries.remove(key, query);
            if (error != null) {
                metrics.terminalQueryUnknown();
                log.warn("battle terminal query failed player={} battle_id={}: {}", Long.toUnsignedString(playerId),
                        Long.toUnsignedString(battleId), error.toString());
            }
            onAnswer.accept(error != null ? null : verdict);
        });
        return true;
    }

    /**
     * 冻结已经不在、道具预留或预扣的战书银两还在的旧局（续冻到上限、备战到期、重登时锁已过期、离线时被取消、取消没送到在线实例），过了复核时刻按
     * SQL 终局收尾。同一局的两样合成一次查询，一个回答同时收尾：在途查询按局去重，分开问的话后问的那样永远拿不到回答。
     * 这一局的冻结还挂着时归冻结到期那条路（{@link #reviewExpiredFighting}）。
     */
    private void reviewHoldsAndFee(ScenePlayer player, long now) {
        long feeBattleId = player.jianghu().getPendingSilverFeeBattleId();
        if (terminalReviewer == null || player.frozen() || player.battleReservations().isEmpty() && feeBattleId == 0) {
            return;
        }
        Map<Long, Long> reviewAfterByBattle = new HashMap<>();
        for (com.game.scene.player.BattleReservationBook.Entry entry : player.battleReservations().entries()) {
            reviewAfterByBattle.put(entry.battleId(), entry.freezeDeadlineMs());
        }
        if (feeBattleId != 0) {
            reviewAfterByBattle.merge(feeBattleId, player.jianghu().getPendingSilverFeeReviewAfterMs(), Math::min);
        }
        BattleFreeze freeze = player.battle().freeze();
        if (freeze != null) {
            reviewAfterByBattle.remove(freeze.battleId());
        }
        reviewAfterByBattle.forEach((battleId, reviewAfterMs) -> {
            if (reviewAfterMs < now) {
                reviewHoldAndFee(player, battleId, reviewAfterMs, now);
            }
        });
    }

    private void reviewHoldAndFee(ScenePlayer player, long battleId, long reviewAfterMs, long now) {
        long playerId = player.playerId();
        boolean holdsFee = player.jianghu().getPendingSilverFeeBattleId() == battleId;
        // 玩家这时能正常游戏，只是带进这一局的道具动不了、预扣的银两也没退：没有上限，越过续冻上限之后每 10 分钟告警一次
        long overdueMs = now - BattleFreeze.MAX_FIGHTING_EXTEND_MS - reviewAfterMs;
        if (overdueMs > 0 && overdueMs % OVERDUE_LOG_EVERY_MS < BattleRedis.REAPER_INTERVAL.toMillis()) {
            if (player.battleReservations().has(battleId)) {
                metrics.freezeEvent(FreezeEvent.ITEM_HOLD_OVERDUE);
                log.error("battle items still held, no settlement applied here player={} battle_id={} review_after_ms={}",
                        Long.toUnsignedString(playerId), Long.toUnsignedString(battleId), reviewAfterMs);
            }
            if (holdsFee) {
                metrics.freezeEvent(FreezeEvent.DUEL_FEE_OVERDUE);
                log.error("jianghu duel silver fee still pending, battle terminal not settled here player={} battle_id={} review_after_ms={}",
                        Long.toUnsignedString(playerId), Long.toUnsignedString(battleId), reviewAfterMs);
            }
        }
        if (settlementAppliedHere(player, battleId)) {
            // 结算应用时本该同帧释放，已应用就没有要从预留里扣的了。待退银两不能照办：作废结算的退款可能没入成账，要等终局回答
            releaseItemHold(player, battleId, "applied_here");
        }
        if (player.battleReservations().has(battleId) || holdsFee) {
            queryTerminal(playerId, battleId, verdict -> onHoldAndFeeVerdict(playerId, battleId, verdict));
        }
    }

    private void onHoldAndFeeVerdict(long playerId, long battleId, BattleTerminalVerdict verdict) {
        ScenePlayer player = world.playerById(playerId);
        if (player == null || player.frozen() || verdict == null) {
            // 预留与待退标记都在他的存档里：下一拍、或下次加载之后再复核
            return;
        }
        BattleFreeze freeze = player.battle().freeze();
        if (freeze != null && freeze.battleId() == battleId) {
            // 回答在途期间这一局的冻结又挂上了（迟到的确认 / 按锁重建）：归冻结那条路
            return;
        }
        if (verdict.noSettlementWillCome()) {
            releaseItemHold(player, battleId, verdict.name());
            refundDuelFee(player, battleId, verdict.name());
        } else if (verdict == BattleTerminalVerdict.COMPLETE && settlementAppliedHere(player, battleId)
                && jianghuService != null && jianghuService.consumePendingSilverFee(player, battleId)) {
            // 结算应用过而标记还在只可能是缺陷：按已消耗清掉、不退，计数叫人核对
            metrics.duelFeeConsumed();
            world.requestKeyProgressSave(player);
        }
    }

    /**
     * FIGHTING 到期：先问这一局的 SQL 终局（基线 {@code ResolveExpiredFightingFreeze}）。
     * <ul>
     *   <li>结算已在本实例应用过 → 解冻，不必问；</li>
     *   <li>越过续冻上限 → 告警并解冻，也不再问。道具预留与待退银两留着：结算仍可能晚到，到了从预留里扣，否则由 {@link #reviewHoldsAndFee} 收尾；</li>
     *   <li>其余看回答（{@link #onExpiredFightingVerdict}）。</li>
     * </ul>
     */
    private void reviewExpiredFighting(ScenePlayer player, BattleFreeze freeze, long now) {
        long playerId = player.playerId();
        long battleId = freeze.battleId();
        if (settlementAppliedHere(player, battleId)) {
            releaseExpiredFighting(player, freeze);
            releaseItemHold(player, battleId, "applied_here");
            return;
        }
        if (now > BattleFreeze.fightingHoldDeadlineMs(freeze.deadlineMs())) {
            terminalQueries.remove(new TerminalQueryKey(playerId, battleId));
            metrics.freezeEvent(FreezeEvent.CAP_REACHED);
            log.error("battle freeze held up to the cap without a settlement, releasing the freeze only player={} battle_id={} deadline_ms={}",
                    Long.toUnsignedString(playerId), Long.toUnsignedString(battleId), freeze.deadlineMs());
            releaseExpiredFighting(player, freeze);
            return;
        }
        if (!queryTerminal(playerId, battleId, verdict -> onExpiredFightingVerdict(playerId, battleId, verdict))) {
            onExpiredFightingVerdict(playerId, battleId, null);
        }
    }

    /** 不会再有结算 → 解冻，连同道具预留、预扣的银两一起收尾；结算可能还会来（含没问到）→ 续冻一拍、把锁续到上限。 */
    private void onExpiredFightingVerdict(long playerId, long battleId, BattleTerminalVerdict verdict) {
        ScenePlayer player = world.playerById(playerId);
        BattleFreeze freeze = player == null ? null : player.battle().freeze();
        if (freeze == null || freeze.battleId() != battleId || freeze.phase() == Phase.PREPARING) {
            // 查询在途期间他离开了本节点、结算到了，或已在下一局
            return;
        }
        if (verdict != null && verdict.noSettlementWillCome()) {
            log.warn("battle freeze expired and no settlement will arrive, releasing player={} battle_id={} terminal={}",
                    Long.toUnsignedString(playerId), Long.toUnsignedString(battleId), verdict);
            releaseExpiredFighting(player, freeze);
            releaseItemHold(player, battleId, verdict.name());
            refundDuelFee(player, battleId, verdict.name());
            return;
        }
        metrics.freezeEvent(verdict == null ? FreezeEvent.HELD_UNKNOWN
                : verdict == BattleTerminalVerdict.COMPLETE ? FreezeEvent.HELD_COMPLETE : FreezeEvent.HELD_PENDING);
        log.warn("battle freeze expired but a settlement may still arrive, held for another tick player={} battle_id={} terminal={}",
                Long.toUnsignedString(playerId), Long.toUnsignedString(battleId), verdict == null ? "unknown" : verdict);
        // 确认时锁已经写到同一个上限，这里补的是那次续期没落地、或按锁重建时 TTL 偏短；脚本只延长不缩短
        onLogic(locks.hold(playerId, battleId, BattleRedis.lockTtlSec(freeze.lockDeadlineMs(), clock.epochMillis())),
                (ignored, error) -> logScriptError("extend battle lock while held", playerId, battleId, error));
    }

    private void releaseExpiredFighting(ScenePlayer player, BattleFreeze freeze) {
        clearFreeze(player, LockAction.DELETE_IF_MATCH);
        if (festivalBeastService != null) {
            festivalBeastService.onBattlePrepareCancelledOrVoid(world, player, freeze.battleId());
        }
        metrics.freezeExpired(SceneBattleMetrics.Phase.FIGHTING);
    }

    /** FIGHTING 的到期处理。没接 match 终局复核的装配（测试、单机）退回只看 Redis 待结算记录的旧规则：判废前先读一次本局记录（D21）。 */
    private void reapFighting(ScenePlayer player, BattleFreeze freeze, long now) {
        long deadline = freeze.effectiveDeadlineMs();
        if (terminalReviewer != null) {
            if (now > deadline) {
                reviewExpiredFighting(player, freeze, now);
            }
            return;
        }
        if (now > deadline + BattleRedis.LOCK_EXTRA_TTL_SEC * 1000) {
            // 有效期限 + 60 s 仍读不到本局记录：不读、直接判废
            releaseExpiredFighting(player, freeze);
            metrics.rescue(Rescue.GAVE_UP);
            log.warn("战斗期限 + 终局宽限 + 投递余量 + 60 s 仍未结算，判废 player={} battle_id={} deadline={}",
                    Long.toUnsignedString(player.playerId()), Long.toUnsignedString(freeze.battleId()), freeze.deadlineMs());
            return;
        }
        if (now <= deadline + BattleRedis.FIGHTING_EXPIRY_GRACE.toMillis() || freeze.rescuing()) {
            return;
        }
        // D21：过了有效期限的宽限，判废前先读本局记录
        freeze.setRescuing(true);
        long playerId = player.playerId();
        long playerInstanceId = player.instanceId();
        long ownerEpoch = player.ownerEpoch();
        long freezeId = freeze.freezeId();
        long battleId = freeze.battleId();
        onLogic(locks.readSettlement(playerId, battleId), (bytes, error) -> onRescueRead(playerId, playerInstanceId, ownerEpoch, freezeId, bytes, error));
    }

    private void onRescueRead(long playerId, long playerInstanceId, long ownerEpoch, long freezeId, byte[] bytes, Throwable error) {
        ScenePlayer player = world.playerById(playerId);
        BattleFreeze freeze = player == null ? null : player.battle().freeze();
        if (player == null || player.instanceId() != playerInstanceId || player.ownerEpoch() != ownerEpoch
                || freeze == null || freeze.freezeId() != freezeId) {
            return;
        }
        freeze.setRescuing(false);
        if (error != null) {
            // 读出错不判废（判废删锁后随后到达的重投会被 DISCARDED 并销账），下一轮再读
            metrics.rescue(Rescue.ERROR);
            log.warn("rescue 读本局记录出错，下一轮再读 player={} battle_id={}: {}", Long.toUnsignedString(playerId),
                    Long.toUnsignedString(freeze.battleId()), error.toString());
            return;
        }
        BattleSettlementData settlement = bytes == null ? null : parseRecord(bytes);
        if (settlement == null || settlement.getBattleId() != freeze.battleId() || settlement.getPlayerId() != playerId) {
            voidFighting(player, freeze, Rescue.MISS);
            return;
        }
        if (player.battle().recovery() != Recovery.READY || player.frozen()) {
            metrics.settlement(SettlementPath.RESCUE, player.frozen() ? SettlementResult.DEFERRED_FROZEN
                    : SettlementResult.DEFERRED_RECOVERING);
            voidFighting(player, freeze, Rescue.DEFERRED);
            return;
        }
        Result result = applyAndFinish(player, settlement, SettlementPath.RESCUE, AckTrigger.APPLY);
        switch (result.outcome()) {
            case APPLIED -> metrics.rescue(Rescue.APPLIED);
            case ALREADY_APPLIED -> metrics.rescue(Rescue.ALREADY_APPLIED);
            // DEFERRED：记录留在 Redis，由进场恢复按局序补应用
            case DEFERRED -> voidFighting(player, freeze, Rescue.DEFERRED);
            case DISCARDED -> voidFighting(player, freeze, Rescue.MISS);
        }
    }

    private void voidFighting(ScenePlayer player, BattleFreeze freeze, Rescue reason) {
        if (player.battle().freeze() != freeze) {
            return;
        }
        releaseExpiredFighting(player, freeze);
        metrics.rescue(reason);
        log.info("战斗有效期限（期限 + 终局宽限 + 投递余量）+ 宽限已过、没有可应用的本局记录（{}），判废 player={} battle_id={}", reason,
                Long.toUnsignedString(player.playerId()), Long.toUnsignedString(freeze.battleId()));
    }

    // ================================================================== 结算到达（§7.10）

    /**
     * 结算投递（逻辑线程）。实例核对与解析在提供方（Dubbo 线程）上已做；这里从第 2 步的语义检查起。
     *
     * @param envelopePlayerId 信封里的 player_id（必须与结算里的相同）
     */
    public CompletableFuture<SceneBattleReply> deliver(long envelopePlayerId, BattleSettlementData settlement) {
        long playerId = settlement.getPlayerId();
        long battleId = settlement.getBattleId();
        if (playerId == 0 || battleId == 0 || envelopePlayerId != playerId) {
            metrics.settlement(SettlementPath.ONLINE, SettlementResult.DISCARDED_INVALID);
            log.error("结算投递非法，丢弃（不销账） envelope_player={} player={} battle_id={}", Long.toUnsignedString(envelopePlayerId),
                    Long.toUnsignedString(playerId), Long.toUnsignedString(battleId));
            return completed(reply(SceneBattleStatus.SCENE_BATTLE_HANDLED, SettlementDisposition.SETTLEMENT_DISCARDED));
        }
        ScenePlayer player = world.playerById(playerId);
        if (player == null) {
            // Java 没有「退出中」：离场同步移除、写回已带账本；battle 下一轮按位置重新解析（离线时由 ACK_IF_SUPERSEDED 判取代，D17）
            metrics.settlement(SettlementPath.ONLINE, SettlementResult.NOT_HERE);
            return completed(reply(SceneBattleStatus.SCENE_BATTLE_NOT_HERE, SettlementDisposition.SETTLEMENT_DISPOSITION_UNSPECIFIED));
        }
        if (player.battle().recovery() != Recovery.READY) {
            metrics.settlement(SettlementPath.ONLINE, SettlementResult.DEFERRED_RECOVERING);
            return completed(deferred());
        }
        if (player.frozen()) {
            metrics.settlement(SettlementPath.ONLINE, SettlementResult.DEFERRED_FROZEN);
            return completed(deferred());
        }
        BattleFreeze freeze = player.battle().freeze();
        if (freeze != null && freeze.battleId() != battleId) {
            // 玩家已在下一局（J12）：丢弃并销账
            metrics.settlement(SettlementPath.ONLINE, SettlementResult.DISCARDED_MISMATCH);
            log.warn("结算的局与当前冻结不符，丢弃并销账 player={} battle_id={} 冻结={}", Long.toUnsignedString(playerId),
                    Long.toUnsignedString(battleId), Long.toUnsignedString(freeze.battleId()));
            writeOff(player, battleId, AckTrigger.DISCARD);
            return completed(reply(SceneBattleStatus.SCENE_BATTLE_HANDLED, SettlementDisposition.SETTLEMENT_DISCARDED));
        }
        if (freeze != null) {
            return completed(toReply(applyAndFinish(player, settlement, SettlementPath.ONLINE, AckTrigger.APPLY)));
        }
        // 没有冻结：按锁（第 7 步）。应答等读锁结局；回调出错 / 逻辑线程已停 → 应答异常完成（= 结局未知，battle 下一轮重投会命中账本；
        // 不异常完成的话提供方的在途名额永不归还，审计 STL-8）
        CompletableFuture<SceneBattleReply> reply = new CompletableFuture<>();
        onLogic(locks.readLockBattleId(playerId), (lockBattle, error) -> {
            if (world.playerById(playerId) != player || player.battle().recovery() != Recovery.READY || player.frozen()) {
                metrics.settlement(SettlementPath.BY_LOCK, player.frozen() ? SettlementResult.DEFERRED_FROZEN
                        : SettlementResult.DEFERRED_RECOVERING);
                reply.complete(deferred());
                return;
            }
            if (error != null) {
                metrics.settlement(SettlementPath.BY_LOCK, SettlementResult.DEFERRED_LOCK_READ);
                log.warn("结算到达时读锁失败，延后 player={} battle_id={}: {}", Long.toUnsignedString(playerId),
                        Long.toUnsignedString(battleId), error.toString());
                reply.complete(deferred());
                return;
            }
            // 判定次序同规格 §7.10 第 7 步与基线（pb.cpp:1881-1904，审计 STL-9）：先看锁，再看回调时刻的冻结
            if (lockBattle == null || lockBattle != battleId) {
                // 锁不在或易主：这一局已作废（B14），丢弃并销账（回调时已有别的局的冻结也照销：ACK 只删 X 的记录，b ≠ X 的锁不动）
                metrics.settlement(SettlementPath.BY_LOCK, SettlementResult.DISCARDED_VOID);
                log.info("结算到达时没有冻结且锁不是本局（已作废），丢弃并销账 player={} battle_id={} 锁={}", Long.toUnsignedString(playerId),
                        Long.toUnsignedString(battleId), lockBattle == null ? "?" : Long.toUnsignedString(lockBattle));
                writeOff(player, battleId, AckTrigger.DISCARD);
                reply.complete(reply(SceneBattleStatus.SCENE_BATTLE_HANDLED, SettlementDisposition.SETTLEMENT_DISCARDED));
                return;
            }
            BattleFreeze now = player.battle().freeze();
            if (now != null && now.battleId() != battleId) {
                // 锁读到的是本局，但回调时已有别的局的冻结：丢弃，不销账（同 pb.cpp:1898-1904）
                metrics.settlement(SettlementPath.BY_LOCK, SettlementResult.DISCARDED_MISMATCH);
                reply.complete(reply(SceneBattleStatus.SCENE_BATTLE_HANDLED, SettlementDisposition.SETTLEMENT_DISCARDED));
                return;
            }
            reply.complete(toReply(applyAndFinish(player, settlement, now != null ? SettlementPath.ONLINE : SettlementPath.BY_LOCK,
                    AckTrigger.APPLY)));
        }, reply::completeExceptionally);
        return reply;
    }

    /**
     * 应用并收尾（§7.10 第 9 步）：APPLIED / ALREADY_APPLIED → HOLD(X) → 冻结是这一局就解冻（锁留着）→ 销账 → 本次新应用才推 150；
     * DEFERRED 原样（冻结保留）；DISCARDED（归属不符）不销账。
     *
     * <p><b>全部应用路径（online / by_lock / login / rescue）的唯一收口</b>，所以过期读在这里统一兜住（审计 FRZ-1）：本实例已为这一局发出过销账
     * （{@link PlayerBattle#writtenOff}）→ 带它回来的那份读（恢复读的快照、读锁、rescue 读）早于那次销账，或者这一局是本实例决定丢弃的——
     * 账本可能已经 forget，不能再靠账本去重——<b>不调应用</b>，按 ALREADY_APPLIED 收尾（不推 150；再销一次账把可能残留的记录 / 锁清掉）。
     */
    private Result applyAndFinish(ScenePlayer player, BattleSettlementData settlement, SettlementPath path, AckTrigger trigger) {
        long playerId = player.playerId();
        long battleId = settlement.getBattleId();
        Result result;
        if (player.battle().writtenOff(battleId) && !player.battleLedger().has(battleId)) {
            log.warn("已销账的局又被读到（过期快照 / 迟到的读），按已应用处理、不再应用 player={} battle_id={} path={}",
                    Long.toUnsignedString(playerId), Long.toUnsignedString(battleId), path);
            result = Result.ALREADY;
        } else {
            result = settlements.apply(world, player, settlement);
        }
        metrics.settlement(path, result.reason());
        if (result.outcome() == Outcome.APPLIED || result.outcome() == Outcome.ALREADY_APPLIED) {
            // 锁留到落盘：先 HOLD 再摘冻结；ACK 与放锁同一段 Lua
            onLogic(locks.hold(playerId, battleId, BattleRedis.LOCK_HOLD_AFTER_APPLY_SEC),
                    (r, e) -> logScriptError("结算后续锁", playerId, battleId, e));
            BattleFreeze freeze = player.battle().freeze();
            if (freeze != null && freeze.battleId() == battleId) {
                clearFreeze(player, LockAction.KEEP_LOCK);
            }
            writeOff(player, battleId, trigger);
            if (result.outcome() == Outcome.APPLIED) {
                // 184（有宝宝条目时，应用里已推）→ 150，同一条 gate 链路 FIFO；账本命中的不推（B9）
                world.sendTo(player, push(battleEndId, buildBattleEndPush(player, battleId, settlement)));
            }
        }
        return result;
    }

    private static SceneBattleReply toReply(Result result) {
        return switch (result.outcome()) {
            case APPLIED -> reply(SceneBattleStatus.SCENE_BATTLE_HANDLED, SettlementDisposition.SETTLEMENT_APPLIED);
            case ALREADY_APPLIED -> reply(SceneBattleStatus.SCENE_BATTLE_HANDLED, SettlementDisposition.SETTLEMENT_ALREADY_APPLIED);
            case DEFERRED -> deferred();
            case DISCARDED -> reply(SceneBattleStatus.SCENE_BATTLE_HANDLED, SettlementDisposition.SETTLEMENT_DISCARDED);
        };
    }

    private static SceneBattleReply deferred() {
        return reply(SceneBattleStatus.SCENE_BATTLE_DEFERRED, SettlementDisposition.SETTLEMENT_DISPOSITION_UNSPECIFIED);
    }

    private static SceneBattleReply reply(SceneBattleStatus status, SettlementDisposition disposition) {
        return SceneBattleReply.newBuilder().setStatus(status).setSettlement(disposition).build();
    }

    // ================================================================== 销账（§7.12）

    /**
     * 销账唯一入口（基线 {@code AckSettlementPending} 的 1、2 条）：账本没有 X → 立即 ACK（判废或重复投递）；有且已落盘 → ACK；
     * 有但没落盘 → 压一次存盘，等落盘回调（{@link #onPersisted}）或 reaper 再判。
     */
    void writeOff(ScenePlayer player, long battleId, AckTrigger trigger) {
        BattleLedger ledger = player.battleLedger();
        boolean recorded = ledger.invalidReason() == null && ledger.has(battleId);
        if (recorded && !BattleLedger.persistedHas(player.persistedState(), battleId)) {
            SceneWorld.SaveRequest save = world.requestSave(player);
            metrics.ack(trigger, AckResult.DEFERRED);
            if (save == SceneWorld.SaveRequest.UNCHANGED) {
                // 没写 = 内存与落库快照相同，条目既然在内存里就必然也在快照里：比对或快照维护有 bug
                log.error("战斗账本条目不在落库快照里，但存盘因与快照相同被跳过 player={} battle_id={}",
                        Long.toUnsignedString(player.playerId()), Long.toUnsignedString(battleId));
            }
            return;
        }
        ack(player, battleId, trigger);
    }

    private void ack(ScenePlayer player, long battleId, AckTrigger trigger) {
        long playerId = player.playerId();
        // 发出销账的那一刻就记下（不等结局）：此后任何一条读把这一局带回来都不再应用（见 applyAndFinish）。脚本失败也不撤：
        // 账本里有的条目照旧由账本挡着并重试销账；账本里没有的是本实例决定丢弃的局，同样不该再应用
        player.battle().markWrittenOff(battleId);
        onLogic(locks.ack(playerId, battleId), (bits, error) -> {
            if (error != null) {
                // 账本条目保留，落盘回调 / reaper / 进场重试
                metrics.ack(trigger, AckResult.ERROR);
                log.warn("销账脚本失败（账本条目保留，稍后重试） player={} battle_id={}: {}", Long.toUnsignedString(playerId),
                        Long.toUnsignedString(battleId), error.toString());
                return;
            }
            long r = bits == null ? 0 : bits;
            metrics.ack(trigger, r == 0 ? AckResult.NOT_OURS : AckResult.RELEASED);
            ScenePlayer current = world.playerById(playerId);
            if (current != player) {
                // 发起这次销账的实例已经不在（离场，或同 epoch 重进换成了新实例）：不动旧实例的账本。但锁确实是这一次放掉的（位 2）时，
                // 「放锁后补一次组队跟随」不能跟着旧实例一起丢——新实例进场时那次跟随检查读到的还是这把锁、已经放弃，它自己随后的销账只会回 0，
                // 再没有别的触发点。对现任实例补一次（它有战斗冻结时不补：解冻时自会再查）
                if ((r & 2) != 0 && current != null && !current.inBattle()) {
                    teamFollow.onBattleFreezeCleared(world, current);
                }
                return;
            }
            if (!player.frozen()) {
                // FREEZING 时不改账本（冻结中玩家的可变状态必须与冻结快照一致）：条目随冻结快照交给下一个持有者
                player.battleLedger().forget(battleId);
            }
            if ((r & 2) != 0 && !player.inBattle()) {
                // 锁确实被这次删掉：补一次组队跟随（次序由 future 链保证，不依赖连接 FIFO）
                teamFollow.onBattleFreezeCleared(world, player);
            }
        });
    }

    @Override
    public void onPersisted(SceneWorld w, ScenePlayer player) {
        finishPersistedInbox(player);
        BattleLedger ledger = player.battleLedger();
        if (ledger.invalidReason() != null || ledger.size() == 0) {
            return;
        }
        boolean pending = false;
        for (long battleId : ledger.battleIds()) {
            if (BattleLedger.persistedHas(player.persistedState(), battleId)) {
                ack(player, battleId, AckTrigger.PERSISTED);
            } else {
                pending = true;
            }
        }
        if (pending) {
            // 还有不 durable 的（在这次快照之后才登记的）：再压一次；只在 SAVED 时链式重存，FAILED 交给 reaper
            world.requestSave(player);
        }
    }

    private void finishPersistedInbox(ScenePlayer player) {
        var saved=player.persistedState();
        if(saved==null||!saved.hasInboxLedger()||world.playerById(player.playerId())!=player||player.frozen())return;
        int domain=com.game.proto.player_inbox.PlayerInboxDomain.PLAYER_INBOX_DOMAIN_SCENE_BATTLE_SETTLEMENT_VALUE;
        for(var cursor:saved.getInboxLedger().getCursorsList())if(cursor.getDomain()==domain){
            for(var decision:cursor.getRecentList()){
                if(decision.getMsgType()!=com.game.proto.player_inbox.PlayerInboxMessageType.PLAYER_INBOX_MSG_BATTLE_SETTLEMENT_VALUE
                        ||decision.getOutcome()!=com.game.proto.player_inbox.PlayerInboxOutcome.PLAYER_INBOX_OUTCOME_APPLIED_VALUE)continue;
                var freeze=player.battle().freeze();
                if(freeze!=null&&freeze.battleId()==decision.getRequestId())clearFreeze(player,LockAction.DELETE_IF_MATCH);
                var notification=inboxNotifications.get(player);
                if(notification!=null&&notification.getBattleId()==decision.getRequestId()){
                    inboxNotifications.remove(player);
                    world.sendTo(player, push(battleEndId,
                            buildBattleEndPush(player, notification.getBattleId(), notification)));
                    var recorded = player.battleResults().findByBattleId(notification.getBattleId());
                    if (recorded != null) {
                        boolean leveledUp = Integer.compareUnsigned(recorded.getLevelAfter(), recorded.getLevelBefore()) > 0;
                        if (attributeService != null && notifyAttributePanelChanged != 0
                                && (recorded.getExpGain() != 0L || leveledUp)) {
                            world.sendTo(player, push(notifyAttributePanelChanged,
                                    com.game.proto.AttributePanelChangedS2C.newBuilder()
                                            .setPanel(attributeService.buildPanel(player))
                                            .build()));
                        }
                        if (notifyPetListChanged != 0 && leveledUp) {
                            world.sendTo(player, push(notifyPetListChanged,
                                    com.game.proto.PetListChangedS2C.newBuilder()
                                            .setPets(pets.buildList(player))
                                            .build()));
                        }
                    }
                }
            }
        }
    }

    private static BattleEndS2C buildBattleEndPush(ScenePlayer player, long battleId, BattleSettlementData settlement) {
        var recorded = player.battleResults().findByBattleId(battleId);
        BattleEndS2C.Builder endPush = BattleEndS2C.newBuilder()
                .setBattleId(battleId)
                .setOutcome(settlement.getOutcome())
                .setSettlement(settlement);
        if (recorded != null) {
            endPush.setItemsMailed(recorded.getItemsMailed())
                    .setMaterialCreditUnitsAdded(recorded.getMaterialCreditUnitsAdded())
                    .setMaterialTradableUnitsAdded(recorded.getMaterialTradableUnitsAdded())
                    .setMaterialPvpLossIneligible(recorded.getMaterialPvpLossIneligible())
                    .setSeasonSealPointsAdded(recorded.getSeasonSealPointsAdded())
                    .setSeasonSealProgressAfter(recorded.getSeasonSealProgressAfter())
                    .setSeasonSealMaxPoints(recorded.getSeasonSealMaxPoints())
                    .setSeasonHonorNewlyUnlocked(recorded.getSeasonHonorNewlyUnlocked())
                    .setRetroHonorSeasonId(recorded.getRetroHonorSeasonId())
                    .setRetroHonorPointsAdded(recorded.getRetroHonorPointsAdded())
                    .setRetroHonorProgressAfter(recorded.getRetroHonorProgressAfter())
                    .setRetroHonorMaxPoints(recorded.getRetroHonorMaxPoints())
                    .setRetroHonorNewlyUnlocked(recorded.getRetroHonorNewlyUnlocked())
                    .setLevelBefore(recorded.getLevelBefore())
                    .setLevelAfter(recorded.getLevelAfter())
                    .setExpGain(recorded.getExpGain())
                    .setTotalExpAfter(recorded.getTotalExpAfter())
                    .setNextLevelTotalExp(recorded.getNextLevelTotalExp())
                    .setBattleSilverDiminished(recorded.getBattleSilverDiminished());
            long silverGain = 0L;
            for (var c : recorded.getCurrenciesList()) {
                if (c.getCurrencyType() == com.game.scene.player.Wallet.GOLD) {
                    silverGain += c.getAmount();
                }
            }
            if (silverGain != 0L) {
                endPush.setSilverGain(silverGain);
            }
            if (recorded.getSeasonId() != 0) {
                endPush.setSeasonId(recorded.getSeasonId());
            }
            if (recorded.getFestivalActivityInstanceId() != 0) {
                endPush.setFestivalBeastSettlement(com.game.proto.FestivalBeastSettlementSummary.newBuilder()
                        .setActivityInstanceId(recorded.getFestivalActivityInstanceId())
                        .setRewardIdentity(recorded.getFestivalRewardIdentity())
                        .setWinsBefore(recorded.getFestivalWinsBefore())
                        .setWinsAfter(recorded.getFestivalWinsAfter())
                        .setRequiredWins(recorded.getFestivalRequiredWins())
                        .setNewlyEligible(recorded.getFestivalNewlyEligible())
                        .setMaterialUnitsAdded(recorded.getMaterialCreditUnitsAdded())
                        .setMaterialTradableUnitsAdded(recorded.getMaterialTradableUnitsAdded())
                        .setMaterialAvailableUnitsAfter(recorded.getMaterialAvailableUnitsAfter())
                        .setMaterialEarnableRemainingAfter(recorded.getMaterialEarnableRemainingAfter()));
            }
        } else if (settlement.getSeasonId() != 0) {
            endPush.setSeasonId(settlement.getSeasonId());
        }
        return endPush.build();
    }
    /** 这一局的结算是否已在本实例应用过（含还没落盘的）。收件箱只认 APPLIED：REJECTED / SKIPPED 在战斗结算域里都不是终局。 */
    private static boolean settlementAppliedHere(ScenePlayer player, long battleId) {
        BattleLedger ledger = player.battleLedger();
        return ledger.invalidReason() == null && ledger.has(battleId) || player.battle().writtenOff(battleId)
                || inboxApplied(player.inboxLedger().toState(), battleId);
    }

    private static boolean inboxPersistedApplied(ScenePlayer player, long battleId) {
        var state = player.persistedState();
        return state != null && inboxApplied(state.getInboxLedger(), battleId);
    }

    private static boolean inboxApplied(com.game.player.store.state.InboxLedgerState ledger, long battleId) {
        for(var cursor:ledger.getCursorsList())
            if(cursor.getDomain()==com.game.proto.player_inbox.PlayerInboxDomain.PLAYER_INBOX_DOMAIN_SCENE_BATTLE_SETTLEMENT_VALUE)
                for(var row:cursor.getRecentList())if(row.getRequestId()==battleId
                        &&row.getMsgType()==com.game.proto.player_inbox.PlayerInboxMessageType.PLAYER_INBOX_MSG_BATTLE_SETTLEMENT_VALUE
                        &&row.getOutcome()==com.game.proto.player_inbox.PlayerInboxOutcome.PLAYER_INBOX_OUTCOME_APPLIED_VALUE)return true;
        return false;
    }

    // ================================================================== 解冻与工具

    /**
     * 解冻的唯一入口（基线 {@code RemoveInBattleComp} / {@code ClearBattleFreeze}）：摘掉冻结；{@code DELETE_PREPARING}（只删备战锁）/
     * {@code DELETE_IF_MATCH}（reaper 判废，不看 s）→ 发条件删锁，<b>删完</b>（回到逻辑线程、仍无冻结）补一次组队跟随——解冻的这个实例还在就补给它；
     * 实例已换（离场 / 同 epoch 重进）时，锁确实是这一次删掉的才补给现任实例（{@link #followCurrentIfLockDeleted}）；
     * {@code KEEP_LOCK} → 立即补（锁还在，跟随链读到锁会放弃，锁真正放掉时由销账回调补）。
     * {@code DELETE_PREPARING} 的删除有了结局时，现任实例上按这把锁重建出来的备战冻结一并摘掉（{@link #dropPreparingRebuiltFromLock}）。
     *
     * @return 删锁完成（KEEP_LOCK / 本来就没有冻结时立即完成）。删锁回调出错、逻辑线程已停也照常完成——解冻在返回前已经生效（审计 STL-8）
     */
    CompletableFuture<Void> clearFreeze(ScenePlayer player, LockAction action) {
        BattleFreeze freeze = player.battle().freeze();
        if (freeze == null) {
            return CompletableFuture.completedFuture(null);
        }
        player.battle().setFreeze(null);
        if (world != null) {
            // 收件箱：之前因为战斗延后的检查立即重查（解冻在这一刻已生效，不等删锁的结局）
            world.battleFreezeCleared(player);
        }
        if (action == LockAction.KEEP_LOCK) {
            teamFollow.onBattleFreezeCleared(world, player);
            return CompletableFuture.completedFuture(null);
        }
        long playerId = player.playerId();
        long battleId = freeze.battleId();
        CompletableFuture<Void> done = new CompletableFuture<>();
        CompletableFuture<Long> deletion = action == LockAction.DELETE_PREPARING
                ? locks.deletePreparingIfMatch(playerId, battleId) : locks.deleteIfMatch(playerId, battleId);
        onLogic(deletion, (r, error) -> {
            try {
                logScriptError("解冻删锁", playerId, battleId, error);
                boolean dropped = false;
                if (action == LockAction.DELETE_PREPARING) {
                    if (error == null && r != null && r == BattleRedis.PREPARING_DELETE_FIGHTING) {
                        // 删除排到了确认之后：锁已标 F（迟到确认会据此重建 FIGHTING），留着
                        log.info("解冻时锁已被确认标成 F，保留 player={} battle_id={}", Long.toUnsignedString(playerId),
                                Long.toUnsignedString(battleId));
                    }
                    // 删锁在途期间，现任实例（多半是同 epoch 重进的新实例）可能已按这把还没删掉的锁重建了备战冻结
                    dropped = dropPreparingRebuiltFromLock(playerId, battleId, r, error);
                }
                if (dropped) {
                    // 那次解冻已经给现任实例补过跟随，不重复补
                    return;
                }
                if (world.playerById(playerId) == player) {
                    // 解冻的这个实例还在：删锁有了结局就补（不看删没删到——这是它解冻之后的第一次检查，锁还留着的话跟随链读到锁自己放弃）
                    if (!player.inBattle()) {
                        teamFollow.onBattleFreezeCleared(world, player);
                    }
                } else {
                    // 实例已换（离场，或同 epoch 重进换成了新实例）：「删完补一次」不能跟着旧实例一起丢，锁确实是这一次删掉的就落到现任实例上
                    followCurrentIfLockDeleted(playerId, r, error);
                }
            } finally {
                done.complete(null);
            }
        }, aborted -> done.complete(null));
        return done;
    }

    /**
     * 发一次「只删备战锁」，结局回来后顺带收拾按这把锁重建出来的备战冻结（{@link #dropPreparingRebuiltFromLock}）；没有冻结可摘而锁确实删掉了，
     * 给现任实例补一次组队跟随（{@link #followCurrentIfLockDeleted}）。不挂应答的调用点用它。
     */
    private void deletePreparingLock(long playerId, long battleId, String what) {
        onLogic(locks.deletePreparingIfMatch(playerId, battleId), (r, error) -> {
            logScriptError(what, playerId, battleId, error);
            if (!dropPreparingRebuiltFromLock(playerId, battleId, r, error)) {
                followCurrentIfLockDeleted(playerId, r, error);
            }
        });
    }

    /**
     * 本节点发出的一次删锁（只删备战锁 / reaper 判废 / 离线取消）有了结局（逻辑线程），而「删完补一次组队跟随」没有原主可落——发起它的实例已经换掉，
     * 或者这次删除本来就不跟着一次解冻（备战失败 / 过期后的尽力删锁、离线取消）：锁<b>确实是这一次删掉的</b>（三段脚本都以返回 1 表示），
     * 就对<b>现任实例</b>补一次；它有战斗冻结时不补（解冻时自会再查），已经不在本节点就没有人可补。
     *
     * <p>来由与销账回调里「位 2 而实例已换」那一支相同：这把锁被删掉之前，现任实例已经做过的跟随检查（进场那一次，或保留锁的解冻当场补的那一次）
     * 读到的还是它、已经放弃；若它的恢复读又排在删除之后（读不到锁、不重建冻结，{@link #dropPreparingRebuiltFromLock} 无冻结可摘），
     * 删完之后就再没有别的触发点，队员要等下一次跟随事件才归队。
     *
     * <p>只认返回 1：返回 0（锁不在 / 是别的局）、2（已确认开战、拒删）与出错都说明这一次没有删掉锁——此前的检查不是被这把锁挡下的，或者锁还留着，
     * 补了也是空跑。删除被 Redisson 重放（首发已删、重发回 0）时这一次补跟随会丢，与销账重放丢位 2 同一处已知残余，由下一次跟随事件兜住。
     */
    private void followCurrentIfLockDeleted(long playerId, Long result, Throwable error) {
        if (error != null || result == null || result != LOCK_DELETED) {
            return;
        }
        ScenePlayer current = world.playerById(playerId);
        if (current != null && !current.inBattle()) {
            teamFollow.onBattleFreezeCleared(world, current);
        }
    }

    /**
     * 本节点发出的一次「只删备战锁」（{@code X} 这一局）有了结局之后（逻辑线程）：<b>现任实例</b>上若挂着同一局、不是它自己备战的 PREPARING 冻结，一并摘掉。
     * 全部「只删备战锁」的调用点都经这里：备战写锁回调的过期分支 / 写锁出错后的尽力删锁 / 回调抛异常后的收尾（{@link #deletePreparingLock}），
     * 取消与延后取消的解冻删锁（{@link #clearFreeze} 的 {@code DELETE_PREPARING}），离线取消的 {@code CANCEL_OFFLINE}。
     *
     * <p>来由：删锁与备战写锁都是异步的，这把锁从写上到删掉之间可能被一次进场恢复读到——最常见的是同 epoch 重进（重连）：旧实例的备战写锁 / 取消删锁
     * 还在途，新实例的恢复读看到了这把备战锁，据此重建出 PREPARING 冻结（复核也命中），随后那条删除才执行。对 match 而言这一局对这名玩家已经作废
     * （备战回了 1004 / 1003，或是它自己发的取消），不会再有确认、也不会再有取消，留下的就是一把<b>没有锁</b>的冻结，要等备战期限由 reaper 摘。
     * 发起删除的旧回调认得的是旧实例（离线取消发出时根本没有实例），所以这里按 player_id 找现任实例（也可能就是原实例：它重跑进场恢复时读到了这把锁）。
     *
     * <p>只摘「按锁重建出来的备战冻结」，判据收得很紧：
     * <ul>
     *   <li>同一局（别的局的冻结与这把锁无关）；</li>
     *   <li>仍是 PREPARING（已升级 FIGHTING = 确认到了，这一局在打，不是我们能撤的）；</li>
     *   <li>{@code preparedHere == false}（现任实例自己备战出来的冻结对应的是它自己那次写锁，由它自己的回调收尾）；</li>
     *   <li>删除的结局不是「锁已标 F、拒删」（返回 2：确认已到，冻结等下一次补发确认升级）。删到了（1）、结局不明（出错 / 超时）、
     *       没有可删的（0：锁已不在或已是别的局，含「首发已删、Redisson 重发回 0」）都摘——三种情形下这个冻结都已经没有对应的备战锁可言。</li>
     * </ul>
     * 走与复核落空相同的撤销路径（{@code clearFreeze(KEEP_LOCK)} + {@code rebuilds{login, reverted}}）：不再发删除，当场给现任实例补一次组队跟随
     * （锁若因出错还留着，跟随链读到锁自己放弃）。
     *
     * @return 摘掉了一个冻结（此时已给现任实例补过组队跟随）
     */
    private boolean dropPreparingRebuiltFromLock(long playerId, long battleId, Long result, Throwable error) {
        if (error == null && result != null && result == BattleRedis.PREPARING_DELETE_FIGHTING) {
            return false;
        }
        ScenePlayer current = world.playerById(playerId);
        if (current == null) {
            return false;
        }
        BattleFreeze freeze = current.battle().freeze();
        if (freeze == null || freeze.battleId() != battleId || freeze.phase() != Phase.PREPARING || freeze.preparedHere()) {
            return false;
        }
        clearFreeze(current, LockAction.KEEP_LOCK);
        metrics.rebuild(RebuildReason.LOGIN, RebuildResult.REVERTED);
        log.info("备战锁已由本节点删除（或结局不明），摘掉现任实例上按它重建的备战冻结 player={} battle_id={} 删锁结局={}",
                Long.toUnsignedString(playerId), Long.toUnsignedString(battleId), error != null ? error.toString() : result);
        return true;
    }

    /** 挂上一个冻结（迟到确认 / 进场恢复）：同时停步（移动上行此后被丢弃，旧速度不能继续外推）。 */
    private void attachFreeze(ScenePlayer player, BattleFreeze freeze) {
        player.battle().setFreeze(freeze);
        if (!player.velocity().isOrigin()) {
            world.haltForBattle(player);
        }
    }

    /**
     * 这个冻结对象的 144 还没推过就推一次、并记下已推（{@code preparedHere}）。PREPARING 永不推（房间还没建，补签会被判 BattleGone，B5）。
     * 推 144 的全部路径（确认升级、迟到确认、进场重建的复核、沿用旧实例）都经这里，同一个冻结对象上对同一条会话恰好一次
     * （§13.2「推且只推一次」）。没有活会话（离线托管 / 断线保留）时不推也不记已推：他重连后由新实例的进场恢复推。
     */
    private void pushReconnectOnce(ScenePlayer player, BattleFreeze freeze, HintTrigger trigger) {
        if (freeze.phase() != Phase.FIGHTING || freeze.preparedHere() || player.session() == null) {
            return;
        }
        freeze.setPreparedHere(true);
        pushReconnect(player, freeze.battleId(), trigger);
    }

    private void pushReconnect(ScenePlayer player, long battleId, HintTrigger trigger) {
        metrics.reconnectHint(trigger);
        world.sendTo(player, push(reconnectHintId, BattleReconnectS2C.newBuilder().setBattleId(battleId).build()));
        log.info("推 144 战斗重连提示 player={} battle_id={} trigger={}", Long.toUnsignedString(player.playerId()),
                Long.toUnsignedString(battleId), trigger);
    }

    /**
     * 判定指定 UTC 秒时刻某野外图是否处于灵潮珍兽激活窗口（与 Go world_map_overview.go / C++ PlayerBattleSystem 同口径）。
     */
    static boolean isWorldTideActiveOnScene(long nowUnixSec, int sceneConfigId) {
        // shortcut: uses default tide schedule [9000,30,34]/3600s/2400s, read WorldMapOverview snapshot if ops customizes tide schedule
        if (sceneConfigId <= 0 || nowUnixSec < 0) {
            return false;
        }
        long offset = nowUnixSec % 3600L;
        if (offset >= 2400L) {
            return false;
        }
        long roundIndex = nowUnixSec / 3600L;
        int mod = (int) (roundIndex % 3L);
        int tideScene = mod == 0 ? 9000 : (mod == 1 ? 30 : 34);
        return tideScene == sceneConfigId;
    }

    /** 解析待结算记录（{@code BattleSettlementEvent} 字节）；坏字节为 null。 */
    static BattleSettlementData parseRecord(byte[] bytes) {
        if (bytes == null) {
            return null;
        }
        try {
            return LegacyBattleSettlementCodec.decode(bytes).orElse(null);
        } catch (InvalidProtocolBufferException e) {
            return null;
        }
    }

    /** 异步结局投递回逻辑线程（逻辑线程已停时丢弃）；没有挂着的应答 future 的调用用它。 */
    private <T> void onLogic(CompletableFuture<T> future, BiConsumer<T, Throwable> callback) {
        onLogic(future, callback, null);
    }

    /**
     * 异步结局投递回逻辑线程。
     *
     * @param onAborted 回调<b>没能跑完</b>时调用，让挂在这次调用上的应答 future 有个结局（审计 FRZ-2 / STL-8）：回调抛了异常（在逻辑线程上调，
     *                  入参是那个异常），或逻辑线程拒绝投递（停服；在完成 future 的线程上调，<b>不得碰玩家状态</b>）。只许完成 future；可为 null
     */
    private <T> void onLogic(CompletableFuture<T> future, BiConsumer<T, Throwable> callback, Consumer<Throwable> onAborted) {
        future.whenComplete((value, error) -> {
            Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
            try {
                logic.execute(() -> {
                    try {
                        callback.accept(value, cause);
                    } catch (RuntimeException e) {
                        log.error("回合制战斗的异步回调出错", e);
                        aborted(onAborted, e);
                    }
                });
            } catch (RejectedExecutionException e) {
                log.debug("逻辑线程已停止，丢弃回合制战斗的异步结局");
                aborted(onAborted, e);
            }
        });
    }

    private static void aborted(Consumer<Throwable> onAborted, Throwable cause) {
        if (onAborted == null) {
            return;
        }
        try {
            onAborted.accept(cause);
        } catch (RuntimeException e) {
            log.error("回合制战斗异步回调的收尾出错", e);
        }
    }

    private static void logScriptError(String what, long playerId, long battleId, Throwable error) {
        if (error != null) {
            log.warn("{}失败 player={} battle_id={}: {}", what, Long.toUnsignedString(playerId), Long.toUnsignedString(battleId),
                    error.toString());
        }
    }

    private static <T> CompletableFuture<T> completed(T value) {
        return CompletableFuture.completedFuture(value);
    }
}
