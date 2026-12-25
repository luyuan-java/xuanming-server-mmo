package com.game.scene.season;

import static com.game.battle.engine.WuxingRealmRules.BRANCH_ELITE;
import static com.game.battle.engine.WuxingRealmRules.BRANCH_SPECIAL;
import static com.game.battle.engine.WuxingRealmRules.EVENT_ENCOUNTER;
import static com.game.battle.engine.WuxingRealmRules.EVENT_REST;
import static com.game.battle.engine.WuxingRealmRules.NODE_BOSS;
import static com.game.battle.engine.WuxingRealmRules.NODE_ELITE;
import static com.game.battle.engine.WuxingRealmRules.NODE_EVENT;
import static com.game.battle.engine.WuxingRealmRules.NODE_NEED_BRANCH;
import static com.game.battle.engine.WuxingRealmRules.NODE_NORMAL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.game.battle.engine.BattleConstants;
import com.game.battle.engine.WuxingExpansionRules;
import com.game.battle.engine.WuxingRealmRules;
import com.game.player.store.state.EquipmentMaterialRewardLedgerState;
import com.game.player.store.state.PlayerState;
import com.game.player.store.state.WuxingTowerState;
import com.game.proto.AbandonWuxingTowerRunRequest;
import com.game.proto.AbandonWuxingTowerRunResponse;
import com.game.proto.BattlePetSnapshot;
import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.BattleSettlementData;
import com.game.proto.ChooseWuxingRealmBranchRequest;
import com.game.proto.ChooseWuxingRealmBranchResponse;
import com.game.proto.GetWuxingTowerStateRequest;
import com.game.proto.GetWuxingTowerStateResponse;
import com.game.proto.MessageContent;
import com.game.proto.PickWuxingTowerSigilRequest;
import com.game.proto.PickWuxingTowerSigilResponse;
import com.game.proto.PrepareBattleResponse;
import com.game.proto.ResolveWuxingRealmEventRequest;
import com.game.proto.ResolveWuxingRealmEventResponse;
import com.game.proto.StartWuxingTowerRunRequest;
import com.game.proto.StartWuxingTowerRunResponse;
import com.game.proto.WuxingTowerBattleContext;
import com.game.proto.WuxingTowerLeaderboardEntry;
import com.game.proto.WuxingTowerSettlementEcho;
import com.game.proto.WuxingTowerStateSnapshot;
import com.game.proto.eBattleOutcome;
import com.game.scene.battle.BattleFixture;
import com.game.scene.battle.BattleSettlementService;
import com.game.scene.battle.RankedPresetRules;
import com.game.scene.testing.Contracts;
import com.game.scene.world.PlayerData;
import com.game.scene.world.PlayerRepository.ProgressResult;
import com.game.scene.world.ScenePlayer;
import com.game.scene.world.Vec3;
import com.game.table.CommonErrorTip.common_error;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.Parser;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/**
 * 五行幻境 V2 的场景侧，从客户端请求、备战、收件箱结算三个生产入口一路走到底（移植 C++ {@code player_season_test.cpp} 的
 * {@code WuxingFormationTowerRunSigilPickLeaderboardAndBuildBookmarks} 与 {@code WuxingRealmV2SixNodeBranching…}）。
 * 这里的周榜是本进程那份，Redis 那份见 {@link RedisWuxingRealmLeaderboardStoreIntegrationTest}。
 */
class WuxingRealmSceneTest {

    private static final String SERVICE = "SceneSeasonClientPlayer";
    private static final int INVALID_PARAMETER = common_error.kInvalidParameter_VALUE;
    private static final int FEATURE_UNAVAILABLE = common_error.kFeatureUnavailable_VALUE;
    private static final long ONE_WEEK_MS = 7L * 24 * 3600 * 1000;
    private static final StartWuxingTowerRunRequest OWN_LOADOUT = StartWuxingTowerRunRequest.getDefaultInstance();
    private static final StartWuxingTowerRunRequest FAIR = StartWuxingTowerRunRequest.newBuilder()
            .setUseFreePreset(true).setCharacterPresetId(102).setPetPresetId(202).build();

    private final BattleFixture f = new BattleFixture();
    private long lastBattleId = 9000L;

    // ================================================================== 驱动

    private ScenePlayer enter(int sessionId, long playerId, String name) {
        f.repo.put(new PlayerData(playerId, 1, 3, 1, "look-" + playerId, 30, f.scene1.configId(),
                new Vec3(5, 5, 0), PlayerState.getDefaultInstance(), name));
        ScenePlayer player = f.reenter(sessionId, playerId, 1, f.scene1);
        f.drain();
        f.sink.clear();
        return player;
    }

    private <T extends Message> T call(ScenePlayer p, String method, Message request, Parser<T> parser)
            throws InvalidProtocolBufferException {
        long requestId = f.request(p, SERVICE, method, request);
        MessageContent reply = f.pushes(p, Contracts.REGISTRY.requireId(SERVICE, method)).stream()
                .filter(m -> m.getId() == requestId).findFirst().orElseThrow();
        return parser.parseFrom(reply.getSerializedMessage());
    }

    private WuxingTowerStateSnapshot state(ScenePlayer p) throws InvalidProtocolBufferException {
        return call(p, "GetWuxingTowerState", GetWuxingTowerStateRequest.getDefaultInstance(),
                GetWuxingTowerStateResponse.parser()).getState();
    }

    private WuxingTowerStateSnapshot start(ScenePlayer p, StartWuxingTowerRunRequest request)
            throws InvalidProtocolBufferException {
        StartWuxingTowerRunResponse reply = call(p, "StartWuxingTowerRun", request, StartWuxingTowerRunResponse.parser());
        assertThat(reply.getErrorMessage().getId()).isZero();
        return reply.getState();
    }

    /** 从待选里取第一枚。 */
    private WuxingTowerStateSnapshot pickFirst(ScenePlayer p) throws InvalidProtocolBufferException {
        WuxingTowerState before = p.season().wuxingTower();
        PickWuxingTowerSigilResponse reply = call(p, "PickWuxingTowerSigil", PickWuxingTowerSigilRequest.newBuilder()
                .setExpectedRunId(before.getRunId()).setSigilId(before.getPendingOfferSigilIds(0)).build(),
                PickWuxingTowerSigilResponse.parser());
        assertThat(reply.getErrorMessage().getId()).isZero();
        assertThat(reply.getState().getPendingOfferSigilIdsList()).isEmpty();
        assertThat(reply.getState().getActiveSigilIdsList()).endsWith(before.getPendingOfferSigilIds(0));
        return reply.getState();
    }

    private ChooseWuxingRealmBranchResponse choose(ScenePlayer p, int branch) throws InvalidProtocolBufferException {
        return call(p, "ChooseWuxingRealmBranch", ChooseWuxingRealmBranchRequest.newBuilder()
                .setExpectedRunId(p.season().wuxingTower().getRunId()).setBranch(branch).build(),
                ChooseWuxingRealmBranchResponse.parser());
    }

    private ResolveWuxingRealmEventResponse resolve(ScenePlayer p, int option) throws InvalidProtocolBufferException {
        return call(p, "ResolveWuxingRealmEvent", ResolveWuxingRealmEventRequest.newBuilder()
                .setExpectedRunId(p.season().wuxingTower().getRunId()).setOptionIndex(option).build(),
                ResolveWuxingRealmEventResponse.parser());
    }

    private PrepareBattleResponse prepare(ScenePlayer p, int dungeonId) {
        CompletableFuture<PrepareBattleResponse> reply = f.battle.prepare(
                f.prepareRequest(p.playerId(), ++lastBattleId).toBuilder().setBattleConfigId(dungeonId)
                        .setMatchMode(BattleConstants.MATCH_MODE_PVE_SOLO).setIsWuxingTower(true).build());
        f.drain();
        return BattleFixture.done(reply);
    }

    private int prepareTip(ScenePlayer p, int dungeonId) {
        return BattleFixture.tipOf(prepare(p, dungeonId));
    }

    /** 备战成功后解冻，再把这一局的胜利结算从收件箱入口应用进来；回声同引擎，取备战给的上下文。 */
    private WuxingTowerBattleContext win(ScenePlayer p, int dungeonId, int rounds) {
        PrepareBattleResponse prepared = prepare(p, dungeonId);
        assertThat(BattleFixture.tipOf(prepared)).isZero();
        WuxingTowerBattleContext context = prepared.getSnapshot().getTowerContext();
        settle(p, victory(p, dungeonId, rounds).setTowerSettlement(WuxingTowerSettlementEcho.newBuilder()
                .setWeekKey(context.getWeekKey()).setRunId(context.getRunId()).setFloor(context.getFloor())
                .setTotalRounds(rounds).setRealmVersion(context.getRealmVersion()).setNodeKind(context.getNodeKind())
                .setUseFreePreset(context.getUseFreePreset())).build());
        return context;
    }

    private BattleSettlementData.Builder victory(ScenePlayer p, int dungeonId, int rounds) {
        return BattleSettlementData.newBuilder().setBattleId(lastBattleId).setPlayerId(p.playerId())
                .setBattleConfigId(dungeonId).setMatchMode(BattleConstants.MATCH_MODE_PVE_SOLO)
                .setOutcome(eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN).setTotalRounds(rounds).setHealth(100).setMana(50);
    }

    private void settle(ScenePlayer p, BattleSettlementData settlement) {
        f.cancel(p.playerId(), settlement.getBattleId());
        f.drain();
        f.completeSaves(ProgressResult.SAVED);
        assertThat(f.settlements.applyInbox(f.world, p, settlement).outcome())
                .isEqualTo(BattleSettlementService.Outcome.APPLIED);
    }

    private static void assertNode(WuxingTowerStateSnapshot state, int floor, int nodeKind) {
        assertThat(state.getCurrentFloor()).isEqualTo(floor);
        assertThat(state.getCurrentNodeKind()).isEqualTo(nodeKind);
    }

    // ================================================================== 流程

    @Test
    void 六关两处分岔一路打通_有待选或待处理事件时不能开战() throws Exception {
        ScenePlayer p = enter(21, 2001L, "青云甲");
        assertThat(prepareTip(p, 101)).as("没有在途局").isEqualTo(FEATURE_UNAVAILABLE);

        WuxingTowerStateSnapshot s = start(p, OWN_LOADOUT);
        assertThat(s.getRunActive()).isTrue();
        assertThat(s.getRunId()).isEqualTo(1L);
        assertThat(s.getRealmVersion()).isEqualTo(2);
        assertThat(s.getMaxFloors()).isEqualTo(6);
        assertThat(s.getCurrentFloorDungeonId()).isEqualTo(101);
        assertNode(s, 1, NODE_NORMAL);
        assertThat(prepareTip(p, 103)).as("不是这一关的副本").isEqualTo(INVALID_PARAMETER);

        win(p, 101, 4);
        assertThat(state(p).getPendingOfferSigilIdsList()).hasSize(3).doesNotHaveDuplicates()
                .allMatch(WuxingRealmRules::isValidBoonId);
        assertThat(prepareTip(p, 101)).as("三选一还没选").isEqualTo(FEATURE_UNAVAILABLE);
        assertNode(pickFirst(p), 2, NODE_NEED_BRANCH);
        assertThat(prepareTip(p, 103)).as("还没选路").isEqualTo(FEATURE_UNAVAILABLE);
        assertThat(resolve(p, 1).getErrorMessage().getId()).as("还没走到奇遇").isEqualTo(INVALID_PARAMETER);
        assertThat(choose(p, 3).getErrorMessage().getId()).as("没有第三条路").isEqualTo(INVALID_PARAMETER);

        // 第 2 关右路奇遇：直接得一枚，不打就进第 3 关
        f.completeSaves(ProgressResult.SAVED);
        ChooseWuxingRealmBranchResponse encounter = choose(p, BRANCH_SPECIAL);
        assertThat(encounter.getErrorMessage().getId()).isZero();
        assertThat(f.repo.pendingProgress()).as("选路当场存盘").isPositive();
        assertNode(encounter.getState(), 2, NODE_EVENT);
        assertThat(encounter.getState().getPendingEventKind()).isEqualTo(EVENT_ENCOUNTER);
        assertThat(encounter.getState().getRouteChoiceMask()).isEqualTo(1);
        assertThat(prepareTip(p, 103)).as("奇遇还没处理").isEqualTo(FEATURE_UNAVAILABLE);
        ResolveWuxingRealmEventResponse granted = resolve(p, 1);
        assertThat(granted.getErrorMessage().getId()).isZero();
        assertThat(WuxingRealmRules.isValidBoonId(granted.getGrantedBoonId())).isTrue();
        assertThat(granted.getState().getActiveSigilIdsList()).hasSize(2).endsWith(granted.getGrantedBoonId());
        assertNode(granted.getState(), 3, NODE_NORMAL);

        // 第 4 关左路精英，之后第 5 关固定精英、第 6 关首领
        win(p, 105, 3);
        assertNode(pickFirst(p), 4, NODE_NEED_BRANCH);
        assertNode(choose(p, BRANCH_ELITE).getState(), 4, NODE_ELITE);
        win(p, 105, 2);
        assertNode(pickFirst(p), 5, NODE_ELITE);
        win(p, 105, 2);
        assertNode(pickFirst(p), 6, NODE_BOSS);
        win(p, 107, 5);

        s = state(p);
        assertThat(s.getRunActive()).isFalse();
        assertThat(s.getWeeklyClearedMask()).as("六关全亮，奇遇那一关也算").isEqualTo(0b111111);
        assertThat(s.getWeeklyBestFloor()).isEqualTo(6);
        assertThat(s.getWeeklyBestRounds()).isEqualTo(16);
        assertThat(s.getBestRoundsSelf()).isEqualTo(16);
        assertThat(s.getWeeklyLeaderboardPresetList()).isEmpty();
        assertThat(s.getWeeklyLeaderboardList()).hasSize(1);
        WuxingTowerLeaderboardEntry top = s.getWeeklyLeaderboard(0);
        assertThat(top.getPlayerId()).isEqualTo(2001L);
        assertThat(top.getPlayerName()).isEqualTo("青云甲");
        assertThat(top.getBestFloor()).isEqualTo(6);
        assertThat(top.getBestRounds()).isEqualTo(16);
        assertThat(top.getSigilIdsList()).hasSize(5);
    }

    @Test
    void 放弃清掉这一轮但保留本周成绩_周榜先比关数() throws Exception {
        ScenePlayer deeper = enter(22, 2002L, "蓬莱乙");
        ScenePlayer faster = enter(23, 2003L, "方壶丙");
        start(faster, OWN_LOADOUT);
        win(faster, 101, 1);
        start(deeper, OWN_LOADOUT);
        win(deeper, 101, 9);
        pickFirst(deeper);
        choose(deeper, BRANCH_ELITE);
        win(deeper, 103, 9);

        AbandonWuxingTowerRunResponse abandoned = call(faster, "AbandonWuxingTowerRun",
                AbandonWuxingTowerRunRequest.newBuilder().setExpectedRunId(1L).build(),
                AbandonWuxingTowerRunResponse.parser());
        assertThat(abandoned.getErrorMessage().getId()).isZero();
        assertThat(abandoned.getState().getRunActive()).isFalse();
        assertThat(abandoned.getState().getActiveSigilIdsList()).isEmpty();
        assertThat(abandoned.getState().getPendingOfferSigilIdsList()).isEmpty();
        assertThat(abandoned.getState().getWeeklyClearedMask()).isEqualTo(1);
        assertThat(abandoned.getState().getWeeklyBestFloor()).isEqualTo(1);
        assertThat(abandoned.getState().getWeeklyLeaderboardList())
                .extracting(WuxingTowerLeaderboardEntry::getPlayerId, WuxingTowerLeaderboardEntry::getRank)
                .containsExactly(tuple(2002L, 1), tuple(2003L, 2));
    }

    @Test
    void 公平试炼_非法预设拒收_换周不清在途局_旧周通关只记个人最快_低关重开不盖高关构筑() throws Exception {
        ScenePlayer p = enter(24, 2004L, "瀛洲丁");
        StartWuxingTowerRunResponse rejected = call(p, "StartWuxingTowerRun",
                FAIR.toBuilder().setCharacterPresetId(999).build(), StartWuxingTowerRunResponse.parser());
        assertThat(rejected.getErrorMessage().getId()).isEqualTo(INVALID_PARAMETER);
        assertThat(rejected.getState().getRunActive()).isFalse();

        WuxingTowerStateSnapshot started = start(p, FAIR);
        assertThat(started.getUseFreePreset()).isTrue();
        assertThat(started.getCharacterPresetId()).isEqualTo(102);
        assertThat(started.getPetPresetId()).isEqualTo(202);
        assertThat(win(p, 101, 3).getUseFreePreset()).isTrue();
        assertThat(state(p).getWeeklyLeaderboardList()).as("公平局不进本人流派榜").isEmpty();
        assertThat(state(p).getWeeklyLeaderboardPresetList()).hasSize(1);
        pickFirst(p);
        choose(p, BRANCH_SPECIAL);
        assertNode(resolve(p, 1).getState(), 3, NODE_NORMAL);

        // 停在第 3 关时跨过周一 05:00
        f.advance(ONE_WEEK_MS);
        WuxingTowerStateSnapshot nextWeek = state(p);
        assertThat(nextWeek.getRunActive()).as("没打完的一轮不清").isTrue();
        assertThat(nextWeek.getCurrentFloor()).isEqualTo(3);
        assertThat(nextWeek.getActiveSigilIdsList()).hasSize(2);
        assertThat(nextWeek.getRunWeekKey()).isEqualTo(started.getWeekKey());
        assertThat(nextWeek.getWeekKey()).isNotEqualTo(started.getWeekKey());
        assertThat(nextWeek.getWeeklyClearedMask()).as("新的一周从零记").isZero();

        // 第 4 关右路休整：把一枚奇策升一品
        win(p, 105, 2);
        assertNode(pickFirst(p), 4, NODE_NEED_BRANCH);
        assertThat(choose(p, BRANCH_SPECIAL).getState().getPendingEventKind()).isEqualTo(EVENT_REST);
        ResolveWuxingRealmEventResponse rest = resolve(p, 1);
        assertThat(rest.getErrorMessage().getId()).isZero();
        assertThat(rest.getState().getActiveSigilIdsList()).contains(rest.getGrantedBoonId());
        assertNode(rest.getState(), 5, NODE_ELITE);
        win(p, 105, 3);
        assertNode(pickFirst(p), 6, NODE_BOSS);
        win(p, 107, 4);
        WuxingTowerStateSnapshot done = state(p);
        assertThat(done.getRunActive()).isFalse();
        assertThat(done.getBestRoundsPreset()).as("3+2+3+4").isEqualTo(12);
        assertThat(done.getWeeklyBestFloorPreset()).isZero();
        assertThat(done.getWeeklyLeaderboardPresetList()).as("上周开的局不上新一周的榜").isEmpty();

        // 新一周打到第 2 关上榜后重开，只过第 1 关：榜上还是第 2 关那次的构筑
        start(p, FAIR);
        win(p, 101, 2);
        pickFirst(p);
        choose(p, BRANCH_ELITE);
        win(p, 103, 2);
        List<WuxingTowerLeaderboardEntry> best = state(p).getWeeklyLeaderboardPresetList();
        assertThat(best).hasSize(1);
        assertThat(best.get(0).getBestFloor()).isEqualTo(2);
        assertThat(best.get(0).getSigilIdsList()).hasSize(1);
        start(p, FAIR);
        win(p, 101, 1);
        assertThat(state(p).getWeeklyLeaderboardPresetList()).isEqualTo(best);
    }

    @Test
    void 旧版十关的在途局照旧推进_没有分岔() throws Exception {
        ScenePlayer p = enter(26, 2006L, "旧局己");
        p.season().setWuxingTower(WuxingTowerState.newBuilder()
                .setWeekKey(WuxingExpansionRules.computeWuxingTowerWeekKey(f.clock.epochMillis()))
                .setRunActive(true).setRunId(5L).setCurrentFloor(2).build());
        int dungeonId = WuxingExpansionRules.towerFloorDungeonId(2);
        WuxingTowerStateSnapshot s = state(p);
        assertThat(s.getRealmVersion()).isEqualTo(1);
        assertThat(s.getMaxFloors()).isEqualTo(10);
        assertThat(s.getCurrentFloorDungeonId()).isEqualTo(dungeonId);
        assertThat(choose(p, BRANCH_ELITE).getErrorMessage().getId()).isEqualTo(INVALID_PARAMETER);

        assertThat(win(p, dungeonId, 2).getRealmVersion()).isEqualTo(1);
        assertThat(state(p).getPendingOfferSigilIdsList()).hasSize(3).allMatch(WuxingExpansionRules::isValidTowerSigilId);
        assertThat(pickFirst(p).getCurrentFloor()).isEqualTo(3);
        assertThat(prepareTip(p, WuxingExpansionRules.towerFloorDungeonId(3))).isZero();
    }

    // ================================================================== 备战快照与结算隔离

    @Test
    void 公平试炼进场只用官方配装_本人流派用本人的() throws Exception {
        ScenePlayer p = enter(25, 2005L, "试剑戊");
        p.season().setEquippedFormationId(3);
        p.attributes().setHealth(0);

        start(p, OWN_LOADOUT);
        BattlePlayerSnapshot own = prepare(p, 101).getSnapshot();
        f.cancel(p.playerId(), lastBattleId);
        f.drain();
        assertThat(own.getLevel()).isEqualTo(p.level());
        assertThat(own.getPetsList()).noneMatch(BattlePetSnapshot::getCompetitiveTemporary);
        assertThat(own.getBaseAttributes().getHealth()).as("场外 0 血也满血进场").isPositive().isEqualTo(own.getMaxHealth());
        assertThat(own.getFormationId()).isEqualTo(3);
        assertThat(own.getTowerContext().getFloor()).isEqualTo(1);
        assertThat(own.getTowerContext().getUseFreePreset()).isFalse();

        start(p, FAIR);
        BattlePlayerSnapshot fair = prepare(p, 101).getSnapshot();
        RankedPresetRules.Tables ranked = f.tables.ranked();
        assertThat(fair.getPlayerId()).isEqualTo(p.playerId());
        assertThat(fair.getClassId()).isEqualTo(ranked.rule().getReferenceClassId());
        assertThat(fair.getSkillRanksMap()).containsOnlyKeys(ranked.preset(102).getSkillIdsList());
        assertThat(fair.getPetsList()).hasSize(1);
        assertThat(fair.getPets(0).getCompetitiveTemporary()).isTrue();
        assertThat(fair.getFormationId()).isEqualTo(3);
        assertThat(fair.getTowerContext().getFloor()).isEqualTo(1);
        assertThat(fair.getTowerContext().getUseFreePreset()).isTrue();
    }

    /** 幻境的战斗关借用首领试炼 1–4 普通档的副本，结算不能按首领试炼算。 */
    @Test
    void 幻境胜局不发装备材料额度_不进试炼志_不解锁困难首领() throws Exception {
        ScenePlayer p = enter(27, 2007L, "归墟庚");
        EquipmentMaterialRewardLedgerState before = p.clientRequestLedger().materialReward();
        start(p, OWN_LOADOUT);
        win(p, 101, 4);
        assertThat(p.season().wuxingTower().getPendingOfferSigilIdsList()).as("这一关确实过了").hasSize(3);
        assertThat(p.clientRequestLedger().materialReward()).isEqualTo(before);
        assertThat(p.battleResults().findByBattleId(lastBattleId).getMaterialCreditUnitsAdded()).isZero();
        assertThat(p.trialJournal().normalBossTrialCleared()).isFalse();

        // 同一个副本按普通首领试炼打：照旧发额度、解锁困难
        lastBattleId++;
        settle(p, victory(p, 101, 4).build());
        assertThat(p.battleResults().findByBattleId(lastBattleId).getMaterialCreditUnitsAdded()).isPositive();
        assertThat(p.trialJournal().normalBossTrialCleared()).isTrue();
    }
}
