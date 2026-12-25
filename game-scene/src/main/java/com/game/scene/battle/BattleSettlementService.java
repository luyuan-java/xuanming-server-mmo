package com.game.scene.battle;

import static com.game.scene.world.SceneMessageIds.push;

import com.game.player.store.state.MailOutboxEntryState;
import com.game.proto.BattleItemEntry;
import com.game.proto.BattleMonsterDefeat;
import com.game.proto.BattleSettlementData;
import com.game.proto.PetListChangedS2C;
import com.game.scene.audit.AssetAudit;
import com.game.scene.bag.BagService;
import com.game.scene.currency.CurrencyService;
import com.game.scene.metrics.SceneBattleMetrics;
import com.game.scene.metrics.SceneBattleMetrics.ItemKind;
import com.game.scene.metrics.SceneBattleMetrics.SettlementResult;
import com.game.scene.mission.MissionService;
import com.game.scene.pet.PetService;
import com.game.scene.player.Bag;
import com.game.scene.player.BagType;
import com.game.scene.player.PlayerAttributes;
import com.game.scene.player.PlayerRevive;
import com.game.scene.player.Wallet;
import com.game.scene.world.SceneClock;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.SceneWorld;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.SortedMap;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 一份结算在一名玩家身上的应用（基线 {@code ApplySettlementToEntity}，{@code pb.cpp:1613-1809}；scene-battle-spec §7.11）。逻辑线程上、一个任务内
 * 同步完成。<b>顺序就是语义</b>：
 * <ol>
 *   <li>a 归属：{@code settlement.player_id == 玩家} 且 battle_id ≠ 0，否则 DISCARDED（不应用、不销账、不毒化合法重投）；</li>
 *   <li>b 账本命中 → ALREADY_APPLIED（不推 150）；</li>
 *   <li>c 交出冻结中或账本损坏 → DEFERRED，零副作用；</li>
 *   <li>d <b>货币先行</b>：唯一会正常失败的入账，全部币种先预检再逐项入账，任何一种过不了（封禁 / 溢出 / 冻结）→ DEFERRED，此前没有任何副作用；</li>
 *   <li>e–j 气血法力（夹到上限、阵亡回满，不推属性消息）→ 宝宝（有条目推一次 184）→ 经验（只打日志）→ 消耗（按持有夹紧、格子号升序）→
 *       掉落（主包放不下的改投临时格，再放不下丢失并 ERROR）→ 击杀事实；每步单独 try / catch，出错只记 ERROR、继续；
 *       切磋、首领试炼与护卫救援跳过气血法力与宝宝两步（{@link #leavesFieldVitalsAlone}）；</li>
 *   <li>k 在 e–j 的 {@code finally} 里登记账本（金币一旦入账就一定登记）；</li>
 *   <li>l 请求一次在线存盘。</li>
 * </ol>
 * <b>应用时战斗冻结还没摘</b>（调用方在应用之后才解冻），所以 d–j 走到的代码都不得看 {@code inBattle()}：宝宝回写与气血回写不经过带 26008 / 25011 的
 * {@code checkWritable}；货币 / 背包 / 任务服务只在交出冻结时拒绝（c 步已排除），战斗闸不下沉到它们（D48）。
 */
public final class BattleSettlementService {

    private static final Logger log = LoggerFactory.getLogger(BattleSettlementService.class);

    /** 道具数量的上限（uint64 → uint32 夹紧，§7.11 h / i 步）。 */
    static final long UINT32_MAX = 0xFFFF_FFFFL;

    /** 作废战斗结算允许出现的七个字段编号（按“只许出现哪些字段”判）。 */
    static final java.util.Set<Integer> VOID_ALLOWED_FIELDS = java.util.Set.of(
            BattleSettlementData.BATTLE_ID_FIELD_NUMBER,
            BattleSettlementData.PLAYER_ID_FIELD_NUMBER,
            BattleSettlementData.OUTCOME_FIELD_NUMBER,
            BattleSettlementData.PLAYER_TEAM_INDEX_FIELD_NUMBER,
            BattleSettlementData.FINISHED_AT_MS_FIELD_NUMBER,
            BattleSettlementData.MATCH_MODE_FIELD_NUMBER,
            BattleSettlementData.BATTLE_CONFIG_ID_FIELD_NUMBER);

    static boolean isValidVoidSettlement(BattleSettlementData settlement) {
        if (settlement == null || settlement.getBattleId() == 0 || settlement.getPlayerId() == 0
                || settlement.getOutcome() != com.game.proto.eBattleOutcome.BATTLE_OUTCOME_VOID
                || !settlement.getUnknownFields().asMap().isEmpty()) {
            return false;
        }
        for (var fd : settlement.getAllFields().keySet()) {
            if (!VOID_ALLOWED_FIELDS.contains(fd.getNumber())) {
                return false;
            }
        }
        return true;
    }

    /**
     * 场外的气血、法力与出战宝宝不参与的战斗（基线 {@code LeavesFieldVitalsAlone}）：切磋（带不带自定义规则都算）、首领试炼与护卫救援。
     * 备战以满血满蓝、不带道具入场，结算也不回写；两头用同一个判据，只写一头就会变成残血进去、满血出来。经验、银两、掉落与击杀照常结算。
     */
    static boolean leavesFieldVitalsAlone(int matchMode, int bossTrialKind) {
        return matchMode == com.game.proto.match.MatchMode.MATCH_MODE_PVP_CHALLENGE_VALUE
                || com.game.battle.engine.BattleConstants.isBossTrialOrRescueKind(bossTrialKind);
    }

    /**
     * 应用一份作废结算：不会再有真正的结算，放回本局道具预留、让瑞兽活动收回本局占用、退还战书预扣的银两，再记一条空明细的 VOID 近期战果。
     * 不碰血蓝、宝宝、货币产出、经验、道具、任务与赛季；解冻、放锁与推送由调用方在存盘确认之后统一做。
     */
    private void applyVoid(ScenePlayer player, BattleSettlementData settlement) {
        long battleId = settlement.getBattleId();
        player.battleReservations().release(battleId);
        if (festivalBeastService != null) {
            // 不给世界 = 不在这里发起存盘：存盘由调用方在记完收件箱水位 / 战斗账本之后统一发起，不能抢先落一份半成品快照
            festivalBeastService.onBattlePrepareCancelledOrVoid(null, player, battleId);
        }
        if (jianghuService != null) {
            // 入不了账时标记留着、作废照常记已应用：终局复核会按同一个 ABORT 接着退
            jianghuService.refundPendingSilverFee(player, battleId, "void_settlement");
        }
        recordVoidBattleResult(player, settlement);
    }

    private void recordVoidBattleResult(ScenePlayer player, BattleSettlementData settlement) {
        long nowMs = clock.epochMillis();
        com.game.player.store.state.BattleResultEntryState.Builder entry = com.game.player.store.state.BattleResultEntryState.newBuilder()
                .setBattleId(settlement.getBattleId())
                .setOutcome(settlement.getOutcomeValue())
                .setTeamIndex(settlement.getPlayerTeamIndex())
                .setFinishedAtMs(settlement.getFinishedAtMs())
                .setSettledAtMs(nowMs)
                .setMatchMode(settlement.getMatchMode())
                .setBattleConfigId(settlement.getBattleConfigId());
        player.battleResults().record(entry);
    }

    /** 一次应用的结论。 */
    public enum Outcome {
        APPLIED, ALREADY_APPLIED, DEFERRED, DISCARDED
    }

    /**
     * @param outcome 结论
     * @param reason  指标口径（DEFERRED / DISCARDED 时说明原因）
     */
    public record Result(Outcome outcome, SettlementResult reason) {

        static final Result APPLIED = new Result(Outcome.APPLIED, SettlementResult.APPLIED);
        static final Result ALREADY = new Result(Outcome.ALREADY_APPLIED, SettlementResult.ALREADY_APPLIED);
    }

    private final CurrencyService currency;
    private final BagService bags;
    private final PetService pets;
    private final MissionService missions;
    private final SceneBattleTables tables;
    private final SceneBattleMetrics metrics;
    private final SceneClock clock;
    private final int notifyPetListChanged;
    private com.game.scene.season.SeasonService seasonService;
    private com.game.scene.trial.TrialJournalService trialJournalService;
    private com.game.scene.festivalbeast.FestivalBeastService festivalBeastService;
    private com.game.scene.travelpass.TravelPassService travelPassService;
    private com.game.scene.jianghu.JianghuService jianghuService;
    private com.game.scene.attribute.AttributeService attributeService;
    private com.game.scene.mail.PlayerMailOutboxService mailOutboxService;
    private com.game.scene.progression.BattleProgressionTables progressionTables =
            com.game.scene.progression.BattleProgressionTables.EMPTY;

    /** @param notifyPetListChanged 184 的消息号（{@code ScenePetClientPlayer.NotifyPetListChanged}） */
    public BattleSettlementService(CurrencyService currency, BagService bags, PetService pets, MissionService missions,
                                   SceneBattleTables tables, SceneBattleMetrics metrics, SceneClock clock, int notifyPetListChanged) {
        this.currency = Objects.requireNonNull(currency, "currency");
        this.bags = Objects.requireNonNull(bags, "bags");
        this.pets = Objects.requireNonNull(pets, "pets");
        this.missions = Objects.requireNonNull(missions, "missions");
        this.tables = Objects.requireNonNull(tables, "tables");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.notifyPetListChanged = notifyPetListChanged;
    }

    public BattleSettlementService withSeasonService(com.game.scene.season.SeasonService seasonService) {
        this.seasonService = seasonService;
        return this;
    }

    public BattleSettlementService withTrialJournalService(com.game.scene.trial.TrialJournalService trialJournalService) {
        this.trialJournalService = trialJournalService;
        return this;
    }

    public BattleSettlementService withFestivalBeastService(com.game.scene.festivalbeast.FestivalBeastService festivalBeastService) {
        this.festivalBeastService = festivalBeastService;
        return this;
    }

    public BattleSettlementService withTravelPassService(com.game.scene.travelpass.TravelPassService travelPassService) {
        this.travelPassService = travelPassService;
        return this;
    }

    public BattleSettlementService withJianghuService(com.game.scene.jianghu.JianghuService jianghuService) {
        this.jianghuService = jianghuService;
        return this;
    }

    public BattleSettlementService withMailOutboxService(com.game.scene.mail.PlayerMailOutboxService mailOutboxService) {
        this.mailOutboxService = mailOutboxService;
        return this;
    }

    public BattleSettlementService withProgression(com.game.scene.attribute.AttributeService attributeService,
                                                   com.game.scene.progression.BattleProgressionTables progressionTables) {
        this.attributeService = attributeService;
        this.progressionTables = progressionTables == null
                ? com.game.scene.progression.BattleProgressionTables.EMPTY
                : progressionTables;
        return this;
    }

    private static boolean isFestivalBeast(BattleSettlementData settlement) {
        return settlement.hasFestivalBeast() && settlement.getFestivalBeast().getActivityInstanceId() != 0;
    }

    private static boolean isWuxingTower(BattleSettlementData settlement) {
        return settlement.hasTowerSettlement() && settlement.getTowerSettlement().getFloor() != 0;
    }

    private static long silverBeforeInCandidateWeek(
            com.game.player.store.state.BattleEconomyLedgerState existing,
            com.game.player.store.state.BattleEconomyLedgerState candidate) {
        return Long.compareUnsigned(candidate.getWeekStartsAtMs(), existing.getWeekStartsAtMs()) > 0
                ? 0L : existing.getBattleSilverThisWeek();
    }

    private com.game.scene.progression.BattleProgressionRules.PreparedEconomy prepareProgression(
            ScenePlayer player, BattleSettlementData settlement, long nowMs, long explicitSilver) {
        long[] week = com.game.scene.equip.EquipmentCraftService.resolveWeek(nowMs);
        long weekStartMs = week != null ? week[0] : 0L;
        return com.game.scene.progression.BattleProgressionRules.prepareEconomyLedger(
                player.clientRequestLedger().battleEconomy(), weekStartMs, settlement,
                settlement.getExpGain(), explicitSilver,
                progressionTables.rewardRows(), progressionTables.weeklySilverRule());
    }

    /**
     * 应用一份结算（逻辑线程）。
     *
     * @throws IllegalStateException 重入（同一玩家上一笔应用还没结束，取代基线应用缓存的 InFlight，D18）
     */
    public Result apply(SceneWorld world, ScenePlayer player, BattleSettlementData settlement) {
        PlayerBattle battle = player.battle();
        if (battle.applying()) {
            throw new IllegalStateException("战斗结算重入 player=" + Long.toUnsignedString(player.playerId()));
        }
        battle.setApplying(true);
        try {
            return applyOnce(world, player, settlement);
        } finally {
            battle.setApplying(false);
        }
    }

    /** 新Inbox路径不使用会裁剪的BattleLedger；效果与永久Inbox水位由同一逻辑任务/SQL存盘提交。 */
    public Result applyInbox(SceneWorld world,ScenePlayer player,BattleSettlementData settlement) {
        // 旧在线快照必须先完成：本段到Inbox记水位/requestPersist均在同一逻辑调用栈内，
        // Pet/Mission/Bag/流水只同步改内存或提交不可变流水，不会启动玩家存盘。
        // 因此异常隔离时没有可能迟到覆盖同E新实体的旧PlayerSave。
        if(settlement.getPlayerId()!=player.playerId()||settlement.getBattleId()==0||world==null||!world.canApplyBattleInbox(player,player.ownerEpoch())
                ||player.inBattle()&&player.battle().freeze().battleId()!=settlement.getBattleId())
            return new Result(Outcome.DEFERRED,SettlementResult.DEFERRED_FROZEN);
        if(player.battle().applying())throw new IllegalStateException("战斗Inbox结算重入");
        player.battle().setApplying(true);
        try{
            if (settlement.getOutcome() == com.game.proto.eBattleOutcome.BATTLE_OUTCOME_VOID) {
                if (!isValidVoidSettlement(settlement)) {
                    log.error("作废战斗结算正文包含白名单外字段，整笔延后等待排查 player={} battle_id={}",
                            Long.toUnsignedString(player.playerId()), Long.toUnsignedString(settlement.getBattleId()));
                    return new Result(Outcome.DEFERRED, SettlementResult.DEFERRED_LEDGER);
                }
                applyVoid(player, settlement);
                return Result.APPLIED;
            }
            SettlementCurrencies currencies = SettlementCurrencies.of(settlement);
            if (currencies.verdict() != SettlementCurrencies.Verdict.VALID) {
                return rejectedCurrencies(player, settlement, currencies.verdict());
            }
            if (progressCannotBeRecorded(player, settlement)) {
                return new Result(Outcome.DEFERRED, SettlementResult.DEFERRED_LEDGER);
            }
            SortedMap<Integer, Long> currencyGains = currencies.gains();
            long explicitSilver = currencyGains.getOrDefault(Wallet.GOLD, 0L);
            boolean isGuildWar = com.game.battle.engine.BattleConstants.isGuildWarMatchMode(settlement.getMatchMode());
            boolean isJianghuDuel = settlement.getMatchMode() == com.game.battle.engine.BattleConstants.MATCH_MODE_JIANGHU_DUEL;
            boolean festivalBattle = isFestivalBeast(settlement);
            boolean npcIsolated = com.game.battle.engine.BattleConstants.isNpcIsolatedEncounterKind(settlement.getBossTrialKind());
            boolean isolatedMode = settlement.getCompetitiveRanked() || settlement.getUseFreePreset()
                    || isGuildWar || isJianghuDuel || isWuxingTower(settlement) || festivalBattle || npcIsolated;
            long now = currency.nowSeconds();
            long nowMs = clock.epochMillis();
            if (isolatedMode) {
                // 天墉生死状：零经验/零银两/零 660 装备材料/零赛季试炼游历外溢，只结清战书银两与金帖、落战败印记。
                if (isJianghuDuel) {
                    Map<Integer, Long> writ = Map.of();
                    if (jianghuService != null) {
                        var duel = jianghuService.applySettlement(player, settlement);
                        if (duel.deferredReason() != null) {
                            return new Result(Outcome.DEFERRED, duel.deferredReason());
                        }
                        writ = duel.consumed();
                    }
                    player.battleReservations().release(settlement.getBattleId());
                    recordBattleResult(world, player, settlement, 0L, Map.of(), writ,
                            com.game.scene.progression.BattleProgressionRules.BattleProgressionDelta.NONE);
                    return Result.APPLIED;
                }
                // 正式人宠会武(competitive_ranked)、免费预设娱乐场(use_free_preset)、五行幻境、帮战与归元城NPC玩法：
                // 零战损侵入（不动战斗残血/法力/宠物血量/背包消耗与掉落）；瑞兽迎春与归元城NPC演武/残局/奇谈零战斗经验银两。
                if (festivalBattle || npcIsolated) {
                    if (festivalBattle) {
                        markNormalBossTrialIfCleared(player, settlement);
                    }
                    player.battleReservations().release(settlement.getBattleId());
                    recordBattleResult(world, player, settlement, 0L, Map.of(), Map.of(),
                            com.game.scene.progression.BattleProgressionRules.BattleProgressionDelta.NONE);
                    return Result.APPLIED;
                }
                var prepared = prepareProgression(player, settlement, nowMs, explicitSilver);
                var delta = prepared.delta();
                var economyCandidate = prepared.candidateLedger();
                long silverBefore = silverBeforeInCandidateWeek(player.clientRequestLedger().battleEconomy(), economyCandidate);
                long silverToCredit = delta.silverGain();
                if (silverToCredit < 0L) {
                    return new Result(Outcome.DEFERRED, SettlementResult.DEFERRED_CURRENCY);
                }
                int silverTip = silverToCredit > 0L ? currency.checkAdd(player, Wallet.GOLD, silverToCredit, now) : 0;
                if (silverTip != 0 && silverTip != Wallet.BLOCKED) {
                    return new Result(Outcome.DEFERRED, SettlementResult.DEFERRED_CURRENCY);
                }
                if (attributeService != null && delta.expGain() != 0L) {
                    if (com.game.scene.progression.BattleProgressionRules.resolveLevelForExp(
                            player.level(), player.progression().totalExp(), delta.expGain(),
                            progressionTables.levelExpRows()) == null) {
                        return new Result(Outcome.DEFERRED, SettlementResult.DEFERRED_LEDGER);
                    }
                }
                long actualSilver = 0L;
                if (silverToCredit > 0L) {
                    if (silverTip == Wallet.BLOCKED) {
                        // 被产出封禁跳过银两时，绝不消耗本周银两软上限额度。
                        economyCandidate = economyCandidate.toBuilder().setBattleSilverThisWeek(silverBefore).build();
                        delta = delta.withSilverBlocked();
                        log.warn("隔离模式战斗银两奖励按产出封禁跳过 battle={} player={} silver={}",
                                Long.toUnsignedString(settlement.getBattleId()), Long.toUnsignedString(player.playerId()), silverToCredit);
                    } else {
                        var change = currency.add(player, Wallet.GOLD, silverToCredit, AssetAudit.Reason.BATTLE_REWARD,
                                settlement.getBattleId(), now);
                        if (change.tipId() != 0) throw new IllegalStateException("战斗银两预检与同任务提交不一致");
                        actualSilver = silverToCredit;
                    }
                }
                if (delta.ledgerChanged()) {
                    player.clientRequestLedger().setBattleEconomy(economyCandidate);
                }
                if (attributeService != null && delta.expGain() != 0L) {
                    var lp = attributeService.applyBattleExpAndLevelUp(player, delta.expGain(), pets, missions);
                    if (lp != null) {
                        delta = delta.withLevelProgress(lp);
                    }
                }
                player.battleReservations().release(settlement.getBattleId());
                markNormalBossTrialIfCleared(player, settlement);
                recordBattleResult(world, player, settlement, actualSilver, Map.of(), Map.of(), delta);
                return Result.APPLIED;
            }
            var prepared = prepareProgression(player, settlement, nowMs, explicitSilver);
            var delta = prepared.delta();
            var economyCandidate = prepared.candidateLedger();
            long silverBefore = silverBeforeInCandidateWeek(player.clientRequestLedger().battleEconomy(), economyCandidate);
            // 流通银两以周软上限算完的数为准，其余币种照结算原样。产出封禁是明确跳过这一种的业务决定；冻结、溢出等仍须整笔延后，
            // 不能丢掉应补发的奖励。
            currencyGains.put(Wallet.GOLD, delta.silverGain());
            Map<Integer, Long> blockedGains = new TreeMap<>();
            if (precheckCurrencies(player, currencyGains, blockedGains, now) != 0) {
                return new Result(Outcome.DEFERRED, SettlementResult.DEFERRED_CURRENCY);
            }
            if (attributeService != null && delta.expGain() != 0L) {
                if (com.game.scene.progression.BattleProgressionRules.resolveLevelForExp(
                        player.level(), player.progression().totalExp(), delta.expGain(),
                        progressionTables.levelExpRows()) == null) {
                    return new Result(Outcome.DEFERRED, SettlementResult.DEFERRED_LEDGER);
                }
            }
            // 未知/损坏的持久组件仍整笔拒绝；合法空组件不等于损坏。
            var petState=player.pets().toState();
            java.util.Set<Long> owned=new java.util.HashSet<>();
            if(!petState.getUnknownFields().asMap().isEmpty())return new Result(Outcome.DEFERRED,SettlementResult.DEFERRED_LEDGER);
            for(var pet:petState.getPetsList())if(pet.getPetId()==0||pet.getPetTableId()==0||pet.getLevel()==0
                    ||!owned.add(pet.getPetId())||!pet.getUnknownFields().asMap().isEmpty())
                return new Result(Outcome.DEFERRED,SettlementResult.DEFERRED_LEDGER);
            if(petState.getActivePetId()!=0&&!owned.contains(petState.getActivePetId()))
                return new Result(Outcome.DEFERRED,SettlementResult.DEFERRED_LEDGER);
            if(carriesConfigUnknownHere(player,settlement))return new Result(Outcome.DEFERRED,SettlementResult.DEFERRED_LEDGER);
            var known=pets.buildList(player).getPetsList();
            var applicablePets=new java.util.ArrayList<com.game.proto.BattlePetSettlementData>();
            java.util.Set<Long> seen=new java.util.HashSet<>();
            for(var entry:settlement.getPetsList()){
                if(entry.getPetId()==0||!seen.add(entry.getPetId())||!entry.getUnknownFields().asMap().isEmpty())
                    return new Result(Outcome.DEFERRED,SettlementResult.DEFERRED_LEDGER);
                // 战斗期间转走的宝宝、没配宝宝属性池的节点：只跳过这一只的战后终值，其余照常（种类查不到的上面已经整笔延后）。
                if(!owned.contains(entry.getPetId())||known.stream().noneMatch(p->p.getPetId()==entry.getPetId()&&p.getDerived().getMaxHealth()>0)){
                    log.warn("pet result skipped, the rest of the settlement still applies reason=not_owned_or_pool_missing battle={} pet={}",
                            Long.toUnsignedString(settlement.getBattleId()),Long.toUnsignedString(entry.getPetId()));
                    continue;
                }
                applicablePets.add(entry);
            }
            Map<Integer,Long> consumed=new TreeMap<>(Integer::compareUnsigned),gained=new TreeMap<>(Integer::compareUnsigned);
            for(var item:settlement.getItemsConsumedList()){
                if(item.getItemTableId()==0||item.getCount()==0)continue;
                // 原终局已经固定开局准许的config/count；热更后的battleUsable不能抹掉已发生的消耗。
                consumed.merge(item.getItemTableId(),clampCount(item.getCount()),(a,b)->Math.min(a+b,UINT32_MAX));
            }
            for(var item:settlement.getItemsGainedList())if(item.getItemTableId()!=0&&item.getCount()!=0)
                gained.merge(item.getItemTableId(),clampCount(item.getCount()),(a,b)->Math.min(a+b,UINT32_MAX));
            // 产出封禁口径与主仓统一：被全服或个人产出封禁的掉落项跳过（解封不补发），其余奖励照常 APPLIED。
            dropBlockedItems(player,settlement.getBattleId(),gained);
            Map<Integer,Long> shortfalls=new TreeMap<>(Integer::compareUnsigned);
            consumed.forEach((config,wanted)->{
                long avail = Math.max(0L, player.bags().bag(BagType.INVENTORY).total(config)
                        - player.battleReservations().reservedByOtherBattles(settlement.getBattleId(), config));
                if(avail<wanted)shortfalls.put(config,wanted-avail);
            });
            var bag=bags.prepareBattle(player, settlement.getBattleId(), consumed, gained);
            List<MailOutboxEntryState> overflowMails = null;
            if (bag.tip() == Bag.NO_SPACE) {
                // 两个包都放不下：整批掉落改投邮件；邮件也收不下才延后，玩家腾出格子时收件箱凭这个原因马上续做
                overflowMails = prepareOverflowMails(player, settlement.getBattleId(), gained);
                if (overflowMails == null) {
                    return new Result(Outcome.DEFERRED, SettlementResult.DEFERRED_BAG_FULL);
                }
                bag = bags.prepareBattle(player, settlement.getBattleId(), consumed, Map.of());
            }
            if (bag.tip() != 0) {
                return new Result(Outcome.DEFERRED, SettlementResult.DEFERRED_LEDGER);
            }
            var captured = pets.prepareCapturedPets(player, settlement.getCapturedPetTableIdsList());
            if (captured.tip() != 0) return new Result(Outcome.DEFERRED, SettlementResult.DEFERRED_LEDGER);
            // 正常业务拒绝已全部预检。普通异常交给组合根不存盘隔离，绝不逐步catch后登记APPLIED。
            if (blockedGains.containsKey(Wallet.GOLD)) {
                // 没入账的银两不占本周软上限
                economyCandidate = economyCandidate.toBuilder().setBattleSilverThisWeek(silverBefore).build();
                delta = delta.withSilverBlocked();
            }
            blockedGains.forEach((type, amount) -> log.warn("metric=battle_settlement_currency_blocked battle_id={} player={} currency_type={} amount={}; "
                            + "currency gain is blocked, this currency is skipped and the rest of the settlement still applies",
                    Long.toUnsignedString(settlement.getBattleId()), Long.toUnsignedString(player.playerId()), type, amount));
            creditCurrencies(player, settlement.getBattleId(), currencyGains, now);
            if (delta.ledgerChanged()) {
                player.clientRequestLedger().setBattleEconomy(economyCandidate);
            }
            bag.commitBattle(settlement.getBattleId());
            if (overflowMails != null) {
                overflowMails.forEach(player.mailOutbox()::append);
            }
            player.battleReservations().release(settlement.getBattleId());
            boolean writesFieldVitals = !leavesFieldVitalsAlone(settlement.getMatchMode(), settlement.getBossTrialKind());
            if (writesFieldVitals) {
                applyVitals(player, settlement);
            }
            pets.commitCapturedPets(player, captured);
            if (!captured.pets().isEmpty()) {
                world.sendTo(player, push(notifyPetListChanged,
                        PetListChangedS2C.newBuilder().setPets(pets.buildList(player)).build()));
            }
            if (writesFieldVitals) {
                pets.applyBattleSettlement(player, applicablePets);
            }
            // 应用时战斗冻结已不在（判废期限已过才到达）：本局消耗的物品可能已在解冻之后经交易 / 帮会托管转走。夹紧照旧（不能扣成负数），
            // 另记专用计数与 WARN 供对账——它说明「冻结覆盖 Match 终局宽限 + 收件箱投递余量」这条不变量被打破了。
            boolean released=!shortfalls.isEmpty()&&player.battle().freeze()==null;
            shortfalls.forEach((config,missing)->{
                metrics.item(ItemKind.CONSUME_CLAMPED);
                log.error("战斗消耗按原持有夹紧 reason=held_shortfall battle={} item={} missing={}",
                        Long.toUnsignedString(settlement.getBattleId()),Integer.toUnsignedString(config),missing);
                if(released){
                    metrics.item(ItemKind.CONSUME_CLAMPED_UNFROZEN);
                    log.warn("战斗冻结已释放后结算才到达，消耗按当时持有夹紧 reason=clamped_after_freeze_release battle={} player={} item={} missing={}",
                            Long.toUnsignedString(settlement.getBattleId()),Long.toUnsignedString(player.playerId()),
                            Integer.toUnsignedString(config),missing);
                }
            });
            for(var defeat:settlement.getDefeatedMonstersList())missions.onMonsterKilled(player,defeat.getMonsterConfigId(),defeat.getCount());
            if (attributeService != null && delta.expGain() != 0L) {
                var lp = attributeService.applyBattleExpAndLevelUp(player, delta.expGain(), pets, missions);
                if (lp != null) {
                    delta = delta.withLevelProgress(lp);
                }
            } else if (attributeService == null && settlement.getExpGain() != 0) {
                metrics.expIgnored();
            }
            Map<Integer, Long> actualConsumed = new TreeMap<>(Integer::compareUnsigned);
            consumed.forEach((cfg, wanted) -> {
                long got = wanted - shortfalls.getOrDefault(cfg, 0L);
                if (got > 0) actualConsumed.put(cfg, got);
            });
            markNormalBossTrialIfCleared(player, settlement);
            recordBattleResult(world, player, settlement, currencyGains, gained, actualConsumed, delta, overflowMails != null);
            recordHostedRecap(player, settlement, currencyGains, gained, delta);
            return Result.APPLIED;
        }finally{player.battle().setApplying(false);}
    }

    /** 掉落两个包都放不下时备好改投的邮件，不改玩家；null = 邮件也收不下。 */
    private List<MailOutboxEntryState> prepareOverflowMails(ScenePlayer player, long battleId, Map<Integer, Long> gained) {
        return mailOutboxService == null ? null : mailOutboxService.prepareBattleOverflow(player, battleId, gained);
    }

    private static Result rejectedCurrencies(ScenePlayer player, BattleSettlementData settlement, SettlementCurrencies.Verdict verdict) {
        log.error("battle settlement currencies rejected, deferring the whole settlement without side effects "
                        + "verdict={} player={} battle_id={} gold_gain={} currency_gains={}", verdict,
                Long.toUnsignedString(player.playerId()), Long.toUnsignedString(settlement.getBattleId()),
                Long.toUnsignedString(settlement.getGoldGain()), settlement.getCurrencyGainsCount());
        return new Result(Outcome.DEFERRED, SettlementResult.DEFERRED_CURRENCY);
    }

    /**
     * 逐币种预检入账，不改玩家：数额为 0 的去掉，被全服或个人产出封禁的从 {@code gains} 挪到 {@code blocked}（要不要因此整笔延后由调用方定）。
     *
     * @return 0 = 剩下的都能入账；否则是第一种过不了的提示码（冻结、余额溢出），调用方整笔延后
     */
    private int precheckCurrencies(ScenePlayer player, SortedMap<Integer, Long> gains, Map<Integer, Long> blocked, long nowSeconds) {
        for (var it = gains.entrySet().iterator(); it.hasNext(); ) {
            var gain = it.next();
            if (gain.getValue() == 0L) {
                it.remove();
                continue;
            }
            int tip = currency.checkAdd(player, gain.getKey(), gain.getValue(), nowSeconds);
            if (tip == Wallet.BLOCKED) {
                blocked.put(gain.getKey(), gain.getValue());
                it.remove();
            } else if (tip != 0) {
                return tip;
            }
        }
        return 0;
    }

    /** 把预检过的币种按币种号升序逐项入账；预检与入账在同一个逻辑任务里、用同一个时刻，这里还被拒只可能是缺陷。 */
    private void creditCurrencies(ScenePlayer player, long battleId, SortedMap<Integer, Long> gains, long nowSeconds) {
        gains.forEach((type, amount) -> {
            Wallet.Change change = currency.add(player, type, amount, AssetAudit.Reason.BATTLE_REWARD, battleId, nowSeconds);
            if (!change.ok()) {
                throw new IllegalStateException("battle currency credit refused right after a passing precheck, type=" + type + " tip=" + change.tipId());
            }
        });
    }

    /**
     * 本局要往存档里记进度，而那份进度读不出来（或瑞兽上下文残缺）：由调用方整笔延后、零副作用，修好之后同一条重投即可成功。
     * 照常应用等于把这一局的材料额度、游历点、瑞兽胜场静默丢掉。必须排在任何入账之前；三种情形与 C++ ApplySettlementToEntity 一致。
     */
    private boolean progressCannotBeRecorded(ScenePlayer player, BattleSettlementData settlement) {
        String broken;
        if (!player.clientRequestLedger().isValid() && !isWuxingTower(settlement)
                && com.game.scene.equip.EquipmentCraftService.isEligibleBattle(settlement)) {
            broken = "client_request_ledger";
        } else if (travelPassService != null && !player.travelPass().isValid()
                && com.game.scene.travelpass.TravelPassService.isEligibleBattle(settlement)) {
            broken = "travel_pass";
        } else if (isFestivalBeast(settlement) && (settlement.getFestivalBeast().getRewardIdentity().isEmpty()
                || settlement.getFestivalBeast().getRequiredWins() == 0)) {
            broken = "festival_context";
        } else {
            return false;
        }
        log.error("battle settlement deferred without side effects, its progress cannot be recorded reason={} player={} battle_id={}",
                broken, Long.toUnsignedString(player.playerId()), Long.toUnsignedString(settlement.getBattleId()));
        return true;
    }

    /**
     * 结算里有没有本节点物品表 / 宝宝表查不到的配置号；有就由调用方整笔延后、零副作用，热更到那一行之后同一条重投即可成功。
     * 两张表的行号只增不删（主仓 {@code data/AGENTS.md}「行 id 只增不删」），查不到只可能是这一行还没热更到本节点，或结算、宝宝来自更新的版本；
     * 只剔除这一项等于丢掉玩家的东西。必须排在剔除封禁项与按持有夹紧之前：查不到既不是「被封」，也不是「持有 0」。
     * 已经不在玩家身上的宝宝不看种类：战斗期间转走是正常的，只跳过它自己的战后终值。
     */
    private boolean carriesConfigUnknownHere(ScenePlayer player, BattleSettlementData settlement) {
        if (hasUnknownItem(player, settlement, settlement.getItemsConsumedList(), ItemKind.CONSUME_CONFIG_MISSING)
                || hasUnknownItem(player, settlement, settlement.getItemsGainedList(), ItemKind.DROP_CONFIG_MISSING)) {
            return true;
        }
        for (var entry : settlement.getPetsList()) {
            var pet = player.pets().find(entry.getPetId());
            if (pet != null && !pets.isKnownSpecies(pet.petTableId())) {
                log.warn("metric=persist_version_skew where=battle_pet player={} battle_id={} pet_id={} pet_table_id={}; "
                                + "species row is not in this node's pet table, deferring the whole settlement without side effects",
                        Long.toUnsignedString(player.playerId()), Long.toUnsignedString(settlement.getBattleId()),
                        Long.toUnsignedString(entry.getPetId()), Integer.toUnsignedString(pet.petTableId()));
                return true;
            }
        }
        return false;
    }

    private boolean hasUnknownItem(ScenePlayer player, BattleSettlementData settlement, java.util.List<BattleItemEntry> items, ItemKind kind) {
        for (BattleItemEntry item : items) {
            if (item.getItemTableId() == 0 || item.getCount() == 0 || bags.tables().item(item.getItemTableId()) != null) {
                continue;
            }
            metrics.item(kind);
            log.warn("metric=persist_version_skew where=battle_item player={} battle_id={} side={} config_id={}; "
                            + "item row is not in this node's item table, deferring the whole settlement without side effects",
                    Long.toUnsignedString(player.playerId()), Long.toUnsignedString(settlement.getBattleId()),
                    kind == ItemKind.CONSUME_CONFIG_MISSING ? "consumed" : "gained", Integer.toUnsignedString(item.getItemTableId()));
            return true;
        }
        return false;
    }

    /** 跳过被全服或个人产出封禁的战斗掉落项（不整笔 DEFER，解封不补发；其余奖励照常 APPLIED）。 */
    private void dropBlockedItems(ScenePlayer player, long battleId, Map<Integer, Long> gained) {
        for (var it = gained.entrySet().iterator(); it.hasNext(); ) {
            var entry = it.next();
            if (!bags.isItemGainBlocked(player, entry.getKey())) {
                continue;
            }
            it.remove();
            log.warn("战斗掉落物品命中产出封禁，跳过该项、其余结算照常应用 battle={} player={} item={} count={}",
                    Long.toUnsignedString(battleId), Long.toUnsignedString(player.playerId()),
                    Integer.toUnsignedString(entry.getKey()), entry.getValue());
        }
    }

    /** 本局未被产出封禁的掉落（用于满包改投邮件）。 */
    private Map<Integer, Long> collectCleanBattleDrops(ScenePlayer player, BattleSettlementData settlement) {
        Map<Integer, Long> gained = new TreeMap<>(Integer::compareUnsigned);
        for (BattleItemEntry item : settlement.getItemsGainedList()) {
            if (item.getItemTableId() == 0 || item.getCount() == 0) {
                continue;
            }
            if (bags.isItemGainBlocked(player, item.getItemTableId())) {
                continue;
            }
            gained.merge(item.getItemTableId(), clampCount(item.getCount()), (a, b) -> Math.min(a + b, UINT32_MAX));
        }
        return gained;
    }

    /** 预检本局未被封禁的掉落是否能放进人物背包 + 临时格（已计入本局消耗腾出的格子）。 */
    private boolean canFitBattleDrops(ScenePlayer player, BattleSettlementData settlement) {
        if (settlement.getItemsGainedCount() == 0) {
            return true;
        }
        Map<Integer, Long> gained = new TreeMap<>(Integer::compareUnsigned);
        for (BattleItemEntry item : settlement.getItemsGainedList()) {
            if (item.getItemTableId() == 0 || item.getCount() == 0) {
                continue;
            }
            if (bags.isItemGainBlocked(player, item.getItemTableId())) {
                continue;
            }
            gained.merge(item.getItemTableId(), clampCount(item.getCount()), (a, b) -> Math.min(a + b, UINT32_MAX));
        }
        if (gained.isEmpty()) {
            return true;
        }
        Map<Integer, Long> consumed = new TreeMap<>(Integer::compareUnsigned);
        for (BattleItemEntry item : settlement.getItemsConsumedList()) {
            if (item.getItemTableId() == 0 || item.getCount() == 0 || !tables.battleUsable(item.getItemTableId())) {
                continue;
            }
            consumed.merge(item.getItemTableId(), clampCount(item.getCount()), (a, b) -> Math.min(a + b, UINT32_MAX));
        }
        com.game.scene.player.PlayerBags candidate = com.game.scene.player.PlayerBags.restore(player.bags().toState());
        candidate.normalize(bags.tables());
        Bag inv = candidate.bag(BagType.INVENTORY);
        Bag temp = candidate.bag(BagType.TEMPORARY);
        for (var e : consumed.entrySet()) {
            long otherReserved = player.battleReservations().reservedByOtherBattles(settlement.getBattleId(), e.getKey());
            long maxDeductible = Math.max(0L, inv.total(e.getKey()) - otherReserved);
            long toDrain = Math.min(e.getValue(), maxDeductible);
            if (toDrain > 0L) {
                inv.drainClamped(e.getKey(), toDrain);
            }
        }
        long[] drySeq = {1L};
        com.game.scene.player.ItemGuids dryGuids = count -> {
            long[] out = new long[count];
            for (int i = 0; i < count; i++) {
                out[i] = drySeq[0]++;
            }
            return out;
        };
        for (var e : gained.entrySet()) {
            long before = inv.total(e.getKey());
            Bag.AddResult first = inv.add(Map.of(e.getKey(), e.getValue()), bags.tables(), dryGuids);
            long remaining = e.getValue() - (inv.total(e.getKey()) - before);
            if (remaining > 0) {
                Bag.AddResult overflow = temp.add(Map.of(e.getKey(), remaining), bags.tables(), dryGuids);
                if (!overflow.ok()) {
                    return false;
                }
            } else if (!first.ok()) {
                return false;
            }
        }
        return true;
    }

    private Result applyOnce(SceneWorld world, ScenePlayer player, BattleSettlementData settlement) {
        long battleId = settlement.getBattleId();
        long playerId = player.playerId();
        // a. 归属
        if (settlement.getPlayerId() != playerId || battleId == 0) {
            log.error("战斗结算归属不符，不应用（不销账） player={} settlement.player_id={} battle_id={}", Long.toUnsignedString(playerId),
                    Long.toUnsignedString(settlement.getPlayerId()), Long.toUnsignedString(battleId));
            return new Result(Outcome.DISCARDED, SettlementResult.DISCARDED_INVALID);
        }
        BattleLedger ledger = player.battleLedger();
        // b. 持久账本命中
        if (ledger.invalidReason() == null && ledger.has(battleId)) {
            return Result.ALREADY;
        }
        // c. 整笔可应用：交出冻结中、账本损坏 → 延后，零副作用
        if (player.frozen()) {
            return new Result(Outcome.DEFERRED, SettlementResult.DEFERRED_FROZEN);
        }
        if (ledger.invalidReason() != null) {
            log.error("战斗结算账本损坏，结算延后（等 GM 修复） player={} battle_id={} 原因={}", Long.toUnsignedString(playerId),
                    Long.toUnsignedString(battleId), ledger.invalidReason());
            return new Result(Outcome.DEFERRED, SettlementResult.DEFERRED_LEDGER);
        }
        if (settlement.getOutcome() == com.game.proto.eBattleOutcome.BATTLE_OUTCOME_VOID) {
            if (!isValidVoidSettlement(settlement)) {
                log.error("作废战斗结算正文包含白名单外字段，整笔延后等待排查 player={} battle_id={}",
                        Long.toUnsignedString(playerId), Long.toUnsignedString(battleId));
                return new Result(Outcome.DEFERRED, SettlementResult.DEFERRED_LEDGER);
            }
            try {
                step("作废", player, battleId, () -> applyVoid(player, settlement));
            } finally {
                long evicted = ledger.record(battleId, clock.epochMillis());
                if (evicted != 0) {
                    metrics.ledgerEvicted();
                    log.error("战斗结算账本满 {}，淘汰最旧项 player={} evicted={} battle_id={}",
                            BattleLedger.CAPACITY, Long.toUnsignedString(playerId), Long.toUnsignedString(evicted),
                            Long.toUnsignedString(battleId));
                }
            }
            world.requestSave(player);
            return Result.APPLIED;
        }
        if (progressCannotBeRecorded(player, settlement)) {
            return new Result(Outcome.DEFERRED, SettlementResult.DEFERRED_LEDGER);
        }
        boolean isGuildWar = com.game.battle.engine.BattleConstants.isGuildWarMatchMode(settlement.getMatchMode());
        boolean isJianghuDuel = isJianghuDuel(settlement);
        boolean festivalBattle = isFestivalBeast(settlement);
        boolean npcIsolated = com.game.battle.engine.BattleConstants.isNpcIsolatedEncounterKind(settlement.getBossTrialKind());
        long nowMs = clock.epochMillis();
        if (settlement.getCompetitiveRanked() || settlement.getUseFreePreset() || isGuildWar || isJianghuDuel || isWuxingTower(settlement) || festivalBattle || npcIsolated) {
            // 正式人宠会武(competitive_ranked)、免费预设娱乐场(use_free_preset)、五行幻境、帮战、天墉生死状与归元城NPC玩法：零战损侵入。
            var deltaRef = new com.game.scene.progression.BattleProgressionRules.BattleProgressionDelta[] {
                    com.game.scene.progression.BattleProgressionRules.BattleProgressionDelta.NONE
            };
            long actualSilver = 0L;
            if (!festivalBattle && !npcIsolated && !isJianghuDuel) {
                var prepared = prepareProgression(player, settlement, nowMs, 0L);
                var delta = prepared.delta();
                var economyCandidate = prepared.candidateLedger();
                if (delta.silverGain() > 0L) {
                    Wallet.Change change = currency.add(player, Wallet.GOLD, delta.silverGain(), AssetAudit.Reason.BATTLE_REWARD, battleId);
                    if (!change.ok()) {
                        return new Result(Outcome.DEFERRED, SettlementResult.DEFERRED_CURRENCY);
                    }
                    actualSilver = delta.silverGain();
                }
                if (delta.ledgerChanged()) {
                    player.clientRequestLedger().setBattleEconomy(economyCandidate);
                }
                if (attributeService != null && delta.expGain() != 0L) {
                    var lp = attributeService.applyBattleExpAndLevelUp(player, delta.expGain(), pets, missions);
                    if (lp != null) {
                        delta = delta.withLevelProgress(lp);
                    }
                }
                deltaRef[0] = delta;
            }
            Map<Integer, Long> writ = Map.of();
            if (isJianghuDuel && jianghuService != null) {
                var duel = jianghuService.applySettlement(player, settlement);
                if (duel.deferredReason() != null) {
                    return new Result(Outcome.DEFERRED, duel.deferredReason());
                }
                writ = duel.consumed();
            }
            player.battleReservations().release(battleId);
            final long credited = actualSilver;
            final Map<Integer, Long> consumedWrit = writ;
            try {
                if (!isJianghuDuel) {
                    step("试炼志首领首通", player, battleId, () -> markNormalBossTrialIfCleared(player, settlement));
                }
                step("近期战果", player, battleId, () -> recordBattleResult(world, player, settlement, credited, Map.of(), consumedWrit, deltaRef[0]));
            } finally {
                long evicted = ledger.record(battleId, clock.epochMillis());
                if (evicted != 0) {
                    metrics.ledgerEvicted();
                    log.error("战斗结算账本满 {}，淘汰最旧项 player={} evicted={} battle_id={}",
                            BattleLedger.CAPACITY, Long.toUnsignedString(playerId), Long.toUnsignedString(evicted),
                            Long.toUnsignedString(battleId));
                }
            }
            world.requestSave(player);
            return Result.APPLIED;
        }
        if (carriesConfigUnknownHere(player, settlement)) {
            return new Result(Outcome.DEFERRED, SettlementResult.DEFERRED_LEDGER);
        }
        var captured = pets.prepareCapturedPets(player, settlement.getCapturedPetTableIdsList());
        if (captured.tip() != 0) return new Result(Outcome.DEFERRED, SettlementResult.DEFERRED_LEDGER);
        // 预检背包与临时格空间：两包都放不下时整批改投个人邮件（与结算同事务落盘），邮件也收不下时整笔延后。
        // 邮件在动玩家之前就备好：等银两入了账再取请求号，取不到时这批掉落就没了。
        Map<Integer, Long> overflowMailDrops = Map.of();
        List<MailOutboxEntryState> overflowMails = null;
        if (!canFitBattleDrops(player, settlement)) {
            overflowMailDrops = collectCleanBattleDrops(player, settlement);
            overflowMails = prepareOverflowMails(player, battleId, overflowMailDrops);
            if (overflowMails == null) {
                log.warn("both bags are full and the mail outbox cannot take the battle drops, deferring the whole settlement player={} battle_id={}",
                        Long.toUnsignedString(playerId), Long.toUnsignedString(battleId));
                return new Result(Outcome.DEFERRED, SettlementResult.DEFERRED_BAG_FULL);
            }
        }
        // d. 货币先行（唯一会正常失败的入账，之前不得有任何副作用）
        SettlementCurrencies currencies = SettlementCurrencies.of(settlement);
        if (currencies.verdict() != SettlementCurrencies.Verdict.VALID) {
            return rejectedCurrencies(player, settlement, currencies.verdict());
        }
        SortedMap<Integer, Long> currencyGains = currencies.gains();
        var prepared = prepareProgression(player, settlement, nowMs, currencyGains.getOrDefault(Wallet.GOLD, 0L));
        var delta = prepared.delta();
        currencyGains.put(Wallet.GOLD, delta.silverGain());
        long nowSeconds = currency.nowSeconds();
        Map<Integer, Long> blockedGains = new TreeMap<>();
        int currencyTip = precheckCurrencies(player, currencyGains, blockedGains, nowSeconds);
        if (currencyTip != 0 || !blockedGains.isEmpty()) {
            log.warn("battle settlement currency credit refused (blocked, overflow or frozen), deferring the whole settlement "
                            + "player={} battle_id={} blocked={} tip={}", Long.toUnsignedString(playerId), Long.toUnsignedString(battleId),
                    blockedGains, currencyTip);
            return new Result(Outcome.DEFERRED, SettlementResult.DEFERRED_CURRENCY);
        }
        creditCurrencies(player, battleId, currencyGains, nowSeconds);
        if (delta.ledgerChanged()) {
            player.clientRequestLedger().setBattleEconomy(prepared.candidateLedger());
        }
        final var deltaBox = new com.game.scene.progression.BattleProgressionRules.BattleProgressionDelta[] { delta };
        // e–j：货币已入账，之后任何一步出错都不得让整笔失败；k 在 finally 里登记账本
        try {
            pets.commitCapturedPets(player, captured);
            boolean writesFieldVitals = !leavesFieldVitalsAlone(settlement.getMatchMode(), settlement.getBossTrialKind());
            if (writesFieldVitals) {
                step("气血法力", player, battleId, () -> applyVitals(player, settlement));
            }
            step("宝宝", player, battleId, () -> applyPets(world, player, settlement, writesFieldVitals));
            step("经验", player, battleId, () -> {
                if (attributeService != null && deltaBox[0].expGain() != 0L) {
                    var lp = attributeService.applyBattleExpAndLevelUp(player, deltaBox[0].expGain(), pets, missions);
                    if (lp != null) {
                        deltaBox[0] = deltaBox[0].withLevelProgress(lp);
                    }
                } else if (attributeService == null && settlement.getExpGain() != 0) {
                    metrics.expIgnored();
                    log.info("战斗结算经验（没有经验系统，只记日志） player={} battle_id={} exp={}", Long.toUnsignedString(playerId),
                            Long.toUnsignedString(battleId), Long.toUnsignedString(settlement.getExpGain()));
                }
            });
            Map<Integer, Long> actualConsumed = new TreeMap<>(Integer::compareUnsigned);
            Map<Integer, Long> actualGained = new TreeMap<>(Integer::compareUnsigned);
            final List<MailOutboxEntryState> overflowMailsFinal = overflowMails;
            final boolean mailedFinal = overflowMails != null;
            final Map<Integer, Long> overflowMailFinal = overflowMailDrops;
            step("消耗", player, battleId, () -> actualConsumed.putAll(applyConsumed(player, settlement)));
            player.battleReservations().release(battleId);
            if (mailedFinal) {
                step("满包掉落转邮件", player, battleId, () -> {
                    overflowMailsFinal.forEach(player.mailOutbox()::append);
                    actualGained.putAll(overflowMailFinal);
                });
            } else {
                step("掉落", player, battleId, () -> actualGained.putAll(applyGained(player, settlement)));
            }
            step("击杀", player, battleId, () -> {
                for (BattleMonsterDefeat defeat : settlement.getDefeatedMonstersList()) {
                    missions.onMonsterKilled(player, defeat.getMonsterConfigId(), defeat.getCount());
                }
            });
            step("试炼志首领首通", player, battleId, () -> markNormalBossTrialIfCleared(player, settlement));
            step("近期战果", player, battleId, () -> {
                recordBattleResult(world, player, settlement, currencyGains, actualGained, actualConsumed, deltaBox[0], mailedFinal);
                recordHostedRecap(player, settlement, currencyGains, actualGained, deltaBox[0]);
            });
        } finally {
            long evicted = ledger.record(battleId, clock.epochMillis());
            if (evicted != 0) {
                metrics.ledgerEvicted();
                log.error("战斗结算账本满 {}，淘汰最旧项（被淘汰的局再被投递会重复发奖） player={} evicted={} battle_id={}",
                        BattleLedger.CAPACITY, Long.toUnsignedString(playerId), Long.toUnsignedString(evicted),
                        Long.toUnsignedString(battleId));
            }
        }
        // l. 尽快落盘（销账要等 durable）
        world.requestSave(player);
        log.info("battle settlement applied player={} battle_id={} outcome={} currencies={} hp={} consumed={} gained={} pets={} kills={}",
                Long.toUnsignedString(playerId), Long.toUnsignedString(battleId), settlement.getOutcome(), currencyGains,
                settlement.getHealth(), settlement.getItemsConsumedCount(), settlement.getItemsGainedCount(),
                settlement.getPetsCount(), settlement.getDefeatedMonstersCount());
        return Result.APPLIED;
    }

    private static void step(String name, ScenePlayer player, long battleId, Runnable body) {
        try {
            body.run();
        } catch (RuntimeException e) {
            log.error("战斗结算第「{}」步出错（金币已入账，其余照做、账本照记） player={} battle_id={}", name,
                    Long.toUnsignedString(player.playerId()), Long.toUnsignedString(battleId), e);
        }
    }

    /** e：气血按派生上限夹（上限 &gt; 0 才夹），法力上限 &gt; 0 才夹；夹后气血为 0 回满（is_dead 但气血 &gt; 0 不复活，同基线）。不推任何属性消息。 */
    private static void applyVitals(ScenePlayer player, BattleSettlementData settlement) {
        PlayerAttributes attributes = player.attributes();
        PlayerAttributes.Derived derived = attributes.derived();
        long health = saturate(settlement.getHealth());
        long mana = saturate(settlement.getMana());
        if (derived.maxHealth() > 0) {
            health = Math.min(health, derived.maxHealth());
        }
        if (derived.maxMana() > 0) {
            mana = Math.min(mana, derived.maxMana());
        }
        PlayerRevive.Result revived = PlayerRevive.reviveIfDead(health, mana, derived.maxHealth(), derived.maxMana());
        attributes.setHealth(revived.health());
        attributes.setMana(revived.mana());
    }

    /** f：宝宝逐个回写（不经 checkWritable；{@code writesFieldVitals} 为假的局不回写），回写过或捕到了新的才推一次 184。 */
    private void applyPets(SceneWorld world, ScenePlayer player, BattleSettlementData settlement, boolean writesFieldVitals) {
        boolean writesPets = writesFieldVitals && settlement.getPetsCount() != 0;
        if (writesPets) {
            pets.applyBattleSettlement(player, settlement.getPetsList());
        }
        if (writesPets || settlement.getCapturedPetTableIdsCount() != 0) {
            world.sendTo(player, push(notifyPetListChanged, PetListChangedS2C.newBuilder().setPets(pets.buildList(player)).build()));
        }
    }

    /** h：消耗（跳过 0；非 battle_usable 拒扣；数量夹到 uint32；按持有夹紧、格子号升序；之后只合并不重排）。 */
    private Map<Integer, Long> applyConsumed(ScenePlayer player, BattleSettlementData settlement) {
        long battleId = settlement.getBattleId();
        Map<Integer, Long> counts = new TreeMap<>(Integer::compareUnsigned);
        for (BattleItemEntry item : settlement.getItemsConsumedList()) {
            if (item.getItemTableId() == 0 || item.getCount() == 0) {
                continue;
            }
            if (!tables.battleUsable(item.getItemTableId())) {
                metrics.item(ItemKind.CONSUME_REJECTED);
                log.error("战斗结算消耗了非战斗道具（防伪造，拒扣） player={} battle_id={} item={} count={}",
                        Long.toUnsignedString(player.playerId()), Long.toUnsignedString(battleId), item.getItemTableId(),
                        Long.toUnsignedString(item.getCount()));
                continue;
            }
            counts.merge(item.getItemTableId(), clampCount(item.getCount()), (a, b) -> Math.min(a + b, UINT32_MAX));
        }
        if (counts.isEmpty()) {
            return Map.of();
        }
        // 本局消耗可动用本局预留，但绝不动用其他局的预留（PARITY 2026-11-10）
        Map<Integer, Long> deductible = new TreeMap<>(Integer::compareUnsigned);
        counts.forEach((config, wanted) -> {
            long otherReserved = player.battleReservations().reservedByOtherBattles(battleId, config);
            long maxAllowed = Math.max(0L, player.bags().bag(BagType.INVENTORY).total(config) - otherReserved);
            long cap = Math.min(wanted, maxAllowed);
            if (cap > 0L) {
                deductible.put(config, cap);
            }
        });
        Map<Integer, Long> removed = deductible.isEmpty()
                ? Map.of()
                : bags.removeClamped(player, BagType.INVENTORY, deductible, AssetAudit.Reason.ITEM_DESTROY, battleId, extra(battleId));
        counts.forEach((config, wanted) -> {
            long got = removed.getOrDefault(config, 0L);
            if (got < wanted) {
                metrics.item(ItemKind.CONSUME_CLAMPED);
                log.warn("战斗结算消耗按持有夹紧 player={} battle_id={} item={} 请求={} 实扣={}", Long.toUnsignedString(player.playerId()),
                        Long.toUnsignedString(battleId), config, wanted, got);
            }
        });
        bags.mergeOnly(player, BagType.INVENTORY);
        return removed;
    }

    /** 结算应用同帧写入本人近期战斗结果（确认落盘后才对 371/372 可见），并按游戏日上限累计装备材料自选额度。 */
    private void recordBattleResult(SceneWorld world, ScenePlayer player, BattleSettlementData settlement, long silverCredited,
                                    Map<Integer, Long> itemsGained, Map<Integer, Long> itemsConsumed,
                                    com.game.scene.progression.BattleProgressionRules.BattleProgressionDelta progressionDelta) {
        Map<Integer, Long> currenciesCredited = silverCredited > 0L ? Map.of(Wallet.GOLD, silverCredited) : Map.of();
        recordBattleResult(world, player, settlement, currenciesCredited, itemsGained, itemsConsumed, progressionDelta, false);
    }

    /** @param currenciesCredited 实际入账的货币（币种 → 数额，按币种号升序；被产出封禁跳过的不在里面） */
    private void recordBattleResult(SceneWorld world, ScenePlayer player, BattleSettlementData settlement, Map<Integer, Long> currenciesCredited,
                                    Map<Integer, Long> itemsGained, Map<Integer, Long> itemsConsumed,
                                    com.game.scene.progression.BattleProgressionRules.BattleProgressionDelta progressionDelta,
                                    boolean itemsMailed) {
        long nowMs = clock.epochMillis();
        boolean festivalBattle = isFestivalBeast(settlement);
        boolean jianghuDuel = isJianghuDuel(settlement);
        // 五行幻境借用首领试炼 1–4 的副本，但不发装备材料额度、不进试炼志（同 C++ player_battle.cpp 的 creditsMaterialReward / creditsTrialJournal）；
        // 归元城演武 / 残局 / 奇谈同样不进试炼志，其余几项由各服务自己的达标判据挡住
        boolean wuxingTower = isWuxingTower(settlement);
        boolean npcIsolated = com.game.battle.engine.BattleConstants.isNpcIsolatedEncounterKind(settlement.getBossTrialKind());
        var materialDelta = jianghuDuel || wuxingTower
                ? com.game.scene.equip.EquipmentCraftService.BattleCreditDelta.NONE
                : com.game.scene.equip.EquipmentCraftService.creditBattleMaterialRewardDelta(player, settlement, nowMs);
        if (materialDelta.tradableUnitsAdded() > 0 && world != null) {
            var rewardState = player.clientRequestLedger().materialReward();
            if (rewardState.getMigratedToV2()
                    && Integer.compareUnsigned(rewardState.getTradableEarnedTotal(), rewardState.getStage1TradableConfirmed()) > 0) {
                world.syncAccountStage1Tradable(player, nowMs);
            }
        }
        var seasonCredit = (festivalBattle || jianghuDuel || seasonService == null)
                ? com.game.scene.season.SeasonService.BattleCreditOutcome.NONE
                : seasonService.creditBattlePoints(player, settlement, nowMs);
        var trialDelta = (festivalBattle || jianghuDuel || wuxingTower || npcIsolated || trialJournalService == null)
                ? com.game.scene.trial.TrialJournalService.SettlementDelta.NONE
                : trialJournalService.applyBattleCredit(player, settlement, nowMs);
        var festivalDelta = (!festivalBattle || jianghuDuel || festivalBeastService == null)
                ? com.game.scene.festivalbeast.FestivalBeastService.SettlementDelta.NONE
                : festivalBeastService.applyBattleSettlement(player, settlement, nowMs);
        // 瑞兽迎春的胜局也给游历点（同 C++ creditsTravelPass：只排除 NPC 隔离局与生死状，前者由 isEligibleBattle 挡住）
        if (!jianghuDuel && travelPassService != null) {
            travelPassService.creditBattlePoints(player, settlement, nowMs);
        }
        var materialAfter = com.game.scene.festivalbeast.FestivalBeastService.buildMaterialSummary(player, nowMs);
        int recordedSeasonId = settlement.getSeasonId() != 0 ? settlement.getSeasonId() : seasonCredit.seasonId();
        com.game.player.store.state.BattleResultEntryState.Builder entry = com.game.player.store.state.BattleResultEntryState.newBuilder()
                .setBattleId(settlement.getBattleId())
                .setOutcome(settlement.getOutcomeValue())
                .setTeamIndex(settlement.getPlayerTeamIndex())
                .setIsDead(settlement.getIsDead())
                .setFled(settlement.getFled())
                .setSurrendered(settlement.getSurrendered())
                .setTotalRounds(settlement.getTotalRounds())
                .setFinishedAtMs(settlement.getFinishedAtMs())
                .setSettledAtMs(nowMs)
                .setMatchMode(settlement.getMatchMode())
                .setBattleConfigId(settlement.getBattleConfigId())
                .setItemsMailed(itemsMailed)
                .setMaterialCreditUnitsAdded(materialDelta.totalUnitsAdded())
                .setMaterialTradableUnitsAdded(materialDelta.tradableUnitsAdded())
                .setMaterialPvpLossIneligible(materialDelta.pvpLossIneligible())
                .setSeasonId(recordedSeasonId)
                .setTrialJournalEntryId(trialDelta.entryId())
                .addAllTrialNewlyLitSealIds(trialDelta.newlyLitSealIds())
                .setTrialNewSoloBest(trialDelta.newSoloBest())
                .setTrialNewCoopBest(trialDelta.newCoopBest())
                .setTrialVowMask(trialDelta.vowMask())
                .setTrialNewVowBest(trialDelta.newVowBest())
                .setTrialBattleId(trialDelta.battleId())
                .setMaterialAvailableUnitsAfter(materialAfter.getAvailableUnits())
                .setMaterialEarnableRemainingAfter(materialAfter.getEarnableRemainingUnits())
                .setSeasonSealPointsAdded(seasonCredit.pointsAdded())
                .setSeasonSealProgressAfter(seasonCredit.progressAfter())
                .setSeasonSealMaxPoints(seasonCredit.maxPoints())
                .setSeasonHonorNewlyUnlocked(seasonCredit.honorNewlyUnlocked())
                .setRetroHonorSeasonId(seasonCredit.retroHonorSeasonId())
                .setRetroHonorPointsAdded(seasonCredit.retroHonorPointsAdded())
                .setRetroHonorProgressAfter(seasonCredit.retroHonorProgressAfter())
                .setRetroHonorMaxPoints(seasonCredit.retroHonorMaxPoints())
                .setRetroHonorNewlyUnlocked(seasonCredit.retroHonorNewlyUnlocked());
        if (progressionDelta != null) {
            entry.setExpGain(progressionDelta.expGain())
                    .setLevelBefore(progressionDelta.levelBefore())
                    .setLevelAfter(progressionDelta.levelAfter())
                    .setTotalExpAfter(progressionDelta.totalExpAfter())
                    .setNextLevelTotalExp(progressionDelta.nextLevelTotalExp())
                    .setBattleSilverDiminished(progressionDelta.silverDiminished());
        }
        if (festivalDelta.active()) {
            entry.setFestivalActivityInstanceId(festivalDelta.activityInstanceId())
                    .setFestivalRewardIdentity(festivalDelta.rewardIdentity())
                    .setFestivalWinsBefore(festivalDelta.winsBefore())
                    .setFestivalWinsAfter(festivalDelta.winsAfter())
                    .setFestivalRequiredWins(festivalDelta.requiredWins())
                    .setFestivalNewlyEligible(festivalDelta.newlyEligible());
        }
        currenciesCredited.forEach((type, amount) -> entry.addCurrencies(com.game.player.store.state.BattleResultCurrencyState.newBuilder()
                .setCurrencyType(type)
                .setAmount(amount)));
        java.util.List<com.game.player.store.state.BattleResultItemState> gainedLines = new java.util.ArrayList<>();
        boolean truncGained = com.game.scene.player.PlayerBattleResults.fillItemLines(itemsGained, gainedLines);
        java.util.List<com.game.player.store.state.BattleResultItemState> consumedLines = new java.util.ArrayList<>();
        boolean truncConsumed = com.game.scene.player.PlayerBattleResults.fillItemLines(itemsConsumed, consumedLines);
        entry.addAllItemsGained(gainedLines)
                .addAllItemsConsumed(consumedLines)
                .setLinesTruncated(truncGained || truncConsumed);
        player.battleResults().record(entry);
    }

    /** 离线托管期间的战斗同帧累加进收获简报（只记真实入账，含改投邮件的物品件数）；隔离局不走这里，同 C++ 只在常规分支汇总。 */
    private void recordHostedRecap(ScenePlayer player, BattleSettlementData settlement, Map<Integer, Long> currenciesCredited,
                                   Map<Integer, Long> itemsGained,
                                   com.game.scene.progression.BattleProgressionRules.BattleProgressionDelta progressionDelta) {
        boolean won = (settlement.getOutcome() == com.game.proto.eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN
                && settlement.getPlayerTeamIndex() == 0)
                || (settlement.getOutcome() == com.game.proto.eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN
                && settlement.getPlayerTeamIndex() == 1);
        long expGained = progressionDelta != null ? Math.max(0L, progressionDelta.expGain()) : 0L;
        long totalItemsGained = 0L;
        for (var line : itemsGained.entrySet()) {
            if (line.getValue() > 0L) {
                totalItemsGained += line.getValue();
            }
        }
        int itemCount = totalItemsGained >= 0xFFFF_FFFFL ? 0xFFFF_FFFF : (int) totalItemsGained;
        com.game.scene.afkpass.AfkPassService.recordHostedBattleSettlement(
                player, won, expGained, currenciesCredited.getOrDefault(Wallet.GOLD, 0L), itemCount,
                Math.floorDiv(clock.epochMillis(), 1000L));
    }

    /** 任意普通难度首领试炼（boss_trial_kind 1..4 且 difficulty == 1）获胜未逃时持久标记解锁困难首领试炼；五行幻境借用同一批副本，不算。 */
    private void markNormalBossTrialIfCleared(ScenePlayer player, BattleSettlementData settlement) {
        if (settlement.getFled() || settlement.getBattleConfigId() == 0 || isWuxingTower(settlement)) {
            return;
        }
        var dungeon = tables.dungeon(settlement.getBattleConfigId());
        if (dungeon == null) {
            return;
        }
        int kind = dungeon.getBossTrialKind();
        if (kind < 1 || kind > 4 || dungeon.getDifficulty() != 1) {
            return;
        }
        boolean won = (settlement.getPlayerTeamIndex() == 0
                && settlement.getOutcome() == com.game.proto.eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN)
                || (settlement.getPlayerTeamIndex() == 1
                && settlement.getOutcome() == com.game.proto.eBattleOutcome.BATTLE_OUTCOME_SIDE_B_WIN);
        if (won) {
            player.trialJournal().markNormalBossTrialCleared();
        }
    }

    /** i：掉落（数量夹到 uint32 后按配置累加；主包失败时没进去的部分改投临时格；两处都放不下丢失并 ERROR，不让整笔失败）。 */
    private Map<Integer, Long> applyGained(ScenePlayer player, BattleSettlementData settlement) {
        long battleId = settlement.getBattleId();
        Map<Integer, Long> counts = new TreeMap<>(Integer::compareUnsigned);
        for (BattleItemEntry item : settlement.getItemsGainedList()) {
            if (item.getItemTableId() == 0 || item.getCount() == 0) {
                continue;
            }
            counts.merge(item.getItemTableId(), clampCount(item.getCount()), (a, b) -> Math.min(a + b, UINT32_MAX));
        }
        if (counts.isEmpty()) {
            return Map.of();
        }
        Bag inventory = player.bags().bag(BagType.INVENTORY);
        Map<Integer, Long> before = new TreeMap<>(Integer::compareUnsigned);
        counts.keySet().forEach(config -> before.put(config, inventory.total(config)));
        String extra = extra(battleId);
        Bag.AddResult added = bags.addItems(player, BagType.INVENTORY, counts, AssetAudit.Reason.ITEM_AWARD, battleId, extra);
        if (added.ok()) {
            return counts;
        }
        Map<Integer, Long> credited = new TreeMap<>(Integer::compareUnsigned);
        Map<Integer, Long> missing = new TreeMap<>(Integer::compareUnsigned);
        counts.forEach((config, wanted) -> {
            long got = Math.max(0L, inventory.total(config) - before.get(config));
            if (got > 0) {
                credited.put(config, got);
            }
            if (got < wanted) {
                missing.put(config, wanted - got);
            }
        });
        if (missing.isEmpty()) {
            return credited;
        }
        Bag.AddResult overflow = bags.addItems(player, BagType.TEMPORARY, missing, AssetAudit.Reason.ITEM_AWARD, battleId, extra);
        if (overflow.ok()) {
            metrics.item(ItemKind.DROP_OVERFLOW);
            log.info("战斗掉落主包放不下，改投临时格 player={} battle_id={} items={} 主包 tip={}", Long.toUnsignedString(player.playerId()),
                    Long.toUnsignedString(battleId), missing, added.tip());
            missing.forEach((config, cnt) -> credited.merge(config, cnt, Long::sum));
            return credited;
        }
        metrics.item(ItemKind.DROP_LOST);
        log.error("战斗掉落主包与临时格都放不下（或被获取封禁），道具丢失 player={} battle_id={} items={} 主包 tip={} 临时格 tip={}",
                Long.toUnsignedString(player.playerId()), Long.toUnsignedString(battleId), missing, added.tip(), overflow.tip());
        return credited;
    }

    private static boolean isJianghuDuel(BattleSettlementData settlement) {
        return settlement != null
                && settlement.getMatchMode() == com.game.battle.engine.BattleConstants.MATCH_MODE_JIANGHU_DUEL;
    }

    private static long clampCount(long count) {
        return Long.compareUnsigned(count, UINT32_MAX) > 0 ? UINT32_MAX : count;
    }

    private static long saturate(long unsigned) {
        return unsigned < 0 ? Long.MAX_VALUE : unsigned;
    }

    /** 流水附加信息（同基线 {@code {"source":"battle","battle_id":N}}）。 */
    static String extra(long battleId) {
        return "{\"source\":\"battle\",\"battle_id\":" + Long.toUnsignedString(battleId) + "}";
    }
}
