package com.game.battle.engine;

import static com.game.battle.engine.TestBattles.action;
import static com.game.battle.engine.TestBattles.addPlayer;
import static com.game.battle.engine.TestBattles.request;
import static com.game.battle.engine.TestTables.BUFF_POISON;
import static com.game.battle.engine.TestTables.DUNGEON_WITH_DROP;
import static com.game.battle.engine.TestTables.ITEM_MANA_POTION;
import static com.game.battle.engine.TestTables.ITEM_POTION;
import static com.game.battle.engine.TestTables.MONSTER_ID;
import static com.game.battle.engine.TestTables.MONSTER_WITH_DROP;
import static com.game.battle.engine.TestTables.PLAYER_A;
import static com.game.battle.engine.TestTables.PLAYER_B;
import static com.game.battle.engine.TestTables.SKILL_NUKE;
import static com.game.battle.engine.TestTables.assertConfiguredRewards;
import static com.game.battle.engine.TestTables.assertNoRewards;
import static com.game.battle.engine.TestTables.configureRandomRewardPool;
import static com.game.battle.engine.TestTables.standard;
import static com.game.battle.engine.TestTables.withDrops;
import static com.game.proto.eBattleActionType.BATTLE_ACTION_ATTACK;
import static com.game.proto.eBattleActionType.BATTLE_ACTION_DEFEND;
import static com.game.proto.eBattleActionType.BATTLE_ACTION_SKILL;
import static com.game.proto.eBattleOutcome.BATTLE_OUTCOME_ONGOING;
import static com.game.proto.eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.game.proto.BattleCurrencyGain;
import com.game.proto.BattleItemEntry;
import com.game.proto.BattleRandomItemReward;
import com.game.proto.BattleRewardConfig;
import com.game.proto.BattleRewardProfile;
import com.game.proto.BattleSettlementData;
import com.game.proto.CreateBattleRequest;
import com.game.table.load.TableLoadException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * PVE 每局固定奖励档（规格 §6.5）。引擎用例移植基线 {@code turn_battle_engine_test.cpp} 的
 * {@code VictoryRollsConfiguredItemsIntoSettlement} 起那一组，配置校验移植 {@code table_battle_data_provider_test.cpp} 的
 * {@code BattleRewards*}；抽取序列另有一组金样，由独立写的 mt19937_64 + SplitMix64 脚本算出。
 */
class BattleRewardTest {

    private static final int PVE_SOLO = BattleConstants.MATCH_MODE_PVE_SOLO;
    private static final int PVE_TEAM = BattleConstants.MATCH_MODE_PVE_TEAM;
    private static final int PVP_1V1 = 3;
    private static final int UINT32_MAX = -1;

    // ---- 终局发奖 ----

    @Test
    void 胜利按配置抽道具进结算_重复读取一致() {
        BattleSettlementData settlement = killMonster(withDrops(), 42).buildSettlement(PLAYER_A);
        assertConfiguredRewards(settlement);
        assertThat(settlement.getItemsGainedList()).containsExactly(item(ITEM_POTION, 2));
    }

    @Test
    void 抽取次数为0不发道具_怪物表的必掉列不起作用() {
        MemoryBattleData data = withDrops();
        data.addBattleReward(DUNGEON_WITH_DROP).setItemDraws(0);
        assertThat(killMonster(data, 42).buildSettlement(PLAYER_A).getItemsGainedList()).isEmpty();
    }

    @Test
    void 一二五人队每人都是全额_抽到什么只看种子与玩家() {
        Map<Long, BattleSettlementData> firstSeen = new HashMap<>();
        for (int teamSize : new int[] {1, 2, 5}) {
            for (boolean reversed : new boolean[] {false, true}) {
                String where = "team_size=" + teamSize + " reversed=" + reversed;
                MemoryBattleData data = standard(); // 没有怪物组：每名玩家对一只 300 血的兜底怪
                configureRandomRewardPool(data, 0, 8);
                CreateBattleRequest.Builder request = request(9800 + teamSize, teamSize == 1 ? PVE_SOLO : PVE_TEAM, 77);
                for (int i = 0; i < teamSize; i++) {
                    addPlayer(request, PLAYER_A + (reversed ? teamSize - i - 1 : i), 0, 10000, 10000, 20, 100, 0, 240);
                }
                TurnBattleEngine engine = TestBattles.start(request, data);
                assertNoRewards(engine.buildSettlement(PLAYER_A)); // 没打完什么都没有
                for (int i = 0; i < teamSize; i++) {
                    engine.submitAction(PLAYER_A + i, action(BATTLE_ACTION_SKILL, MONSTER_ID + i, SKILL_NUKE));
                }
                engine.resolveCurrentRound();
                assertThat(engine.outcome()).as(where).isEqualTo(BATTLE_OUTCOME_SIDE_A_WIN);
                for (int i = 0; i < teamSize; i++) {
                    long playerId = PLAYER_A + i;
                    BattleSettlementData settlement = engine.buildSettlement(playerId);
                    assertConfiguredRewards(settlement);
                    assertThat(drawCount(settlement)).as(where).isEqualTo(8);
                    BattleSettlementData earlier = firstSeen.putIfAbsent(playerId, settlement);
                    if (earlier != null) {
                        assertThat(settlement.getItemsGainedList()).as(where).isEqualTo(earlier.getItemsGainedList());
                    }
                }
            }
        }
        // 金样：种子 77，301 ×2 权重 1、302 ×3 权重 3，抽 8 次
        assertThat(firstSeen.get(PLAYER_A).getItemsGainedList()).containsExactly(item(ITEM_POTION, 4), item(ITEM_MANA_POTION, 18));
        assertThat(firstSeen.get(5003L).getItemsGainedList()).containsExactly(item(ITEM_MANA_POTION, 24));
        assertThat(firstSeen.get(5004L).getItemsGainedList()).containsExactly(item(ITEM_POTION, 8), item(ITEM_MANA_POTION, 12));
        assertThat(firstSeen.get(5005L).getItemsGainedList()).containsExactly(item(ITEM_POTION, 6), item(ITEM_MANA_POTION, 15));
    }

    @Test
    void 副本自己的奖励档覆盖默认档的额度与抽数() {
        MemoryBattleData data = withDrops();
        BattleRewardProfile.Builder profile = data.addBattleReward(DUNGEON_WITH_DROP).setExpGain(1234).setItemDraws(3);
        profile.getCurrenciesBuilder(0).setAmount(456);
        BattleSettlementData settlement = killMonster(data, 42).buildSettlement(PLAYER_A);
        assertThat(settlement.getExpGain()).isEqualTo(1234);
        assertThat(settlement.getGoldGain()).isZero();
        assertThat(settlement.getCurrencyGainsList()).extracting(BattleCurrencyGain::getAmount).containsExactly(456L, 11L, 17L);
        assertThat(settlement.getItemsGainedList()).containsExactly(item(ITEM_POTION, 6));
    }

    @Test
    void 奖励档开局就冻结_终局后再结算与再读都不重抽() {
        MemoryBattleData data = withDrops();
        TurnBattleEngine engine = startOneShot(data, 42);
        data.clearBattleRewards();
        finish(engine);
        BattleSettlementData settlement = engine.buildSettlement(PLAYER_A);
        assertConfiguredRewards(settlement);
        assertThat(settlement.getItemsGainedList()).containsExactly(item(ITEM_POTION, 2));
        for (int read = 0; read < 3; read++) {
            engine.resolveCurrentRound();
            assertThat(engine.buildSettlement(PLAYER_A)).isEqualTo(settlement);
        }
    }

    @Test
    void 随机池有放回地抽满次数_按道具号升序_两种都抽得到() {
        Set<Integer> seenItems = new HashSet<>();
        Set<List<BattleItemEntry>> seenResults = new HashSet<>();
        for (long seed = 1; seed <= 32; seed++) {
            MemoryBattleData data = withDrops();
            configureRandomRewardPool(data, DUNGEON_WITH_DROP, 6);
            BattleSettlementData settlement = killMonster(data, seed).buildSettlement(PLAYER_A);
            assertThat(drawCount(settlement)).as("seed=%d", seed).isEqualTo(6);
            assertThat(settlement.getItemsGainedList()).extracting(BattleItemEntry::getItemTableId).doesNotHaveDuplicates().isSorted();
            settlement.getItemsGainedList().forEach(gained -> seenItems.add(gained.getItemTableId()));
            seenResults.add(settlement.getItemsGainedList());
        }
        assertThat(seenItems).containsExactlyInAnyOrder(ITEM_POTION, ITEM_MANA_POTION);
        assertThat(seenResults).hasSizeGreaterThan(1);
    }

    @Test
    void 发奖不耗战斗随机数_也不改变战斗事件() {
        MemoryBattleData noDraw = withDrops();
        noDraw.addBattleReward(DUNGEON_WITH_DROP).setItemDraws(0);
        MemoryBattleData manyDraws = withDrops();
        configureRandomRewardPool(manyDraws, DUNGEON_WITH_DROP, 100);
        TurnBattleEngine noDrawEngine = startOneShot(noDraw, 93);
        TurnBattleEngine drawEngine = startOneShot(manyDraws, 93);
        noDrawEngine.submitAction(PLAYER_A, action(BATTLE_ACTION_ATTACK));
        drawEngine.submitAction(PLAYER_A, action(BATTLE_ACTION_ATTACK));
        assertThat(drawEngine.resolveCurrentRound()).isEqualTo(noDrawEngine.resolveCurrentRound());
        assertThat(drawEngine.outcome()).isEqualTo(BATTLE_OUTCOME_SIDE_A_WIN);
        assertThat(drawEngine.rngDrawsForTest()).isEqualTo(noDrawEngine.rngDrawsForTest());
        assertThat(noDrawEngine.buildSettlement(PLAYER_A).getItemsGainedList()).isEmpty();
        assertThat(drawCount(drawEngine.buildSettlement(PLAYER_A))).isEqualTo(100);
    }

    @Test
    void 胜利奖励与记到自己名下的击杀数无关() {
        TurnBattleEngine engine = startOneShot(withDrops(), 42);
        assertThat(engine.addBuffForTest(MONSTER_ID, BUFF_POISON, 0)).isTrue(); // 没有施加者的毒：谁也不记击杀
        engine.submitAction(PLAYER_A, action(BATTLE_ACTION_DEFEND));
        engine.resolveCurrentRound();
        assertThat(engine.outcome()).isEqualTo(BATTLE_OUTCOME_SIDE_A_WIN);
        BattleSettlementData settlement = engine.buildSettlement(PLAYER_A);
        assertThat(settlement.getDefeatedMonstersList()).isEmpty();
        assertConfiguredRewards(settlement);
        assertThat(settlement.getItemsGainedList()).containsExactly(item(ITEM_POTION, 2));
    }

    @Test
    void 人数放大出来的怪不放大奖励() {
        MemoryBattleData data = standard();
        data.addMonster(7101).setHealth(30).setStrength(1).setSpeed(12).setExpReward(10).setGoldReward(5);
        data.addMonster(7102).setHealth(30).setStrength(1).setSpeed(12).setExpReward(15).setGoldReward(7);
        data.setDungeonMonsters(TestTables.DUNGEON_CONFIG, 7101, 7102);
        data.setDungeonMonstersPerPlayer(TestTables.DUNGEON_CONFIG, 1);
        CreateBattleRequest.Builder request = request(9613, PVE_TEAM, 5);
        for (int i = 0; i < 3; i++) {
            addPlayer(request, PLAYER_A + i, 0, 1000, 1000, 20, 10, 0, 240); // 普攻 30，一刀一只
        }
        TurnBattleEngine engine = TestBattles.start(request, data);
        for (int round = 0; round < 30 && engine.outcome() == BATTLE_OUTCOME_ONGOING; round++) {
            for (int i = 0; i < 3; i++) {
                engine.submitAction(PLAYER_A + i, action(BATTLE_ACTION_ATTACK));
            }
            engine.resolveCurrentRound();
        }
        assertThat(engine.outcome()).isEqualTo(BATTLE_OUTCOME_SIDE_A_WIN);
        for (int i = 0; i < 3; i++) {
            BattleSettlementData settlement = engine.buildSettlement(PLAYER_A + i);
            assertThat(settlement.getDefeatedMonstersList()).as("三人对三只，个个记击杀").hasSize(3);
            assertConfiguredRewards(settlement);
        }
    }

    @Test
    void 抽取按配置的权重() {
        MemoryBattleData data = withDrops();
        configureRandomRewardPool(data, DUNGEON_WITH_DROP, 100);
        BattleRewardProfile.Builder profile = data.addBattleReward(DUNGEON_WITH_DROP);
        profile.getRandomItemsBuilder(0).setWeight(UINT32_MAX); // 权重按无符号算
        profile.getRandomItemsBuilder(1).setWeight(1);
        BattleItemEntry first = killMonster(data, 42).buildSettlement(PLAYER_A).getItemsGained(0);
        assertThat(first.getItemTableId()).isEqualTo(ITEM_POTION);
        // 固定种子下的大权重应占绝大多数；等概率抽取或忽略权重都过不了
        assertThat(first.getCount()).isGreaterThanOrEqualTo(190);
    }

    // ---- 开局门槛 ----

    @Test
    void 没有奖励档时PVE拒绝开局_PVP不需要奖励档() {
        MemoryBattleData data = standard();
        data.clearBattleRewards();
        CreateBattleRequest.Builder request = request(9814, PVE_SOLO, 42);
        addPlayer(request, PLAYER_A, 0, 1000, 1000, 500, 0, 0, 500);
        assertRejected(request, data);

        request.setMatchMode(PVP_1V1);
        addPlayer(request, PLAYER_B, 1, 1, 1, 0, 0, 0, 12);
        TurnBattleEngine engine = TestBattles.start(request, data);
        engine.submitAction(PLAYER_A, action(BATTLE_ACTION_ATTACK, PLAYER_B));
        engine.resolveCurrentRound();
        assertThat(engine.outcome()).isEqualTo(BATTLE_OUTCOME_SIDE_A_WIN);
        assertNoRewards(engine.buildSettlement(PLAYER_A));
    }

    @Test
    void PVP获胜不发PVE奖励() {
        MemoryBattleData data = standard();
        configureRandomRewardPool(data, 0, 6);
        CreateBattleRequest.Builder request = request(9815, PVP_1V1, 42);
        addPlayer(request, PLAYER_A, 0, 1000, 1000, 500, 0, 0, 500);
        addPlayer(request, PLAYER_B, 1, 1, 1, 0, 0, 0, 12);
        TurnBattleEngine engine = TestBattles.start(request, data);
        engine.submitAction(PLAYER_A, action(BATTLE_ACTION_ATTACK, PLAYER_B));
        engine.resolveCurrentRound();
        assertThat(engine.outcome()).isEqualTo(BATTLE_OUTCOME_SIDE_A_WIN);
        assertNoRewards(engine.buildSettlement(PLAYER_A));
        assertNoRewards(engine.buildSettlement(PLAYER_B));
    }

    static List<Consumer<BattleRewardProfile.Builder>> 坏奖励档() {
        return List.of(
                p -> p.getRandomItemsBuilder(0).setWeight(0),
                p -> p.getRandomItemsBuilder(0).setCount(0),
                p -> p.getRandomItemsBuilder(0).setItemTableId(999999),
                p -> p.clearRandomItems(),
                p -> p.setItemDraws(101),
                p -> p.setItemDraws(2).getRandomItemsBuilder(0).setCount(UINT32_MAX),
                p -> p.addRandomItems(p.getRandomItems(0)),
                p -> p.addCurrencies(p.getCurrencies(0)),
                p -> p.getCurrenciesBuilder(0).setCurrencyType(99),
                p -> p.getCurrenciesBuilder(0).setAmount(-1L)); // uint64 的最大值
    }

    @ParameterizedTest
    @MethodSource("坏奖励档")
    void 数据源给出不合法的奖励档时拒绝开局(Consumer<BattleRewardProfile.Builder> corruption) {
        MemoryBattleData data = withDrops();
        corruption.accept(data.addBattleReward(DUNGEON_WITH_DROP));
        CreateBattleRequest.Builder request = request(9816, PVE_SOLO, 42).setBattleConfigId(DUNGEON_WITH_DROP);
        addPlayer(request, PLAYER_A, 0, 1000, 1000, 500, 0, 0, 500);
        assertRejected(request, data);
    }

    // ---- 配置装载 ----

    @Test
    void 选档_副本自己的通用档优先_没有就用默认档() {
        BattleRewards rewards = load(profile(0, "", 10), profile(7, "", 20), profile(7, "control", 30));
        assertThat(rewards.find(8).getExpGain()).isEqualTo(10);
        assertThat(rewards.find(7).getExpGain()).as("带策略键的档只校验、不选用").isEqualTo(20);
    }

    @Test
    void 装载拒绝不合法的配置() {
        assertThatThrownBy(() -> load()).isInstanceOf(TableLoadException.class).hasMessageContaining("1..256 profiles");
        assertThatThrownBy(() -> load(profile(7, "", 1))).isInstanceOf(TableLoadException.class)
                .hasMessageContaining("missing default profile");
        assertThatThrownBy(() -> load(profile(0, "", 1), profile(0, "", 2))).isInstanceOf(TableLoadException.class)
                .hasMessageContaining("duplicate profile");
        // 只有策略档没有通用档，等于缺默认档
        assertThatThrownBy(() -> load(profile(0, "control", 1))).isInstanceOf(TableLoadException.class)
                .hasMessageContaining("missing default profile");
        assertThatThrownBy(() -> load(profile(0, "", 1), profile(0, "k".repeat(65), 1))).isInstanceOf(TableLoadException.class)
                .hasMessageContaining("strategy_key");
        assertThatThrownBy(() -> load(profile(0, "", 1), profile(7, "", 1).toBuilder().addRandomItems(
                BattleRandomItemReward.newBuilder().setItemTableId(999999).setCount(1).setWeight(1)).build()))
                .isInstanceOf(TableLoadException.class).hasMessageContaining("999999").hasMessageContaining("battle_config_id=7");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3})
    void 四种货币都可以配(int currencyType) {
        BattleRewardProfile profile = profile(0, "", 0).toBuilder()
                .addCurrencies(BattleCurrencyGain.newBuilder().setCurrencyType(currencyType).setAmount(Long.MAX_VALUE)).build();
        assertThat(load(profile).find(0).getCurrencies(0).getCurrencyType()).isEqualTo(currencyType);
    }

    // ---- 工具 ----

    /** 单人打副本 62 的一血怪，一刀结束。 */
    private static TurnBattleEngine killMonster(MemoryBattleData data, long seed) {
        TurnBattleEngine engine = startOneShot(data, seed);
        finish(engine);
        return engine;
    }

    private static TurnBattleEngine startOneShot(MemoryBattleData data, long seed) {
        assertThat(data.dungeonMonsterIds(DUNGEON_WITH_DROP)).containsExactly(MONSTER_WITH_DROP);
        CreateBattleRequest.Builder request = request(9301, PVE_SOLO, seed).setBattleConfigId(DUNGEON_WITH_DROP);
        addPlayer(request, PLAYER_A, 0, 1000, 1000, 500, 0, 37, 500);
        return TestBattles.start(request, data);
    }

    private static void finish(TurnBattleEngine engine) {
        engine.submitAction(PLAYER_A, action(BATTLE_ACTION_ATTACK));
        engine.resolveCurrentRound();
        assertThat(engine.outcome()).isEqualTo(BATTLE_OUTCOME_SIDE_A_WIN);
        assertThat(engine.buildSettlement(PLAYER_A)).isEqualTo(engine.buildSettlement(PLAYER_A));
    }

    /** 由件数反推抽了几次（301 每次 2 件、302 每次 3 件）。 */
    private static long drawCount(BattleSettlementData settlement) {
        long draws = 0;
        for (BattleItemEntry gained : settlement.getItemsGainedList()) {
            assertThat(gained.getItemTableId()).isIn(ITEM_POTION, ITEM_MANA_POTION);
            int perDraw = gained.getItemTableId() == ITEM_POTION ? 2 : 3;
            assertThat(gained.getCount() % perDraw).isZero();
            draws += gained.getCount() / perDraw;
        }
        return draws;
    }

    private static void assertRejected(CreateBattleRequest.Builder request, MemoryBattleData data) {
        BattleStart start = TurnBattleEngine.start(request.build(), data);
        assertThat(start).isInstanceOf(BattleStart.Rejected.class);
        assertThat(((BattleStart.Rejected) start).reason()).isEqualTo(InitRejection.INVALID_REWARD_PROFILE);
    }

    private static BattleItemEntry item(int itemTableId, long count) {
        return BattleItemEntry.newBuilder().setItemTableId(itemTableId).setCount(count).build();
    }

    private static BattleRewardProfile profile(int battleConfigId, String strategyKey, long exp) {
        return BattleRewardProfile.newBuilder().setBattleConfigId(battleConfigId).setStrategyKey(strategyKey).setExpGain(exp).build();
    }

    private static BattleRewards load(BattleRewardProfile... profiles) {
        return new BattleRewards(BattleRewardConfig.newBuilder().addAllProfiles(List.of(profiles)).build(), standard()::item);
    }
}
