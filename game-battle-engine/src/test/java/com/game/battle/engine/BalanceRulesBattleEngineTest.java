package com.game.battle.engine;

import static com.game.battle.engine.SeasonBattleFixture.*;
import static com.game.battle.engine.TestBattles.action;
import static com.game.battle.engine.TestBattles.petActor;
import static com.game.battle.engine.TestBattles.stateActor;
import static com.game.proto.eBattleActionType.BATTLE_ACTION_DEFEND;
import static com.game.proto.eBattleEventType.BATTLE_EVENT_HEAL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.game.proto.BattlePetSnapshot;
import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.CreateBattleRequest;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 第三、四轮平衡规则：对人战行动控制的目标上限、共用冷却、命中系数与递减，技能表的对人百分比，阵法速度，怪物按入场等级缩放。
 * 逐条移植 C++ {@code season_battle_test.cpp} / {@code equipment_v1_battle_test.cpp} / {@code festival_beast_battle_test.cpp}，
 * 命中率用固定种子统计，容差照 C++。
 */
class BalanceRulesBattleEngineTest {

    private static final int FREEZE = 8951;
    private static final int SECOND_FREEZE = 8952;
    private static final int SEAL = 8953;
    private static final int STRIKE = 8961;
    private static final int HEAL = 8962;
    private static final int DUNGEON = 101;
    private static final int SEEDS = 400;

    /** 对人战单次控制命中率的顶：先夹到 85%，再乘命中系数。 */
    private static final double TOP_PVP_CONTROL_CHANCE = .85 * BattleConstants.PVP_ACTION_CONTROL_CHANCE_FACTOR;

    /** 风扬阵（+2%）让 HERO 1000 → 1020 抢在 ENEMY 1015 之前；他的宝宝仍按自身 1000 出手，排在对面宝宝 1010 之后。 */
    @Test
    void 阵法速度只加人物不加宝宝() {
        CreateBattleRequest.Builder request = duel();
        player(request, HERO).setFormationId(3).getBaseAttributesBuilder().setSpeed(1000);
        player(request, ENEMY).getBaseAttributesBuilder().setSpeed(1015);
        addPet(player(request, HERO), 77101, 1000);
        addPet(player(request, ENEMY), 77102, 1010);

        TurnBattleEngine engine = TestBattles.start(request, new MemoryBattleData());
        long heroPet = petActor(engine.buildStateSnapshot(), 77101).getActorId();
        long enemyPet = petActor(engine.buildStateSnapshot(), 77102).getActorId();
        heroRound(engine, action(BATTLE_ACTION_DEFEND));

        assertThat(engine.lastActionOrder()).containsExactly(HERO, ENEMY, enemyPet, heroPet);
    }

    // ---- 行动控制 ----

    @Test
    void 对人战行动控制只打所选目标_打怪仍按表里的目标数() {
        MemoryBattleData data = new MemoryBattleData();
        addGroupFreezeSkill(data, FREEZE, 0.5);
        CreateBattleRequest.Builder request = duel();
        learn(player(request, HERO), FREEZE);
        addPet(player(request, ENEMY), 77202, 10);
        TurnBattleEngine pvp = TestBattles.start(request, data);
        assertThat(rolledTargets(heroRound(pvp, cast(ENEMY, FREEZE)), HERO, FREEZE)).containsExactly(ENEMY);

        MemoryBattleData pveData = trialData(DUNGEON, BattleConstants.BOSS_TRIAL_KIND_BREAK_REJUV, 1, 15, 6000);
        addGroupFreezeSkill(pveData, FREEZE, 0.5);
        CreateBattleRequest.Builder pveRequest = trial(5201, DUNGEON, 100);
        learn(pveRequest.getPlayersBuilder(0), FREEZE);
        TurnBattleEngine pve = TestBattles.start(pveRequest, pveData);
        pve.submitAction(TRIAL_HERO, cast(boss(pve.buildStateSnapshot()).getActorId(), FREEZE));
        assertThat(rolledTargets(pve.resolveCurrentRound(), TRIAL_HERO, FREEZE)).as("首领与护卫都被判定").hasSize(2);
    }

    @Test
    void 每侧三人时行动控制最多两个目标_其余控制技能一起冷却() {
        MemoryBattleData data = new MemoryBattleData();
        CreateBattleRequest.Builder request = duel().setMatchMode(7); // MATCH_MODE_PVP_TEAM
        addDuelist(request, 102, 0, 300);
        addDuelist(request, 103, 0, 300);
        addDuelist(request, 202, 1, 200);
        addDuelist(request, 203, 1, 200);
        for (int skillId : new int[]{FREEZE, SECOND_FREEZE}) {
            addGroupFreezeSkill(data, skillId, 0.5);
            data.addSkill(skillId).setCooldownRounds(3);
        }
        learn(player(request, HERO), FREEZE, SECOND_FREEZE);

        TurnBattleEngine engine = TestBattles.start(request, data);
        for (long id : new long[]{102, 103, 202, 203}) {
            engine.submitAction(id, action(BATTLE_ACTION_DEFEND));
        }
        List<Long> rolled = rolledTargets(heroRound(engine, cast(ENEMY, FREEZE)), HERO, FREEZE);
        assertThat(rolled).hasSize(2).startsWith(ENEMY);

        Map<Integer, Integer> cooldowns = stateActor(engine.buildStateSnapshot(), HERO).getSkillCooldownRoundsMap();
        assertThat(cooldowns).containsKeys(FREEZE, SECOND_FREEZE);
        assertThat(cooldowns.get(SECOND_FREEZE)).as("没放的那个控制技能进入同样的冷却").isEqualTo(cooldowns.get(FREEZE));
    }

    /** 表里命中率取 0.8、双方没有装备命中与抗性，碰不到 5%~85% 的夹取：对人战应在 64% 上下，打怪仍是 80%。 */
    @Test
    void 行动控制的命中系数只在对人战生效() {
        MemoryBattleData data = new MemoryBattleData();
        addGroupFreezeSkill(data, FREEZE, 0.8);
        CreateBattleRequest.Builder request = duel();
        learn(player(request, HERO), FREEZE);
        MemoryBattleData pveData = trialData(DUNGEON, BattleConstants.BOSS_TRIAL_KIND_BREAK_REJUV, 1, 15, 6000);
        addGroupFreezeSkill(pveData, FREEZE, 0.8);
        CreateBattleRequest.Builder pveRequest = trial(5203, DUNGEON, 100);
        learn(pveRequest.getPlayersBuilder(0), FREEZE);

        int pvpLanded = 0;
        int pveLanded = 0;
        for (int seed = 1; seed <= SEEDS; seed++) {
            TurnBattleEngine pvp = TestBattles.start(request.setSeed(seed), data);
            if (landed(heroRound(pvp, cast(ENEMY, FREEZE)), ENEMY, FREEZE * 10)) {
                pvpLanded++;
            }
            TurnBattleEngine pve = TestBattles.start(pveRequest.setSeed(seed), pveData);
            long bossId = boss(pve.buildStateSnapshot()).getActorId();
            pve.submitAction(TRIAL_HERO, cast(bossId, FREEZE));
            if (landed(pve.resolveCurrentRound(), bossId, FREEZE * 10)) {
                pveLanded++;
            }
        }
        assertThat((double) pvpLanded / SEEDS).isCloseTo(0.8 * BattleConstants.PVP_ACTION_CONTROL_CHANCE_FACTOR, within(.08));
        assertThat((double) pveLanded / SEEDS).isCloseTo(0.8, within(.08));
    }

    @Test
    void 连续中控的命中逐次折半_窗口内第四次必定免疫() {
        MemoryBattleData data = new MemoryBattleData();
        addSealSkill(data, SEAL, 1);
        CreateBattleRequest.Builder request = duel();
        learn(player(request, HERO), SEAL);

        int firstLanded = 0;
        int secondAfterLanded = 0;
        int firstMissed = 0;
        int secondAfterMissed = 0;
        int threeLanded = 0;
        for (int seed = 1; seed <= SEEDS; seed++) {
            TurnBattleEngine engine = TestBattles.start(request.setSeed(seed), data);
            boolean[] hits = new boolean[4];
            for (int i = 0; i < hits.length; i++) {
                hits[i] = sealLands(engine);
            }
            boolean firstThree = hits[0] && hits[1] && hits[2];
            assertThat(firstThree && hits[3]).as("种子 %s 四连中", seed).isFalse();
            if (firstThree) {
                threeLanded++;
            }
            if (hits[0]) {
                firstLanded++;
                secondAfterLanded += hits[1] ? 1 : 0;
            } else {
                firstMissed++;
                secondAfterMissed += hits[1] ? 1 : 0;
            }
        }
        assertThat(firstLanded).isGreaterThan(230);
        assertThat((double) secondAfterLanded / firstLanded)
                .isCloseTo(TOP_PVP_CONTROL_CHANCE * BattleConstants.CONTROL_DIMINISH_FACTORS[1], within(.12));
        assertThat(firstMissed).isGreaterThan(80);
        assertThat((double) secondAfterMissed / firstMissed).as("上一次没中不折算").isGreaterThan(.5);
        assertThat(threeLanded).as("至少有一局走到免疫分支").isPositive();
    }

    /** 间隔比清零回合少 1 仍在窗口内（× 0.5）；间隔等于清零回合就回到没递减过。 */
    @Test
    void 满三回合没再中控就清掉递减() {
        MemoryBattleData data = new MemoryBattleData();
        addSealSkill(data, SEAL, 1);
        CreateBattleRequest.Builder request = duel();
        learn(player(request, HERO), SEAL);
        double inWindow = laterLandedRate(request, data, BattleConstants.CONTROL_DIMINISH_RESET_ROUNDS - 1);
        double cleared = laterLandedRate(request, data, BattleConstants.CONTROL_DIMINISH_RESET_ROUNDS);
        assertThat(inWindow).isCloseTo(TOP_PVP_CONTROL_CHANCE * BattleConstants.CONTROL_DIMINISH_FACTORS[1], within(.14));
        assertThat(cleared).isGreaterThan(.54);
    }

    /** 首次中控后隔 gap 回合再放一次，返回第二次的落地率。 */
    private static double laterLandedRate(CreateBattleRequest.Builder request, MemoryBattleData data, int gap) {
        int firstLanded = 0;
        int laterLanded = 0;
        for (int seed = 1; seed <= 300; seed++) {
            TurnBattleEngine engine = TestBattles.start(request.setSeed(seed), data);
            boolean first = sealLands(engine);
            for (int quiet = 1; quiet < gap; quiet++) {
                heroRound(engine, action(BATTLE_ACTION_DEFEND));
            }
            if (first) {
                firstLanded++;
                laterLanded += sealLands(engine) ? 1 : 0;
            }
        }
        assertThat(firstLanded).isGreaterThan(160);
        return (double) laterLanded / firstLanded;
    }

    private static boolean sealLands(TurnBattleEngine engine) {
        return landed(heroRound(engine, cast(ENEMY, SEAL)), ENEMY, SEAL * 10);
    }

    /** 控制递减只护玩家和宝宝：首领每次约 85%，40 局里四连中几乎必然出现；玩家目标第 4 次必免疫，永远出不来。 */
    @Test
    void 怪物不吃控制递减() {
        MemoryBattleData data = trialData(DUNGEON, BattleConstants.BOSS_TRIAL_KIND_NONE, 0, 12, 500_000);
        addSealSkill(data, SEAL, 1);
        CreateBattleRequest.Builder request = trial(5204, DUNGEON, 2000);
        learn(request.getPlayersBuilder(0), SEAL);

        boolean fourInARow = false;
        for (int seed = 1; seed <= 40 && !fourInARow; seed++) {
            TurnBattleEngine engine = TestBattles.start(request.setSeed(seed), data);
            long bossId = boss(engine.buildStateSnapshot()).getActorId();
            int hits = 0;
            for (int round = 0; round < 4; round++) {
                engine.submitAction(TRIAL_HERO, cast(bossId, SEAL));
                hits += landed(engine.resolveCurrentRound(), bossId, SEAL * 10) ? 1 : 0;
            }
            fourInARow = hits == 4;
        }
        assertThat(fourInARow).isTrue();
    }

    // ---- 技能表的对人百分比 ----

    @Test
    void 技能的对人伤害百分比只在对人战生效() {
        long unchanged = pvpStrike(0);
        assertThat(unchanged).isGreaterThan(10L);
        assertThat(pvpStrike(100)).isEqualTo(unchanged);
        assertThat((double) pvpStrike(200)).isCloseTo(2.0 * unchanged, within(2.0));

        long pveUnchanged = pveStrike(0);
        assertThat(pveUnchanged).isPositive();
        assertThat(pveStrike(200)).isEqualTo(pveUnchanged);
    }

    private static long pvpStrike(int pvpDamagePct) {
        MemoryBattleData data = new MemoryBattleData();
        addDamageSkill(data, STRIKE).setPvpDamagePct(pvpDamagePct);
        CreateBattleRequest.Builder request = duel();
        learn(player(request, HERO), STRIKE);
        return skillDamage(heroRound(TestBattles.start(request, data), cast(ENEMY, STRIKE)), ENEMY, STRIKE);
    }

    private static long pveStrike(int pvpDamagePct) {
        MemoryBattleData data = trialData(DUNGEON, BattleConstants.BOSS_TRIAL_KIND_BREAK_REJUV, 1, 15, 6000);
        addDamageSkill(data, STRIKE).setPvpDamagePct(pvpDamagePct);
        CreateBattleRequest.Builder request = trial(5301, DUNGEON, 100);
        learn(request.getPlayersBuilder(0), STRIKE);
        TurnBattleEngine engine = TestBattles.start(request, data);
        long bossId = boss(engine.buildStateSnapshot()).getActorId();
        engine.submitAction(TRIAL_HERO, cast(bossId, STRIKE));
        return skillDamage(engine.resolveCurrentRound(), bossId, STRIKE);
    }

    @Test
    void 技能的宝宝效果百分比只在对人战且由宝宝施放时生效() {
        MemoryBattleData data = new MemoryBattleData();
        addHealSkill(data, 300);
        CreateBattleRequest.Builder request = duel();
        BattlePlayerSnapshot.Builder hero = player(request, HERO);
        hero.getBaseAttributesBuilder().setHealth(5000);
        learn(hero, HEAL);
        teachHeal(addPet(hero, 77103, 100));

        TurnBattleEngine engine = TestBattles.start(request, data);
        long heroPet = petActor(engine.buildStateSnapshot(), 77103).getActorId();
        assertThat(engine.validateAction(HERO, cast(HERO, HEAL))).isEqualTo(ActionChecks.SUCCESS);
        assertThat(engine.validateOwnedAction(HERO, heroPet, cast(HERO, HEAL))).isEqualTo(ActionChecks.SUCCESS);
        engine.submitOwnedAction(HERO, heroPet, cast(HERO, HEAL));
        var turn = heroRound(engine, cast(HERO, HEAL));
        long heroHeal = sum(turn, BATTLE_EVENT_HEAL, HERO, HERO);
        assertThat(heroHeal).isPositive();
        assertThat((double) sum(turn, BATTLE_EVENT_HEAL, heroPet, HERO)).isCloseTo(3.0 * heroHeal, within(3.0));

        long pveUnchanged = pvePetHeal(0);
        assertThat(pveUnchanged).isPositive();
        assertThat(pvePetHeal(300)).isEqualTo(pveUnchanged);
    }

    private static long pvePetHeal(int petPvpValuePct) {
        MemoryBattleData data = trialData(DUNGEON, BattleConstants.BOSS_TRIAL_KIND_BREAK_REJUV, 1, 15, 6000);
        addHealSkill(data, petPvpValuePct);
        CreateBattleRequest.Builder request = trial(5302, DUNGEON, 100);
        BattlePlayerSnapshot.Builder hero = request.getPlayersBuilder(0);
        hero.getBaseAttributesBuilder().setHealth(10_000);
        teachHeal(addPet(hero, 77104, 100));
        TurnBattleEngine engine = TestBattles.start(request, data);
        long pet = petActor(engine.buildStateSnapshot(), 77104).getActorId();
        engine.submitAction(TRIAL_HERO, action(BATTLE_ACTION_DEFEND));
        engine.submitOwnedAction(TRIAL_HERO, pet, cast(TRIAL_HERO, HEAL));
        return sum(engine.resolveCurrentRound(), BATTLE_EVENT_HEAL, pet, TRIAL_HERO);
    }

    /** 每级 20 点的单体治疗，人和宝宝都能放。 */
    private static void addHealSkill(MemoryBattleData data, int petPvpValuePct) {
        configuredSkill(data, HEAL, 2, 1).setCasterMask(3).setPetPvpValuePct(petPvpValuePct);
        effect(data, HEAL, BattleEffect.HEAL).setPerLevel(20);
    }

    private static void teachHeal(BattlePetSnapshot.Builder pet) {
        pet.setMaxMana(1000).addSkillTableIds(HEAL).putSkillRanks(HEAL, 1).getBaseAttributesBuilder().setMana(1000);
    }

    // ---- 怪物按入场等级缩放（Dungeon.scale_by_entry_level）----

    private record Spawned(long bossHealth, long bossStrength, long guardHealth, long guardStrength) {
    }

    /** Monster 表原值，也是 15 级普通档的值。 */
    private static final Spawned TABLE_VALUES = new Spawned(6000, 300, 3000, 120);

    private static Spawned spawn(int dungeonId, int trialKind, int difficulty, boolean scaleByEntryLevel, int playerLevel) {
        MemoryBattleData data = trialData(dungeonId, trialKind, difficulty, 12, 6000);
        data.addDungeon(dungeonId).setScaleByEntryLevel(scaleByEntryLevel ? 1 : 0);
        CreateBattleRequest.Builder request = trial(5101, dungeonId, 100);
        request.getPlayersBuilder(0).setLevel(playerLevel);
        var state = TestBattles.start(request, data).buildStateSnapshot();
        var boss = monster(state, true);
        var guard = monster(state, false);
        return new Spawned(boss.getMaxHealth(), boss.getAttributes().getStrength(),
                guard.getMaxHealth(), guard.getAttributes().getStrength());
    }

    private static Spawned scaled(int healthPct, int strengthPct, int hardHealthPct, int hardStrengthPct) {
        long health = (long) healthPct * hardHealthPct;
        long strength = (long) strengthPct * hardStrengthPct;
        return new Spawned(TABLE_VALUES.bossHealth() * health / 10_000, TABLE_VALUES.bossStrength() * strength / 10_000,
                TABLE_VALUES.guardHealth() * health / 10_000, TABLE_VALUES.guardStrength() * strength / 10_000);
    }

    @Test
    void 首领试炼与护卫救援只在副本开了开关时按入场等级和难度缩放() {
        int trial = BattleConstants.BOSS_TRIAL_KIND_BREAK_REJUV;
        assertThat(spawn(DUNGEON, trial, 1, true, 15)).isEqualTo(TABLE_VALUES);
        assertThat(spawn(DUNGEON, trial, 1, true, 60)).isEqualTo(scaled(473, 370, 100, 100));
        assertThat(spawn(102, trial, 2, true, 60)).as("困难档再乘 135% / 120%").isEqualTo(scaled(473, 370, 135, 120));
        assertThat(spawn(DUNGEON, trial, 1, false, 60)).as("没开开关用表里的原值").isEqualTo(TABLE_VALUES);

        int rescue = BattleConstants.BOSS_TRIAL_KIND_GUARDIAN_RESCUE;
        assertThat(spawn(109, rescue, 1, true, 60)).as("挪到玩家侧的护卫一起放大").isEqualTo(scaled(473, 370, 100, 100));
        assertThat(spawn(109, rescue, 1, false, 60)).isEqualTo(TABLE_VALUES);
    }

    @Test
    void 普通副本只在开了开关时按入场等级缩放() {
        int none = BattleConstants.BOSS_TRIAL_KIND_NONE;
        assertThat(spawn(202, none, 0, true, 1)).isEqualTo(scaled(5, 8, 100, 100));
        assertThat(spawn(202, none, 0, true, 15)).isEqualTo(TABLE_VALUES);
        assertThat(spawn(202, none, 0, true, 60)).isEqualTo(scaled(473, 370, 100, 100));
        assertThat(spawn(2, none, 0, false, 60)).isEqualTo(TABLE_VALUES);
    }

    @Test
    void 入场等级曲线在锚点间线性插值_两端夹住() {
        assertThat(BattleConstants.entryLevelScalePct(25, true)).isEqualTo(143 + (221 - 143) * 5 / 10);
        assertThat(BattleConstants.entryLevelScalePct(1, true)).isEqualTo(5);
        assertThat(BattleConstants.entryLevelScalePct(1, false)).isEqualTo(8);
        assertThat(BattleConstants.entryLevelScalePct(3, true)).isEqualTo(5 + (30 - 5) * 2 / 4);
        assertThat(BattleConstants.entryLevelScalePct(7, true)).isEqualTo(30 + (50 - 30) * 2 / 4);
        assertThat(BattleConstants.entryLevelScalePct(100, false)).isEqualTo(BattleConstants.entryLevelScalePct(85, false));
    }
}
