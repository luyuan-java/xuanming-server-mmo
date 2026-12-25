package com.game.battle.engine;

import static com.game.battle.engine.TestBattles.action;
import static com.game.battle.engine.TestBattles.stateActor;
import static com.game.battle.engine.WuxingRealmRules.*;
import static com.game.proto.eBattleActionType.BATTLE_ACTION_ATTACK;
import static com.game.proto.eBattleActionType.BATTLE_ACTION_DEFEND;
import static com.game.proto.eBattleActionType.BATTLE_ACTION_SKILL;
import static com.game.proto.eBattleEventType.BATTLE_EVENT_BOSS_MECHANIC;
import static com.game.proto.eBattleEventType.BATTLE_EVENT_DAMAGE;
import static com.game.proto.eBattleEventType.BATTLE_EVENT_MANA;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.game.common.combat.CombatDamageRules;
import com.game.proto.BattleAction;
import com.game.proto.BattleActorState;
import com.game.proto.BattleBuffEntry;
import com.game.proto.BattleEventItem;
import com.game.proto.BattlePlayerSnapshot;
import com.game.proto.BattleSettlementData;
import com.game.proto.BattleStateS2C;
import com.game.proto.CreateBattleRequest;
import com.game.proto.TournamentLeylineElement;
import com.game.proto.TurnResultS2C;
import com.game.proto.WuxingTowerBattleContext;
import com.game.proto.eBattleHitKind;
import com.game.proto.eBattleOutcome;
import com.game.table.BuffTable;
import com.game.table.SkillTable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 五行幻境 V2 引擎用例：前半逐条移植 C++ {@code season_battle_test.cpp} 的 {@code WuxingTower* / WuxingRealmV2* / RealmBoon* /
 * RealmWaterResonance*}，后半补 C++ 没单独立用例的派生段（灼伤、蔓延、连斩、协战、斩杀、三木与三土共鸣）。
 */
class WuxingRealmBattleEngineTest {

    private static final long HERO = 30001;
    private static final int DUNGEON = 101;
    private static final int DAMAGE_SKILL = 8961;
    private static final int WARD_SKILL = 8954;

    // ---- 移植 C++ ----

    @Test
    void V1爬塔按层缩放_符印护盾_不发野怪收益() {
        MemoryBattleData data = new MemoryBattleData();
        setupMonsters(data, DUNGEON, BattleConstants.BOSS_TRIAL_KIND_BREAK_REJUV, 1, 15, 2000, 1000);
        data.addMonster(101).setExpReward(50).setGoldReward(50);
        CreateBattleRequest.Builder request = trialRequest(6001, DUNGEON, 200);
        request.getPlayersBuilder(0).setPhysicalAttack(6000)
                .setTowerContext(WuxingTowerBattleContext.newBuilder().setWeekKey(202648).setRunId(7).setFloor(5)
                        .setLeylineElement(TournamentLeylineElement.TOURNAMENT_LEYLINE_EARTH)
                        .addActiveSigilIds(101).addActiveSigilIds(501).addActiveSigilIds(502));

        TurnBattleEngine engine = TestBattles.start(request, data);
        // 土灵脉 8% + 厚土 12%
        assertThat(engine.tournamentEarthShieldOf(HERO)).isEqualTo(4000L);
        BattleStateS2C state = engine.buildStateSnapshot();
        assertThat(state.getTowerContext().getFloor()).isEqualTo(5);
        // 第 5 层气血 127%
        assertThat(boss(state).getMaxHealth()).isEqualTo(2540L);

        engine.setActorAuto(HERO, true);
        for (int i = 0; i < 15 && engine.outcome() == eBattleOutcome.BATTLE_OUTCOME_ONGOING; i++) {
            engine.resolveCurrentRound();
        }
        assertThat(engine.outcome()).isEqualTo(eBattleOutcome.BATTLE_OUTCOME_SIDE_A_WIN);
        BattleSettlementData settlement = engine.buildSettlement(HERO);
        assertThat(settlement.getTowerSettlement().getWeekKey()).isEqualTo(202648);
        assertThat(settlement.getTowerSettlement().getRunId()).isEqualTo(7L);
        assertThat(settlement.getTowerSettlement().getFloor()).isEqualTo(5);
        assertThat(settlement.getTowerSettlement().getTotalRounds()).isPositive();
        assertThat(settlement.getDefeatedMonstersCount()).isZero();
        assertThat(settlement.getExpGain()).isZero();
        assertThat(settlement.getGoldGain()).isZero();
    }

    @Test
    void 精英关_三火共鸣_首招免耗_开局护盾与结算回传() {
        MemoryBattleData data = new MemoryBattleData();
        setupMonsters(data, DUNGEON, BattleConstants.BOSS_TRIAL_KIND_BREAK_REJUV, 1, 12, 5000, 200);
        addDamageSkill(data, DAMAGE_SKILL).setDamageType(CombatDamageRules.MAGIC_DAMAGE).setManaPercent(0.20);
        data.setSkillDamage(DAMAGE_SKILL, 400);
        CreateBattleRequest.Builder request = realmRequest(List.of(BOON_FIRE_SHIELD_BLAST, BOON_FIRE_LOW_HP_FURY,
                BOON_FIRE_ROUND_END_BURN, BOON_WATER_FREE_FIRST_CAST, BOON_EARTH_SHIELD_STRIKE), DAMAGE_SKILL);
        BattlePlayerSnapshot.Builder hero = request.getPlayersBuilder(0).setMaxMana(1000);
        hero.getBaseAttributesBuilder().setMana(1000);
        hero.getTowerContextBuilder().setUseFreePreset(true)
                .setLeylineElement(TournamentLeylineElement.TOURNAMENT_LEYLINE_FIRE);

        TurnBattleEngine engine = TestBattles.start(request, data);
        assertThat(engine.usesFreePreset()).isTrue();
        // 643 坤元借力：18% 最大气血
        assertThat(engine.tournamentEarthShieldOf(HERO)).isEqualTo(3600L);
        BattleStateS2C state = engine.buildStateSnapshot();
        assertThat(state.getTowerContext().getRealmVersion()).isEqualTo(VERSION);
        assertThat(state.getTowerContext().getNodeKind()).isEqualTo(NODE_ELITE);
        assertThat(state.getTowerContext().getActiveResonanceElement()).isEqualTo(WuxingExpansionRules.ELEMENT_FIRE);
        // 第 5 关精英：82 + 4×10 + 16 = 138%
        assertThat(boss(state).getMaxHealth()).isEqualTo(6900L);

        TurnResultS2C first = act(engine, cast(boss(state).getActorId(), DAMAGE_SKILL));
        assertThat(stateActor(first.getState(), HERO).getAttributes().getMana()).isEqualTo(1000L);
        assertThat(boss(first.getState()).getAttributes().getHealth()).isLessThan(6900L);

        engine.setActorAuto(HERO, true);
        for (int i = 0; i < 11 && engine.outcome() == eBattleOutcome.BATTLE_OUTCOME_ONGOING; i++) {
            engine.resolveCurrentRound();
        }
        BattleSettlementData settlement = engine.buildSettlement(HERO);
        assertThat(settlement.getTowerSettlement().getRealmVersion()).isEqualTo(VERSION);
        assertThat(settlement.getTowerSettlement().getNodeKind()).isEqualTo(NODE_ELITE);
        assertThat(settlement.getTowerSettlement().getUseFreePreset()).isTrue();
        assertThat(settlement.getUseFreePreset()).isTrue();

        // 奇遇、休整不是战斗关，不能开战
        hero.getTowerContextBuilder().setNodeKind(NODE_EVENT);
        assertThat(TurnBattleEngine.start(request.build(), data)).isInstanceOf(BattleStart.Rejected.class);
    }

    private record SealProbe(int remainRounds, long nextRoundDamage) {
    }

    private static SealProbe sealThenStrike(MemoryBattleData data, List<Integer> boons, long seed) {
        int seal = 8953;
        TurnBattleEngine engine = TestBattles.start(
                realmRequest(boons, WARD_SKILL, seal, DAMAGE_SKILL).setSeed(seed), data);
        long bossId = boss(engine.buildStateSnapshot()).getActorId();
        act(engine, cast(bossId, WARD_SKILL));
        BattleStateS2C sealed = act(engine, cast(bossId, seal)).getState();
        int remainRounds = stateActor(sealed, bossId).getBuffsList().stream()
                .filter(buff -> buff.getBuffTableId() == seal * 10)
                .mapToInt(BattleBuffEntry::getRemainRounds).findFirst().orElse(0);
        return new SealProbe(remainRounds, skillDamage(act(engine, cast(bossId, DAMAGE_SKILL)), bossId, DAMAGE_SKILL));
    }

    @Test
    void 寒渊延控_挂上多一回合_抵抗或免疫改挂易伤() {
        MemoryBattleData data = new MemoryBattleData();
        setupMonsters(data, DUNGEON, BattleConstants.BOSS_TRIAL_KIND_BREAK_REJUV, 1, 12, 500_000, 3000);
        addDamageSkill(data, DAMAGE_SKILL);
        addEffectSkill(data, 8953, BattleEffect.CONTROL, 1).setStateKind(BattleEffect.SEAL_ACTIVE)
                .setApplicationChance(0.5).setDurationRounds(2).putTag("Control", true);
        BuffTable.Builder ward = addEffectSkill(data, WARD_SKILL, BattleEffect.MODIFIER, 1);

        boolean sawLanded = false;
        boolean sawResisted = false;
        for (long seed = 1; seed <= 20; seed++) {
            SealProbe plain = sealThenStrike(data, List.of(), seed);
            SealProbe boosted = sealThenStrike(data, List.of(BOON_WATER_EXTEND_CONTROL), seed);
            assertThat(plain.nextRoundDamage()).isPositive();
            if (plain.remainRounds() > 0) {
                sawLanded = true;
                assertThat(boosted.remainRounds()).as("seed %d", seed).isEqualTo(plain.remainRounds() + 1);
            } else {
                sawResisted = true;
                assertThat(boosted.remainRounds()).as("seed %d", seed).isZero();
                assertThat(ratio(boosted.nextRoundDamage(), plain.nextRoundDamage())).as("seed %d", seed)
                        .isCloseTo(1.18, within(0.01));
            }
        }
        assertThat(sawLanded).isTrue();
        assertThat(sawResisted).isTrue();

        // 目标免疫控制：不掷骰，同样改挂易伤
        ward.putImmuneTag("Control", true);
        SealProbe plain = sealThenStrike(data, List.of(), 1);
        SealProbe boosted = sealThenStrike(data, List.of(BOON_WATER_EXTEND_CONTROL), 1);
        assertThat(plain.remainRounds()).isZero();
        assertThat(boosted.remainRounds()).isZero();
        assertThat(ratio(boosted.nextRoundDamage(), plain.nextRoundDamage())).isCloseTo(1.18, within(0.01));
    }

    @Test
    void 生机反哺_技能护盾之后下一次攻击增伤_只生效一次() {
        MemoryBattleData data = new MemoryBattleData();
        setupMonsters(data, DUNGEON, BattleConstants.BOSS_TRIAL_KIND_BREAK_REJUV, 1, 12, 500_000, 3000);
        addDamageSkill(data, DAMAGE_SKILL);
        addEffectSkill(data, WARD_SKILL, BattleEffect.SHIELD, 2).setFlatValue(100_000);

        List<List<Long>> damage = new ArrayList<>();
        for (List<Integer> boons : List.of(List.<Integer>of(), List.of(BOON_WOOD_HEAL_EMPOWER))) {
            TurnBattleEngine engine = TestBattles.start(realmRequest(boons, WARD_SKILL, DAMAGE_SKILL), data);
            long bossId = boss(engine.buildStateSnapshot()).getActorId();
            TurnResultS2C shielded = act(engine, cast(HERO, WARD_SKILL));
            assertThat(shieldCapacity(shielded.getState(), HERO, WARD_SKILL)).isPositive();
            damage.add(List.of(
                    skillDamage(act(engine, cast(bossId, DAMAGE_SKILL)), bossId, DAMAGE_SKILL),
                    skillDamage(act(engine, cast(bossId, DAMAGE_SKILL)), bossId, DAMAGE_SKILL)));
        }
        assertThat(damage.get(0).get(0)).isPositive();
        assertThat(ratio(damage.get(1).get(0), damage.get(0).get(0))).isCloseTo(1.20, within(0.01));
        assertThat(damage.get(1).get(1)).isEqualTo(damage.get(0).get(1));
    }

    @Test
    void 镇岳倍反_装备反震弹回去的那一下也翻倍() {
        MemoryBattleData data = plainRealmData();
        for (List<Integer> boons : List.of(List.<Integer>of(), List.of(BOON_EARTH_DOUBLE_REFLECT))) {
            CreateBattleRequest.Builder request = realmRequest(boons);
            request.getPlayersBuilder(0).getCombatBuilder().setReflectRate(100);
            TurnBattleEngine engine = TestBattles.start(request, data);
            int reflected = 0;
            for (int round = 0; round < 3; round++) {
                long hit = 0;
                for (BattleEventItem event : act(engine, action(BATTLE_ACTION_DEFEND)).getEventsList()) {
                    if (event.getEventType() != BATTLE_EVENT_DAMAGE) {
                        continue;
                    }
                    if (event.getTargetId() == HERO) {
                        hit = event.getValue();
                    } else if (event.getDamageOrigin() == BattleEffect.REFLECTED) {
                        reflected++;
                        // 反震 = 实扣的 50%，向上取整
                        assertThat(event.getValue()).isEqualTo((hit + 1) / 2 * (boons.isEmpty() ? 1 : 2));
                    }
                }
            }
            assertThat(reflected).isPositive();
        }
    }

    @Test
    void 焚盾爆炎与破盾返元_按被打碎的那一面护盾的上限算() {
        int secondShield = 8957;
        MemoryBattleData data = plainRealmData();
        addDamageSkill(data, DAMAGE_SKILL);
        BuffTable.Builder firstShield = addEffectSkill(data, WARD_SKILL, BattleEffect.SHIELD, 1);
        addEffectSkill(data, secondShield, BattleEffect.SHIELD, 1).setFlatValue(100_000);
        TurnResultS2C bare = castAll(data, List.of(), DAMAGE_SKILL).getFirst();
        long bossId = boss(bare.getState()).getActorId();
        long guardId = guard(bare.getState()).getActorId();
        long hit = skillDamage(bare, bossId, DAMAGE_SKILL);
        assertThat(hit).isGreaterThan(100L);

        // 首领身上两面护盾：第一面要打两下才碎，第二面打不完
        firstShield.setFlatValue(hit + hit / 2);
        int[] sequence = {WARD_SKILL, secondShield, DAMAGE_SKILL, DAMAGE_SKILL, DAMAGE_SKILL};
        int breakTurn = 3;
        List<TurnResultS2C> blasts = castAll(data, List.of(BOON_FIRE_SHIELD_BLAST), sequence);
        long capacity = shieldCapacity(blasts.getFirst().getState(), bossId, WARD_SKILL);
        assertThat(capacity).isGreaterThan(hit).isLessThan(hit * 2);
        List<TurnResultS2C> refunds = castAll(data, List.of(BOON_METAL_BREAK_REFUND), sequence);
        for (int turn = 2; turn < sequence.length; turn++) {
            List<Long> blast = turn == breakTurn
                    ? List.of(Math.min(SHIELD_SHATTER_DAMAGE_CAP, capacity * 30 / 100)) : List.of();
            assertThat(procDamage(blasts.get(turn), HERO, bossId)).as("turn %d", turn).isEqualTo(blast);
            assertThat(procDamage(blasts.get(turn), HERO, guardId)).as("turn %d", turn).isEqualTo(blast);
            assertThat(procDamage(refunds.get(turn), HERO, bossId)).as("turn %d", turn).hasSize(turn == breakTurn ? 1 : 0);
            assertThat(procDamage(refunds.get(turn), HERO, guardId)).as("turn %d", turn).isEmpty();
        }
        assertThat(shieldCapacity(blasts.get(breakTurn).getState(), bossId, secondShield)).isPositive();
        // 每次施法耗 1% 法力（50）；破盾那次先付 50，再返 50% 最大法力，补满
        assertThat(stateActor(refunds.get(breakTurn - 1).getState(), HERO).getAttributes().getMana()).isEqualTo(4850L);
        assertThat(stateActor(refunds.get(breakTurn).getState(), HERO).getAttributes().getMana()).isEqualTo(5000L);
    }

    @Test
    void 焚盾爆炎_己方护盾被打碎同样引爆_法力护盾不算() {
        for (int shieldOp : new int[] {BattleEffect.SHIELD, BattleEffect.MANA_SHIELD}) {
            MemoryBattleData data = plainRealmData();
            addEffectSkill(data, WARD_SKILL, shieldOp, 2).setFlatValue(10).setRatio(shieldOp == BattleEffect.SHIELD ? 0 : 0.5);
            TurnBattleEngine engine = TestBattles.start(realmRequest(List.of(BOON_FIRE_SHIELD_BLAST), WARD_SKILL), data);
            long guardId = guard(engine.buildStateSnapshot()).getActorId();
            List<Long> blasts = new ArrayList<>();
            long absorbed = 0;
            for (int round = 0; round < 3; round++) {
                TurnResultS2C turn = act(engine, round == 0 ? cast(HERO, WARD_SKILL) : action(BATTLE_ACTION_DEFEND));
                blasts.addAll(procDamage(turn, HERO, guardId));
                absorbed += turn.getEventsList().stream()
                        .filter(event -> event.getEventType() == BATTLE_EVENT_DAMAGE && event.getTargetId() == HERO)
                        .mapToLong(BattleEventItem::getAbsorbed).sum();
            }
            assertThat(absorbed).isPositive();
            assertThat(blasts).isEqualTo(shieldOp == BattleEffect.SHIELD ? List.of(3L) : List.of());
        }
    }

    @Test
    void 破盾返元_首领灵障也是护盾() {
        int barrierDungeon = 105;
        MemoryBattleData data = new MemoryBattleData();
        setupMonsters(data, barrierDungeon, BattleConstants.BOSS_TRIAL_KIND_BARRIER, 1, 12, 5000, 4000);
        List<Long> manaAfterShatter = new ArrayList<>();
        for (List<Integer> boons : List.of(List.<Integer>of(), List.of(BOON_METAL_BREAK_REFUND))) {
            CreateBattleRequest.Builder request = realmRequest(boons).setBattleConfigId(barrierDungeon);
            request.getPlayersBuilder(0).setPhysicalAttack(5000).getBaseAttributesBuilder().setMana(1000);
            TurnBattleEngine engine = TestBattles.start(request, data);
            // 第 1 回合护卫给首领套上灵障，第 2 回合一下打碎
            act(engine, action(BATTLE_ACTION_DEFEND));
            TurnResultS2C turn = act(engine, action(BATTLE_ACTION_ATTACK, boss(engine.buildStateSnapshot()).getActorId()));
            assertThat(turn.getEventsList()).anyMatch(event -> event.getEventType() == BATTLE_EVENT_BOSS_MECHANIC
                    && event.getMechanicKind() == BattleConstants.BOSS_MECHANIC_STANCE_BREAK);
            manaAfterShatter.add(stateActor(turn.getState(), HERO).getAttributes().getMana());
        }
        assertThat(manaAfterShatter.get(1)).isEqualTo(manaAfterShatter.get(0) + 2500L);
    }

    @Test
    void 镜花水月_群攻只算一次出手_第三次出手每下都连发() {
        MemoryBattleData data = plainRealmData();
        addDamageSkill(data, DAMAGE_SKILL).setMaxTargets(2);
        List<TurnResultS2C> turns = castAll(data, List.of(BOON_WATER_SKILL_ECHO), DAMAGE_SKILL, DAMAGE_SKILL, DAMAGE_SKILL);
        for (int cast = 1; cast <= 3; cast++) {
            TurnResultS2C turn = turns.get(cast - 1);
            for (BattleActorState target : List.of(boss(turn.getState()), guard(turn.getState()))) {
                long hit = skillDamage(turn, target.getActorId(), DAMAGE_SKILL);
                assertThat(hit).isPositive();
                assertThat(procDamage(turn, HERO, target.getActorId())).as("cast %d", cast)
                        .isEqualTo(cast == 3 ? List.of(hit * 55 / 100) : List.of());
            }
        }
    }

    @Test
    void 三水共鸣_冷却少一回合且最低一回合_回蓝多三成() {
        int classStrike = 8982;
        int classId = 2;
        int restore = 8958;
        MemoryBattleData data = plainRealmData();
        addDamageSkill(data, DAMAGE_SKILL);
        data.addSkill(classStrike).addSkillType(BattleConstants.SKILL_TYPE_BIT_GENERAL)
                .setDamageType(CombatDamageRules.PHYSICAL_DAMAGE).setAttackMultiplier(1).setClassId(classId)
                .setTargetTeam(1).setMaxTargets(1).setUnlockLevel(1).setMaxRank(10);
        data.setSkillDamage(classStrike, 500);
        addEffectSkill(data, restore, BattleEffect.MANA, 2).setFlatValue(1000);

        for (int cooldown = 1; cooldown <= 4; cooldown++) {
            data.addSkill(DAMAGE_SKILL).setCooldownRounds(cooldown);
            data.addSkill(classStrike).setCooldownRounds(cooldown);
            int shortened = Math.max(cooldown - 1, 1);
            // 公共技能的冷却把施放那回合也算进去，职业技能从下一回合数起
            assertThat(lockedRounds(data, waterRequest(false, classId, classStrike, restore), DAMAGE_SKILL)).isEqualTo(cooldown - 1);
            assertThat(lockedRounds(data, waterRequest(true, classId, classStrike, restore), DAMAGE_SKILL)).isEqualTo(shortened - 1);
            assertThat(lockedRounds(data, waterRequest(false, classId, classStrike, restore), classStrike)).isEqualTo(cooldown);
            assertThat(lockedRounds(data, waterRequest(true, classId, classStrike, restore), classStrike)).isEqualTo(shortened);
        }

        List<Long> restored = new ArrayList<>();
        for (boolean resonance : new boolean[] {false, true}) {
            TurnBattleEngine engine = TestBattles.start(waterRequest(resonance, classId, classStrike, restore), data);
            restored.add(act(engine, cast(HERO, restore)).getEventsList().stream()
                    .filter(event -> event.getEventType() == BATTLE_EVENT_MANA && event.getManaDelta() > 0)
                    .mapToLong(BattleEventItem::getValue).findFirst().orElseThrow());
        }
        assertThat(restored.get(1)).isEqualTo(restored.get(0) * 130 / 100);
    }

    private static CreateBattleRequest.Builder waterRequest(boolean resonance, int classId, int classStrike, int restore) {
        CreateBattleRequest.Builder request = realmRequest(resonance
                        ? List.of(BOON_WATER_FREE_FIRST_CAST, BOON_WATER_EXTEND_CONTROL, BOON_WATER_SKILL_ECHO) : List.of(),
                DAMAGE_SKILL, classStrike, restore);
        request.getPlayersBuilder(0).setClassId(classId).getBaseAttributesBuilder().setMana(1000);
        return request;
    }

    /** 施放之后还有几个回合放不了。 */
    private static int lockedRounds(MemoryBattleData data, CreateBattleRequest.Builder request, int skillId) {
        TurnBattleEngine engine = TestBattles.start(request, data);
        TurnResultS2C turn = act(engine, cast(boss(engine.buildStateSnapshot()).getActorId(), skillId));
        assertThat(skillDamage(turn, boss(turn.getState()).getActorId(), skillId)).isPositive();
        int rounds = 0;
        while (rounds < 8 && stateActor(turn.getState(), HERO).getSkillCooldownRoundsOrDefault(skillId, 0) != 0) {
            turn = act(engine, action(BATTLE_ACTION_DEFEND));
            rounds++;
        }
        return rounds;
    }

    @Test
    void 绝境磐石_持续伤害与付气血放招都会触发() {
        int venom = 8959;
        MemoryBattleData data = plainRealmData();
        // 20000 气血跳一次就只剩三成
        addEffectSkill(data, venom, BattleEffect.PERIODIC, 2).setStateKind(BattleEffect.POISON).setFlatValue(14_000).setTickCount(1);
        // 付出全部气血，只留 1 点
        addDamageSkill(data, DAMAGE_SKILL).setHealthCostMode(1);

        assertThat(shieldAfterVenomTick(data, List.of(), venom)).isZero();
        assertThat(shieldAfterVenomTick(data, List.of(BOON_EARTH_CLUTCH_SHIELD), venom)).isEqualTo(5000L);

        TurnBattleEngine engine = TestBattles.start(realmRequest(List.of(BOON_EARTH_CLUTCH_SHIELD), DAMAGE_SKILL), data);
        TurnResultS2C turn = act(engine, cast(boss(engine.buildStateSnapshot()).getActorId(), DAMAGE_SKILL));
        assertThat(stateActor(turn.getState(), HERO).getIsDead()).isFalse();
        assertThat(engine.tournamentEarthShieldOf(HERO)).isPositive();
    }

    private static long shieldAfterVenomTick(MemoryBattleData data, List<Integer> boons, int venom) {
        TurnBattleEngine engine = TestBattles.start(realmRequest(boons, venom), data);
        long bossId = boss(engine.buildStateSnapshot()).getActorId();
        TurnResultS2C turn = act(engine, cast(HERO, venom));
        for (int round = 0; round < 3; round++) {
            if (turn.getEventsList().stream().anyMatch(event -> event.getEventType() == BATTLE_EVENT_DAMAGE
                    && event.getTargetId() == HERO && event.getDamageOrigin() == BattleEffect.DOT)) {
                return engine.tournamentEarthShieldOf(HERO);
            }
            turn = act(engine, action(BATTLE_ACTION_ATTACK, bossId)); // 防御会让毒伤减半
        }
        throw new AssertionError("the poison never ticked");
    }

    // ---- 补充：C++ 没有单独用例的派生段 ----

    @Test
    void 三火共鸣_直伤溅射_回合末灼伤叠层并被玄毒蔓延带到其余敌人() {
        MemoryBattleData data = new MemoryBattleData();
        // 首领比护卫厚得多，灼伤一直落在首领身上；4% 最大气血还没到封顶
        setupMonsters(data, DUNGEON, BattleConstants.BOSS_TRIAL_KIND_NONE, 0, 12, 10_000, 5_000);
        addDamageSkill(data, DAMAGE_SKILL);
        data.setSkillDamage(DAMAGE_SKILL, 100);
        List<TurnResultS2C> turns = castAll(data, List.of(BOON_FIRE_SHIELD_BLAST, BOON_FIRE_LOW_HP_FURY,
                BOON_FIRE_ROUND_END_BURN, BOON_WOOD_DOT_SPREAD), DAMAGE_SKILL, DAMAGE_SKILL);
        for (int stacks = 1; stacks <= 2; stacks++) {
            TurnResultS2C turn = turns.get(stacks - 1);
            long bossId = boss(turn.getState()).getActorId();
            long burn = 13_800L * 4 * stacks / 100; // 第 5 关精英气血 138%
            assertThat(burn).isLessThan(ROUND_END_BURN_CAP);
            assertThat(procDamage(turn, HERO, bossId)).isEqualTo(List.of(burn));
            assertThat(procDamage(turn, HERO, guard(turn.getState()).getActorId()))
                    .isEqualTo(List.of(skillDamage(turn, bossId, DAMAGE_SKILL) * 15 / 100, burn / 2));
        }
    }

    @Test
    void 三木共鸣_回合初回血并让持续伤害多跳半次() {
        int venom = 8959;
        MemoryBattleData data = plainRealmData();
        addEffectSkill(data, venom, BattleEffect.PERIODIC, 1).setStateKind(BattleEffect.POISON).setFlatValue(1000).setTickCount(3);
        List<Integer> wood = List.of(BOON_WOOD_DOT_SPREAD, BOON_WOOD_HEAL_EMPOWER, BOON_WOOD_PET_FOLLOW_UP);
        List<Long> heroHealth = new ArrayList<>();
        for (List<Integer> boons : List.of(List.<Integer>of(), wood)) {
            CreateBattleRequest.Builder request = realmRequest(boons, venom);
            request.getPlayersBuilder(0).getBaseAttributesBuilder().setHealth(10_000);
            TurnBattleEngine engine = TestBattles.start(request, data);
            BattleStateS2C opening = engine.buildStateSnapshot();
            long bossId = boss(opening).getActorId();
            TurnResultS2C first = act(engine, cast(bossId, venom));
            heroHealth.add(EngineTestSupport.health(first.getState(), HERO));
            assertThat(procDamage(first, HERO, bossId)).isEmpty();

            TurnResultS2C second = act(engine, action(BATTLE_ACTION_DEFEND));
            long tick = skillDamage(second, bossId, venom);
            assertThat(tick).isPositive();
            // 回合初的半次按挂上时的 1000 算，不再蔓延；回合末那一跳照实扣的一半蔓延给护卫
            assertThat(procDamage(second, HERO, bossId)).isEqualTo(boons.isEmpty() ? List.of() : List.of(500L));
            assertThat(procDamage(second, HERO, guard(opening).getActorId()))
                    .isEqualTo(boons.isEmpty() ? List.of() : List.of(tick / 2));
        }
        assertThat(heroHealth.get(1)).isEqualTo(heroHealth.get(0) + 1200L);
    }

    @Test
    void 三金共鸣_打到斩杀线以下直接斩杀_线上不斩() {
        MemoryBattleData data = plainRealmData();
        addDamageSkill(data, DAMAGE_SKILL);
        List<Integer> metal = List.of(BOON_METAL_BREAK_REFUND, BOON_METAL_CRIT_SPLASH, BOON_METAL_FIRST_PIERCE);
        TurnBattleEngine probe = TestBattles.start(realmRequest(metal, DAMAGE_SKILL), data);
        long guardId = guard(probe.buildStateSnapshot()).getActorId();
        long hit = skillDamage(act(probe, cast(guardId, DAMAGE_SKILL)), guardId, DAMAGE_SKILL);

        // 护卫第 5 关精英气血 138%：最大气血取一击的 1.2 倍剩 1/6（斩），取 1.4 倍剩 2/7（不斩）
        for (int maxHealthPct : new int[] {120, 140}) {
            data.addMonster(102).setHealth(hit * maxHealthPct / 138);
            TurnBattleEngine engine = TestBattles.start(realmRequest(metal, DAMAGE_SKILL), data);
            long left = guard(engine.buildStateSnapshot()).getMaxHealth() - hit;
            TurnResultS2C turn = act(engine, cast(guardId, DAMAGE_SKILL));
            boolean executed = maxHealthPct == 120;
            assertThat(procDamage(turn, HERO, guardId)).isEqualTo(executed ? List.of(left) : List.of());
            assertThat(guard(turn.getState()).getIsDead()).isEqualTo(executed);
        }
    }

    @Test
    void 首击破甲每回合一次_暴击连斩溅到另一个敌人() {
        MemoryBattleData data = plainRealmData();
        addDamageSkill(data, DAMAGE_SKILL);
        long bossId = BattleConstants.MONSTER_ACTOR_ID_BASE;
        long plain = skillDamage(castAll(data, List.of(), DAMAGE_SKILL).getFirst(), bossId, DAMAGE_SKILL);
        assertThat(plain).isPositive();
        assertThat(ratio(skillDamage(castAll(data, List.of(BOON_METAL_FIRST_PIERCE), DAMAGE_SKILL).getFirst(), bossId, DAMAGE_SKILL), plain))
                .isCloseTo(1.35, within(0.01));

        CreateBattleRequest.Builder request = realmRequest(List.of(BOON_METAL_CRIT_SPLASH), DAMAGE_SKILL);
        request.getPlayersBuilder(0).getCombatBuilder().setPhysicalCritRate(100);
        TurnBattleEngine engine = TestBattles.start(request, data);
        TurnResultS2C turn = act(engine, cast(bossId, DAMAGE_SKILL));
        long hit = skillDamage(turn, bossId, DAMAGE_SKILL);
        assertThat(ratio(hit, plain)).isCloseTo(2.0, within(0.01));
        assertThat(procDamage(turn, HERO, guard(turn.getState()).getActorId())).isEqualTo(List.of(hit * 40 / 100));
    }

    @Test
    void 灵宠协战_主角单体出手后宝宝追一刀_每回合一次() {
        MemoryBattleData data = plainRealmData();
        CreateBattleRequest.Builder request = realmRequest(List.of(BOON_WOOD_PET_FOLLOW_UP));
        // 连击必出：同一回合主角打中不止一下，宝宝也只追一刀
        request.getPlayersBuilder(0).getCombatBuilder().setComboRate(100);
        TestBattles.addPet(request.getPlayersBuilder(0), 5001, 5000, 5000, 0, 100, 1000);
        TurnBattleEngine engine = TestBattles.start(request, data);
        BattleStateS2C state = engine.buildStateSnapshot();
        long bossId = boss(state).getActorId();
        long petId = TestBattles.petActor(state, 5001).getActorId();
        engine.submitOwnedAction(HERO, petId, action(BATTLE_ACTION_DEFEND));
        TurnResultS2C turn = act(engine, action(BATTLE_ACTION_ATTACK, bossId));
        assertThat(procDamage(turn, HERO, bossId)).hasSizeGreaterThan(1);
        assertThat(procDamage(turn, petId, bossId)).isEqualTo(List.of(700L));
    }

    @Test
    void 三土共鸣_开局护盾叠到两成八_护盾接住的伤害也按双倍反震() {
        TurnBattleEngine engine = TestBattles.start(
                realmRequest(List.of(BOON_EARTH_DOUBLE_REFLECT, BOON_EARTH_CLUTCH_SHIELD, BOON_EARTH_SHIELD_STRIKE)), plainRealmData());
        assertThat(engine.tournamentEarthShieldOf(HERO)).isEqualTo(5600L);
        List<BattleEventItem> damage = act(engine, action(BATTLE_ACTION_DEFEND)).getEventsList().stream()
                .filter(event -> event.getEventType() == BATTLE_EVENT_DAMAGE).toList();
        BattleEventItem taken = damage.get(0);
        BattleEventItem reflected = damage.get(1);
        assertThat(taken.getTargetId()).isEqualTo(HERO);
        assertThat(taken.getValue()).isZero();
        assertThat(taken.getAbsorbed()).isGreaterThan(8L);
        assertThat(reflected.getSourceId()).isEqualTo(HERO);
        assertThat(reflected.getTargetId()).isEqualTo(taken.getSourceId());
        assertThat(reflected.getHitKind()).isEqualTo(eBattleHitKind.BATTLE_HIT_REFLECT);
        assertThat(reflected.getValue()).isEqualTo(taken.getAbsorbed() * 12 / 100 * 2);
    }

    // ---- 搭局与取数 ----

    /** C++ {@code SetupBossTrialData}：一个首领 101 加一个护卫 102，首领比玩家快。 */
    private static void setupMonsters(MemoryBattleData data, int dungeonId, int trialKind, int difficulty, int roundLimit,
                                      long bossHealth, long guardHealth) {
        data.addDungeon(dungeonId).setBossTrialKind(trialKind).setDifficulty(difficulty).setRoundLimit(roundLimit);
        data.setDungeonMonsters(dungeonId, 101, 102);
        data.addMonster(101).setIsBoss(1).setHealth(bossHealth).setStrength(300).setArmor(100).setSpeed(900);
        data.addMonster(102).setHealth(guardHealth).setStrength(120).setArmor(80).setSpeed(600);
    }

    /** 幻境里的普通一关：只会普攻，没有蓄力、破绽这些会改伤害的首领机制。 */
    private static MemoryBattleData plainRealmData() {
        MemoryBattleData data = new MemoryBattleData();
        setupMonsters(data, DUNGEON, BattleConstants.BOSS_TRIAL_KIND_NONE, 0, 12, 500_000, 500_000);
        return data;
    }

    /** C++ {@code MakeBossTrialRequest} 的单人局。 */
    private static CreateBattleRequest.Builder trialRequest(long battleId, int dungeonId, long speed) {
        CreateBattleRequest.Builder request = TestBattles.request(battleId, BattleConstants.MATCH_MODE_PVE_SOLO, 20261124L + battleId)
                .setBattleConfigId(dungeonId);
        BattlePlayerSnapshot.Builder hero = request.addPlayersBuilder().setPlayerId(HERO).setPlayerName("TrialHero").setLevel(60)
                .setMaxHealth(20_000).setMaxMana(5000).setPhysicalAttack(500).setMagicAttack(500).setDefense(200);
        hero.getBaseAttributesBuilder().setHealth(20_000).setMana(5000).setSpeed(speed);
        return request;
    }

    /** C++ {@code MakeRealmRequest}：第 5 关精英，主角先手。 */
    private static CreateBattleRequest.Builder realmRequest(List<Integer> boons, int... skillIds) {
        CreateBattleRequest.Builder request = trialRequest(6811, DUNGEON, 2000);
        BattlePlayerSnapshot.Builder hero = request.getPlayersBuilder(0);
        for (int skillId : skillIds) {
            hero.addSkillTableIds(skillId).putSkillRanks(skillId, 1);
        }
        hero.getTowerContextBuilder().setWeekKey(202648).setRunId(19).setFloor(5).setRealmVersion(VERSION)
                .setNodeKind(NODE_ELITE).addAllActiveSigilIds(boons);
        return request;
    }

    private static SkillTable.Builder configuredSkill(MemoryBattleData data, int skillId, int targetTeam) {
        return data.addSkill(skillId).setBattleModel(1).setCasterMask(1).setAbilityKind(1).setUnlockLevel(1).setMaxRank(10)
                .setTargetTeam(targetTeam).setMaxTargets(1).setPetMaxTargets(1)
                .addSkillType(BattleConstants.SKILL_TYPE_BIT_GENERAL)
                .setDamageType(CombatDamageRules.PHYSICAL_DAMAGE).setManaPercent(0.01).addEffect(skillId * 10);
    }

    /** 单体物理伤害技，基础伤害 2000。 */
    private static SkillTable.Builder addDamageSkill(MemoryBattleData data, int skillId) {
        data.addBuff(skillId * 10).setBattleOp(BattleEffect.DAMAGE);
        data.setSkillDamage(skillId, 2000);
        return configuredSkill(data, skillId, 1);
    }

    /** 单体技能，唯一效果是一条持续 5 回合的配置化 buff；返回这条 buff 供用例补字段。 */
    private static BuffTable.Builder addEffectSkill(MemoryBattleData data, int skillId, int battleOp, int targetTeam) {
        configuredSkill(data, skillId, targetTeam);
        return data.addBuff(skillId * 10).setBattleOp(battleOp).setDurationRounds(5).setEffectPriority(20);
    }

    private static BattleAction cast(long targetId, int skillId) {
        return action(BATTLE_ACTION_SKILL, targetId, skillId);
    }

    private static TurnResultS2C act(TurnBattleEngine engine, BattleAction heroAction) {
        engine.submitAction(HERO, heroAction);
        return engine.resolveCurrentRound();
    }

    /** 新开一局，每回合对首领放一招，返回各回合结果。 */
    private static List<TurnResultS2C> castAll(MemoryBattleData data, List<Integer> boons, int... sequence) {
        TurnBattleEngine engine = TestBattles.start(realmRequest(boons, Arrays.stream(sequence).distinct().toArray()), data);
        long bossId = boss(engine.buildStateSnapshot()).getActorId();
        List<TurnResultS2C> turns = new ArrayList<>();
        for (int skillId : sequence) {
            turns.add(act(engine, cast(bossId, skillId)));
        }
        return turns;
    }

    private static BattleActorState boss(BattleStateS2C state) {
        return enemy(state, true);
    }

    private static BattleActorState guard(BattleStateS2C state) {
        return enemy(state, false);
    }

    private static BattleActorState enemy(BattleStateS2C state, boolean isBoss) {
        return state.getActorsList().stream()
                .filter(actor -> actor.getTeamIndex() == 1 && actor.getIsBoss() == isBoss).findFirst().orElseThrow();
    }

    private static long shieldCapacity(BattleStateS2C state, long actorId, int skillId) {
        return stateActor(state, actorId).getBuffsList().stream().filter(buff -> buff.getBuffTableId() == skillId * 10)
                .mapToLong(BattleBuffEntry::getRemainingCapacity).findFirst().orElse(0L);
    }

    /** 这个技能打在目标身上的第一段伤害，没有为 0。 */
    private static long skillDamage(TurnResultS2C turn, long targetId, int skillId) {
        return turn.getEventsList().stream()
                .filter(event -> event.getEventType() == BATTLE_EVENT_DAMAGE && event.getTargetId() == targetId
                        && event.getSkillTableId() == skillId)
                .mapToLong(BattleEventItem::getValue).findFirst().orElse(0L);
    }

    /** 来源打到目标身上、但不属于任何技能的伤害。主角整局不普攻时，这些就是奇策派生的真伤。 */
    private static List<Long> procDamage(TurnResultS2C turn, long sourceId, long targetId) {
        return turn.getEventsList().stream()
                .filter(event -> event.getEventType() == BATTLE_EVENT_DAMAGE && event.getSourceId() == sourceId
                        && event.getTargetId() == targetId && event.getSkillTableId() == 0)
                .map(BattleEventItem::getValue).toList();
    }

    private static double ratio(long boosted, long plain) {
        return (double) boosted / (double) plain;
    }
}
